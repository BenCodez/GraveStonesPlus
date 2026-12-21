package com.bencodez.gravestonesplus.pluginhandles;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/** Placeholder reads never access world blocks, inventory, storage or live player locations. */
public final class GraveExpansion extends PlaceholderExpansion {
    private final GraveStonesPlus plugin;
    private final Map<UUID, Map<String, String>> cache = new ConcurrentHashMap<>();
    private volatile boolean closed;

    private GraveExpansion(GraveStonesPlus plugin) { this.plugin = plugin; }

    public static Runnable install(GraveStonesPlus plugin) {
        GraveExpansion expansion = new GraveExpansion(plugin);
        if (!expansion.register()) throw new IllegalStateException("Identifier already registered");
        try {
            var timer = plugin.getBukkitScheduler().getFoliaLib().getImpl().runTimer(expansion::refresh, 1L, 40L);
            return () -> {
                expansion.closed = true;
                try { timer.cancel(); }
                finally { expansion.cache.clear(); expansion.unregister(); }
            };
        } catch (RuntimeException | LinkageError failure) {
            expansion.unregister();
            throw failure;
        }
    }

    @Override public String getIdentifier() { return "gravestonesplus"; }
    @Override public String getAuthor() { return "BenCodez"; }
    @Override public String getVersion() { return plugin.getDescription().getVersion(); }
    @Override public boolean persist() { return true; }

    @Override public String onRequest(OfflinePlayer player, String parameter) {
        if (player == null || parameter == null) return null;
        String key = parameter.toLowerCase(Locale.ROOT);
        if (!List.of("count", "nearest", "distance", "expiry", "last_death").contains(key)) return null;
        return cache.getOrDefault(player.getUniqueId(), Map.of()).getOrDefault(key, "");
    }

    private void refresh() {
        if (closed || !plugin.isEnabled()) return;
        Map<UUID, List<Grave>> owners = new HashMap<>();
        for (Grave grave : plugin.activeGraveSnapshot()) {
            if (grave.isRemove() || grave.getGravesConfig().isDestroyed()) continue;
            owners.computeIfAbsent(grave.getGravesConfig().getUuid(), ignored -> new ArrayList<>()).add(grave);
        }
        java.util.Set<UUID> online = new java.util.HashSet<>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            UUID id = player.getUniqueId();
            online.add(id);
            List<Grave> records = owners.getOrDefault(id, List.of());
            try {
                plugin.getBukkitScheduler().runTask(plugin, () -> {
                    if (closed || !player.isOnline()) return;
                    cache.put(id, values(records, player.getLocation(), System.currentTimeMillis()));
                }, player);
            } catch (RuntimeException retired) { cache.remove(id); }
        }
        cache.keySet().retainAll(online);
    }

    public static Map<String, String> values(List<Grave> records, Location origin, long now) {
        long latest = 0;
        double best = Double.POSITIVE_INFINITY;
        String position = "", expiry = "";
        int count = 0;
        for (Grave grave : records) {
            var record = grave.getGravesConfig();
            if (grave.isRemove() || record.isDestroyed()) continue;
            count++;
            latest = Math.max(latest, record.getTime());
            Location target = record.getLocation();
            if (target == null || !origin.getWorld().getUID().equals(record.getWorldId())) continue;
            double distance = Math.hypot(Math.hypot(origin.getX() - target.getX(), origin.getZ() - target.getZ()),
                    origin.getY() - target.getY());
            if (distance >= best) continue;
            best = distance;
            position = target.getBlockX() + " " + target.getBlockY() + " " + target.getBlockZ();
            long deadline = grave.getExpiryDeadline();
            expiry = deadline <= 0 ? "" : Long.toString(Math.max(0L, deadline - now) / 1000L);
        }
        return Map.of("count", Integer.toString(count), "nearest", position, "expiry", expiry,
                "distance", Double.isFinite(best) ? Long.toString(Math.round(best)) : "",
                "last_death", latest == 0 ? "" : Long.toString(latest / 1000L));
    }
}
