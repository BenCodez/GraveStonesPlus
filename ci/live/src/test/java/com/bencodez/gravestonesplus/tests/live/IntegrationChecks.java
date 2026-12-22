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

    static void slimefun(LiveProbe probe, GraveStonesPlus plugin) {
        require(Bukkit.getPluginManager().isPluginEnabled("Slimefun"), "Slimefun not enabled");
        try {
            var sf = api("Slimefun", "io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem");
            Object sword = sf.getMethod("getById", String.class).invoke(null, "SOULBOUND_SWORD");
            require(sword != null && plugin.getSlimefun().isSoulBoundItem((ItemStack) sf.getMethod("getItem").invoke(sword)),
                    "Slimefun soulbound sword");
            require(!plugin.getSlimefun().isSoulBoundItem(new ItemStack(Material.DIAMOND)), "ordinary item bound");
            probe.pass();
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }

    static void exercise(LiveProbe probe, GraveStonesPlus plugin, Player player, Grave grave) {
        for (String name : List.of("Vault", "Essentials", "WorldEdit", "WorldGuard", "PvPManager", "NBTAPI"))
            require(Bukkit.getPluginManager().isPluginEnabled(name), name + " not enabled");
        require(plugin.getPvpManager().canHaveGrave(player), "peaceful player blocked");
        require(plugin.isNbtAPIHooked(), "NBTAPI missing");
        try {
            var helper = Bukkit.getPlayerExact("HelperTester");
            require(helper != null && !helper.isOp(), "combat opponent");
            var marker = grave.getGravesConfig().getLocation().getBlock();
            require(marker.getX() < 64 || marker.getX() > 70, "marker inside control region");
            var outside = marker.getRelative(3, 0, 0);
            outside.setType(Material.STONE);
            var allowed = new org.bukkit.event.block.BlockBreakEvent(outside, helper);
            Bukkit.getPluginManager().callEvent(allowed);
            require(!allowed.isCancelled(), "ordinary break outside region denied");
            var ordinary = marker.getWorld().getBlockAt(65, marker.getY(), 2);
            ordinary.setType(Material.STONE);
            var denied = new org.bukkit.event.block.BlockBreakEvent(ordinary, helper);
            Bukkit.getPluginManager().callEvent(denied);
            require(denied.isCancelled(), "WorldGuard cuboid block-break denial missing");
            var hit = new org.bukkit.event.block.BlockBreakEvent(grave.getGravesConfig().getLocation().getBlock(), helper);
            Bukkit.getPluginManager().callEvent(hit);
            require(hit.isCancelled() && plugin.isLiveGrave(grave), "marker protection alongside WorldGuard");
            var combat = api("PvPManager", "me.chancesd.pvpmanager.player.CombatPlayer");
            var get = combat.getMethod("get", Player.class);
            Object actor = get.invoke(null, player);
            combat.getMethod("tag", boolean.class, combat).invoke(actor, true, get.invoke(null, helper));
            require(!plugin.getPvpManager().canHaveGrave(player), "tagged player allowed a grave");
            var reason = api("PvPManager", "me.chancesd.pvpmanager.player.UntagReason");
            combat.getMethod("untag", reason).invoke(actor, reason.getField("PLUGIN_API").get(null));
            require(plugin.getPvpManager().canHaveGrave(player), "untag failed");
            var rules = ItemRuleEvaluator.forPlayer(plugin, player);
            var item = new ItemStack(Material.DIAMOND);
            require(rules.evaluate(item) == ItemRuleEvaluator.Outcome.GRAVE_DEFAULT, "ordinary diamond");
            var nbt = api("NBTAPI", "de.tr7zw.nbtapi.NBTItem");
            Object tagged = nbt.getConstructor(ItemStack.class).newInstance(item);
            nbt.getMethod("setString", String.class, String.class).invoke(tagged, "Soulbound", "yes");
            require(rules.evaluate((ItemStack) nbt.getMethod("getItem").invoke(tagged)) == ItemRuleEvaluator.Outcome.IGNORE,
                    "NBT exclusion");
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
