package com.bencodez.gravestonesplus.tests.graves;

import com.bencodez.gravestonesplus.graves.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.commands.CommandLoader;

/** Test-grave creation must not destroy a real grave when scheduler admission fails. */
class AdminCreationAdmissionTest {
    @Test void mysqlStartupDeclinesAdminCreationWithoutEvictingOrScheduling() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var oldest = mock(Grave.class); Location target = prepare(h, oldest, true);
            var storage = mock(com.bencodez.gravestonesplus.storage.GraveStorageManager.class);
            when(storage.isMySQL()).thenReturn(true);
            var restoration = new GraveRestoration(h.plugin, storage);
            when(h.plugin.getGraveRestoration()).thenReturn(restoration);
            var items = new HashMap<Integer, ItemStack>(Map.of(4, h.stored));
            new CommandLoader(h.plugin).createTestGrave(h.owner.getUniqueId(), "Owner", target, items, 7, "test", h.owner);
            verify(h.owner).sendMessage("Grave creation declined: stored grave capacity is loading");
            verify(oldest, never()).admitLimitRemoval(any()); verify(oldest, never()).removeGrave(any());
            verify(h.platform, never()).runAtLocationTimer(any(), any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));
            verify(h.plugin, never()).addGrave(any()); assertEquals(Map.of(4, h.stored), items);
            restoration.retire();
        }
    }
    private static Location prepare(GraveActionsTest.Harness h, Grave oldest, boolean drop) {
        when(h.config.getDisabledWorlds()).thenReturn(new ArrayList<>());
        when(h.config.getGraveLimit()).thenReturn(1);
        when(h.config.isDropItemsOnGraveRemoval()).thenReturn(drop);
        when(h.config.getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.CHEST);
        when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
        when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
        when(h.world.getMinHeight()).thenReturn(-64); when(h.world.getMaxHeight()).thenReturn(320);
        Block block = mock(Block.class); when(block.isEmpty()).thenReturn(true);
        when(h.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(block);
        when(h.world.getBlockAt(any(Location.class))).thenReturn(block);
        return new Location(h.world, 2, 64, 2);
    }
    @Test void acceptedDelayedCreationReservesCapacityBeforeItsLocationCallback() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            Location target = prepare(h, mock(Grave.class), false);
            h.active.clear();
            GraveActionsTest.limitRestoration(h);
            UUID ownerId = h.owner.getUniqueId();
            when(h.plugin.numberOfGraves(ownerId)).thenCallRealMethod();
            when(h.plugin.getOldestGrave(ownerId)).thenCallRealMethod();
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            when(h.platform.runAtLocationTimer(eq(target), any(Runnable.class), eq(2L), eq(1L), eq(TimeUnit.SECONDS)))
                .thenReturn(task); // Hold the actual delayed callback, as during rapid repeated requests.
            new CommandLoader(h.plugin).createTestGrave(ownerId, "Owner", target,
                new HashMap<>(Map.of(4, h.stored)), 7, "test", h.owner);
            verify(h.plugin, never()).addGrave(any());
            assertEquals(1, h.plugin.numberOfGraves(ownerId),
                "Accepted creation must reserve capacity before another request can observe it");
        }
    }
    @Test void rejectedLimitWorkerAdmissionCancelsOnlyReplacement() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            Grave oldest = mock(Grave.class); Location target = prepare(h, oldest, true);
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            Runnable[] work = { null };
            when(h.platform.runAtLocationTimer(eq(target), any(Runnable.class), eq(2L), eq(1L), eq(TimeUnit.SECONDS)))
                .thenAnswer(call -> { work[0] = call.getArgument(1); return task; });
            new CommandLoader(h.plugin).createTestGrave(h.owner.getUniqueId(), "Owner", target,
                new HashMap<>(Map.of(4, h.stored)), 7, "test", h.owner);
            work[0].run(); verify(task).cancel(); verify(h.plugin, never()).addGrave(any());
            verify(oldest).admitLimitRemoval(null); verify(oldest, never()).removeGrave(any());
            verify(h.owner).sendMessage("Grave creation declined: limit payout admission unavailable");
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void rejectedCreationKeepsExistingGraveAndNeverPublishesReplacement(boolean drop) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            Grave oldest = mock(Grave.class); Location target = prepare(h, oldest, drop);
            doThrow(new java.util.concurrent.RejectedExecutionException("region retired"))
                .when(h.scheduler).runTaskLater(eq(h.plugin), any(Runnable.class), eq(2L), eq(target));
            when(h.platform.runAtLocationTimer(eq(target), any(Runnable.class), eq(2L), eq(1L), eq(TimeUnit.SECONDS)))
                .thenThrow(new java.util.concurrent.RejectedExecutionException("region retired"));
            var items = new HashMap<Integer, ItemStack>(Map.of(4, h.stored));
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () ->
                new CommandLoader(h.plugin).createTestGrave(h.owner.getUniqueId(), "Owner", target, items, 7, "test", h.owner));
            verify(oldest, never()).removeGrave(any()); verify(oldest, never()).dropAndRemoveForLimit(any());
            verify(h.plugin, never()).addGrave(any());
            assertEquals(Map.of(4, h.stored), items);
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void failedLimitRemovalCancelsAdmittedCreationEvenWhenCallbackArrivesEarly(boolean drop) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            Grave oldest = mock(Grave.class); Location target = prepare(h, oldest, drop);
            Runnable[] work = { null };
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            when(h.platform.runAtLocationTimer(eq(target), any(Runnable.class), eq(2L), eq(1L), eq(TimeUnit.SECONDS)))
                .thenAnswer(call -> { work[0] = call.getArgument(1); work[0].run(); return task; });
            if (drop) doThrow(new IllegalStateException("limit unavailable")).when(oldest).admitLimitRemoval(null);
            else doThrow(new IllegalStateException("limit unavailable")).when(oldest).removeGrave(any());
            assertThrows(IllegalStateException.class, () -> new CommandLoader(h.plugin).createTestGrave(
                h.owner.getUniqueId(), "Owner", target, new HashMap<>(Map.of(4, h.stored)), 7, "test", h.owner));
            assertNotNull(work[0]); work[0].run(); work[0].run();
            verify(task, times(1)).cancel(); verify(h.plugin, never()).addGrave(any());
            verify(h.world, times(1)).getBlockAt(any(Location.class));
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void admittedCreationRunsOnceAfterPreflightAndPreservesLimitPolicy(boolean drop) throws Exception {
        try (var h = new GraveActionsTest.Harness(); var construction = mockConstruction(Grave.class)) {
            Grave oldest = mock(Grave.class); Location target = prepare(h, oldest, drop);
            Runnable[] work = { null };
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            when(h.platform.runAtLocationTimer(eq(target), any(Runnable.class), eq(2L), eq(1L), eq(TimeUnit.SECONDS)))
                .thenAnswer(call -> {
                    work[0] = call.getArgument(1); work[0].run();
                    verify(h.plugin, never()).addGrave(any()); return task;
                });
            if (drop) when(oldest.admitLimitRemoval(null)).thenReturn(true);
            new CommandLoader(h.plugin).createTestGrave(h.owner.getUniqueId(), "Owner", target,
                new HashMap<>(Map.of(4, h.stored)), 7, "test", h.owner);
            if (drop) {
                verify(oldest).admitLimitRemoval(null); verify(oldest, never()).removeGrave(any());
            } else {
                verify(oldest).removeGrave(com.bencodez.gravestonesplus.events.GraveRemoveReason.LIMIT_REACHED);
                verify(oldest, never()).dropAndRemoveForLimit(any());
            }
            assertTrue(construction.constructed().isEmpty());
            work[0].run(); work[0].run();
            assertEquals(1, construction.constructed().size());
            Grave created = construction.constructed().get(0);
            verify(created).loadChunk(false); verify(created).createGrave(); verify(created).createHologram();
            verify(h.plugin, times(1)).addGrave(created); verify(task, times(1)).cancel();
            verify(h.owner, times(1)).sendMessage("Generated grave for Owner at 2, 64, 2");
        }
    }
}
