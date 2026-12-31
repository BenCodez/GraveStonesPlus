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
        final GraveStorageManager backend = mock(GraveStorageManager.class);
        GraveClaimLedger ledger;
        GraveRestoration restoration;

        Restarted(String status) throws Exception { this(status, 1); }
        Restarted(String status, int graves) throws Exception {
            reservation = status + h.owner.getUniqueId() + ":evidence";
            var records = new ArrayList<>(List.of(h.grave.getGravesConfig()));
            for (int older = 1; older < graves; older++) records.add(new GravesConfig(h.owner.getUniqueId(), "Owner",
                    new org.bukkit.Location(h.world, 1 + older, 64, 1), new HashMap<>(), 0, "test",
                    h.grave.getGravesConfig().getTime() - older * 1000L, false, 0, null, null, "PLAYER_HEAD"));
            disk.values = new HashMap<>();
            for (var record : records) disk.values.put(GraveIdentity.of(record), reservation);
            when(h.plugin.getFeatureIO()).thenReturn(h.io);
            when(h.plugin.getCommands()).thenReturn(handlers);
            var options = mock(com.bencodez.advancedcore.AdvancedCoreConfigOptions.class);
            when(h.plugin.getOptions()).thenReturn(options);
            when(h.config.isDisableArmorStands()).thenReturn(true);
            when(h.config.getGraveTimeLimit()).thenReturn("0");
            when(h.config.getBrokenGraveTimeLimit()).thenReturn("7d");
            var cleanup = mock(GraveMarkerCleanup.class);
            when(cleanup.retain(any())).thenReturn(CompletableFuture.completedFuture(true));
            var ticket = mock(GraveMarkerCleanup.Ticket.class);
            when(ticket.commit()).thenReturn(CompletableFuture.completedFuture(true));
            when(cleanup.prepare(any())).thenReturn(ticket);
            when(h.plugin.getMarkerCleanup()).thenReturn(cleanup);
            doAnswer(call -> { h.active.add(call.getArgument(0)); return null; }).when(h.plugin).restoreActiveRecord(any());
            when(backend.loadGraves()).thenReturn(List.copyOf(records));
            when(backend.loadBrokenGraves()).thenReturn(List.of());
            when(console.hasPermission(HeldGraves.PERMISSION)).thenReturn(true);
            when(console.getName()).thenReturn("Console");
            doAnswer(call -> { replies.add(call.getArgument(0)); return null; }).when(console).sendMessage(anyString());
            new CommandLoader(h.plugin).loadCommands();
            startRun();
        }
        /** Only the saved reservations and the stored records survive into the next server run. */
        void startRun() throws Exception {
            if (restoration != null) restoration.retire();
            h.active.clear(); h.regionWork.clear(); h.ownerWork.clear();
            ledger = new GraveClaimLedger(new DurableFeatureState(h.io, disk, 256), directory.resolve("archive"));
            assertTrue(FeaturePersistenceTest.await(ledger.loaded()));
            when(h.plugin.getGraveClaimLedger()).thenReturn(ledger);
            restoration = new GraveRestoration(h.plugin, backend);
            when(h.plugin.getGraveRestoration()).thenReturn(restoration);
            restoration.start();
            settle();
        }
        /** The repeating timer is not simulated, so nothing hides restoration work that was forgotten. */
        void settle() throws Exception {
            settle(true);
        }
        /** Without region work, a pass stops at the first grave that is being published. */
        void settle(boolean region) throws Exception {
            // One pass needs a disk round trip for each grave. Wait for its end, not for a number of rounds.
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30);
            for (boolean idle = false; ; ) {
                h.drain();
                Runnable task;
                if (region) while ((task = h.regionWork.poll()) != null) task.run();
                boolean done = !region && !h.regionWork.isEmpty() || !passRunning() && h.regionWork.isEmpty() && h.ownerWork.isEmpty();
                // The disk owner may just be between two passes. Its next barrier settles that.
                if (done && idle) return;
                idle = done;
                assertTrue(System.nanoTime() < deadline, "The restoration pass did not end");
            }
        }
        boolean passRunning() throws Exception {
            var running = GraveRestoration.class.getDeclaredField("running"); running.setAccessible(true);
            return ((java.util.concurrent.atomic.AtomicBoolean) running.get(restoration)).get();
        }
        List<String> run(String... args) throws Exception {
            replies.clear();
            handlers.stream().filter(command -> command.getArgs()[0].equals("Held") && command.getArgs().length == args.length
                            && (args.length < 3 || command.getArgs()[1].equalsIgnoreCase("Page") == args[1].equalsIgnoreCase("page")))
                    .findFirst().orElseThrow().execute(console, args);
            settle();
            return List.copyOf(replies);
        }
        /** In the order in which a pass examines them. */
        List<GraveRestoration.Held> held() {
            var held = new ArrayList<>(restoration.held());
            held.sort(Comparator.comparingLong((GraveRestoration.Held entry) -> entry.grave().getTime()).reversed());
            return held;
        }
        Set<String> published() {
            var identities = new HashSet<String>();
            for (Grave grave : h.active) identities.add(GraveIdentity.of(grave.getGravesConfig()));
            return identities;
        }
        void assertStillHeld(List<GraveRestoration.Held> expected) {
            var identities = new HashSet<String>();
            for (var held : expected) {
                identities.add(held.identity());
                assertTrue(ledger.isBlocked(held.identity()));
                assertEquals(reservation, disk.values.get(held.identity()));
            }
            assertEquals(identities, disk.values.keySet());
            var listed = new HashSet<String>();
            for (var held : restoration.held()) listed.add(held.identity());
            assertEquals(identities, listed);
            assertTrue(Collections.disjoint(identities, published()));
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
            assertEquals(1, server.h.active.size());
            var released = server.published();
            assertEquals(11, server.restoration.held().size());
            assertTrue(server.restoration.held().stream().noneMatch(held -> released.contains(held.identity())));
            server.assertStillHeld(server.restoration.held());
        }
    }

    @Test void aGraveReleasedDuringAPassThatAlreadySkippedItIsStillPublished() throws Exception {
        try (var server = new Restarted("RESERVED:", 12)) {
            var held = server.held();
            var last = server.restoration.resolveHeld(held.getLast(), false);
            server.settle(false);
            assertTrue(FeaturePersistenceTest.await(last));
            assertTrue(server.passRunning(), "The pass must wait for the region of the last grave");
            assertTrue(server.h.active.isEmpty());

            // This pass has already examined the first grave and left it held.
            assertTrue(FeaturePersistenceTest.await(server.restoration.resolveHeld(held.getFirst(), false)));
            server.settle();
            assertEquals(Set.of(held.getFirst().identity(), held.getLast().identity()), server.published());
            assertEquals(2, server.h.active.size());
            server.assertStillHeld(held.subList(1, 11));
        }
    }

    @Test void aReleasedGraveOutsideTheNextBatchDoesNotWaitForLaterPasses() throws Exception {
        try (var server = new Restarted("RESERVED:", 130)) {
            var held = server.held();
            // The first pass examined 128 graves, so the next one starts at 128 and ends before this one.
            assertTrue(FeaturePersistenceTest.await(server.restoration.resolveHeld(held.get(127), false)));
            server.settle();
            assertEquals(Set.of(held.get(127).identity()), server.published());
            assertEquals(1, server.h.active.size());
            held.remove(127);
            server.assertStillHeld(held);
        }
    }

    @Test void simultaneousReleasesPublishEachChosenGraveOnce() throws Exception {
        try (var server = new Restarted("RESERVED:", 12)) {
            var held = server.held();
            var chosen = List.of(held.get(0), held.get(3), held.get(6), held.get(11));
            var start = new java.util.concurrent.CyclicBarrier(8);
            var releases = new ArrayList<CompletableFuture<Boolean>>();
            // Two administrators release the same four graves while the timer starts passes of its own.
            for (int i = 0; i < 8; i++) {
                var grave = chosen.get(i % 4);
                var result = new CompletableFuture<Boolean>();
                releases.add(result);
                Thread.ofPlatform().daemon().start(() -> {
                    try {
                        start.await(10, java.util.concurrent.TimeUnit.SECONDS);
                        server.restoration.retry();
                        server.restoration.resolveHeld(grave, false).whenComplete((saved, failure) -> {
                            if (failure == null) result.complete(saved); else result.completeExceptionally(failure);
                        });
                    } catch (Throwable failure) { result.completeExceptionally(failure); }
                });
            }
            int saved = 0;
            for (var release : releases) if (FeaturePersistenceTest.await(release)) saved++;
            server.settle();
            assertEquals(4, saved, "Only one of two equal decisions counts");
            var identities = new HashSet<String>();
            chosen.forEach(grave -> identities.add(grave.identity()));
            assertEquals(identities, server.published());
            assertEquals(4, server.h.active.size());
            // Later passes, as the timer starts them, do not offer a grave twice.
            server.restoration.retry(); server.settle();
            verify(server.h.plugin, times(4)).restoreActiveRecord(any());
            server.assertStillHeld(held.stream().filter(grave -> !chosen.contains(grave)).toList());
        }
    }

    @Test void aSavedReleaseSurvivesARestartBeforePublicationAndIsRecoveredOnce() throws Exception {
        try (var server = new Restarted("RESERVED:", 12)) {
            var held = server.held();
            var released = held.getFirst();
            assertEquals(server.h.identity(), released.identity());
            assertTrue(FeaturePersistenceTest.await(server.restoration.resolveHeld(released, false)));
            server.settle(false);
            assertTrue(server.h.active.isEmpty(), "The server stops before the region publishes the grave");
            server.startRun();
            assertEquals(Set.of(released.identity()), server.published());
            assertEquals(1, server.h.active.size());
            server.assertStillHeld(held.subList(1, 12));

            var grave = server.h.active.getFirst();
            grave.claim(server.h.owner); grave.claim(server.h.owner);
            server.settle();
            verify(server.h.owner, times(1)).giveExp(17);
            verify(server.h.ownerInventory, times(1)).setItem(4, server.h.cloned);
            assertEquals(GraveClaimLedger.Restoration.PAID, FeaturePersistenceTest.await(server.ledger.restoration(released.identity())));

            // The stored record can outlive a crash after the payout, but it is not offered again.
            grave.getGravesConfig().setDestroyed(false);
            server.startRun();
            assertTrue(server.h.active.isEmpty());
            verify(server.h.owner, times(1)).giveExp(17);
            server.assertStillHeld(held.subList(1, 12));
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
