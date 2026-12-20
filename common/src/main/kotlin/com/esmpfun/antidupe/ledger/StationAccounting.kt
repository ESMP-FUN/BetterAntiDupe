package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Counting rules for crafting grids, stations and lecterns, kept free of server types so they can be tested. */
internal object StationAccounting {

    /**
     * A result thrown directly on the ground never enters the inventory. Only marked drops
     * have an independent DROP debit to offset. An unmarked result earns its credit at pickup.
     * Keep pickup adjustments separate so an intervening pickup cannot look like a trade.
     */
    fun dropAdjustment(dropped: MarkCounts): MarkCounts =
        MarkCounts(own = -dropped.own, foreign = -dropped.foreign)

    /** A foreign result thrown from the preview can offset a debit, but cannot be retagged. */
    fun settle(pre: MarkCounts, post: MarkCounts, adjustment: MarkCounts): SideMovement {
        val move = SideAccounting.settle(pre, post, adjustment)
        return move.copy(retag = minOf(move.retag, post.foreign + post.unmarked))
    }

    /** A craft uses one item from each occupied slot, so a tracked material in three slots costs three per craft. */
    fun ingredientDebits(matrix: List<Material?>, isTracked: (Material) -> Boolean, crafts: Int): Map<Material, Int> {
        if (crafts <= 0) return emptyMap()
        val perMaterial = HashMap<Material, Int>()
        for (type in matrix) {
            if (type == null || type == Material.AIR || !isTracked(type)) continue
            perMaterial.merge(type, crafts, Int::plus)
        }
        return perMaterial
    }

    /** Whether a right click really put a book on the lectern, judged from before and after. */
    fun lecternBookPlaced(hadBook: Boolean, hasBook: Boolean, heldBefore: Int, heldAfter: Int): Boolean =
        !hadBook && hasBook && heldAfter < heldBefore
}

/**
 * A furnace take is written as a station output, but the same click also moves the player's side
 * of the open furnace, which the container diff would count a second time as a take.
 */
internal class StationCredits {
    private val credits = ConcurrentHashMap<UUID, ConcurrentHashMap<Material, Int>>()

    fun add(player: UUID, material: Material, amount: Int) {
        if (amount <= 0) return
        credits.computeIfAbsent(player) { ConcurrentHashMap() }.merge(material, amount, Int::plus)
    }

    /** Hands back and forgets everything credited to [player] since the last call. */
    fun consume(player: UUID): Map<Material, Int> = credits.remove(player) ?: emptyMap()
}
