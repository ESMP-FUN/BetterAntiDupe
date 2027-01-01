package com.esmpfun.antidupe.api.model;

/**
 * State of an item's owner mark. New states may be added later, so keep a {@code default} branch.
 *
 * @since API level 2
 */
public enum MarkState {
    /** No owner mark. */
    NONE,
    /** Signed by this server or network. Trusted. */
    SIGNED,
    /** Marked before signing was turned on. Trusted only if settings allow it. */
    UNSIGNED,
    /** Faked mark with a bad signature. Not trusted. */
    FORGED,
    /** Signed with an unknown key, such as from another server. Not trusted. */
    OTHER_KEY,
    /**
     * Signed with a retired key. Not trusted.
     *
     * @since API level 3
     */
    RETIRED_KEY
}
