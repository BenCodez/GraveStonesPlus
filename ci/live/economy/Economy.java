package net.milkbowl.vault.economy;

import org.bukkit.OfflinePlayer;

/** Only the reflective surface exercised by RecoveryFee. No accounts or money. */
public interface Economy {
    record Receipt(boolean transactionSuccess) {}
    Receipt withdrawPlayer(OfflinePlayer player, double amount);
}
