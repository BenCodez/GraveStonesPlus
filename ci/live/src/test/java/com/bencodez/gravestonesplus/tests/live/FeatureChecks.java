package com.bencodez.gravestonesplus.tests.live;

import static com.bencodez.gravestonesplus.tests.live.LiveProbe.require;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.commands.GraveDiagnostics;
import com.bencodez.gravestonesplus.events.*;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.graves.TrustedGraveAccess.Kind;
import com.bencodez.gravestonesplus.listeners.ItemRuleEvaluator;
import com.bencodez.gravestonesplus.listeners.PlayerDeathListener;
import com.bencodez.gravestonesplus.pluginhandles.RecoveryFee;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;

/** Paper and Spigot only. Async callbacks return to the server before touching players. */
final class FeatureChecks implements Listener {
    private final GraveStonesPlus plugin;
    private final LiveProbe probe;
    private final UUID helper = UUID.fromString("90184701-d51c-48c9-9b13-ef947acda391");
    private boolean interacted;
    private boolean veto, vetoed, cancelRemoval, removalCancelled;
    private final String scenario;
    FeatureChecks(LiveProbe probe, GraveStonesPlus plugin, String scenario) {
        this.plugin = plugin;
        this.probe = probe;
        this.scenario = scenario;
    }

    @EventHandler public void interact(GraveInteractEvent event) {
        if (event.getInteractionType() == GraveInteractionType.RIGHT_CLICK) {
            interacted = true;
            event.setCancelled(true);
        }
    }

    @EventHandler public void placement(GravePlacementEvent event) {
        if (veto) {
            vetoed = true;
            event.setCancelled(true);
        }
    }

    @EventHandler public void removal(GraveRemoveEvent event) {
        if (cancelRemoval && event.getReason() == GraveRemoveReason.MANUAL_REMOVE) {
            removalCancelled = true;
            event.setCancelled(true);
        }
    }

    private void mark(String name) { probe.getLogger().info("FEATURE_OK " + scenario + " " + name); }

    private void expect(Player p, CompletableFuture<Boolean> operation, boolean wanted, String name, Runnable next) {
        operation.whenComplete((ok, error) -> probe.later(p, 1, () -> {
            require(error == null && Boolean.valueOf(wanted).equals(ok), name + " result " + ok + " " + error);
            mark(name);
            next.run();
        }));
    }

