package com.bencodez.gravestonesplus.tests;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.event.block.BlockPhysicsEvent;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import com.bencodez.advancedcore.api.item.ItemBuilder;
import com.bencodez.advancedcore.api.misc.MiscUtils;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.config.Config;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.graves.GraveDisplayType;
import com.bencodez.gravestonesplus.listeners.GraveBlockProtectionListener;
import com.bencodez.gravestonesplus.storage.GraveStorageManager;
import com.bencodez.gravestonesplus.storage.GravesConfig;

class GraveRecoveryTest {
    private GravesConfig record(boolean broken, String displayType, Block block) {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        Location location = mock(Location.class);
        when(location.getWorld()).thenReturn(world);
        when(location.getBlock()).thenReturn(block);
        HashMap<Integer, ItemStack> items = new HashMap<>();
        items.put(-1, mock(ItemStack.class));
        items.put(27, mock(ItemStack.class));
        return new GravesConfig(UUID.randomUUID(), "Owner", location,
                items, 42, "Death", 1234L, broken, broken ? 4567L : 0,
                null, null, displayType);
    }

    @Test
    void airAndFluidsRepairActiveRecordWithoutMovingContents() {
        for (Material material : new Material[] {Material.AIR, Material.CAVE_AIR, Material.WATER, Material.LAVA}) {
            Block block = mock(Block.class);
            when(block.getType()).thenReturn(material);
            GravesConfig record = record(false, "PLAYER_HEAD", block);
            GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
            Grave grave = new Grave(plugin, record);
            var items = record.getItems();
            when(plugin.getGraveRestoration().hasPending(anyString())).thenReturn(true);
            assertTrue(grave.recoverMissingMarker(), material.name());
            verify(plugin.getGraveRestoration()).retry();
            assertSame(record, grave.getGravesConfig());
            assertSame(items, record.getItems());
            assertEquals(42, record.getExp());
            assertFalse(record.isDestroyed());
        }
    }

    @Test
    void existingMarkersAreAcceptedAndSolidReplacementsAreNotOverwritten() {
        for (String type : new String[] {"PLAYER_HEAD", "CHEST", "DISPLAY_ENTITY"}) {
            Block block = mock(Block.class);
            when(block.getType()).thenReturn(Material.valueOf(type.equals("DISPLAY_ENTITY") ? "BARRIER" : type));
            Grave grave = spy(new Grave(null, record(false, type, block)));
            assertTrue(grave.recoverMissingMarker());
            verify(grave, never()).createGrave();
        }
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(Material.STONE);
        Grave grave = spy(new Grave(null, record(false, "PLAYER_HEAD", block)));
        assertFalse(grave.recoverMissingMarker());
        verify(grave, never()).createGrave();
    }

    @Test
    void brokenRecordsNeverAutomaticallyResurrect() {
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(Material.WATER);
        Grave grave = spy(new Grave(null, record(true, "PLAYER_HEAD", block)));
        assertTrue(grave.isRemove());
        assertFalse(grave.recoverMissingMarker());
        verify(grave, never()).createGrave();
    }

    private void enableRecreation(GraveStonesPlus plugin, Grave grave, GraveStorageManager storage) throws Exception {
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getStorageManager()).thenReturn(storage);
        setField(plugin, "storageManager", storage);
        setField(plugin, "graves", new ArrayList<Grave>());
        setField(plugin, "brokenGraves", new ArrayList<Grave>());
        when(storage.saveSnapshotFromObjects(any(), any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(true));
        when(plugin.getGraveClaimLedger().canRecreate(anyString())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(true));
        when(plugin.getTrustedGraveAccessStore().revokeForGraveAsync(anyString())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(true));
        doCallRealMethod().when(plugin).recreateBrokenGrave(grave, null, true);
        doNothing().when(grave).loadChunk(false);
        doNothing().when(grave).loadBlockMeta(any());
        doNothing().when(grave).createHologram();
        doAnswer(call -> {
            ((java.util.function.Consumer<?>) call.getArgument(1)).accept(null);
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        }).when(plugin.getBukkitScheduler().getFoliaLib().getImpl()).runAtLocation(any(Location.class), any());
        doAnswer(call -> {
            ((Runnable) call.getArgument(1)).run();
            return null;
        }).when(plugin.getBukkitScheduler()).runTask(eq(plugin), any(Runnable.class), any(Location.class));
    }

