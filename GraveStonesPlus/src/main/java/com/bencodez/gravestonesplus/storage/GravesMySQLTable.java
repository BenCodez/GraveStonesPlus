package com.bencodez.gravestonesplus.storage;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.inventory.ItemStack;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.simpleapi.sql.mysql.AbstractSqlTable;
import com.bencodez.simpleapi.sql.mysql.DbType;
import com.bencodez.simpleapi.sql.mysql.config.MysqlConfigSpigot;

/**
 * MySQL table for storing graves.
 *
 * Supports incremental updates (UPSERT) rather than rewriting all rows.
 *
 * Identity key is:
 * player_uuid + world_uuid + x + y + z + time
 */
public class GravesMySQLTable extends AbstractSqlTable {

	private final AdvancedCorePlugin plugin;

	/**
	 * Construct the table wrapper.
	 *
	 * @param plugin plugin
	 * @param tableName table name
	 * @param databaseSection Database section from config
	 */
	public GravesMySQLTable(AdvancedCorePlugin plugin, String tableName, ConfigurationSection databaseSection) {
		super(tableName, new MysqlConfigSpigot(databaseSection), plugin.getOptions().getDebug().isDebug(), true);
		this.plugin = plugin;
		try {
            // Legacy SimpleAPI constructors can return after a failed open. Never
            // publish that wrapper or retry queries against an uninitialized pool.
            if (mysql.getConnectionManager().isClosed()) {
                throw new IllegalStateException("Grave SQL connection pool did not initialize; check the preceding database error");
            }
            init();
        }
        catch (RuntimeException | Error failure) {
            // A failed constructor cannot publish this table to the backend owner.
            try { closeOwnedPool(); }
            catch (RuntimeException | Error cleanup) { failure.addSuppressed(cleanup); }
            throw failure;
        }
	}

    @Override public void close() { closeOwnedPool(); }

    private void closeOwnedPool() {
        try { super.close(); }
        catch (RuntimeException | Error failure) {
            // Older SimpleAPI versions skip worker retirement if pool close throws.
            // Keep this table safe without requiring a synchronized dependency upgrade.
            try {
                var worker = mysql.getThreadPool();
                if (worker != null && !worker.isShutdown()) worker.shutdown();
            }
            catch (RuntimeException | Error cleanup) { if (cleanup != failure) failure.addSuppressed(cleanup); }
            throw failure;
        }
    }

	@Override
	public String getPrimaryKeyColumn() {
		return "id";
	}

	@Override
	public String buildCreateTableSql(DbType dbType) {
		StringBuilder sb = new StringBuilder();
		sb.append("CREATE TABLE IF NOT EXISTS ").append(qi(tableName)).append(" (");
		sb.append(qi("id")).append(" BIGINT AUTO_INCREMENT, ");
		sb.append(qi("broken")).append(" TINYINT(1) NOT NULL, ");
		sb.append(qi("player_uuid")).append(" VARCHAR(36) NOT NULL, ");
		sb.append(qi("player_name")).append(" VARCHAR(64) NOT NULL, ");
		sb.append(qi("death_message")).append(" TEXT, ");
		sb.append(qi("time")).append(" BIGINT NOT NULL, ");
		sb.append(qi("exp")).append(" INT NOT NULL, ");
		sb.append(qi("destroyed")).append(" TINYINT(1) NOT NULL, ");
		sb.append(qi("destroyed_time")).append(" BIGINT NOT NULL, ");
		sb.append(qi("world_uuid")).append(" VARCHAR(36) NOT NULL, ");
		sb.append(qi("x")).append(" INT NOT NULL, ");
		sb.append(qi("y")).append(" INT NOT NULL, ");
		sb.append(qi("z")).append(" INT NOT NULL, ");
		sb.append(qi("display_uuid")).append(" VARCHAR(36), ");
		sb.append(qi("interact_uuid")).append(" VARCHAR(36), ");
		// NEW: store which display type was used (PLAYER_HEAD / DISPLAY_ENTITY / CHEST)
		sb.append(qi("grave_display_type")).append(" VARCHAR(32), ");
		sb.append(qi("items_encoded")).append(" MEDIUMTEXT NOT NULL, ");
		sb.append("PRIMARY KEY (").append(qi("id")).append("), ");
		sb.append("INDEX ").append(qi("idx_player_uuid")).append(" (").append(qi("player_uuid")).append("), ");
		sb.append("INDEX ").append(qi("idx_broken")).append(" (").append(qi("broken")).append("), ");
		sb.append("UNIQUE KEY ").append(qi("uk_grave_identity")).append(" (")
				.append(qi("player_uuid")).append(",")
				.append(qi("world_uuid")).append(",")
				.append(qi("x")).append(",")
				.append(qi("y")).append(",")
				.append(qi("z")).append(",")
				.append(qi("time")).append(")");
		sb.append(") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;");
		return sb.toString();
	}

