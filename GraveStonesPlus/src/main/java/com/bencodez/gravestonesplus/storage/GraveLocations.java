package com.bencodez.gravestonesplus.storage;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.simpleapi.file.YMLFile;

public class GraveLocations extends YMLFile {
    @Override public synchronized void reloadData() { super.reloadData(); }

    private static File storeFile(AdvancedCorePlugin plugin) {
        if (plugin instanceof GraveStonesPlus owner && owner.getFeatureIO() != null)
            return owner.getFeatureIO().storeRoot(plugin.getDataFolder().toPath()).resolve("Graves.yml").toFile();
        return new File(plugin.getDataFolder(), "Graves.yml");
    }
	public GraveLocations(AdvancedCorePlugin plugin) {
		super(plugin, storeFile(plugin), true);
	}

    private GraveLocations(AdvancedCorePlugin plugin, org.bukkit.configuration.file.FileConfiguration prepared) {
        super(plugin, storeFile(plugin), plugin.getBukkitScheduler(), false);
        setData(prepared);
    }
    public static GraveLocations prepare(AdvancedCorePlugin plugin, org.bukkit.configuration.file.FileConfiguration data) {
        return new GraveLocations(plugin, data);
    }

	@Override
	public void loadValues() {
	}

	@Override
	public void onFileCreation() {
	}

