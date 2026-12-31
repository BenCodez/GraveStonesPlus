package com.bencodez.gravestonesplus.commands;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.GraveClaimLedger;
import com.bencodez.gravestonesplus.graves.GraveRestoration;
import com.bencodez.gravestonesplus.storage.GravesConfig;

/**
 * Administrator decisions about graves whose recovery was interrupted by a stop or crash.
 * The plugin cannot know whether such a payout reached the player, so it never decides alone.
 */
public final class HeldGraves {
    public static final String PERMISSION = "GraveStonesPlus.ResolveHeld";
    private static final int PAGE_SIZE = 10;
    private HeldGraves() { }

    static void execute(GraveStonesPlus plugin, CommandSender sender, String[] args, Consumer<Runnable> dispatch) {
        GraveRestoration restoration = plugin.getGraveRestoration();
        List<GraveRestoration.Held> held = restoration == null ? List.of() : restoration.held();
        if (args.length < 2) { list(sender, held, "1"); return; }
        // Ids are hexadecimal, so this word is never an id.
        if (args[1].equalsIgnoreCase("page")) { list(sender, held, args.length < 3 ? "1" : args[2]); return; }
        GraveRestoration.Held match = held.stream().filter(entry -> entry.id().equalsIgnoreCase(args[1])).findFirst().orElse(null);
        if (match == null) { sender.sendMessage("No held grave has this id. Use /gsp held to list them."); return; }
        if (args.length < 3) { describe(sender, match); return; }
        boolean paid = args[2].equalsIgnoreCase("paid");
        if (!paid && !args[2].equalsIgnoreCase("release")) { describe(sender, match); return; }
        restoration.resolveHeld(match, paid).whenComplete((saved, failure) -> {
            boolean done = failure == null && Boolean.TRUE.equals(saved);
            if (done) plugin.getLogger().info("Held grave " + match.id() + (paid ? " marked as paid" : " released"));
            dispatch.accept(() -> sender.sendMessage(!done
                    ? "The decision was not saved. The grave stays held. Use /gsp held to check it."
                    : paid ? "Marked as paid. The grave moves to the history and cannot be recovered again."
                    : "Released. The grave can be recovered again in a few seconds."));
        });
    }

    private static void list(CommandSender sender, List<GraveRestoration.Held> held, String requested) {
        if (held.isEmpty()) {
            sender.sendMessage("No graves are held from before the last restart.");
            return;
        }
        int pages = (held.size() - 1) / PAGE_SIZE + 1, page;
        try { page = Integer.parseInt(requested); } catch (NumberFormatException invalid) { page = 0; }
        if (page < 1 || page > pages) {
            sender.sendMessage("Choose a page from 1 to " + pages + ".");
            return;
        }
        sender.sendMessage("Held graves: " + held.size() + " | Page " + page + "/" + pages);
        held.stream().sorted(Comparator.comparingLong((GraveRestoration.Held entry) -> entry.grave().getTime()).reversed()
                        .thenComparing(GraveRestoration.Held::id))
                .skip((page - 1L) * PAGE_SIZE).limit(PAGE_SIZE)
                .forEach(entry -> sender.sendMessage(entry.id() + " | " + summary(entry.grave())));
        if (page < pages) sender.sendMessage("Older graves: /gsp held page " + (page + 1));
        sender.sendMessage("Use /gsp held <id> to see the contents and decide.");
    }

    private static String summary(GravesConfig grave) {
        Location point = grave.getLocation();
        String world = point.getWorld() == null ? grave.getWorldId().toString() : point.getWorld().getName();
        return grave.getPlayerName() + " | " + world + " (" + point.getBlockX() + "," + point.getBlockY() + ","
                + point.getBlockZ() + ") | " + Instant.ofEpochMilli(grave.getTime());
    }

    private static void describe(CommandSender sender, GraveRestoration.Held held) {
        GravesConfig grave = held.grave();
        sender.sendMessage(summary(grave));
        sender.sendMessage("Recovery started by " + GraveClaimLedger.recipient(held.reservation()) + " | XP " + grave.getExp());
        StringBuilder items = new StringBuilder();
        grave.getItems().values().stream().filter(java.util.Objects::nonNull).forEach(item ->
                items.append(items.isEmpty() ? "" : ", ").append(item.getAmount()).append(' ').append(item.getType()));
        sender.sendMessage("Items: " + (items.isEmpty() ? "none" : items));
        sender.sendMessage("Check first whether the player already received these items or XP.");
        sender.sendMessage("Not received: /gsp held " + held.id() + " release");
        sender.sendMessage("Received: /gsp held " + held.id() + " paid");
    }
}
