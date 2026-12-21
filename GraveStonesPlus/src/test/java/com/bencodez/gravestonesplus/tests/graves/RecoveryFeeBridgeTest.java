package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import com.bencodez.gravestonesplus.tests.TestAccess;

public class RecoveryFeeBridgeTest {
    public interface Economy { Response withdrawPlayer(OfflinePlayer player, double price); }
    public record Response(boolean accepted) {
        public boolean transactionSuccess() { return accepted; }
    }
    public interface WrongProvider { Object withdrawPlayer(OfflinePlayer player, double price); }

    @Test void verifiesApiBeforeDebitingAndReadsTheActualResponse() {
        Player player = mock(Player.class);
        Economy provider = mock(Economy.class);
        when(provider.withdrawPlayer(player, 25.0)).thenReturn(new Response(true), new Response(false))
                .thenThrow(new IllegalStateException("uncertain"));
        assertTrue(TestAccess.debit(Economy.class, provider, player, 25));
        assertFalse(TestAccess.debit(Economy.class, provider, player, 25));
        assertThrows(IllegalStateException.class, () -> TestAccess.debit(Economy.class, provider, player, 25));
        verify(provider, times(3)).withdrawPlayer(player, 25.0);
        WrongProvider wrong = mock(WrongProvider.class);
        assertFalse(TestAccess.debit(WrongProvider.class, wrong, player, 25));
        verifyNoInteractions(wrong);
    }
}
