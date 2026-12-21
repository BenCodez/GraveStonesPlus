package com.bencodez.gravestonesplus.tests;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import com.bencodez.gravestonesplus.storage.GravesConfig;

class LegacyGraveRecordTest {
    @Test
    void damagedPayloadCannotBecomeAnEmptyClaim() throws Exception {
        Map<String, Object> row = new HashMap<>();
        row.put("UUID", UUID.randomUUID().toString());
        row.put("PlayerName", "Owner");
        row.put("World", UUID.randomUUID().toString());
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            for (String key : java.util.List.of("ItemsEncoded", "Items")) {
                row.put(key, "AQID");
                var withheld = GravesConfig.deserialize(row);
                assertThrows(IllegalStateException.class, withheld::getItems);
                assertThrows(IllegalStateException.class, withheld::getExp);
                assertEquals(row, withheld.serialize());
                row.remove(key);
            }
        }
        var decode = com.bencodez.gravestonesplus.storage.GravesMySQLTable.class
                .getDeclaredMethod("decodeItemsSafe", String.class);
        decode.setAccessible(true);
        for (String missing : new String[] {null, ""}) {
            assertInstanceOf(java.io.UncheckedIOException.class,
                    assertThrows(java.lang.reflect.InvocationTargetException.class, () -> decode.invoke(null, missing)).getCause());
        }
        assertInstanceOf(java.io.UncheckedIOException.class,
                assertThrows(java.lang.reflect.InvocationTargetException.class, () -> decode.invoke(null, "AQID")).getCause());
    }

    @Test
    void legacyMapRetainsSlotKeysContentsExperienceAndDisplayIdentity() {
        UUID worldId = UUID.randomUUID();
        UUID owner = UUID.randomUUID();
        UUID display = UUID.randomUUID();
        ItemStack helmet = mock(ItemStack.class);
        ItemStack main = mock(ItemStack.class);
        Map<String, ItemStack> legacyItems = new TreeMap<>();
        legacyItems.put("-1", helmet);
        legacyItems.put("27", main);
        Map<String, Object> old = new HashMap<>();
        old.put("UUID", owner.toString());
        old.put("PlayerName", "Owner");
        old.put("World", worldId.toString());
        old.put("X", 12);
        old.put("Y", 64);
        old.put("Z", -8);
        old.put("EXP", 42);
        old.put("Time", 1234L);
        old.put("DisplayUUID", display.toString());
        old.put("Items", legacyItems);
        World world = mock(World.class);
        try (MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getWorld(worldId)).thenReturn(world);
            GravesConfig record = GravesConfig.deserialize(old);
            assertEquals(owner, record.getUuid());
            assertSame(world, record.getLocation().getWorld());
            assertEquals(42, record.getExp());
            assertEquals(1234L, record.getTime());
            assertEquals(display, record.getDisplayUUID());
            assertEquals("DISPLAY_ENTITY", record.getGraveDisplayType());
            assertEquals(2, record.getItems().size());
            assertSame(helmet, record.getItems().get(-1));
            assertSame(main, record.getItems().get(27));
            assertFalse(record.isDestroyed());
        }
    }
}