    @Test
    void explicitRecreationClearsRemovalAndDestroyedState() throws Exception {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        GravesConfig record = record(true, "CHEST", mock(Block.class));
        Grave grave = spy(new Grave(plugin, record));
        grave.setLastClick(987L);
        enableRecreation(plugin, grave, mock(GraveStorageManager.class));
        grave.createBrokenGrave();
        assertFalse(grave.isRemove());
        assertFalse(record.isDestroyed());
        assertEquals(0, record.getDestroyedTime());
        assertEquals(0, grave.getLastClick());
        assertEquals(42, record.getExp());
        verify(record.getLocation().getBlock()).setType(Material.CHEST);
    }

    @Test
    void staleRecoveryClickDoesNotRecreateOrDuplicateAnActiveGrave() throws Exception {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        GraveStorageManager storage = mock(GraveStorageManager.class);
        GravesConfig record = record(true, "CHEST", mock(Block.class));
        Grave grave = spy(new Grave(plugin, record));
        enableRecreation(plugin, grave, storage);
        ArrayList<Grave> active = new ArrayList<>();
        ArrayList<Grave> broken = new ArrayList<>();
        broken.add(grave);
        setField(plugin, "graves", active);
        setField(plugin, "brokenGraves", broken);
        setField(plugin, "storageManager", storage);
        doCallRealMethod().when(plugin).recreateBrokenGrave(grave);
        plugin.recreateBrokenGrave(grave);
        plugin.recreateBrokenGrave(grave);
        assertEquals(1, active.size());
        assertSame(grave, active.getFirst());
        assertTrue(broken.isEmpty());
        assertFalse(grave.isRemove());
        verify(grave, times(1)).createBrokenGrave();
        verify(storage, times(1)).saveSnapshotFromObjects(active, broken);
        verify(record.getLocation().getBlock(), times(1)).setType(Material.CHEST);
    }

