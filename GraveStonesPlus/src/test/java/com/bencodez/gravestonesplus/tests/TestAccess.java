package com.bencodez.gravestonesplus.tests;

import com.bencodez.gravestonesplus.graves.*;
import com.bencodez.gravestonesplus.storage.*;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.simpleapi.time.ParsedDuration;
import java.lang.reflect.InvocationTargetException;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Test-only access to internal fixtures. Propagate original failures to assertion sites. */
public final class TestAccess {
    private TestAccess() { }

    private static Object invoke(String type, Object receiver, String method, Class<?>[] signature, Object... args) {
        try {
            Class<?> owner = Class.forName("com.bencodez.gravestonesplus." + type);
            var target = owner.getDeclaredMethod(method, signature);
            target.setAccessible(true);
            return target.invoke(receiver, args);
        } catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof RuntimeException cause) throw cause;
            if (failure.getCause() instanceof Error cause) throw cause;
            throw new AssertionError(failure.getCause());
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }
    public static boolean debit(Class<?> api, Object provider, org.bukkit.entity.Player player, int price) {
        return (boolean) invoke("pluginhandles.RecoveryFee", null, "debit",
                new Class<?>[]{Class.class, Object.class, org.bukkit.entity.Player.class, int.class}, api, provider, player, price);
    }
    public static String merge(String source, List<Map<String, Object>> active, List<Map<String, Object>> broken) {
        return (String) invoke("storage.StartupGraveDocument", null, "merge",
                new Class<?>[]{String.class, List.class, List.class}, source, active, broken);
    }
    public static ParsedDuration parse(String raw) {
        return (ParsedDuration) invoke("graves.GraveTimeLimit", null, "parse", new Class<?>[]{String.class}, raw);
    }
    public static org.bukkit.NamespacedKey positionKey(GraveStonesPlus plugin, org.bukkit.block.Block block) {
        return (org.bukkit.NamespacedKey) invoke("graves.GraveMarkerCleanup", null, "positionKey",
                new Class<?>[]{GraveStonesPlus.class, org.bukkit.block.Block.class}, plugin, block);
    }
    public static void tag(Grave grave, com.bencodez.advancedcore.api.hologram.Hologram hologram, int attempt) {
        invoke("graves.Grave", grave, "tagHologram",
                new Class<?>[]{com.bencodez.advancedcore.api.hologram.Hologram.class, int.class}, hologram, attempt);
    }
    public static void limit(Grave grave, String operation) {
        invoke("graves.Grave", grave, operation, new Class<?>[0]);
    }
    public static TrustedGraveAccessStore access(DurableFeatureState state, LongSupplier clock, GraveStonesPlus plugin) {
        try {
            var ctor = TrustedGraveAccessStore.class.getDeclaredConstructor(DurableFeatureState.class,
                    LongSupplier.class, GraveStonesPlus.class);
            ctor.setAccessible(true);
            return ctor.newInstance(state, clock, plugin);
        } catch (ReflectiveOperationException failure) { throw new AssertionError(failure); }
    }
    public static String encoded(GravesConfig record) {
        return (String) invoke("storage.GravesConfig", record, "encodedItemsForStorage", new Class<?>[0]);
    }
    public static Object prepared(GravesConfig record) {
        return invoke("storage.GravesConfig", record, "preparedRecordForStorage", new Class<?>[0]);
    }
    public static void write(GravesMySQLTable table, String method, GravesConfig record, boolean broken) {
        invoke("storage.GravesMySQLTable", table, method, new Class<?>[]{GravesConfig.class, boolean.class}, record, broken);
    }
    public static java.util.List<?> withheld(Object backend) {
        return (java.util.List<?>) invoke("storage.FlatFileGraveStorageBackend", backend, "withheldMarkers", new Class<?>[0]);
    }
    public static void deferred(Object source, boolean broken) {
        invoke(source instanceof GravesMySQLTable ? "storage.GravesMySQLTable" : "storage.MySQLGraveStorageBackend",
                source, "loadDeferred", new Class<?>[]{boolean.class}, broken);
    }
}
