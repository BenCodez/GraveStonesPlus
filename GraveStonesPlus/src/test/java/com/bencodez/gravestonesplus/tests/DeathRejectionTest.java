package com.bencodez.gravestonesplus.tests;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import java.util.logging.Logger;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.inventory.*;
import org.junit.jupiter.api.Test;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.listeners.PlayerDeathListener;

class DeathRejectionTest {
    private final org.mockito.MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
    @org.junit.jupiter.api.BeforeEach void placementEvents() {
        var events = mock(org.bukkit.plugin.PluginManager.class);
        bukkit.when(Bukkit::getPluginManager).thenReturn(events);
    }
    @org.junit.jupiter.api.AfterEach void closeEvents() { bukkit.close(); }

    static class Fixture {
        final GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        final Player player = mock(Player.class);
        final PlayerInventory inventory = mock(PlayerInventory.class);
        final World world = mock(World.class);
        final Block block = mock(Block.class);
        final ItemStack item = mock(ItemStack.class);
        final PlayerDeathEvent event = mock(PlayerDeathEvent.class);
        final List<ItemStack> drops = new ArrayList<>();
        final PlayerDeathListener listener = new PlayerDeathListener(plugin);
        Fixture() {
            when(plugin.getConfigFile().getData()).thenReturn(new org.bukkit.configuration.file.YamlConfiguration());
            when(item.getAmount()).thenReturn(1);
            when(item.isSimilar(item)).thenReturn(true);
            when(plugin.getGraveRestoration()).thenReturn(null);
            when(world.getUID()).thenReturn(UUID.randomUUID());
            var capture = mock(com.bencodez.gravestonesplus.storage.GraveStorageManager.FlatDeath.class);
            when(plugin.getStorageManager().prepareFlatDeath(any())).thenReturn(capture);
            doAnswer(call -> { ((Runnable) call.getArgument(0)).run(); return true; }).when(capture).capture(any());
            when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
            when(plugin.isEnabled()).thenReturn(true);
            when(plugin.getStorageManager().isMySQL()).thenReturn(false);
            when(plugin.getStorageManager().hasInitializedBackend()).thenReturn(true);
            when(plugin.getConfigFile().getDisabledWorlds()).thenReturn(new ArrayList<>());
            when(plugin.getConfigFile().getGraveLimit()).thenReturn(10);
            when(plugin.getConfigFile().getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.CHEST);
            when(plugin.getConfigFile().getKeepItemsWithLore()).thenReturn("");
            when(plugin.getConfigFile().getFormatDeath()).thenReturn("");
            when(plugin.getPvpManager()).thenReturn(null);
            when(plugin.getNbtConfigManager()).thenReturn(null);
            when(plugin.getSlimefun()).thenReturn(null);
            when(player.getUniqueId()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000001"));
            when(player.getName()).thenReturn("Owner"); when(player.getDisplayName()).thenReturn("Owner");
            when(player.hasPermission("GraveStonesPlus.AllowGrave")).thenReturn(true);
            when(player.getInventory()).thenReturn(inventory);
            when(player.getLocation()).thenReturn(new Location(world, 1, 64, 1));
            when(world.getMinHeight()).thenReturn(-64); when(world.getMaxHeight()).thenReturn(320);
            when(world.getBlockAt(any(Location.class))).thenReturn(block);
            when(world.getBlockAt(anyInt(), anyInt(), anyInt())).thenReturn(block);
            when(block.isEmpty()).thenReturn(true);
            Material material = mock(Material.class); when(material.isAir()).thenReturn(false);
            when(item.getType()).thenReturn(material); when(item.clone()).thenReturn(item);
            when(inventory.getContents()).thenReturn(new ItemStack[]{item});
            when(inventory.getArmorContents()).thenReturn(new ItemStack[4]);
            when(inventory.getItem(0)).thenReturn(item);
            drops.add(item); when(event.getDrops()).thenReturn(drops);
            when(event.getEntity()).thenReturn(player); when(event.getDroppedExp()).thenReturn(7);
        }
        void assertNativePreserved() {
            assertEquals(List.of(item), drops);
            verify(event, never()).setDroppedExp(anyInt());
            verify(plugin, never()).addGrave(any());
        }
    }
    @Test void itemPreparationFailurePreservesNativeRewards() {
        Fixture f = new Fixture();
        when(f.item.hasItemMeta()).thenThrow(new IllegalStateException("synthetic item failure"));
        try { f.listener.onPlayerDeath(f.event); } catch (IllegalStateException expected) { }
        f.assertNativePreserved();
    }
    @Test void earlyLocationCallbackLeavesNativeDropsAndExperience() {
        Fixture f = new Fixture();
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return null;
        }).when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        assertThrows(java.util.concurrent.RejectedExecutionException.class, () -> f.listener.onPlayerDeath(f.event));
        f.assertNativePreserved();
    }
    @Test void schedulerRejectionPreservesNativeRewards() {
        Fixture f = new Fixture();
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doThrow(new java.util.concurrent.RejectedExecutionException("synthetic rejection"))
            .when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        try { f.listener.onPlayerDeath(f.event); } catch (java.util.concurrent.RejectedExecutionException expected) { }
        f.assertNativePreserved();
    }
    @Test void missingLocationDoesNotRemoveExistingGrave() {
        Fixture f = new Fixture(); Grave old = mock(Grave.class);
        when(f.plugin.numberOfGraves(f.player.getUniqueId())).thenReturn(10);
        when(f.plugin.getOldestGrave(f.player.getUniqueId())).thenReturn(old);
        when(f.block.isEmpty()).thenReturn(false); when(f.block.getType()).thenReturn(Material.STONE);
        f.listener.onPlayerDeath(f.event);
        f.assertNativePreserved(); verify(old, never()).removeGrave(any());
    }
    @Test void displayPreparationFailurePreservesNativeRewards() {
        Fixture f = new Fixture();
        when(f.plugin.getConfigFile().getGraveDisplayTypeEnum()).thenThrow(new IllegalStateException("synthetic display failure"));
        try { f.listener.onPlayerDeath(f.event); } catch (IllegalStateException expected) { }
        f.assertNativePreserved();
    }
    @Test void uninitializedSelectedStoragePreservesNativeRewards() {
        Fixture f = new Fixture();
        var storage = new com.bencodez.gravestonesplus.storage.GraveStorageManager(f.plugin);
        when(f.plugin.getStorageManager()).thenReturn(storage);
        f.listener.onPlayerDeath(f.event);
        f.assertNativePreserved();
    }
    @Test void disabledPluginPreservesNativeRewards() {
        Fixture f = new Fixture(); when(f.plugin.isEnabled()).thenReturn(false);
        f.listener.onPlayerDeath(f.event);
        f.assertNativePreserved();
    }
    @Test void rejectedKeptItemSubmissionDoesNotCreateRespawnEntitlement() {
        Fixture f = new Fixture();
        var meta = mock(org.bukkit.inventory.meta.ItemMeta.class);
        when(f.item.hasItemMeta()).thenReturn(true); when(f.item.getItemMeta()).thenReturn(meta);
        when(meta.hasLore()).thenReturn(true); when(meta.getLore()).thenReturn(List.of("keep"));
        when(f.plugin.getConfigFile().getKeepItemsWithLore()).thenReturn("keep");
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doThrow(new java.util.concurrent.RejectedExecutionException("synthetic rejection"))
            .when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        try { f.listener.onPlayerDeath(f.event); } catch (java.util.concurrent.RejectedExecutionException expected) { }
        f.assertNativePreserved();
        var respawn = mock(org.bukkit.event.player.PlayerRespawnEvent.class);
        when(respawn.getPlayer()).thenReturn(f.player); f.listener.onRespawn(respawn);
        verify(f.plugin.getBukkitScheduler(), never()).runTask(eq(f.plugin), any(Runnable.class));
    }
    @Test void admittedRecordFreezesItemAndFinalOwnerBeforeDeferredWork() {
        Fixture f = new Fixture(); ItemStack clone = mock(ItemStack.class);
        when(f.item.clone()).thenReturn(clone);
        List<Runnable> callbacks = new ArrayList<>();
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doAnswer(call -> { callbacks.add(call.getArgument(1)); return mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class); })
            .when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        List<com.bencodez.gravestonesplus.storage.GravesConfig> records = new ArrayList<>();
        try (var construction = mockConstruction(Grave.class, (grave, context) -> {
            var record = (com.bencodez.gravestonesplus.storage.GravesConfig) context.arguments().get(1);
            records.add(record); when(grave.getGravesConfig()).thenReturn(record);
        })) {
            f.listener.onPlayerDeath(f.event);
            assertTrue(f.drops.isEmpty()); verify(f.event).setDroppedExp(0);
            when(f.player.getUniqueId()).thenReturn(UUID.fromString("00000000-0000-0000-0000-000000000002"));
            callbacks.get(0).run();
            assertEquals(1, records.size());
            assertEquals(UUID.fromString("00000000-0000-0000-0000-000000000001"), records.get(0).getUuid());
            assertSame(clone, records.get(0).getItems().get(0)); assertEquals(7, records.get(0).getExp());
        }
    }

    @Test void storageClosedBeforeDeathRetainsNativeRewardsEvenWhenCloseFails() throws Exception {
        Fixture f = new Fixture();
        var manager = new com.bencodez.gravestonesplus.storage.GraveStorageManager(f.plugin);
        var backend = mock(com.bencodez.gravestonesplus.storage.GraveStorageBackend.class);
        var field = manager.getClass().getDeclaredField("backend"); field.setAccessible(true); field.set(manager, backend);
        var initialized = manager.getClass().getDeclaredField("flatInitialized"); initialized.setAccessible(true); initialized.setBoolean(manager, true);
        when(f.plugin.getStorageManager()).thenReturn(manager);
        doThrow(new IllegalStateException("synthetic close failure")).when(f.plugin.getFeatureIO()).admit();
        assertThrows(IllegalStateException.class, manager::close);
        f.listener.onPlayerDeath(f.event); f.assertNativePreserved();
    }
    @Test void disableDuringPreparationLeavesNativeRewardsAndOldGrave() {
        Fixture f = new Fixture(); Grave old = mock(Grave.class);
        when(f.plugin.numberOfGraves(f.player.getUniqueId())).thenReturn(10);
        when(f.plugin.getOldestGrave(f.player.getUniqueId())).thenReturn(old);
        when(f.item.hasItemMeta()).thenAnswer(call -> { when(f.plugin.isEnabled()).thenReturn(false); return false; });
        f.listener.onPlayerDeath(f.event); f.assertNativePreserved();
        verify(old, never()).removeGrave(any());
    }
    @Test void sameDeferredCreationCannotRunTwiceOrReenterFromChunkLoading() {
        Fixture f = new Fixture(); List<Runnable> callbacks = new ArrayList<>();
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doAnswer(call -> { callbacks.add(call.getArgument(1)); return mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class); })
            .when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        try (var construction = mockConstruction(Grave.class, (grave, context) -> {
            java.util.concurrent.atomic.AtomicBoolean entered = new java.util.concurrent.atomic.AtomicBoolean();
            doAnswer(call -> { if (entered.compareAndSet(false, true)) callbacks.get(0).run(); return null; }).when(grave).loadChunk(false);
        })) {
            f.listener.onPlayerDeath(f.event);
            callbacks.get(0).run(); callbacks.get(0).run();
            verify(f.plugin, times(1)).addGrave(construction.constructed().get(0));
        }
    }

    @Test void limitFailureAfterSubmissionPreservesNativeRewardsAndDisarmsCallback() {
        Fixture f = new Fixture(); List<Runnable> callbacks = new ArrayList<>();
        Grave oldest = mock(Grave.class);
        when(f.plugin.numberOfGraves(f.player.getUniqueId())).thenReturn(10);
        when(f.plugin.getOldestGrave(f.player.getUniqueId())).thenReturn(oldest);
        doThrow(new IllegalStateException("synthetic limit failure")).when(oldest).removeGrave(any());
        var scheduler = f.plugin.getBukkitScheduler().getFoliaLib().getImpl();
        doAnswer(call -> { callbacks.add(call.getArgument(1)); return mock(com.bencodez.simpleapi.folialib.wrapper.task.WrappedTask.class); })
            .when(scheduler).runAtLocationTimer(any(Location.class), any(Runnable.class), eq(2L), eq(1L), eq(java.util.concurrent.TimeUnit.SECONDS));
        try { f.listener.onPlayerDeath(f.event); } catch (IllegalStateException expected) { }
        f.assertNativePreserved();
        callbacks.get(0).run();
        verify(f.plugin, never()).addGrave(any());
    }

}
