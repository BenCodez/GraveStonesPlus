package com.bencodez.gravestonesplus.tests.live;

import static com.bencodez.gravestonesplus.tests.live.LiveProbe.require;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.ClaimResult;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.listeners.ItemRuleEvaluator;
import java.util.List;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

final class IntegrationChecks {
    private static Class<?> api(String plugin, String name) throws ReflectiveOperationException {
        return Bukkit.getPluginManager().getPlugin(plugin).getClass().getClassLoader().loadClass(name);
    }

    static void exercise(LiveProbe probe, GraveStonesPlus plugin, Player player, Grave grave) {
        for (String name : List.of("Vault", "Essentials", "WorldEdit", "WorldGuard", "PvPManager", "NBTAPI", "Slimefun"))
            require(Bukkit.getPluginManager().isPluginEnabled(name), name + " not enabled");
        require(plugin.getPvpManager().canHaveGrave(player), "peaceful player blocked");
        require(plugin.isNbtAPIHooked(), "NBTAPI missing");
        try {
            var rules = ItemRuleEvaluator.forPlayer(plugin, player);
            var item = new ItemStack(Material.DIAMOND);
            require(rules.evaluate(item) == ItemRuleEvaluator.Outcome.GRAVE_DEFAULT, "ordinary diamond");
            var nbt = api("NBTAPI", "de.tr7zw.nbtapi.NBTItem");
            Object tagged = nbt.getConstructor(ItemStack.class).newInstance(item);
            nbt.getMethod("setString", String.class, String.class).invoke(tagged, "Soulbound", "yes");
            require(rules.evaluate((ItemStack) nbt.getMethod("getItem").invoke(tagged)) == ItemRuleEvaluator.Outcome.IGNORE,
                    "NBT exclusion");
            var sf = api("Slimefun", "io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem");
            Object sword = sf.getMethod("getById", String.class).invoke(null, "SOULBOUND_SWORD");
            require(sword != null && plugin.getSlimefun().isSoulBoundItem((ItemStack) sf.getMethod("getItem").invoke(sword)),
                    "Slimefun soulbound sword");
            var vault = api("Vault", "net.milkbowl.vault.economy.Economy");
            Object economy = Bukkit.getServicesManager().load(vault);
            require(economy != null, "missing economy provider");
            vault.getMethod("depositPlayer", OfflinePlayer.class, double.class).invoke(economy, player, 100d);
            double before = balance(vault, economy, player);
            require(before >= 100, "deposit");
            grave.recoverPaid(player, 14).whenComplete((result, error) -> probe.later(player, 1, () -> {
                require(error == null && result == ClaimResult.COMPLETED, "Vault claim " + result + " " + error);
                require(balance(vault, economy, player) == before - 14, "wrong debit");
                probe.checkPaid(player);
            }));
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    private static double balance(Class<?> vault, Object economy, Player player) {
        try { return (double) vault.getMethod("getBalance", OfflinePlayer.class).invoke(economy, player); }
        catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }
}
