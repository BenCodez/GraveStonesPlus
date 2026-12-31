package com.bencodez.gravestonesplus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Timer;
import java.util.TimerTask;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionDefault;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.advancedcore.api.command.CommandHandler;
import com.bencodez.gravestonesplus.breaking.PlayerBreakManager;
import com.bencodez.gravestonesplus.commands.CommandLoader;
import com.bencodez.gravestonesplus.commands.executor.CommandGraveStonesPlus;
import com.bencodez.gravestonesplus.commands.tabcomplete.GraveStonesPlusTabCompleter;
import com.bencodez.gravestonesplus.config.Config;
import com.bencodez.gravestonesplus.events.GraveRemoveReason;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.graves.GraveDisplayEntityHandle;
import com.bencodez.gravestonesplus.graves.TrustedGraveAccess;
import com.bencodez.gravestonesplus.graves.TrustedGraveAccessStore;
import com.bencodez.gravestonesplus.graves.GraveReminderStore;
import com.bencodez.gravestonesplus.listeners.GraveBlockProtectionListener;
import com.bencodez.gravestonesplus.listeners.GraveClaimListener;
import com.bencodez.gravestonesplus.listeners.GraveCleanupListener;
import com.bencodez.gravestonesplus.listeners.PlayerDeathListener;
import com.bencodez.gravestonesplus.nbt.NBTConfigManager;
import com.bencodez.gravestonesplus.pluginhandles.PvpManagerHandle;
import com.bencodez.gravestonesplus.pluginhandles.SlimefunHandle;
import com.bencodez.gravestonesplus.storage.GraveLocations;
import com.bencodez.gravestonesplus.storage.GraveStorageManager;
import com.bencodez.gravestonesplus.storage.GravesConfig;
import com.bencodez.simpleapi.file.YMLConfig;
import com.bencodez.simpleapi.metrics.BStatsMetrics;
import com.bencodez.simpleapi.time.ParsedDuration;
import com.bencodez.simpleapi.updater.Updater;

import lombok.Getter;
import lombok.Setter;

public class GraveStonesPlus extends AdvancedCorePlugin {

	static {
		ConfigurationSerialization.registerClass(GravesConfig.class);
	}

	@Getter
	private ArrayList<CommandHandler> commands = new ArrayList<CommandHandler>();

	@Getter
	private NamespacedKey key = new NamespacedKey(this, "gravestoneplusholograms");

	@Getter
	private CommandLoader commandLoader;

	@Getter
	private List<Grave> graves = Collections.synchronizedList(new ArrayList<>());

	@Getter
	private List<Grave> brokenGraves = Collections.synchronizedList(new ArrayList<>());

	@Getter
	private GraveStorageManager storageManager;

	@Getter
	public static GraveStonesPlus plugin;

	@Getter
	@Setter
	private Updater updater;

	@Getter
	private GraveDisplayEntityHandle graveDisplayEntityHandler;

	private NBTConfigManager nbtConfigManager;
    private record ReloadFiles(String config, String graves, String nbt) { }
    private record RuntimeConfiguration(Config config, GraveLocations graves, NBTConfigManager nbt) { }
    private volatile RuntimeConfiguration runtimeConfiguration;
    public NBTConfigManager getNbtConfigManager() {
        RuntimeConfiguration current = runtimeConfiguration;
        return current == null ? nbtConfigManager : current.nbt();
    }

	@Getter
	private boolean nbtAPIHooked = false;

	@Getter
	private PlayerBreakManager playerBreakManager;

	@Getter
	private TrustedGraveAccessStore trustedGraveAccessStore;
    @Getter private com.bencodez.gravestonesplus.graves.FeatureIO featureIO;
    private volatile CompletableFuture<Void> pendingReload;
    private volatile boolean reloadRetired;
    private java.util.Set<Runnable> recreationAttempts;
    /** Runtime ownership includes historical objects outside the current grave lists. */
    public synchronized boolean registerRecreationAttempt(Runnable retirement) {
        if (reloadRetired || !isEnabled()) return false;
        if (recreationAttempts == null) recreationAttempts = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        return recreationAttempts.size() < 128 && recreationAttempts.add(retirement);
    }
    public synchronized void unregisterRecreationAttempt(Runnable retirement) {
        if (recreationAttempts != null) recreationAttempts.remove(retirement);
    }
    public void retireRecreationAttempts() {
        java.util.List<Runnable> attempts;
        synchronized (this) {
            reloadRetired = true;
            attempts = recreationAttempts == null ? java.util.List.of() : java.util.List.copyOf(recreationAttempts);
            if (recreationAttempts != null) recreationAttempts.clear();
        }
        attempts.forEach(Runnable::run);
    }

