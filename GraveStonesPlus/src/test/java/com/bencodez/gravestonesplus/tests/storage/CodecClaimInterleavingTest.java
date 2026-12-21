package com.bencodez.gravestonesplus.tests.storage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.nio.file.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.configuration.serialization.ConfigurationSerialization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.storage.*;
class CodecClaimInterleavingTest {
    @TempDir Path directory;
    @org.junit.jupiter.params.ParameterizedTest @org.junit.jupiter.params.provider.ValueSource(strings={"unrelated","same","unknown","sameProjected","unknownProjected"})
    void actualClaimAfterReloadPreservesOpaqueRowsWithoutRevivingPaidActiveCopy(String mode)throws Exception {
        String kind=mode.replace("Projected","");
        try(var claim = new com.bencodez.gravestonesplus.tests.graves.CodecClaimHarness()) {
            var fixture=new CodecRecordFixture();fixture.availableWorld(claim.bukkit());ConfigurationSerialization.registerClass(GravesConfig.class);
            var healthy=claim.record();
            var bad=fixture.record(fixture.frame(1));
            var data=new YamlConfiguration();data.set("graves",List.of(GravesConfig.deserialize(bad),healthy));data.set("brokengraves",List.of());
            Path file=directory.resolve("Graves.yml");data.save(file.toFile());
            var locations=mock(GraveLocations.class,CALLS_REAL_METHODS);doReturn(data).when(locations).getData();
            var publications=new ArrayList<String>();
            doAnswer(call->{data.set(call.getArgument(0),call.getArgument(1));data.save(file.toFile());publications.add(Files.readString(file));return null;}).when(locations).setValue(anyString(),any());
            doReturn(file.toFile()).when(locations).getdFile();
            claim.begin(() -> locations.saveSnapshot(List.of(), List.of(healthy)));
            bad.put("ItemsEncoded",fixture.frame(2));
            if(kind.equals("same")) {
                bad.put("Time",healthy.getTime());
                bad.put("World",healthy.getWorldId().toString());
                bad.put("UUID",healthy.getUuid().toString());
            }
            var repairedRead=new YamlConfiguration();
            repairedRead.set("graves",kind.equals("unrelated")?List.of(GravesConfig.deserialize(bad),healthy):List.of(healthy));
            repairedRead.set("brokengraves",kind.equals("same")?List.of(GravesConfig.deserialize(bad)):kind.equals("unknown")?List.of("opaque original"):List.of());
            repairedRead.save(file.toFile());data.load(file.toFile());
            var expected=kind.equals("unknown")?null:((GravesConfig)data.getList(kind.equals("same")?"brokengraves":"graves").getFirst()).serialize();
            if(mode.endsWith("Projected"))locations.setGrave(List.of());
            publications.clear();
            claim.complete();
            verify(locations,times(1)).saveSnapshot(List.of(),List.of(healthy));
            publications.add(Files.readString(file));
            var restarted=new YamlConfiguration();restarted.load(file.toFile());
            if(kind.equals("unrelated")) {
                var held=(GravesConfig)restarted.getList("graves").getFirst();assertTrue(held.hasUnreadableItems());assertEquals(expected,held.serialize());
                assertEquals(1,restarted.getList("brokengraves").size());assertThrows(IllegalStateException.class,held::getItems);assertThrows(IllegalStateException.class,held::getExp);
            } else {
                assertTrue(restarted.getList("graves").isEmpty(),"paid active copy must retire even when another original is held");
                var first=new YamlConfiguration();first.loadFromString(publications.getFirst());assertTrue(first.getList("graves").isEmpty(),"the same durable write must retire the paid active copy");
                assertEquals(2,restarted.getList("brokengraves").size());
                if(kind.equals("same")) {
                    var held=restarted.getList("brokengraves").stream().filter(GravesConfig.class::isInstance).map(GravesConfig.class::cast).filter(GravesConfig::hasUnreadableItems).findFirst().orElseThrow();
                    assertEquals(expected,held.serialize());
                } else assertTrue(restarted.getList("brokengraves").contains("opaque original"));
                var paid=restarted.getList("brokengraves").stream().filter(GravesConfig.class::isInstance).map(GravesConfig.class::cast).filter(row->!row.hasUnreadableItems()).findFirst().orElseThrow();
                assertTrue(paid.isDestroyed());
                restarted.set("brokengraves",List.of(paid));restarted.save(file.toFile());data.load(file.toFile());
                locations.setGrave(List.of());assertTrue(locations.loadGraves().isEmpty(),"repairing/removing the companion must not expose another payout");
            }
            claim.verifyNoReplay();
        }
    }
}
