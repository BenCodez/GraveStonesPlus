package com.bencodez.gravestonesplus.commands;

import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.gravestonesplus.graves.GraveIdentity;

/** Read-only, bounded reporting. Never force a chunk load for diagnostics. */
public final class GraveDiagnostics {
    private GraveDiagnostics() { }

    public static List<Grave> recent(List<Grave> active, List<Grave> broken, String owner, int limit) {
        return Stream.concat(active.stream(), broken.stream())
                .filter(grave -> owner == null || grave.isOwner(owner))
                .sorted(Comparator.comparingLong((Grave grave) -> grave.getGravesConfig().getTime()).reversed())
                .limit(limit).toList();
    }

    public static void report(GraveStonesPlus plugin, CommandSender sender, String owner) {
        List<Grave> active = plugin.activeGraveSnapshot();
        List<Grave> broken = plugin.brokenGraveSnapshot();
        sender.sendMessage("Storage " + (plugin.getStorageManager().isMySQL() ? "MySQL" : "flatfile")
                + " | active " + active.size() + " | history " + broken.size());
        if (owner == null) return;
        List<Grave> matches = recent(active, broken, owner, 10);
        if (matches.isEmpty()) sender.sendMessage("No records found for " + owner);
        for (Grave grave : matches) {
            String id = GraveIdentity.of(grave.getGravesConfig());
            boolean blocked = id == null || plugin.getGraveClaimLedger().isBlocked(id);
            String status = grave.isRemove() || grave.getGravesConfig().isDestroyed() ? "history" : "active";
            Location location = grave.getGravesConfig().getLocation();
            String line = status + " | " + grave.getLocationDescription()
                    + " | recovery " + (blocked ? "blocked" : "no ledger hold");
            if (location == null || location.getWorld() == null || !status.equals("active")
                    || !location.getWorld().isChunkLoaded(location.getBlockX() >> 4, location.getBlockZ() >> 4)) {
                sender.sendMessage(line + " | marker unchecked");
                continue;
            }
            plugin.getBukkitScheduler().runTask(plugin, () -> {
                if (!plugin.isEnabled()) return;
                String marker = !plugin.isLiveGrave(grave) || !location.getWorld().isChunkLoaded(
                        location.getBlockX() >> 4, location.getBlockZ() >> 4) ? "unchecked"
                        : grave.isValid() ? "present" : "missing";
                Runnable reply = () -> {
                    if (plugin.isEnabled() && sender.hasPermission("GraveStonesPlus.Diagnose")
                            && (!(sender instanceof Player player) || player.isOnline()))
                        sender.sendMessage(line + " | marker " + marker);
                };
                if (sender instanceof Player player) plugin.getBukkitScheduler().runTask(plugin, reply, player);
                else plugin.getBukkitScheduler().runTask(plugin, reply);
            }, location);
        }
    }
}