    @Getter private com.bencodez.gravestonesplus.graves.GraveMarkerCleanup markerCleanup;
    @Getter private com.bencodez.gravestonesplus.graves.GraveRestoration graveRestoration;
    @Getter private com.bencodez.gravestonesplus.graves.GraveClaimLedger graveClaimLedger;
    @Getter private com.bencodez.gravestonesplus.graves.GraveNavigation graveNavigation;

	@Getter
	private GraveReminderStore graveReminderStore;
	private com.bencodez.gravestonesplus.listeners.GraveReminderListener graveReminderListener;

    /** Restored records were already persisted; admission never republishes a partial startup list. */
    public void restoreActiveRecord(Grave grave) { if (!containsByKey(graves, grave)) graves.add(grave); }
    public void restoreBrokenRecord(Grave grave) { if (!containsByKey(brokenGraves, grave)) brokenGraves.add(grave); }
    /** Withdraw only this restored instance; its backend record remains pending, not broken. */
    public void withholdRestoredRecord(Grave grave) {
        synchronized (graves) { graves.remove(grave); }
    }


    /** Internal completion: SQL was already admitted and acknowledged; never issue a second UPSERT. */
    public void publishSqlCreatedGrave(Grave grave) { if (!containsByKey(graves, grave)) graves.add(grave); }
	public void addGrave(Grave grave) {
		if (grave == null || grave.getGravesConfig() == null) {
			return;
		}
		graves.add(grave);

		if (storageManager.isMySQL()) {
			storageManager.upsertGrave(grave.getGravesConfig(), false);
		} else {
            storageManager.flatDeathPublished(grave.getGravesConfig());
			storageManager.saveGravesFromObjects(graves);
		}
	}

	public void removeGrave(Grave grave) {
        if (grave == null || grave.getGravesConfig() == null) return;
        if (storageManager.isMySQL()) {
            var admitted = storageManager.reserveSqlTransition(
                    com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Kind.UPDATE, grave.getGravesConfig(), true);
            if (admitted == null) throw new java.util.concurrent.RejectedExecutionException("SQL removal capacity unavailable; lists unchanged");
            removeGrave(grave, admitted);
        } else {
            moveToBroken(grave);
            storageManager.flatDeathPublished(grave.getGravesConfig());
            storageManager.saveBrokenGravesFromObjects(brokenGraves);
            storageManager.saveGravesFromObjects(graves);
        }
    }
    /** Internal completion path for callers which reserved SQL capacity before payout.
     * The durable claim ledger remains the recovery authority if this acknowledgment is held. */
    public java.util.concurrent.CompletableFuture<Boolean> removeGrave(Grave grave,
            com.bencodez.gravestonesplus.storage.SqlRecoveryJournal.Reservation admitted) {
        java.util.Objects.requireNonNull(admitted, "SQL removal admission");
        moveToBroken(grave);
        return admitted.commit();
    }
    private void moveToBroken(Grave grave) {
        removeFromListByKey(graves, grave);
        if (!containsByKey(brokenGraves, grave)) brokenGraves.add(grave);
    }

    /**
     * Initiates asynchronous recreation. This legacy void method does not
     * guarantee changed state before return; await the future overload instead.
     */
	public void recreateBrokenGrave(Grave grave) {
		if (grave != null && grave.isRemove()) grave.createBrokenGrave();
	}

    public java.util.concurrent.CompletableFuture<Boolean> recreateBrokenGrave(Grave grave, Player actor) {
		return recreateBrokenGrave(grave, actor, actor != null);
	}

