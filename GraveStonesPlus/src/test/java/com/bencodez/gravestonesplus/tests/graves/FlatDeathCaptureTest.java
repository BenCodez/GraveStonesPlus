package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.Path;
import java.util.List;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.tests.storage.CodecRecordFixture.StoredItem;
import org.junit.jupiter.api.io.TempDir;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.storage.*;

class FlatDeathCaptureTest {
    @TempDir Path directory;

    @ParameterizedTest @ValueSource(strings = {"cancel", "missing", "reentrant", "restoration"})
    void retirementBeforeTimerStillPersistsOneDeathWithItemsAndXp(String mode) throws Exception {
        try (var h = new GraveActionsTest.Harness()) {
            h.active.clear();
            when(h.plugin.getFeatureIO()).thenReturn(h.io);
            var manager = new GraveStorageManager(h.plugin);
            when(h.plugin.getStorageManager()).thenReturn(manager);
            var locations = mock(GraveLocations.class, CALLS_REAL_METHODS);
            var data = new YamlConfiguration();
            var target = directory.resolve("Graves.yml").toFile();
            doReturn(data).when(locations).getData();
            doReturn(target).when(locations).getdFile();
            // The mock has no SimpleAPI plugin context. Persist its single-section
            // writes to the same file as the real atomic snapshot path.
            doAnswer(call -> {
                data.set(call.getArgument(0), call.getArgument(1));
                data.save(target);
                return null;
            }).when(locations).setValue(anyString(), any());
            doAnswer(call -> { data.save(target); return null; }).when(locations).saveData();
            var field = GraveStorageManager.class.getDeclaredField("backend");
            field.setAccessible(true);
            field.set(manager, new FlatFileGraveStorageBackend(locations));
            var record = h.grave.getGravesConfig();
            record.getItems().clear();
            record.getItems().put(-1, new StoredItem("helmet"));
            record.getItems().put(35, new StoredItem("last slot"));
            var creation = GraveCreationTask.death(h.plugin, record, h.owner, grave -> fail(), grave -> fail());
            boolean restoring = mode.equals("restoration");
            if (restoring) {
                var prior = new GravesConfig(record.getUuid(), "Owner", record.getLocation(), new java.util.HashMap<>(),
                        41, "previous", record.getTime() - 1, false, 0, null, null, "CHEST");
                manager.retainRestorationBatch(List.of(prior), List.of());
                assertTrue(creation.prepareCapture());
                h.active.add(new Grave(h.plugin, prior));
                manager.restorationResolved(prior);
            }
            var nativeMutation = mock(Runnable.class);
            if (mode.equals("reentrant")) doAnswer(call -> {
                manager.close();
                h.io.close();
                return null;
            }).when(nativeMutation).run();
            assertTrue(creation.capture(nativeMutation));
            verify(nativeMutation).run();
            assertNull(manager.prepareFlatDeath(record));
            record.getItems().clear();
            if (!mode.equals("missing")) {
                creation.cancel();
                creation.run();
            } else {
                h.io.barrier().get(5, java.util.concurrent.TimeUnit.SECONDS);
                h.io.barrier().get(5, java.util.concurrent.TimeUnit.SECONDS);
                assertTrue(target.isFile(), "an accepted death must reach disk without the location callback");
            }
            if (!restoring) manager.saveGravesFromObjects(List.of());
            manager.close();
            h.io.close();
            var yaml = new YamlConfiguration();
            org.bukkit.configuration.serialization.ConfigurationSerialization.registerClass(GravesConfig.class);
            yaml.load(target);
            var saved = yaml.getList("graves").stream().map(GravesConfig.class::cast).toList();
            assertEquals(restoring ? 2 : 1, saved.size());
            if (restoring) assertTrue(saved.stream().anyMatch(row -> row.getExp() == 41));
            var recovered = saved.stream().filter(row -> row.getTime() == record.getTime()).findFirst().orElseThrow();
            assertEquals(GraveIdentity.of(record), GraveIdentity.of(recovered));
            assertEquals(17, recovered.getExp());
            assertEquals(java.util.Map.of(-1, new StoredItem("helmet"), 35, new StoredItem("last slot")), recovered.getItems());
            assertNull(manager.prepareFlatDeath(record));
        }
    }
}