    void beforeDeath(Player p) {
        require(plugin.getStorageManager().hasInitializedBackend(), "backend not ready");
        var world = p.getWorld().getName();
        var config = plugin.getConfigFile().getData();
        var item = p.getInventory().getItem(0);
        var rules = ItemRuleEvaluator.forPlayer(plugin, p);
        require(rules.evaluate(item) == ItemRuleEvaluator.Outcome.GRAVE_DEFAULT, "default item routing");
        var cursed = new ItemStack(Material.IRON_SWORD);
        cursed.addUnsafeEnchantment(Enchantment.VANISHING_CURSE, 1);
        require(rules.evaluate(cursed) == ItemRuleEvaluator.Outcome.VANISH, "curse");
        var meta = cursed.getItemMeta();
        meta.setLore(List.of("kept"));
        cursed.setItemMeta(meta);
        var lore = new ItemRuleEvaluator(i -> false, i -> false, "kept", i -> false, i -> false);
        require(lore.evaluate(cursed) == ItemRuleEvaluator.Outcome.KEEP_LORE, "lore priority");
        var copy = cursed.clone();
        require(ItemRuleEvaluator.inspect(plugin, p, cursed).toString().contains("IRON_SWORD") && copy.equals(cursed),
                "item inspection changed item");
        if (scenario.equals("paid-death")) {
            require(RecoveryFee.price(plugin) == 14, "configured price");
        } else {
            require(RecoveryFee.price(plugin) == 0 && !RecoveryFee.withdraw(p, 0), "free default");
            require(Bukkit.getPluginManager().getPlugin("Vault") == null && !RecoveryFee.withdraw(p, 10), "Vault fallback");
        }
        var overflow = new ArrayList<ItemStack>();
        var inventory = p.getInventory();
        for (int i = 1; i < 36; i++) inventory.setItem(i, new ItemStack(Material.STONE, 64));
        var displaced = Map.of(0, new ItemStack(Material.GOLD_INGOT, 4));
        require(!GravePayout.hasRoom(inventory, displaced) && GravePayout.deliver(p, displaced, 0, overflow::add)
                && overflow.equals(List.of(new ItemStack(Material.GOLD_INGOT, 4)))
                && inventory.getItem(0).equals(new ItemStack(Material.DIAMOND, 13)), "overflow delivery");
        for (int i = 1; i < 36; i++) inventory.clear(i);
        require(GravePayout.hasRoom(inventory, displaced), "displaced storage");
        mark("items-and-fee");
        var listener = new PlayerDeathListener(plugin);
        String path = "WorldRules." + world;
        config.set(path + ".GraveLimit", 2);
        config.set("LimitPermissions.live", 7);
        require(DeathPolicy.limit(config, world, 10, p::hasPermission) == 2, "world limit");
        var permissions = p.addAttachment(probe);
        permissions.setPermission("gravestonesplus.limit.live", true);
        require(DeathPolicy.limit(config, world, 10, p::hasPermission) == 7, "permission limit");
        try {
            for (String rule : List.of("DROP", "AMBIGUOUS", "KEEP", "DENIED", "VETO")) {
                boolean ambiguous = rule.equals("AMBIGUOUS");
                var expected = new ArrayList<ItemStack>();
                for (ItemStack slot : inventory.getContents()) {
                    if (slot != null && !slot.getType().isAir() && (!ambiguous || slot.getType() == Material.DIAMOND))
                        expected.add(slot.clone());
                }
                require(expected.size() == (ambiguous ? 1 : 3), "death fixture inventory");
                expected.add(new ItemStack(Material.COAL));
                var drops = new ArrayList<ItemStack>();
                for (ItemStack stack : expected) drops.add(stack.clone());
                var event = new PlayerDeathEvent(p, DamageSource.builder(DamageType.GENERIC).build(), drops, 9, "probe");
                String cause = p.getLastDamageCause() == null ? "CUSTOM" : p.getLastDamageCause().getCause().name();
                config.set(path + ".DeathCauses." + cause, switch (rule) {
                    case "AMBIGUOUS", "KEEP" -> "KEEP";
                    case "DROP" -> "DROP";
                    default -> "GRAVE";
                });
                permissions.setPermission("GraveStonesPlus.AllowGrave", !rule.equals("DENIED"));
                veto = rule.equals("VETO");
                listener.onPlayerDeath(event);
                boolean kept = rule.equals("KEEP");
                require(event.getKeepInventory() == kept && event.getKeepLevel() == kept
                        && event.getDroppedExp() == (kept ? 0 : 9), "death policy " + rule);
                require(event.getDrops().equals(kept ? List.of(new ItemStack(Material.COAL)) : expected), "native drops " + rule);
            }
            require(vetoed && plugin.getGraves(p).isEmpty(), "placement veto");
        } finally {
            veto = false;
            permissions.remove();
            config.set("WorldRules", null);
            config.set("LimitPermissions", null);
        }
        mark("policies-and-placement");
    }

