package com.esmpfun.antidupe.api.model;

import org.bukkit.Material;

/**
 * Material a player held more of than recorded.
 *
 * @param material item type
 * @param recorded expected amount in the record
 * @param held     amount carried, including inside containers and bundles
 * @since API level 1
 */
public record Discrepancy(Material material, int recorded, int held) {

    /** Extra items held above {@code recorded}, or 0 if none. */
    public int excess() {
        return Math.max(0, held - recorded);
    }
}
