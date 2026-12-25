package com.bencodez.gravestonesplus.tests.live;

import static com.bencodez.gravestonesplus.tests.live.LiveProbe.require;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.graves.TrustedGraveAccess.Kind;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.*;
import org.bukkit.block.ShulkerBox;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.*;
import org.bukkit.persistence.PersistentDataType;

final class ReleaseChecks implements Listener {
    private final LiveProbe probe;
    private final GraveStonesPlus plugin;
    private final String phase;
    private java.util.function.Supplier<java.util.concurrent.CompletableFuture<ClaimResult>> leaving;
    private java.util.concurrent.CompletableFuture<ClaimResult> departed;
    private final AtomicInteger joins = new AtomicInteger();
    private int rounds;
    private long baseline;

    private long heapSample() {
        // Disposable JVM only. This catches runaway growth, not small leaks.
        System.gc();
        long used = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
        probe.getLogger().info("After " + rounds + " cycles, heap bytes " + used);
        return used;
    }

    ReleaseChecks(LiveProbe probe, GraveStonesPlus plugin, String phase) {
        this.probe = probe;
        this.plugin = plugin;
        this.phase = phase;
    }

    static void reload(LiveProbe probe, GraveStonesPlus plugin, Player owner, Grave grave) {
        Path path = plugin.getDataFolder().toPath().resolve("Config.yml");
        var before = plugin.getConfigFile();
        String original;
        try {
            original = Files.readString(path);
            Files.writeString(path, "RequireInventorySpace: [");
        } catch (java.io.IOException error) { throw new AssertionError(error); }
        probe.getLogger().info("INVALID_RELOAD");
        var invalid = plugin.reloadAsync();
        require(!invalid.isDone() && plugin.reloadAsync().isCompletedExceptionally(), "overlapping reload accepted");
        invalid.whenComplete((ignored, problem) -> probe.ticks(owner, 2, () -> {
            require(problem != null && plugin.getConfigFile() == before && before.isRequireInventorySpace(),
                    "invalid reload replaced settings");
            try { Files.writeString(path, original); }
            catch (java.io.IOException error) { throw new AssertionError(error); }
            plugin.reloadAsync().whenComplete((done, error) -> probe.ticks(owner, 2, () -> {
                require(error == null && probe.checkRecord(owner) == grave, "reload recovery " + error);
                grave.claimAsync(owner).whenComplete((result, failure) -> probe.ticks(owner, 3, () -> {
                    require(failure == null && result == ClaimResult.COMPLETED, "healthy claim " + result);
                    probe.checkPaid(owner);
                }));
            }));
        }));
    }

    @EventHandler public void quit(org.bukkit.event.player.PlayerQuitEvent event) {
        if (leaving == null || !event.getPlayer().getName().equals("HelperTester")) return;
        var claim = leaving.get();
        leaving = null;
        // A claim refused at once would also be DENIED, without ever testing the disconnect.
        if (claim.isDone()) probe.getLogger().severe("PROBE_FAILED expected pending reservation");
        departed = claim;
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        boolean pair = phase.startsWith("regions") || Set.of("load", "quit", "return").contains(phase);
        if (joins.incrementAndGet() != (pair ? 2 : 1)) return;
        Player owner = Bukkit.getPlayerExact("PerkTester");
        Player helper = Bukkit.getPlayerExact("HelperTester");
        probe.ticks(owner, 30, () -> {
            switch (phase) {
                case "regions-check" -> {
                    empty(owner);
                    require(plugin.getGraves(owner).isEmpty(), "owner replay");
                    probe.ticks(helper, 1, () -> probe.checkPaid(helper));
                }
                case "regions", "quit" -> authorize(owner, helper);
                case "return" -> {
                    empty(helper);
                    empty(owner);
                    Grave grave = probe.checkRecord(owner);
                    grave.claimAsync(owner).whenComplete((result, failure) -> probe.ticks(owner, 3, () -> {
                        require(result == ClaimResult.COMPLETED && failure == null, "retry after logout " + result);
                        empty(helper);
                        probe.checkPaid(owner);
                    }));
                }
                case "revoke" -> {
                    var permission = owner.addAttachment(probe, "GraveStonesPlus.RemoteRecovery", true);
                    Grave grave = probe.checkRecord(owner);
                    var payment = grave.recoverPaid(owner, 14);
                    require(!payment.isDone(), "claim never entered reservation");
                    permission.remove();
                    payment.whenComplete((result, failure) -> probe.ticks(owner, 2, () -> {
                        require(failure == null && result == ClaimResult.DENIED && probe.checkRecord(owner) == grave,
                                "revocation failed " + result);
                        empty(owner);
                        probe.pass();
                    }));
                }
                case "cargo" -> {
                    empty(owner);
                    Location far = owner.getWorld().getSpawnLocation().clone().add(512, 0, 512);
                    far.setY(far.getWorld().getHighestBlockYAt(far) + 1);
                    require(owner.teleport(far), "cargo teleport");
                    probe.ticks(owner, 15, () -> {
                        cargo().forEach((slot, item) -> owner.getInventory().setItem(slot, item));
                        owner.setHealth(0);
                    });
                }
                case "collect" -> {
                    empty(owner);
                    var graves = plugin.getGraves(owner);
                    require(graves.size() == 1, "cargo missing");
                    Grave grave = graves.getFirst();
                    Location loc = grave.getGravesConfig().getLocation().clone();
                    require(owner.teleport(loc.clone().add(2, 1, 0)), "visit marker");
                    probe.ticks(owner, 45, () -> cycle(owner, grave, loc, 2, 3));
                }
                case "check" -> { verifyCargo(owner); probe.pass(); }
                case "load" -> {
                    empty(helper);
                    probe.checkRecord(owner).claimAsync(owner).whenComplete((r, e) -> probe.ticks(owner, 4, () -> {
                        require(r == ClaimResult.COMPLETED && e == null, "load warmup");
                        reset(owner);
                        next();
                    }));
                }
                default -> throw new AssertionError(phase);
            }
        });
    }

