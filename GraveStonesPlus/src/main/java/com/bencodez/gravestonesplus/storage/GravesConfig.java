package com.bencodez.gravestonesplus.storage;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.serialization.ConfigurationSerializable;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.NumberConversions;

import com.bencodez.gravestonesplus.graves.GraveDisplayType;

import lombok.Getter;
import lombok.Setter;

/**
 * Stores a single grave entry for persistence.
 */
public class GravesConfig implements ConfigurationSerializable {

    // Admission snapshot only. Reloading a saved grave must never trigger another eviction.
    private transient Integer creationLimit;
    public void setCreationLimit(int value) { creationLimit = value; }
    public int creationLimit(int fallback) { return creationLimit == null ? fallback : creationLimit; }

    private HashMap<Integer, ItemStack> items;
    private transient Map<String, Object> unreadableRecord;
    private transient Map<String, Object> originalRecord;

    Object storedIdentityKey() {
        return java.util.Arrays.asList(uuid, worldId,
                location == null ? null : location.getBlockX(),
                location == null ? null : location.getBlockY(),
                location == null ? null : location.getBlockZ(), time);
    }
    public boolean hasUnreadableItems() { return unreadableRecord != null; }
    private void requireReadableItems() {
        if (hasUnreadableItems()) throw new IllegalStateException("Grave inventory unavailable");
    }
    public HashMap<Integer, ItemStack> getItems() { requireReadableItems(); return items; }
    public int getExp() { requireReadableItems(); return exp; }
    private static Map<String, Object> copyRecord(Map<String, Object> source) {
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        source.forEach((key, value) -> result.put(key, copyValue(value))); return result;
    }
    private static Object copyValue(Object value) {
        if (value instanceof Map<?, ?> values) {
            Map<Object, Object> result = new java.util.LinkedHashMap<>();
            values.forEach((key, entry) -> result.put(key, copyValue(entry))); return result;
        }
        if (value instanceof java.util.Set<?> values) {
            java.util.Set<Object> result = new java.util.LinkedHashSet<>(); values.forEach(entry -> result.add(copyValue(entry))); return result;
        }
        if (value instanceof java.util.List<?> values) return values.stream().map(GravesConfig::copyValue).toList();
        if (value instanceof ItemStack item) return item.clone();
        return value;
    }


    // Set only on detached owner-prepared storage snapshots. Never serialized as a new field.
    private transient String preparedItems;
    private transient RuntimeException preparationFailure;
    private transient RuntimeException binaryPreparationFailure;
    private transient Map<Integer, Object> preparedLegacyItems;

    void prepareItemsForStorage() {
        requireReadableItems();
        try { preparedItems = InventorySerializer.encode(items); }
        catch (IOException failure) {
            binaryPreparationFailure = new java.io.UncheckedIOException("Could not prepare grave items", failure);
            try { preparedLegacyItems = PreparedLegacyItems.capture(items); }
            catch (RuntimeException legacyFailure) {
                binaryPreparationFailure.addSuppressed(legacyFailure); preparationFailure = binaryPreparationFailure;
            }
        }
        catch (RuntimeException failure) { preparationFailure = failure; }
    }

    /** Journal replay supplies the previously owner-encoded bytes; never decode items on the SQL worker. */
    void acceptPreparedSqlItems(String encoded) { preparedItems = java.util.Objects.requireNonNull(encoded); }

    String encodedItemsForStorage() {
        requireReadableItems();
        if (binaryPreparationFailure != null) throw binaryPreparationFailure;
        if (preparationFailure != null) throw preparationFailure;
        if (preparedItems != null) return preparedItems;
        // Compatibility for direct owner-context users of the legacy backend API.
        try { return InventorySerializer.encode(items); }
        catch (IOException failure) { throw new java.io.UncheckedIOException("Could not encode grave items", failure); }
    }

    Map<String, Object> preparedRecordForStorage() {
        if (preparationFailure != null) throw preparationFailure;
        if (preparedItems == null && preparedLegacyItems == null) throw new IllegalStateException("Grave items were not owner-prepared");
        Map<String, Object> record = new java.util.LinkedHashMap<>(serialize());
        record.put("==", GravesConfig.class.getName());
        return record;
    }

	private int exp;

	@Getter
	private Location location;

    /** Original UUID remains serializable while the world is unavailable. */
    @Getter
    @Setter
    private UUID worldId;

