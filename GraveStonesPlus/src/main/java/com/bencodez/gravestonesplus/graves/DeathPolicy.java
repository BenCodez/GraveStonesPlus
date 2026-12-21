package com.bencodez.gravestonesplus.graves;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;

/** Resolve only at death, on the player's owner thread. No cached Player references. */
public final class DeathPolicy {
    public enum Action { GRAVE, DROP, KEEP }
    private DeathPolicy() {}

    public static Action action(ConfigurationSection data, String world, String cause) {
        if (data == null) return Action.GRAVE;
        ConfigurationSection local = worldSection(data, world);
        String fallback = data.getString("DeathCauses." + cause, "GRAVE");
        String rule = local == null ? fallback : local.getString("DeathCauses." + cause, fallback);
        try { return Action.valueOf(rule.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException | NullPointerException invalid) { return Action.GRAVE; }
    }

    private static ConfigurationSection worldSection(ConfigurationSection data, String world) {
        if (world == null || world.isEmpty()) return null;
        ConfigurationSection rules = data.getConfigurationSection("WorldRules");
        if (rules == null) return null;
        Object literal = rules.getValues(false).get(world);
        if (literal instanceof ConfigurationSection section) return section;
        // Bukkit can expand dotted YAML keys into nested sections on load.
        if (world.startsWith(".") || world.endsWith(".") || world.contains("..")) return null;
        return rules.getConfigurationSection(world);
    }

    public static int limit(ConfigurationSection data, String world, int fallback, Predicate<String> permitted) {
        if (data == null) return fallback;
        ConfigurationSection local = worldSection(data, world);
        int limit = local == null ? fallback : local.getInt("GraveLimit", fallback);
        if (limit < 1) limit = fallback;
        ConfigurationSection tiers = data.getConfigurationSection("LimitPermissions");
        if (tiers != null) for (String tier : tiers.getKeys(false)) {
            int value = tiers.getInt(tier);
            if (value > limit && tier.matches("[a-z0-9_-]{1,48}") && permitted.test("gravestonesplus.limit." + tier))
                limit = value;
        }
        return limit;
    }

    public static boolean overLimit(ConfigurationSection data, int cap, int count) {
        return data != null && (data.isConfigurationSection("WorldRules") || data.isConfigurationSection("LimitPermissions"))
                && count > cap;
    }

    public static List<String> validate(ConfigurationSection data) {
        List<String> issues = new ArrayList<>();
        if (data == null) return issues;
        if (!List.of("MYSQL", "FLATFILE").contains(data.getString("DataStorage", "FLATFILE").toUpperCase(Locale.ROOT)))
            issues.add("DataStorage");
        if ("MYSQL".equalsIgnoreCase(data.getString("DataStorage")) && !data.isConfigurationSection("Database"))
            issues.add("Database");
        try { GraveDisplayType.valueOf(data.getString("GraveDisplayType", "PLAYER_HEAD").toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) { issues.add("GraveDisplayType"); }
        for (String key : List.of("GraveTimeLimit", "BrokenGraveTimeLimit")) {
            try { GraveTimeLimit.parse(data.getString(key, "")); }
            catch (RuntimeException invalid) { issues.add(key); }
        }
        if (!data.isInt("PercentageDrops") && data.isSet("PercentageDrops")
                || data.getInt("PercentageDrops", 100) < 0 || data.getInt("PercentageDrops", 100) > 100)
            issues.add("PercentageDrops");
        validateRules(data, "", issues);
        ConfigurationSection worlds = data.getConfigurationSection("WorldRules");
        if (worlds != null) {
            worlds.getValues(false).forEach((key, value) -> {
                if (!(value instanceof ConfigurationSection)) issues.add("WorldRules." + key);
            });
            worlds.getValues(true).forEach((key, value) -> {
                if (value instanceof ConfigurationSection section)
                    validateRules(section, "WorldRules." + key + ".", issues);
            });
        }
        ConfigurationSection tiers = data.getConfigurationSection("LimitPermissions");
        if (tiers != null) for (String tier : tiers.getKeys(false))
            if (tiers.getInt(tier) < 1 || !tier.matches("[a-z0-9_-]{1,48}")) issues.add("LimitPermissions." + tier);
        return issues;
    }

    private static void validateRules(ConfigurationSection section, String prefix, List<String> issues) {
        if (section.isSet("GraveLimit") && section.getInt("GraveLimit") < 1) issues.add(prefix + "GraveLimit");
        ConfigurationSection causes = section.getConfigurationSection("DeathCauses");
        if (causes != null) for (String key : causes.getKeys(false)) {
            try {
                DamageCause.valueOf(key);
                Action.valueOf(causes.getString(key, "").trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException invalid) { issues.add(prefix + "DeathCauses." + key); }
        }
    }
}
