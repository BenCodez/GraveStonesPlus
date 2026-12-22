package com.bencodez.gravestonesplus.graves;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.block.Block;
import org.bukkit.block.Chest;
import org.bukkit.block.Skull;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import com.bencodez.gravestonesplus.pluginhandles.RecoveryFee;
import org.bukkit.event.Event;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;

import com.bencodez.advancedcore.api.hologram.Hologram;
import com.bencodez.advancedcore.api.inventory.BInventory;
import com.bencodez.advancedcore.api.inventory.BInventory.ClickEvent;
import com.bencodez.advancedcore.api.inventory.BInventoryButton;
import com.bencodez.advancedcore.api.item.ItemBuilder;
import com.bencodez.advancedcore.api.messages.PlaceholderUtils;
import com.bencodez.advancedcore.api.misc.MiscUtils;
import com.bencodez.advancedcore.api.user.AdvancedCoreUser;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.events.GraveClaimEvent;
import com.bencodez.gravestonesplus.events.GraveRemoveEvent;
import com.bencodez.gravestonesplus.events.GraveRemoveReason;
import com.bencodez.gravestonesplus.storage.GravesConfig;
import com.bencodez.simpleapi.messages.MessageAPI;
import com.bencodez.simpleapi.time.ParsedDuration;

import lombok.Getter;
import lombok.Setter;

/**
 * Represents a single grave instance in the world.
 */
public class Grave {

    private final java.util.Map<java.util.concurrent.CompletableFuture<?>, Runnable> acknowledgments = new java.util.IdentityHashMap<>();
    private boolean acknowledgmentsRetired;
    private PhysicalRecreation physicalRecreation;
    private synchronized <T> boolean observeLifecycle(java.util.concurrent.CompletableFuture<T> future, T retired) {
        if (acknowledgmentsRetired || acknowledgments.size() >= 128) { future.complete(retired); return false; }
        acknowledgments.put(future, () -> future.complete(retired));
        future.whenComplete((value, failure) -> { synchronized (Grave.this) { acknowledgments.remove(future); } });
        return true;
    }
    /** Lifecycle retirement acknowledges uncertainty, without replaying or cancelling durable payouts. */
    public void retireAcknowledgments() {
        java.util.List<Runnable> pending;
        PhysicalRecreation nativeAttempt;
        synchronized (this) {
            acknowledgmentsRetired = true;
            nativeAttempt = physicalRecreation;
            if (nativeAttempt != null) nativeAttempt.retire();
            pending = java.util.List.copyOf(acknowledgments.values()); acknowledgments.clear();
        }
        if (nativeAttempt != null) nativeAttempt.marker.revokeDisplayOnOwner();
        pending.forEach(Runnable::run);
    }

	@Getter
	private final GravesConfig gravesConfig;

	@Getter
	private Hologram topHologram;

	@Getter
	private Hologram middleHologram;

	@Getter
	private Hologram bottomHologram;

	@Getter
	private Hologram glowingHologram;

	/**
	 * Scheduled expiration task for this grave.
	 */
	private ScheduledFuture<?> expirationTask;
    private long expirationGeneration;

	@Getter
	@Setter
	private long lastClick = 0;

	private final GraveStonesPlus plugin;

	@Getter
	private volatile boolean remove = false;
    private volatile boolean claimInProgress;
    private volatile java.util.concurrent.CompletableFuture<Boolean> removalAcknowledgment = java.util.concurrent.CompletableFuture.completedFuture(false);
    @Getter private volatile boolean limitPayoutPending;
    private java.lang.ref.WeakReference<Player> limitRecipient = new java.lang.ref.WeakReference<>(null);
    private volatile long expiryDeadline;
    private GraveMarkerCleanup.Ticket cleanupTicket;

	@Getter
	private volatile ItemDisplay itemDisplay;

    private static final long CHUNK_HOLD_SECONDS = 6L;
    void bindCreationDisplay(ItemDisplay display) { itemDisplay = display; }
    /** Death publication is still owned by its native frame through callback-capable chunk/tile access. */
    boolean loadCreationBlockMeta(Block block, java.util.function.BooleanSupplier current) {
        try {
            if (!current.getAsBoolean()) return false;
            block.removeMetadata("Grave", plugin);
            if (!current.getAsBoolean()) return false;
            block.setMetadata("Grave", new org.bukkit.metadata.FixedMetadataValue(plugin, this));
            if (!current.getAsBoolean()) return false;
            GraveMarkerCleanup.tagCreation(plugin, block, GraveIdentity.of(gravesConfig), current);
            return current.getAsBoolean();
        } finally { if (!current.getAsBoolean()) block.removeMetadata("Grave", plugin); }
    }

	/**
	 * Constructor.
	 *
	 * @param plugin       Plugin instance
	 * @param gravesConfig Stored grave config
	 */
	public Grave(GraveStonesPlus plugin, GravesConfig gravesConfig) {
		this.plugin = plugin;
		this.gravesConfig = gravesConfig;
        this.remove = gravesConfig.isDestroyed();
	}

	/**
	 * Sets metadata for quick lookup.
	 *
	 * @param block Block
	 */
	public void loadBlockMeta(Block block) {
		block.removeMetadata("Grave", plugin);
        block.setMetadata("Grave", new org.bukkit.metadata.FixedMetadataValue(plugin, this));
        GraveMarkerCleanup.tag(plugin, block, GraveIdentity.of(gravesConfig));
	}

	/**
	 * Calls a Bukkit event on the main thread. If called off-thread, it schedules
	 * the call for next tick.
	 *
	 * @param event Event
	 */
	private void callEventSync(final Event event) {
		if (event == null) {
			return;
		}
		if (Bukkit.isPrimaryThread()) {
			Bukkit.getPluginManager().callEvent(event);
			return;
		}
		plugin.getBukkitScheduler().runTask(plugin, () -> {
			Bukkit.getPluginManager().callEvent(event);
		});
	}

	/**
	 * Loads the chunk for this grave and releases it later.
	 *
	 * @param task If true, run chunk load in a scheduled task
	 */
	public void loadChunk(boolean task) {
        if (plugin.getBukkitScheduler().getFoliaLib().isFolia()) {
            // Folia's force-loaded flag belongs to the global region, not this
            // chunk's owner. Its location scheduler holds a chunk ticket while
            // work is pending; retain the existing six-second window that way
            // without changing persistent world force-load state.
            Runnable load = () -> {
                if (!plugin.isEnabled()) return;
                gravesConfig.getLocation().getBlock().getChunk().load(false);
                plugin.getBukkitScheduler().runTaskLater(plugin, () -> {}, CHUNK_HOLD_SECONDS,
                        gravesConfig.getLocation());
            };
            if (task) plugin.getBukkitScheduler().runTask(plugin, load, gravesConfig.getLocation());
            else load.run();
            return;
        }
        Runnable load = () -> {
            if (!plugin.isEnabled()) return;
            org.bukkit.Location location = gravesConfig.getLocation();
            org.bukkit.Chunk chunk = location.getBlock().getChunk();
            // Persistent force-load flags survive a stop or crash before the timer fires.
            // Release only the temporary ticket acquired by this call.
            if (chunk.isForceLoaded()) return;
            chunk.load(false);
            try {
                if (!chunk.addPluginChunkTicket(plugin)) return;
            } catch (NoSuchMethodError legacyApi) {
                // Pre-1.14 servers have no temporary plugin tickets.
                return;
            }
            try {
                plugin.getBukkitScheduler().runTaskLater(plugin, () -> chunk.removePluginChunkTicket(plugin),
                        CHUNK_HOLD_SECONDS, location);
            } catch (RuntimeException rejected) {
                chunk.removePluginChunkTicket(plugin);
                throw rejected;
            }
        };
        if (task) plugin.getBukkitScheduler().runTask(plugin, load, gravesConfig.getLocation());
        else load.run();
    }

	/**
	 * Gets the display type stored on this grave, falling back to global config if
	 * missing/invalid.
	 *
	 * @return Grave display type
	 */
	private GraveDisplayType getStoredDisplayTypeOrDefault() {
		try {
			String raw = gravesConfig.getGraveDisplayType();
			if (raw != null && !raw.trim().isEmpty()) {
				return GraveDisplayType.valueOf(raw.trim().toUpperCase());
			}
		} catch (Exception ignored) {
			// fall back below
		}
		return plugin.getConfigFile().getGraveDisplayTypeEnum();
	}

	/**
	 * Stores the display type on the grave config for persistence.
	 *
	 * @param type Type to store
	 */
	private void storeDisplayType(GraveDisplayType type) {
		if (type == null) {
			return;
		}
		try {
			gravesConfig.setGraveDisplayType(type.name());
		} catch (Exception ignored) {
			// best-effort
		}
	}

	/**
	 * Creates the grave marker in the world based on the stored display type.
	 */
    public void createGrave() {
        if (gravesConfig.hasUnreadableItems()) return;
        createMarkerAsync(false).whenComplete((created, failure) -> {
            if (failure != null) plugin.getLogger().warning("Grave marker creation failed; retained grave data requires reconciliation.");
        });
    }

    /** Completion is an acknowledgment of the actual region-owned marker mutation. */
    private java.util.concurrent.CompletableFuture<Boolean> createMarkerAsync(boolean repairOnly) {
        var result = new java.util.concurrent.CompletableFuture<Boolean>();
        if (!observeLifecycle(result, false)) return result;
        String identity = GraveIdentity.of(gravesConfig);
        try {
            plugin.getBukkitScheduler().runTask(plugin, () -> {
                try {
                    if (result.isDone() || !plugin.isEnabled() || remove || gravesConfig.isDestroyed()
                            || !java.util.Objects.equals(identity, GraveIdentity.of(gravesConfig))) {
                        result.complete(false); return;
                    }
                    var location = gravesConfig.getLocation();
                    if (repairOnly) {
                        var restoration = plugin.getGraveRestoration();
                        if (location == null || location.getWorld() == null || restoration == null
                                || !restoration.hasPending(identity)
                                || plugin.getGraveClaimLedger().isBlocked(identity)
                                || !location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                            result.complete(false); return;
                        }
                        long duration = GraveTimeLimit.parse(plugin.getConfigFile().getGraveTimeLimit()).getMillis();
                        long deadline = GraveDeadlines.deadline(gravesConfig.getTime(), duration);
                        if (duration > 0 && (deadline <= 0 || deadline <= System.currentTimeMillis())) {
                            result.complete(false); return;
                        }
                        Block block = location.getBlock();
                        Material material = block.getType();
                        if (!(material == Material.AIR || material == Material.CAVE_AIR || material == Material.VOID_AIR
                                || material == Material.WATER || material == Material.LAVA)
                                || GraveMarkerCleanup.hasConflictingIdentity(plugin, block, identity)) {
                            result.complete(false); return;
                        }
                    } else loadChunk(false);
                    GraveDisplayType type = getStoredDisplayTypeOrDefault();
                    storeDisplayType(type);
                    Block block = location.getBlock();
                    switch (type) {
                        case CHEST -> {
                            setMarkerType(block, Material.CHEST, repairOnly);
                            if (block.getState() instanceof Chest chest) {
                                chest.setCustomName(MessageAPI.colorize("&3" + gravesConfig.getPlayerName() + "'s Grave"));
                                chest.update(true);
                            }
                        }
                        case DISPLAY_ENTITY -> {
                            itemDisplay = plugin.getGraveDisplayEntityHandler().createDisplay(this);
                            if (itemDisplay != null) {
                                gravesConfig.setDisplayUUID(itemDisplay.getUniqueId());
                                itemDisplay.getPersistentDataContainer().set(plugin.getKey(), PersistentDataType.INTEGER, 1);
                                itemDisplay.getPersistentDataContainer().set(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING, identity);
                            }
                            setMarkerType(block, Material.BARRIER, repairOnly);
                        }
                        case PLAYER_HEAD -> {
                            setMarkerType(block, Material.PLAYER_HEAD, repairOnly);
                            if (block.getState() instanceof Skull skull) {
                                GraveProfiles.decorate(skull, GraveProfiles.lookup(gravesConfig.getUuid())); skull.update();
                            }
                        }
                    }
                    loadBlockMeta(block);
                    result.complete(true);
                } catch (RuntimeException failure) { result.completeExceptionally(failure); }
            }, gravesConfig.getLocation());
        } catch (RuntimeException rejected) { result.completeExceptionally(rejected); }
        return result;
    }

    private void setMarkerType(Block block, Material type, boolean repairOnly) {
        if (repairOnly) block.setType(type, false); else block.setType(type);
    }

    /** Legacy untagged records are repaired after discovery, never guessed before SQL admission. */
    public java.util.concurrent.CompletableFuture<Boolean> repairMissingMarkerAsync() {
        return createMarkerAsync(true).copy();
    }

	/**
	 * Removes the world marker block (legacy method name kept).
	 */
	public void removeSkull() {
        String identity = GraveIdentity.of(gravesConfig);
        if (identity == null) return;
        boolean retired = remove || gravesConfig.isDestroyed();
		plugin.getBukkitScheduler().runTask(plugin, new Runnable() {

			@Override
            public void run() {
                var storage = plugin.getStorageManager();
                if (!identity.equals(GraveIdentity.of(gravesConfig))
                        || retired && !remove && !gravesConfig.isDestroyed()
                        || storage != null && storage.isRecreationPending(identity)) return;
				Location target = gravesConfig.getLocation();
                if (target.getWorld() == null || !target.getWorld().isChunkLoaded(
                        target.getBlockX() >> 4, target.getBlockZ() >> 4)) return;
                Block block = target.getBlock();
                boolean owns = block.getMetadata("Grave").stream()
                        .anyMatch(entry -> entry.getOwningPlugin() == plugin && entry.value() == Grave.this);
                if (!owns || !isValid() || GraveMarkerCleanup.hasConflictingIdentity(plugin, block, identity)) return;
                var key = GraveMarkerCleanup.positionKey(plugin, block);
                var tags = block.getChunk().getPersistentDataContainer();
                if (block.getState() instanceof org.bukkit.block.TileState tile) {
                    if (!identity.equals(tile.getPersistentDataContainer().get(GraveMarkerCleanup.identityKey(plugin),
                            org.bukkit.persistence.PersistentDataType.STRING))) return;
                } else if (!identity.equals(tags.get(key, org.bukkit.persistence.PersistentDataType.STRING))) return;
                block.removeMetadata("Grave", plugin);
                tags.remove(key);
                block.setType(Material.AIR);
			}
		}, gravesConfig.getLocation());
	}