    /** Common recovery wrapper with an explicit marker policy for legacy callers. */
    public java.util.concurrent.CompletableFuture<Boolean> recreateBrokenGrave(Grave grave, Player actor,
            boolean createMarker) {
		if (grave == null || grave.getGravesConfig() == null) {
			return java.util.concurrent.CompletableFuture.completedFuture(false);
		}

        if (storageManager.isMySQL()) return grave.recreateAsync(actor, createMarker);
        if (grave.getGravesConfig().hasUnreadableItems() || containsByKey(graves, grave))
            return java.util.concurrent.CompletableFuture.completedFuture(false);
        // The stored active copy may only be this grave's own removal that a slow disk has not saved yet.
        // Decide after the pending writes. A real duplicate, or a removal that failed to save, still blocks.
        var unique = !storageManager.conflictsWithActive(grave.getGravesConfig())
                ? java.util.concurrent.CompletableFuture.completedFuture(true)
                : getFeatureIO().barrier().handle((saved, unavailable) -> unavailable == null
                        && !containsByKey(graves, grave) && !storageManager.conflictsWithActive(grave.getGravesConfig()));
        var completion = unique.thenCompose(allowed -> allowed ? grave.recreateAsync(actor, createMarker)
                : java.util.concurrent.CompletableFuture.completedFuture(false)).thenCompose(restored -> {
        if (!restored) return java.util.concurrent.CompletableFuture.completedFuture(false);
		if (!containsByKey(graves, grave)) {
			graves.add(grave);
		}
		removeFromListByKey(brokenGraves, grave);

		if (storageManager.isMySQL()) {
            return storageManager.saveRecreatedGrave(grave.getGravesConfig());
		}
		return storageManager.saveSnapshotFromObjects(graves, brokenGraves);
        });
		completion.whenComplete((success, failure) -> {
			if (failure != null) {
				getLogger().warning("Failed to recreate grave " + grave.getGravesConfig().getLocation()
						+ ": " + failure.getMessage());
			}
		});
		// Caller cancellation/completion affects only observation. The internal stage
		// must still move the lists and request persistence after recreation commits.
		return completion.copy();
	}

    /** Called only after SQL acknowledgment on the recreation's location owner; no second storage admission. */
    public void publishSqlRecreatedGrave(Grave grave) {
        publishSqlRecreation(grave, () -> true);
    }
    /** The acceptance callback contains only the lifecycle check and already-admitted terminal acknowledgment. */
    public boolean publishSqlRecreatedGrave(Grave grave, java.util.function.BooleanSupplier accept) {
        return publishSqlRecreation(grave, accept);
    }
    private boolean publishSqlRecreation(Grave grave, java.util.function.BooleanSupplier accept) {
        // Snapshot only matching references: publication failure must not leave a historical grave in the active list.
        String identity = buildGraveKey(grave);
        java.util.List<Grave> priorActive = snapshot(graves).stream().filter(value -> value != null && value.getGravesConfig() != null && identity.equals(buildGraveKey(value))).toList();
        java.util.List<Grave> priorBroken = snapshot(brokenGraves).stream().filter(value -> value != null && value.getGravesConfig() != null && identity.equals(buildGraveKey(value))).toList();
        try {
            if (!containsByKey(graves, grave)) graves.add(grave);
            removeFromListByKey(brokenGraves, grave);
            if (!accept.getAsBoolean()) throw new java.util.concurrent.CancellationException("Recreation publication retired");
            return true;
        } catch (RuntimeException | Error failure) {
            removeFromListByKey(graves, grave); removeFromListByKey(brokenGraves, grave);
            graves.addAll(priorActive); brokenGraves.addAll(priorBroken);
            throw failure;
        }
    }

	private boolean containsByKey(List<Grave> list, Grave grave) {
		if (list == null || grave == null || grave.getGravesConfig() == null
				|| grave.getGravesConfig().getLocation() == null
				|| grave.getGravesConfig().getWorldId() == null) {
			return false;
		}
		String key = buildGraveKey(grave);
		for (Grave g : snapshot(list)) {
			if (g != null && g.getGravesConfig() != null && key.equals(buildGraveKey(g))) {
				return true;
			}
		}
		return false;
	}

