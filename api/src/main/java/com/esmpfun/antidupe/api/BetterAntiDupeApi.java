package com.esmpfun.antidupe.api;

/**
 * Entry point of the BetterAntiDupe API.
 *
 * <p>Methods that work only with IDs, counts or primitives are safe to call from any thread.
 * Methods that take a live Bukkit {@code ItemStack} or {@code Player} state their own thread
 * requirements.
 */
public interface BetterAntiDupeApi {

    /** Raised whenever the API gains methods or events, so callers can check before using them. */
    int API_LEVEL = 3;

    /** The {@link #API_LEVEL} of the BetterAntiDupe that is actually installed. */
    int apiLevel();

    /** The installed BetterAntiDupe version, for example {@code "4.7.0"}. */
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
