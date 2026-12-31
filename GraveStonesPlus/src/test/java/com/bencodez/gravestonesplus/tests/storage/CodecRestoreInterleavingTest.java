package com.bencodez.gravestonesplus.tests.storage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.*;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.io.TempDir;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.storage.*;
class CodecRestoreInterleavingTest {
    @TempDir Path directory;
    static void field(Object target,String name,Object value)throws Exception {var f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    @ParameterizedTest @ValueSource(strings={"live","liveProjected","disk","diskProjected"})
    void conflictingReadableActiveCopyDeclinesBeforeMarkerAndPreservesDistinctPayloads(String mode)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);ConfigurationSerialization.registerClass(GravesConfig.class);
            var a=GravesConfig.deserialize(fixture.record(fixture.frame(0)));
            var otherItems=new HashMap<Integer,org.bukkit.inventory.ItemStack>();otherItems.put(-1,new CodecRecordFixture.StoredItem("other equipment"));otherItems.put(35,new CodecRecordFixture.StoredItem("other main"));
            var bFields=fixture.record(InventorySerializer.encode(otherItems));bFields.put("EXP",29);bFields.put("Destroyed",true);bFields.put("DestroyedTime",200L);
            var b=GravesConfig.deserialize(bFields);var data=new YamlConfiguration();
            Object storedA=a;
            if(mode.endsWith("Projected")){var raw=new LinkedHashMap<>(a.serialize());raw.put("==",GravesConfig.class.getName());storedA=raw;}
            data.set("graves",List.of(storedA));data.set("brokengraves",List.of(b));Path file=directory.resolve("collision.yml");data.save(file.toFile());String original=Files.readString(file);
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();locations.loadGraves();doNothing().when(locations).saveData();
            var writes=new java.util.concurrent.atomic.AtomicInteger();doAnswer(call->{writes.incrementAndGet();data.set(call.getArgument(0),call.getArgument(1));data.save(file.toFile());return null;}).when(locations).setValue(anyString(),any());
            var plugin=mock(GraveStonesPlus.class,RETURNS_DEEP_STUBS);var storage=new GraveStorageManager(plugin);field(storage,"backend",new FlatFileGraveStorageBackend(locations));field(plugin,"storageManager",storage);
            var existing=new Grave(plugin,a);var target=spy(new Grave(plugin,b));target.setLastClick(98L);var marker=new java.util.concurrent.atomic.AtomicInteger();doAnswer(call->{marker.incrementAndGet();return null;}).when(target).createGrave();
            var active=new ArrayList<Grave>();if(mode.startsWith("live"))active.add(existing);var broken=new ArrayList<>(List.of(target));field(plugin,"graves",active);field(plugin,"brokenGraves",broken);
            // No write is pending, so the stored active copy is a real duplicate.
            doReturn(java.util.concurrent.CompletableFuture.completedFuture(null)).when(plugin.getFeatureIO()).barrier();
            doCallRealMethod().when(plugin).recreateBrokenGrave(target,null,true);
            assertFalse(plugin.recreateBrokenGrave(target,null,true).join());
            verify(target,never()).recreateAsync(any(),anyBoolean());
            assertEquals(0,marker.get(),"ambiguous active identity must decline before marker activation");assertEquals(0,writes.get());assertEquals(original,Files.readString(file));
            assertEquals(mode.startsWith("live")?List.of(existing):List.of(),active);assertEquals(List.of(target),broken);assertTrue(b.isDestroyed());assertTrue(target.isRemove());assertEquals(98L,target.getLastClick());
            var restarted=new YamlConfiguration();restarted.load(file.toFile());var keptA=(GravesConfig)restarted.getList("graves").getFirst();var keptB=(GravesConfig)restarted.getList("brokengraves").getFirst();
            assertEquals(17,keptA.getExp());assertEquals(a.getItems(),keptA.getItems());assertFalse(keptA.isDestroyed());assertEquals(29,keptB.getExp());assertEquals(otherItems,keptB.getItems());assertTrue(keptB.isDestroyed());
        }
    }
    @ParameterizedTest @ValueSource(strings={"same","unknown","sameProjected","unknownProjected"})
    void actualRestoreAfterReloadPublishesActiveTransitionWithOpaqueCompanionInOneWrite(String mode)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class)) {
            String kind=mode.replace("Projected","");
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);ConfigurationSerialization.registerClass(GravesConfig.class);
            var raw=fixture.record(fixture.frame(0));raw.put("Destroyed",true);raw.put("DestroyedTime",200L);
            var healthy=GravesConfig.deserialize(raw);var data=new YamlConfiguration();data.set("graves",List.of());data.set("brokengraves",List.of(healthy));
            Path file=directory.resolve("Graves.yml");data.save(file.toFile());
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();locations.loadGraves();doNothing().when(locations).saveData();var writes=new ArrayList<String>();
            doAnswer(call->{data.set(call.getArgument(0),call.getArgument(1));data.save(file.toFile());writes.add(Files.readString(file));return null;}).when(locations).setValue(anyString(),any());
            var plugin=mock(GraveStonesPlus.class,RETURNS_DEEP_STUBS);var storage=new GraveStorageManager(plugin);field(storage,"backend",new FlatFileGraveStorageBackend(locations));
            field(plugin,"storageManager",storage);field(plugin,"gravesConfig",locations);
            var grave=spy(new Grave(plugin,healthy));var marker=new java.util.concurrent.atomic.AtomicInteger();doAnswer(call->{marker.incrementAndGet();return null;}).when(grave).createGrave();
            field(plugin,"graves",new ArrayList<Grave>());field(plugin,"brokenGraves",new ArrayList<>(List.of(grave)));
            var manager=spy(storage);field(plugin,"storageManager",manager);
            doCallRealMethod().when(plugin).recreateBrokenGrave(grave,null,true);
            doAnswer(call->{
                grave.createGrave();healthy.setDestroyed(false);healthy.setDestroyedTime(0);
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }).when(grave).recreateAsync(null,true);
            doReturn(file.toFile()).when(locations).getdFile();
            doAnswer(call->{
                locations.saveSnapshot(List.of(healthy),List.of());writes.add(Files.readString(file));
                return java.util.concurrent.CompletableFuture.completedFuture(true);
            }).when(manager).saveSnapshotFromObjects(any(),any());
            var bad=fixture.record(fixture.frame(1));var reloaded=new YamlConfiguration();reloaded.set("graves",List.of());reloaded.set("brokengraves",kind.equals("same")?List.of(GravesConfig.deserialize(bad),healthy):List.of("opaque original",healthy));
            reloaded.save(file.toFile());data.load(file.toFile());
            if(mode.endsWith("Projected"))locations.setBrokenGrave(List.of());writes.clear();
            assertTrue(plugin.recreateBrokenGrave(grave,null,true).join());assertEquals(1,marker.get());assertFalse(healthy.isDestroyed());
            var restarted=new YamlConfiguration();restarted.load(file.toFile());
            assertEquals(1,restarted.getList("graves").size());assertEquals(1,restarted.getList("brokengraves").size());
            var restored=(GravesConfig)restarted.getList("graves").getFirst();assertFalse(restored.isDestroyed());assertEquals(0L,restored.getDestroyedTime());assertEquals(17,restored.getExp());assertEquals(2,restored.getItems().size());
            assertEquals(1,writes.size(),"one YAML publication must move the admitted readable restore");
            if(kind.equals("same"))assertEquals(bad.get("ItemsEncoded"),((GravesConfig)restarted.getList("brokengraves").getFirst()).serialize().get("ItemsEncoded"));
            else assertEquals("opaque original",restarted.getList("brokengraves").getFirst());
            assertFalse(plugin.recreateBrokenGrave(grave,null,true).join());assertEquals(1,marker.get());assertEquals(1,writes.size());
            restarted.set("brokengraves",List.of());restarted.save(file.toFile());data.load(file.toFile());assertEquals(1,locations.loadGraves().size());assertTrue(locations.loadBrokenGraves().isEmpty());
        }
    }
}
