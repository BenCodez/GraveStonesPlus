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
    private volatile org.bukkit.block.Block watched;
    private final AtomicInteger deflected = new AtomicInteger();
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
        // Stop on the first tick, while the stored graves are still being admitted.
        if (phase.equals("records-stop")) plugin.getServer().getScheduler().runTask(probe, () -> {
            probe.pass();
            Bukkit.shutdown();
        });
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
        // The offline client does not fall, so it can stay in the air next to a raised marker.
        if (phase.startsWith("water")) owner.setAllowFlight(true);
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
                case "water", "profile" -> {
                    empty(owner);
                    if (phase.equals("water")) flood(owner);
                    probe.ticks(owner, 5, () -> {
                        equip(owner);
                        if (phase.equals("water")) {
                            require(owner.getLocation().getBlock().getType() == Material.WATER, "not under water");
                            owner.setHealth(0);
                        } else withoutProfiles(owner, () -> owner.setHealth(0));
                    });
                }
                case "water-claim", "profile-claim", "records-claim" -> {
                    empty(owner);
                    Grave grave = probe.checkRecord(owner);
                    Location marker = grave.getGravesConfig().getLocation().clone();
                    require(owner.teleport(marker.clone().add(5, -1, 0)), "visit marker");
                    probe.ticks(owner, 45, () -> marked(owner, grave, () ->
                        grave.claimAsync(owner).whenComplete((r, e) -> probe.ticks(owner, 10, () -> {
                            require(r == ClaimResult.COMPLETED && e == null, "recovery " + r + " " + e);
                            require(marker.getBlock().getType() != Material.PLAYER_HEAD, "marker left behind");
                            probe.checkPaid(owner);
                        }))));
                }
                case "stopping" -> {
                    empty(owner);
                    var claim = probe.checkRecord(owner).claimAsync(owner);
                    require(!claim.isDone(), "recovery finished before the shutdown");
                    // Nothing scheduled for the next tick runs any more.
                    probe.pass();
                    Bukkit.shutdown();
                }
                case "stopping-claim", "stopping-check" -> probe.ticks(owner, 60, () -> {
                    // Reserved but unpaid: held for an administrator and never paid automatically.
                    // The release harness checks that the saved grave and its evidence are unchanged.
                    require(plugin.getGraves(owner).isEmpty() && plugin.getBrokenGraves(owner).isEmpty(), "held grave is offered");
                    empty(owner);
                    probe.pass();
                });
                case "paying" -> {
                    empty(owner);
                    probe.checkRecord(owner).claimAsync(owner);
                    stopWhenPaid(owner, 0);
                }
                case "paying-claim", "paying-check" -> probe.ticks(owner, 60, () -> {
                    var history = plugin.getBrokenGraves(owner);
                    probe.getLogger().info("Recovered graves after the payout: " + history.size());
                    // Without a saved receipt the grave stays held instead, and is not listed at all.
                    if (history.isEmpty()) probe.checkPaid(owner);
                    else refused(owner, history.getFirst(), () -> probe.checkPaid(owner));
                });
                case "water-check", "profile-check", "records-check" ->
                    probe.ticks(owner, 60, () -> settled(owner));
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

    private static void equip(Player owner) {
        owner.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 13));
        owner.getInventory().setHelmet(new ItemStack(Material.IRON_HELMET));
        owner.getInventory().setItemInOffHand(new ItemStack(Material.EMERALD, 3));
    }

    /** A walled pool, two blocks deep. The first free block above it is still inside the wall. */
    private static void flood(Player owner) {
        Location center = owner.getWorld().getSpawnLocation().clone().add(24.5, 0, 24.5);
        center.setY(center.getWorld().getHighestBlockYAt(center) + 1);
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) for (int y = 0; y < 4; y++) {
            boolean wall = Math.abs(x) == 2 || Math.abs(z) == 2;
            if (wall || y < 2) center.clone().add(x, y, z).getBlock().setType(wall ? Material.STONE : Material.WATER);
        }
        require(owner.teleport(center), "enter water");
    }

    /** The marker is present and, above the pool, survives water that flows against it. */
    private void marked(Player owner, Grave grave, Runnable next) {
        var block = grave.getGravesConfig().getLocation().getBlock();
        require(block.getType() == Material.PLAYER_HEAD && grave.isValid(), "marker missing " + block.getType());
        if (!phase.startsWith("water")) {
            if (phase.startsWith("profile")) untextured(block);
            next.run();
            return;
        }
        require(block.getRelative(0, -1, 0).getType() == Material.WATER, "grave is not on the water");
        watched = block;
        deflected.set(0);
        var source = block.getRelative(-1, 0, 0);
        source.setType(Material.AIR);
        source.setType(Material.WATER);
        probe.ticks(owner, 20, () -> {
            require(deflected.get() > 0, "water never reached the marker");
            require(block.getType() == Material.PLAYER_HEAD && probe.checkRecord(owner) == grave, "water removed the marker");
            next.run();
        });
    }

    @EventHandler(priority = EventPriority.MONITOR) public void flow(org.bukkit.event.block.BlockFromToEvent event) {
        if (!event.getToBlock().equals(watched)) return;
        if (event.isCancelled()) deflected.incrementAndGet();
    }

    /** Prove that this server cannot resolve a profile before relying on it. */
    private void withoutProfiles(Player owner, Runnable next) {
        UUID stranger = UUID.fromString("5f0c3f5e-0d5b-4c1e-9b57-3f6f0a4f7d11");
        Bukkit.createPlayerProfile(stranger).update().whenComplete((profile, failure) -> probe.ticks(owner, 1, () -> {
            require(failure != null || !profile.isComplete(), "the profile service answered");
            probe.getLogger().info("PROFILE_UNAVAILABLE");
            next.run();
        }));
    }

    private static void untextured(org.bukkit.block.Block block) {
        var profile = ((org.bukkit.block.Skull) block.getState()).getOwnerProfile();
        require(profile == null || profile.getTextures().isEmpty(), "unexpected texture");
    }

    /** Saved state after the restart that follows a payout: removed, archived and not payable again. */
    private void settled(Player owner) {
        var history = plugin.getBrokenGraves(owner);
        require(plugin.getGraves(owner).isEmpty() && history.size() == 1, "saved graves " + history.size());
        Grave grave = history.getFirst();
        var record = grave.getGravesConfig();
        require(record.isDestroyed() && record.getDestroyedTime() > 0 && record.getExp() == 17
                && record.getItems().size() == 3, "saved grave state");
        plugin.getGraveClaimLedger().isArchived(GraveIdentity.of(record)).whenComplete((archived, problem) ->
            probe.ticks(owner, 1, () -> {
                require(Boolean.TRUE.equals(archived) && problem == null, "payout not archived");
                refused(owner, grave, () -> probe.checkPaid(owner));
            }));
    }

    private void refused(Player owner, Grave grave, Runnable next) {
        grave.claimAsync(owner).whenComplete((r, e) -> probe.ticks(owner, 5, () -> {
            require(e == null && (r == ClaimResult.DENIED || r == ClaimResult.HELD), "second recovery " + r + " " + e);
            next.run();
        }));
    }

    /** Stop in the first tick that shows the payout, while its receipt may still be on its way to disk. */
    private void stopWhenPaid(Player owner, int tick) {
        if (owner.getInventory().getItem(0) == null) {
            require(tick < 100, "no payout");
            probe.ticks(owner, 1, () -> stopWhenPaid(owner, tick + 1));
            return;
        }
        probe.pass();
        Bukkit.shutdown();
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
            if (phase.equals("water") || phase.equals("profile")) {
                // The marker is placed on the location's own task after the grave is listed.
                probe.ticks(player, 20, () -> marked(player, probe.checkRecord(player), probe::pass));
                return;
            }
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
