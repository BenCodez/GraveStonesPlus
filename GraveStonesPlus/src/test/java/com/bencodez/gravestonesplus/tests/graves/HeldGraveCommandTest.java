package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import com.bencodez.advancedcore.api.command.CommandHandler;
import com.bencodez.gravestonesplus.commands.CommandLoader;
import com.bencodez.gravestonesplus.commands.HeldGraves;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.storage.GravesConfig;
import com.bencodez.gravestonesplus.storage.GraveStorageManager;
import org.bukkit.command.ConsoleCommandSender;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HeldGraveCommandTest {
    @TempDir Path directory;

    /** A server that starts with one grave whose claim was reserved, but not completed, by the last run. */
    private final class Restarted implements AutoCloseable {
        final GraveActionsTest.Harness h = new GraveActionsTest.Harness();
        final FeaturePersistenceTest.Disk disk = new FeaturePersistenceTest.Disk();
        final ArrayList<CommandHandler> handlers = new ArrayList<>();
        final ArrayList<String> replies = new ArrayList<>();
        final ConsoleCommandSender console = mock(ConsoleCommandSender.class);
        final String reservation;
        final GraveClaimLedger ledger;
        final GraveRestoration restoration;

        Restarted(String status) throws Exception { this(status, 1); }
        Restarted(String status, int graves) throws Exception {
            reservation = status + h.owner.getUniqueId() + ":evidence";
            var records = new ArrayList<>(List.of(h.grave.getGravesConfig()));
            for (int older = 1; older < graves; older++) records.add(new GravesConfig(h.owner.getUniqueId(), "Owner",
                    new org.bukkit.Location(h.world, 1 + older, 64, 1), new HashMap<>(), 0, "test",
                    h.grave.getGravesConfig().getTime() - older * 1000L, false, 0, null, null, "PLAYER_HEAD"));
            disk.values = new HashMap<>();
            for (var record : records) disk.values.put(GraveIdentity.of(record), reservation);
            ledger = new GraveClaimLedger(new DurableFeatureState(h.io, disk, 16), directory.resolve("archive"));
            assertTrue(FeaturePersistenceTest.await(ledger.loaded()));
            h.active.clear();
            when(h.plugin.getGraveClaimLedger()).thenReturn(ledger);
            when(h.plugin.getFeatureIO()).thenReturn(h.io);
            when(h.plugin.getCommands()).thenReturn(handlers);
            var options = mock(com.bencodez.advancedcore.AdvancedCoreConfigOptions.class);
            when(h.plugin.getOptions()).thenReturn(options);
            when(h.config.isDisableArmorStands()).thenReturn(true);
            when(h.config.getGraveTimeLimit()).thenReturn("0");
            when(h.config.getBrokenGraveTimeLimit()).thenReturn("7d");
            var cleanup = mock(GraveMarkerCleanup.class);
            when(cleanup.retain(any())).thenReturn(CompletableFuture.completedFuture(true));
            when(h.plugin.getMarkerCleanup()).thenReturn(cleanup);
            doAnswer(call -> { h.active.add(call.getArgument(0)); return null; }).when(h.plugin).restoreActiveRecord(any());
            var backend = mock(GraveStorageManager.class);
            when(backend.loadGraves()).thenReturn(List.copyOf(records));
            when(backend.loadBrokenGraves()).thenReturn(List.of());
            restoration = new GraveRestoration(h.plugin, backend);
            when(h.plugin.getGraveRestoration()).thenReturn(restoration);
            when(console.hasPermission(HeldGraves.PERMISSION)).thenReturn(true);
            when(console.getName()).thenReturn("Console");
            doAnswer(call -> { replies.add(call.getArgument(0)); return null; }).when(console).sendMessage(anyString());
            new CommandLoader(h.plugin).loadCommands();
            restoration.start();
            settle();
        }
        void settle() throws Exception {
            for (int i = 0; i < 3; i++) {
                h.drain();
                Runnable task;
                while ((task = h.regionWork.poll()) != null) task.run();
            }
        }
        List<String> run(String... args) throws Exception {
            replies.clear();
            handlers.stream().filter(command -> command.getArgs()[0].equals("Held") && command.getArgs().length == args.length
                            && (args.length < 3 || command.getArgs()[1].equalsIgnoreCase("Page") == args[1].equalsIgnoreCase("page")))
                    .findFirst().orElseThrow().execute(console, args);
            settle();
            return List.copyOf(replies);
        }
        String id() throws Exception { return run("held").get(1).split(" ")[0]; }
        @Override public void close() throws Exception { restoration.retire(); h.close(); }
    }

    @Test void releasedGraveIsOfferedAgainAndCanBeReservedOnce() throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            assertTrue(server.h.active.isEmpty());
            String id = server.id();
            var details = server.run("held", id);
            assertTrue(details.contains("Not received: /gsp held " + id + " release"), details.toString());
            assertTrue(details.stream().anyMatch(line -> line.contains(server.h.owner.getUniqueId().toString()) && line.endsWith("XP 17")));
            assertEquals(server.reservation, server.disk.values.get(server.h.identity()), "Looking must not decide");
            assertTrue(server.run("held", id, "release").getFirst().startsWith("Released."));
            assertTrue(server.disk.values.isEmpty());
            assertEquals(1, server.h.active.size());
            assertFalse(server.ledger.isBlocked(server.h.identity()));
            // A claim of this run is never an administrator decision, even with the same evidence.
            assertTrue(FeaturePersistenceTest.await(server.ledger.reserve(server.h.identity(), server.h.owner.getUniqueId(), "evidence")));
            assertEquals(1, server.run("held").size());
            assertTrue(server.run("held", id, "release").getFirst().startsWith("No held grave"));
            assertEquals(server.reservation, server.disk.values.get(server.h.identity()));
        }
    }

    @Test void paidGraveMovesToTheHistoryAndStaysBlockedAfterAnotherRestart() throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            assertTrue(server.run("held", server.id(), "PAID").getFirst().startsWith("Marked as paid."));
            assertTrue(server.h.active.isEmpty());
            verify(server.h.plugin).restoreBrokenRecord(any());
            assertTrue(server.h.grave.getGravesConfig().isDestroyed());
            assertTrue(server.disk.values.isEmpty());
            var restarted = new GraveClaimLedger(new DurableFeatureState(server.h.io, server.disk, 16), directory.resolve("archive"));
            assertTrue(FeaturePersistenceTest.await(restarted.loaded()));
            assertEquals(GraveClaimLedger.Restoration.PAID, FeaturePersistenceTest.await(restarted.restoration(server.h.identity())));
            assertFalse(FeaturePersistenceTest.await(restarted.reserve(server.h.identity(), server.h.owner.getUniqueId())));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"release", "paid"})
    void unsavedDecisionKeepsTheGraveHeld(String decision) throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            String id = server.id();
            server.disk.fail = true;
            assertTrue(server.run("held", id, decision).getFirst().startsWith("The decision was not saved."));
            assertTrue(server.h.active.isEmpty());
            assertTrue(server.ledger.isBlocked(server.h.identity()));
            assertEquals(server.reservation, server.disk.values.get(server.h.identity()));
        }
    }

    @ParameterizedTest @ValueSource(strings = {"release", "paid"})
    void anIdFromAnEarlierRunCannotDecideALaterRecovery(String decision) throws Exception {
        String old;
        try (var server = new Restarted("RESERVED:")) { old = server.id(); }
        // The player, contents and reservation can be identical when a released grave is interrupted again.
        try (var server = new Restarted("RESERVED:")) {
            assertNotEquals(old, server.id());
            assertTrue(server.run("held", old, decision).getFirst().startsWith("No held grave"));
            assertEquals(server.reservation, server.disk.values.get(server.h.identity()));
        }
    }

    @Test void onlyTheFirstOfTwoDecisionsCounts() throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            var held = server.restoration.held().getFirst();
            var paid = server.restoration.resolveHeld(held, true);
            var release = server.restoration.resolveHeld(held, false);
            assertTrue(FeaturePersistenceTest.await(paid));
            assertFalse(FeaturePersistenceTest.await(release));
            server.settle();
            assertTrue(server.h.active.isEmpty());
            assertTrue(server.ledger.isBlocked(server.h.identity()));
        }
    }

    @Test void queuedLimitPayoutsAndUnknownWordsAreNotDecisions() throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            String id = server.id();
            assertFalse(server.run("held", id, "yes").isEmpty());
            assertEquals(server.reservation, server.disk.values.get(server.h.identity()));
        }
        try (var server = new Restarted("QUEUED_LIMIT:")) {
            assertEquals(List.of("No graves are held from before the last restart."), server.run("held"));
        }
    }

    @Test void everyHeldGraveIsListedOnOnePageAndCanBeDecidedAlone() throws Exception {
        try (var server = new Restarted("RESERVED:", 12)) {
            var first = server.run("held");
            assertEquals("Held graves: 12 | Page 1/2", first.getFirst());
            assertTrue(first.contains("Older graves: /gsp held page 2"));
            assertEquals(first, server.run("held", "page", "1"));
            var second = server.run("held", "PAGE", "2");
            assertEquals("Held graves: 12 | Page 2/2", second.getFirst());
            assertFalse(second.stream().anyMatch(line -> line.startsWith("Older graves")));
            var ids = new ArrayList<String>();
            for (var page : List.of(first, second)) page.stream().filter(line -> line.contains(" | Owner | "))
                    .map(line -> line.split(" ")[0]).forEach(ids::add);
            assertEquals(12, new HashSet<>(ids).size());
            assertEquals(12, ids.size());
            for (String invalid : List.of("0", "3", "-1", "x", "99999999999"))
                assertEquals(List.of("Choose a page from 1 to 2."), server.run("held", "page", invalid));
            assertTrue(server.run("held", ids.getLast(), "release").getFirst().startsWith("Released."));
            assertEquals(11, server.disk.values.size());
            assertEquals(1, server.h.active.size());
        }
    }

    @Test void permissionIsCheckedAgainWhenTheCommandRuns() throws Exception {
        try (var server = new Restarted("RESERVED:")) {
            String id = server.id();
            when(server.console.hasPermission(HeldGraves.PERMISSION)).thenReturn(false);
            assertTrue(server.run("held", id, "release").isEmpty());
            assertTrue(server.ledger.isBlocked(server.h.identity()));
        }
    }
}
