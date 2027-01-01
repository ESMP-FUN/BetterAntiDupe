package com.esmpfun.antidupe.api;

import com.esmpfun.antidupe.api.model.SuspectInfo;
import java.util.Optional;
import java.util.UUID;

/**
 * Read-only view of player suspicion.
 *
 * @since API level 1
 */
public interface Suspects {

    /** Suspicion score from 0 (none) to 100 (certain), which fades over time. */
    double suspicion(UUID player);

    /** True when the player is on the {@code /adp ledger suspects} list. */
    boolean isSuspect(UUID player);

    /** Details recorded for a suspect, or empty if they are not listed. */
    Optional<SuspectInfo> info(UUID player);
}
