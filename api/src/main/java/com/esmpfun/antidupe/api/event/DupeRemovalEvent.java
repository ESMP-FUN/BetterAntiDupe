package com.esmpfun.antidupe.api.event;

import com.esmpfun.antidupe.api.model.Severity;
import java.util.Objects;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired before automatic removal takes extra items from a player (when {@code auto_delete_dupes} is
 * on and {@code shadow_mode} is off). Cancel it to leave them alone, or lower the count with
 * {@link #setAmount(int)}.
 *
 * <p>Fires on the player's owning thread (main thread outside Folia).
 *
 * @since API level 1
 */
public final class DupeRemovalEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final Material material;
    private final int originalAmount;
    private int amount;
    private final Severity severity;
    private boolean cancelled;

    public DupeRemovalEvent(Player player, Material material, int amount, Severity severity) {
        this.player = Objects.requireNonNull(player, "player");
        this.material = Objects.requireNonNull(material, "material");
        this.originalAmount = Math.max(0, amount);
        this.amount = this.originalAmount;
        this.severity = Objects.requireNonNull(severity, "severity");
    }

    /** Player items will be taken from. */
    public Player getPlayer() {
        return player;
    }

    /** Material being removed. */
    public Material getMaterial() {
        return material;
    }

    /**
     * Starting amount before any listener lowered it.
     *
     * @since API level 4
     */
    public int getOriginalAmount() {
        return originalAmount;
    }

    /** Most items it will take, or fewer if the player holds less. */
    public int getAmount() {
        return amount;
    }

    /**
     * Lowers how many items it will take, kept between {@code 0} and {@link #getOriginalAmount()}.
     * Use {@code 0} to take nothing.
     *
     * @since API level 4
     */
    public void setAmount(int amount) {
        this.amount = Math.max(0, Math.min(originalAmount, amount));
    }

    /** Severity of the alert behind this removal. */
    public Severity getSeverity() {
        return severity;
    }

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