    @Test
    void chestModeMenuIconNeverLooksUpAPlayerProfile() throws Exception {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class);
        Config config = mock(Config.class);
        when(plugin.getConfigFile()).thenReturn(config);
        when(config.getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.CHEST);
        Grave grave = new Grave(plugin, record(true, "PLAYER_HEAD", mock(Block.class)));
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
                MockedConstruction<ItemBuilder> builders = mockConstruction(ItemBuilder.class, (mock, context) -> {
                    assertEquals(Material.CHEST, context.arguments().getFirst());
                })) {
            var method = Grave.class.getDeclaredMethod("recoveryMenuIcon");
            method.setAccessible(true);
            Object icon = method.invoke(grave);
            assertSame(builders.constructed().getFirst(), icon);
            bukkit.verifyNoInteractions();
        }
    }

    @Test
    void deferredPhysicsRepairDoesNotRestoreRemovedGrave() {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(Material.PLAYER_HEAD);
        GravesConfig record = record(false, "PLAYER_HEAD", block);
        when(block.getLocation()).thenReturn(record.getLocation());
        Grave grave = spy(new Grave(plugin, record));
        BlockPhysicsEvent event = mock(BlockPhysicsEvent.class);
        when(event.getBlock()).thenReturn(block);
        MiscUtils misc = mock(MiscUtils.class);
        try (MockedStatic<MiscUtils> utils = mockStatic(MiscUtils.class)) {
            utils.when(MiscUtils::getInstance).thenReturn(misc);
            when(misc.getBlockMeta(block, "Grave")).thenReturn(grave);
            new GraveBlockProtectionListener(plugin).onPhysics(event);
            verify(event).setCancelled(true);
            ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
            verify(plugin.getBukkitScheduler()).runTask(eq(plugin), callback.capture(), eq(record.getLocation()));
            record.setDestroyed(true);
            when(block.getType()).thenReturn(Material.AIR);
            callback.getValue().run();
            verify(grave, never()).createGrave();
        }
    }

    @Test
    void queuedMarkerCreationDoesNotRestoreRemovedGrave() {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        Block block = mock(Block.class);
        GravesConfig record = record(false, "CHEST", block);
        Grave grave = new Grave(plugin, record);
        grave.createGrave();
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin.getBukkitScheduler()).runTask(eq(plugin), callback.capture(), eq(record.getLocation()));
        record.setDestroyed(true);
        callback.getValue().run();
        verifyNoInteractions(block);
    }

    @Test
    void recoveryRechecksSolidReplacementAtFinalWrite() {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(Material.WATER);
        GravesConfig record = record(false, "CHEST", block);
        Grave grave = new Grave(plugin, record);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getGraveRestoration().hasPending(anyString())).thenReturn(true);
        when(record.getLocation().getWorld().isChunkLoaded(0, 0)).thenReturn(true);
        grave.repairMissingMarkerAsync();
        assertTrue(grave.recoverMissingMarker());
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin.getBukkitScheduler()).runTask(eq(plugin), callback.capture(), eq(record.getLocation()));
        when(block.getType()).thenReturn(Material.STONE);
        callback.getValue().run();
        verify(block, never()).setType(any(Material.class), anyBoolean());
        assertFalse(record.isDestroyed());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"replacement", "successor", "untagged", "conflict", "pending", "owned"})
    void delayedCleanupChecksOwnershipAndMaterial(String mode) {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        Block block = mock(Block.class);
        when(block.getType()).thenReturn(mode.equals("replacement") ? Material.STONE : Material.CHEST);
        GravesConfig record = record(false, "CHEST", block);
        when(record.getLocation().getWorld().isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        Grave grave = new Grave(plugin, record);
        when(plugin.getName()).thenReturn("GraveStonesPlus");
        String identity = com.bencodez.gravestonesplus.graves.GraveIdentity.of(record);
        when(plugin.getStorageManager().isRecreationPending(identity)).thenReturn(mode.equals("pending"));
        var chunk = mock(org.bukkit.Chunk.class);
        when(block.getChunk()).thenReturn(chunk);
        var tags = mock(org.bukkit.persistence.PersistentDataContainer.class);
        when(chunk.getPersistentDataContainer()).thenReturn(tags);
        var tile = mock(org.bukkit.block.TileState.class);
        when(block.getState()).thenReturn(tile);
        var tileTags = mock(org.bukkit.persistence.PersistentDataContainer.class);
        when(tile.getPersistentDataContainer()).thenReturn(tileTags);
        when(tileTags.get(any(), eq(org.bukkit.persistence.PersistentDataType.STRING)))
                .thenReturn(mode.equals("untagged") ? null : mode.equals("conflict") ? "other" : identity);
        var metadata = mock(org.bukkit.metadata.MetadataValue.class);
        when(metadata.getOwningPlugin()).thenReturn(plugin);
        when(metadata.value()).thenReturn(mode.equals("successor") ? mock(Grave.class) : grave);
        when(block.getMetadata("Grave")).thenReturn(java.util.List.of(metadata));
        grave.removeSkull();
        ArgumentCaptor<Runnable> callback = ArgumentCaptor.forClass(Runnable.class);
        verify(plugin.getBukkitScheduler()).runTask(eq(plugin), callback.capture(), eq(record.getLocation()));
        callback.getValue().run();
        verify(block, times(mode.equals("owned") ? 1 : 0)).setType(Material.AIR);
        verify(tags, times(mode.equals("owned") ? 1 : 0)).remove(any());
    }

    @Test void failedProfileLookupStillOffersRecoveryIcon() throws Exception {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        when(plugin.getConfigFile().getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.PLAYER_HEAD);
        Grave grave = new Grave(plugin, record(true, "PLAYER_HEAD", mock(Block.class)));
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
                MockedConstruction<ItemBuilder> builders = mockConstruction(ItemBuilder.class)) {
            bukkit.when(() -> Bukkit.getOfflinePlayer(any(UUID.class))).thenThrow(new IllegalStateException("429"));
            var method = Grave.class.getDeclaredMethod("recoveryMenuIcon");
            method.setAccessible(true);
            assertSame(method.invoke(grave), builders.constructed().getFirst());
            verifyNoInteractions(builders.constructed().getFirst());
        }
    }

    @Test void foliaShutdownDetachesInsteadOfRemovingEntitiesOffRegion() throws Exception {
        GraveStonesPlus plugin = mock(GraveStonesPlus.class, RETURNS_DEEP_STUBS);
        Grave grave = spy(new Grave(plugin, record(false, "CHEST", mock(Block.class))));
        var line = mock(com.bencodez.advancedcore.api.hologram.Hologram.class);
        setField(grave, "topHologram", line);
        when(plugin.getBukkitScheduler().getFoliaLib().isFolia()).thenReturn(true);
        when(plugin.activeGraveSnapshot()).thenReturn(java.util.List.of(grave));
        doCallRealMethod().when(plugin).onUnLoad();
        plugin.onUnLoad();
        verify(plugin.getHologramHandler()).remove(line, false);
        verify(grave).removeTimer();
        verify(grave).removeHologram();
        verify(grave, never()).removeHologramsAround();
        verify(line, never()).kill();
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = (target instanceof Grave ? Grave.class : GraveStonesPlus.class).getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

}
