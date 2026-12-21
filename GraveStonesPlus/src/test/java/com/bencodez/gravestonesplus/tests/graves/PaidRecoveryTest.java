package com.bencodez.gravestonesplus.tests.graves;

import com.bencodez.gravestonesplus.graves.ClaimResult;
import com.bencodez.gravestonesplus.pluginhandles.RecoveryFee;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaidRecoveryTest {
    private void prepare(ClaimHarness h) {
        when(h.owner.hasPermission("GraveStonesPlus.RemoteRecovery")).thenReturn(true);
        when(h.ownerInventory.getMaxStackSize()).thenReturn(64);
        when(h.cloned.getMaxStackSize()).thenReturn(64);
        when(h.stored.getMaxStackSize()).thenReturn(64);
    }

    @ParameterizedTest @ValueSource(strings = {"charged", "declined", "uncertain", "price", "permission", "space"})
    void onlyConfirmedAndAcceptedChargesDeliver(String outcome) throws Exception {
        try (var h = new ClaimHarness(); var vault = mockStatic(RecoveryFee.class)) {
            prepare(h);
            vault.when(() -> RecoveryFee.price(h.plugin)).thenReturn(25);
            if (outcome.equals("uncertain"))
                vault.when(() -> RecoveryFee.withdraw(h.owner, 25)).thenThrow(new IllegalStateException("lost reply"));
            else vault.when(() -> RecoveryFee.withdraw(h.owner, 25)).thenReturn(!outcome.equals("declined"));
            if (outcome.equals("permission")) when(h.owner.hasPermission("GraveStonesPlus.RemoteRecovery")).thenReturn(false);
            if (outcome.equals("space")) when(h.ownerInventory.getItem(anyInt())).thenReturn(h.stored);
            var claim = h.grave.recoverPaid(h.owner, outcome.equals("price") ? 24 : 25);
            h.drain();
            boolean paid = outcome.equals("charged");
            boolean held = outcome.equals("uncertain");
            assertEquals(paid ? ClaimResult.COMPLETED : held ? ClaimResult.HELD : ClaimResult.DENIED,
                    ClaimHarness.await(claim));
            assertEquals(paid || held, h.ledger.isBlocked(h.identity()));
            if (paid || held) {
                var retry = h.grave.recoverPaid(h.owner, 25);
                h.drain();
                assertNotEquals(ClaimResult.COMPLETED, ClaimHarness.await(retry));
            }
            vault.verify(() -> RecoveryFee.withdraw(h.owner, 25),
                    times(paid || held || outcome.equals("declined") ? 1 : 0));
            verify(h.owner, times(paid ? 1 : 0)).giveExp(17);
            verify(h.ownerInventory, times(paid ? 1 : 0)).setItem(4, h.cloned);
        }
    }

    @Test void disabledByDefaultAndOnFolia() throws Exception {
        try (var h = new ClaimHarness()) {
            assertEquals(0, RecoveryFee.price(h.plugin));
            var config = new org.bukkit.configuration.file.YamlConfiguration();
            config.set("RemoteRecoveryCost", 25);
            when(h.config.getData()).thenReturn(config);
            assertEquals(25, RecoveryFee.price(h.plugin));
            when(h.folia.isFolia()).thenReturn(true);
            assertEquals(0, RecoveryFee.price(h.plugin));
        }
    }
}
