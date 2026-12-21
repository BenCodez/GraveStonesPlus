package com.bencodez.gravestonesplus.storage;

import java.util.ArrayList;
import java.util.List;

import org.bukkit.configuration.ConfigurationSection;

import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;

/**
 * Storage manager that selects and delegates to the configured backend.
 */
public class GraveStorageManager {

	private final GraveStonesPlus plugin;
    private final com.bencodez.gravestonesplus.graves.FeatureIO.Settlement backendRetirement;
    private java.util.concurrent.CompletableFuture<Boolean> backendReady = java.util.concurrent.CompletableFuture.completedFuture(true);
	private GraveStorageBackend backend;
	private DataStorageType type = DataStorageType.FLATFILE;
    private record Recovery(List<GravesConfig> active, List<GravesConfig> broken) { }
    private SqlRecoveryJournal sqlJournal;
    private final java.util.Map<String, RecreationAdmission> recreations = new java.util.HashMap<>();
    private int markerBindings;
    public synchronized boolean hasPendingRecreationMarkers() { return markerBindings != 0; }
    /** Pending native recreation must not be overwritten by an old bulk or removal snapshot. */
    public synchronized boolean isRecreationPending(String identity) { return recreations.containsKey(identity); }
    public synchronized RecreationAdmission reserveRecreation(GravesConfig grave, boolean marker) {
        String identity = com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave);
        if (identity == null || recreations.containsKey(identity) || recreations.size() >= 128
                || !isMySQL() || backend == null || sqlJournal == null || closeRequested || backendClosed
                || restorationLoading || !sqlJournal.isReady()) return null;
        GravesConfig captured = metadataSnapshot(grave);
        captured.setDestroyed(false); captured.setDestroyedTime(0);
        // No-marker recovery must retain even a legacy unrecognized display value.
        captured.setGraveDisplayType(grave.getGraveDisplayType());
        var slot = marker ? sqlJournal.reserveRecreation(captured)
                : sqlJournal.reserve(SqlRecoveryJournal.Kind.RECREATE, captured, false);
        if (slot == null) return null;
        try {
            var admitted = new RecreationAdmission(identity, slot, marker, captured);
            recreations.put(identity, admitted); return admitted;
        } catch (RuntimeException | Error failure) { slot.close(); throw failure; }
    }
    /** Immutable exact-position native ownership, bounded by the existing 128-entry admission map. */
    public record RecreationMarkerBinding(java.util.UUID world, int x, int y, int z,
            java.util.UUID token, org.bukkit.Material material) { }
    public synchronized RecreationMarkerBinding pendingRecreationMarker(String identity) {
        var attempt = recreations.get(identity);
        return attempt == null || attempt.released ? null : attempt.markerBinding;
    }
    /** Holds the identity fence through SQL completion and the later location-owner publication. */
    public final class RecreationAdmission implements AutoCloseable {
        private final String identity;
        private final SqlRecoveryJournal.Reservation slot;
        private final boolean marker;
        private boolean committed, released, cancelledBeforeCommit;
        private final java.util.UUID world;
        private final int x, y, z;
        private RecreationMarkerBinding markerBinding;
        private java.util.concurrent.CompletableFuture<Boolean> sql;
        private RecreationAdmission(String identity, SqlRecoveryJournal.Reservation slot, boolean marker, GravesConfig captured) {
            this.identity = identity; this.slot = slot; this.marker = marker;
            world = captured.getWorldId(); x = captured.getLocation().getBlockX();
            y = captured.getLocation().getBlockY(); z = captured.getLocation().getBlockZ();
        }
        /** Bind once before native effects; neither cancellation nor retirement transfers this token. */
        public boolean bindMarker(java.util.UUID token, org.bukkit.Material material) {
            synchronized (GraveStorageManager.this) {
                if (!marker || released || committed || markerBinding != null || token == null || material == null
                        || !java.util.Set.of(org.bukkit.Material.CHEST, org.bukkit.Material.PLAYER_HEAD,
                                org.bukkit.Material.BARRIER).contains(material)) return false;
                markerBinding = new RecreationMarkerBinding(world, x, y, z, token, material); markerBindings++; return true;
            }
        }
        public boolean prepare(GravesConfig finalMetadata) {
            synchronized (GraveStorageManager.this) {
                return !released && !committed && marker && slot.prepareRecreation(finalMetadata);
            }
        }
        public java.util.concurrent.CompletableFuture<SqlRecoveryJournal.Disposition> durable() { return slot.durable(); }
        public java.util.concurrent.CompletableFuture<Boolean> commit() {
            synchronized (GraveStorageManager.this) {
                if (committed) return sql.copy();
                if (released) return java.util.concurrent.CompletableFuture.completedFuture(false);
                if (!committed) {
                    committed = true; sql = new java.util.concurrent.CompletableFuture<>();
                    try {
                        slot.commit().whenComplete((saved, failure) -> {
                            if (failure == null) sql.complete(saved); else sql.completeExceptionally(failure);
                        });
                    } catch (RuntimeException | Error failure) {
                        // A consumed slot may already replay. Only an atomic unused cancellation is definitive.
                        if (slot.cancelIfUnused()) sql.complete(false); else sql.completeExceptionally(failure);
                    }
                }
                return sql.copy();
            }
        }
        /** Only a terminal SQL result permits owner publication or failed-attempt cleanup. HELD stays fenced. */
        public boolean finish() {
            synchronized (GraveStorageManager.this) {
                if (released || !committed || !sql.isDone() || sql.isCompletedExceptionally()) return false;
                released = true; recreations.remove(identity, this);
                if (markerBinding != null) markerBindings--;
                return true;
            }
        }
        public boolean isCancelledBeforeCommit() {
            synchronized (GraveStorageManager.this) { return cancelledBeforeCommit; }
        }
        /** Cancel unused SQL capacity during native retirement, retaining identity ownership until cleanup is acknowledged. */
        public boolean cancelRetainingFence() {
            synchronized (GraveStorageManager.this) {
                if (released || committed) return false;
                sql = new java.util.concurrent.CompletableFuture<>(); committed = true; cancelledBeforeCommit = true;
                try { slot.close(); sql.complete(false); }
                catch (RuntimeException | Error failure) { sql.completeExceptionally(failure); }
                return true;
            }
        }
        public void close() {
            synchronized (GraveStorageManager.this) {
                if (released || committed) return;
                released = true; recreations.remove(identity, this);
                if (markerBinding != null) markerBindings--;
            }
            slot.close();
        }
    }


    private Recovery retained;
    private Recovery latestPrepared;
    private boolean recovering;
    private boolean restorationLoading;
    private volatile boolean flatInitialized;
    public synchronized boolean hasInitializedBackend() {
        if (backend == null || closeRequested || backendClosed) return false;
        return isMySQL() ? sqlJournal != null && sqlJournal.isReady() && backendReady.isDone() && !backendReady.isCompletedExceptionally()
                && Boolean.TRUE.equals(backendReady.getNow(false)) : flatInitialized;
    }
    private boolean closeRequested;
    private boolean backendClosed;
    public synchronized void beginRestoration() { restorationLoading = true; }
    private final java.util.Map<String, GravesConfig> restoringActive = new java.util.LinkedHashMap<>();
    private final java.util.Map<String, GravesConfig> restoringBroken = new java.util.LinkedHashMap<>();
    /** Backend records remain authoritative until a region admission resolves them. */
    public synchronized void retainRestoration(List<GravesConfig> active, List<GravesConfig> broken) {
        retainRestorationBatch(active, broken);
        finishRestorationRetention();
    }
    /** Owner-prepared partial admission; partial reads never release the startup write fence. */
    public synchronized void retainRestorationBatch(List<GravesConfig> active, List<GravesConfig> broken) {
        if (closeRequested || backendClosed) throw new IllegalStateException("storage is closing");
        for (GravesConfig grave : active) restoringActive.put(restorationKey(grave), snapshot(grave));
        for (GravesConfig grave : broken) restoringBroken.put(restorationKey(grave), snapshot(grave));
    }
    public synchronized void finishRestorationRetention() {
        if (closeRequested || backendClosed) throw new IllegalStateException("storage is closing");
        restorationLoading = false;
        if (retained != null) retained = recoverySnapshot();
    }
    private String restorationKey(GravesConfig grave) {
        String id = com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave);
        return id == null ? "unresolved-" + java.util.UUID.randomUUID() : id;
    }
    public synchronized void restorationResolved(GravesConfig grave) {
        String id = com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave);
        restoringActive.remove(id); restoringBroken.remove(id);
    }
    // Separate from startup retention. A delayed marker must not disappear when an
    // unrelated save or shutdown snapshots only the already published live list.
    private final java.util.Map<String, GravesConfig> flatDeaths = new java.util.LinkedHashMap<>();

    private final java.util.Set<String> preparingDeaths = new java.util.HashSet<>();
    private Recovery lastRecovery;

    /** Prepare all item data before limit removal, without holding the storage monitor. */
    public FlatDeath prepareFlatDeath(GravesConfig grave) {
        String id = com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave);
        if (id == null || isMySQL() || !plugin.isEnabled()) return null;
        var actor = plugin.getFeatureIO().retainActor();
        if (actor == null) return null;
        boolean admitted = false;
        try {
            Recovery before;
            Recovery pending;
            synchronized (this) {
                before = lastRecovery;
                // A pending record can become live and leave restoration while the
                // owner is copying inventory data, without triggering another save.
                pending = new Recovery(preserving(List.of(), false), preserving(List.of(), true));
            }
            GravesConfig prepared = snapshot(grave);
            prepared.preparedRecordForStorage();
            Recovery visible = liveSnapshot();
            Recovery live = new Recovery(overlay(pending.active(), visible.active()),
                    overlay(pending.broken(), visible.broken()));
            synchronized (this) {
                if (backend == null || closeRequested || backendClosed || !plugin.isEnabled()
                        || flatDeaths.size() + preparingDeaths.size() >= 4096 || flatDeaths.containsKey(id)
                        || restoringActive.containsKey(id) || restoringBroken.containsKey(id)
                        || !preparingDeaths.add(id)) return null;
                admitted = true;
                return new FlatDeath(id, prepared, actor, before, live);
            }
        } finally { if (!admitted) actor.close(); }
    }

    public final class FlatDeath implements AutoCloseable {
        private final String id;
        private final GravesConfig prepared;
        private final com.bencodez.gravestonesplus.graves.FeatureIO.Actor actor;
        private final Recovery before, live;
        private boolean used;
        private FlatDeath(String id, GravesConfig prepared, com.bencodez.gravestonesplus.graves.FeatureIO.Actor actor,
                Recovery before, Recovery live) {
            this.id = id;
            this.prepared = prepared;
            this.actor = actor;
            this.before = before;
            this.live = live;
        }

        public boolean capture(Runnable nativeMutation) {
            synchronized (GraveStorageManager.this) {
                if (used || closeRequested || backendClosed || !plugin.isEnabled()) return false;
                used = true;
                preparingDeaths.remove(id);
                flatDeaths.put(id, prepared);
                // Limit removal or another region may have published a newer live snapshot.
                Recovery current = lastRecovery == before ? live : lastRecovery;
                retained = new Recovery(preserving(current.active(), false), preserving(current.broken(), true));
            }
            // Shutdown drains retained state. Neither the storage lock nor an unsubmitted
            // I/O ticket may be held while the event mutation can reenter plugin shutdown.
            try {
                nativeMutation.run();
                return true;
            } finally {
                plugin.getFeatureIO().requestDrain();
                actor.close();
            }
        }
        @Override public void close() {
            synchronized (GraveStorageManager.this) {
                if (used) return;
                used = true;
                preparingDeaths.remove(id);
            }
            actor.close();
        }
    }

    public synchronized void flatDeathPublished(GravesConfig grave) {
        flatDeaths.remove(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave));
    }

    private List<GravesConfig> overlay(List<GravesConfig> prior, List<GravesConfig> current) {
        java.util.Map<String, GravesConfig> combined = new java.util.LinkedHashMap<>();
        for (GravesConfig record : prior) combined.put(restorationKey(record), record);
        for (GravesConfig record : current) combined.put(restorationKey(record), record);
        return List.copyOf(combined.values());
    }

    private List<GravesConfig> preserving(List<GravesConfig> current, boolean broken) {
        java.util.Map<String, GravesConfig> result = new java.util.LinkedHashMap<>(broken ? restoringBroken : restoringActive);
        if (!broken) result.putAll(flatDeaths);
        for (GravesConfig grave : current) result.put(restorationKey(grave), grave);
        return List.copyOf(result.values());
    }

	/**
	 * Construct a storage manager.
	 *
	 * @param plugin plugin
	 */
	public GraveStorageManager(GraveStonesPlus plugin) {
		this.plugin = plugin;
        backendRetirement = plugin.getFeatureIO().ownsInstallationLease() ? plugin.getFeatureIO().retainUntilRecoverable() : null;
        plugin.getFeatureIO().onDrain(this::flushRetained);
	}

	/**
	 * Initialize backend based on config.
	 */
	public void init() {
		type = DataStorageType.parse(plugin.getConfigFile().getData().getString("DataStorage", "FLATFILE"));

		if (type == DataStorageType.MYSQL) {
			ConfigurationSection dbSection = plugin.getConfigFile().getData().getConfigurationSection("Database");
			if (dbSection == null) {
				plugin.getLogger().severe("Database section missing, falling back to FLATFILE");
				type = DataStorageType.FLATFILE;
				backend = new FlatFileGraveStorageBackend(new GraveLocations(plugin));
			} else {
				String tableName = "gravestones_graves";
				backend = new MySQLGraveStorageBackend(plugin, tableName, dbSection);
			}
		} else {
			backend = new FlatFileGraveStorageBackend(new GraveLocations(plugin));
		}

        if (isMySQL()) {
            GraveStorageBackend initializing = backend;
            backendReady = plugin.getFeatureIO().submit(() -> { initializing.init(); return true; });
            SqlRecoveryJournal journal = new SqlRecoveryJournal(plugin.getFeatureIO(), backend,
                    plugin.getFeatureIO().storeRoot(plugin.getDataFolder().toPath()).resolve("sql-recovery"), message -> plugin.getLogger().severe(message));
            synchronized (this) { sqlJournal = journal; }
        } else {
            backend.init();
            flatInitialized = true;
        }
	}

	/**
	 * Load active graves.
	 *
	 * @return list of configs
	 */
	public List<GravesConfig> loadGraves() {
		return backend != null ? backend.loadGraves() : new ArrayList<GravesConfig>();
	}

	/**
	 * Load broken graves.
	 *
	 * @return list of configs
	 */
	public List<GravesConfig> loadBrokenGraves() {
		return backend != null ? backend.loadBrokenGraves() : new ArrayList<GravesConfig>();
	}

    public List<WithheldMarker> withheldMarkers() {
        return backend instanceof FlatFileGraveStorageBackend flat ? flat.withheldMarkers() : List.of();
    }
    public record RestorationRecords(List<GravesConfig> active, List<GravesConfig> broken, List<WithheldMarker> withheld) {
        public RestorationRecords(List<GravesConfig> active, List<GravesConfig> broken) {
            this(active, broken, List.of());
        }
    }
    /** Keep JDBC on the serial I/O owner and Bukkit decoding/world lookup on the server owner. */
    public java.util.concurrent.CompletableFuture<RestorationRecords> loadMySQLForRestoration() {
        if (!(backend instanceof MySQLGraveStorageBackend sql))
            return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("MySQL backend unavailable"));
        SqlRecoveryJournal journal;
        synchronized (this) {
            if (closeRequested || backendClosed) return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("storage is closing"));
            journal = sqlJournal;
        }
        if (journal == null) return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("SQL recovery unavailable"));
        return backendReady.thenCombine(journal.loaded(), (initialized, loaded) -> Boolean.TRUE.equals(initialized) && Boolean.TRUE.equals(loaded)).thenCompose(loaded -> {
            if (!Boolean.TRUE.equals(loaded)) return java.util.concurrent.CompletableFuture.<List<List<java.util.function.Supplier<GravesConfig>>>>failedFuture(new IllegalStateException("SQL recovery unavailable"));
            return plugin.getFeatureIO().submit(() -> {
                synchronized (this) { if (closeRequested || backendClosed) throw new IllegalStateException("storage is closing"); }
                journal.wake(); journal.drain();
                if (!journal.isStorageReconciled()) throw new IllegalStateException("SQL replay remains unresolved");
                return List.of(sql.loadDeferred(false), sql.loadDeferred(true));
            });
        }).thenCompose(raw -> {
            var result = new java.util.concurrent.CompletableFuture<RestorationRecords>();
            class Decode implements Runnable {
                final List<WithheldMarker> withheld = new ArrayList<>();
                final List<GravesConfig> active = new ArrayList<>(), broken = new ArrayList<>();
                int audience, cursor;
                void schedule() {
                    try { plugin.getBukkitScheduler().runTask(plugin, this); }
                    catch (RuntimeException failure) { result.completeExceptionally(failure); }
                }
                public void run() {
                    if (!plugin.isEnabled()) { result.completeExceptionally(new IllegalStateException("Plugin retired during restoration")); return; }
                    try {
                        // Fair owner admission: never decode an entire large SQL installation in one tick.
                        int budget = 128;
                        while (audience < raw.size() && budget > 0) {
                            var rows = raw.get(audience);
                            if (cursor == rows.size()) { audience++; cursor = 0; continue; }
                            java.util.function.Supplier<GravesConfig> source = rows.get(cursor++);
                            GravesConfig decoded = source.get();
                            if (decoded == null && audience == 0 && source instanceof GravesMySQLTable.DeferredRow row
                                    && row.marker() != null) withheld.add(row.marker());
                            if (decoded != null) (audience == 0 ? active : broken).add(decoded);
                            budget--;
                        }
                        if (audience == raw.size() || audience == 1 && cursor == raw.get(1).size())
                            result.complete(new RestorationRecords(List.copyOf(active), List.copyOf(broken), List.copyOf(withheld)));
                        else schedule();
                    } catch (Throwable failure) { result.completeExceptionally(failure); }
                }
            }
            new Decode().schedule(); return result;
        });
    }

	/**
	 * Incremental broken flag update. For flatfile this is a no-op here (flatfile
	 * is saved via bulk list).
	 *
	 * @param grave  config
	 * @param broken broken flag
	 */
	public synchronized void setBroken(GravesConfig grave, boolean broken) {
        if (backend != null && isMySQL()) submitLegacySql(SqlRecoveryJournal.Kind.FLAG, grave, broken);
    }

	/**
	 * Save active graves from Grave objects.
	 *
	 * @param graves active grave objects
	 */
	public synchronized void saveGravesFromObjects(List<Grave> graves) {
        // Legacy SQL list saves are no-ops, not mutations or recovery inputs.
        if (isMySQL()) return;
		List<GravesConfig> list = new ArrayList<GravesConfig>();
		if (graves != null) {
			for (Grave g : copy(graves)) {
				if (g != null && g.getGravesConfig() != null) {
					list.add(snapshot(g.getGravesConfig()));
				}
			}
		}
		if (backend != null) {
            if (restorationLoading) { retained = recoverySnapshot(); return; }
            // Compose before admission: later region resolution cannot erase a record
            // from a previously captured snapshot. Following removal snapshots win in order.
            List<GravesConfig> safe = preserving(list, false);
            enqueue(() -> backend.saveGraves(safe));
		}
	}

    public boolean conflictsWithActive(GravesConfig target) {
        return backend instanceof FlatFileGraveStorageBackend flat && flat.conflictsWithActive(target);
    }

	/**
	 * @return true if using MySQL backend
	 */
	public boolean isMySQL() {
		return type == DataStorageType.MYSQL;
	}

	/**
	 * Incremental save for a single grave. For flatfile this is a no-op here
	 * (flatfile is saved via bulk list).
	 *
	 * @param grave  config
	 * @param broken broken flag
	 */
	public synchronized void upsertGrave(GravesConfig grave, boolean broken) {
        if (backend != null && isMySQL()) submitLegacySql(SqlRecoveryJournal.Kind.UPSERT, grave, broken);
    }