	/**
	 * Checks ownership.
	 *
	 * @param player Player
	 * @return True if owner
	 */
	public boolean isOwner(Player player) {
		return gravesConfig.getUuid().equals(player.getUniqueId());
	}

	/**
	 * Click message handler.
	 *
	 * @param player Player
	 */
	public void onClick(Player player) {
		HashMap<String, String> placeholders = new HashMap<String, String>();
		placeholders.put("player", gravesConfig.getPlayerName());
		placeholders.put("time", "" + new Date(gravesConfig.getTime()));
		placeholders.put("reason", gravesConfig.getDeathMessage());
		player.sendMessage(MessageAPI.colorize(
				PlaceholderUtils.replacePlaceHolder(plugin.getConfigFile().getFormatClickMessage(), placeholders)));
	}

	/**
	 * Removes nearby hologram entities associated with the grave.
	 */
    public void removeHologramsAround() {
        try {
            removeHologram();
            Location center = gravesConfig.getLocation().getBlock().getLocation().clone().add(.5, 0, .5);
            String identity = GraveIdentity.of(gravesConfig);
            // Spigot can publish the chunk before its saved entities are visible to
            // nearby queries. Load the marker chunk's entities before replacing lines.
            if (!plugin.getBukkitScheduler().getFoliaLib().isFolia()) {
                center.getBlock().getChunk().getEntities();
            }
            for (Entity entity : center.getWorld().getNearbyEntities(center, 1, 3, 1)) {
                // Nearby entities can straddle region boundaries. Inspect and remove on their owner.
                plugin.getBukkitScheduler().runTask(plugin, () -> reconcileSurvivingHologram(entity, center, identity), entity);
            }
        } catch (Exception failure) { plugin.debug(failure); }
    }

    private void reconcileSurvivingHologram(Entity entity, Location center, String identity) {
        if (!plugin.isEnabled()) return;
        var storage = plugin.getStorageManager();
        if (storage != null && storage.isRecreationPending(identity)) return;
        boolean display = "ITEM_DISPLAY".equals(entity.getType().name());
        if (entity.getType() != EntityType.ARMOR_STAND && !display) return;
        // Restoration may adopt this display after scheduling nearby cleanup. Recheck at
        // execution, including a live successor's adoption of the same physical display.
        if (display && ((!remove && !gravesConfig.isDestroyed() && entity == itemDisplay)
                || plugin.activeGraveSnapshot().stream().anyMatch(grave -> !grave.isRemove()
                        && !grave.getGravesConfig().isDestroyed() && entity == grave.getItemDisplay()))) return;
        var data = entity.getPersistentDataContainer();
        String tagged = data.get(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING);
        if (identity.equals(tagged)) { entity.remove(); return; }
        // Upgrade only the old plugin-tagged stands at the four exact native hologram positions.
        // Never adopt a successor identity or an arbitrary nearby/untagged entity.
        if (tagged != null || entity.getType() != EntityType.ARMOR_STAND
                || !Integer.valueOf(1).equals(data.get(plugin.getKey(), PersistentDataType.INTEGER))) return;
        Location actual = entity.getLocation();
        if (actual == null || actual.getWorld() != center.getWorld()
                || Math.abs(actual.getX() - center.getX()) > 0.000001
                || Math.abs(actual.getZ() - center.getZ()) > 0.000001) return;
        double y = actual.getY() - center.getY();
        if (Math.abs(y - 1.5) > 0.000001 && Math.abs(y - 1.25) > 0.000001
                && Math.abs(y - 1) > 0.000001 && Math.abs(y + 2) > 0.000001) return;
        // The matching position is in this entity's chunk. Revalidate current marker ownership
        // after scheduler admission so an old callback cannot adopt a replacement grave's stands.
        if (remove || gravesConfig.isDestroyed() || !center.getWorld().isChunkLoaded(center.getBlockX() >> 4, center.getBlockZ() >> 4)) return;
        boolean current = center.getBlock().getMetadata("Grave").stream()
                .anyMatch(value -> value.getOwningPlugin() == plugin && value.value() == this);
        if (!current) return;
        data.set(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING, identity);
        entity.remove();
    }

	/**
	 * Creates the hologram lines above the grave.
	 */
	public void createHologram() {
		if (plugin.getConfigFile().isDisableArmorStands()) {
			return;
		}
		Location hologramLocation = gravesConfig.getLocation().getBlock().getLocation().clone().add(.5, 0, .5);

		HashMap<String, String> placeholders = new HashMap<String, String>();
		placeholders.put("player", gravesConfig.getPlayerName());
		placeholders.put("time", "" + new Date(gravesConfig.getTime()));
		placeholders.put("reason", gravesConfig.getDeathMessage());

		if (topHologram != null) {
			releaseHologram(topHologram);
		}
		topHologram = newManagedHologram(hologramLocation.add(0, 1.5, 0),
				PlaceholderUtils.replacePlaceHolder(plugin.getConfigFile().getFormatGraveTop(), placeholders), true,
				false);

		if (middleHologram != null) {
			releaseHologram(middleHologram);
		}
		middleHologram = newManagedHologram(hologramLocation.subtract(0, .25, 0),
				PlaceholderUtils.replacePlaceHolder(plugin.getConfigFile().getFormatGraveMiddle(), placeholders), true,
				false);

		if (bottomHologram != null) {
			releaseHologram(bottomHologram);
		}
		bottomHologram = newManagedHologram(hologramLocation.subtract(0, .25, 0),
				PlaceholderUtils.replacePlaceHolder(plugin.getConfigFile().getFormatGraveBottom(), placeholders), true,
				false);

        for (Hologram hologram : new Hologram[] { topHologram, middleHologram, bottomHologram }) if (hologram != null)
            tagHologram(hologram, 0);
		checkGlowing();
	}

    /** AdvancedCore may defer entity construction; tag only once the actual entity exists. */
    void tagHologram(Hologram hologram, int attempt) {
        if (hologram == null || !plugin.isEnabled()) return;
        org.bukkit.entity.ArmorStand stand = hologram.getArmorStand();
        boolean retired = remove || gravesConfig.isDestroyed() || hologram != topHologram && hologram != middleHologram
                && hologram != bottomHologram && hologram != glowingHologram;
        if (retired) releaseHologram(hologram);
        if (stand != null) {
            if (!retired) stand.getPersistentDataContainer().set(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING, GraveIdentity.of(gravesConfig));
        } else if (attempt < 5) plugin.getBukkitScheduler().runTaskLater(plugin, () -> tagHologram(hologram, attempt + 1), 1L, gravesConfig.getLocation());
    }
    private void tagDisplay() {
        if (itemDisplay != null) itemDisplay.getPersistentDataContainer().set(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING, GraveIdentity.of(gravesConfig));
    }

	/**
	 * Removes the hologram for this grave.
	 */
	public void removeHologram() {
		if (topHologram != null) {
			releaseHologram(topHologram);
			topHologram = null;
		}
		if (middleHologram != null) {
			releaseHologram(middleHologram);
			middleHologram = null;
		}
		if (bottomHologram != null) {
			releaseHologram(bottomHologram);
			bottomHologram = null;
		}
		if (glowingHologram != null) {
			releaseHologram(glowingHologram);
			glowingHologram = null;
		}
	}

    /** All grave wrappers share AC's mutable registry; world work remains on the grave owner. */
    private Hologram newManagedHologram(Location location, String name, boolean marker, boolean glowing) {
        synchronized (plugin.getHologramHandler()) {
            return new Hologram(location, name, marker, glowing, plugin.getKey(), 1, "Grave", this);
        }
    }

    /** AC kill() uses a global sync handoff; unregister separately from entity-owned removal. */
    private void releaseHologram(Hologram hologram) {
        synchronized (plugin.getHologramHandler()) { plugin.getHologramHandler().remove(hologram, false); }
        org.bukkit.entity.ArmorStand stand = hologram.getArmorStand();
        if (stand != null) {
            try { plugin.getBukkitScheduler().runTask(plugin, stand::remove, stand); }
            catch (RuntimeException rejected) { plugin.debug(rejected); } // Exact PDC cleanup remains journaled.
        }
    }

	/**
	 * Checks if the grave marker is valid based on its stored display type.
	 *
	 * @return True if valid
	 */
	public boolean isValid() {
		GraveDisplayType type = getStoredDisplayTypeOrDefault();

		switch (type) {
		case CHEST:
			return gravesConfig.getLocation().getBlock().getType().equals(Material.CHEST);
		case DISPLAY_ENTITY:
			return gravesConfig.getLocation().getBlock().getType().equals(Material.BARRIER);
		case PLAYER_HEAD:
			return gravesConfig.getLocation().getBlock().getType().equals(Material.PLAYER_HEAD);
		default:
			return false;
		}
	}

    /** Describe retained positions without resolving or loading an unavailable world. */
    public String getLocationDescription() {
        Location loc = gravesConfig.getLocation();
        if (loc == null) return "location unavailable";
        org.bukkit.World world = loc.getWorld();
        String name = world == null ? "world unavailable"
                + (gravesConfig.getWorldId() == null ? "" : " [" + gravesConfig.getWorldId() + "]") : world.getName();
        return name + " (" + loc.getBlockX() + "," + loc.getBlockY() + "," + loc.getBlockZ() + ")";
    }

    public String getGraveMessage() {
        return "Location: " + getLocationDescription() + " Time of death: " + new Date(gravesConfig.getTime());
    }

	public String getNavigationMessage(Player player) {
		Location target = gravesConfig.getLocation();
		if (target == null || target.getWorld() == null) return "world unavailable";
        target = target.clone();
        Location source = player.getLocation();
        if (source != null) source = source.clone();
        if (source == null || source.getWorld() == null || !source.getWorld().getUID().equals(target.getWorld().getUID()))
            return "world " + target.getWorld().getName() + " (different world)";
		double dx = target.getX() - source.getX(), dz = target.getZ() - source.getZ();
		String vertical = target.getY() > source.getY() ? "above" : target.getY() < source.getY() ? "below" : "level";
		return target.getWorld().getName() + ", " + Math.round(Math.sqrt(dx * dx + dz * dz)) + " blocks, " + vertical;
	}

	public boolean isOwner(String player) {
		return gravesConfig.getPlayerName().equalsIgnoreCase(player);
	}

