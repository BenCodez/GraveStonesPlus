package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.bukkit.Bukkit;
import org.mockito.MockedStatic;
import com.bencodez.gravestonesplus.storage.GravesConfig;

/** Drive the actual asynchronous claim around a simulated storage reload. */
public final class CodecClaimHarness implements AutoCloseable {
    private final GraveActionsTest.Harness harness = new GraveActionsTest.Harness();

    public CodecClaimHarness() throws Exception {
        harness.grave.getGravesConfig().getItems().clear();
        harness.bukkit.when(() -> Bukkit.getWorld(harness.world.getUID())).thenReturn(harness.world);
    }
    public MockedStatic<Bukkit> bukkit() { return harness.bukkit; }
    public GravesConfig record() { return harness.grave.getGravesConfig(); }

    public void begin(Runnable publication) {
        doAnswer(call -> {
            harness.active.remove(harness.grave);
            publication.run();
            return null;
        }).when(harness.plugin).removeGrave(harness.grave);
        harness.grave.claim(harness.owner);
        verify(harness.owner, never()).giveExp(anyInt());
    }
    public void complete() throws Exception {
        harness.drain();
        verify(harness.plugin).removeGrave(harness.grave);
        verify(harness.owner).giveExp(17);
        assertTrue(record().isDestroyed());
    }
    public void verifyNoReplay() throws Exception {
        harness.grave.claim(harness.owner);
        harness.drain();
        verify(harness.owner, times(1)).giveExp(17);
    }
    @Override public void close() { harness.close(); }
}
