package com.bencodez.gravestonesplus.tests.live;

import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.events.GraveClaimEvent;
import com.bencodez.gravestonesplus.graves.Grave;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.ItemSpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

/** Runs only in disposable servers, with whitelisted non-op client. */
public final class LiveProbe extends JavaPlugin implements Listener {
    private final String scenario = System.getProperty("live.scenario");
    private GraveStonesPlus plugin;
    private FeatureChecks features;
    private volatile boolean cancelled;
    private volatile boolean cancelNext;

    @Override public void onEnable() {
        plugin = JavaPlugin.getPlugin(GraveStonesPlus.class);
        if (scenario.equals("extra-slimefun")) {
            getServer().getScheduler().runTaskLater(this, () -> {
                try { IntegrationChecks.slimefun(this, plugin); }
                catch (Throwable failure) {
                    getLogger().severe("PROBE_FAILED " + failure);
                    failure.printStackTrace();
                }
            }, 60L);
            return;
        }
        if (scenario.equals("extra-legacy")) {
            getServer().getPluginManager().registerEvents(new LegacyWriter(this, plugin), this);
            return;
        }
        if (java.util.Set.of("extra-regions", "extra-regions-check", "extra-quit", "extra-return", "extra-load", "extra-cargo",
                "extra-collect", "extra-check", "extra-revoke").contains(scenario)
                || scenario.matches("extra-(water|profile|records|stopping|paying)(-(claim|check|stop))?")) {
            getServer().getPluginManager().registerEvents(new ReleaseChecks(this, plugin, scenario.substring(6)), this);
            return;
        }
        if (scenario.startsWith("extra-")) {
            getServer().getPluginManager().registerEvents(new ResilienceChecks(this, plugin, scenario.substring(6)), this);
            return;
        }
        getServer().getPluginManager().registerEvents(this, this);
        if (!plugin.getBukkitScheduler().getFoliaLib().isFolia()) {
            features = new FeatureChecks(this, plugin, scenario);
            getServer().getPluginManager().registerEvents(features, this);
        }
    }

    void later(Player player, long delay, Runnable action) {
        plugin.getBukkitScheduler().runTaskLater(this, guarded(player, action), delay, player);
    }

    void ticks(Player player, long ticks, Runnable action) {
        plugin.getBukkitScheduler().getFoliaLib().getImpl().runAtEntityLater(player, guarded(player, action), ticks);
    }

    private Runnable guarded(Player player, Runnable action) {
        return () -> {
            try {
                require(player.isOnline() && !player.isOp(), "unexpected player state");
                action.run();
            } catch (Throwable failure) {
                getLogger().severe("PROBE_FAILED " + failure);
                failure.printStackTrace();
            }
        };
    }

