package com.bencodez.gravestonesplus.storage;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.simpleapi.file.YMLFile;

public class GraveLocations extends YMLFile {
	public GraveLocations(AdvancedCorePlugin plugin) {
		super(plugin, new File(plugin.getDataFolder(), "Graves.yml"), true);
	}

    /** Serialize replacement of the YAML view with the synchronous record publication itself. */
    @Override
    public synchronized void reloadData() {
        super.reloadData();
    }

	@Override
	public void loadValues() {
	}

	@Override
	public void onFileCreation() {
	}

	public void setGraves(List<Grave> graves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : new java.util.ArrayList<>(graves)) {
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

	public void setBrokenGraves(List<Grave> brokenGraves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : new java.util.ArrayList<>(brokenGraves)) {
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

    private List<?> storedRows(String section) {
        if (getData() == null) return List.of();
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
            if (!(row instanceof GravesConfig record) || record.hasUnreadableItems()) held.add(identity(row));
        return held;
    }
    private List<GravesConfig> readable(String section) {
        var held = heldIdentities();
        List<GravesConfig> result = new ArrayList<>();
        for (Object value : storedRows(section)) if (value instanceof GravesConfig record
                && !record.hasUnreadableItems() && !held.contains(null) && !held.contains(identity(record))) result.add(record);
        return result;
    }
    /** Publish an admitted readable restore without discarding any opaque original or replaying an old broken copy. */
    public synchronized void restoreReadableRecord(GravesConfig restored, java.util.function.BooleanSupplier admission) {
        if (restored == null || restored.hasUnreadableItems()) return;
        Object key = identity(restored);
        // Check the selected document before dispatching marker work or changing either live list.
        for (Object row : storedRows("graves"))
            if (java.util.Objects.equals(key, identity(row)) && readableStoredCopy(row)) return;
        if (!admission.getAsBoolean()) return;
        if (restored.isDestroyed()) throw new IllegalStateException("Restored record was not admitted as active");
        var held = heldIdentities();
        List<Object> active = new ArrayList<>(), broken = new ArrayList<>();
        for (String section : List.of("graves", "brokengraves")) for (Object row : storedRows(section)) {
            if (java.util.Objects.equals(key, identity(row)) && readableStoredCopy(row)) continue;
            Object retained = held.contains(null) || held.contains(identity(row)) ? original(row) : row;
            (section.equals("graves") ? active : broken).add(retained);
        }
        active.add(restored);
        getData().set("brokengraves", broken);
        setValue("graves", active);
    }
    private static boolean readableStoredCopy(Object value) {
        if (value instanceof GravesConfig record) return !record.hasUnreadableItems();
        if (!(value instanceof java.util.Map<?, ?> raw)
                || !GravesConfig.class.getName().equals(raw.get("=="))) return false;
        java.util.Map<String, Object> fields = new java.util.LinkedHashMap<>();
        for (var entry : raw.entrySet()) {
            if (!(entry.getKey() instanceof String key)) return false;
            fields.put(key, entry.getValue());
        }
        try { return !GravesConfig.deserialize(fields).hasUnreadableItems(); }
        catch (RuntimeException unavailable) { return false; }
    }
    private static Object original(Object value) {
        return value instanceof GravesConfig record ? record.originalRepresentation() : value;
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
            if (readableStoredCopy(row) && retired.contains(identity(row))) continue;
            if (!(row instanceof GravesConfig record) || record.hasUnreadableItems()
                    || held.contains(null) || held.contains(identity(row))) replacement.add(original(row));
        }
        // setValue saves the whole document. Project protected companions in its opposite section too.
        String opposite = section.equals("graves") ? "brokengraves" : "graves";
        if (getData() != null && getData().isList(opposite)) {
            List<Object> oppositeRows = new ArrayList<>();
            for (Object row : storedRows(opposite)) {
                // A paid live copy can retire; its malformed companion must remain opaque and intact.
                if (readableStoredCopy(row) && retired.contains(identity(row))) continue;
                oppositeRows.add(held.contains(null) || held.contains(identity(row)) ? original(row) : row);
            }
            getData().set(opposite, oppositeRows);
        }
        setValue(section, replacement);
    }
}
