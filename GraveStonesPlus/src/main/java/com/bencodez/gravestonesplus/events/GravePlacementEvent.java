package com.bencodez.gravestonesplus.events;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;

/**
 * Synchronous death-placement policy check before any drops, XP, older graves
 * or respawn entitlements change. Runs on the dying player's owner. Cancellation
 * declines the grave and leaves normal death processing to the server.
 */
public final class GravePlacementEvent extends PlayerEvent implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();
    private final Location target;
    private boolean cancelled;

    public GravePlacementEvent(Player player, Location target) {
        super(player);
        this.target = target.clone();
    }

    /** The proposed marker location. Listeners cannot redirect placement. */
    public Location getTarget() { return target.clone(); }
    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean value) { cancelled = value; }
    @Override public HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
