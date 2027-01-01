package com.esmpfun.antidupe.api.model;

import java.util.List;
import java.util.UUID;
import org.jspecify.annotations.Nullable;

/**
 * Result of a balance check.
 *
 * @param player     checked player's UUID
 * @param timestamp  when the check ran, in epoch milliseconds
 * @param skipped    true when the check did not run (see {@code skipReason})
 * @param skipReason why it was skipped, in English, or null if it ran
 * @param extra      materials held above the recorded amount
 * @since API level 1
 */
public record CheckResult(
    UUID player,
    long timestamp,
    boolean skipped,
    @Nullable String skipReason,
    List<Discrepancy> extra
) {
    public CheckResult {
        extra = List.copyOf(extra);
    }

    /** True when the check ran and found unexplained extra items. */
    public boolean foundExtra() {
        return !skipped && !extra.isEmpty();
    }
}
