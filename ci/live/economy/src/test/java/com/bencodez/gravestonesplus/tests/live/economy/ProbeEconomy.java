package com.bencodez.gravestonesplus.tests.live.economy;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.OfflinePlayer;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

public final class ProbeEconomy extends JavaPlugin implements Economy {
    private int attempts;
    @Override public void onEnable() {
        if (!java.util.Set.of("paid-death", "extra-interrupt", "extra-charged", "extra-held", "extra-revoke").contains(System.getProperty("live.scenario"))) throw new IllegalStateException("CI only");
        getServer().getServicesManager().register(Economy.class, this, this, ServicePriority.Normal);
    }
    @Override public Receipt withdrawPlayer(OfflinePlayer player, double amount) {
        if (!getServer().isPrimaryThread() || !player.isOnline() || !"PerkTester".equals(player.getName())
                || amount != 14 || ++attempts > 2) throw new IllegalStateException("Unexpected charge");
        String phase = System.getProperty("live.scenario");
        if (!phase.equals("paid-death") && !phase.equals("extra-interrupt")) {
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of("debits"), "14\n",
                        java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND,
                        java.nio.file.StandardOpenOption.SYNC);
            } catch (java.io.IOException failure) { throw new AssertionError(failure); }
        }
        if (phase.equals("extra-interrupt") || phase.equals("extra-charged")) {
            getLogger().info(phase.equals("extra-interrupt") ? "CRASH_BEFORE_DEBIT" : "CRASH_AFTER_DEBIT");
            // Freeze delivery until the driver kills this disposable child JVM.
            java.util.concurrent.locks.LockSupport.parkNanos(15_000_000_000L);
            throw new IllegalStateException("Crash checkpoint missed");
        }
        getLogger().info("TEST_DEBIT " + attempts);
        return new Receipt(attempts == 2);
    }
}