	@Getter
	private UUID uuid;

	@Getter
	private String playerName;

	@Getter
	private String deathMessage;

	@Getter
	private long time;

	@Getter
	@Setter
	private volatile boolean destroyed;

	@Getter
	@Setter
	private volatile long destroyedTime;

	@Getter
	@Setter
	private UUID displayUUID;

	@Getter
	@Setter
	private UUID interactUUID;

	/**
	 * Display type used when this grave was created. Stored as a string for config
	 * serialization stability.
	 */
	@Getter
	@Setter
	private String graveDisplayType;

	/**
	 * Full constructor.
	 *
	 * @param uuid             UUID
	 * @param playerName       Player name
	 * @param loc              Location
	 * @param items            Items
	 * @param exp              Experience
	 * @param deathMessage     Death message
	 * @param time             Time
	 * @param destroyed        Destroyed flag
	 * @param destroyedTime    Destroyed time
	 * @param displayUUID      Display entity UUID
	 * @param interactUUID     Interact entity UUID
	 * @param graveDisplayType Display type name
	 */
	public GravesConfig(UUID uuid, String playerName, Location loc, HashMap<Integer, ItemStack> items, int exp,
			String deathMessage, long time, boolean destroyed, long destroyedTime, UUID displayUUID, UUID interactUUID,
			String graveDisplayType) {
		this.uuid = uuid;
		this.location = loc;
        this.worldId = loc != null && loc.getWorld() != null ? loc.getWorld().getUID() : null;
		this.items = items != null ? items : new HashMap<Integer, ItemStack>();
		this.exp = exp;
		this.playerName = playerName;
		this.deathMessage = deathMessage;
		this.time = time;
		this.destroyed = destroyed;
		this.destroyedTime = destroyedTime;
		this.displayUUID = displayUUID;
		this.interactUUID = interactUUID;
		this.graveDisplayType = normalizeDisplayType(graveDisplayType, displayUUID);
	}

    /** Project detached input fields or the prepared snapshot without decoding any items. */
    Map<String, Object> originalRepresentation() {
        Map<String, Object> result = originalRecord != null
                ? copyRecord(originalRecord) : serialize();
        if (!hasUnreadableItems() && originalRecord != null
                && (destroyed != Boolean.parseBoolean(String.valueOf(originalRecord.get("Destroyed")))
                    || destroyedTime != NumberConversions.toLong(originalRecord.get("DestroyedTime")))) {
            // Preserve reward bytes, but never project an acknowledged live removal back to its old active state.
            result.put("Destroyed", destroyed); result.put("DestroyedTime", destroyedTime);
        }
        result.putIfAbsent("==", GravesConfig.class.getName());
        return result;
    }

	@Override
	public Map<String, Object> serialize() {
        if (hasUnreadableItems()) return copyRecord(unreadableRecord);
        if (preparationFailure != null) throw preparationFailure;
		Map<String, Object> serialized = new HashMap<String, Object>();

		serialized.put("DeathMessage", deathMessage);
		serialized.put("Time", time);
		serialized.put("UUID", uuid.toString());

		if (displayUUID != null) {
			serialized.put("DisplayUUID", displayUUID.toString());
		}
		if (interactUUID != null) {
			serialized.put("InteractUUID", interactUUID.toString());
		}

		serialized.put("PlayerName", playerName);
		serialized.put("World", worldId.toString());
		serialized.put("X", location.getBlockX());
		serialized.put("Y", location.getBlockY());
		serialized.put("Z", location.getBlockZ());
		serialized.put("EXP", exp);
		serialized.put("Destroyed", destroyed);
		serialized.put("DestroyedTime", destroyedTime);

		// New: store the display type used for this grave
		serialized.put("GraveDisplayType", graveDisplayType);

		// Prepared fallback contains no Bukkit objects; disk workers only emit plain YAML values.
        if (preparedLegacyItems != null) {
            serialized.put("Items", preparedLegacyItems); return serialized;
        }
        // New primary format
		try {
			serialized.put("ItemsEncoded", preparedItems != null ? preparedItems : InventorySerializer.encode(items));
		} catch (IOException e) {
			// Fallback: if encoding fails, write legacy format so data is not lost
			serialized.put("Items", items);
		}

		return serialized;
	}

