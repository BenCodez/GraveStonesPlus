package com.bencodez.gravestonesplus.tests.live.economy;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

public final class ProbeEconomy extends JavaPlugin implements Economy {
    private int attempts;
    @Override public void onEnable() {
        if (!"paid-death".equals(System.getProperty("live.scenario"))) throw new IllegalStateException("CI only");
        getServer().getServicesManager().register(Economy.class, this, this, ServicePriority.Normal);
    }
    @Override public Receipt withdrawPlayer(OfflinePlayer player, double amount) {
        if (!getServer().isPrimaryThread() || !player.isOnline() || !"PerkTester".equals(player.getName())
                || amount != 14 || ++attempts > 2) throw new IllegalStateException("Unexpected charge");
        getLogger().info("TEST_DEBIT " + attempts);
        return new Receipt(attempts == 2);
    }
}
