package com.esmpfun.antidupe.api.event;

import com.esmpfun.antidupe.api.model.AlertKind;
import com.esmpfun.antidupe.api.model.Severity;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

/**
 * Fired before an alert reaches staff, webhooks, or automatic removal. Cancel it to drop the alert
 * completely, such as when your plugin knows the items are legitimate.
 *
 * <p>Always fires off the main thread and may run concurrently. Hop back to the main thread (or
 * owning region thread on Folia) before touching worlds or inventories.
 *
 * @since API level 1
 */
public final class DupeAlertEvent extends Event implements Cancellable {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID playerId;
    private final String playerName;
    private final Material material;
    private final AlertKind kind;
    private final Severity severity;
    private final int excess;
    private final String details;
    private final boolean afterUncleanShutdown;
    private boolean cancelled;

    public DupeAlertEvent(UUID playerId, String playerName, Material material, AlertKind kind,
                          Severity severity, int excess, String details, boolean afterUncleanShutdown) {
        super(true);
        this.playerId = Objects.requireNonNull(playerId, "playerId");
        this.playerName = Objects.requireNonNull(playerName, "playerName");
        this.material = Objects.requireNonNull(material, "material");
        this.kind = Objects.requireNonNull(kind, "kind");
        this.severity = Objects.requireNonNull(severity, "severity");
        this.excess = excess;
        this.details = Objects.requireNonNull(details, "details");
        this.afterUncleanShutdown = afterUncleanShutdown;
    }

    /** Player the alert is about. */
    public UUID getPlayerId() {
        return playerId;
    }

    /** Player's name when the alert fired. */
    public String getPlayerName() {
        return playerName;
    }

    /** Item involved, or {@code Material.AIR} when not tied to one material. */
    public Material getMaterial() {
        return material;
    }

    /** What triggered the alert. */
    public AlertKind getKind() {
        return kind;
    }

    /** How serious the alert is. */
    public Severity getSeverity() {
        return severity;
    }

    /** How many items automatic removal may take, or 0 if none. */
    public int getExcess() {
        return excess;
    }

    /** Alert message in English, as logged to the console. */
    public String getDetails() {
        return details;
    }

    /** True when the server crashed shortly before, which can trigger this alert on its own. */
    public boolean isAfterUncleanShutdown() {
        return afterUncleanShutdown;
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
