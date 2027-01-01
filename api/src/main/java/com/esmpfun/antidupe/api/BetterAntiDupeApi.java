package com.esmpfun.antidupe.api;

/**
 * Main entry point for the BetterAntiDupe API.
 *
 * <p>Calls that only take IDs, counts, or materials work from any thread. Calls that take a live
 * {@code ItemStack} or {@code Player} state their own thread rule.
 *
 * @since API level 1
 */
public interface BetterAntiDupeApi {

    /** First API level: ledger grants, removals, and queries, owner marks, suspects, and events. */
    int API_LEVEL_1 = 1;

    /** Adds {@link OwnershipMarks#state(org.bukkit.inventory.ItemStack)}. */
    int API_LEVEL_2 = 2;

    /** Adds {@link ItemLedger#inspect(org.bukkit.entity.Player)} and {@link com.esmpfun.antidupe.api.model.MarkState#RETIRED_KEY}. */
    int API_LEVEL_3 = 3;

    /**
     * Adds {@link #supports(int)}, stack, batch, quantity, and transfer ledger methods,
     * {@link com.esmpfun.antidupe.api.event.DupeRemovalEvent#setAmount(int)}, and extra getters on
     * {@link com.esmpfun.antidupe.api.event.DupeBlockedEvent}.
     */
    int API_LEVEL_4 = 4;

    /** Current API level. Goes up whenever the API adds new methods, events, or enum values. */
    int API_LEVEL = API_LEVEL_4;

    /** The {@link #API_LEVEL} this server has installed. */
    int apiLevel();

    /**
     * True when this server runs at least {@code level}. Installs below level 4 lack this method
     * and throw {@link NoSuchMethodError}, so check {@link #apiLevel()} if you support them.
     *
     * @since API level 4
     */
    default boolean supports(int level) {
        return apiLevel() >= level;
    }

    /** Running BetterAntiDupe version, such as {@code "5.0.1"}. */
    String pluginVersion();

    /** False when item tracking could not start. Dupe-machine protections still run. */
    boolean isTracking();

    /** Records and queries what players earned. */
    ItemLedger ledger();

    /** Reads and clears owner marks on items. */
    OwnershipMarks ownership();

    /** Checks how suspicious players look. */
    Suspects suspects();
}
