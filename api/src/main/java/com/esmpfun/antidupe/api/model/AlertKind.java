package com.esmpfun.antidupe.api.model;

/**
 * Reason an alert fired. New kinds may be added later, so keep a {@code default} branch.
 *
 * @since API level 1
 */
public enum AlertKind {
    /** Carrying more than the record explains. */
    CARRYING_EXTRA,
    /** Same dropped item was picked up twice. */
    SAME_ITEM_TWICE,
    /** Picked up more than the nearby source could produce. */
    PICKUP_BEYOND_SOURCE,
    /** Stored extra items away to clear them from the record. */
    STORED_AWAY_EXTRA,
    /** More of a player's items left storage than went in. */
    STORAGE_SHORTFALL,
    /** Left Creative mode carrying more than recorded. */
    LEFT_CREATIVE,
    /** Gained items faster than the rate limit allows. */
    RATE_LIMIT,
    /** Carrying an item marked as someone else's. */
    FOREIGN_ITEM,
    /** Ledger tamper check failed. */
    RECORD_TAMPERED,
    /** Acted in the world while hiding an open server menu. */
    HIDDEN_MENU,
    /** Blocked placement would have copied a container and its contents. */
    REVERTED_PLACEMENT,
    /** Holding an item with a faked owner mark. */
    FORGED_MARK,
    /** Sent actions after leaving the server. */
    DISCONNECT_ACTION
}