	public void setGraves(List<Grave> graves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : graves) {
			gravesConfig.add(grave.getGravesConfig());
		}
		setGrave(gravesConfig);
	}

	public synchronized void setGrave(List<GravesConfig> grave) {
        saveReadableSection("graves", grave);
    }

	public synchronized void setBrokenGrave(List<GravesConfig> grave) {
        saveReadableSection("brokengraves", grave);
    }

	/** Update both sections in memory, then perform the single checked atomic publication. */
	public synchronized void saveSnapshot(List<GravesConfig> active, List<GravesConfig> broken) {
        // Compute both sections against the same pre-publication view. The worker must
        // not deserialize Bukkit items or look up worlds while retaining opaque rows.
        java.util.Set<Object> held = heldIdentities();
        java.util.Set<Object> current = new java.util.HashSet<>();
        if (active != null) for (GravesConfig record : active) current.add(identity(record));
        if (broken != null) for (GravesConfig record : broken) current.add(identity(record));
        List<Object> nextActive = snapshotRows("graves", active, held, current);
        List<Object> nextBroken = snapshotRows("brokengraves", broken, held, current);
        getData().set("brokengraves", nextBroken);
        getData().set("graves", nextActive);
        try {
            com.bencodez.gravestonesplus.graves.DurableFeatureState.publishDocument(
                    getdFile().toPath(), getData().saveToString());
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("Failed to publish complete grave state", failure);
        }
	}

	public void setBrokenGraves(List<Grave> brokenGraves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : brokenGraves) {
			gravesConfig.add(grave.getGravesConfig());
		}
		setBrokenGrave(gravesConfig);
	}

	@SuppressWarnings("unchecked")
	public synchronized List<GravesConfig> loadGraves() {
		if (getData() != null) {
			return readable("graves");
		} else {
			GraveStonesPlus.getPlugin().debug("Graves.yml: Data == null");
			return new ArrayList<GravesConfig>();
		}
	}

	@SuppressWarnings("unchecked")
	public synchronized List<GravesConfig> loadBrokenGraves() {
		if (getData() != null) {
			return readable("brokengraves");
		} else {
			GraveStonesPlus.getPlugin().debug("Graves.yml: Data == null");
			return new ArrayList<GravesConfig>();
		}
	}

    private List<Object> snapshotRows(String section, List<GravesConfig> incoming,
            java.util.Set<Object> held, java.util.Set<Object> current) {
        List<Object> result = new ArrayList<>();
        for (Object row : storedRows(section)) {
            if (!readableStoredCopy(row) || ((held.contains(null) || held.contains(identity(row)))
                    && !current.contains(identity(row)))) result.add(original(row));
        }
        if (incoming != null) result.addAll(incoming);
        return result;
    }

    private List<?> storedRows(String section) {
        if (getData() == null) throw new IllegalStateException("Graves.yml unavailable");
        if (getData().contains(section) && !getData().isList(section)) throw new IllegalStateException("Invalid section " + section);
        List<?> rows = getData().getList(section);
        return rows == null ? List.of() : rows;
    }
    private static Object identity(Object value) {
        if (value instanceof GravesConfig record) return record.storedIdentityKey();
        if (value instanceof org.bukkit.configuration.ConfigurationSection node) value = node.getValues(false);
        if (!(value instanceof java.util.Map<?, ?> row)) return null;
        try {
            return java.util.Arrays.asList(java.util.UUID.fromString(row.get("UUID").toString()),
                java.util.UUID.fromString(row.get("World").toString()),
                org.bukkit.util.NumberConversions.toInt(row.get("X")), org.bukkit.util.NumberConversions.toInt(row.get("Y")),
                org.bukkit.util.NumberConversions.toInt(row.get("Z")), org.bukkit.util.NumberConversions.toLong(row.get("Time")));
        } catch (RuntimeException unavailable) { return null; }
    }
    private java.util.Set<Object> heldIdentities() {
        java.util.Set<Object> held = new java.util.HashSet<>();
        for (String section : List.of("graves", "brokengraves")) for (Object row : storedRows(section))
            if (!readableStoredCopy(row)) held.add(identity(row));
        return held;
    }
    synchronized List<WithheldMarker> withheldMarkers() {
        java.util.Set<Object> held = heldIdentities();
        List<WithheldMarker> result = new ArrayList<>();
        for (Object row : storedRows("graves")) {
            if (readableStoredCopy(row) && !held.contains(null) && !held.contains(identity(row))) continue;
            if (row instanceof ReadableProjection projection) row = projection.record;
            if (row instanceof GravesConfig record) {
                if (record.isDestroyed() || record.getUuid() == null || record.getWorldId() == null || record.getLocation() == null) continue;
                org.bukkit.Location loc = record.getLocation();
                result.add(new WithheldMarker(record.getUuid(), record.getTime(), record.getWorldId(),
                        loc.getBlockX(), loc.getBlockY(), loc.getBlockZ(), record.getGraveDisplayType()));
            } else {
                if (row instanceof org.bukkit.configuration.ConfigurationSection node) row = node.getValues(false);
                if (!(row instanceof java.util.Map<?, ?> raw) || Boolean.parseBoolean(String.valueOf(raw.get("Destroyed")))) continue;
                try {
                    result.add(new WithheldMarker(java.util.UUID.fromString(String.valueOf(raw.get("UUID"))),
                            Long.parseLong(String.valueOf(raw.get("Time"))), java.util.UUID.fromString(String.valueOf(raw.get("World"))),
                            Integer.parseInt(String.valueOf(raw.get("X"))), Integer.parseInt(String.valueOf(raw.get("Y"))),
                            Integer.parseInt(String.valueOf(raw.get("Z"))), GravesConfig.normalizeDisplayType(
                                    (String) raw.get("GraveDisplayType"), raw.get("DisplayUUID") == null ? null
                                            : java.util.UUID.fromString(raw.get("DisplayUUID").toString()))));
                } catch (IllegalArgumentException | ClassCastException incomplete) {
                    // Never guess an unknown marker's position.
                }
            }
        }
        return List.copyOf(result);
    }

    private List<GravesConfig> readable(String section) {
        var held = heldIdentities();
        List<GravesConfig> result = new ArrayList<>();
        for (Object value : storedRows(section)) {
            if (!readableStoredCopy(value) || held.contains(null) || held.contains(identity(value))) continue;
            result.add(value instanceof ReadableProjection projection ? projection.record : (GravesConfig) value);
        }
        return result;
    }
    private static boolean readableStoredCopy(Object value) {
        return value instanceof ReadableProjection
                || value instanceof GravesConfig record && !record.hasUnreadableItems();
    }
    private static final class ReadableProjection extends java.util.LinkedHashMap<String, Object> {
        private static final long serialVersionUID = 1L;
        private final transient GravesConfig record;
        ReadableProjection(GravesConfig record) {
            super(record.originalRepresentation());
            this.record = record;
        }
    }
    synchronized boolean conflictsWithActive(GravesConfig target) {
        Object key = identity(target);
        for (Object row : storedRows("graves"))
            if (java.util.Objects.equals(identity(row), key)) return true;
        return false;
    }
    private static Object original(Object value) {
        if (!(value instanceof GravesConfig record)) return value;
        return record.hasUnreadableItems() ? record.originalRepresentation() : new ReadableProjection(record);
    }
    /** Keep every withheld original, including duplicate identities; never turn a decode failure into empty rewards. */
    private void saveReadableSection(String section, List<GravesConfig> incoming) {
        var held = heldIdentities();
        List<Object> replacement = new ArrayList<>();
        java.util.Set<Object> retired = new java.util.HashSet<>();
        if (section.equals("brokengraves") && incoming != null) for (GravesConfig record : incoming)
            if (record != null && !record.hasUnreadableItems() && record.isDestroyed()
                    && (held.contains(null) || held.contains(identity(record)))) retired.add(identity(record));
        java.util.Set<Object> existing = new java.util.HashSet<>();
        for (String name : List.of("graves", "brokengraves")) for (Object row : storedRows(name)) existing.add(identity(row));
        if (incoming != null) for (GravesConfig record : incoming) {
            if (record == null) continue;
            Object key = identity(record);
            // Unknown originals withhold admission, but must not discard new captures during an unrelated save.
            if (retired.contains(key) || (!held.contains(null) && !held.contains(key))
                    || (held.contains(null) && !existing.contains(key))) replacement.add(record);
        }
        for (Object row : storedRows(section)) {
            if (retired.contains(identity(row)) && readableStoredCopy(row)) continue;
            if (!readableStoredCopy(row) || held.contains(null) || held.contains(identity(row))) replacement.add(original(row));
        }
        // setValue saves the whole document. Project all companions in its opposite section too.
        String opposite = section.equals("graves") ? "brokengraves" : "graves";
        if (getData() != null && getData().isList(opposite)) {
            List<Object> oppositeRows = new ArrayList<>();
            for (Object row : storedRows(opposite)) {
                // A paid live copy can retire; its malformed companion must remain opaque and intact.
                if (retired.contains(identity(row)) && readableStoredCopy(row)) continue;
                oppositeRows.add(original(row));
            }
            getData().set(opposite, oppositeRows);
        }
        setValue(section, replacement);
    }
}