	@SuppressWarnings("unchecked")
	public static GravesConfig deserialize(Map<String, Object> deserialize) {
		Object displayObj = deserialize.get("DisplayUUID");
		String displayStr = displayObj != null ? displayObj.toString() : null;

		Object interactObj = deserialize.get("InteractUUID");
		String interactStr = interactObj != null ? interactObj.toString() : null;

		UUID displayUUID = displayStr != null && !displayStr.isEmpty() ? UUID.fromString(displayStr) : null;
		UUID interactUUID = interactStr != null && !interactStr.isEmpty() ? UUID.fromString(interactStr) : null;

		UUID uuid = UUID.fromString(deserialize.get("UUID").toString());
		String playerName = deserialize.get("PlayerName").toString();

		UUID worldId = UUID.fromString(deserialize.get("World").toString());
        World world = Bukkit.getWorld(worldId);
		Location loc = new Location(world, NumberConversions.toInt(deserialize.get("X")),
				NumberConversions.toInt(deserialize.get("Y")), NumberConversions.toInt(deserialize.get("Z")));

		int exp = NumberConversions.toInt(deserialize.get("EXP"));
		String deathMessage = (deserialize.get("DeathMessage") != null ? deserialize.get("DeathMessage").toString()
				: "");
		long time = NumberConversions.toLong(deserialize.get("Time"));
		boolean destroyed = Boolean
				.valueOf((deserialize.get("Destroyed") != null ? deserialize.get("Destroyed").toString() : "false"));
		long destroyedTime = NumberConversions.toLong(deserialize.get("DestroyedTime"));

		// New: display type (fallback inference for older saves)
		String displayTypeStr = null;
		Object dtObj = deserialize.get("GraveDisplayType");
		if (dtObj != null) {
			displayTypeStr = dtObj.toString();
		}

		HashMap<Integer, ItemStack> items = new HashMap<Integer, ItemStack>();

		boolean unreadable = false;
        Object encodedObj = deserialize.get("ItemsEncoded");
        if (encodedObj != null) {
            try { items = InventorySerializer.decode(encodedObj.toString()); }
            catch (IOException | RuntimeException failure) { unreadable = true; }
        }
        // Fallback-only legacy records remain usable. A failed primary stays opaque: fallback completeness is unknown.
        if (!unreadable && (items == null || items.isEmpty())) {
            Object legacy = deserialize.get("Items");
            if (legacy instanceof Map<?, ?> values) {
                try {
                    HashMap<Integer, ItemStack> recovered = new HashMap<>();
                    for (var entry : values.entrySet()) recovered.put(Integer.parseInt(entry.getKey().toString()), (ItemStack) entry.getValue());
                    items = recovered;
                } catch (RuntimeException failure) { unreadable = true; }
            } else if (legacy instanceof String encoded) {
                try {
                    HashMap<Integer, ItemStack> recovered = InventorySerializer.decode(encoded);
                    items = recovered;
                }
                catch (IOException | RuntimeException failure) { unreadable = true; }
            }
        }

        GravesConfig record = new GravesConfig(uuid, playerName, loc, items, exp, deathMessage, time, destroyed, destroyedTime,
                displayUUID, interactUUID, normalizeDisplayType(displayTypeStr, displayUUID));
        record.originalRecord = PreparedLegacyItems.captureRecord(deserialize);
        if (unreadable) record.unreadableRecord = copyRecord(deserialize);
        record.setWorldId(worldId); return record;
	}

	/**
	 * Normalizes and validates a display type string. If missing or invalid,
	 * attempts to infer from stored UUIDs for backwards compatibility.
	 *
	 * @param value       Raw stored value
	 * @param displayUUID Display entity UUID
	 * @return Valid enum name
	 */
	static String normalizeDisplayType(String value, UUID displayUUID) {
		// Backwards compatibility inference
		if (value == null || value.trim().isEmpty()) {
			if (displayUUID != null) {
				return GraveDisplayType.DISPLAY_ENTITY.name();
			}
			return GraveDisplayType.PLAYER_HEAD.name();
		}

		String normalized = value.trim().toUpperCase();

		try {
			return GraveDisplayType.valueOf(normalized).name();
		} catch (Exception e) {
			// Unknown value in storage, fallback
			if (displayUUID != null) {
				return GraveDisplayType.DISPLAY_ENTITY.name();
			}
			return GraveDisplayType.PLAYER_HEAD.name();
		}
	}
}