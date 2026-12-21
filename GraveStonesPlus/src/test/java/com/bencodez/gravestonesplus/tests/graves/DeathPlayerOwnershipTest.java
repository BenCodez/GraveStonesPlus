package com.bencodez.gravestonesplus.tests.graves;
import com.bencodez.gravestonesplus.events.GravePlacementEvent;

import com.bencodez.gravestonesplus.graves.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.listeners.PlayerDeathListener;

/** Production death/respawn entry points, with independently controlled region/player queues. */
class DeathPlayerOwnershipTest {
    @Test void rejectedFlatCaptureLeavesOldestGraveAndNativeDropsAlone() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            when(h.plugin.getStorageManager().prepareFlatDeath(any())).thenReturn(null);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            var oldest = mock(Grave.class);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops);
            listener.onPlayerDeath(event);
            verify(oldest, never()).removeGrave(any());
            verify(event, never()).setDroppedExp(anyInt());
            assertEquals(List.of(h.stored), drops);
        }
    }

    @ParameterizedTest @ValueSource(booleans = { true, false })
    void preservesPluginDropsAndOnlyConsumesInventoryQuantities(boolean keep) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            if (keep) {
                var config = new org.bukkit.configuration.file.YamlConfiguration();
                config.set("DeathCauses.CUSTOM", "KEEP");
                when(h.config.getData()).thenReturn(config);
            }
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var split = mock(ItemStack.class);
            var combined = mock(ItemStack.class);
            var excess = mock(ItemStack.class);
            var bonus = mock(ItemStack.class);
            when(h.stored.getAmount()).thenReturn(5);
            when(split.getAmount()).thenReturn(2);
            when(combined.getAmount()).thenReturn(7);
            when(split.isSimilar(h.stored)).thenReturn(true);
            when(combined.isSimilar(h.stored)).thenReturn(true);
            when(combined.clone()).thenReturn(excess);
            when(bonus.getAmount()).thenReturn(1);
            var drops = new ArrayList<>(List.of(bonus, split, combined));
            when(event.getDrops()).thenReturn(drops);
            listener.onPlayerDeath(event);
            assertEquals(List.of(bonus, excess), drops);
            verify(excess).setAmount(4);
            verify(combined, never()).setAmount(anyInt());
            verify(event).setDroppedExp(0);
            verify(event, times(keep ? 1 : 0)).setKeepInventory(true);
        }
    }

    @ParameterizedTest @ValueSource(booleans = { true, false })
    void ambiguousReplacementLeavesDeathUntouched(boolean differentMaterial) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            when(h.stored.getAmount()).thenReturn(1);
            when(h.cloned.getAmount()).thenReturn(1);
            if (differentMaterial) {
                Material replacement = mock(Material.class);
                when(h.cloned.getType()).thenReturn(replacement);
            }
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.cloned));
            when(event.getDrops()).thenReturn(drops);
            listener.onPlayerDeath(event);
            assertEquals(List.of(h.cloned), drops);
            verify(event, never()).setDroppedExp(anyInt());
        }
    }

    @Test void mysqlStartupLeavesNativeDeathDropsAndXpWithoutKeptItemEntitlement() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner); h.drain(); clearInvocations(h.ownerInventory);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            var storage = mock(com.bencodez.gravestonesplus.storage.GraveStorageManager.class);
            when(storage.isMySQL()).thenReturn(true);
            var restoration = new GraveRestoration(h.plugin, storage);
            when(h.plugin.getGraveRestoration()).thenReturn(restoration);
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            when(event.getDroppedExp()).thenReturn(7);
            listener.onPlayerDeath(event);
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            assertFalse(restoration.hasPending(GraveIdentity.of(h.grave.getGravesConfig())));
            restoration.retire();
        }
    }
    private static void capture(GraveActionsTest.Harness h, PlayerDeathListener listener, Player player,
            PlayerInventory inventory, ItemStack item) {
        if (h.plugin.getStorageManager() == null) {
            var backend = mock(com.bencodez.gravestonesplus.storage.GraveStorageManager.class);
            when(h.plugin.getStorageManager()).thenReturn(backend);
            var capture = mock(com.bencodez.gravestonesplus.storage.GraveStorageManager.FlatDeath.class);
            when(backend.hasInitializedBackend()).thenReturn(true);
            when(backend.prepareFlatDeath(any())).thenReturn(capture);
            doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return true; }).when(capture).capture(any());
        }
        when(h.folia.isFolia()).thenReturn(true);
        when(h.config.getDisabledWorlds()).thenReturn(new ArrayList<>());
        when(h.config.getGraveLimit()).thenReturn(10);
        when(h.config.getKeepItemsWithLore()).thenReturn("keep");
        when(h.config.getFormatDeath()).thenReturn("Grave at %x%");
        when(h.config.getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.CHEST);
        when(h.world.getMinHeight()).thenReturn(-64); when(h.world.getMaxHeight()).thenReturn(320);
        Block block = mock(Block.class); when(block.isEmpty()).thenReturn(true);
        when(h.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(block);
        when(h.world.getBlockAt(any(Location.class))).thenReturn(block);
        when(player.getName()).thenReturn("Owner"); when(player.getDisplayName()).thenReturn("Owner");
        when(player.hasPermission("GraveStonesPlus.AllowGrave")).thenReturn(true);
        when(inventory.getContents()).thenReturn(new ItemStack[] { item });
        when(inventory.getArmorContents()).thenReturn(new ItemStack[4]);
        when(inventory.getItem(4)).thenReturn(item);
        ItemMeta meta = mock(ItemMeta.class);
        when(meta.hasLore()).thenReturn(true); when(meta.getLore()).thenReturn(List.of("keep"));
        when(item.hasItemMeta()).thenReturn(true); when(item.getItemMeta()).thenReturn(meta);
        doAnswer(call -> {
            Runnable work = call.getArgument(1);
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            doAnswer(cancel -> { h.regionWork.remove(work); return null; }).when(task).cancel();
            h.regionWork.add(work); return task;
        }).when(h.platform).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L),
                eq(java.util.concurrent.TimeUnit.SECONDS));
        PlayerDeathEvent event = mock(PlayerDeathEvent.class);
        when(event.getEntity()).thenReturn(player); when(event.getDrops()).thenReturn(new ArrayList<>());
        listener.onPlayerDeath(event);
        verify(event).setDroppedExp(0);
        // Respawn replaces the original inventory contents.
        when(inventory.getItem(4)).thenReturn(null);
    }
    private static void respawn(PlayerDeathListener listener, Player player) {
        PlayerRespawnEvent event = mock(PlayerRespawnEvent.class); when(event.getPlayer()).thenReturn(player);
        listener.onRespawn(event);
    }
    @Test void rejectedLimitAdmissionLeavesDeathDropsXpAndExistingGraveUntouched() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.config.isDropItemsOnGraveRemoval()).thenReturn(true);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(h.grave);
            GraveActionsTest.limitRestoration(h);
            h.io.close(); // Actual persistence owner rejects the new limit request.
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            when(event.getDroppedExp()).thenReturn(7);
            listener.onPlayerDeath(event);
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            assertFalse(h.grave.isRemove()); assertFalse(h.grave.getGravesConfig().isDestroyed());
            verify(h.plugin, never()).removeGrave(any());
            assertEquals(1, h.regionWork.size(), "Only the earlier accepted death remains scheduled");
        }
    }
    @Test void keptItemsUseMovingPlayerOwnerAndRepeatedCallbacksDeliverOnlyOnce() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner); respawn(listener, h.owner);
            assertTrue(h.ownerWork.isEmpty(), "No inventory access through the global scheduler");
            assertEquals(2, h.entityWork.size());
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            respawn(listener, h.owner); assertTrue(h.entityWork.isEmpty());
        }
    }
    @Test void rejectedRespawnAdmissionKeepsItemsForTheNextRespawn() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            doThrow(new IllegalStateException("retired player scheduler")).doAnswer(call -> {
                h.entityWork.add(call.getArgument(1)); return null;
            }).when(h.scheduler).runTask(eq(h.plugin), any(Runnable.class), eq(h.owner));
            assertDoesNotThrow(() -> respawn(listener, h.owner));
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(eq(4), any(ItemStack.class));
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void offlineOrDisabledCallbackRetainsSnapshotAndAnotherPlayerCannotConsumeIt(boolean disabled) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.helper); assertTrue(h.entityWork.isEmpty());
            respawn(listener, h.owner);
            if (disabled) when(h.plugin.isEnabled()).thenReturn(false);
            else when(h.owner.isOnline()).thenReturn(false);
            h.drain();
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            when(h.owner.isOnline()).thenReturn(true); when(h.plugin.isEnabled()).thenReturn(true);
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(eq(4), any(ItemStack.class));
            verify(h.helperInventory, never()).setItem(anyInt(), any());
        }
    }
    @Test void staleRespawnCallbackCannotConsumeTheNextDeathEvenWithIdenticalItems() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(null, h.cloned);
            h.entityWork.remove().run();
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, times(1)).addItem(h.cloned);
            respawn(listener, h.owner); assertTrue(h.entityWork.isEmpty());
        }
    }
    @Test void successiveDifferentItemsSharingASlotBothSurviveAndFullInventoryDropsOverflow() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner);
            var second = mock(ItemStack.class); var secondClone = mock(ItemStack.class);
            var material = h.stored.getType();
            when(second.getType()).thenReturn(material); when(second.clone()).thenReturn(secondClone);
            when(secondClone.getType()).thenReturn(material);
            capture(h, listener, h.owner, h.ownerInventory, second);
            when(h.ownerInventory.getItem(4)).thenReturn(null, h.cloned);
            when(h.ownerInventory.addItem(secondClone)).thenReturn(new HashMap<>(Map.of(0, secondClone)));
            h.entityWork.remove().run(); verify(h.ownerInventory, never()).setItem(anyInt(), any());
            respawn(listener, h.owner); respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, times(1)).addItem(secondClone);
            verify(h.world, times(1)).dropItemNaturally(any(Location.class), eq(secondClone));
            respawn(listener, h.owner); assertTrue(h.entityWork.isEmpty());
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void snapshotBoundLeavesNewDeathDropsAndExperienceUntouchedAndRetainsEarlierEntitlements(boolean dropOldContents) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            for (int i = 0; i < 8; i++) capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.config.isDropItemsOnGraveRemoval()).thenReturn(dropOldContents);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            when(event.getDroppedExp()).thenReturn(7);
            listener.onPlayerDeath(event);
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            verify(oldest, never()).removeGrave(any());
            verify(oldest, never()).dropAndRemoveForLimit(any());
            assertEquals(8, h.regionWork.size(), "Rejected ninth death must not queue a replacement");
            when(h.ownerInventory.getItem(4)).thenReturn(null, h.cloned);
            respawn(listener, h.owner); respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, times(7)).addItem(h.cloned);
            respawn(listener, h.owner); assertTrue(h.entityWork.isEmpty());
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void missingReplacementLocationPreservesOldGraveAndNewDeathDrops(boolean dropOldContents) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.config.isDropItemsOnGraveRemoval()).thenReturn(dropOldContents);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            Block occupied = mock(Block.class);
            when(occupied.isEmpty()).thenReturn(false);
            when(occupied.getType()).thenReturn(Material.STONE);
            when(h.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(occupied);
            when(h.world.getBlockAt(any(Location.class))).thenReturn(occupied);
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops);
            when(event.getDroppedExp()).thenReturn(7);
            listener.onPlayerDeath(event);
            assertEquals(List.of(h.stored), drops);
            verify(event, never()).setDroppedExp(anyInt());
            verify(oldest, never()).removeGrave(any());
            verify(oldest, never()).dropAndRemoveForLimit(any());
            assertEquals(1, h.regionWork.size(), "Failed location preflight must not queue a replacement");
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void acceptedReplacementStillUsesConfiguredLimitRemoval(boolean dropOldContents) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.config.isDropItemsOnGraveRemoval()).thenReturn(dropOldContents);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops);
            if (dropOldContents) when(oldest.admitLimitRemoval(h.owner)).thenReturn(true);
            listener.onPlayerDeath(event);
            assertTrue(drops.isEmpty()); verify(event).setDroppedExp(0);
            if (dropOldContents) {
                verify(oldest, times(1)).admitLimitRemoval(h.owner);
                verify(oldest, never()).removeGrave(any());
            } else {
                verify(oldest, times(1)).removeGrave(com.bencodez.gravestonesplus.events.GraveRemoveReason.LIMIT_REACHED);
                verify(oldest, never()).dropAndRemoveForLimit(any());
            }
            assertEquals(2, h.regionWork.size());
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void failedLimitPreflightRollsBackOnlyNewKeptBatchAndCannotPayBeforeDropsClear(boolean dropOldContents) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.config.isDropItemsOnGraveRemoval()).thenReturn(dropOldContents);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            org.mockito.stubbing.Answer<Void> fail = call -> {
                respawn(listener, h.owner);
                h.entityWork.remove().run();
                verify(h.ownerInventory, never()).setItem(anyInt(), any());
                throw new IllegalStateException("limit removal rejected");
            };
            if (dropOldContents) doAnswer(fail).when(oldest).admitLimitRemoval(any());
            else doAnswer(fail).when(oldest).removeGrave(any());
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops);
            assertThrows(IllegalStateException.class, () -> listener.onPlayerDeath(event));
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            assertEquals(1, h.regionWork.size());
            when(h.ownerInventory.getItem(4)).thenReturn(null);
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, never()).addItem(any(ItemStack.class));
        }
    }
    @Test void failedPreflightDoesNotDiscardASuccessorKeptBatch() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            var successor = mock(ItemStack.class); var successorClone = mock(ItemStack.class);
            var material = h.stored.getType();
            when(successor.getType()).thenReturn(material); when(successor.clone()).thenReturn(successorClone);
            when(successorClone.getType()).thenReturn(material);
            doAnswer(call -> {
                capture(h, listener, h.owner, h.ownerInventory, successor);
                throw new IllegalStateException("predecessor removal failed");
            }).when(oldest).removeGrave(any());
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            assertThrows(IllegalStateException.class, () -> listener.onPlayerDeath(event));
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            when(h.ownerInventory.getItem(4)).thenReturn(null, h.cloned);
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, times(1)).addItem(successorClone);
            verify(h.ownerInventory, never()).addItem(h.cloned);
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void rejectedCreationSchedulerPreservesNativeDeathAndEarlierKeptItems(boolean keepNewItems) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            Grave oldest = mock(Grave.class);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(10);
            when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            if (!keepNewItems) {
                when(h.config.getKeepItemsWithLore()).thenReturn("");
                when(h.stored.hasItemMeta()).thenReturn(false);
            }
            doThrow(new IllegalStateException("creation scheduler retired"))
                .when(h.platform).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L),
                        eq(java.util.concurrent.TimeUnit.SECONDS));
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops); when(event.getDroppedExp()).thenReturn(7);
            // A rejected handoff cannot establish ownership of this death's contents.
            // Check native fallback independently of whether rejection is propagated.
            try { listener.onPlayerDeath(event); }
            catch (IllegalStateException expected) {
                assertEquals("creation scheduler retired", expected.getMessage());
            }
            when(h.ownerInventory.getItem(4)).thenReturn(null, h.cloned);
            respawn(listener, h.owner); h.drain();
            assertAll(
                () -> assertEquals(List.of(h.stored), drops, "Rejected creation must preserve native drops"),
                () -> verify(event, never()).setDroppedExp(anyInt()),
                () -> verify(oldest, never()).removeGrave(any()),
                () -> verify(oldest, never()).dropAndRemoveForLimit(any()),
                () -> verify(h.ownerInventory, times(1)).setItem(4, h.cloned),
                () -> verify(h.ownerInventory, never()).addItem(any(ItemStack.class)));
        }
    }
    @ParameterizedTest @ValueSource(booleans = { false, true })
    void missingOrAlreadyCancelledTaskHandleRejectsBeforeConsumingDeath(boolean alreadyCancelled) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            when(task.isCancelled()).thenReturn(true);
            doReturn(alreadyCancelled ? task : null).when(h.platform).runAtLocationTimer(
                    any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> listener.onPlayerDeath(event));
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            when(h.ownerInventory.getItem(4)).thenReturn(null);
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, never()).addItem(any(ItemStack.class));
            if (alreadyCancelled) verify(task, times(1)).cancel();
        }
    }
    @Test void earlyRegionCallbackWaitsForNativeConsumptionAndCreatesOnceWithoutAnotherAdmission() throws Exception {
        try (var h = new GraveActionsTest.Harness(); var graves = mockConstruction(Grave.class)) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            Runnable[] callback = { null };
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            doAnswer(call -> {
                callback[0] = call.getArgument(1);
                callback[0].run(); callback[0].run();
                assertEquals(List.of(h.stored), drops);
                verify(event, never()).setDroppedExp(anyInt());
                assertTrue(graves.constructed().isEmpty());
                return task;
            }).when(h.platform).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L),
                    eq(java.util.concurrent.TimeUnit.SECONDS));
            clearInvocations(h.platform);
            listener.onPlayerDeath(event);
            assertTrue(drops.isEmpty()); assertTrue(graves.constructed().isEmpty());
            callback[0].run(); callback[0].run();
            assertEquals(1, graves.constructed().size());
            verify(task, times(1)).cancel();
            verify(h.platform, times(1)).runAtLocationTimer(any(Location.class), any(Runnable.class),
                    eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        }
    }
    @Test void failedPreflightCancelsEvenAnEarlyCallbackAndCancellationFailureCannotKeepItsBatch() throws Exception {
        try (var h = new GraveActionsTest.Harness(); var graves = mockConstruction(Grave.class)) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            when(h.plugin.numberOfGraves(h.owner.getUniqueId())).thenReturn(1);
            when(h.config.getGraveLimit()).thenReturn(1);
            Grave oldest = mock(Grave.class); when(h.plugin.getOldestGrave(h.owner.getUniqueId())).thenReturn(oldest);
            doThrow(new IllegalStateException("limit removal rejected")).when(oldest).removeGrave(any());
            Runnable[] callback = { null };
            var task = mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class);
            doThrow(new IllegalStateException("cancel failed")).doNothing().when(task).cancel();
            doAnswer(call -> { callback[0] = call.getArgument(1); callback[0].run(); return task; })
                .when(h.platform).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L),
                        eq(java.util.concurrent.TimeUnit.SECONDS));
            var event = mock(PlayerDeathEvent.class); when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored)); when(event.getDrops()).thenReturn(drops);
            var failure = assertThrows(IllegalStateException.class, () -> listener.onPlayerDeath(event));
            assertEquals("limit removal rejected", failure.getMessage());
            assertEquals(List.of(h.stored), drops); verify(event, never()).setDroppedExp(anyInt());
            callback[0].run(); callback[0].run();
            assertTrue(graves.constructed().isEmpty()); verify(task, times(2)).cancel();
            when(h.ownerInventory.getItem(4)).thenReturn(null);
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
            verify(h.ownerInventory, never()).addItem(any(ItemStack.class));
        }
    }
    @Test void deferredGraveReceivesDetachedCapturedItems() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            when(h.ownerInventory.getItem(4)).thenReturn(h.stored);
            when(h.config.getKeepItemsWithLore()).thenReturn("");
            when(h.stored.hasItemMeta()).thenReturn(false);
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner); when(event.getDrops()).thenReturn(new ArrayList<>());
            listener.onPlayerDeath(event);
            var records = new ArrayList<com.bencodez.gravestonesplus.storage.GravesConfig>();
            try (var graves = mockConstruction(Grave.class, (grave, context) ->
                    records.add((com.bencodez.gravestonesplus.storage.GravesConfig) context.arguments().get(1)))) {
                h.regionWork.remove().run(); // first kept-only death
                h.regionWork.remove().run(); // second grave-bound death
                assertSame(h.cloned, records.get(1).getItems().get(4));
                assertNotSame(h.stored, records.get(1).getItems().get(4));
            }
        }
    }
    @Test void simultaneousPendingPlayersRestoreTheirOwnSnapshotsOnly() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            capture(h, listener, h.helper, h.helperInventory, h.cloned);
            respawn(listener, h.helper); respawn(listener, h.owner);
            assertTrue(h.ownerWork.isEmpty()); assertEquals(2, h.entityWork.size());
            h.entityWork.remove().run();
            verify(h.helperInventory).setItem(4, h.cloned);
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            h.entityWork.remove().run(); verify(h.ownerInventory).setItem(4, h.cloned);
        }
    }
    @ParameterizedTest @ValueSource(strings = { "keepInventory", "permission", "noKeptItems" })
    void subsequentDeathFencesOlderRespawnWithoutDiscardingUndeliveredItems(String change) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner);
            PlayerDeathEvent secondDeath = mock(PlayerDeathEvent.class);
            when(secondDeath.getEntity()).thenReturn(h.owner);
            when(secondDeath.getDrops()).thenReturn(new ArrayList<>());
            if (change.equals("keepInventory")) when(secondDeath.getKeepInventory()).thenReturn(true);
            else if (change.equals("permission")) when(h.owner.hasPermission("GraveStonesPlus.AllowGrave")).thenReturn(false);
            // No item is present in the inventory after the first native death/respawn.
            listener.onPlayerDeath(secondDeath);
            h.entityWork.remove().run();
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory, times(1)).setItem(4, h.cloned);
        }
    }
    @Test void deadPlayerCallbackKeepsThePendingSnapshotForALivingRespawn() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            respawn(listener, h.owner); when(h.owner.isDead()).thenReturn(true); h.drain();
            verify(h.ownerInventory, never()).setItem(anyInt(), any());
            when(h.owner.isDead()).thenReturn(false); respawn(listener, h.owner); h.drain();
            verify(h.ownerInventory).setItem(4, h.cloned);
        }
    }
    @Test void protectionVetoPreservesNativeDropsAndXpBeforeAnyCreation() throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            when(h.owner.hasPermission("GraveStonesPlus.AllowGrave")).thenReturn(true);
            when(h.ownerInventory.getContents()).thenReturn(new ItemStack[] { h.stored });
            when(h.world.getMinHeight()).thenReturn(-64);
            when(h.world.getMaxHeight()).thenReturn(320);
            Block block = mock(Block.class);
            when(block.isEmpty()).thenReturn(true);
            when(h.world.getBlockAt(any(Location.class))).thenReturn(block);
            when(h.world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(block);
            var event = mock(PlayerDeathEvent.class);
            when(event.getEntity()).thenReturn(h.owner);
            var drops = new ArrayList<>(List.of(h.stored));
            when(event.getDrops()).thenReturn(drops);
            doAnswer(call -> {
                GravePlacementEvent placement = call.getArgument(0);
                placement.getTarget().setX(777);
                assertEquals(1, placement.getTarget().getBlockX());
                placement.setCancelled(true);
                return null;
            }).when(h.events).callEvent(any(GravePlacementEvent.class));
            new PlayerDeathListener(h.plugin).onPlayerDeath(event);
            verify(h.events).callEvent(any(GravePlacementEvent.class));
            verify(event, never()).setDroppedExp(anyInt());
            assertEquals(List.of(h.stored), drops);
            assertTrue(h.regionWork.isEmpty());
        }
    }
    @Test void expiredDuringCreationIsNotRepublishedOrAnnounced() throws Exception {
        try (var h = new GraveActionsTest.Harness(); var graves = mockConstruction(Grave.class,
                (grave, context) -> doAnswer(call -> {
                    when(grave.isRemove()).thenReturn(true);
                    return null;
                }).when(grave).checkTimeLimit(nullable(String.class)))) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            h.regionWork.remove().run();
            Grave expired = graves.constructed().getFirst();
            verify(expired).checkTimeLimit(nullable(String.class));
            verify(h.plugin, never()).addGrave(expired);
            verify(expired, never()).loadBlockMeta(any());
            assertTrue(h.entityWork.isEmpty());
        }
    }
    @Test void graveLocationTaskDoesNotReadOrMessageThePlayerUntilItsOwnerRuns() throws Exception {
        try (var h = new GraveActionsTest.Harness(); var graves = mockConstruction(Grave.class)) {
            var listener = new PlayerDeathListener(h.plugin);
            capture(h, listener, h.owner, h.ownerInventory, h.stored);
            clearInvocations(h.owner);
            h.regionWork.remove().run();
            verify(h.owner, never()).getUniqueId(); verify(h.owner, never()).getName();
            verify(h.owner, never()).sendMessage(anyString());
            assertEquals(1, graves.constructed().size()); assertEquals(1, h.entityWork.size());
            h.drain(); verify(h.owner).sendMessage("Grave at 1");
        }
    }
}
