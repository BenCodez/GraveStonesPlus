package com.bencodez.gravestonesplus.tests.live;

import static com.bencodez.gravestonesplus.tests.live.LiveProbe.require;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.commands.GraveDiagnostics;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.graves.TrustedGraveAccess.Kind;
import com.bencodez.gravestonesplus.storage.GravesConfig;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

final class ResilienceChecks implements Listener {
    private final LiveProbe probe;
    private final GraveStonesPlus plugin;
    private final String phase;
    private int joined;

    ResilienceChecks(LiveProbe probe, GraveStonesPlus plugin, String phase) {
        this.probe = probe;
        this.plugin = plugin;
        this.phase = phase;
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        if (++joined != (phase.startsWith("race") || phase.equals("hooks") ? 2 : 1)) return;
        Player owner = Bukkit.getPlayerExact("PerkTester");
        probe.later(owner, 6, () -> {
            switch (phase) {
                case "recheck" -> probe.checkPaid(owner);
                case "warm" -> { empty(owner); owner.saveData(); probe.pass(); }
                case "create" -> {
                    empty(owner);
                    owner.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 13));
                    owner.getInventory().setHelmet(new ItemStack(Material.IRON_HELMET));
                    owner.getInventory().setItemInOffHand(new ItemStack(Material.EMERALD, 3));
                    owner.setHealth(0);
                }
                case "upgrade" -> {
                    empty(owner);
                    Grave grave = only(owner);
                    legacyItems(grave);
                    expect(owner, grave.claimAsync(owner), ClaimResult.COMPLETED, () -> upgraded(owner));
                }
                case "upgraded" -> upgraded(owner);
                case "restart", "damaged" -> {
                    empty(owner);
                    Grave grave = probe.checkRecord(owner);
                    if (phase.equals("damaged")) {
                        ReleaseChecks.reload(probe, plugin, owner, grave);
                        return;
                    }
                    benchmark(grave);
                    expect(owner, grave.claimAsync(owner), ClaimResult.COMPLETED, () -> probe.checkPaid(owner));
                }
                case "race", "race-restart" -> race(owner, Bukkit.getPlayerExact("HelperTester"));
                case "interrupt", "charged", "hooks" -> {
                    empty(owner);
                    Grave grave = probe.checkRecord(owner);
                    owner.addAttachment(probe, "GraveStonesPlus.RemoteRecovery", true);
                    if (phase.equals("hooks")) IntegrationChecks.exercise(probe, plugin, owner, grave);
                    else {
                        try { java.nio.file.Files.writeString(java.nio.file.Path.of("claim-id"), GraveIdentity.of(grave.getGravesConfig())); }
                        catch (java.io.IOException failure) { throw new AssertionError(failure); }
                        grave.recoverPaid(owner, 14).whenComplete((r, e) ->
                                probe.getLogger().severe("PROBE_FAILED missed debit checkpoint " + r + " " + e));
                    }
                }
                case "held" -> {
                    empty(owner);
                    String id;
                    try { id = java.nio.file.Files.readString(java.nio.file.Path.of("claim-id")); }
                    catch (java.io.IOException failure) { throw new AssertionError(failure); }
                    var ledger = plugin.getGraveClaimLedger();
                    String status = ledger.status(id);
                    require(status != null && status.startsWith("RESERVED:" + owner.getUniqueId() + ":")
                            && ledger.isBlocked(id) && plugin.getGraves(owner).isEmpty(), "lost reservation");
                    expect(owner, ledger.restoration(id), GraveClaimLedger.Restoration.RESERVED, () ->
                        expect(owner, ledger.reserve(id, owner.getUniqueId()), false, () -> {
                            empty(owner);
                            require(status.equals(ledger.status(id)), "reservation changed");
                            probe.pass();
                        }));
                }
                case "outage" -> {
                    empty(owner);
                    require(plugin.getStorageManager().isMySQL(), "not using MySQL");
                    Grave grave = probe.checkRecord(owner);
                    probe.getLogger().info("DISCONNECT_DATABASE");
                    // Allow 25 seconds for systemctl stop plus time for the reachability check.
                    waitForCut(owner, grave, System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(35));
                }
                case "reconnected" -> {
                    require(plugin.getStorageManager().isMySQL(), "storage fallback");
                    var history = plugin.getBrokenGraves(owner);
                    require(history.size() == 1, "outage history count");
                    Grave broken = history.getFirst();
                    String id = GraveIdentity.of(broken.getGravesConfig());
                    expect(owner, plugin.getGraveClaimLedger().isArchived(id), true, () ->
                        expect(owner, broken.claimAsync(owner), ClaimResult.DENIED, () -> probe.checkPaid(owner)));
                }
                default -> throw new AssertionError(phase);
            }
        });
    }

    private void waitForCut(Player owner, Grave grave, long deadline) {
        require(System.nanoTime() - deadline < 0, "database not disconnected");
        if (!java.nio.file.Files.exists(java.nio.file.Path.of("disconnected"))) {
            probe.later(owner, 1, () -> waitForCut(owner, grave, deadline));
            return;
        }
        grave.claimAsync(owner).whenComplete((r, e) -> probe.later(owner, 1, () -> {
            require(e == null && (r == ClaimResult.COMPLETED || r == ClaimResult.HELD), "outage " + r + " " + e);
            probe.getLogger().info("OUTAGE_RESULT " + r);
            probe.checkPaid(owner);
        }));
    }

    @EventHandler(priority = EventPriority.LOWEST) public void experience(PlayerDeathEvent event) {
        event.setDroppedExp(17);
    }

    @EventHandler(priority = EventPriority.MONITOR) public void capture(PlayerDeathEvent event) {
        require(event.getDroppedExp() == 0 && event.getDrops().isEmpty(), "native payout");
        probe.getLogger().info("PROBE_ACTION respawn");
        Player player = event.getEntity();
        probe.later(player, 3, () -> {
            require(!player.isDead(), "respawn");
            empty(player);
            probe.checkRecord(player);
            probe.getLogger().info("CRASH_AFTER_CREATE");
        });
    }

    private Grave only(Player owner) {
        var graves = plugin.getGraves(owner);
        require(graves.size() == 1, "grave count " + graves.size());
        return graves.getFirst();
    }

    private void legacyItems(Grave grave) {
        var data = grave.getGravesConfig();
        require(data.getExp() == 17 && data.getItems().equals(Map.of(0, new ItemStack(Material.DIAMOND, 13))),
                "legacy content");
    }

    private void upgraded(Player owner) {
        require(plugin.getGraves(owner).isEmpty() && owner.getTotalExperience() == 17
                && new ItemStack(Material.DIAMOND, 13).equals(owner.getInventory().getItem(0))
                && Arrays.stream(owner.getInventory().getContents()).filter(Objects::nonNull).count() == 1,
                "upgrade payout");
        probe.pass();
    }

    private void empty(Player player) {
        require(player.getInventory().isEmpty() && player.getTotalExperience() == 0, "unexpected payout");
    }

    private <T> void expect(Player player, CompletableFuture<T> result, T expected, Runnable next) {
        result.whenComplete((value, failure) -> probe.later(player, 1, () -> {
            require(failure == null && expected.equals(value), "expected " + expected + " got " + value + " " + failure);
            next.run();
        }));
    }

    private void race(Player owner, Player helper) {
        require(helper != null && helper.isOnline() && !helper.isOp() && !helper.equals(owner), "helper login");
        empty(owner);
        if (phase.equals("race-restart")) {
            require(plugin.getGraves(owner).isEmpty(), "claim resurrected");
            probe.checkPaid(helper);
            return;
        }
        empty(helper);
        Grave grave = probe.checkRecord(owner);
        require(!plugin.canTrack(grave, helper) && !grave.canPlayerBreak(helper), "theft protection");
        owner.addAttachment(probe, "GraveStonesPlus.Trust", true);
        long expiry = System.currentTimeMillis() + 600000;
        UUID id = helper.getUniqueId();
        expect(owner, grave.claimAsync(helper), ClaimResult.DENIED, () ->
            expect(owner, grave.grantHelper(owner, id, Kind.TRACK, expiry), true, () -> {
                require(plugin.canTrack(grave, helper) && !plugin.canRecover(grave, helper), "tracking scope");
                expect(owner, grave.claimAsync(helper), ClaimResult.DENIED, () ->
                    expect(owner, grave.grantHelper(owner, id, Kind.RECOVER, expiry), true, () -> {
                        empty(helper);
                        require(plugin.canRecover(grave, helper) && plugin.canRecover(grave, owner), "recovery scope");
                        var first = grave.claimAsync(helper);
                        var second = grave.claimAsync(owner);
                        first.thenCombine(second, (a, b) -> a + "/" + b).whenComplete((r, e) -> probe.later(helper, 1, () -> {
                            require(e == null && Set.of("COMPLETED/DENIED", "COMPLETED/HELD").contains(r),
                                    "competing recovery " + r + " " + e);
                            empty(owner);
                            require(plugin.getGraves(owner).isEmpty(), "race still active");
                            probe.checkPaid(helper);
                        }));
                    }));
            }));
    }

    private void benchmark(Grave source) {
        long start = System.nanoTime();
        var rows = new ArrayList<Grave>();
        var data = source.getGravesConfig().serialize();
        for (int i = 1; i <= 1024; i++) {
            data.put("Time", (long) i);
            var row = GravesConfig.deserialize(data);
            require(row.getItems().size() == 3 && row.getExp() == 17, "stress decode");
            rows.add(new Grave(plugin, row));
        }
        for (int i = 0; i < 100; i++) {
            var recent = GraveDiagnostics.recent(rows, List.of(), "PerkTester", 10);
            require(recent.size() == 10 && recent.getFirst().getGravesConfig().getTime() == 1024
                    && recent.getLast().getGravesConfig().getTime() == 1015, "stress order");
        }
        long ms = (System.nanoTime() - start) / 1_000_000;
        probe.getLogger().info("1024 grave decodes + 100 recent queries in " + ms + "ms");
        require(ms < 10000, "excessive processing time");
    }
}
