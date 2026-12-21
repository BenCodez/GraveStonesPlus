package com.bencodez.gravestonesplus.tests;

import com.bencodez.gravestonesplus.graves.GravePayout;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InventorySpaceTest {
    @Test void occupiedEquipmentNeedsStorageWithoutMutatingInventory() {
        var inventory = mock(PlayerInventory.class);
        var item = mock(ItemStack.class);
        Material material = mock(Material.class);
        when(item.getType()).thenReturn(material);
        when(item.getMaxStackSize()).thenReturn(64);
        when(item.getAmount()).thenReturn(4);
        when(inventory.getMaxStackSize()).thenReturn(64);
        when(inventory.getItem(anyInt())).thenReturn(item);
        assertFalse(GravePayout.hasRoom(inventory, Map.of(-5, item)));
        when(inventory.getItem(1)).thenReturn(null);
        assertTrue(GravePayout.hasRoom(inventory, Map.of(-5, item)));
        assertFalse(GravePayout.hasRoom(inventory, Map.of(-5, item, 1, item)));
        when(inventory.getItem(40)).thenReturn(null);
        assertTrue(GravePayout.hasRoom(inventory, Map.of(-5, item, 1, item)));
        when(item.getAmount()).thenReturn(65);
        assertFalse(GravePayout.hasRoom(inventory, Map.of(1, item)));
        verify(inventory, never()).setItem(anyInt(), any());
    }
}