    private java.util.logging.Logger constructionSafeLogger() {
        // Older SimpleAPI may dispatch logging from super(), before this.plugin
        // can be assigned. Its bootstrap diagnostics cannot depend on this field.
        return plugin == null ? java.util.logging.Logger.getLogger("GraveStonesPlus") : plugin.getLogger();
    }

	@Override
	public void logSevere(String msg) {
		constructionSafeLogger().severe(msg);
	}

	@Override
	public void logInfo(String msg) {
		constructionSafeLogger().info(msg);
	}

	@Override
	public void debug(Throwable t) {
		if (plugin != null) plugin.debug(t);
        else constructionSafeLogger().log(java.util.logging.Level.FINE, "SQL initialization diagnostic", t);
	}

	@Override
	public void debug(String msg) {
		if (plugin != null) plugin.debug(msg);
        else constructionSafeLogger().fine(msg);
	}

	/**
	 * Insert or update a single grave row (incremental write).
	 * Uses the unique identity key:
	 * player_uuid + world_uuid + x + y + z + time.
	 *
	 * @param grave grave config
	 * @param broken whether grave is broken
	 */
	public void upsertGrave(GravesConfig grave, boolean broken) {
        upsertGrave(grave, broken, false);
    }

    /** Internal backend acknowledgement; legacy direct callers retain logging-only failures. */
    void upsertGraveChecked(GravesConfig grave, boolean broken) {
        upsertGrave(grave, broken, true);
    }

    private void upsertGrave(GravesConfig grave, boolean broken, boolean checked) {
		if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null) {
            if (checked) throw new IllegalArgumentException("Grave write requires a complete identity");
			return;
		}

		String sql = "INSERT INTO " + qi(tableName)
				+ " (broken, player_uuid, player_name, death_message, time, exp, destroyed, destroyed_time, world_uuid, x, y, z, display_uuid, interact_uuid, grave_display_type, items_encoded)"
				+ " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)"
				+ " ON DUPLICATE KEY UPDATE "
				+ qi("broken") + "=VALUES(" + qi("broken") + "), "
				+ qi("player_name") + "=VALUES(" + qi("player_name") + "), "
				+ qi("death_message") + "=VALUES(" + qi("death_message") + "), "
				+ qi("exp") + "=VALUES(" + qi("exp") + "), "
				+ qi("destroyed") + "=VALUES(" + qi("destroyed") + "), "
				+ qi("destroyed_time") + "=VALUES(" + qi("destroyed_time") + "), "
				+ qi("display_uuid") + "=VALUES(" + qi("display_uuid") + "), "
				+ qi("interact_uuid") + "=VALUES(" + qi("interact_uuid") + "), "
				+ qi("grave_display_type") + "=VALUES(" + qi("grave_display_type") + "), "
				+ qi("items_encoded") + "=VALUES(" + qi("items_encoded") + ");";