	/**
	 * Removes the grave with a reason, firing {@link GraveRemoveEvent}.
	 *
	 * @param reason Removal reason
	 */
    public void removeGrave(final GraveRemoveReason reason) {
        if (gravesConfig.hasUnreadableItems()) return;
        if (reason == GraveRemoveReason.LIMIT_REACHED && !plugin.isLiveGrave(this)
                && plugin.getGraveRestoration() != null
                && plugin.getGraveRestoration().hasPending(GraveIdentity.of(gravesConfig))) {
            plugin.getGraveRestoration().requestLimitRemoval(this, false);
            return;
        }
        // Existing Bukkit callers observe the cancellable state transition before
        // returning. Folia's global thread is not the grave region owner.
        if (Bukkit.isPrimaryThread() && !plugin.getBukkitScheduler().getFoliaLib().isFolia()) {
            if (removeState(reason, () -> true))
                scheduleMarkerCleanup();
            return;
        }
        plugin.getBukkitScheduler().runTask(plugin, () -> removeOwned(reason), gravesConfig.getLocation());
    }
    private void removeOwned(GraveRemoveReason reason) {
        if (removeState(reason, () -> true)) cleanupMarker();
    }
    /** Admit player authority on the actor owner; dispatch grave events on the marker owner. */
    public void removeByPlayer(Player player, GraveRemoveReason reason) {
        if (player == null) return;
        plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (!plugin.isEnabled() || !player.isOnline() || !plugin.isLiveGrave(this)
                    || (!isOwner(player) && !canAdminister(player))) return;
            // Like recreation, player authority is admitted immediately before
            // the region handoff. Do not read a distant Player from that region.
            plugin.getBukkitScheduler().runTask(plugin, () -> {
                if (!removeState(reason, () -> plugin.isEnabled() && plugin.isLiveGrave(this))) return;
                cleanupMarker();
                removalAcknowledgment.whenComplete((saved, failure) -> {
                    if (failure != null || !Boolean.TRUE.equals(saved)) return;
                    try {
                        plugin.getBukkitScheduler().runTask(plugin, () -> {
                            if (plugin.isEnabled() && player.isOnline())
                                player.sendMessage(MessageAPI.colorize("&cGrave removed"));
                        }, player);
                    } catch (RuntimeException retired) {
                        // Feedback cannot undo the acknowledged storage transition.
                        plugin.debug("Grave removal feedback could not be scheduled.");
                    }
                });
            }, gravesConfig.getLocation());
        }, player);
    }
    /** Internal two-phase limit preparation. No old-grave/native effect precedes new capture acceptance. */
    LimitPreparation prepareDeathLimit(Player recipient, boolean drop) {
        synchronized (this) {
            if (remove || claimInProgress || limitPayoutPending || !plugin.isEnabled()) return null;
            claimInProgress = true;
        }
        FeatureIO.Actor nativeOwner = plugin.getFeatureIO().retainActor();
        if (nativeOwner == null) { synchronized (this) { claimInProgress = false; } return null; }
        GraveMarkerCleanup.Ticket cleanup = null;
        com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sql = null;
        GraveClaimLedger.LimitPublication payout = null;
        boolean transferred = false;
        long plannedDestroyedAt = System.currentTimeMillis();
        try {
            if (drop) {
                String evidence = GraveClaimLedger.evidence(com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig));
                payout = plugin.getGraveClaimLedger().prepareLimit(GraveIdentity.of(gravesConfig), gravesConfig.getUuid(), evidence);
                if (payout == null) return null;
            } else {
                var cleanups = plugin.getMarkerCleanup();
                if (cleanups != null && (cleanup = cleanups.prepare(gravesConfig)) == null) return null;
                var storage = plugin.getStorageManager();
                if (storage != null && storage.isMySQL()) {
                    var snapshot = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig);
                    snapshot.setDestroyed(true); snapshot.setDestroyedTime(plannedDestroyedAt);
                    sql = storage.reserveSqlTransition(com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Kind.REMOVE, snapshot, true);
                    if (sql == null) return null;
                }
            }
            var result = new LimitPreparation(recipient, cleanup, sql, payout, plannedDestroyedAt, nativeOwner);
            if (!plugin.registerRecreationAttempt(result)) return null;
            result.registered = true; transferred = true; return result;
        } finally {
            // Ownership is transferred only by a registered preparation.
            // The registered instance retains these resources through capture acceptance.
            if (!transferred) {
                synchronized (this) { claimInProgress = false; }
                try { if (cleanup != null) cleanup.close(); if (sql != null) sql.close(); if (payout != null) payout.close(); }
                finally { nativeOwner.close(); }
            }
        }
    }
    final class LimitPreparation implements Runnable, AutoCloseable {
        final Player recipient;
        final com.bencodez.gravestonesplus.storage.GraveStorageManager storageOwner = plugin.getStorageManager();
        final FeatureIO diskOwner = plugin.getFeatureIO();
        final GraveMarkerCleanup.Ticket cleanup;
        final com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sql;
        final GraveClaimLedger.LimitPublication payout;
        boolean registered, used, running, transitionStarted;
        final FeatureIO.Actor nativeOwner;
        volatile boolean retired;
        final long destroyedAt;
        LimitPreparation(Player recipient, GraveMarkerCleanup.Ticket cleanup,
                com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sql, GraveClaimLedger.LimitPublication payout, long destroyedAt, FeatureIO.Actor nativeOwner) {
            this.nativeOwner = nativeOwner;
            this.destroyedAt = destroyedAt;
            this.recipient = recipient; this.cleanup = cleanup; this.sql = sql; this.payout = payout;
        }
        boolean active() { return !retired && plugin.isEnabled() && plugin.getStorageManager() == storageOwner
                && plugin.getFeatureIO() == diskOwner && !remove && !gravesConfig.isDestroyed(); }
        void commit() {
            synchronized (Grave.this) { if (used || !active()) { close(); return; } used = true; }
            if (payout != null) {
                limitRecipient = new java.lang.ref.WeakReference<>(recipient);
                try { payout.commit().whenComplete((saved, failure) -> {
                    if (failure == null && Boolean.TRUE.equals(saved) && active()) {
                        limitPayoutPending = true; plugin.getGraveRestoration().retainLimit(Grave.this);
                    }
                    synchronized (Grave.this) { claimInProgress = false; }
                    plugin.unregisterRecreationAttempt(this);
                    if (limitPayoutPending && active()) plugin.getGraveRestoration().retry();
                }); } finally { nativeOwner.close(); }
            } else {
                try { plugin.getBukkitScheduler().runTask(plugin, () -> {
                    synchronized (Grave.this) { if (!active()) { close(); return; } running = true; }
                    boolean removed = false;
                    try { removed = removeState(GraveRemoveReason.LIMIT_REACHED, this::active, this); if (removed && !retired) cleanupMarker(); }
                    finally {
                        synchronized (Grave.this) { running = false; }
                        if (!removed) closeUnused(); nativeOwner.close(); plugin.unregisterRecreationAttempt(this);
                    }
                }, gravesConfig.getLocation()); }
                catch (RuntimeException rejected) { closeUnused(); plugin.unregisterRecreationAttempt(this); }
            }
        }
        void beginTransition() {
            // No native/plugin callback occurs while consuming these original disk admissions.
            transitionStarted = true;
            try { if (sql != null) sql.commit(); if (cleanup != null) cleanup.commit(); }
            finally { if (sql != null) sql.close(); if (cleanup != null) cleanup.close(); }
        }
        private void closeUnused() {
            synchronized (Grave.this) { retired = true; claimInProgress = false; }
            try { synchronized (Grave.this) {
                if (!transitionStarted) { if (cleanup != null) cleanup.close(); if (sql != null) sql.close(); if (payout != null) payout.close(); }
            } } finally { synchronized (Grave.this) { if (!running) nativeOwner.close(); } }
        }
        @Override public void run() { close(); }
        @Override public void close() { closeUnused(); if (registered) plugin.unregisterRecreationAttempt(this); }
    }
    private synchronized boolean removeState(GraveRemoveReason reason, java.util.function.BooleanSupplier authorized) {
        return removeState(reason, authorized, null);
    }
    private synchronized boolean removeState(GraveRemoveReason reason, java.util.function.BooleanSupplier authorized, LimitPreparation prepared) {
        if (remove || claimInProgress && prepared == null || !expirationEligible(reason) || !authorized.getAsBoolean()) return false;
        GraveMarkerCleanup cleanup = plugin.getMarkerCleanup();
        GraveMarkerCleanup.Ticket ticket = prepared != null ? prepared.cleanup : cleanup == null ? null : cleanup.prepare(gravesConfig);
        if (cleanup != null && ticket == null) {
            if (reason == GraveRemoveReason.EXPIRED) retryExpiration(expiryDeadline);
            return false;
        }
        long expiringDeadline = expiryDeadline;
        GraveRemoveEvent event = new GraveRemoveEvent(this, reason == null ? GraveRemoveReason.MANUAL_REMOVE : reason);
        try { Bukkit.getPluginManager().callEvent(event); }
        catch (RuntimeException failure) { if (ticket != null) ticket.close(); throw failure; }
        if (event.isCancelled()) {
            if (ticket != null) ticket.close();
            if (reason == GraveRemoveReason.EXPIRED && expiryDeadline == expiringDeadline
                    && expiringDeadline <= System.currentTimeMillis()) expiryDeadline = 0;
            return false;
        }
        if (claimInProgress && prepared == null || remove || !expirationEligible(reason) || !authorized.getAsBoolean()) { if (ticket != null) ticket.close(); return false; }
        long destroyedAt = prepared == null ? System.currentTimeMillis() : prepared.destroyedAt;
        com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sql = prepared == null ? null : prepared.sql;
        var storage = plugin.getStorageManager();
        if (prepared == null && storage != null && storage.isMySQL()) {
            try {
                var removed = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig);
                removed.setDestroyed(true); removed.setDestroyedTime(destroyedAt);
                sql = storage.reserveSqlTransition(com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Kind.REMOVE, removed, true);
            } catch (RuntimeException rejected) { /* A failed capture is a pre-mutation rejection. */ }
            catch (Error fatal) { if (ticket != null) ticket.close(); throw fatal; }
            if (sql == null) {
                if (ticket != null) ticket.close();
                if (reason == GraveRemoveReason.EXPIRED) retryExpiration(expiringDeadline);
                return false;
            }
        }
        var confirmed = new java.util.concurrent.CompletableFuture<Boolean>();
        removalAcknowledgment = confirmed;
        try {
        if (prepared != null) prepared.beginTransition();
        cleanupTicket = ticket;
        if (prepared != null) claimInProgress = false;
        remove = true; gravesConfig.setDestroyed(true); gravesConfig.setDestroyedTime(destroyedAt);
        plugin.getGraveNavigation().invalidate(GraveIdentity.of(gravesConfig));
        plugin.getTrustedGraveAccessStore().revokeForGraveAsync(GraveIdentity.of(gravesConfig));
        if (limitPayoutPending) {
            limitPayoutPending = false; limitRecipient.clear();
            plugin.getGraveClaimLedger().cancelQueuedLimit(GraveIdentity.of(gravesConfig));
        }
        removeTimer();
        if (sql == null) { plugin.removeGrave(this); confirmed.complete(true); }
        else plugin.removeGrave(this, sql).whenComplete((saved, failure) -> {
            if (failure != null || !Boolean.TRUE.equals(saved)) plugin.getLogger().severe("Grave removal remains held for SQL reconciliation.");
            if (failure == null) confirmed.complete(saved); else confirmed.completeExceptionally(failure);
        });
        return true;
        } catch (RuntimeException | Error failure) { confirmed.completeExceptionally(failure); throw failure; }
        finally { if (sql != null) sql.close(); }
    }
    /** Admission pressure is transient; retry one current deadline without retaining a queue of tasks. */
    private synchronized void retryExpiration(long deadline) {
        if (!plugin.isEnabled() || remove || gravesConfig.isDestroyed() || deadline <= 0 || expiryDeadline != deadline) return;
        removeTimer();
        long generation = expirationGeneration;
        expirationTask = plugin.getTimer().schedule(() -> {
            plugin.getBukkitScheduler().runTask(plugin, () -> {
                synchronized (Grave.this) {
                    if (!plugin.isEnabled() || generation != expirationGeneration || deadline != expiryDeadline
                            || remove || gravesConfig.isDestroyed()) return;
                    removeOwned(GraveRemoveReason.EXPIRED);
                }
            }, gravesConfig.getLocation());
        }, 5L, TimeUnit.SECONDS);
    }
    private boolean expirationEligible(GraveRemoveReason reason) {
        if (reason != GraveRemoveReason.EXPIRED) return true;
        var restoration = plugin.getGraveRestoration();
        return (restoration == null || !restoration.isConflicted(GraveIdentity.of(gravesConfig)))
                && expiryDeadline > 0 && expiryDeadline <= System.currentTimeMillis();
    }
    public java.util.concurrent.CompletableFuture<Boolean> grantHelper(Player owner, java.util.UUID helper,
            TrustedGraveAccess.Kind kind, long expiresAt) {
        synchronized (plugin.getTrustedGraveAccessStore()) {
            if (owner == null || !owner.isOnline() || !isOwner(owner) || !owner.hasPermission("GraveStonesPlus.Trust")
                    || !plugin.isLiveGrave(this)) return java.util.concurrent.CompletableFuture.completedFuture(false);
            return plugin.getTrustedGraveAccessStore().grantAsync(GraveIdentity.of(gravesConfig), helper, kind, expiresAt);
        }
    }

    public java.util.concurrent.CompletableFuture<Boolean> revokeHelper(Player owner, java.util.UUID helper,
            TrustedGraveAccess.Kind kind) {
        synchronized (plugin.getTrustedGraveAccessStore()) {
            if (owner == null || !owner.isOnline() || !isOwner(owner) || !owner.hasPermission("GraveStonesPlus.Trust.Revoke")
                    || !plugin.isLiveGrave(this)) return java.util.concurrent.CompletableFuture.completedFuture(false);
            return plugin.getTrustedGraveAccessStore().revokeAsync(GraveIdentity.of(gravesConfig), helper, kind);
        }
    }

	/**
	 * Removes the grave using {@link GraveRemoveReason#MANUAL_REMOVE}.
	 */
	@Deprecated
	public void removeGrave() {
		removeGrave(GraveRemoveReason.MANUAL_REMOVE);
	}

	/**
	 * Schedule the grave expiration task using the shared scheduler.
	 *
	 * @param duration the configured grave lifetime
	 */
	private void schedule(ParsedDuration duration) {
		if (duration == null) {
			return;
		}

		final long durationMillis = duration.getMillis();
		long deathTime = gravesConfig.getTime();
		long expireTime = GraveDeadlines.deadline(deathTime, durationMillis);
        if (expireTime <= 0) {
            plugin.debug("Invalid grave expiry deadline; retaining the existing expiry schedule.");
            return;
        }
        expiryDeadline = expireTime;
        if (expirationTask != null && !expirationTask.isDone()) expirationTask.cancel(false);
		long delay = expireTime - System.currentTimeMillis();

		if (delay <= 0) {
			removeGrave(GraveRemoveReason.EXPIRED);
			return;
		}

		expirationTask = plugin.getTimer().schedule(new Runnable() {

			@Override
			public void run() {
				long currentExpireTime = expiryDeadline;
				if (currentExpireTime > 0 && currentExpireTime <= System.currentTimeMillis()) {
					removeGrave(GraveRemoveReason.EXPIRED);
				}
			}
		}, delay + 500L, TimeUnit.MILLISECONDS);
	}

	/**
	 * Legacy support for minute-based grave time limits.
	 *
	 * @param timeLimit the time limit in minutes
	 */
	public void checkTimeLimit(int timeLimit) {
		if (timeLimit <= 0) {
            removeTimer(); expiryDeadline = 0;
			return;
		}

		checkTimeLimit(ParsedDuration.parse(timeLimit + "", TimeUnit.MINUTES));
	}

	/**
	 * Checks the configured grave time limit and removes or schedules the grave.
	 *
	 * @param timeLimitRaw the configured time limit value, supporting either legacy
	 *                     minute values such as {@code 30} or duration values such
	 *                     as {@code 30m}, {@code 2h}, or {@code 7d}
	 */
	public void checkTimeLimit(String timeLimitRaw) {
        final ParsedDuration replacement;
        try { replacement = GraveTimeLimit.parse(timeLimitRaw); }
        catch (RuntimeException invalid) {
            plugin.debug("Invalid grave time limit; retaining the existing expiry schedule.");
            return;
        }
        checkTimeLimit(replacement);
    }

	/**
	 * Checks the configured grave time limit using a parsed duration and removes or
	 * schedules the grave.
	 *
	 * @param timeLimit the parsed duration
	 */
	public void checkTimeLimit(ParsedDuration timeLimit) {
		if (timeLimit == null) {
            removeTimer(); expiryDeadline = 0;
			return;
		}

		long durationMillis = timeLimit.getMillis();
		if (durationMillis <= 0) {
            removeTimer(); expiryDeadline = 0;
			return;
		}

		long deathTime = gravesConfig.getTime();
		long expireTime = GraveDeadlines.deadline(deathTime, durationMillis);
        if (expireTime <= 0) {
            plugin.debug("Invalid grave expiry deadline; retaining the existing expiry schedule.");
            return;
        }
        expiryDeadline = expireTime;

		if (expireTime > 0 && expireTime <= System.currentTimeMillis()) {
			removeGrave(GraveRemoveReason.EXPIRED);
		} else {
			schedule(timeLimit);
		}
	}

    public long getExpiryDeadline() { return expiryDeadline; }

    /** Render on the viewer's entity owner; navigation lore snapshots their current position. */
    public BInventoryButton getNavigationGUIItem(Player viewer) { return guiItem(true, viewer); }
    public BInventoryButton getGUIItem() { return guiItem(false, null); }
    /** Compatibility entry point on the grave region. Use the restoration index for retries. */
    public boolean recoverMissingMarker() {
        if (remove || gravesConfig.isDestroyed()) return false;
        if (isValid()) return true;
        Material material = gravesConfig.getLocation().getBlock().getType();
        if (material != Material.AIR && material != Material.CAVE_AIR && material != Material.VOID_AIR
                && material != Material.WATER && material != Material.LAVA) return false;
        var restoration = plugin.getGraveRestoration();
        if (restoration == null) return false;
        restoration.retainMarkerRepair(this);
        if (!restoration.hasPending(GraveIdentity.of(gravesConfig))) return false;
        restoration.retry();
        return true;
    }

    private String menuText(String key, String fallback) {
        org.bukkit.configuration.ConfigurationSection data = plugin.getConfigFile().getData();
        return data == null ? fallback : data.getString("Format.Menu." + key, fallback);
    }

    private ItemBuilder recoveryMenuIcon() {
        return plugin.getConfigFile().getGraveDisplayTypeEnum() == GraveDisplayType.CHEST
                ? new ItemBuilder(Material.CHEST)
                : GraveProfiles.icon(gravesConfig.getUuid());
    }
    private BInventoryButton guiItem(boolean navigation, Player menuViewer) {
		BInventoryButton b = new BInventoryButton(
                recoveryMenuIcon()
						.setName("&3&l" + gravesConfig.getPlayerName())
						.addLoreLine(menuText("Location", "&3Location: ") + getLocationDescription())
						.addLoreLine(menuText("Died", "&3Time of death: ") + new Date(gravesConfig.getTime()))
						.addLoreLine(navigation ? menuText("Navigate", "&bClick to select compass; right click to recover nearby") : menuText("Teleport", "&bClick to Teleport")).addLoreLine(menuText("Remove", "&4Shift right click to remove"))
						.addLoreLine(menuText("Preview", "&cShift left click to view items"))
                        .addLoreLine(navigation ? "&7" + getNavigationMessage(menuViewer) : "")) {

            @Override
            public void onClick(ClickEvent clickEvent) {
                Grave grave = (Grave) getData("grave");
                Player viewer = clickEvent.getPlayer();
                ClickType click = clickEvent.getClick();
                // BInventory clicks are asynchronous by default. Only immutable
                // click intent crosses this hop; authorization and player reads wait.
                plugin.getBukkitScheduler().runTask(plugin, () -> {
                    if (!plugin.isEnabled() || !viewer.isOnline()) return;
                    if (!plugin.isLiveGrave(grave) || (!plugin.canTrack(grave, viewer) && !canAdminister(viewer))) {
                        viewer.sendMessage(MessageAPI.colorize("&cThat grave is no longer accessible.")); return;
                    }
                    if (click == ClickType.SHIFT_RIGHT) {
                        if (!grave.isOwner(viewer) && !canAdminister(viewer)) {
                            viewer.sendMessage(MessageAPI.colorize("&cOnly the grave owner can remove this grave.")); return;
                        }
                        grave.removeByPlayer(viewer, GraveRemoveReason.MANUAL_REMOVE);
                    } else if (click == ClickType.SHIFT_LEFT) {
                        if (!grave.canViewContents(viewer)) {
                            viewer.sendMessage(MessageAPI.colorize("&cYou can track this grave but cannot recover its contents.")); return;
                        }
                        grave.openGUIWithItems(viewer);
                    } else if (navigation) {
                        if (click == ClickType.RIGHT) {
                            if (!viewer.hasPermission("GraveStonesPlus.ClaimGrave")) {
                                viewer.sendMessage(MessageAPI.colorize("&cYou don't have permission to claim graves.")); return;
                            }
                            double distance = grave.getDistance(viewer);
                            if (distance >= 0 && distance < plugin.getConfigFile().getGraveClaimDistance()) grave.claimNearby(viewer);
                            else viewer.sendMessage("\u00a7cMove near the grave to recover it.");
                        } else {
                            if (!viewer.hasPermission("GraveStonesPlus.Compass")) {
                                viewer.sendMessage(MessageAPI.colorize("&cYou don't have permission to use compasses.")); return;
                            }
                            grave.giveCompass(viewer);
                        }
                    } else if (grave.isOwner(viewer) || canAdminister(viewer)) {
                        Location destination = grave.getGravesConfig().getLocation().clone().add(0, 1, 0);
                        if (plugin.getBukkitScheduler().getFoliaLib().isFolia())
                            plugin.getBukkitScheduler().getFoliaLib().getImpl().teleportAsync(viewer, destination);
                        else viewer.teleport(destination);
                    }
                }, viewer);
            }
		};
		b.addData("grave", this);
		return b;
	}

	public BInventoryButton getGUIItemBroken() {
		BInventoryButton b = new BInventoryButton(
                recoveryMenuIcon()
						.setName("&3&l" + gravesConfig.getPlayerName())
						.addLoreLine(menuText("Location", "&3Location: ") + getLocationDescription())
						.addLoreLine(menuText("Died", "&3Time of death: ") + new Date(gravesConfig.getTime()))
						.addLoreLine(menuText("Teleport", "&bClick to Teleport")).addLoreLine(menuText("Restore", "&4Shift right click to create"))
						.addLoreLine(menuText("Preview", "&cShift left click to view items"))
						.addLoreLine(menuText("Removed", "&aTime of removal: ") + new Date(gravesConfig.getDestroyedTime()))) {

			@Override
			public void onClick(ClickEvent clickEvent) {
				Grave grave = (Grave) getData("grave");
                Player actor = clickEvent.getPlayer();
                ClickType intent = clickEvent.getClick();
                if (actor == null) return;
                // Native BInventory dispatch is asynchronous; only click intent crosses this hop.
                plugin.getBukkitScheduler().runTask(plugin, () -> {
                    if (!plugin.isEnabled() || !actor.isOnline() || !grave.canAdministerHistorical(actor)) return;
                    if (intent == ClickType.SHIFT_RIGHT) {
                        plugin.recreateBrokenGrave(grave, actor).whenComplete((restored, failure) ->
                            plugin.getBukkitScheduler().runTask(plugin, () -> {
                                if (plugin.isEnabled() && actor.isOnline()) actor.sendMessage(Boolean.TRUE.equals(restored) && failure == null
                                        ? MessageAPI.colorize("&cGrave readded")
                                        : "\u00a7cThis grave could not be recreated; recovery records or unavailable storage may block it.");
                            }, actor));
                    } else if (intent == ClickType.SHIFT_LEFT) {
                        grave.openGUIWithItems(actor);
                    } else {
                        grave.teleportHistorical(actor);
                    }
                }, actor);

			}
		};
		b.addData("grave", this);
		return b;
	}

    public String getAllGraveMessage() {
        return "Player: " + gravesConfig.getPlayerName() + ", " + getGraveMessage();
    }

    /** Caller owns the player; one location snapshot keeps world and distance consistent. */
    public double getDistance(Player p) {
        Location target = gravesConfig.getLocation();
        if (p == null || target == null || target.getWorld() == null) return -1;
        target = target.clone();
        Location source = p.getLocation();
        if (source == null || source.getWorld() == null) return -1;
        source = source.clone();
        if (!source.getWorld().getUID().equals(target.getWorld().getUID())) return -1;
        return target.distance(source);
    }

    public boolean isGrave(Block clicked) {
        Location loc = gravesConfig.getLocation();
        return clicked != null && loc != null && loc.getWorld() != null
                && loc.getWorld().getUID().equals(clicked.getWorld().getUID())
                && loc.getBlockX() == clicked.getX() && loc.getBlockY() == clicked.getY() && loc.getBlockZ() == clicked.getZ();
    }

	/**
	 * For display entities, try to find the ItemDisplay and recreate it if missing.
	 * This prevents startup from marking graves as broken just because the entity
	 * is not discoverable on the first tick.
	 */
	public void checkBlockDisplayAndFixIfMissing() {
		if (getStoredDisplayTypeOrDefault() != GraveDisplayType.DISPLAY_ENTITY) {
			return;
		}

		if (!gravesConfig.getLocation().getBlock().getType().equals(Material.BARRIER)) {
			return;
		}

		if (gravesConfig.getDisplayUUID() != null) {
			Entity e = Bukkit.getEntity(gravesConfig.getDisplayUUID());
			if (e instanceof ItemDisplay) {
				itemDisplay = (ItemDisplay) e;
				if (itemDisplay.isDead()) {
					itemDisplay = null;
				}
			}
		}

		if (itemDisplay == null) {
			try {
				itemDisplay = plugin.getGraveDisplayEntityHandler().getItemDisplay(this);
				if (itemDisplay != null && itemDisplay.isDead()) {
					itemDisplay = null;
				}
			} catch (Exception ignored) {
				// best-effort
			}
		}

		if (itemDisplay == null) {
			try {
				itemDisplay = plugin.getGraveDisplayEntityHandler().createDisplay(this);
				if (itemDisplay != null) {
					gravesConfig.setDisplayUUID(itemDisplay.getUniqueId());
					itemDisplay.getPersistentDataContainer().set(plugin.getKey(), PersistentDataType.INTEGER, 1);
                        itemDisplay.getPersistentDataContainer().set(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING, GraveIdentity.of(gravesConfig));
				}
			} catch (Exception e) {
				plugin.debug(e);
			}
		}
        tagDisplay();
	}

    public void giveCompass(Player player) {
        plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (!plugin.isEnabled() || !player.isOnline() || !player.hasPermission("GraveStonesPlus.Compass")
                    || !plugin.getGraveNavigation().select(player, this)) return;
            ItemStack compass = new ItemStack(Material.COMPASS);
            CompassMeta meta = (CompassMeta) compass.getItemMeta();
            meta.setLodestone(gravesConfig.getLocation()); meta.setLodestoneTracked(false);
            meta.getPersistentDataContainer().set(new NamespacedKey(plugin, "gravecompass"), PersistentDataType.LONG, gravesConfig.getTime());
            meta.getPersistentDataContainer().set(new NamespacedKey(plugin, "graveidentity"), PersistentDataType.STRING, GraveIdentity.of(gravesConfig));
            meta.setDisplayName(gravesConfig.getPlayerName() + " grave"); meta.setLore(java.util.List.of(getNavigationMessage(player)));
            compass.setItemMeta(meta);
            // AC giveItem queues another unguarded delivery, including retained overflow.
            // Issue this optional navigation item at the authorization boundary instead.
            var overflow = player.getInventory().addItem(compass);
            if (!overflow.isEmpty()) {
                if (plugin.getOptions().isDropOnFullInv()) {
                    for (ItemStack item : overflow.values()) player.getWorld().dropItem(player.getLocation(), item);
                } else {
                    player.sendMessage("\u00a7cMake room in your inventory, then request the grave compass again.");
                    return;
                }
            }
            player.sendMessage("\u00a7aSelected grave: " + getNavigationMessage(player));
        }, player);
    }

	public synchronized void removeTimer() {
        expirationGeneration++;
		if (expirationTask != null && !expirationTask.isDone()) {
			expirationTask.cancel(false);
		}
	}

	public boolean canPlayerBreak(Player player) {
		if (isOwner(player)) {
			return true;
		}
		return plugin.canRecover(this, player) || player.hasPermission("GraveStonesPlus.BreakOtherGraves");
	}

	public boolean canNonOwnerClaim() {
		long claimDelay = plugin.getConfigFile().getBreakOtherGravesTimeBeforeBreakable().getMillis();

		if (claimDelay <= 0) {
			return true;
		}
		long graveTime = getGravesConfig().getTime();

		return System.currentTimeMillis() >= graveTime + claimDelay;
	}

	public String getTimeUntilNonOwnerClaimFormatted() {
		long claimDelay = plugin.getConfigFile().getBreakOtherGravesTimeBeforeBreakable().getMillis();

		if (claimDelay <= 0) {
			return "Ready";
		}

		long graveTime = getGravesConfig().getTime();
		long remaining = (graveTime + claimDelay) - System.currentTimeMillis();

		if (remaining <= 0) {
			return "Ready";
		}

		return formatDuration(remaining);
	}

	private String formatDuration(long millis) {
		long seconds = millis / 1000;

		long days = seconds / 86400;
		seconds %= 86400;

		long hours = seconds / 3600;
		seconds %= 3600;

		long minutes = seconds / 60;
		seconds %= 60;

		StringBuilder sb = new StringBuilder();

		if (days > 0)
			sb.append(days).append("d ");
		if (hours > 0)
			sb.append(hours).append("h ");
		if (minutes > 0)
			sb.append(minutes).append("m ");
		if (seconds > 0 || sb.length() == 0)
			sb.append(seconds).append("s");

		return sb.toString().trim();
	}

	public void checkGlowing() {
		if (!plugin.getConfigFile().isGlowingEffectNearGrave() || plugin.getConfigFile().isDisableArmorStands()) {
			removeGlowingHologram();
			return;
		}

		if (gravesConfig.getUuid() == null || gravesConfig.getLocation() == null
				|| gravesConfig.getLocation().getWorld() == null) {
			removeGlowingHologram();
			return;
		}

		try {
			Player player = Bukkit.getPlayer(gravesConfig.getUuid());
			if (player == null || !player.isOnline()) {
				removeGlowingHologram();
				return;
			}

			Location graveLoc = gravesConfig.getLocation();
			if (!player.getWorld().getUID().equals(graveLoc.getWorld().getUID())) {
				removeGlowingHologram();
				return;
			}

			if (player.getLocation().distance(graveLoc) > plugin.getConfigFile().getGlowingEffectDistance()) {
				removeGlowingHologram();
				return;
			}

			Location glowLoc = graveLoc.getBlock().getLocation().clone().add(0.5, -2, 0.5);

			if (glowingHologram == null) {
				glowingHologram = newManagedHologram(glowLoc, "", false, true);
                tagHologram(glowingHologram, 0);
			}

			glowingHologram.glow(true);
		} catch (Exception e) {
			plugin.debug(e);
		}
	}

	private void removeGlowingHologram() {
		if (glowingHologram != null) {
			releaseHologram(glowingHologram);
			glowingHologram = null;
		}
	}

	public void markRecreated() { removeTimer(); expiryDeadline = 0; remove = false; lastClick = 0; }
    /**
     * Legacy fire-and-forget entry point. Route it through the plugin wrapper so
     * the same list and storage transition used by administrative recovery is
     * applied after the marker has been recreated. The historical API
     * intentionally creates a marker.
     */
    public void createBrokenGrave() { plugin.recreateBrokenGrave(this, null, true); }
    /** Check durable history before any marker, destroyed-state or active-list mutation. */
    public java.util.concurrent.CompletableFuture<Boolean> recreateAsync(Player actor, boolean createMarker) {
        if (gravesConfig.hasUnreadableItems()) return java.util.concurrent.CompletableFuture.completedFuture(false);
        final String identity = GraveIdentity.of(gravesConfig);
        synchronized (this) {
            if (!recreationStateAllowed(identity)) return java.util.concurrent.CompletableFuture.completedFuture(false);
        }
        var result = new java.util.concurrent.CompletableFuture<Boolean>();
        if (!observeLifecycle(result, false)) return result.copy();
        plugin.getGraveClaimLedger().canRecreate(identity).thenCompose(allowed -> {
            // Removal can become historical even when its first revocation failed or
            // could not enter the worker. Reconcile those persisted grants before
            // exposing this identity as live again, including after restart.
            synchronized (this) {
                if (result.isDone() || !Boolean.TRUE.equals(allowed) || !recreationStateAllowed(identity))
                    return java.util.concurrent.CompletableFuture.completedFuture(false);
                return plugin.getTrustedGraveAccessStore().revokeForGraveAsync(identity);
            }
        }).whenComplete((allowed, failure) -> {
            if (failure != null || !Boolean.TRUE.equals(allowed)) { result.complete(false); return; }
            Runnable scheduleCommit = () -> {
                try {
                    plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtLocation(gravesConfig.getLocation(), task -> {
                        beginRecreationOnRegion(identity, createMarker, result);
                    }).whenComplete((unused, error) -> { if (error != null) result.completeExceptionally(error); });
                } catch (RuntimeException rejected) { result.completeExceptionally(rejected); }
            };
            if (actor == null) scheduleCommit.run();
            else try {
                // Player authority belongs to the actor owner; all marker mutation belongs to the grave region.
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityWithFallback(actor, ignored -> {
                    if (!plugin.isEnabled() || !actor.isOnline() || !canAdministerHistorical(actor)) { result.complete(false); return; }
                    scheduleCommit.run();
                }, () -> result.complete(false)).whenComplete((scheduled, error) -> {
                    if (error != null || scheduled != com.bencodez.simpleapi.folialib.enums.EntityTaskResult.SUCCESS) result.complete(false);
                });
            } catch (RuntimeException rejected) { result.completeExceptionally(rejected); }
        });
        return result.copy();
    }

    private void beginRecreationOnRegion(String identity, boolean createMarker,
            java.util.concurrent.CompletableFuture<Boolean> result) {
        var storage = plugin.getStorageManager();
        if (storage != null && storage.isMySQL()) {
            if (createMarker) beginSqlPhysicalRecreation(identity, result);
            else beginSqlRecreationWithoutMarker(identity, result);
            return;
        }
        final long previousDestroyedTime;
        final boolean previousRemove;
        boolean admitted;
        synchronized (this) {
            admitted = !result.isDone() && recreationStateAllowed(identity)
                    && (storage == null || !storage.isRecreationPending(identity));
            previousDestroyedTime = gravesConfig.getDestroyedTime(); previousRemove = remove;
            if (admitted) { markRecreated(); gravesConfig.setDestroyed(false); gravesConfig.setDestroyedTime(0); }
        }
        if (!admitted) { result.complete(false); return; }
        var marker = createMarker ? createMarkerAsync(false) : java.util.concurrent.CompletableFuture.completedFuture(true);
        marker.whenComplete((created, failure) -> {
            boolean restored;
            synchronized (Grave.this) {
                restored = failure == null && Boolean.TRUE.equals(created) && !result.isDone()
                        && !remove && !gravesConfig.isDestroyed() && plugin.isEnabled();
                if (!restored && !remove && !gravesConfig.isDestroyed()
                        && identity.equals(GraveIdentity.of(gravesConfig))) {
                    remove = previousRemove; gravesConfig.setDestroyed(true);
                    gravesConfig.setDestroyedTime(previousDestroyedTime);
                }
            }
            if (restored && createMarker) try {
                plugin.getBukkitScheduler().runTask(plugin, () -> {
                    if (!remove && !gravesConfig.isDestroyed() && plugin.isEnabled()) createHologram();
                }, gravesConfig.getLocation());
            } catch (RuntimeException rejected) {
                plugin.getLogger().fine("Recreated marker retained without cosmetic hologram scheduling.");
            }
            // Do not invoke integration continuations while holding a grave monitor.
            if (failure != null) result.completeExceptionally(failure); else result.complete(restored);
        });
    }

    /** Register and reserve together; no native call or observer continuation runs under this gate. */
    private void beginSqlPhysicalRecreation(String identity, java.util.concurrent.CompletableFuture<Boolean> result) {
        PhysicalRecreation attempt = null;
        synchronized (this) {
            if (!result.isDone() && !acknowledgmentsRetired && recreationStateAllowed(identity) && physicalRecreation == null) {
                var storage = plugin.getStorageManager();
                var admission = storage.reserveRecreation(gravesConfig, true);
                if (admission != null) {
                    try {
                        attempt = new PhysicalRecreation(identity, storage, admission, getStoredDisplayTypeOrDefault(), result);
                        if (plugin.registerRecreationAttempt(attempt)) physicalRecreation = attempt;
                        else { admission.close(); attempt = null; }
                    } catch (RuntimeException | Error failure) { admission.close(); result.complete(false); return; }
                }
            }
        }
        if (attempt == null) result.complete(false); else attempt.create();
    }

    private final class PhysicalRecreation implements Runnable {
        final String identity;
        final com.bencodez.gravestonesplus.storage.GraveStorageManager storage;
        final com.bencodez.gravestonesplus.storage.GraveStorageManager.RecreationAdmission admission;
        final RecreationNativeMarker marker;
        final java.util.concurrent.CompletableFuture<Boolean> result;
        boolean retired;
        PhysicalRecreation(String identity, com.bencodez.gravestonesplus.storage.GraveStorageManager storage,
                com.bencodez.gravestonesplus.storage.GraveStorageManager.RecreationAdmission admission,
                GraveDisplayType type, java.util.concurrent.CompletableFuture<Boolean> result) {
            this.identity = identity; this.storage = storage; this.admission = admission; this.result = result;
            marker = new RecreationNativeMarker(plugin, Grave.this, admission, type);
        }
        void retire() { retired = true; marker.retire(); }
        @Override public void run() {
            synchronized (Grave.this) { retire(); }
            marker.revokeDisplayOnOwner();
            result.complete(false);
        }
        boolean eligible() {
            return !retired && !acknowledgmentsRetired && physicalRecreation == this
                    && plugin.getStorageManager() == storage && recreationStateAllowed(identity);
        }
        void create() {
            try {
                if (!marker.createOnLocation()) { cancelAndClean(); return; }
                java.util.concurrent.CompletableFuture<Boolean> sql;
                synchronized (Grave.this) {
                    if (!eligible()) { marker.retire(); sql = null; }
                    else sql = marker.commitSql();
                }
                if (sql == null) { clean(); return; }
                sql.whenComplete((saved, failure) -> {
                    if (failure != null) { hold(); return; }
                    if (!Boolean.TRUE.equals(saved)) { location(this::clean); return; }
                    marker.adoptDisplayOnOwner().whenComplete((adopted, error) -> {
                        if (error != null || !Boolean.TRUE.equals(adopted)) { hold(); return; }
                        location(this::publish);
                    });
                });
            } catch (RuntimeException | Error failure) { cancelAndClean(); }
        }
        void cancelAndClean() { synchronized (Grave.this) { retire(); } clean(); }
        void clean() {
            marker.rollbackOnLocation().whenComplete((cleaned, error) -> {
                if (error == null && Boolean.TRUE.equals(cleaned)) {
                    synchronized (Grave.this) {
                        if (admission.finish()) { physicalRecreation = null; plugin.unregisterRecreationAttempt(this); }
                    }
                }
                result.complete(false);
            });
        }
        void location(Runnable action) {
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtLocation(gravesConfig.getLocation(), task -> action.run())
                        .whenComplete((unused, failure) -> { if (failure != null) hold(); });
            } catch (RuntimeException | Error rejected) { hold(); }
        }
        void hold() {
            synchronized (Grave.this) { retire(); }
            marker.revokeDisplayOnOwner();
            result.complete(false);
        }
        void publish() {
            boolean allowed;
            synchronized (Grave.this) { allowed = eligible() && marker.hasAdoptionAcknowledgment(); }
            if (!allowed) { hold(); return; }
            // Native reads and metadata callbacks can retire this actor; never hold the grave gate across them.
            try { if (!marker.preparePublicationOnLocation()) { hold(); return; } }
            catch (RuntimeException | Error failure) { hold(); return; }
            boolean published = false;
            synchronized (Grave.this) {
                if (eligible() && marker.hasAdoptionAcknowledgment()) {
                    var oldDisplay = gravesConfig.getDisplayUUID(); var oldInteract = gravesConfig.getInteractUUID();
                    var oldType = gravesConfig.getGraveDisplayType(); long oldTime = gravesConfig.getDestroyedTime();
                    var oldEntity = itemDisplay; boolean oldRemove = remove;
                    try {
                        gravesConfig.setDisplayUUID(marker.displayId()); gravesConfig.setInteractUUID(null);
                        gravesConfig.setGraveDisplayType(marker.displayType()); itemDisplay = marker.display();
                        gravesConfig.setDestroyed(false); gravesConfig.setDestroyedTime(0); remove = false;
                        markRecreated();
                        published = plugin.publishSqlRecreatedGrave(Grave.this, () -> !retired && !acknowledgmentsRetired
                                && physicalRecreation == this && plugin.isEnabled() && plugin.getStorageManager() == storage
                                && marker.hasAdoptionAcknowledgment() && admission.finish());
                        physicalRecreation = null; plugin.unregisterRecreationAttempt(this);
                    } catch (RuntimeException | Error failure) {
                        gravesConfig.setDisplayUUID(oldDisplay); gravesConfig.setInteractUUID(oldInteract); gravesConfig.setGraveDisplayType(oldType);
                        gravesConfig.setDestroyed(true); gravesConfig.setDestroyedTime(oldTime); remove = oldRemove; itemDisplay = oldEntity;
                    }
                }
            }
            if (!published) { hold(); return; }
            // Live metadata/list protection now owns the marker. Never remove provisional protection on a failed publication.
            try { marker.completePublicationOnLocation(); }
            catch (RuntimeException | Error failure) { /* Keep the surviving tag; the acknowledged live grave remains authoritative. */ }
            result.complete(true);
            try { plugin.getBukkitScheduler().runTask(plugin, () -> {
                if (plugin.isLiveGrave(Grave.this)) createHologram();
            }, gravesConfig.getLocation()); } catch (RuntimeException rejected) { /* Cosmetic only. */ }
        }
    }

    /** No native marker mutation: retain historical state until the ordered SQL transition acknowledges. */
    private void beginSqlRecreationWithoutMarker(String identity,
            java.util.concurrent.CompletableFuture<Boolean> result) {
        final com.bencodez.gravestonesplus.storage.GraveStorageManager.RecreationAdmission admission;
        final com.bencodez.gravestonesplus.storage.GraveStorageManager storage;
        final java.util.UUID display, interact;
        final String displayType;
        synchronized (this) {
            if (result.isDone() || !recreationStateAllowed(identity)) { result.complete(false); return; }
            display = gravesConfig.getDisplayUUID(); interact = gravesConfig.getInteractUUID();
            displayType = gravesConfig.getGraveDisplayType();
            storage = plugin.getStorageManager();
            admission = storage.reserveRecreation(gravesConfig, false);
        }
        if (admission == null) { result.complete(false); return; }
        admission.commit().whenComplete((saved, failure) -> {
            if (failure != null) {
                // A committed intent may still replay. Never compensate or admit another attempt.
                result.complete(false); return;
            }
            if (!Boolean.TRUE.equals(saved)) {
                admission.finish(); result.complete(false); return;
            }
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtLocation(gravesConfig.getLocation(), task -> {
                    boolean published = false;
                    try {
                        synchronized (Grave.this) {
                            if (!acknowledgmentsRetired && plugin.getStorageManager() == storage && recreationStateAllowed(identity)) {
                                gravesConfig.setDisplayUUID(display); gravesConfig.setInteractUUID(interact);
                                gravesConfig.setGraveDisplayType(displayType);
                                markRecreated(); gravesConfig.setDestroyed(false); gravesConfig.setDestroyedTime(0);
                                plugin.publishSqlRecreatedGrave(Grave.this);
                                published = admission.finish();
                            }
                        }
                    } finally { result.complete(published); }
                }).whenComplete((unused, schedulingFailure) -> { if (schedulingFailure != null) result.complete(false); });
            } catch (RuntimeException rejected) {
                // SQL is acknowledged but location publication is still held for restart reconciliation.
                result.complete(false);
            }
        });
    }

    private boolean recreationStateAllowed(String identity) {
        return identity != null && plugin.isEnabled() && gravesConfig.isDestroyed() && !claimInProgress
                && identity.equals(GraveIdentity.of(gravesConfig)) && !plugin.getGraveClaimLedger().isBlocked(identity);
    }
    public void teleportHistorical(Player actor) {
        if (actor == null) return;
        Location target = gravesConfig.getLocation().clone().add(0, 1, 0);
        plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (actor.isOnline() && plugin.isEnabled() && canAdministerHistorical(actor)) plugin.getBukkitScheduler().getFoliaLib().getImpl().teleportAsync(actor, target);
        }, actor);
    }

    /**
     * Legacy item-only drop API. This does not remove the grave, pay experience,
     * or reserve a recovery; callers remain responsible for the grave lifecycle.
     * Items are captured before the region handoff so later edits cannot change
     * an already requested drop. Player is retained for source compatibility.
     */
    public void dropItemsOnGround(Player recipient) {
        if (gravesConfig.hasUnreadableItems()) return;
        Location location = gravesConfig.getLocation();
        if (location == null || location.getWorld() == null) return;
        Location target = location.clone();
        var items = GravePayout.select(gravesConfig.getItems(), plugin.getConfigFile().getPercentageDrops(),
                () -> ThreadLocalRandom.current().nextInt(100));
        plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (!plugin.isEnabled()) return;
            for (ItemStack item : items.values()) target.getWorld().dropItem(target, item);
        }, target);
    }

    /** Limit-removal payout shares the claim ledger, so queued drops cannot race recovery. */
    public void dropAndRemoveForLimit(Player recipient) {
        if (!plugin.isLiveGrave(this) && plugin.getGraveRestoration() != null
                && plugin.getGraveRestoration().requestLimitRemoval(this, true)) return;
        queueLimitPayout(recipient, false);
    }
    /** Capture callers must obtain worker admission before consuming replacement contents.
     * A deferred grave also queues its payout now; its marker still waits for restoration. */
    public boolean admitLimitRemoval(Player recipient) {
        boolean pending = !plugin.isLiveGrave(this);
        if (pending && (plugin.getGraveRestoration() == null
                || !plugin.getGraveRestoration().canQueuePendingLimit(this))) return false;
        return queueLimitPayout(recipient, pending);
    }
    /** Restoration invokes this only after AVAILABLE archive admission on the marker owner. */
    void queuePendingLimitPayout() { queueLimitPayout(null, true); }
    void removePendingForLimit() { removeOwned(GraveRemoveReason.LIMIT_REACHED); }
    private boolean queueLimitPayout(Player recipient, boolean pendingRecord) {
        String identity = GraveIdentity.of(gravesConfig);
        // Do not acquire restoration ownership while holding the grave monitor:
        // restoration can check expiry while it owns its own record map.
        boolean pendingAdmission = pendingRecord && plugin.getGraveRestoration().canQueuePendingLimit(this);
        synchronized (this) {
            if (remove || claimInProgress || limitPayoutPending
                    || (!plugin.isLiveGrave(this) && !pendingAdmission)
                    || plugin.getGraveClaimLedger().isBlocked(identity)) return false;
            claimInProgress = true;
            limitRecipient = new java.lang.ref.WeakReference<>(recipient);
        }
        final String evidence;
        try { evidence = GraveClaimLedger.evidence(com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig)); }
        catch (RuntimeException invalid) { releaseClaim(); return false; }
        var admitted = plugin.getGraveClaimLedger().admitLimit(identity, gravesConfig.getUuid(), evidence);
        if (admitted == null) { releaseClaim(); return false; }
        admitted.whenComplete((saved, failure) -> {
            if (failure == null && Boolean.TRUE.equals(saved)) {
                limitPayoutPending = true;
                plugin.getGraveRestoration().retainLimit(this);
            }
            releaseClaim();
            if (limitPayoutPending) plugin.getGraveRestoration().retry();
        });
        return true;
    }
    void markLimitPayoutPending() { limitPayoutPending = true; }
    /** Invoked by restoration only on a loaded chunk's owning scheduler. */
    void resumeLimitPayout() {
        String identity = GraveIdentity.of(gravesConfig);
        synchronized (this) {
            if (acknowledgmentsRetired || remove || claimInProgress || !limitPayoutPending || !plugin.isEnabled()) return;
            if (expiryDeadline > 0 && expiryDeadline <= System.currentTimeMillis()) {
                removeOwned(GraveRemoveReason.EXPIRED); return;
            }
            if (!plugin.isLiveGrave(this)) return;
            if (!prepareCleanup()) return;
            claimInProgress = true;
        }
        final com.bencodez.gravestonesplus.storage.GravesConfig captured;
        try { captured = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig); }
        catch (RuntimeException invalid) { releaseClaim(); return; }
        final com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sql;
        final long destroyedAt = System.currentTimeMillis();
        var storage = plugin.getStorageManager();
        try {
            if (storage != null && storage.isMySQL()) {
                var removed = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(captured);
                removed.setDestroyed(true); removed.setDestroyedTime(destroyedAt);
                sql = storage.reserveSqlTransition(com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Kind.UPDATE, removed, true);
                if (sql == null) { releaseClaim(); return; }
            } else sql = null;
        } catch (RuntimeException rejected) { releaseClaim(); return; }
        var sqlReleased = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable closeSql = () -> { if (sql != null && sqlReleased.compareAndSet(false, true)) sql.close(); };
        final GraveClaimLedger.PaidPublication terminalPaid = sql == null ? null
                : plugin.getGraveClaimLedger().admitPaid(identity, gravesConfig.getUuid());
        if (sql != null && terminalPaid == null) { closeSql.run(); releaseClaim(); return; }
        Runnable closePaid = () -> { if (terminalPaid != null) terminalPaid.close(); };
        final GraveClaimLedger.LimitDelivery delivery;
        try { delivery = plugin.getGraveClaimLedger().admitLimitDelivery(identity, gravesConfig.getUuid()); }
        catch (RuntimeException rejected) { closeSql.run(); closePaid.run(); releaseClaim(); return; }
        if (delivery == null) { closeSql.run(); closePaid.run(); releaseClaim(); return; }
        var lifecycle = new java.util.concurrent.CompletableFuture<Boolean>();
        lifecycle.whenComplete((value, failure) -> {
            if (Boolean.TRUE.equals(value)) closeSql.run();
            else {
                var deferred = delivery.deferBeforeDelivery();
                if (deferred != null) { closeSql.run(); closePaid.run(); deferred.whenComplete((saved, error) -> releaseClaim()); }
                // Otherwise the delivery actor owns the ticket until commit/terminal failure.
            }
        });
        if (!observeLifecycle(lifecycle, false)) return;
        try { delivery.ready().whenComplete((saved, failure) -> {
            if (lifecycle.isDone() || failure != null || !Boolean.TRUE.equals(saved)) { lifecycle.complete(false); return; }
            java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable retired = () -> { if (started.compareAndSet(false, true)) {
                lifecycle.complete(false);
            } };
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtLocation(captured.getLocation(), task -> {
                    if (!started.compareAndSet(false, true)) return;
                    boolean payoutStarted = false, receiptStarted = false;
                    try {
                    if (lifecycle.isDone()) return;
                    Location loc = captured.getLocation();
                    // The disk reservation can outlive the grave's remaining lifetime.
                    // No world payout has occurred, so return ownership to the queued
                    // record before releaseClaim dispatches normal cancellable expiry.
                    if (expiryDeadline > 0 && expiryDeadline <= System.currentTimeMillis()) { lifecycle.complete(false); return; }
                    if (!plugin.isEnabled() || !plugin.isLiveGrave(this) || loc.getWorld() == null
                            || !loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) { lifecycle.complete(false); return; }
                    GraveRemoveEvent event = new GraveRemoveEvent(this, GraveRemoveReason.LIMIT_REACHED);
                    Bukkit.getPluginManager().callEvent(event);
                    if (event.isCancelled()) {
                        var restoration = plugin.getGraveRestoration();
                        var cancelled = delivery.cancelBeforeDelivery();
                        if (cancelled != null) {
                            closePaid.run();
                            cancelled.whenComplete((value, error) -> {
                                try {
                                    if (error == null && Boolean.TRUE.equals(value)) {
                                        if (restoration != null) restoration.cancelLimitRequest(identity, this);
                                        limitPayoutPending = false;
                                        limitRecipient.clear();
                                    }
                                } finally { releaseClaim(); }
                            });
                        }
                        return;
                    }
                    // Listeners may run until the deadline or change the time limit.
                    if (expiryDeadline > 0 && expiryDeadline <= System.currentTimeMillis()) { lifecycle.complete(false); return; }
                    if (!plugin.isLiveGrave(this)) {
                        limitPayoutPending = false;
                        var cancelled = delivery.cancelBeforeDelivery();
                        if (cancelled != null) { closePaid.run(); cancelled.whenComplete((value, error) -> releaseClaim()); }
                        return;
                    }
                    if (!plugin.isEnabled() || !loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) {
                        lifecycle.complete(false); return;
                    }
                    try {
                        if (!delivery.beginDelivery()) return;
                        payoutStarted = true;
                        for (ItemStack item : GravePayout.select(captured.getItems(), plugin.getConfigFile().getPercentageDrops(),
                                () -> ThreadLocalRandom.current().nextInt(100)).values()) loc.getWorld().dropItem(loc, item);
                        if (captured.getExp() > 0) loc.getWorld().spawn(loc, org.bukkit.entity.ExperienceOrb.class).setExperience(captured.getExp());
                        remove = true; gravesConfig.setDestroyed(true); gravesConfig.setDestroyedTime(destroyedAt);
                        java.util.concurrent.CompletableFuture<Boolean> stored;
                        if (sql == null) { plugin.removeGrave(this); stored = java.util.concurrent.CompletableFuture.completedFuture(true); }
                        else stored = plugin.removeGrave(this, sql);
                        var paid = sql == null ? plugin.getGraveClaimLedger().paid(identity, gravesConfig.getUuid())
                                : sql.durable().thenCompose(disposition -> disposition == com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Disposition.DURABLE
                                    ? terminalPaid.commit()
                                    : java.util.concurrent.CompletableFuture.completedFuture(false));
                        paid.whenComplete((value, error) -> closePaid.run());
                        receiptStarted = true;
                        plugin.getTrustedGraveAccessStore().revokeForGraveAsync(identity);
                        plugin.getGraveNavigation().invalidate(identity); removeTimer(); cleanupMarker();
                        Player recipient = limitRecipient.get(); limitRecipient.clear();
                        final String message = MessageAPI.colorize(plugin.getConfigFile().getFormatGraveLimitBreak());
                        paid.thenCombine(stored, (receipt, written) -> Boolean.TRUE.equals(receipt) && Boolean.TRUE.equals(written))
                            .whenComplete((acknowledged, completionFailure) -> {
                                if (completionFailure != null || !Boolean.TRUE.equals(acknowledged)) {
                                    plugin.getLogger().severe("Grave ground payout completion remains held; owner evidence prevents replay."); return;
                                }
                                if (recipient != null) try { plugin.getBukkitScheduler().runTask(plugin, () -> {
                                    if (plugin.isEnabled() && recipient.isOnline()) recipient.sendMessage(message);
                                }, recipient); } catch (RuntimeException unavailable) { plugin.getLogger().fine("Acknowledged limit payout feedback unavailable."); }
                            });
                    } catch (RuntimeException interrupted) {
                        plugin.getLogger().severe("Grave ground payout interrupted after reservation; replay is blocked and exact contents/XP remain in recovery evidence.");
                    } finally { if (payoutStarted) { closeSql.run(); if (!receiptStarted) closePaid.run(); releaseClaim(); } }
                    } catch (RuntimeException prePayoutFailure) {
                        // Payout exceptions are consumed by the inner non-replayable path.
                        // Only this pre-payout branch may return the ledger to QUEUED_LIMIT.
                        if (!payoutStarted) lifecycle.complete(false);
                        else plugin.getLogger().severe("Grave ground payout remains held after a post-payout callback failure.");
                    } finally { lifecycle.complete(true); }
                }).whenComplete((result, schedulingFailure) -> { if (schedulingFailure != null) retired.run(); });
            } catch (RuntimeException schedulingFailure) { retired.run(); }
        }); } catch (RuntimeException rejected) { lifecycle.complete(false); }
    }

	public boolean canAdminister(Player player) {
        return player.hasPermission("GraveStonesPlus.Admin") || player.hasPermission("GraveStonesPlus.AllGraves")
                || player.hasPermission("GraveStonesPlus.AllGraves.Player");
    }
    private boolean canAdministerHistorical(Player player) {
        return player != null && (player.hasPermission("GraveStonesPlus.Admin")
                || player.hasPermission("GraveStonesPlus.AllBrokenGraves")
                || player.hasPermission("GraveStonesPlus.AllBrokenGraves.Player"));
    }
    public boolean canViewContents(Player player) {
        return player != null && (isOwner(player) || plugin.canRecover(this, player)
                || canAdminister(player) || gravesConfig.isDestroyed() && canAdministerHistorical(player)
                || player.hasPermission("GraveStonesPlus.ViewGrave"));
    }
    public void openGUIWithItems(Player player) {
        if (player == null) return;
        plugin.getBukkitScheduler().runTask(plugin, () -> {
            if (player.isOnline() && canViewContents(player)) openItemsOwned(player);
        }, player);
    }
    private void openItemsOwned(Player p) {
		BInventory inv = new BInventory("Grave Items");
		for (Entry<Integer, ItemStack> entry : getGravesConfig().getItems().entrySet()) {
			switch (entry.getKey().intValue()) {
			case -1:
				inv.addButton(36, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			case -2:
				inv.addButton(37, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			case -3:
				inv.addButton(38, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			case -4:
				inv.addButton(39, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			case -5:
				inv.addButton(44, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			default:
				int num = entry.getKey().intValue();
				if (num < 9) {
					num = 27 + num;
				} else {
					num = num - 9;
				}

				inv.addButton(num, new BInventoryButton(entry.getValue()) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// view only
					}
				});
				break;
			}
		}

		inv.addButton(53,
				new BInventoryButton(new ItemBuilder("OAK_SIGN").setName(getGravesConfig().getPlayerName())
						.addLoreLine("&cDeath: " + getGravesConfig().getDeathMessage())
						.addLoreLine("&cTime: " + getGravesConfig().getTime())
						.addLoreLine("&cEXP: " + getGravesConfig().getExp())) {

					@Override
					public void onClick(ClickEvent clickEvent) {
						// info only
					}
				});

		inv.openInventory(p);
	}

    /** Initiates recovery; XP/items are asynchronous and follow durable reservation. */
    public void claim(final Player player) { claimAsync(player); }

    /**
     * Acknowledges this request's actual payout and durable completion record.
     * Callback cancellation remains synchronous on ordinary Bukkit's primary thread.
     * Completion callbacks may run on a storage worker: schedule Bukkit access on
     * its owner. Cancelling/completing the returned observation cannot cancel payout.
     */
    public java.util.concurrent.CompletableFuture<ClaimResult> claimAsync(Player player) {
        return startClaim(player, null, false);
    }
    public void claimNearby(final Player player) { startClaim(player, null, true); }
    private boolean nearbyClaimAllowed(Player player) {
        if (!player.hasPermission("GraveStonesPlus.ClaimGrave")) return false;
        double distance = getDistance(player);
        return distance >= 0 && distance < plugin.getConfigFile().getGraveClaimDistance();
    }
    public void claimAfterTimedBreak(Player player, com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof) {
        if (proof != null) startClaim(player, proof, false);
    }
    private boolean claimAllowed(Player player, com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof) {
        return plugin.canRecover(this, player) || legacyClaimAllowed(player) || (proof != null && proof.allows(player, this));
    }
    private static final class ClaimAttempt {
        final java.util.concurrent.CompletableFuture<ClaimResult> completion = new java.util.concurrent.CompletableFuture<>();
        boolean ownsClaim;
        private com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sqlRemoval;
        private GraveClaimLedger.PaidPublication terminalPaid;
        int cost;
        long destroyedAt;
        java.util.UUID recipientId;
        String successMessage = "", displacedMessage = "";
        private boolean sqlReleased, deliveryOwned, retired;
        synchronized boolean beginDelivery() {
            if (retired || completion.isDone()) return false;
            deliveryOwned = true; return true;
        }
        void retire() {
            synchronized (this) { retired = true; if (!deliveryOwned) releaseAdmissions(); }
            finish(ClaimResult.HELD);
        }
        synchronized void releaseUnownedSql() { if (!deliveryOwned) releaseAdmissions(); }
        synchronized boolean retainPaid(GraveClaimLedger.PaidPublication paid) {
            if (retired || completion.isDone()) { paid.close(); return false; }
            terminalPaid = paid; return true;
        }
        synchronized void releasePaid() { if (terminalPaid != null) terminalPaid.close(); }
        synchronized void releaseAdmissions() { releaseSql(); releasePaid(); }
        synchronized GraveClaimLedger.PaidPublication paidPublication() { return terminalPaid; }
        synchronized boolean retainSql(com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation ticket) {
            if (retired || completion.isDone()) { ticket.close(); return false; }
            sqlRemoval = ticket; return true;
        }
        synchronized void releaseSql() {
            if (sqlRemoval != null && !sqlReleased) { sqlReleased = true; sqlRemoval.close(); }
        }
        synchronized com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation sqlRemoval() { return sqlRemoval; }
        private int actorDepth;
        private ClaimResult deferred;
        void finish(ClaimResult result) {
            synchronized (this) {
                if (retired) result = ClaimResult.HELD;
                if (actorDepth > 0) { deferred = result; return; }
            }
            completion.complete(result);
        }
        synchronized void enterActor() { actorDepth++; }
        void leaveActor() {
            ClaimResult result;
            synchronized (this) { actorDepth--; result = actorDepth == 0 ? deferred : null; if (actorDepth == 0) deferred = null; }
            if (result != null) completion.complete(result);
        }
    }
    private java.util.concurrent.CompletableFuture<ClaimResult> startClaim(Player player,
            com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof, boolean nearby) {
        return startClaim(player, proof, nearby, 0);
    }
    public java.util.concurrent.CompletableFuture<ClaimResult> recoverPaid(Player player, int confirmedCost) {
        if (confirmedCost <= 0) return java.util.concurrent.CompletableFuture.completedFuture(ClaimResult.DENIED);
        return startClaim(player, null, false, confirmedCost);
    }
    private java.util.concurrent.CompletableFuture<ClaimResult> startClaim(Player player,
            com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof, boolean nearby, int cost) {
        if (gravesConfig.hasUnreadableItems()) return java.util.concurrent.CompletableFuture.completedFuture(ClaimResult.DENIED);
        var attempt = new ClaimAttempt();
        attempt.cost = cost;
        var lifecycle = new java.util.concurrent.CompletableFuture<Boolean>();
        lifecycle.whenComplete((value, failure) -> { if (!Boolean.TRUE.equals(value)) attempt.retire(); });
        attempt.completion.whenComplete((result, failure) -> { attempt.releaseUnownedSql(); lifecycle.complete(true); });
        if (!observeLifecycle(lifecycle, false)) return attempt.completion.copy();
        if (player == null) attempt.finish(ClaimResult.DENIED);
        else {
            Runnable admission = () -> {
                try { if (!attempt.completion.isDone()) beginClaim(player, proof, nearby, attempt); }
                catch (RuntimeException rejected) { finishUnreserved(attempt, reservationFailure(GraveIdentity.of(gravesConfig))); }
            };
            if (!plugin.getBukkitScheduler().getFoliaLib().isFolia() && Bukkit.isPrimaryThread()) admission.run();
            else {
                var started = new java.util.concurrent.atomic.AtomicBoolean();
                Runnable retired = () -> { if (started.compareAndSet(false, true)) attempt.finish(ClaimResult.DENIED); };
                try {
                    plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityWithFallback(player, task -> {
                        if (started.compareAndSet(false, true)) admission.run();
                    }, retired).whenComplete((result, failure) -> {
                        if (failure != null || result != com.bencodez.simpleapi.folialib.enums.EntityTaskResult.SUCCESS) retired.run();
                    });
                } catch (RuntimeException rejected) { retired.run(); }
            }
        }
        return attempt.completion.copy();
    }
    private boolean paidAllowed(Player player, int cost) {
        return isOwner(player) && player.hasPermission("GraveStonesPlus.RemoteRecovery")
                && RecoveryFee.price(plugin) == cost;
    }
    private void beginClaim(Player player, com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof,
            boolean nearby, ClaimAttempt attempt) {
        if (!player.isOnline() || !plugin.isEnabled() || !plugin.isLiveGrave(this)
                || attempt.cost > 0 && !paidAllowed(player, attempt.cost)
                || !claimAllowed(player, proof) || nearby && !nearbyClaimAllowed(player)) {
            attempt.finish(ClaimResult.DENIED); return;
        }
        String identity = GraveIdentity.of(gravesConfig);
        if (plugin.getGraveClaimLedger().isBlocked(identity)) {
            claimFeedback(player, "\u00a7cThis grave has a pending or completed recovery record; it cannot be paid again.");
            attempt.finish(ClaimResult.HELD); return;
        }
        boolean owner = isOwner(player);
        java.util.UUID recipient = player.getUniqueId();
        Runnable capture = () -> claimCallback(attempt, identity,
                () -> captureClaim(player, proof, nearby, identity, owner, recipient, attempt));
        if (!plugin.getBukkitScheduler().getFoliaLib().isFolia()) capture.run();
        else try { plugin.getBukkitScheduler().runTask(plugin, capture, gravesConfig.getLocation()); }
        catch (RuntimeException rejected) {
            plugin.getLogger().warning("Grave claim region admission failed; no reservation or payout was made.");
            attempt.finish(ClaimResult.FAILED);
        }
    }
    private void captureClaim(Player player, com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof,
            boolean nearby, String identity, boolean owner, java.util.UUID recipient, ClaimAttempt attempt) {
        ClaimResult admissionRejection = null;
        synchronized (this) {
            if (attempt.completion.isDone() || claimInProgress || !plugin.isEnabled() || !plugin.isLiveGrave(this)
                    || !java.util.Objects.equals(identity, GraveIdentity.of(gravesConfig))
                    || plugin.getGraveClaimLedger().isBlocked(identity)) admissionRejection = ClaimResult.DENIED;
            else if (!prepareCleanup()) admissionRejection = ClaimResult.FAILED;
            else { claimInProgress = true; attempt.ownsClaim = true; }
        }
        if (admissionRejection != null) { attempt.finish(admissionRejection); return; }
        GraveClaimEvent claimEvent = new GraveClaimEvent(this, player, owner);
        GraveRemoveEvent removeEvent = new GraveRemoveEvent(this, GraveRemoveReason.CLAIMED);
        try {
            Bukkit.getPluginManager().callEvent(claimEvent);
            if (!claimEvent.isCancelled()) Bukkit.getPluginManager().callEvent(removeEvent);
        } catch (RuntimeException callbackFailure) {
            finishUnreserved(attempt, ClaimResult.FAILED); return;
        }
        if (claimEvent.isCancelled() || removeEvent.isCancelled()
                || !plugin.isEnabled() || !plugin.isLiveGrave(this)) {
            finishUnreserved(attempt, ClaimResult.DENIED); return;
        }
        final GravesConfig captured;
        final String evidence;
        try {
            captured = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(gravesConfig);
            evidence = GraveClaimLedger.evidence(captured);
        } catch (RuntimeException invalid) { finishUnreserved(attempt, ClaimResult.FAILED); return; }
        // The claim ledger supplies durable owner evidence before payout. Reserve the
        // eventual SQL completion now, before either inventory or experience changes.
        var storage = plugin.getStorageManager();
        if (storage != null && storage.isMySQL()) {
            try {
                GravesConfig removed = com.bencodez.gravestonesplus.storage.GraveStorageManager.snapshot(captured);
                attempt.destroyedAt = System.currentTimeMillis();
                removed.setDestroyed(true); removed.setDestroyedTime(attempt.destroyedAt);
                var ticket = storage.reserveSqlTransition(com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Kind.UPDATE, removed, true);
                if (ticket == null) { finishUnreserved(attempt, ClaimResult.FAILED); return; }
                if (!attempt.retainSql(ticket)) { finishUnreserved(attempt, ClaimResult.HELD); return; }
                var paid = plugin.getGraveClaimLedger().admitPaid(identity, recipient);
                if (paid == null) { finishUnreserved(attempt, ClaimResult.FAILED); return; }
                if (!attempt.retainPaid(paid)) { finishUnreserved(attempt, ClaimResult.HELD); return; }
            } catch (RuntimeException rejected) { finishUnreserved(attempt, ClaimResult.FAILED); return; }
        }
        Runnable reserve = () -> claimCallback(attempt, identity, () -> {
            if (attempt.completion.isDone() || !player.isOnline() || !plugin.isEnabled() || !plugin.isLiveGrave(this)
                    || !claimAllowed(player, proof) || nearby && !nearbyClaimAllowed(player)) {
                finishUnreserved(attempt, ClaimResult.DENIED); return;
            }
            reserveClaim(player, proof, nearby, identity, recipient, captured, evidence, attempt);
        });
        if (!plugin.getBukkitScheduler().getFoliaLib().isFolia()) reserve.run();
        else {
            var started = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable retired = () -> { if (started.compareAndSet(false, true)) finishUnreserved(attempt, ClaimResult.DENIED); };
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityWithFallback(player, task -> {
                    if (started.compareAndSet(false, true)) reserve.run();
                }, retired).whenComplete((result, failure) -> {
                    if (failure != null || result != com.bencodez.simpleapi.folialib.enums.EntityTaskResult.SUCCESS) retired.run();
                });
            } catch (RuntimeException rejected) { retired.run(); }
        }
    }
    private void reserveClaim(Player player, com.bencodez.gravestonesplus.breaking.PlayerBreakManager.CompletedBreak proof,
            boolean nearby, String identity, java.util.UUID recipient, GravesConfig captured, String evidence, ClaimAttempt attempt) {
        attempt.recipientId = recipient;
        try { plugin.getGraveClaimLedger().reserve(identity, recipient, evidence).whenComplete((saved, failure) -> {
            var started = new java.util.concurrent.atomic.AtomicBoolean();
            Runnable retired = () -> {
                if (started.compareAndSet(false, true)) {
                    if (failure == null && Boolean.TRUE.equals(saved)) cancelClaim(identity, attempt);
                    else finishUnreserved(attempt, reservationFailure(identity));
                }
            };
            try {
                plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityWithFallback(player, task -> {
                    if (!started.compareAndSet(false, true)) return;
                    claimDeliveryCallback(attempt, identity, () -> {
                    if (failure != null || !Boolean.TRUE.equals(saved)) {
                        finishUnreserved(attempt, reservationFailure(identity));
                        claimFeedback(player, "\u00a7cRecovery was not durably reserved. No payout was made; restart/reconcile storage before retrying."); return;
                    }
                    synchronized (plugin.getTrustedGraveAccessStore()) {
                        if (attempt.completion.isDone() || !player.isOnline() || !plugin.isEnabled() || !plugin.isLiveGrave(this)
                                || !claimAllowed(player, proof) || nearby && !nearbyClaimAllowed(player)) {
                            cancelClaim(identity, attempt); return;
                        }
                        try {
                            boolean owner = isOwner(player);
                            attempt.successMessage = owner || plugin.getConfigFile().isBreakOtherGravesSendMessage()
                                    ? MessageAPI.colorize(owner ? plugin.getConfigFile().getFormatGraveBroke()
                                        : MessageAPI.replacePlaceHolder(plugin.getConfigFile().getFormatGraveBrokeOther(), "player", gravesConfig.getPlayerName())) : "";
                            attempt.displacedMessage = MessageAPI.colorize(plugin.getConfigFile().getFormatItemsNotInGrave());
                            // Check the full captured inventory before rolling chance. Refusal must never
                            // reveal a roll or give a player another chance at the same payout.
                            if ((attempt.cost > 0 || plugin.getConfigFile().isRequireInventorySpace())
                                    && !GravePayout.hasRoom(player.getInventory(), captured.getItems())) {
                                cancelClaim(identity, attempt);
                                claimFeedback(player, MessageAPI.colorize(plugin.getConfigFile().getFormatNeedSpace()));
                                return;
                            }
                            if (!attempt.beginDelivery()) { cancelClaim(identity, attempt); return; }
                            var payout = GravePayout.select(captured.getItems(), plugin.getConfigFile().getPercentageDrops(), () -> ThreadLocalRandom.current().nextInt(100));
                            if (attempt.cost > 0) {
                                if (!paidAllowed(player, attempt.cost) || !RecoveryFee.withdraw(player, attempt.cost)) {
                                    cancelClaim(identity, attempt);
                                    return;
                                }
                                plugin.getLogger().info("Vault recovery debit " + attempt.cost);
                                if (!plugin.isEnabled() || !player.isOnline() || !plugin.isLiveGrave(this)
                                        || !paidAllowed(player, attempt.cost) || !claimAllowed(player, proof)
                                        || !GravePayout.hasRoom(player.getInventory(), captured.getItems()))
                                    throw new IllegalStateException("Recovery changed during Vault payment");
                            }
                            List<java.util.concurrent.CompletableFuture<Void>> overflow = new ArrayList<>();
                            boolean displaced = GravePayout.deliver(player, payout, captured.getExp(), item -> {
                                var handler = plugin.getFullInventoryHandler();
                                if (handler != null) overflow.add(handler.giveItemAsync(player, item).toCompletableFuture());
                                else player.getWorld().dropItem(player.getLocation(), item);
                            });
                            if (overflow.isEmpty()) completeClaim(player, identity, displaced, attempt);
                            else java.util.concurrent.CompletableFuture.allOf(overflow.toArray(java.util.concurrent.CompletableFuture[]::new))
                                    .whenComplete((unused, deliveryFailure) -> finishOverflowClaim(player, identity, displaced, deliveryFailure, attempt));
                        } catch (RuntimeException payoutFailure) {
                            if (attempt.cost > 0) plugin.getLogger().severe("Reconcile Vault payment of " + attempt.cost + " against the retained claim");
                            plugin.getLogger().severe("Grave recovery interrupted after durable reservation; automatic replay is blocked. Inspect selected-claims.yml and retained grave data.");
                            finishUnreserved(attempt, ClaimResult.HELD);
                            claimFeedback(player, "\u00a7cRecovery was interrupted. This grave is held for administrator reconciliation; do not retry the payout.");
                        }
                    }
                    });
                }, retired).whenComplete((result, schedulingFailure) -> {
                    if (schedulingFailure != null || result != com.bencodez.simpleapi.folialib.enums.EntityTaskResult.SUCCESS) retired.run();
                });
            } catch (RuntimeException schedulingFailure) { retired.run(); }
        }); } catch (RuntimeException rejected) { finishUnreserved(attempt, reservationFailure(identity)); }
    }
    private void claimDeliveryCallback(ClaimAttempt attempt, String identity, Runnable work) {
        attempt.enterActor();
        try { claimCallback(attempt, identity, work); }
        finally { attempt.leaveActor(); }
    }
    private void claimCallback(ClaimAttempt attempt, String identity, Runnable work) {
        try { work.run(); }
        catch (RuntimeException failure) { finishUnreserved(attempt, reservationFailure(identity)); }
    }
    private ClaimResult reservationFailure(String identity) {
        return plugin.getGraveClaimLedger().isBlocked(identity) ? ClaimResult.HELD : ClaimResult.FAILED;
    }
    private void finishUnreserved(ClaimAttempt attempt, ClaimResult result) {
        attempt.releaseAdmissions();
        try {
            synchronized (this) {
                if (attempt.ownsClaim) { attempt.ownsClaim = false; releaseClaim(); }
            }
        } finally { attempt.finish(result); }
    }
    private void cancelClaim(String identity, ClaimAttempt attempt) {
        try { plugin.getGraveClaimLedger().cancel(identity).whenComplete((saved, failure) ->
                finishUnreserved(attempt, failure == null && Boolean.TRUE.equals(saved) ? ClaimResult.DENIED : ClaimResult.HELD)); }
        catch (RuntimeException rejected) { finishUnreserved(attempt, ClaimResult.HELD); }
    }
    private void finishOverflowClaim(Player player, String identity, boolean displaced, Throwable deliveryFailure, ClaimAttempt attempt) {
        if (attempt.sqlRemoval() != null) {
            // The prepared terminal path needs no player admission or Bukkit reads.
            claimCallback(attempt, identity, () -> {
                if (deliveryFailure == null) completeClaim(player, identity, displaced, attempt);
                else finishUnreserved(attempt, ClaimResult.HELD);
            });
            return;
        }
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable retired = () -> {
            if (started.compareAndSet(false, true)) finishUnreserved(attempt, ClaimResult.HELD);
        };
        try {
            plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityWithFallback(player, task -> {
                if (!started.compareAndSet(false, true)) return;
                claimDeliveryCallback(attempt, identity, () -> {
                if (deliveryFailure == null && player.isOnline() && plugin.isEnabled()) completeClaim(player, identity, displaced, attempt);
                else {
                    finishUnreserved(attempt, ClaimResult.HELD);
                    if (player.isOnline()) claimFeedback(player, "\u00a7cRecovery is held for administrator reconciliation; overflow delivery was not acknowledged.");
                }
                });
            }, retired).whenComplete((scheduled, failure) -> {
                if (failure != null || scheduled != com.bencodez.simpleapi.folialib.enums.EntityTaskResult.SUCCESS) retired.run();
            });
        } catch (RuntimeException rejected) { retired.run(); }
    }
    private void completeClaim(Player player, String identity, boolean displaced, ClaimAttempt attempt) {
        boolean receiptStarted = false;
        try {
            java.util.UUID recipientId = attempt.recipientId;
            synchronized (this) {
                remove = true; gravesConfig.setDestroyed(true);
                gravesConfig.setDestroyedTime(attempt.destroyedAt == 0 ? System.currentTimeMillis() : attempt.destroyedAt);
            }
            var sql = attempt.sqlRemoval();
            java.util.concurrent.CompletableFuture<Boolean> stored;
            if (sql == null) { plugin.removeGrave(this); stored = java.util.concurrent.CompletableFuture.completedFuture(true); }
            else stored = plugin.removeGrave(this, sql);
            // A PAID tombstone must not outrun its recoverable SQL intent. If
            // publication is HELD, RESERVED keeps the exact evidence for reconciliation.
            var paid = sql == null ? plugin.getGraveClaimLedger().paid(identity, recipientId)
                    : sql.durable().thenCompose(disposition -> disposition == com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Disposition.DURABLE
                        ? attempt.paidPublication().commit()
                        : java.util.concurrent.CompletableFuture.completedFuture(false));
            paid.whenComplete((value, failure) -> attempt.releasePaid());
            receiptStarted = true;
            final String successMessage = attempt.successMessage;
            final String displacedMessage = displaced ? attempt.displacedMessage : "";
            plugin.getTrustedGraveAccessStore().revokeForGraveAsync(identity);
            plugin.getGraveNavigation().invalidate(identity); removeTimer(); scheduleMarkerCleanup();
            // Register only after the gameplay transition; disk completion alone
            // cannot advertise success before recipient/state mutations finish.
            paid.thenCombine(stored, (receipt, written) -> Boolean.TRUE.equals(receipt) && Boolean.TRUE.equals(written))
                    .whenComplete((saved, failure) -> {
                boolean acknowledged = failure == null && Boolean.TRUE.equals(saved);
                if (!acknowledged) plugin.getLogger().severe("Grave payout completed but completion record could not be saved; durable reservation still prevents replay.");
                attempt.finish(acknowledged ? ClaimResult.COMPLETED : ClaimResult.HELD);
                if (acknowledged) try {
                    plugin.getBukkitScheduler().runTask(plugin, () -> {
                        if (!plugin.isEnabled() || !player.isOnline()) return;
                        if (!successMessage.isEmpty()) claimFeedback(player, successMessage);
                        if (!displacedMessage.isEmpty()) claimFeedback(player, displacedMessage);
                    }, player);
                } catch (RuntimeException retired) { plugin.getLogger().fine("Acknowledged grave payout feedback unavailable."); }
            });
        } finally {
            attempt.releaseSql();
            if (!receiptStarted) attempt.releasePaid();
            synchronized (this) { if (attempt.ownsClaim) { attempt.ownsClaim = false; releaseClaim(); } }
        }
    }
    private void claimFeedback(Player player, String message) {
        try { player.sendMessage(message); }
        catch (RuntimeException retired) { plugin.getLogger().fine("Grave recovery feedback unavailable on recipient."); }
    }
    /** Removal is committed already; region rejection must not abandon its admitted journal slot. */
    private void scheduleMarkerCleanup() {
        try { plugin.getBukkitScheduler().runTask(plugin, this::cleanupMarker, gravesConfig.getLocation()); }
        catch (RuntimeException rejected) {
            // Persist only the captured intent here. World/entity cleanup remains region-owned.
            synchronized (this) {
                GraveMarkerCleanup.Ticket ticket = cleanupTicket;
                if (ticket != null) { cleanupTicket = null; ticket.commit(); }
            }
            plugin.getLogger().warning("Grave removal completed; marker cleanup is retained while its region scheduler is unavailable.");
        }
    }
    private synchronized boolean prepareCleanup() {
        GraveMarkerCleanup cleanup = plugin.getMarkerCleanup();
        if (cleanup == null) return true;
        cleanupTicket = cleanup.prepare(gravesConfig); return cleanupTicket != null;
    }
    private synchronized void releaseClaim() {
        claimInProgress = false;
        if (!remove && cleanupTicket != null) { cleanupTicket.close(); cleanupTicket = null; }
        if (!remove && expiryDeadline > 0 && expiryDeadline <= System.currentTimeMillis()) removeGrave(GraveRemoveReason.EXPIRED);
    }
    private void cancelClaim(String identity) {
        plugin.getGraveClaimLedger().cancel(identity).whenComplete((saved, failure) -> releaseClaim());
    }
    private synchronized void cleanupMarker() {
        removeHologram();
        GraveMarkerCleanup cleanup = plugin.getMarkerCleanup();
        if (cleanup != null) {
            GraveMarkerCleanup.Ticket ticket = cleanupTicket; cleanupTicket = null;
            if (ticket != null) ticket.commit(); else cleanup.retain(gravesConfig);
            return;
        }
        // Legacy API/test seam when the selected lifecycle has not initialized.
        if (gravesConfig.getLocation().getWorld() == null || !gravesConfig.getLocation().getWorld().isChunkLoaded(gravesConfig.getLocation().getBlockX() >> 4, gravesConfig.getLocation().getBlockZ() >> 4)) return;
        if (gravesConfig.getLocation().getWorld() == null) return;
        // Cleanup does not force-load a chunk; a stored removed grave is already inaccessible.
        Location loc = gravesConfig.getLocation();
        if (!loc.getWorld().isChunkLoaded(loc.getBlockX() >> 4, loc.getBlockZ() >> 4)) return;
        Block block = loc.getBlock();
        Object owner = block.getMetadata("Grave").stream().filter(m -> m.getOwningPlugin() == plugin).map(org.bukkit.metadata.MetadataValue::value).findFirst().orElse(null);
        if (owner != this) return;
        if (itemDisplay != null) { itemDisplay.remove(); itemDisplay = null; }
        block.removeMetadata("Grave", plugin);
        if (isValid()) block.setType(Material.AIR);
    }
    /** Invoked only after a matching chunk-load event; never forces a chunk. */
    public void cleanupDeferredMarker() { if (remove) cleanupMarker(); }

	public boolean legacyClaimAllowed(Player player) {
        return isOwner(player) || (!plugin.getConfigFile().isBreakOtherGravesRequireBreakTime() && legacyBreakAllowed(player));
    }
    /** Rights shared by starting, progressing and completing the physical timed-break path. */
    public boolean legacyBreakAllowed(Player player) {
		if (isOwner(player)) return true;
		if (!plugin.getConfigFile().isBreakOtherGravesEnabled()) return false;
		if (plugin.getConfigFile().isBreakOtherGravesRequirePermission()
				&& !player.hasPermission("GraveStonesPlus.BreakOtherGraves")) return false;
		return canNonOwnerClaim();
	}

    public void removeCompass() { plugin.getGraveNavigation().invalidate(GraveIdentity.of(gravesConfig)); }

	public void checkBlockDisplay() {
		boolean hasDisplayEntities = true;
		try {
			@SuppressWarnings("unused")
			EntityType type = EntityType.ITEM_DISPLAY;
		} catch (NoSuchFieldError e) {
			hasDisplayEntities = false;
		}
		if (!hasDisplayEntities) {
			itemDisplay = null;
			return;
		}

		if (getStoredDisplayTypeOrDefault() != GraveDisplayType.DISPLAY_ENTITY) {
			itemDisplay = null;
			return;
		}

		if (!gravesConfig.getLocation().getBlock().getType().equals(Material.BARRIER)) {
			return;
		}

		if (gravesConfig.getDisplayUUID() != null) {
			Entity e = Bukkit.getEntity(gravesConfig.getDisplayUUID());
			if (e instanceof ItemDisplay && !e.isDead()) {
				itemDisplay = (ItemDisplay) e;
			}
		}

		if (itemDisplay == null) {
			itemDisplay = plugin.getGraveDisplayEntityHandler().getItemDisplay(this);
			if (itemDisplay != null && itemDisplay.isDead()) {
				itemDisplay = null;
			}
		}

		if (itemDisplay == null) {
			try {
				ItemDisplay created = plugin.getGraveDisplayEntityHandler().createDisplay(this);
				if (created != null) {
					itemDisplay = created;
					gravesConfig.setDisplayUUID(created.getUniqueId());
					created.getPersistentDataContainer().set(plugin.getKey(), PersistentDataType.INTEGER, 1);
				}
			} catch (Exception e) {
				plugin.debug(e);
			}
		}
        tagDisplay();
	}
}
