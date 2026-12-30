package com.bencodez.gravestonesplus.commands;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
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
    private static final int LISTED = 10;
    private HeldGraves() { }

    /** Bound to the exact reservation, so an old id can never resolve a later one. */
    public static String id(GraveRestoration.Held held) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((held.identity() + "\n" + held.reservation()).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 5);
        } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    static void execute(GraveStonesPlus plugin, CommandSender sender, String[] args, Consumer<Runnable> dispatch) {
        GraveRestoration restoration = plugin.getGraveRestoration();
        List<GraveRestoration.Held> held = restoration == null ? List.of() : restoration.held();
        if (args.length < 2) { list(sender, held); return; }
        GraveRestoration.Held match = held.stream().filter(entry -> id(entry).equalsIgnoreCase(args[1])).findFirst().orElse(null);
        if (match == null) { sender.sendMessage("No held grave has this id. Use /gsp held to list them."); return; }
        if (args.length < 3) { describe(sender, match); return; }
        boolean paid = args[2].equalsIgnoreCase("paid");
        if (!paid && !args[2].equalsIgnoreCase("release")) { describe(sender, match); return; }
        restoration.resolveHeld(match, paid).whenComplete((saved, failure) -> {
            boolean done = failure == null && Boolean.TRUE.equals(saved);
            if (done) plugin.getLogger().info("Held grave " + match.identity() + (paid ? " marked as paid" : " released")
                    + " by " + sender.getName());
            dispatch.accept(() -> sender.sendMessage(!done
                    ? "The decision was not saved. The grave stays held. Use /gsp held to check it."
                    : paid ? "Marked as paid. The grave moves to the history and cannot be recovered again."
                    : "Released. The grave can be recovered again in a few seconds."));
        });
    }

    private static void list(CommandSender sender, List<GraveRestoration.Held> held) {
        if (held.isEmpty()) {
            sender.sendMessage("No graves are held from before the last restart.");
            return;
        }
        sender.sendMessage("Held graves: " + held.size());
        held.stream().sorted(Comparator.comparingLong((GraveRestoration.Held entry) -> entry.grave().getTime()).reversed())
                .limit(LISTED).forEach(entry -> sender.sendMessage(id(entry) + " | " + summary(entry.grave())));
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
        sender.sendMessage("Not received: /gsp held " + id(held) + " release");
        sender.sendMessage("Received: /gsp held " + id(held) + " paid");
    }
}