		try (Connection conn = mysql.getConnectionManager().getConnection();
				PreparedStatement ps = conn.prepareStatement(sql)) {
            if (checked && !conn.getAutoCommit()) throw new SQLException("Grave write requires an auto-commit connection");

			bindInsert(ps, grave, broken);
			ps.executeUpdate();

		} catch (SQLException e) {
            if (checked) throw new IllegalStateException("Grave SQL write was not acknowledged", e);
			debug(e);
		}
	}

	/**
	 * Update an existing grave row (no insert). Intended for state transitions such as removal.
	 * If the row does not exist, this method does nothing.
	 *
	 * @param grave grave config
	 * @param broken whether grave is broken
	 */
	public void updateExistingGrave(GravesConfig grave, boolean broken) {
        updateExistingGrave(grave, broken, false);
    }

    /** Internal backend acknowledgement; legacy direct callers retain logging-only failures. */
    void updateExistingGraveChecked(GravesConfig grave, boolean broken) {
        updateExistingGrave(grave, broken, true);
    }

    public void removeExistingGraveChecked(GravesConfig grave) {
        if (grave == null || !grave.isDestroyed()) throw new IllegalArgumentException("Removal requires terminal grave state");
        updateExistingGrave(grave, true, true, true);
    }
    private void updateExistingGrave(GravesConfig grave, boolean broken, boolean checked) {
        updateExistingGrave(grave, broken, checked, false);
    }
    private void updateExistingGrave(GravesConfig grave, boolean broken, boolean checked, boolean removal) {
		if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null) {
            if (checked) throw new IllegalArgumentException("Grave write requires a complete identity");
			return;
		}

		String sql = "UPDATE " + qi(tableName) + " SET "
				+ qi("broken") + "=?, "
				+ qi("player_name") + "=?, "
				+ qi("death_message") + "=?, "
				+ qi("exp") + "=?, "
				+ qi("destroyed") + "=?, "
				+ qi("destroyed_time") + "=?, "
				+ qi("display_uuid") + "=?, "
				+ qi("interact_uuid") + "=?, "
				+ qi("grave_display_type") + "=?, "
				+ qi("items_encoded") + "=? WHERE "
				+ qi("player_uuid") + "=? AND "
				+ qi("world_uuid") + "=? AND "
				+ qi("x") + "=? AND "
				+ qi("y") + "=? AND "
				+ qi("z") + "=? AND "
				+ qi("time") + "=?;";

		try (Connection conn = mysql.getConnectionManager().getConnection();
				PreparedStatement ps = conn.prepareStatement(sql)) {
            if (checked && !conn.getAutoCommit()) throw new SQLException("Grave write requires an auto-commit connection");

			ps.setInt(1, broken ? 1 : 0);
			ps.setString(2, safeString(grave.getPlayerName()));
			ps.setString(3, safeString(grave.getDeathMessage()));
			ps.setInt(4, grave.getExp());
			ps.setInt(5, grave.isDestroyed() ? 1 : 0);
			ps.setLong(6, grave.getDestroyedTime());
			ps.setString(7, grave.getDisplayUUID() != null ? grave.getDisplayUUID().toString() : null);
			ps.setString(8, grave.getInteractUUID() != null ? grave.getInteractUUID().toString() : null);
			ps.setString(9, safeString(grave.getGraveDisplayType()));
			ps.setString(10, grave.encodedItemsForStorage());

			ps.setString(11, grave.getUuid().toString());
			ps.setString(12, grave.getWorldId().toString());
			ps.setInt(13, grave.getLocation().getBlockX());
			ps.setInt(14, grave.getLocation().getBlockY());
			ps.setInt(15, grave.getLocation().getBlockZ());
			ps.setLong(16, grave.getTime());

            int affected = ps.executeUpdate();
            if (removal) {
                if (affected < 0 || affected > 1) throw new SQLException("Removal affected an unexpected number of rows");
                confirmRemoval(conn, grave);
            }

		} catch (SQLException e) {
            if (checked) throw new IllegalStateException("Grave SQL write was not acknowledged", e);
			debug(e);
		}
	}

    /** A changed-row or matched-row driver must confirm exactly the terminal snapshot, without fetching inventories. */
    private void confirmRemoval(Connection conn, GravesConfig grave) throws SQLException {
        String identity = qi("player_uuid")+"=? AND "+qi("world_uuid")+"=? AND "+qi("x")+"=? AND "+qi("y")+"=? AND "+qi("z")+"=? AND "+qi("time")+"=?";
        String sql = "SELECT 1 FROM "+qi(tableName)+" WHERE "+identity
                +" AND "+qi("broken")+"=? AND CAST("+qi("player_name")+" AS BINARY) <=> CAST(? AS BINARY)"
                +" AND CAST("+qi("death_message")+" AS BINARY) <=> CAST(? AS BINARY) AND "+qi("exp")+"=?"
                +" AND "+qi("destroyed")+"=? AND "+qi("destroyed_time")+"=?"
                +" AND CAST("+qi("display_uuid")+" AS BINARY) <=> CAST(? AS BINARY)"
                +" AND CAST("+qi("interact_uuid")+" AS BINARY) <=> CAST(? AS BINARY)"
                +" AND CAST("+qi("grave_display_type")+" AS BINARY) <=> CAST(? AS BINARY)"
                +" AND CAST("+qi("items_encoded")+" AS BINARY) <=> CAST(? AS BINARY) LIMIT 2;";
        try (PreparedStatement query = conn.prepareStatement(sql)) {
            query.setString(1,grave.getUuid().toString());query.setString(2,grave.getWorldId().toString());
            query.setInt(3,grave.getLocation().getBlockX());query.setInt(4,grave.getLocation().getBlockY());query.setInt(5,grave.getLocation().getBlockZ());query.setLong(6,grave.getTime());
            query.setInt(7,1);query.setString(8,safeString(grave.getPlayerName()));query.setString(9,safeString(grave.getDeathMessage()));query.setInt(10,grave.getExp());
            query.setInt(11,1);query.setLong(12,grave.getDestroyedTime());
            query.setString(13,grave.getDisplayUUID()==null?null:grave.getDisplayUUID().toString());
            query.setString(14,grave.getInteractUUID()==null?null:grave.getInteractUUID().toString());
            query.setString(15,safeString(grave.getGraveDisplayType()));query.setString(16,grave.encodedItemsForStorage());
            try (ResultSet result = query.executeQuery()) {
                if (!result.next() || result.next()) throw new SQLException("Exact stored removal state was not confirmed");
            }
        }
    }

    /** Update only display identities on this exact still-active record. */
    public void saveDisplayIdentity(GravesConfig grave) {
        if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null)
            throw new IllegalArgumentException("Display repair requires an existing grave identity");
        String sql = "UPDATE " + qi(tableName) + " SET " + qi("display_uuid") + "=?, "
                + qi("interact_uuid") + "=? WHERE " + qi("player_uuid") + "=? AND "
                + qi("world_uuid") + "=? AND " + qi("x") + "=? AND " + qi("y") + "=? AND "
                + qi("z") + "=? AND " + qi("time") + "=? AND " + qi("broken") + "=0 AND " + qi("destroyed") + "=0;";
        boolean acknowledged;
        try (Connection connection = mysql.getConnectionManager().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (!connection.getAutoCommit()) throw new SQLException("Display repair requires an auto-commit connection");
            statement.setString(1, grave.getDisplayUUID() == null ? null : grave.getDisplayUUID().toString());
            statement.setString(2, grave.getInteractUUID() == null ? null : grave.getInteractUUID().toString());
            statement.setString(3, grave.getUuid().toString()); statement.setString(4, grave.getWorldId().toString());
            statement.setInt(5, grave.getLocation().getBlockX()); statement.setInt(6, grave.getLocation().getBlockY());
            statement.setInt(7, grave.getLocation().getBlockZ()); statement.setLong(8, grave.getTime());
            acknowledged = acknowledgeMetadata(connection, grave, false, statement.executeUpdate());
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to persist grave display identity", failure);
        }
        if (!acknowledged) throw new SqlConditionNotMet();
    }

    /** Restore existing metadata with one checked statement; contents/XP are unchanged. */
    public void saveRecreatedGrave(GravesConfig grave) {
        if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null)
            throw new IllegalArgumentException("Recreation requires an existing grave identity");
        String sql = "UPDATE " + qi(tableName) + " SET " + qi("broken") + "=?, "
                + qi("destroyed") + "=?, " + qi("destroyed_time") + "=?, "
                + qi("display_uuid") + "=?, " + qi("interact_uuid") + "=?, "
                + qi("grave_display_type") + "=? WHERE " + qi("player_uuid") + "=? AND "
                + qi("world_uuid") + "=? AND " + qi("x") + "=? AND " + qi("y") + "=? AND "
                + qi("z") + "=? AND " + qi("time") + "=?;";
        boolean acknowledged;
        try (Connection connection = mysql.getConnectionManager().getConnection();
                PreparedStatement statement = connection.prepareStatement(sql)) {
            if (!connection.getAutoCommit()) throw new SQLException("Recreation requires an auto-commit connection");
            statement.setInt(1, 0);
            statement.setInt(2, grave.isDestroyed() ? 1 : 0);
            statement.setLong(3, grave.getDestroyedTime());
            statement.setString(4, grave.getDisplayUUID() == null ? null : grave.getDisplayUUID().toString());
            statement.setString(5, grave.getInteractUUID() == null ? null : grave.getInteractUUID().toString());
            statement.setString(6, safeString(grave.getGraveDisplayType()));
            statement.setString(7, grave.getUuid().toString());
            statement.setString(8, grave.getWorldId().toString());
            statement.setInt(9, grave.getLocation().getBlockX());
            statement.setInt(10, grave.getLocation().getBlockY());
            statement.setInt(11, grave.getLocation().getBlockZ());
            statement.setLong(12, grave.getTime());
            acknowledged = acknowledgeMetadata(connection, grave, true, statement.executeUpdate());
        } catch (SQLException failure) {
            throw new IllegalStateException("Failed to persist recreated grave", failure);
        }
        if (!acknowledged) throw new SqlConditionNotMet();
    }

    /** Zero affected rows may mean unchanged values; confirm only this operation's fields, never contents. */
    private boolean acknowledgeMetadata(Connection connection, GravesConfig grave, boolean recreation, int changed)
            throws SQLException {
        if (changed == 1) return true;
        if (changed != 0) throw new SQLException("Grave metadata write affected an unexpected number of rows");
        java.util.Map<String, Object> expected = new java.util.LinkedHashMap<>();
        expected.put("display_uuid", grave.getDisplayUUID() == null ? null : grave.getDisplayUUID().toString());
        expected.put("interact_uuid", grave.getInteractUUID() == null ? null : grave.getInteractUUID().toString());
        expected.put("broken", 0);
        expected.put("destroyed", recreation && grave.isDestroyed() ? 1 : 0);
        if (recreation) {
            expected.put("destroyed_time", grave.getDestroyedTime());
            expected.put("grave_display_type", safeString(grave.getGraveDisplayType()));
        }
        String columns = expected.keySet().stream().map(column -> qi(column)).collect(java.util.stream.Collectors.joining(", "));
        String sql = "SELECT " + columns + " FROM " + qi(tableName) + " WHERE " + qi("player_uuid") + "=? AND "
                + qi("world_uuid") + "=? AND " + qi("x") + "=? AND " + qi("y") + "=? AND " + qi("z") + "=? AND " + qi("time") + "=? LIMIT 2;";
        try (PreparedStatement query = connection.prepareStatement(sql)) {
            query.setString(1, grave.getUuid().toString()); query.setString(2, grave.getWorldId().toString());
            query.setInt(3, grave.getLocation().getBlockX()); query.setInt(4, grave.getLocation().getBlockY());
            query.setInt(5, grave.getLocation().getBlockZ()); query.setLong(6, grave.getTime());
            try (ResultSet row = query.executeQuery()) {
                if (!row.next()) return false;
                boolean matched = true;
                if (!recreation) {
                    long broken = row.getLong("broken"); boolean nullBroken = row.wasNull();
                    long destroyed = row.getLong("destroyed"); boolean nullDestroyed = row.wasNull();
                    if (nullBroken || nullDestroyed || broken != 0 || destroyed != 0) {
                        if (row.next()) throw new SQLException("Duplicate SQL grave identity");
                        return false;
                    }
                }
                for (var field : expected.entrySet()) {
                    if (field.getValue() instanceof Number number) {
                        long actual = row.getLong(field.getKey());
                        matched &= !row.wasNull() && actual == number.longValue();
                    } else matched &= java.util.Objects.equals(field.getValue(), row.getString(field.getKey()));
                }
                if (row.next()) throw new SQLException("Duplicate SQL grave identity");
                if (!matched) throw new SQLException("Grave metadata state could not be reconciled after zero affected rows");
                return true;
            }
        }
    }

	/**
	 * Update only the broken flag for a grave (incremental write).
	 *
	 * @param grave grave config
	 * @param broken new broken flag
	 */
	public void setBroken(GravesConfig grave, boolean broken) {
        setBroken(grave, broken, false);
    }

    /** Internal backend acknowledgement; legacy direct callers retain logging-only failures. */
    void setBrokenChecked(GravesConfig grave, boolean broken) {
        setBroken(grave, broken, true);
    }

    private void setBroken(GravesConfig grave, boolean broken, boolean checked) {
		if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null) {
            if (checked) throw new IllegalArgumentException("Grave write requires a complete identity");
			return;
		}

		String sql = "UPDATE " + qi(tableName) + " SET " + qi("broken") + "=? WHERE "
				+ qi("player_uuid") + "=? AND "
				+ qi("world_uuid") + "=? AND "
				+ qi("x") + "=? AND "
				+ qi("y") + "=? AND "
				+ qi("z") + "=? AND "
				+ qi("time") + "=?;";

		try (Connection conn = mysql.getConnectionManager().getConnection();
				PreparedStatement ps = conn.prepareStatement(sql)) {
            if (checked && !conn.getAutoCommit()) throw new SQLException("Grave write requires an auto-commit connection");

			ps.setInt(1, broken ? 1 : 0);
			ps.setString(2, grave.getUuid().toString());
			ps.setString(3, grave.getWorldId().toString());
			ps.setInt(4, grave.getLocation().getBlockX());
			ps.setInt(5, grave.getLocation().getBlockY());
			ps.setInt(6, grave.getLocation().getBlockZ());
			ps.setLong(7, grave.getTime());

			ps.executeUpdate();

		} catch (SQLException e) {
            if (checked) throw new IllegalStateException("Grave SQL write was not acknowledged", e);
			debug(e);
		}
	}

	/**
	 * Delete a grave row by identity.
	 *
	 * @param grave grave config
	 */
	public void deleteGrave(GravesConfig grave) {
        deleteGrave(grave, false);
    }

    /** Internal backend acknowledgement; legacy direct callers retain logging-only failures. */
    void deleteGraveChecked(GravesConfig grave) {
        deleteGrave(grave, true);
    }

    private void deleteGrave(GravesConfig grave, boolean checked) {
		if (grave == null || grave.getUuid() == null || grave.getLocation() == null || grave.getWorldId() == null) {
            if (checked) throw new IllegalArgumentException("Grave write requires a complete identity");
			return;
		}

		String sql = "DELETE FROM " + qi(tableName) + " WHERE "
				+ qi("player_uuid") + "=? AND "
				+ qi("world_uuid") + "=? AND "
				+ qi("x") + "=? AND "
				+ qi("y") + "=? AND "
				+ qi("z") + "=? AND "
				+ qi("time") + "=?;";

		try (Connection conn = mysql.getConnectionManager().getConnection();
				PreparedStatement ps = conn.prepareStatement(sql)) {
            if (checked && !conn.getAutoCommit()) throw new SQLException("Grave write requires an auto-commit connection");

			ps.setString(1, grave.getUuid().toString());
			ps.setString(2, grave.getWorldId().toString());
			ps.setInt(3, grave.getLocation().getBlockX());
			ps.setInt(4, grave.getLocation().getBlockY());
			ps.setInt(5, grave.getLocation().getBlockZ());
			ps.setLong(6, grave.getTime());

			ps.executeUpdate();

		} catch (SQLException e) {
            if (checked) throw new IllegalStateException("Grave SQL write was not acknowledged", e);
			debug(e);
		}
	}

	/**
	 * Load all graves for one type (broken or not).
	 *
	 * @param broken broken flag
	 * @return list of graves
	 */
    /** Legacy synchronous API: caller owns Bukkit materialization, never use on the I/O worker. */
    public List<GravesConfig> loadAll(boolean broken) {
        try { return new ArrayList<>(loadDeferred(broken).stream().map(java.util.function.Supplier::get).filter(java.util.Objects::nonNull).toList()); }
        catch (java.util.concurrent.CompletionException failure) {
            if (failure.getCause() instanceof SQLException sql) { debug(sql); return new ArrayList<>(); }
            throw failure;
        }
    }
    /** JDBC-only phase. The returned decoder must run on the supported server context. */
    List<java.util.function.Supplier<GravesConfig>> loadDeferred(boolean broken) {
        List<StoredGrave> rows = new ArrayList<>();
        String sql = "SELECT * FROM " + qi(tableName) + " WHERE " + qi("broken") + "=?;";
        try (Connection conn = mysql.getConnectionManager().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, broken ? 1 : 0);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    UUID player = safeUuid(rs.getString("player_uuid")), world = safeUuid(rs.getString("world_uuid"));
                    if (player == null || world == null) continue;
                    rows.add(new StoredGrave(player, world, rs.getInt("x"), rs.getInt("y"), rs.getInt("z"),
                            rs.getString("items_encoded"), rs.getString("player_name"), rs.getString("death_message"),
                            rs.getLong("time"), rs.getInt("exp"), rs.getInt("destroyed") == 1,
                            rs.getLong("destroyed_time"), safeUuid(rs.getString("display_uuid")),
                            safeUuid(rs.getString("interact_uuid")), rs.getString("grave_display_type")));
                }
            }
        } catch (SQLException failure) {
            // An incomplete read is unknown, not a successful empty restoration.
            throw new java.util.concurrent.CompletionException(failure);
        }
        return rows.stream().<java.util.function.Supplier<GravesConfig>>map(row -> new DeferredRow(
                broken || row.destroyed() ? null : new WithheldMarker(row.player(), row.time(), row.world(),
                        row.x(), row.y(), row.z(), GravesConfig.normalizeDisplayType(row.type(), row.display())), () -> {
            World world = Bukkit.getWorld(row.world());
            HashMap<Integer, ItemStack> items;
            try { items = decodeItemsSafe(row.items()); }
            catch (java.io.UncheckedIOException | IllegalArgumentException | ClassCastException damaged) {
                if (plugin != null) plugin.getLogger().warning("Unreadable SQL grave inventory withheld. Original row retained.");
                return null;
            }
            GravesConfig record = new GravesConfig(row.player(), safeString(row.name()),
                    new Location(world, row.x(), row.y(), row.z()), items,
                    row.exp(), safeString(row.death()), row.time(), row.destroyed(), row.destroyedTime(),
                    row.display(), row.interact(), row.type());
            record.setWorldId(row.world()); return record;
        })).toList();
    }
    record DeferredRow(WithheldMarker marker, java.util.function.Supplier<GravesConfig> decode)
            implements java.util.function.Supplier<GravesConfig> {
        @Override public GravesConfig get() { return decode.get(); }
    }
    private record StoredGrave(UUID player, UUID world, int x, int y, int z, String items, String name,
            String death, long time, int exp, boolean destroyed, long destroyedTime,
            UUID display, UUID interact, String type) {}

	private void bindInsert(PreparedStatement ps, GravesConfig g, boolean broken) throws SQLException {
		ps.setInt(1, broken ? 1 : 0);
		ps.setString(2, g.getUuid().toString());
		ps.setString(3, safeString(g.getPlayerName()));
		ps.setString(4, safeString(g.getDeathMessage()));
		ps.setLong(5, g.getTime());
		ps.setInt(6, g.getExp());
		ps.setInt(7, g.isDestroyed() ? 1 : 0);
		ps.setLong(8, g.getDestroyedTime());
		ps.setString(9, g.getWorldId().toString());
		ps.setInt(10, g.getLocation().getBlockX());
		ps.setInt(11, g.getLocation().getBlockY());
		ps.setInt(12, g.getLocation().getBlockZ());
		ps.setString(13, g.getDisplayUUID() != null ? g.getDisplayUUID().toString() : null);
		ps.setString(14, g.getInteractUUID() != null ? g.getInteractUUID().toString() : null);
		ps.setString(15, safeString(g.getGraveDisplayType()));
		ps.setString(16, g.encodedItemsForStorage());
	}

	private static String safeString(String s) {
		return s != null ? s : "";
	}

	private static UUID safeUuid(String s) {
		if (s == null || s.isEmpty()) {
			return null;
		}
		try {
			return UUID.fromString(s);
		} catch (Exception e) {
			return null;
		}
	}

	private static HashMap<Integer, ItemStack> decodeItemsSafe(String encoded) {
		try {
			if (encoded == null || encoded.isBlank()) throw new IOException("Missing SQL inventory");
			return InventorySerializer.decode(encoded);
		} catch (IOException e) {
			throw new java.io.UncheckedIOException("Unreadable SQL grave inventory", e);
		}
	}
}
