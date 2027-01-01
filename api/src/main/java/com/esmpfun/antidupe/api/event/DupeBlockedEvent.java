package com.esmpfun.antidupe.api.event;

import com.esmpfun.antidupe.api.model.Protection;
import java.util.Objects;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jspecify.annotations.Nullable;

/**
 * Fired before a protection stops an action. Cancel it to let that one action through.
 *
 * <p>Fires on the main thread outside Folia. On Folia, machine guards and
 * {@code REVERTED_PLACEMENT} fire on {@link #getLocation()}'s thread, while {@code HIDDEN_MENU},
 * {@code DISCONNECT}, and {@code CONTAINER_DESYNC} fire on {@link #getPlayer()}'s thread. For
 * {@code CONTAINER_DESYNC}, check {@code Bukkit.isOwnedByCurrentRegion(Location)} before reading
 * blocks at {@link #getLocation()}.
 *
 * @since API level 1
 */
public final class DupeBlockedEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Protection protection;
    private final @Nullable Player player;
    private final Location location;
    private final @Nullable Material material;
    private final @Nullable String detail;
    private boolean cancelled;

    /**
     * @since API level 1
     */
    public DupeBlockedEvent(Protection protection, @Nullable Player player, Location location) {
        this(protection, player, location, null, null);
    }

    /**
     * @since API level 4
     */
    public DupeBlockedEvent(
        Protection protection,
        @Nullable Player player,
        Location location,
        @Nullable Material material,
        @Nullable String detail
    ) {
        this.protection = Objects.requireNonNull(protection, "protection");
        this.player = player;
        this.location = Objects.requireNonNull(location, "location").clone();
        this.material = material;
        this.detail = detail;
    }

    /** Protection that caught the action. */
    public Protection getProtection() {
        return protection;
    }

    /** Player involved, or null when no player is directly tied to the action. */
    public @Nullable Player getPlayer() {
        return player;
    }

    /** Copy of where it happened, so changing it does nothing. */
    public Location getLocation() {
        return location.clone();
    }

    /**
     * Block or item involved, or null if none.
     *
     * @since API level 4
     */
    public @Nullable Material getMaterial() {
        return material;
    }

    /**
     * Short extra detail, such as a menu type or action, or null.
     *
     * @since API level 4
     */
    public @Nullable String getDetail() {
        return detail;
    }

    /** True to let this one action through. */
    @Override
    public boolean isCancelled() {
        return cancelled;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancelled = cancel;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