    private void protect(Player p, Grave grave) {
        var marker = grave.getGravesConfig().getLocation().getBlock();
        require(grave.isValid() && grave.isGrave(marker), "invalid " + marker.getType());
        var hit = new BlockBreakEvent(marker, p);
        Bukkit.getPluginManager().callEvent(hit);
        require(hit.isCancelled(), "direct marker break");
        var click = new org.bukkit.event.player.PlayerInteractEvent(p, Action.RIGHT_CLICK_BLOCK, null,
                marker, BlockFace.UP, org.bukkit.inventory.EquipmentSlot.HAND);
        Bukkit.getPluginManager().callEvent(click);
        require(interacted && click.useInteractedBlock() == Event.Result.DENY, "interaction veto");
        require(!plugin.getPlayerBreakManager().handleOwnerHit(p, grave), "instant timed break");
        require(plugin.getPlayerBreakManager().getOwnerActiveBreaks().containsKey(p.getUniqueId()), "break did not start");
        plugin.getPlayerBreakManager().cancelOwnerBreak(p.getUniqueId());
        require(!plugin.getPlayerBreakManager().getOwnerActiveBreaks().containsKey(p.getUniqueId()), "break not cancelled");
        var normal = marker.getRelative(BlockFace.EAST);
        var explosion = new EntityExplodeEvent(p, marker.getLocation(), new ArrayList<>(List.of(marker, normal)),
                1f, ExplosionResult.DESTROY);
        Bukkit.getPluginManager().callEvent(explosion);
        require(explosion.blockList().equals(List.of(normal)), "explosion protection");
        var piston = new BlockPistonExtendEvent(normal, List.of(marker), BlockFace.WEST);
        Bukkit.getPluginManager().callEvent(piston);
        require(piston.isCancelled(), "piston protection");
        var drops = new BlockDropItemEvent(marker, marker.getState(), p, new ArrayList<>());
        Bukkit.getPluginManager().callEvent(drops);
        require(drops.isCancelled(), "marker drops");
        if (normal.isEmpty()) {
            normal.setType(Material.WATER, false);
            try {
                var flow = new BlockFromToEvent(normal, marker);
                Bukkit.getPluginManager().callEvent(flow);
                require(flow.isCancelled(), "water protection");
            } finally { normal.setType(Material.AIR, false); }
        }
        cancelRemoval = true;
        try { grave.removeGrave(GraveRemoveReason.MANUAL_REMOVE); }
        finally { cancelRemoval = false; }
        require(removalCancelled && grave.isValid() && plugin.isLiveGrave(grave), "cancelled removal");
        mark("protection");
    }

    private void reminder(Player p, Grave grave, boolean first) {
        long time = grave.getGravesConfig().getTime();
        long deadline = time + 3_600_000L;
        var key = GraveReminderKey.of(p.getUniqueId(), p.getUniqueId(), time, "expiry", deadline);
        var notices = List.of(new GraveReminderStore.Notice(key, deadline, "Live expiry"));
        var store = plugin.getGraveReminderStore();
        require(store.isReady(), "reminders unavailable");
        long now = System.currentTimeMillis();
        if (first) {
            require(store.deliver(notices, now, batch -> false).isEmpty(), "false acknowledgment");
            require(store.deliver(notices, now, batch -> {
                p.sendMessage(batch.getFirst().description());
                return true;
            }).equals(notices), "first reminder");
        }
        require(store.deliver(notices, now, batch -> { throw new AssertionError("duplicate reminder"); }).isEmpty(),
                "reminder replay");
        mark("reminder");
    }

    void afterDeath(Player p, Grave grave, Runnable done) {
        require(plugin.canTrack(grave, p) && plugin.canRecover(grave, p) && grave.canPlayerBreak(p)
                && grave.canViewContents(p), "owner access");
        require(plugin.getLatestGrave(p) == grave && plugin.getOldestGrave(p.getUniqueId()) == grave
                && plugin.numberOfGraves(p.getUniqueId()) == 1, "grave index");
        protect(p, grave);
        if (scenario.equals("paid-death")) {
            paid(p, grave, done);
            return;
        }
        if (scenario.startsWith("head-") || scenario.startsWith("display-")) {
            variant(p, grave, done);
            return;
        }
        reminder(p, grave, true);
        long expires = System.currentTimeMillis() + 3_600_000;
        require(!p.hasPermission("GraveStonesPlus.Trust"), "non-op has trust");
        expect(p, grave.grantHelper(p, helper, Kind.TRACK, expires), false, "denied-grant", () -> {
            var permissions = p.addAttachment(probe);
            permissions.setPermission("GraveStonesPlus.Trust", true);
            permissions.setPermission("GraveStonesPlus.Compass", true);
            permissions.setPermission("GraveStonesPlus.Graves", true);
            permissions.setPermission("GraveStonesPlus.Diagnose", true);
            var nav = plugin.getGraveNavigation();
            require(nav.select(p, grave) && nav.target(p) == grave && !grave.getNavigationMessage(p).isBlank(), "navigation");
            require(p.performCommand("gsp compass"), "compass dispatch");
            require(p.performCommand("gsp diagnose"), "diagnose dispatch");
            require(p.performCommand("gsp search * active"), "search dispatch");
            require(GraveDiagnostics.recent(plugin.activeGraveSnapshot(), List.of(), p.getName(), 1)
                    .equals(List.of(grave)), "diagnostics");
            expect(p, grave.grantHelper(p, helper, Kind.TRACK, expires), true, "track-grant", () -> {
                String id = GraveIdentity.of(grave.getGravesConfig());
                var store = plugin.getTrustedGraveAccessStore();
                require(store.allows(id, helper, Kind.TRACK) && !store.allows(id, helper, Kind.RECOVER)
                        && store.list(id).size() == 1, "trust separation");
                var compass = p.getInventory().getItem(0);
                require(compass != null && compass.getType() == Material.COMPASS, "compass not issued");
                var meta = (CompassMeta) compass.getItemMeta();
                require(meta.hasLodestone() && !meta.isLodestoneTracked() && id.equals(meta.getPersistentDataContainer()
                        .get(new NamespacedKey(plugin, "graveidentity"), PersistentDataType.STRING)), "wrong compass");
                nav.refresh(p);
                p.getInventory().clear();
                require(p.performCommand("gsp graves"), "graves command");
                probe.later(p, 1, () -> {
                    require(p.getOpenInventory().getTopInventory().getType() == org.bukkit.event.inventory.InventoryType.CHEST
                            && !p.getOpenInventory().getTopInventory().isEmpty(), "empty navigation menu");
                    p.closeInventory();
                    mark("navigation-and-menu");
                    plugin.reloadAsync().whenComplete((ignored, failure) -> probe.later(p, 1, () -> {
                        require(failure == null && plugin.isLiveGrave(grave) && plugin.getStorageManager().hasInitializedBackend(),
                                "reload " + failure);
                        mark("reload");
                        done.run();
                    }));
                });
            });
        });
    }

