package com.esmpfun.antidupe.api;

/**
 * Entry point of the BetterAntiDupe API.
 *
 * <p>Methods that work only with IDs, counts or primitives are safe to call from any thread.
 * Methods that take a live Bukkit {@code ItemStack} or {@code Player} state their own thread
 * requirements.
 *
 * @since API level 1
 */
public interface BetterAntiDupeApi {

    /** Initial API release (ledger queries/grants/removals, ownership marks, suspects, and events). */
    int API_LEVEL_1 = 1;

    /** Added {@link OwnershipMarks#state(org.bukkit.inventory.ItemStack)}. */
    int API_LEVEL_2 = 2;

    /** Added {@link ItemLedger#inspect(org.bukkit.entity.Player)} and {@code MarkState.RETIRED_KEY}. */
    int API_LEVEL_3 = 3;

    /**
     * Added {@link #supports(int)}, batch/stack/quantity/transfer ledger methods,
     * {@code DupeRemovalEvent#setAmount(int)}, and context getters on {@code DupeBlockedEvent}.
     */
    int API_LEVEL_4 = 4;

    /** Raised whenever the API gains methods or events, so callers can check before using them. */
    int API_LEVEL = API_LEVEL_4;

    /** The {@link #API_LEVEL} of the BetterAntiDupe that is actually installed. */
    int apiLevel();

    /**
     * True when the installed BetterAntiDupe implements at least the given API level. Missing on
     * installs below level 4, where calling it throws {@link NoSuchMethodError}; compare
     * {@link #apiLevel()} when those must work too.
     *
     * @since API level 4
     */
    default boolean supports(int level) {
        return apiLevel() >= level;
    }

    /** The installed BetterAntiDupe version, for example {@code "4.11.0"}. */
    String pluginVersion();

    /** False when item tracking could not start; the duping-machine protections still run. */
    boolean isTracking();

    /** Recording and querying what players earned. */
    ItemLedger ledger();

    /** Reading and removing the owner mark on items. */
    OwnershipMarks ownership();

    /** How suspicious players currently look. */
    Suspects suspects();
}