	private void removeFromListByKey(List<Grave> list, Grave grave) {
		if (list == null || grave == null || grave.getGravesConfig() == null
				|| grave.getGravesConfig().getLocation() == null
				|| grave.getGravesConfig().getWorldId() == null) {
			return;
		}
        String key = buildGraveKey(grave);
        synchronized (list) { list.removeIf(g -> g != null && g.getGravesConfig() != null && key.equals(buildGraveKey(g))); }
	}

	public void callEventSync(final Event event) {
		if (Bukkit.isPrimaryThread()) {
			Bukkit.getPluginManager().callEvent(event);
		} else {

			plugin.getBukkitScheduler().runTask(plugin, () -> {
				Bukkit.getPluginManager().callEvent(event);
			});
		}
	}

	private String buildGraveKey(Grave grave) {
		GravesConfig cfg = grave.getGravesConfig();
		return cfg.getUuid().toString() + "|" + cfg.getWorldId().toString() + "|"
				+ cfg.getLocation().getBlockX() + "," + cfg.getLocation().getBlockY() + ","
				+ cfg.getLocation().getBlockZ() + "|" + cfg.getTime();
	}

	@Override
	public void onPostLoad() {
		if (featureIO != null && !featureIO.isGenerationReleased()) throw new IllegalStateException("Previous grave disk owner is still draining; cannot reload selected state yet");
        graves = Collections.synchronizedList(new ArrayList<Grave>());
        brokenGraves = Collections.synchronizedList(new ArrayList<Grave>());
        selectedInitialized = false;
        var owner = new com.bencodez.gravestonesplus.graves.FeatureIO(getDataFolder().toPath());
        featureIO = owner; reloadRetired = false;
        owner.ready().whenComplete((available, failure) -> {
            if (failure != null || !Boolean.TRUE.equals(available)) {
                getLogger().severe("Grave storage initialization blocked by installation generation ownership.");
                try { getBukkitScheduler().runTask(this, () -> {
                    if (featureIO == owner && !reloadRetired && isEnabled()) Bukkit.getPluginManager().disablePlugin(this);
                }); } catch (RuntimeException retired) { /* No selected state or lease was acquired. */ }
                return;
            }
            try { getBukkitScheduler().runTask(this, () -> {
                if (featureIO != owner || reloadRetired || !isEnabled()) return;
                try { initializeSelectedState(); }
                catch (RuntimeException | Error unavailable) {
                    getLogger().severe("Grave storage initialization incomplete; existing records remain withheld.");
                    Bukkit.getPluginManager().disablePlugin(this);
                }
            }); } catch (RuntimeException rejected) {
                reloadRetired = true;
                owner.abandonStartup();
                getLogger().severe("Grave storage initialization owner is unavailable.");
            }
        });
    }
    private boolean selectedInitialized;
    private void initializeSelectedState() {
        gravesConfig = new GraveLocations(this);
        graveClaimLedger = new com.bencodez.gravestonesplus.graves.GraveClaimLedger(
            new com.bencodez.gravestonesplus.graves.DurableFeatureState(featureIO,
                featureIO.storeRoot(getDataFolder().toPath()).resolve("selected-claims.yml"), 8192),
            featureIO.storeRoot(getDataFolder().toPath()).resolve("selected-claim-archive"));
        markerCleanup = new com.bencodez.gravestonesplus.graves.GraveMarkerCleanup(this,
            new com.bencodez.gravestonesplus.graves.DurableFeatureState(featureIO,
                featureIO.storeRoot(getDataFolder().toPath()).resolve("selected-marker-cleanup.yml"), 8192));
        graveNavigation = new com.bencodez.gravestonesplus.graves.GraveNavigation(this);
        trustedGraveAccessStore = new TrustedGraveAccessStore(this);
		graveReminderStore = new GraveReminderStore(this);
		graveDisplayEntityHandler = new GraveDisplayEntityHandle(this);

		graves = Collections.synchronizedList(new ArrayList<Grave>());
		brokenGraves = Collections.synchronizedList(new ArrayList<Grave>());

		storageManager = new GraveStorageManager(this);
		storageManager.init();

        graveRestoration = new com.bencodez.gravestonesplus.graves.GraveRestoration(this, storageManager);
        graveRestoration.start();
        selectedInitialized = true;

		commandLoader = new CommandLoader(this);
		commandLoader.loadCommands();

		playerBreakManager = new PlayerBreakManager(this);
		playerBreakManager.start();

		Bukkit.getPluginManager().registerEvents(new PlayerDeathListener(this), this);
		Bukkit.getPluginManager().registerEvents(new GraveClaimListener(this), this);
		Bukkit.getPluginManager().registerEvents(new GraveCleanupListener(this), this);
		Bukkit.getPluginManager().registerEvents(new GraveBlockProtectionListener(this), this);
		graveReminderListener = new com.bencodez.gravestonesplus.listeners.GraveReminderListener(this);
		Bukkit.getPluginManager().registerEvents(graveReminderListener, this);
		graveReminderListener.start();

		plugin.debug("Graves type: " + configFile.getGraveDisplayTypeEnum().name());

		getCommand("gravestonesplus").setExecutor(new CommandGraveStonesPlus(this));
		getCommand("gravestonesplus").setTabCompleter(new GraveStonesPlusTabCompleter(this));

		if (getConfigFile().isGlowingEffectNearGrave()) {
			new Timer().schedule(new TimerTask() {
				@Override
				public void run() {
					if (getConfigFile().isGlowingEffectNearGrave() && plugin != null) {
                        for (Grave grave : activeGraveSnapshot()) refreshGraveGlow(grave);
					} else {
						cancel();
					}
				}
			}, 1000 * 10, 1000 * 5);
		}

		Permission perm = Bukkit.getPluginManager().getPermission("GraveStonesPlus.BreakOtherGraves");
		if (perm != null) {
			if (configFile.isGiveBreakOtherGravesPermission()) {
				perm.setDefault(PermissionDefault.TRUE);
				getLogger().info(
						"Giving GraveStonesPlus.BreakOtherGraves permission by default, can be disabled in the config");
			} else {
				perm.setDefault(PermissionDefault.OP);
			}
		}

		if (Bukkit.getPluginManager().isPluginEnabled("PvPManager")) {
			pvpManager = new PvpManagerHandle(this);
		}
		if (Bukkit.getPluginManager().isPluginEnabled("Slimefun")) {
			slimefun = new SlimefunHandle(this);
		}

		if (Bukkit.getPluginManager().isPluginEnabled("NBTAPI")) {
			nbtAPIHooked = true;
		} else {
			plugin.getLogger().info("NBTAPI not found, some features may not work.");
			nbtAPIHooked = false;
		}

		plugin.getBukkitScheduler().runTaskAsynchronously(plugin, new Runnable() {
			@Override
			public void run() {
				new BStatsMetrics(plugin, 11838);
			}
		});

		plugin.getBukkitScheduler().runTaskAsynchronously(this, new Runnable() {
			@Override
			public void run() {
				setUpdater(new Updater(plugin, 95132, false));
			}
		});

		if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            try {
                placeholderCleanup = com.bencodez.gravestonesplus.pluginhandles.GraveExpansion.install(this);
            } catch (RuntimeException | LinkageError unavailable) {
                getLogger().warning("PlaceholderAPI integration unavailable. Grave handling remains enabled.");
            }
        }
        plugin.getLogger().info("Enabled GraveStonesPlus!");
	}

	@Getter
	private PvpManagerHandle pvpManager;

	@Getter
	private SlimefunHandle slimefun;

	@Override
	public void onPreLoad() {
		plugin = this;
		configFile = new Config(this);
		configFile.reloadData();
        reportSettings(configFile);
		nbtConfigManager = new NBTConfigManager(this);
		updateAdvancedCoreHook();
	}

    private Runnable placeholderCleanup;

    @Override
    public void onUnLoad() {
        if (placeholderCleanup != null) {
            try { placeholderCleanup.run(); }
            catch (RuntimeException | LinkageError failure) { getLogger().warning("Placeholder cleanup failed"); }
            placeholderCleanup = null;
        }
        synchronized (this) {
            reloadRetired = true;
            CompletableFuture<Void> reload = pendingReload;
            if (reload != null) reload.completeExceptionally(new IllegalStateException("Grave reload lifecycle retired"));
        }

        retireRecreationAttempts();
        for (Grave grave : activeGraveSnapshot()) grave.retireAcknowledgments();
        for (Grave grave : brokenGraveSnapshot()) grave.retireAcknowledgments();
		if (graveRestoration != null) graveRestoration.retire();
        if (markerCleanup != null) markerCleanup.retire();
		if (graveReminderListener != null) graveReminderListener.stop();
		if (graveReminderStore != null) graveReminderStore.close();
		if (playerBreakManager != null) {
			playerBreakManager.stop();
		}

		// For flatfile, persist lists once at shutdown.
		if (selectedInitialized && storageManager != null && !storageManager.isMySQL()) {
			storageManager.saveBrokenGravesFromObjects(brokenGraves);
			storageManager.saveGravesFromObjects(graves);
		}

		if (storageManager != null) {
			storageManager.close();
		}

        if (featureIO != null) featureIO.close();
		for (Grave grave : activeGraveSnapshot()) {
			grave.removeHologram();
			grave.removeTimer();
		}

		plugin = null;
	}

	@Override
    public void reload() {
        reloadAsync();
    }

    private void reportSettings(Config config) {
        java.util.List<String> issues = com.bencodez.gravestonesplus.graves.DeathPolicy.validate(config.getData());
        if (!issues.isEmpty()) getLogger().warning("Check these configuration keys: " + issues.stream().limit(20).toList());
    }

    /**
     * Reloads the files off-thread and completes after the Bukkit owner has
     * published the new configuration. The legacy void method initiates this
     * work asynchronously; callers requiring new settings must await this future.
     * Its descriptor is preserved, but synchronous completion is not promised.
     */
    public CompletableFuture<Void> reloadAsync() {
        final CompletableFuture<Void> completion;
        final com.bencodez.gravestonesplus.graves.FeatureIO diskOwner;
        synchronized (this) {
            if (reloadRetired || !isEnabled() || featureIO == null) return CompletableFuture.failedFuture(
                    new IllegalStateException("Grave configuration lifecycle is unavailable"));
            if (pendingReload != null && !pendingReload.isDone()) return CompletableFuture.failedFuture(
                    new IllegalStateException("A grave configuration reload is already pending"));
            completion = new CompletableFuture<>();
            pendingReload = completion;
            diskOwner = featureIO;
            if (playerBreakManager != null) playerBreakManager.invalidateAuthorization();
        }
        try {
            diskOwner.submit(() -> {
                java.io.File nbtRules = new java.io.File(getDataFolder(), "nbt_rules.yml");
                if (!nbtRules.exists()) saveResource("nbt_rules.yml", false);
                return new ReloadFiles(readReloadFile(configFile.getdFile()),
                        readReloadFile(gravesConfig.getdFile()), readReloadFile(nbtRules));
            }).whenComplete((loaded, failure) -> {
                if (failure != null) {
                    getLogger().severe("Grave configuration reload failed; inspect configuration before retrying.");
                    completion.completeExceptionally(failure);
                    return;
                }
                try {
                    getBukkitScheduler().runTask(this, () -> {
                        if (reloadRetired || !isEnabled() || featureIO != diskOwner || pendingReload != completion || completion.isDone()) {
                            completion.completeExceptionally(new IllegalStateException("Grave reload lifecycle retired"));
                            return;
                        }
                        RuntimeConfiguration previous = runtimeConfiguration;
                        boolean published = false;
                        try {
                            Config preparedConfig = Config.prepare(this, parseReloadFile(loaded.config()));
                            reportSettings(preparedConfig);
                            GraveLocations preparedGraves = GraveLocations.prepare(this, parseReloadFile(loaded.graves()));
                            NBTConfigManager preparedNbt = NBTConfigManager.prepare(this,
                                    parseReloadFile(loaded.nbt()), preparedConfig.getKeepItemsWithLore());
                            runtimeConfiguration = new RuntimeConfiguration(preparedConfig, preparedGraves, preparedNbt);
                            published = true;
                            updateAdvancedCoreHook(); reloadAdvancedCore(false);
                            for (Grave grave : activeGraveSnapshot()) getBukkitScheduler().runTask(this,
                                    () -> grave.checkTimeLimit(getConfigFile().getGraveTimeLimit()), grave.getGravesConfig().getLocation());
                            completion.complete(null);
                        } catch (RuntimeException ownerFailure) {
                            if (published) {
                                runtimeConfiguration = previous;
                                try { updateAdvancedCoreHook(); }
                                catch (RuntimeException rollbackFailure) { ownerFailure.addSuppressed(rollbackFailure); }
                            }
                            getLogger().severe("Grave reload owner publication failed; inspect configuration before retrying.");
                            completion.completeExceptionally(ownerFailure);
                        }
                    });
                } catch (RuntimeException schedulingFailure) {
                    completion.completeExceptionally(schedulingFailure);
                }
            });
        } catch (RuntimeException admissionFailure) {
            completion.completeExceptionally(admissionFailure);
        }
        // Observers cannot cancel or forge the internal publication boundary.
        return completion.copy();
    }

    /** Read bytes only on I/O; Bukkit YAML deserialization runs on the publication owner. */
    private static String readReloadFile(java.io.File file) {
        final int limit = 16 * 1024 * 1024;
        try (var input = java.nio.file.Files.newInputStream(file.toPath())) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) throw new IllegalStateException("Grave reload file exceeds capacity");
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) {
            throw new IllegalStateException("Grave configuration file cannot be read", failure);
        }
    }
    private static org.bukkit.configuration.file.YamlConfiguration parseReloadFile(String text) {
        var data = new org.bukkit.configuration.file.YamlConfiguration();
        try { data.loadFromString(text); return data; }
        catch (org.bukkit.configuration.InvalidConfigurationException failure) {
            throw new IllegalStateException("Grave configuration file cannot be parsed", failure);
        }
    }

	private void updateAdvancedCoreHook() {
		getJavascriptEngine().put("GraveStonesPlus", this);
		setConfigData(new YMLConfig(plugin, getConfigFile().getData()) {
			@Override
			public void setValue(String path, Object value) {
				getConfigFile().setValue(path, value);
			}

			@Override
			public void saveData() {
				getConfigFile().saveData();
			}

			@Override
			public void createSection(String key) {
				getConfigFile().createSection(key);
			}
		});
		setLoadUserData(false);
		setLoadVault(false);
	}

	private Config configFile;
    public Config getConfigFile() {
        RuntimeConfiguration current = runtimeConfiguration;
        return current == null ? configFile : current.config();
    }

	private GraveLocations gravesConfig;
    public GraveLocations getGravesConfig() {
        RuntimeConfiguration current = runtimeConfiguration;
        return current == null ? gravesConfig : current.graves();
    }

    private List<Grave> limitGraveSnapshot() {
        List<Grave> result = activeGraveSnapshot();
        if (getGraveRestoration() == null) return result;
        java.util.Set<String> identities = new java.util.HashSet<>();
        for (Grave grave : result) identities.add(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()));
        for (Grave grave : getGraveRestoration().pendingActiveForLimits()) {
            String identity = com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig());
            if (identities.add(identity)) result.add(grave);
        }
        return result;
    }
	public int numberOfGraves(UUID uuid) {
		int num = 0;
		for (Grave grave : limitGraveSnapshot()) {
            if (grave.isRemove() || grave.getGravesConfig().isDestroyed() || grave.isLimitPayoutPending()
                    || (getGraveRestoration() != null && (getGraveRestoration().hasPendingLimitRemoval(grave)
                        || getGraveRestoration().isCreationReplacement(grave)))) continue;
			if (grave.getGravesConfig().getUuid().equals(uuid)) {
				num++;
			}
		}
		return num;
	}

	public Grave getOldestGrave(UUID uuid) {
		Grave oldest = null;
		for (Grave grave : limitGraveSnapshot()) {
            if (grave.isRemove() || grave.getGravesConfig().isDestroyed() || grave.isLimitPayoutPending()
                    || (getGraveRestoration() != null && (getGraveRestoration().hasPendingLimitRemoval(grave)
                        || getGraveRestoration().isCreationReplacement(grave)))) continue;
			if (grave.getGravesConfig().getUuid().equals(uuid)) {
				if (oldest == null) {
					oldest = grave;
				}
				if (grave.getGravesConfig().getTime() < oldest.getGravesConfig().getTime()) {
					oldest = grave;
				}
			}
		}
		return oldest;
	}

	public List<Grave> getGraves(Player player) {
		ArrayList<Grave> ownedGraves = new ArrayList<Grave>();
		for (Grave grave : activeGraveSnapshot()) {
			if (grave.isOwner(player)) {
				ownedGraves.add(grave);
			}
		}
		return ownedGraves;
	}

	/** Graves the player may navigate to; recovery is checked separately. */
	public List<Grave> getAccessibleGraves(Player player) {
		ArrayList<Grave> result = new ArrayList<Grave>();
		for (Grave grave : activeGraveSnapshot()) if (canTrack(grave, player)) result.add(grave);
		return result;
	}

	public List<Grave> getBrokenGraves(Player player) {
		ArrayList<Grave> ownedGraves = new ArrayList<Grave>();
		for (Grave grave : brokenGraveSnapshot()) {
			if (grave.isOwner(player)) {
				ownedGraves.add(grave);
			}
		}
		return ownedGraves;
	}

	public List<Grave> getGraves(String player) {
		ArrayList<Grave> ownedGraves = new ArrayList<Grave>();
		for (Grave grave : activeGraveSnapshot()) {
			if (grave.isOwner(player)) {
				ownedGraves.add(grave);
			}
		}
		return ownedGraves;
	}

	public Grave getLatestGrave(Player player) {
		long time = 0;
		Grave cGrave = null;
		for (Grave grave : getGraves(player)) {
			long cTime = grave.getGravesConfig().getTime();
			if (cTime > time) {
				time = cTime;
				cGrave = grave;
			}
		}
		return cGrave;
	}

    private static List<Grave> snapshot(List<Grave> list) { synchronized (list) { return new ArrayList<>(list); } }
    public List<Grave> activeGraveSnapshot() { synchronized (graves) { return new ArrayList<>(graves); } }
    public List<Grave> brokenGraveSnapshot() { synchronized (brokenGraves) { return new ArrayList<>(brokenGraves); } }
    /** Startup logical records may be unloaded; native glow/marker work stays on their region. */
    public void refreshGraveGlow(Grave grave) {
        org.bukkit.Location location = grave.getGravesConfig().getLocation();
        if (location == null || location.getWorld() == null) return;
        getBukkitScheduler().runTask(this, () -> {
            if (!isEnabled() || grave.isRemove() || grave.getGravesConfig().isDestroyed()
                    || !getConfigFile().isGlowingEffectNearGrave()
                    || !location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) return;
            if (grave.isValid()) grave.checkGlowing();
            else if (graveRestoration != null) graveRestoration.retainMarkerRepair(grave);
        }, location);
    }
    /** Eligibility reads only stored state; never probes blocks or loads chunks. */
    public boolean isLiveGrave(Grave grave) {
        if (grave == null || grave.isRemove() || grave.getGravesConfig().isDestroyed()
                || com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()) == null
                || storageManager != null && storageManager.isRecreationPending(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()))) return false;
        long deadline = grave.getExpiryDeadline();
        if (deadline > 0 && deadline <= System.currentTimeMillis()) return false;
        synchronized (graves) { return graves.contains(grave); }
    }
    public boolean canRecover(Grave grave, Player player) {
        return isLiveGrave(grave) && player != null && (grave.isOwner(player)
                || trustedGraveAccessStore.allows(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()), player.getUniqueId(), TrustedGraveAccess.Kind.RECOVER));
    }
    public boolean canTrack(Grave grave, Player player) {
        return isLiveGrave(grave) && player != null && !graveClaimLedger.isBlocked(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()))
                && (grave.isOwner(player) || trustedGraveAccessStore.allows(com.bencodez.gravestonesplus.graves.GraveIdentity.of(grave.getGravesConfig()), player.getUniqueId(), TrustedGraveAccess.Kind.TRACK));
    }
}
