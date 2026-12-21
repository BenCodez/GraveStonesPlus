package com.bencodez.gravestonesplus.tests;

import com.bencodez.gravestonesplus.graves.DeathPolicy;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class DeathPolicyTest {
    @Test void existingConfigKeepsBehavior() {
        var data = new YamlConfiguration();
        assertEquals(DeathPolicy.Action.GRAVE, DeathPolicy.action(data, "world", "FALL"));
        assertEquals(7, DeathPolicy.limit(data, "world", 7, ignored -> true));
        assertTrue(DeathPolicy.validate(data).isEmpty());
    }
    @Test void worldOverridesAndHighestAuthorizedTier() {
        var data = new YamlConfiguration();
        data.set("DeathCauses.VOID", "keep");
        data.set("WorldRules.arena.DeathCauses.VOID", "drop");
        data.set("WorldRules.arena.GraveLimit", 12);
        data.set("LimitPermissions.vip", 19);
        data.set("LimitPermissions.staff", 30);
        assertEquals(DeathPolicy.Action.KEEP, DeathPolicy.action(data, "world", "VOID"));
        assertEquals(DeathPolicy.Action.DROP, DeathPolicy.action(data, "arena", "VOID"));
        assertTrue(DeathPolicy.overLimit(data, 10, 12));
        assertFalse(DeathPolicy.overLimit(data, 10, 10));
        assertEquals(12, DeathPolicy.limit(data, "arena", 5, ignored -> false));
        assertEquals(19, DeathPolicy.limit(data, "arena", 5, "gravestonesplus.limit.vip"::equals));
        assertTrue(DeathPolicy.validate(data).isEmpty());
    }
    @Test void dottedWorldNameKeepsItsOwnLimitAndAction() throws Exception {
        var data = new YamlConfiguration();
        data.loadFromString("WorldRules:\n  survival.1:\n    GraveLimit: 14\n    DeathCauses:\n      FALL: KEEP\n");
        assertEquals(14, DeathPolicy.limit(data, "survival.1", 4, ignored -> false));
        assertEquals(DeathPolicy.Action.KEEP, DeathPolicy.action(data, "survival.1", "FALL"));
        assertTrue(DeathPolicy.validate(data).isEmpty());
        data.set("WorldRules.survival.1.GraveLimit", -1);
        assertTrue(DeathPolicy.validate(data).contains("WorldRules.survival.1.GraveLimit"));
        assertEquals(4, DeathPolicy.limit(data, "survival", 4, ignored -> false));
        assertEquals(DeathPolicy.Action.GRAVE, DeathPolicy.action(data, "survival.2", "FALL"));
    }
    @Test void invalidKeysNeverExposeCredentials() {
        var data = new YamlConfiguration();
        data.set("Database.Password", "secret");
        data.set("GraveTimeLimit", "1potato");
        data.set("DeathCauses.VOID", "bad");
        data.set("GraveDisplayType", "invalid");
        data.set("PercentageDrops", 150);
        assertEquals(DeathPolicy.Action.GRAVE, DeathPolicy.action(data, "world", "VOID"));
        assertEquals(java.util.List.of("GraveDisplayType", "GraveTimeLimit", "PercentageDrops", "DeathCauses.VOID"),
                DeathPolicy.validate(data));
    }
}
