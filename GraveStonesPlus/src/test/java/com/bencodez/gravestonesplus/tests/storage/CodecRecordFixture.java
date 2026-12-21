package com.bencodez.gravestonesplus.tests.storage;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.*;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.bukkit.util.io.BukkitObjectOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.storage.*;

public class CodecRecordFixture {
    @TempDir Path directory;
    void availableWorld(org.mockito.MockedStatic<Bukkit> bukkit) {
        var world = mock(World.class); UUID id = UUID.fromString("00000000-0000-4000-8000-000000000002");
        when(world.getUID()).thenReturn(id); bukkit.when(() -> Bukkit.getWorld(id)).thenReturn(world);
    }

    public static final class StoredItem extends ItemStack implements Serializable {
        private static final long serialVersionUID = 1L;
        final String label;
        public StoredItem(String label) { super(Material.STONE); this.label = label; }
        @Override public StoredItem clone() { return new StoredItem(label); }
        @Override public Map<String,Object> serialize() { return Map.of("label",label); }
        public static StoredItem deserialize(Map<String,Object> data) { return new StoredItem(data.get("label").toString()); }
        @Override public boolean equals(Object other) { return other instanceof StoredItem item && label.equals(item.label); }
        @Override public int hashCode() { return label.hashCode(); }
    }
    String frame(int suffix) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new BukkitObjectOutputStream(bytes)) {
            out.writeInt(2); out.writeObject(new StoredItem("first")); out.writeObject(new StoredItem("second"));
            if (suffix == 10) { out.writeObject(null); }
            else if (suffix == 11) { out.reset(); }
            else if (suffix == 8) { out.writeInt(0x534c5431);out.writeInt(1);out.writeInt(-2);out.writeInt(-1); }
            else if (suffix == 9) { out.writeInt(0x534c5431);out.writeInt(1);out.writeInt(-1);out.writeObject(null); }
            else if (suffix == 4) out.writeInt(0x01020304);
            else if (suffix == 5) { out.writeInt(0x534c5431); }
            else if (suffix == 6) { out.writeInt(0x534c5431); out.writeInt(2); out.writeInt(-1); }
            else if (suffix == 7) { out.writeInt(0x534c5431); out.writeInt(2); out.writeInt(-1); out.writeInt(-1); }
            else for (int i = 0; i < suffix; i++) out.writeByte(0x53);
        }
        return Base64.getEncoder().encodeToString(bytes.toByteArray());
    }
    Map<String,Object> record(String encoded) {
        var map = new LinkedHashMap<String,Object>();
        map.put("UUID", "00000000-0000-4000-8000-000000000001"); map.put("PlayerName", "Synthetic");
        map.put("World", "00000000-0000-4000-8000-000000000002");
        map.put("X", 1); map.put("Y", 64); map.put("Z", 1); map.put("Time", 123L); map.put("EXP", 17);
        map.put("ItemsEncoded", encoded); map.put("extension", "preserved"); return map;
    }
}
