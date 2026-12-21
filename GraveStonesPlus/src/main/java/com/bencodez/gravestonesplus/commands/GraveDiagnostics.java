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

    public static void search(GraveStonesPlus plugin, CommandSender sender, String owner, String state) {
        if (!sender.hasPermission("GraveStonesPlus.Diagnose")) return;
        String mode = state.toLowerCase(java.util.Locale.ROOT);
        if (!List.of("active", "history", "blocked").contains(mode)) {
            sender.sendMessage("/gsp search <player|*> <active|history|blocked>");
            return;
        }
        List<Grave> active = mode.equals("history") ? List.of() : plugin.activeGraveSnapshot();
        List<Grave> history = mode.equals("active") ? List.of() : plugin.brokenGraveSnapshot();
        List<Grave> matches = Stream.concat(active.stream(), history.stream())
                .filter(grave -> "*".equals(owner) || grave.isOwner(owner)
                        || owner.equalsIgnoreCase(String.valueOf(grave.getGravesConfig().getUuid())))
                .filter(grave -> !mode.equals("blocked") || blocked(plugin, grave))
                .sorted(Comparator.comparingLong((Grave grave) -> grave.getGravesConfig().getTime()).reversed())
                .limit(10).toList();
        if (matches.isEmpty()) sender.sendMessage("No matching graves");
        for (Grave grave : matches) {
            Location point = grave.getGravesConfig().getLocation();
            String position = point == null ? "unknown position" : grave.getGravesConfig().getWorldId()
                    + " (" + point.getBlockX() + "," + point.getBlockY() + "," + point.getBlockZ() + ")";
            sender.sendMessage(grave.getGravesConfig().getPlayerName() + " | " + position
                    + " | " + java.time.Instant.ofEpochMilli(grave.getGravesConfig().getTime())
                    + " | XP " + grave.getGravesConfig().getExp()
                    + (blocked(plugin, grave) ? " | recovery blocked" : ""));
        }
    }

    private static boolean blocked(GraveStonesPlus plugin, Grave grave) {
        String id = GraveIdentity.of(grave.getGravesConfig());
        return id == null || plugin.getGraveClaimLedger().isBlocked(id);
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
            boolean blocked = blocked(plugin, grave);
            String status = grave.isRemove() || grave.getGravesConfig().isDestroyed() ? "history" : "active";
            Location location = grave.getGravesConfig().getLocation();
            String line = status + " | " + grave.getLocationDescription()
                    + " | recovery " + (blocked ? "blocked" : "no cached hold (archive unchecked)");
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
