package com.bencodez.gravestonesplus.tests.graves;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.bencodez.advancedcore.api.item.ItemBuilder;
import java.lang.reflect.InvocationTargetException;
import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Skull;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

/** A head without its texture is acceptable. A failed profile request must never reach the grave itself. */
class GraveProfilesTest {
    private static final IllegalStateException LIMITED = new IllegalStateException("synthetic status 429");
    private final UUID owner = UUID.randomUUID();
    private final OfflinePlayer profile = mock(OfflinePlayer.class);

    private static Object call(String name, Class<?>[] types, Object... arguments) throws Exception {
        var method = Class.forName("com.bencodez.gravestonesplus.graves.GraveProfiles").getDeclaredMethod(name, types);
        method.setAccessible(true);
        try { return method.invoke(null, arguments); }
        catch (InvocationTargetException failure) { throw new AssertionError(name + " propagated", failure.getCause()); }
    }
    private Object byOwner(String name) throws Exception { return call(name, new Class<?>[] {UUID.class}, owner); }
    private static void decorate(Skull skull, OfflinePlayer profile) throws Exception {
        call("decorate", new Class<?>[] {Skull.class, OfflinePlayer.class}, skull, profile);
    }

    @Test void failedLookupLeavesTheMarkerUndecorated() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(() -> Bukkit.getOfflinePlayer(owner)).thenThrow(LIMITED);
            assertNull(byOwner("lookup"));
            var skull = mock(Skull.class);
            decorate(skull, null);
            verifyNoInteractions(skull);
        }
    }
    @Test void failureWhileDecoratingKeepsTheMarker() throws Exception {
        var skull = mock(Skull.class);
        doThrow(LIMITED).when(skull).setOwningPlayer(profile);
        decorate(skull, profile);
        verify(skull).setOwningPlayer(profile);
        verifyNoMoreInteractions(skull);
    }
    @Test void failedLookupUsesAPlainHeadForTheIcon() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class); var builders = mockConstruction(ItemBuilder.class)) {
            bukkit.when(() -> Bukkit.getOfflinePlayer(owner)).thenThrow(LIMITED);
            Object icon = byOwner("icon");
            assertEquals(1, builders.constructed().size());
            assertSame(builders.constructed().getFirst(), icon);
            verify(builders.constructed().getFirst(), never()).setSkullOwner(any(OfflinePlayer.class));
        }
    }
    @Test void failureWhileTexturingUsesANewPlainHead() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class);
                var builders = mockConstruction(ItemBuilder.class, (builder, context) -> {
                    assertEquals(Material.PLAYER_HEAD, context.arguments().getFirst());
                    when(builder.setSkullOwner(any(OfflinePlayer.class))).thenThrow(LIMITED);
                })) {
            bukkit.when(() -> Bukkit.getOfflinePlayer(owner)).thenReturn(profile);
            Object icon = byOwner("icon");
            assertEquals(2, builders.constructed().size());
            assertSame(builders.constructed().getLast(), icon);
        }
    }
    @Test void failureWhileBuildingTheItemStillShowsAHead() throws Exception {
        try (var bukkit = mockStatic(Bukkit.class);
                var builders = mockConstruction(ItemBuilder.class, (builder, context) -> {
                    when(builder.setSkullOwner(any(OfflinePlayer.class))).thenReturn(builder);
                    when(builder.toItemStack()).thenThrow(LIMITED);
                });
                var stacks = mockConstruction(ItemStack.class, (stack, context) ->
                    assertEquals(Material.PLAYER_HEAD, context.arguments().getFirst()))) {
            bukkit.when(() -> Bukkit.getOfflinePlayer(owner)).thenReturn(profile);
            assertSame(byOwner("display"), stacks.constructed().getFirst());
        }
    }
}
