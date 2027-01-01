package com.esmpfun.antidupe.api.model;

import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;

/**
 * Summary of what was found on a suspect.
 *
 * @param player       player's UUID
 * @param name         player's last known name
 * @param violations   times flagged
 * @param firstFlagged first flag time, in epoch milliseconds
 * @param lastFlagged  latest flag time, in epoch milliseconds
 * @param totalExcess  extra items across recent flags, per material
 * @since API level 1
 */
public record SuspectInfo(
    UUID player,
    String name,
    int violations,
    long firstFlagged,
    long lastFlagged,
    Map<Material, Integer> totalExcess
) {
    public SuspectInfo {
        totalExcess = Map.copyOf(totalExcess);
    }
}
