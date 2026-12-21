package com.bencodez.gravestonesplus.graves;

import java.util.UUID;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.Skull;
import org.bukkit.inventory.ItemStack;
import com.bencodez.advancedcore.api.item.ItemBuilder;

/** Profile decoration is optional. World mutations and storage errors still propagate. */
final class GraveProfiles {
    private GraveProfiles() { }

    static OfflinePlayer lookup(UUID id) {
        try { return Bukkit.getOfflinePlayer(id); }
        catch (RuntimeException unavailable) { return null; }
    }

    static void decorate(Skull skull, OfflinePlayer profile) {
        if (profile == null) return;
        try { skull.setOwningPlayer(profile); }
        catch (RuntimeException unavailable) { /* Keep the untextured marker. */ }
    }

    static ItemBuilder icon(UUID id) {
        OfflinePlayer profile = lookup(id);
        if (profile != null) {
            try { return new ItemBuilder(Material.PLAYER_HEAD).setSkullOwner(profile); }
            catch (RuntimeException unavailable) { /* Use a plain head. */ }
        }
        return new ItemBuilder(Material.PLAYER_HEAD);
    }

    static ItemStack display(UUID id) {
        try { return icon(id).toItemStack(); }
        catch (RuntimeException unavailable) { return new ItemStack(Material.PLAYER_HEAD); }
    }
}
