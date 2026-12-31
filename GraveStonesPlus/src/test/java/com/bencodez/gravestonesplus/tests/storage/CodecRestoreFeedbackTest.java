package com.bencodez.gravestonesplus.tests.storage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.storage.*;
import com.bencodez.advancedcore.api.inventory.BInventory.ClickEvent;
import com.bencodez.advancedcore.api.item.ItemBuilder;
class CodecRestoreFeedbackTest {
    static void field(Object target,String name,Object value)throws Exception {var f=target.getClass().getDeclaredField(name);f.setAccessible(true);f.set(target,value);}
    @ParameterizedTest @ValueSource(booleans={false,true})
    void actualMenuReportsAdmissionRatherThanBackendHandling(boolean collision)throws Exception {
        try(var bukkit=mockStatic(Bukkit.class);var builders=mockConstruction(ItemBuilder.class,withSettings().defaultAnswer(RETURNS_SELF))) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(bukkit);
            var a=GravesConfig.deserialize(fixture.record(fixture.frame(0)));
            var bFields=fixture.record(fixture.frame(0));bFields.put("Destroyed",true);bFields.put("EXP",29);var b=GravesConfig.deserialize(bFields);
            var data=new YamlConfiguration();data.set("graves",collision?List.of(a):List.of());data.set("brokengraves",List.of(b));
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();locations.loadGraves();
            doAnswer(call->{data.set(call.getArgument(0),call.getArgument(1));return null;}).when(locations).setValue(anyString(),any());
            var plugin=mock(GraveStonesPlus.class,RETURNS_DEEP_STUBS);when(plugin.getConfigFile().getGraveDisplayTypeEnum()).thenReturn(GraveDisplayType.CHEST);
            var storage=new GraveStorageManager(plugin);field(storage,"backend",new FlatFileGraveStorageBackend(locations));field(plugin,"storageManager",storage);
            var grave=spy(new Grave(plugin,b));doNothing().when(grave).createGrave();field(plugin,"graves",new ArrayList<Grave>());field(plugin,"brokenGraves",new ArrayList<>(List.of(grave)));
            var actor=mock(org.bukkit.entity.Player.class);var click=mock(ClickEvent.class);
            when(click.getClick()).thenReturn(ClickType.SHIFT_RIGHT);when(click.getPlayer()).thenReturn(actor);
            when(actor.isOnline()).thenReturn(true);when(actor.hasPermission("GraveStonesPlus.Admin")).thenReturn(true);
            when(plugin.isEnabled()).thenReturn(true);
            var scheduler=plugin.getBukkitScheduler();
            doAnswer(call->{((Runnable)call.getArgument(1)).run();return null;}).when(scheduler).runTask(eq(plugin),any(Runnable.class),eq(actor));
            // No write is pending, so the stored active copy is a real duplicate.
            doReturn(java.util.concurrent.CompletableFuture.completedFuture(null)).when(plugin.getFeatureIO()).barrier();
            doCallRealMethod().when(plugin).recreateBrokenGrave(grave,actor);
            doCallRealMethod().when(plugin).recreateBrokenGrave(grave,actor,true);
            doAnswer(call->{grave.createGrave();b.setDestroyed(false);return java.util.concurrent.CompletableFuture.completedFuture(true);})
                    .when(grave).recreateAsync(actor,true);
            var manager=spy(storage);field(plugin,"storageManager",manager);
            doReturn(java.util.concurrent.CompletableFuture.completedFuture(true)).when(manager).saveSnapshotFromObjects(any(),any());
            var button=grave.getGUIItemBroken();button.onClick(click);
            if(collision) {
                verify(actor,never()).sendMessage(argThat((String text)->text.contains("Grave readded")));
                verify(actor).sendMessage(argThat((String text)->text.contains("could not")));
                assertTrue(b.isDestroyed());verify(grave,never()).createGrave();
            } else {
                verify(actor).sendMessage(argThat((String text)->text.contains("Grave readded")));
                assertFalse(b.isDestroyed());verify(grave).createGrave();
                button.onClick(click);
                verify(actor,times(1)).sendMessage(argThat((String text)->text.contains("Grave readded")));
                verify(actor).sendMessage(argThat((String text)->text.contains("could not")));
                verify(grave,times(1)).createGrave();
            }
        }
    }
}
