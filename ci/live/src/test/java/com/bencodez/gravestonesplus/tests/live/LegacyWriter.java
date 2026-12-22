package com.bencodez.gravestonesplus.tests.live;

import static com.bencodez.gravestonesplus.tests.live.LiveProbe.require;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import org.bukkit.Material;
import org.bukkit.event.*;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.inventory.ItemStack;

// Bukkit reflects on all listener method signatures. Keep post-2.0 types out.
final class LegacyWriter implements Listener {
    private final LiveProbe probe;
    private final GraveStonesPlus plugin;

    LegacyWriter(LiveProbe probe, GraveStonesPlus plugin) {
        this.probe = probe;
        this.plugin = plugin;
    }

    @EventHandler public void join(PlayerJoinEvent event) {
        var owner = event.getPlayer();
        probe.later(owner, 6, () -> {
            require(plugin.getGraves(owner).isEmpty() && owner.getInventory().isEmpty(), "dirty 2.0 fixture");
            owner.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 13));
            owner.setHealth(0);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST) public void experience(PlayerDeathEvent event) {
        event.setDroppedExp(17);
    }

    @EventHandler(priority = EventPriority.MONITOR) public void capture(PlayerDeathEvent event) {
        require(event.getDroppedExp() == 0 && event.getDrops().isEmpty(), "legacy native payout");
        probe.getLogger().info("PROBE_ACTION respawn");
        var owner = event.getEntity();
        probe.later(owner, 3, () -> {
            require(!owner.isDead() && owner.getInventory().isEmpty() && plugin.getGraves(owner).size() == 1,
                    "legacy capture");
            probe.pass();
        });
    }
}