    private void authorize(Player owner, Player helper) {
        empty(owner);
        Grave grave = probe.checkRecord(owner);
        owner.addAttachment(probe, "GraveStonesPlus.Trust", true);
        grave.grantHelper(owner, helper.getUniqueId(), Kind.RECOVER, System.currentTimeMillis() + 600000)
            .whenComplete((allowed, error) -> probe.ticks(helper, 2, () -> {
                require(Boolean.TRUE.equals(allowed) && error == null, "helper grant");
                empty(helper);
                if (phase.equals("quit")) {
                    // Paper finishes a kick on a later tick, so a claim started before the kick can
                    // complete first. Start it from the quit event, while the player is leaving.
                    leaving = () -> grave.claimAsync(helper);
                    helper.kickPlayer("release-test");
                    probe.ticks(owner, 20, () -> {
                        require(departed != null, "claim never started during disconnect");
                        departed.whenComplete((r, e) -> probe.ticks(owner, 5, () -> {
                            require(!helper.isOnline() && r == ClaimResult.DENIED && e == null
                                    && probe.checkRecord(owner) == grave, "disconnect result " + r + " " + e);
                            empty(owner);
                            probe.pass();
                        }));
                    });
                    return;
                }
                require(plugin.getBukkitScheduler().getFoliaLib().isFolia(), "expected Folia");
                Location marker = grave.getGravesConfig().getLocation().clone();
                Location far = marker.clone().add(2048, 3, 2048);
                plugin.getBukkitScheduler().getFoliaLib().getImpl().teleportAsync(helper, far)
                    .whenComplete((ok, failure) -> probe.ticks(helper, 15, () -> {
                        require(Boolean.TRUE.equals(ok) && failure == null && helper.getLocation().distance(marker) > 1500,
                                "cross-region teleport " + failure);
                        try {
                            require(Boolean.FALSE.equals(Bukkit.class.getMethod("isOwnedByCurrentRegion", Location.class)
                                    .invoke(null, marker)), "marker still on helper region");
                        } catch (ReflectiveOperationException ex) { throw new AssertionError(ex); }
                        grave.claimAsync(helper).whenComplete((r, e) -> probe.ticks(helper, 5, () -> {
                            require(r == ClaimResult.COMPLETED && e == null, "region payout " + r + " " + e);
                            probe.checkPaid(helper);
                        }));
                    }));
            }));
    }

    private Map<Integer, ItemStack> cargo() {
        ItemStack book = new ItemStack(Material.ENCHANTED_BOOK);
        var meta = (EnchantmentStorageMeta) book.getItemMeta();
        meta.addStoredEnchant(Enchantment.MENDING, 1, true);
        meta.setDisplayName("Field notes 雪");
        meta.setLore(List.of("Line one", "Line two"));
        meta.getPersistentDataContainer().set(new NamespacedKey(probe, "serial"), PersistentDataType.INTEGER, 731);
        book.setItemMeta(meta);
        ItemStack box = new ItemStack(Material.BLUE_SHULKER_BOX);
        var state = (BlockStateMeta) box.getItemMeta();
        ShulkerBox shulker = (ShulkerBox) state.getBlockState();
        shulker.getInventory().setItem(26, book.clone());
        shulker.getInventory().setItem(4, new ItemStack(Material.EMERALD, 27));
        state.setBlockState(shulker);
        box.setItemMeta(state);
        return Map.of(0, box, 4, book, 39, new ItemStack(Material.DIAMOND_HELMET),
                40, new ItemStack(Material.TOTEM_OF_UNDYING));
    }

    private void verifyCargo(Player player) {
        var expected = cargo();
        require(player.getTotalExperience() == 17 && plugin.getGraves(player).isEmpty(), "cargo replay or XP");
        for (int i = 0; i < player.getInventory().getSize(); i++) {
            ItemStack item = player.getInventory().getItem(i);
            require(expected.containsKey(i) ? expected.get(i).equals(item) : item == null || item.getType().isAir(),
                    "cargo mismatch slot " + i + " " + item);
        }
    }

