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

class CodecCallerRetentionTest {
    @TempDir Path directory;
    @ParameterizedTest @ValueSource(ints={1,8,9,10,11})
    void incompleteFallbackCannotReplaceDamagedPrimaryButFallbackOnlyLegacyRemainsReadable(int suffix)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);
            var raw=fixture.record(fixture.frame(suffix));raw.put("Items",Map.of(0,new CodecRecordFixture.StoredItem("first")));
            var held=GravesConfig.deserialize(raw);assertTrue(held.hasUnreadableItems());
            assertThrows(IllegalStateException.class,held::getItems);assertThrows(IllegalStateException.class,held::getExp);assertEquals(raw,held.serialize());
            var legacy=new LinkedHashMap<>(raw);legacy.remove("ItemsEncoded");var readable=GravesConfig.deserialize(legacy);
            assertFalse(readable.hasUnreadableItems());assertEquals(1,readable.getItems().size());assertEquals(17,readable.getExp());
            var yaml=new YamlConfiguration();yaml.set("graves",List.of(held));var location=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(yaml).when(location).getData();
            ConfigurationSerialization.registerClass(GravesConfig.class);ConfigurationSerialization.registerClass(CodecRecordFixture.StoredItem.class);
            Path path=directory.resolve("mixed.yml");
            doAnswer(call->{yaml.set(call.getArgument(0),call.getArgument(1));yaml.save(path.toFile());return null;}).when(location).setValue(anyString(),any());
            doReturn(path.toFile()).when(location).getdFile();
            location.setGrave(List.of());
            location.saveSnapshot(List.of(), List.of());
            var restarted=new YamlConfiguration();restarted.load(path.toFile());
            yaml.set("graves", "invalid section");
            assertThrows(IllegalStateException.class, () -> location.setGrave(List.of()));
            assertThrows(IllegalStateException.class, () -> location.saveSnapshot(List.of(), List.of()));
            var stored=(GravesConfig)restarted.getList("graves").getFirst();assertTrue(stored.hasUnreadableItems());
            assertEquals(raw.get("ItemsEncoded"),stored.serialize().get("ItemsEncoded"));assertEquals(raw.get("Items"),stored.serialize().get("Items"));
        }
    }
    @ParameterizedTest @ValueSource(ints = {1,2,3,4,5,6,7,8,9,10,11})
    void damagedSuffixKeepsOriginalRecordAndDeniesItemsAndXp(int suffix) throws Exception {
        var fixture = new CodecRecordFixture();
        String encoded = fixture.frame(suffix);
        assertThrows(IOException.class, () -> InventorySerializer.decode(encoded));
        try (var bukkit = mockStatic(Bukkit.class)) {
            var original = fixture.record(encoded); var grave = GravesConfig.deserialize(original);
            assertThrows(IllegalStateException.class, grave::getItems);
            assertThrows(IllegalStateException.class, grave::getExp);
            assertEquals(original, grave.serialize());
        }
        var decode = GravesMySQLTable.class.getDeclaredMethod("decodeItemsSafe", String.class); decode.setAccessible(true);
        var failure = assertThrows(InvocationTargetException.class, () -> decode.invoke(null, encoded));
        assertInstanceOf(java.io.UncheckedIOException.class, failure.getCause());
    }
}