    void restored(Player p, Grave grave, Runnable next) {
        reminder(p, grave, false);
        var store = plugin.getTrustedGraveAccessStore();
        String id = GraveIdentity.of(grave.getGravesConfig());
        require(store.allows(id, helper, Kind.TRACK) && !store.allows(id, helper, Kind.RECOVER), "persisted trust");
        var permissions = p.addAttachment(probe);
        permissions.setPermission("GraveStonesPlus.Trust", true);
        permissions.setPermission("GraveStonesPlus.Trust.Revoke", true);
        expect(p, grave.revokeHelper(p, helper, Kind.TRACK), true, "revoke", () -> {
            require(!store.allows(id, helper, Kind.TRACK), "revocation ignored");
            expect(p, grave.grantHelper(p, helper, Kind.RECOVER, System.currentTimeMillis() + 600000),
                    true, "recover-grant", () -> {
                require(!store.allows(id, helper, Kind.TRACK) && store.allows(id, helper, Kind.RECOVER), "recover leaked track");
                grave.openGUIWithItems(p);
                probe.later(p, 1, () -> {
                    require(p.getOpenInventory().getTopInventory().contains(Material.DIAMOND), "preview contents");
                    p.closeInventory();
                    require(p.getInventory().isEmpty(), "preview paid items");
                    mark("preview");
                    next.run();
                });
            });
        });
    }

    void verifyPaid(Player p, Runnable done) {
        var broken = plugin.getBrokenGraves(p);
        require(broken.size() == 1 && broken.getFirst().getGravesConfig().isDestroyed(), "history after restart");
        var grave = broken.getFirst();
        String id = GraveIdentity.of(grave.getGravesConfig());
        require(plugin.getTrustedGraveAccessStore().list(id).isEmpty() && !plugin.canTrack(grave, p)
                && !plugin.canRecover(grave, p), "stale access");
        require(GraveDiagnostics.recent(List.of(), broken, p.getName(), 1).equals(broken), "history lookup");
        expect(p, plugin.getGraveClaimLedger().isArchived(id), true, "paid-archive", () ->
                expect(p, plugin.recreateBrokenGrave(grave, null, true), false, "replay-denied", done));
    }