/**
 * Update an existing grave row (no insert). Intended for state transitions such as removal.
 *
 * @param grave  config
 * @param broken broken flag
 */
public synchronized void updateExistingGrave(GravesConfig grave, boolean broken) {
        if (backend != null && isMySQL()) submitLegacySql(SqlRecoveryJournal.Kind.UPDATE, grave, broken);
    }



	/**
	 * Save broken graves from Grave objects.
	 *
	 * @param brokenGraves broken grave objects
	 */
	public synchronized void saveBrokenGravesFromObjects(List<Grave> brokenGraves) {
        // Legacy SQL list saves are no-ops, not mutations or recovery inputs.
        if (isMySQL()) return;
		List<GravesConfig> list = new ArrayList<GravesConfig>();
		if (brokenGraves != null) {
			for (Grave g : copy(brokenGraves)) {
				if (g != null && g.getGravesConfig() != null) {
					list.add(snapshot(g.getGravesConfig()));
				}
			}
		}
		if (backend != null) {
            if (restorationLoading) { retained = recoverySnapshot(); return; }
            // Compose before admission: later region resolution cannot erase a record
            // from a previously captured snapshot. Following removal snapshots win in order.
            List<GravesConfig> safe = preserving(list, true);
            enqueue(() -> backend.saveBrokenGraves(safe));
		}
	}

    /** Capture on the marker owner, acknowledge metadata on the serial storage worker. */
    public synchronized java.util.concurrent.CompletableFuture<Boolean> saveDisplayIdentity(GravesConfig grave) {
        SqlRecoveryJournal.Reservation admitted = reserveSqlTransition(SqlRecoveryJournal.Kind.DISPLAY, grave, false);
        return admitted == null ? java.util.concurrent.CompletableFuture.failedFuture(
                new java.util.concurrent.RejectedExecutionException("SQL transition capacity unavailable")) : admitted.commit();
    }

    /** Acknowledge this exact existing SQL row without rewriting or serializing its contents. */
    public synchronized java.util.concurrent.CompletableFuture<Boolean> saveRecreatedGrave(GravesConfig grave) {
        SqlRecoveryJournal.Reservation admitted = reserveSqlTransition(SqlRecoveryJournal.Kind.RECREATE, grave, false);
        return admitted == null ? java.util.concurrent.CompletableFuture.failedFuture(
                new java.util.concurrent.RejectedExecutionException("SQL transition capacity unavailable")) : admitted.commit();
    }

	public synchronized java.util.concurrent.CompletableFuture<Boolean> saveSnapshotFromObjects(
			List<Grave> activeGraves, List<Grave> brokenGraves) {
        if (isMySQL()) return saveSqlSnapshot(activeGraves, brokenGraves);
		List<GravesConfig> active = snapshotObjects(activeGraves);
		List<GravesConfig> broken = snapshotObjects(brokenGraves);
		if (backend == null) return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("storage backend unavailable"));
		if (restorationLoading) {
            retained = recoverySnapshot(); return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("storage restoration pending"));
        }
		List<GravesConfig> safeActive = preserving(active, false);
		List<GravesConfig> safeBroken = preserving(broken, true);

		return enqueueFuture(() -> { backend.saveSnapshot(safeActive, safeBroken); return true; });
	}

	private static List<GravesConfig> snapshotObjects(List<Grave> graves) {
		List<GravesConfig> result = new ArrayList<>();
		if (graves != null) for (Grave grave : copy(graves))
			if (grave != null && grave.getGravesConfig() != null) result.add(snapshot(grave.getGravesConfig()));
		return result;
	}

	/**
	 * Close backend.
	 */
	public synchronized void close() {
        if (backend == null) { if (backendRetirement != null) backendRetirement.close(); return; }
		if (backendClosed || closeRequested) return;
		// Closing is a terminal request, rather than an ordinary write admission.
		// FeatureIO invokes the drain listener after all admitted work has run,
		// including its final bounded shutdown drain when the queue is saturated.
		closeRequested = true;
        if (isMySQL() && sqlJournal != null) {
            // Physical attempts may own historical objects outside the plugin's list snapshots.
            // Cancel their unused SQL tickets before worker shutdown; native cleanup keeps its fence.
            for (var attempt : List.copyOf(recreations.values())) if (attempt.marker) attempt.cancelRetainingFence();
            sqlJournal.close(); plugin.getFeatureIO().requestDrain(this::flushRetained); return;
        }
		com.bencodez.gravestonesplus.graves.FeatureIO.Admission wake = plugin.getFeatureIO().admit();
		if (wake != null) wake.submit(() -> null);
	}
    private static List<Grave> copy(List<Grave> graves) { synchronized (graves) { return new ArrayList<>(graves); } }
    public static GravesConfig snapshot(GravesConfig grave) {
        java.util.HashMap<Integer, org.bukkit.inventory.ItemStack> items = new java.util.HashMap<>();
        for (var entry : grave.getItems().entrySet()) items.put(entry.getKey(), entry.getValue() == null ? null : entry.getValue().clone());
        GravesConfig copy = new GravesConfig(grave.getUuid(), grave.getPlayerName(), grave.getLocation().clone(), items,
                grave.getExp(), grave.getDeathMessage(), grave.getTime(), grave.isDestroyed(), grave.getDestroyedTime(),
                grave.getDisplayUUID(), grave.getInteractUUID(), grave.getGraveDisplayType());
        copy.setWorldId(grave.getWorldId()); copy.prepareItemsForStorage(); return copy;
    }
    /** Internal death path: snapshot reward bytes once, before irreversible capture. */
    public synchronized SqlRecoveryJournal.Reservation reserveSqlCreation(GravesConfig grave) {
        if (!isMySQL() || backend == null || sqlJournal == null || closeRequested || backendClosed || restorationLoading
                || !sqlJournal.isReady()) return null;
        return sqlJournal.reserveCreation(snapshot(grave));
    }
    /** Reserve before changing gameplay state. Null is a definitive pre-admission rejection. */
    public synchronized SqlRecoveryJournal.Reservation reserveSqlTransition(SqlRecoveryJournal.Kind kind,
            GravesConfig grave, boolean broken) {
        if (!isMySQL() || backend == null || sqlJournal == null || closeRequested || backendClosed || restorationLoading
                || !sqlJournal.isReady() || recreations.containsKey(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave))) return null;
        GravesConfig captured = kind == SqlRecoveryJournal.Kind.UPSERT || kind == SqlRecoveryJournal.Kind.UPDATE || kind == SqlRecoveryJournal.Kind.REMOVE
                ? snapshot(grave) : metadataSnapshot(grave);
        return sqlJournal.reserve(kind, captured, broken);
    }
    private static GravesConfig metadataSnapshot(GravesConfig grave) {
        GravesConfig copy = new GravesConfig(grave.getUuid(), "", grave.getLocation().clone(), new java.util.HashMap<>(),
                0, "", grave.getTime(), grave.isDestroyed(), grave.getDestroyedTime(),
                grave.getDisplayUUID(), grave.getInteractUUID(), grave.getGraveDisplayType());
        copy.setWorldId(grave.getWorldId()); return copy;
    }
    private void submitLegacySql(SqlRecoveryJournal.Kind kind, GravesConfig grave, boolean broken) {
        var admitted = reserveSqlTransition(kind, grave, broken);
        if (admitted == null) throw new java.util.concurrent.RejectedExecutionException("SQL transition capacity unavailable; caller retains original state");
        admitted.commit().whenComplete((saved, failure) -> {
            if (failure != null) plugin.getLogger().severe("SQL transition remains held for storage reconciliation.");
        });
    }
    private java.util.concurrent.CompletableFuture<Boolean> saveSqlSnapshot(List<Grave> active, List<Grave> broken) {
        if (sqlJournal == null || closeRequested || backendClosed || restorationLoading || !sqlJournal.isReady() || !recreations.isEmpty())
            return java.util.concurrent.CompletableFuture.failedFuture(new java.util.concurrent.RejectedExecutionException("SQL snapshot unavailable"));
        try {
            var activeRows = active == null ? List.<Grave>of() : copy(active);
            var brokenRows = broken == null ? List.<Grave>of() : copy(broken);
            var rows = java.util.stream.Stream.concat(
                    activeRows.stream().filter(grave -> grave != null && grave.getGravesConfig() != null)
                        .map(grave -> new SqlRecoveryJournal.BulkRow(snapshot(grave.getGravesConfig()), false)),
                    brokenRows.stream().filter(grave -> grave != null && grave.getGravesConfig() != null)
                        .map(grave -> new SqlRecoveryJournal.BulkRow(snapshot(grave.getGravesConfig()), true))).iterator();
            var admitted = sqlJournal.reserveBulk(rows);
            return admitted == null ? java.util.concurrent.CompletableFuture.failedFuture(
                    new java.util.concurrent.RejectedExecutionException("SQL snapshot capacity unavailable")) : admitted.commit();
        } catch (RuntimeException | Error rejected) { return java.util.concurrent.CompletableFuture.failedFuture(rejected); }
    }

    /** Retain one latest authoritative snapshot when admission fails, rather than
     * discarding a death/removal transition. Capture and admission share this lock. */
    private synchronized void enqueue(Runnable write) {
        if (closeRequested || backendClosed) return;
        if (retained != null || recovering) { retained = recoverySnapshot(); return; }
        latestPrepared = recoverySnapshot();
        com.bencodez.gravestonesplus.graves.FeatureIO.Admission admitted = plugin.getFeatureIO().admit();
        if (admitted == null) { retained = latestPrepared; return; }
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        admitted.submit(() -> {
            started.set(true);
            try { write.run(); return true; }
            catch (RuntimeException | Error failure) {
                synchronized (this) { if (retained == null) retained = latestPrepared; }
                throw failure;
            }
        }).whenComplete((saved, failure) -> {
            if (failure != null) {
                // Action failure already retained before FeatureIO's owner drain. Only
                // rejected execution retains the latest owner-prepared state; never rescan Bukkit items here.
                if (!started.get()) synchronized (this) { if (!backendClosed && retained == null) retained = latestPrepared; }
                plugin.getLogger().severe("Grave backend write failed; storage recovery was required.");
            }
        });
    }

	private synchronized <T> java.util.concurrent.CompletableFuture<T> enqueueFuture(java.util.function.Supplier<T> write) {
		if (closeRequested || backendClosed) return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("storage is closing"));
		if (retained != null || recovering) { retained = recoverySnapshot(); return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("storage recovery pending")); }
		latestPrepared = recoverySnapshot();
		var admitted = plugin.getFeatureIO().admit();
		if (admitted == null) { retained = latestPrepared; return java.util.concurrent.CompletableFuture.failedFuture(new java.util.concurrent.RejectedExecutionException("feature worker unavailable")); }
		var started = new java.util.concurrent.atomic.AtomicBoolean();
		var result = admitted.submit(() -> { started.set(true); try { return write.get(); } catch (RuntimeException | Error failure) {
			synchronized (this) { if (retained == null) retained = latestPrepared; } throw failure;
		} });
		result.whenComplete((saved, failure) -> { if (failure != null) {
			if (!started.get()) synchronized (this) { if (!backendClosed && retained == null) retained = latestPrepared; }
			plugin.getLogger().severe("Grave backend snapshot write failed; storage recovery was required.");
		} });
		return result;
	}
    private Recovery recoverySnapshot() {
        Recovery visible = liveSnapshot();
        lastRecovery = new Recovery(preserving(visible.active(), false), preserving(visible.broken(), true));
        return lastRecovery;
    }
    private Recovery liveSnapshot() {
        List<GravesConfig> active = new ArrayList<>(), broken = new ArrayList<>();
        for (Grave grave : plugin.activeGraveSnapshot()) active.add(snapshot(grave.getGravesConfig()));
        for (Grave grave : plugin.brokenGraveSnapshot()) broken.add(snapshot(grave.getGravesConfig()));
        return new Recovery(List.copyOf(active), List.copyOf(broken));
    }
    /** Runs only on the serial disk owner after older admitted work has drained. */
    private void flushRetained() {
        SqlRecoveryJournal journal;
        boolean sql;
        synchronized (this) {
            if (backendClosed) return;
            sql = isMySQL(); journal = sqlJournal;
        }
        if (sql) {
            if (journal == null) {
                closeBackendIfRequested(true); return;
            }
            journal.drain();
            boolean close;
            synchronized (this) {
                close = closeRequested && journal.isLoadComplete() && !journal.hasUncommittedReservations() && !journal.hasUnrecoverableCreations()
                        && !plugin.getFeatureIO().hasUnsubmittedAdmissions() && !plugin.getFeatureIO().hasQueuedWork();
            }
            if (close) { journal.retireAfterDrain(); closeBackendIfRequested(true); }
            return;
        }
        while (true) {
            Recovery recovery;
            boolean loading;
            synchronized (this) {
                if (backendClosed) return;
                loading = restorationLoading;
                recovery = loading && !closeRequested ? null : retained;
                if (!loading || closeRequested) retained = null;
                recovering = recovery != null;
                if (recovery != null) {
                    recovery = new Recovery(preserving(recovery.active(), false), preserving(recovery.broken(), true));
                }
            }
            if (loading && recovery == null) {
                closeBackendIfRequested();
                return;
            }
            if (recovery == null) {
                closeBackendIfRequested();
                return;
            }
            boolean failed = false;
            try {
                if (loading) backend.saveStartupSnapshot(recovery.active(), recovery.broken());
                else backend.saveSnapshot(recovery.active(), recovery.broken());
            } catch (RuntimeException | Error failure) {
                synchronized (this) { if (retained == null) retained = recovery; }
                failed = true;
                plugin.getLogger().severe("Retained grave backend snapshot could not be flushed; storage requires repair before shutdown.");
            } finally { synchronized (this) { recovering = false; } }
            // No busy retry on broken storage, and give queued feature commands priority.
            if (failed || plugin.getFeatureIO().hasQueuedWork()) {
                if (failed) closeBackendIfRequested(true);
                return;
            }
        }
    }

    /** Called only by the FeatureIO serial owner after accepted work drains. */
    private void closeBackendIfRequested() { closeBackendIfRequested(false); }

    private void closeBackendIfRequested(boolean recoveryFailed) {
        GraveStorageBackend toClose;
        synchronized (this) {
            if (!closeRequested || backendClosed || (!recoveryFailed && retained != null) || recovering
                    || plugin.getFeatureIO().hasQueuedWork() || plugin.getFeatureIO().hasUnsubmittedAdmissions()) return;
            backendClosed = true;
            toClose = backend;
        }
        try {
            if (toClose != null) toClose.close();
            if (backendRetirement != null) backendRetirement.close();
        } catch (RuntimeException | Error failure) {
            // A failed close has unknown ownership. Do not retry a possibly
            // partially closed backend or release its generation lease. Production
            // unload deliberately remains held; process termination is not a clean drain.
            plugin.getLogger().severe("Grave backend close failed after storage drain.");
        }
    }
}
