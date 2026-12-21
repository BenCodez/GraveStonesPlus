package com.bencodez.gravestonesplus.graves;

import java.util.*;
import java.util.function.IntSupplier;
import java.util.function.Consumer;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.entity.Player;

/** Existing per-stack chance and slot placement, with explicit recipient-location overflow. */
public final class GravePayout {
    private GravePayout() { }
    public static Map<Integer, ItemStack> select(Map<Integer, ItemStack> stored, int chance, IntSupplier random) {
        Map<Integer, ItemStack> result = new TreeMap<>();
        for (var entry : stored.entrySet()) if (entry.getValue() != null && !entry.getValue().getType().isAir()
                && (chance == 100 || random.getAsInt() < chance)) result.put(entry.getKey(), entry.getValue().clone());
        return result;
    }
    private static int slot(int key) {
        return switch (key) { case -1 -> 39; case -2 -> 38; case -3 -> 37; case -4 -> 36; case -5 -> 40; default -> key; };
    }

    /** Conservative whole-grave preflight. Do not rely on merges into partial stacks. */
    public static boolean hasRoom(PlayerInventory inventory, Map<Integer, ItemStack> items) {
        boolean[] free = new boolean[41];
        for (int i = 0; i < free.length; i++) {
            ItemStack current = inventory.getItem(i);
            free[i] = current == null || current.getType().isAir();
        }
        int displaced = 0;
        for (Map.Entry<Integer, ItemStack> entry : items.entrySet()) {
            ItemStack stack = entry.getValue();
            if (stack == null || stack.getType().isAir()) continue;
            int max = Math.min(stack.getMaxStackSize(), inventory.getMaxStackSize());
            if (max < 1 || stack.getAmount() > max) return false;
            int preferred = slot(entry.getKey());
            if (preferred >= 0 && preferred < free.length && free[preferred]) free[preferred] = false;
            else {
                displaced++;
            }
        }
        for (int i = 0; i < 36 && displaced > 0; i++) if (free[i]) displaced--;
        return displaced == 0;
    }

    /** Called exclusively on recipient entity owner; succeeds after every selected value is delivered. */
    public static boolean deliver(Player player, Map<Integer, ItemStack> items, int experience) {
        return deliver(player, items, experience, overflow -> player.getWorld().dropItem(player.getLocation(), overflow));
    }
    public static boolean deliver(Player player, Map<Integer, ItemStack> items, int experience, Consumer<ItemStack> overflowSink) {
        PlayerInventory inventory = player.getInventory();
        boolean displaced = false;
        List<ItemStack> displacedItems = new ArrayList<>();
        for (var entry : items.entrySet()) {
            int slot = slot(entry.getKey());
            ItemStack item = entry.getValue();
            if (slot >= 0 && slot <= 40 && (inventory.getItem(slot) == null || inventory.getItem(slot).getType().isAir())) inventory.setItem(slot, item);
            else {
                displaced = true;
                displacedItems.add(item);
            }
        }
        for (ItemStack displacedItem : displacedItems) {
            for (ItemStack overflow : inventory.addItem(displacedItem).values()) overflowSink.accept(overflow);
        }
        player.giveExp(experience);
        return displaced;
    }
}