    private void paid(Player p, Grave grave, Runnable done) {
        var permissions = p.addAttachment(probe);
        permissions.setPermission("GraveStonesPlus.RemoteRecovery", true);
        grave.recoverPaid(p, 13).whenComplete((wrong, error) -> probe.later(p, 1, () -> {
            require(error == null && wrong == ClaimResult.DENIED, "changed price");
            grave.recoverPaid(p, 14).whenComplete((denied, failure) -> probe.later(p, 1, () -> {
                require(failure == null && denied == ClaimResult.DENIED && plugin.isLiveGrave(grave)
                        && p.getInventory().isEmpty() && p.getTotalExperience() == 0, "declined payment " + denied);
                grave.recoverPaid(p, 14).whenComplete((paid, problem) -> probe.later(p, 1, () -> {
                    require(problem == null && paid == ClaimResult.COMPLETED && !plugin.isLiveGrave(grave)
                            && p.getInventory().contains(Material.DIAMOND, 13) && p.getTotalExperience() == 17,
                            "paid recovery " + paid);
                    mark("paid-retry");
                    done.run();
                }));
            }));
        }));
    }

    private void variant(Player p, Grave grave, Runnable done) {
        boolean head = scenario.startsWith("head-");
        require(grave.getGravesConfig().getLocation().getBlock().getType() ==
                (head ? Material.PLAYER_HEAD : Material.BARRIER), "wrong marker variant");
        if (!head) require(grave.getItemDisplay() != null && grave.getItemDisplay().isValid(), "display missing");
        grave.checkTimeLimit("1h");
        long deadline = grave.getExpiryDeadline();
        grave.checkTimeLimit("invalid");
        require(deadline > System.currentTimeMillis() && grave.getExpiryDeadline() == deadline, "timer replacement");
        placeholders(p, grave, 10, () -> {
            // A slow disk can still be saving the removal when an administrator recreates the grave.
            var disk = new java.util.concurrent.CountDownLatch(head ? 0 : 1);
            plugin.getFeatureIO().submit(() -> {
                try { return disk.await(30, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
            });
            grave.removeGrave(GraveRemoveReason.ADMIN_REMOVED);
            probe.later(p, 2, () -> {
                require(!plugin.isLiveGrave(grave) && plugin.getBrokenGraves(p).contains(grave), "manual removal");
                var permissions = p.addAttachment(probe);
                permissions.setPermission("GraveStonesPlus.AllBrokenGraves", true);
                var recreation = plugin.recreateBrokenGrave(grave, p, true);
                boolean early = !head && recreation.isDone();
                disk.countDown();
                expect(p, recreation, true, "historical-recreation", () -> {
                    require(!early, "recreation did not wait for the saved removal");
                    require(plugin.isLiveGrave(grave) && grave.isValid(), "recreation not published");
                    grave.checkTimeLimit("1s");
                    probe.later(p, 2, () -> {
                        require(plugin.getGraves(p).isEmpty() && grave.getGravesConfig().isDestroyed()
                                && p.getInventory().isEmpty() && p.getTotalExperience() == 0, "expiry or unearned payout");
                        mark("expiry");
                        done.run();
                    });
                });
            });
        });
    }

    private void placeholders(Player p, Grave grave, int retries, Runnable ready) {
        var papi = Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
        require(papi != null && papi.isEnabled(), "PlaceholderAPI unavailable");
        try {
            var method = papi.getClass().getClassLoader().loadClass("me.clip.placeholderapi.PlaceholderAPI")
                    .getMethod("setPlaceholders", OfflinePlayer.class, String.class);
            var result = (String) method.invoke(null, p, "%gravestonesplus_count%|%gravestonesplus_nearest%|"
                    + "%gravestonesplus_distance%|%gravestonesplus_expiry%|%gravestonesplus_last_death%");
            var fields = result.split("[|]", -1);
            // PlaceholderAPI reads the last published snapshot, refreshed every 40 ticks.
            if (fields.length == 5 && fields[3].isBlank() && retries > 0) {
                probe.later(p, 1, () -> placeholders(p, grave, retries - 1, ready));
                return;
            }
            var point = grave.getGravesConfig().getLocation();
            require(fields.length == 5 && fields[0].equals("1")
                    && fields[1].equals(point.getBlockX() + " " + point.getBlockY() + " " + point.getBlockZ())
                    && Long.parseLong(fields[2]) >= 0 && Long.parseLong(fields[3]) > 0
                    && Long.parseLong(fields[4]) == grave.getGravesConfig().getTime() / 1000, "placeholders " + result);
            mark("placeholders");
            ready.run();
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }
}
