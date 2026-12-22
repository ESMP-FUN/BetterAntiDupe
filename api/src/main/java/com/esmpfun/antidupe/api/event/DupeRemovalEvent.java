package com.esmpfun.antidupe.api.event;

import com.esmpfun.antidupe.api.model.Severity;
import java.util.Objects;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired just before automatic removal takes duped items from a player (only when
 * {@code auto_delete_dupes} is on and {@code shadow_mode} is off). Cancel it to leave the items where they are, or lower the
 * quantity with {@link #setAmount(int)}.
 *
 * <p>Fired on the player's own thread (the main thread outside Folia).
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

    public Player getPlayer() {
        return player;
    }

    public Material getMaterial() {
        return material;
    }

    /** The original maximum amount BetterAntiDupe planned to remove before listeners ran.
     *
     * @since API level 4
     */
    public int getOriginalAmount() {
        return originalAmount;
    }

    /** The most it will take; fewer when the player no longer holds that many marked items. */
    public int getAmount() {
        return amount;
    }

    /**
     * Adjusts how many items will be removed, clamped to {@code 0..getOriginalAmount()}.
     * Setting {@code 0} leaves all items untouched.
     *
     * @since API level 4
     */
    public void setAmount(int amount) {
        this.amount = Math.max(0, Math.min(originalAmount, amount));
    }

    /** Severity of the alert that led to the removal. */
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