    private long lines(Location loc, Grave grave) {
        return loc.getWorld().getNearbyEntities(loc, 4, 5, 4).stream()
                .filter(e -> e instanceof ArmorStand && e.isCustomNameVisible())
                .peek(e -> require(GraveIdentity.of(grave.getGravesConfig()).equals(e.getPersistentDataContainer()
                        .get(GraveMarkerCleanup.identityKey(plugin), PersistentDataType.STRING)), "untagged line"))
                .count();
    }

    private void cycle(Player owner, Grave grave, Location loc, int left, long count) {
        long actual = lines(loc, grave);
        require(actual == count && grave.isGrave(loc.getBlock()), "marker or text changed " + actual);
        if (left == 0) {
            grave.claimAsync(owner).whenComplete((r, e) -> probe.ticks(owner, 10, () -> {
                require(r == ClaimResult.COMPLETED && e == null && lines(loc, grave) == 0, "cargo cleanup " + r);
                verifyCargo(owner);
                probe.pass();
            }));
            return;
        }
        require(owner.teleport(loc.getWorld().getSpawnLocation()), "leave chunk");
        probe.ticks(owner, 30, () -> unload(owner, grave, loc, left, count, 90));
    }

    private void unload(Player owner, Grave grave, Location loc, int left, long count, int remaining) {
        World world = loc.getWorld();
        int x = loc.getBlockX() >> 4, z = loc.getBlockZ() >> 4;
        if (world.isChunkLoaded(x, z)) {
            require(remaining > 0, "chunk did not unload");
            if (remaining == 90) world.unloadChunkRequest(x, z);
            probe.ticks(owner, 5, () -> unload(owner, grave, loc, left, count, remaining - 1));
            return;
        }
        require(owner.teleport(loc.clone().add(2, 1, 0)), "return to marker");
        probe.ticks(owner, 45, () -> cycle(owner, grave, loc, left - 1, count));
    }

    private static void empty(Player p) {
        require(p.getInventory().isEmpty() && p.getTotalExperience() == 0, "unexpected payout " + p.getName());
    }

    private static void reset(Player player) {
        player.getInventory().clear();
        player.setLevel(0);
        player.setExp(0);
        player.setTotalExperience(0);
    }

    private void next() {
        Player actor = Bukkit.getPlayerExact(rounds % 2 == 0 ? "PerkTester" : "HelperTester");
        empty(actor);
        actor.getInventory().setItem(0, new ItemStack(Material.DIAMOND, ++rounds));
        actor.setHealth(0);
    }

    @EventHandler(priority = EventPriority.LOWEST) public void xp(PlayerDeathEvent event) {
        event.setDroppedExp(17);
    }

    @EventHandler(priority = EventPriority.MONITOR) public void capture(PlayerDeathEvent event) {
        require(event.getDroppedExp() == 0 && event.getDrops().isEmpty(), "native payout");
        Player player = event.getEntity();
        probe.getLogger().info("PROBE_ACTION " + (player.getName().equals("HelperTester") ? "helper-respawn" : "respawn"));
        awaitCapture(player.getUniqueId(), 40);
    }

    private void awaitCapture(UUID id, int attempts) {
        require(attempts > 0, "respawn or capture timed out " + rounds);
        probe.ticks(Bukkit.getPlayer(id), 5, () -> {
            Player player = Bukkit.getPlayer(id);
            if (player.isDead() || plugin.getGraves(player).isEmpty()) {
                awaitCapture(id, attempts - 1);
                return;
            }
            require(plugin.getGraves(player).size() == 1, "multiple active graves");
            empty(player);
            if (phase.equals("cargo")) { probe.pass(); return; }
            require(phase.equals("load"), "unexpected death");
            Grave grave = plugin.getGraves(player).getFirst();
            grave.claimAsync(player).whenComplete((r, e) -> probe.ticks(player, 6, () -> {
                require(r == ClaimResult.COMPLETED && e == null && plugin.getGraves(player).isEmpty()
                        && player.getTotalExperience() == 17 && player.getInventory().getItem(0)
                        .equals(new ItemStack(Material.DIAMOND, rounds)), "load round " + rounds + " " + r);
                require(Arrays.stream(player.getInventory().getContents())
                        .filter(i -> i != null && !i.getType().isAir()).count() == 1, "duplicate payout");
                reset(player);
                plugin.getFeatureIO().barrier().whenComplete((done, problem) -> probe.ticks(player, 3, () -> {
                    require(problem == null && !plugin.getFeatureIO().hasQueuedWork()
                            && !plugin.getFeatureIO().hasUnsubmittedAdmissions(), "storage backlog " + rounds);
                    if (rounds == 6) baseline = heapSample();
                    if (rounds < 24) { next(); return; }
                    for (Player online : Bukkit.getOnlinePlayers()) {
                        empty(online);
                        require(plugin.getGraves(online).isEmpty(), "active grave after load");
                    }
                    require(heapSample() - baseline < 128L * 1024 * 1024, "excessive heap growth");
                    probe.pass();
                }));
            }));
        });
    }
}
