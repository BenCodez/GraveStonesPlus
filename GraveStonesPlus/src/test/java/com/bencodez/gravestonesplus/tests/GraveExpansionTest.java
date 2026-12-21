package com.bencodez.gravestonesplus.tests;

import com.bencodez.gravestonesplus.pluginhandles.GraveExpansion;
import com.bencodez.gravestonesplus.graves.Grave;
import java.util.List;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class GraveExpansionTest {
    @Test void countAcrossWorldsButOnlyNavigateWithinCurrentWorld() {
        World world = mock(World.class);
        UUID id = UUID.randomUUID();
        when(world.getUID()).thenReturn(id);
        Grave near = mock(Grave.class, RETURNS_DEEP_STUBS);
        Grave other = mock(Grave.class, RETURNS_DEEP_STUBS);
        when(near.getGravesConfig().getWorldId()).thenReturn(id);
        when(near.getGravesConfig().getLocation()).thenReturn(new Location(world, 3, 64, 4));
        when(near.getGravesConfig().getTime()).thenReturn(2000L);
        when(near.getExpiryDeadline()).thenReturn(14000L);
        when(other.getGravesConfig().getWorldId()).thenReturn(UUID.randomUUID());
        when(other.getGravesConfig().getLocation()).thenReturn(new Location(null, 1, 64, 0));
        when(other.getGravesConfig().getTime()).thenReturn(3000L);
        var values = GraveExpansion.values(List.of(near, other), new Location(world, 0, 64, 0), 4000L);
        assertEquals("2", values.get("count"));
        assertEquals("5", values.get("distance"));
        assertEquals("3 64 4", values.get("nearest"));
        assertEquals("10", values.get("expiry"));
        assertEquals("3", values.get("last_death"));
    }
}
