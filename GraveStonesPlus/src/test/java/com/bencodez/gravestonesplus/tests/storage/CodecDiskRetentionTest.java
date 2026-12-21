package com.bencodez.gravestonesplus.tests.storage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.*;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.storage.*;
class CodecDiskRetentionTest {
    @TempDir Path directory;
    @ParameterizedTest @ValueSource(strings={"graves","brokengraves"})
    void damagedAndDuplicateOriginalsSurviveReloadBeforeQueuedUnrelatedSave(String section)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);ConfigurationSerialization.registerClass(GravesConfig.class);
            var bad=fixture.record(fixture.frame(1));bad.put("extension",new LinkedHashSet<>(List.of("alpha","beta")));
            var badTwin=new LinkedHashMap<>(bad);badTwin.put("EXP",23);
            var healthyMap=fixture.record(fixture.frame(0));healthyMap.put("Time",456L);
            var healthy=GravesConfig.deserialize(healthyMap);
            var companion=GravesConfig.deserialize(fixture.record(fixture.frame(0)));
            String opposite=section.equals("graves")?"brokengraves":"graves";
            Path file=directory.resolve(section+".yml");
            var original=new YamlConfiguration();original.set(section,List.of(GravesConfig.deserialize(bad),GravesConfig.deserialize(badTwin),healthy));original.set(opposite,List.of(companion));
            original.save(file.toFile());
            var data=new YamlConfiguration();data.load(file.toFile());
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();
            doAnswer(call->{data.set(call.getArgument(0),call.getArgument(1));data.save(file.toFile());return null;}).when(locations).setValue(anyString(),any());
            var loaded=section.equals("graves")?locations.loadGraves():locations.loadBrokenGraves();assertEquals(1,loaded.size());assertEquals(456L,loaded.getFirst().getTime());
            assertTrue((section.equals("graves")?locations.loadBrokenGraves():locations.loadGraves()).isEmpty());
            Runnable queued=()->{if(section.equals("graves"))locations.setGrave(List.of(healthy));else locations.setBrokenGrave(List.of(healthy));};
            data.load(file.toFile()); // A real YAML read crosses an already queued unrelated publication.
            queued.run();
            if(section.equals("graves"))locations.setBrokenGrave(List.of());else locations.setGrave(List.of());
            var restarted=new YamlConfiguration();restarted.load(file.toFile());
            var rows=restarted.getList(section);assertEquals(3,rows.size());
            var held=rows.stream().map(GravesConfig.class::cast).filter(GravesConfig::hasUnreadableItems).toList();assertEquals(2,held.size());
            assertEquals(Set.of(17,23),held.stream().map(row->((Number)row.serialize().get("EXP")).intValue()).collect(java.util.stream.Collectors.toSet()));
            for(var row:held){assertEquals(bad.get("ItemsEncoded"),row.serialize().get("ItemsEncoded"));assertEquals(bad.get("extension"),row.serialize().get("extension"));assertThrows(IllegalStateException.class,row::getExp);}
            assertEquals(1,restarted.getList(opposite).size());
        }
    }
    @Test void ownerReadsBothIdentitiesWithoutWaitingForPublication() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var fixture = new CodecRecordFixture();
            fixture.availableWorld(bukkit);
            var fields = fixture.record(fixture.frame(0));
            var first = GravesConfig.deserialize(fields);
            fields.put("Time", 456L);
            var second = GravesConfig.deserialize(fields);
            fields.put("Time", 789L);
            var unrelated = GravesConfig.deserialize(fields);
            var data = new YamlConfiguration();
            data.set("graves", List.of(first));
            var locations = mock(GraveLocations.class, CALLS_REAL_METHODS);
            doReturn(data).when(locations).getData();
            locations.loadGraves();
            var manager = mock(GraveStorageManager.class, CALLS_REAL_METHODS);
            var field = GraveStorageManager.class.getDeclaredField("backend");
            field.setAccessible(true);
            field.set(manager, new FlatFileGraveStorageBackend(locations));
            var entered = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            doAnswer(call -> {
                entered.countDown();
                assertTrue(release.await(5, java.util.concurrent.TimeUnit.SECONDS));
                data.set("graves", call.getArgument(1));
                return null;
            }).when(locations).setValue(eq("graves"), any());
            try (var executor = java.util.concurrent.Executors.newFixedThreadPool(2)) {
                var writer = executor.submit(() -> locations.setGrave(List.of(second)));
                try {
                    assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
                    assertTrue(executor.submit(() -> manager.conflictsWithActive(first)
                            && manager.conflictsWithActive(second) && !manager.conflictsWithActive(unrelated))
                            .get(2, java.util.concurrent.TimeUnit.SECONDS));
                } finally { release.countDown(); }
                writer.get(3, java.util.concurrent.TimeUnit.SECONDS);
                assertFalse(manager.conflictsWithActive(first));
                assertTrue(manager.conflictsWithActive(second));
            }
        }
    }

    @Test void workerDoesNotReencodeHealthyOppositeSection() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var fixture = new CodecRecordFixture();
            fixture.availableWorld(bukkit);
            var record = GravesConfig.deserialize(fixture.record(fixture.frame(0)));
            var data = new YamlConfiguration();
            data.set("brokengraves", List.of(record));
            var locations = mock(GraveLocations.class, CALLS_REAL_METHODS);
            doReturn(data).when(locations).getData();
            doAnswer(call -> {
                data.set(call.getArgument(0), call.getArgument(1));
                data.saveToString();
                return null;
            }).when(locations).setValue(anyString(), any());
            try (var codec = mockStatic(InventorySerializer.class)) {
                locations.setGrave(List.of());
                assertEquals(List.of(record), locations.loadBrokenGraves());
                locations.setBrokenGrave(List.of());
                assertTrue(locations.loadBrokenGraves().isEmpty());
                codec.verifyNoInteractions();
            }
        }
    }

    @Test void workerPreservesHeldCompanionWithoutDecodingOrReencoding() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            var fixture = new CodecRecordFixture();
            fixture.availableWorld(bukkit);
            ConfigurationSerialization.registerClass(GravesConfig.class);
            var valid = fixture.record(fixture.frame(0));
            var damaged = fixture.record(fixture.frame(2));
            var data = new YamlConfiguration();
            data.set("graves", List.of(GravesConfig.deserialize(valid)));
            data.set("brokengraves", List.of(GravesConfig.deserialize(damaged)));
            Path file = directory.resolve("held.yml");
            var locations = mock(GraveLocations.class, CALLS_REAL_METHODS);
            doReturn(data).when(locations).getData();
            doReturn(file.toFile()).when(locations).getdFile();
            doAnswer(call -> {
                data.set(call.getArgument(0), call.getArgument(1));
                data.save(file.toFile());
                return null;
            }).when(locations).setValue(anyString(), any());
            var flat = new FlatFileGraveStorageBackend(locations);
            assertTrue(flat.loadGraves().isEmpty());
            assertEquals(1, com.bencodez.gravestonesplus.tests.TestAccess.withheld(flat).size());
            bukkit.clearInvocations();
            try (var codec = mockStatic(InventorySerializer.class)) {
                locations.saveSnapshot(List.of(), List.of());
                locations.setGrave(List.of());
                locations.setBrokenGrave(List.of());
                codec.verifyNoInteractions();
                bukkit.verify(() -> Bukkit.getWorld(any(UUID.class)), never());
            }
            String document = Files.readString(file);
            assertEquals(2, document.split("extension: preserved", -1).length - 1);
            var restarted = new YamlConfiguration();
            restarted.load(file.toFile());
            for (String key : List.of("graves", "brokengraves")) {
                assertEquals(1, restarted.getList(key).size());
                assertInstanceOf(GravesConfig.class, restarted.getList(key).getFirst());
                assertEquals(key.equals("graves") ? valid.get("ItemsEncoded") : damaged.get("ItemsEncoded"),
                        ((Map<?, ?>) data.getList(key).getFirst()).get("ItemsEncoded"));
            }
        }
    }

    @Test void realReloadWaitsForActualSynchronousDocumentPublicationNotItsDispatch()throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);ConfigurationSerialization.registerClass(GravesConfig.class);
            var bad=fixture.record(fixture.frame(3));var healthyMap=fixture.record(fixture.frame(0));healthyMap.put("Time",456L);
            var healthy=GravesConfig.deserialize(healthyMap);var data=new YamlConfiguration();data.set("graves",List.of(GravesConfig.deserialize(bad),healthy));data.set("brokengraves",List.of());
            data.save(directory.resolve("Graves.yml").toFile());
            var plugin=mock(com.bencodez.gravestonesplus.GraveStonesPlus.class,RETURNS_DEEP_STUBS);when(plugin.getDataFolder()).thenReturn(directory.toFile());when(plugin.getFeatureIO()).thenReturn(null);
            var locations=spy(new GraveLocations(plugin));var entered=new java.util.concurrent.CountDownLatch(1);var release=new java.util.concurrent.CountDownLatch(1);
            doAnswer(call->{entered.countDown();assertTrue(release.await(3,java.util.concurrent.TimeUnit.SECONDS));call.callRealMethod();return null;}).when(locations).saveData();
            var executor=java.util.concurrent.Executors.newFixedThreadPool(2);
            var writer=executor.submit(()->locations.setGrave(List.of(healthy)));
            try {
                assertTrue(entered.await(3,java.util.concurrent.TimeUnit.SECONDS));
                var attempted=new java.util.concurrent.CountDownLatch(1);var reload=executor.submit(()->{
                    try(var workerBukkit=mockStatic(Bukkit.class)) {
                        fixture.availableWorld(workerBukkit);attempted.countDown();locations.reloadData();
                    }
                });
                assertTrue(attempted.await(3,java.util.concurrent.TimeUnit.SECONDS));
                assertThrows(java.util.concurrent.TimeoutException.class,()->reload.get(100,java.util.concurrent.TimeUnit.MILLISECONDS));
                release.countDown();writer.get(3,java.util.concurrent.TimeUnit.SECONDS);reload.get(3,java.util.concurrent.TimeUnit.SECONDS);
                assertEquals(1,locations.loadGraves().size());assertEquals(456L,locations.loadGraves().getFirst().getTime());
                var stored=new YamlConfiguration();stored.load(directory.resolve("Graves.yml").toFile());
                assertEquals(2,stored.getList("graves").size());
                var held=stored.getList("graves").stream().map(GravesConfig.class::cast).filter(GravesConfig::hasUnreadableItems).findFirst().orElseThrow();
                assertEquals(bad.get("ItemsEncoded"),held.serialize().get("ItemsEncoded"));
            } finally {release.countDown();executor.shutdown();assertTrue(executor.awaitTermination(3,java.util.concurrent.TimeUnit.SECONDS));}
        }
    }
    @Test void unknownOpaqueRowDoesNotDiscardANewlyCapturedReadableRecord()throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);
            var healthy=GravesConfig.deserialize(fixture.record(fixture.frame(0)));
            var data=new YamlConfiguration();data.set("graves",List.of("opaque original"));
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();
            doAnswer(call->{data.set(call.getArgument(0),call.getArgument(1));return null;}).when(locations).setValue(anyString(),any());
            locations.setGrave(List.of(healthy));
            assertEquals(2,data.getList("graves").size());assertTrue(data.getList("graves").contains("opaque original"));
            assertTrue(data.getList("graves").contains(healthy));
            assertTrue(locations.loadGraves().isEmpty(),"ambiguous originals remain withheld, not discarded");
        }
    }
    @Test void heldRecordCannotPayItemsOrExperienceThroughRealGraveEntryPoints()throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();var raw=fixture.record(fixture.frame(2));var record=GravesConfig.deserialize(raw);
            var plugin=mock(com.bencodez.gravestonesplus.GraveStonesPlus.class);var actor=mock(org.bukkit.entity.Player.class);
            var grave=new com.bencodez.gravestonesplus.graves.Grave(plugin,record);
            grave.claim(actor);grave.dropItemsOnGround(actor);grave.createGrave();grave.removeGrave(com.bencodez.gravestonesplus.events.GraveRemoveReason.EXPIRED);
            verifyNoInteractions(plugin,actor);assertEquals(raw,record.serialize());assertFalse(record.isDestroyed());
        }
    }
}
