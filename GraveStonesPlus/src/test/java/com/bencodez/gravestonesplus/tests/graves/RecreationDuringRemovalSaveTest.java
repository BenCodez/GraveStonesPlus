package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import com.bencodez.gravestonesplus.events.GraveRemoveReason;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.storage.*;
import org.bukkit.Location;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/** An administrator can recreate a grave while a slow disk is still saving its removal. */
class RecreationDuringRemovalSaveTest {
    @TempDir Path directory;

    /** One removed grave whose removal waits behind a blocked disk worker, with the real flat-file index. */
    private final class SlowDisk implements AutoCloseable {
        final GraveActionsTest.Harness h = new GraveActionsTest.Harness();
        final CountDownLatch disk = new CountDownLatch(1);
        final YamlConfiguration data = new YamlConfiguration();
        final List<Grave> broken = Collections.synchronizedList(new ArrayList<>());
        final Path file = directory.resolve("Graves.yml");
        final GraveStorageManager storage;
        final Grave grave;
        volatile boolean failing;

        SlowDisk() throws Exception {
            // The plugin registers this at startup. Other tests unregister it, in an order that varies.
            ConfigurationSerialization.registerClass(GravesConfig.class);
            var record = new GravesConfig(h.owner.getUniqueId(), "Owner", new Location(h.world, 1, 64, 1), new HashMap<>(), 17,
                    "test", System.currentTimeMillis(), false, 0, null, null, "PLAYER_HEAD");
            grave = new Grave(h.plugin, record);
            h.active.clear(); h.active.add(grave);
            GraveActionsTest.field(h.plugin, "brokenGraves", broken);
            data.set("graves", new ArrayList<>(List.of(record))); data.set("brokengraves", List.of());
            var locations = mock(GraveLocations.class, CALLS_REAL_METHODS);
            doReturn(data).when(locations).getData();
            doReturn(file.toFile()).when(locations).getdFile();
            doAnswer(call -> {
                if (failing) throw new IllegalStateException("injected save failure");
                data.save(file.toFile()); return null;
            }).when(locations).saveData();
            // The recovery after a failed save publishes a whole snapshot and has to fail as well.
            doAnswer(call -> {
                if (failing) throw new IllegalStateException("injected snapshot failure");
                return call.callRealMethod();
            }).when(locations).saveSnapshot(any(), any());
            locations.loadGraves();
            when(h.plugin.getFeatureIO()).thenReturn(h.io);
            when(h.plugin.brokenGraveSnapshot()).thenCallRealMethod();
            doCallRealMethod().when(h.plugin).removeGrave(any());
            doCallRealMethod().when(h.plugin).recreateBrokenGrave(any(), any(), anyBoolean());
            storage = new GraveStorageManager(h.plugin);
            var backend = GraveStorageManager.class.getDeclaredField("backend"); backend.setAccessible(true);
            backend.set(storage, new FlatFileGraveStorageBackend(locations));
            GraveActionsTest.field(h.plugin, "storageManager", storage);
            when(h.plugin.getStorageManager()).thenReturn(storage);

            var entered = new CountDownLatch(1);
            h.io.submit(() -> {
                entered.countDown();
                try { return disk.await(30, TimeUnit.SECONDS); }
                catch (InterruptedException stopped) { throw new IllegalStateException(stopped); }
            });
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            grave.removeGrave(GraveRemoveReason.ADMIN_REMOVED);
            h.regionWork.remove().run();
            assertTrue(grave.getGravesConfig().isDestroyed());
            assertEquals(List.of(grave), broken);
            assertTrue(storage.conflictsWithActive(grave.getGravesConfig()), "the removal is not saved yet");
        }
        CompletableFuture<Boolean> recreate() { return h.plugin.recreateBrokenGrave(grave, null, false); }
        void finishWrites() throws Exception {
            disk.countDown();
            for (int i = 0; i < 4; i++) {
                h.drain();
                Runnable task;
                while ((task = h.regionWork.poll()) != null) task.run();
            }
        }
        void assertStillRemoved() {
            assertTrue(h.active.isEmpty()); assertEquals(List.of(grave), broken);
            assertTrue(grave.getGravesConfig().isDestroyed()); assertTrue(grave.isRemove());
        }
        void assertStored(int active, int removed) throws Exception {
            var stored = new YamlConfiguration(); stored.load(file.toFile());
            assertEquals(active, stored.getList("graves").size()); assertEquals(removed, stored.getList("brokengraves").size());
        }
        @Override public void close() { disk.countDown(); h.close(); }
    }

    @Test void recreationWaitsForThePendingRemovalAndHappensOnce() throws Exception {
        try (var server = new SlowDisk()) {
            var first = server.recreate();
            var second = server.recreate();
            assertFalse(first.isDone(), "an unsaved removal is not a duplicate grave"); assertFalse(second.isDone());
            server.assertStillRemoved();

            server.finishWrites();
            assertEquals(1, List.of(first, second).stream().filter(result -> {
                try { return FeaturePersistenceTest.await(result); } catch (Exception failure) { throw new AssertionError(failure); }
            }).count(), "two requests restore one grave");
            assertEquals(List.of(server.grave), server.h.active); assertTrue(server.broken.isEmpty());
            assertFalse(server.grave.getGravesConfig().isDestroyed());
            server.assertStored(1, 0);
            assertFalse(FeaturePersistenceTest.await(server.recreate()), "a live grave is never recreated");

            // The recreated grave still pays exactly once.
            server.grave.claim(server.h.owner); server.grave.claim(server.h.owner); server.finishWrites();
            verify(server.h.owner, times(1)).giveExp(17);
            assertFalse(FeaturePersistenceTest.await(server.recreate()), "a paid grave is never recreated");
        }
    }

    @Test void aRemovalThatCannotBeSavedStillBlocksRecreation() throws Exception {
        try (var server = new SlowDisk()) {
            server.failing = true;
            var result = server.recreate();
            assertFalse(result.isDone());
            server.finishWrites();
            assertFalse(FeaturePersistenceTest.await(result));
            server.assertStillRemoved();
            assertFalse(java.nio.file.Files.exists(server.file));

            // The retained removal is saved once the disk works again. Then recreation is allowed.
            server.failing = false;
            server.h.io.requestDrain(); server.finishWrites();
            server.assertStored(0, 1);
            var retried = server.recreate(); server.finishWrites();
            assertTrue(FeaturePersistenceTest.await(retried));
            server.assertStored(1, 0);
        }
    }

    @ParameterizedTest @ValueSource(strings = {"paid", "disabled"})
    void changesDuringTheWaitAreCheckedAgain(String change) throws Exception {
        try (var server = new SlowDisk()) {
            var result = server.recreate();
            if (change.equals("paid")) server.h.ledger.reserve(GraveIdentity.of(server.grave.getGravesConfig()), server.h.owner.getUniqueId());
            else when(server.h.plugin.isEnabled()).thenReturn(false);
            server.finishWrites();
            assertFalse(FeaturePersistenceTest.await(result));
            server.assertStillRemoved();
            server.assertStored(0, 1);
        }
    }
}
