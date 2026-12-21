package com.bencodez.gravestonesplus.tests;

import com.bencodez.gravestonesplus.commands.GraveDiagnostics;
import com.bencodez.gravestonesplus.graves.Grave;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticsTest {
    @Test void unauthorizedSearchDoesNotReadSnapshots() {
        var plugin = mock(com.bencodez.gravestonesplus.GraveStonesPlus.class);
        var sender = mock(org.bukkit.command.CommandSender.class);
        GraveDiagnostics.search(plugin, sender, "*", "active");
        verifyNoInteractions(plugin);
    }

    @Test void historyByOfflineUuidIsBoundedAndReadsNoLiveMarkers() {
        var plugin = mock(com.bencodez.gravestonesplus.GraveStonesPlus.class);
        var sender = mock(org.bukkit.command.CommandSender.class);
        when(sender.hasPermission("GraveStonesPlus.Diagnose")).thenReturn(true);
        Grave grave = mock(Grave.class, RETURNS_DEEP_STUBS);
        var owner = java.util.UUID.randomUUID();
        when(grave.getGravesConfig().getUuid()).thenReturn(owner);
        when(grave.getGravesConfig().getWorldId()).thenReturn(null);
        when(grave.getGravesConfig().getLocation()).thenReturn(null);
        when(grave.getGravesConfig().getPlayerName()).thenReturn("Alex");
        when(plugin.brokenGraveSnapshot()).thenReturn(java.util.Collections.nCopies(11, grave));
        GraveDiagnostics.search(plugin, sender, owner.toString(), "HISTORY");
        verify(sender, times(10)).sendMessage(startsWith("Alex |"));
        verify(plugin, never()).activeGraveSnapshot();
        verify(grave, never()).isValid();
    }

    @Test void boundsResultsAfterFilteringAndSortingAcrossStates() {
        Grave old = mock(Grave.class, RETURNS_DEEP_STUBS);
        Grave recent = mock(Grave.class, RETURNS_DEEP_STUBS);
        Grave other = mock(Grave.class, RETURNS_DEEP_STUBS);
        when(old.isOwner("Alex")).thenReturn(true);
        when(recent.isOwner("Alex")).thenReturn(true);
        when(old.getGravesConfig().getTime()).thenReturn(5L);
        when(recent.getGravesConfig().getTime()).thenReturn(10L);
        when(other.getGravesConfig().getTime()).thenReturn(20L);
        assertEquals(List.of(recent), GraveDiagnostics.recent(List.of(other, old), List.of(recent), "Alex", 1));
        assertEquals(List.of(other, recent, old), GraveDiagnostics.recent(List.of(other, old), List.of(recent), null, 5));
        verify(other, never()).isValid();
    }
}