    static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        later(player, 6, () -> {
            require(plugin.getStorageManager().isMySQL() == scenario.startsWith("mysql"), "storage mismatch");
            if (scenario.endsWith("-death")) {
                require(plugin.getGraves(player).isEmpty(), "dirty fixture");
                player.getInventory().clear();
                player.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 13));
                player.getInventory().setHelmet(new ItemStack(Material.IRON_HELMET));
                player.getInventory().setItemInOffHand(new ItemStack(Material.EMERALD, 3));
                if (features != null) features.beforeDeath(player);
                player.setHealth(0);
            } else if (scenario.endsWith("-claim")) {
                Grave grave = checkRecord(player);
                require(player.getInventory().isEmpty() && player.getTotalExperience() == 0, "premature reward");
                if (features == null) cancelledClaim(player, grave);
                else features.restored(player, grave, () -> cancelledClaim(player, grave));
            } else checkPaid(player);
        });
    }

    private void cancelledClaim(Player player, Grave grave) {
        cancelNext = true;
        grave.claimAsync(player).whenComplete((result, error) -> later(player, 2, () -> {
            require(error == null && result == com.bencodez.gravestonesplus.graves.ClaimResult.DENIED,
                    "unexpected cancellation result " + result + " " + error);
            require(cancelled && checkRecord(player) == grave, "cancelled claim changed grave");
            require(player.getInventory().isEmpty() && player.getTotalExperience() == 0, "cancelled payout");
            checkFullInventory(player, grave);
        }));
    }

    private void checkFullInventory(Player player, Grave grave) {
        require(plugin.getConfigFile().isRequireInventorySpace(), "preflight setting missing");
        for (int slot = 0; slot < 36; slot++) {
            player.getInventory().setItem(slot, new ItemStack(Material.COBBLESTONE, 64));
        }
        grave.claimAsync(player).whenComplete((result, error) -> later(player, 2, () -> {
            require(error == null && result == com.bencodez.gravestonesplus.graves.ClaimResult.DENIED,
                    "full inventory result " + result + " " + error);
            require(checkRecord(player) == grave && player.getTotalExperience() == 0, "partial payout");
            ItemStack helmet = player.getInventory().getHelmet();
            require((helmet == null || helmet.getType().isAir())
                    && player.getInventory().getItemInOffHand().getType().isAir(), "premature equipment " + helmet + " " + player.getInventory().getItemInOffHand());
            for (int slot = 0; slot < 36; slot++) {
                require(new ItemStack(Material.COBBLESTONE, 64).equals(player.getInventory().getItem(slot)),
                        "changed full slot " + slot);
            }
            player.getInventory().clear();
            var first = grave.claimAsync(player);
            var duplicate = grave.claimAsync(player);
            first.thenCombine(duplicate, (one, two) -> one.name() + "/" + two.name())
                    .whenComplete((outcome, failure) -> later(player, 2, () -> {
                        require(failure == null && java.util.Set.of("COMPLETED/DENIED", "DENIED/COMPLETED",
                                "COMPLETED/HELD", "HELD/COMPLETED").contains(outcome),
                                "claim results " + outcome + " " + failure);
                        checkPaid(player);
                    }));
        }));
    }

    @EventHandler(priority = EventPriority.LOWEST) public void death(PlayerDeathEvent event) {
        if (!scenario.endsWith("-death")) getLogger().severe("PROBE_FAILED unexpected death");
        event.setDroppedExp(17);
        event.getDrops().add(new ItemStack(Material.AMETHYST_SHARD, 2));
    }

    // Prevent the test-only bonus from being picked up after respawn.
    @EventHandler public void bonus(ItemSpawnEvent event) {
        if (scenario.endsWith("-death") && event.getEntity().getItemStack().getType() == Material.AMETHYST_SHARD)
            event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR) public void captured(PlayerDeathEvent event) {
        if (event.getDroppedExp() != 0 || !event.getDrops().equals(java.util.List.of(new ItemStack(Material.AMETHYST_SHARD, 2))))
            getLogger().severe("PROBE_FAILED native drops or bonus mismatch");
        getLogger().info("PROBE_ACTION respawn");
        // Folia may replace the player handle during respawn. Resolve the live handle
        // after the transition, then read the inventory only on that entity's owner.
        java.util.UUID id = event.getEntity().getUniqueId();
        plugin.getBukkitScheduler().runTaskLater(this, () -> {
            Player player = getServer().getPlayer(id);
            if (player == null) {
                getLogger().severe("PROBE_FAILED player missing after death");
                return;
            }
            later(player, 1, () -> {
                require(scenario.endsWith("-death") && !player.isDead() && player.getHealth() > 0, "respawn failed");
                Grave grave = checkRecord(player);
                require(player.getInventory().isEmpty(), "items duplicated on respawn");
                if (features == null) pass();
                else features.afterDeath(player, grave, this::pass);
            });
        }, 5L, java.util.concurrent.TimeUnit.SECONDS);
    }

    @EventHandler public void claim(GraveClaimEvent event) {
        if (cancelNext) {
            cancelNext = false;
            cancelled = true;
            event.setCancelled(true);
        }
    }

    Grave checkRecord(Player player) {
        var graves = plugin.getGraves(player);
        require(graves.size() == 1, "expected one active grave, got " + graves.size());
        Grave grave = graves.getFirst();
        var record = grave.getGravesConfig();
        require(!record.isDestroyed() && record.getExp() == 17, "incorrect XP or state");
        var items = record.getItems();
        require(items.size() == 3 && items.get(0).getAmount() == 13
                && items.get(-1).getType() == Material.IRON_HELMET
                && items.get(-5).getAmount() == 3, "lost equipment");
        return grave;
    }

    void checkPaid(Player player) {
        require(plugin.getGraves(player).isEmpty(), "grave still claimable");
        var inventory = player.getInventory();
        require(inventory.getItem(0).equals(new ItemStack(Material.DIAMOND, 13)), "wrong main stack");
        require(inventory.getHelmet().getType() == Material.IRON_HELMET, "missing helmet");
        require(inventory.getItemInOffHand().equals(new ItemStack(Material.EMERALD, 3)), "wrong offhand");
        require(java.util.Arrays.stream(inventory.getContents()).filter(i -> i != null && !i.getType().isAir()).count() == 3,
                "unexpected extra items");
        require(player.getTotalExperience() == 17, "expected 17 XP, got " + player.getTotalExperience());
        if (features != null && scenario.endsWith("-verify")) features.verifyPaid(player, this::pass);
        else pass();
    }

    void pass() { getLogger().info("PROBE_PASSED " + scenario); }
}
