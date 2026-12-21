package com.bencodez.gravestonesplus.pluginhandles;

import com.bencodez.gravestonesplus.GraveStonesPlus;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

/** Optional Vault bridge. Only explicit remote owner recoveries can incur a charge. */
public final class RecoveryFee {
    private RecoveryFee() { }

    public static int price(GraveStonesPlus plugin) {
        if (plugin.getBukkitScheduler().getFoliaLib().isFolia()) return 0;
        var data = plugin.getConfigFile().getData();
        return data != null && data.isInt("RemoteRecoveryCost") ? Math.max(0, data.getInt("RemoteRecoveryCost")) : 0;
    }

    public static boolean withdraw(Player player, int price) {
        if (price <= 0 || !Bukkit.isPrimaryThread()) return false;
        Object provider;
        Class<?> api;
        try {
            var vault = Bukkit.getPluginManager().getPlugin("Vault");
            if (vault == null || !vault.isEnabled()) return false;
            ClassLoader loader = vault.getClass().getClassLoader();
            api = loader.loadClass("net.milkbowl.vault.economy.Economy");
            provider = Bukkit.getServicesManager().load(api);
            if (provider == null) return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
        return debit(api, provider, player, price);
    }

    private static boolean debit(Class<?> api, Object provider, Player player, int price) {
        java.lang.reflect.Method withdraw;
        java.lang.reflect.Method successful;
        try {
            withdraw = api.getMethod("withdrawPlayer", OfflinePlayer.class, double.class);
            // VaultAPI EconomyResponse exposes transactionSuccess() as a boolean method.
            successful = withdraw.getReturnType().getMethod("transactionSuccess");
            if (successful.getReturnType() != boolean.class) return false;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
            return false;
        }
        // A provider exception can follow a successful debit. Leave the claim
        // reserved for administrator reconciliation instead of inviting a retry.
        try {
            Object response = withdraw.invoke(provider, player, (double) price);
            return (boolean) successful.invoke(response);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError uncertain) {
            throw new IllegalStateException("Uncertain Vault debit", uncertain);
        }
    }
}
