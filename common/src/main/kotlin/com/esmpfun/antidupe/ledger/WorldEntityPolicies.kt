package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID

/**
 * Pure, Bukkit-mock-free policy helpers for non-GUI world/entity interactions (`S07-18`).
 */
internal object WorldEntityPolicies {

    /**
     * Determines whether a `PlayerArmorStandManipulateEvent` can actually change either the
     * player's held item or the armor stand's equipped slot. Paper fires this event before
     * checking the "held stack > 1 onto an occupied slot" no-op branch.
     */
    object ArmorStandSwapPolicy {
        fun canSwap(
            heldIsAir: Boolean,
            heldAmount: Int,
            slotIsAir: Boolean,
            isCreative: Boolean = false
        ): Boolean {
            if (heldIsAir && slotIsAir) return false
            if (!isCreative && heldAmount > 1 && !slotIsAir) return false
            return true
        }
    }

    /** Tracks remaining retag budget per material across nested or multi-slot retagging. */
    class RetagBudget(initial: Map<Material, Int>) {
        private val remaining = HashMap(initial)

        fun remainingFor(material: Material): Int = remaining[material] ?: 0

        fun totalRemaining(): Int = remaining.values.sumOf { it.coerceAtLeast(0) }

        fun tryConsume(material: Material, amount: Int): Boolean {
            if (amount <= 0) return false
            val avail = remaining[material] ?: 0
            if (amount > avail) return false
            remaining[material] = avail - amount
            return true
        }

        fun snapshot(): Map<Material, Int> = remaining.toMap()
    }

    /** Tracks whether a pending side-diff window can coalesce a follow-up same-tick interaction. */
    object CoalescedSideWindow {
        fun canCoalesce(
            existingLabel: String,
            existingWorld: String?,
            existingX: Int,
            existingY: Int,
            existingZ: Int,
            existingIsEntity: Boolean,
            existingTrackStock: Boolean,
            newLabel: String,
            newWorld: String?,
            newX: Int,
            newY: Int,
            newZ: Int,
            newIsEntity: Boolean,
            newTrackStock: Boolean
        ): Boolean =
            existingLabel == newLabel &&
                existingWorld == newWorld &&
                existingX == newX &&
                existingY == newY &&
                existingZ == newZ &&
                existingIsEntity == newIsEntity &&
                existingTrackStock == newTrackStock

        /** Merges a follow-up interaction's ceiling without doubling items from the same source. */
        fun mergeCeilings(existing: Map<Material, Int>, incoming: Map<Material, Int>): Map<Material, Int> {
            val out = HashMap(existing)
            for ((mat, cap) in incoming) {
                out[mat] = maxOf(out[mat] ?: 0, cap)
            }
            return out
        }
    }

    /** Decides whether a frame break or damage should draw down stock, authorize drops, or skip. */
    object FrameDropPolicy {
        enum class Outcome { IGNORE, DRAW_DOWN_ONLY, AUTHORIZE_DROP }

        fun decide(
            isFixed: Boolean,
            hasItemOrCached: Boolean,
            isCreativeBreaker: Boolean
        ): Outcome {
            if (isFixed || !hasItemOrCached) return Outcome.IGNORE
            return if (isCreativeBreaker) Outcome.DRAW_DOWN_ONLY else Outcome.AUTHORIZE_DROP
        }
    }

    /** Checks whether a decorated pot click could accept another item. */
    object PotAndLecternPolicy {
        fun potAcceptedItem(
            potBefore: Int,
            potAfter: Int,
            hopperBelow: Boolean,
            maxStackSize: Int
        ): Boolean = potAfter > potBefore || (hopperBelow && potBefore < maxStackSize.coerceAtLeast(1))

        fun lecternBookAccepted(placedTypeMatches: Boolean): Boolean = placedTypeMatches
    }

    /** Builds a canonical coordinate key for location-based coalescing. */
    fun blockKey(worldName: String?, x: Int, y: Int, z: Int): String =
        "${worldName ?: "?"}:$x,$y,$z"

    /** Pure decision helper for whether a side diff should append a debit in the given mode. */
    fun shouldRecordLedgerInMode(isCreative: Boolean, creativePolicy: SideDiffCoordinator.CreativePolicy): Boolean =
        !isCreative || creativePolicy == SideDiffCoordinator.CreativePolicy.RECORD_LIKE_SURVIVAL

    /** Computes net owner delta across a window for stock-out updates. */
    fun computeStockOutDelta(
        before: Map<Pair<UUID, Material>, Int>,
        after: Map<Pair<UUID, Material>, Int>,
        adjust: Map<Pair<UUID, Material>, Int>
    ): Map<Pair<UUID, Material>, Int> {
        val out = HashMap<Pair<UUID, Material>, Int>()
        for (key in before.keys + after.keys + adjust.keys) {
            val d = (after[key] ?: 0) - (before[key] ?: 0) - (adjust[key] ?: 0)
            if (d < 0) out[key] = -d
        }
        return out
    }
}
