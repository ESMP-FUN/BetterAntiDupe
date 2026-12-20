package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Counting rules for crafting grids, stations and lecterns, kept free of server types so they can be tested. */
internal object StationAccounting {

    /**
     * An item thrown on the ground, from the inventory or straight out of an open container or
     * station, only has a DROP debit to offset when it is marked. An unmarked one earns its
     * credit at pickup, so it is left out here.
     */
    fun dropAdjustment(dropped: MarkCounts): MarkCounts =
        MarkCounts(own = -dropped.own, foreign = -dropped.foreign)

    fun settle(pre: MarkCounts, post: MarkCounts, adjustment: MarkCounts): SideMovement =
        SideAccounting.settle(pre, post, adjustment)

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
    class Credit(val material: Material, val amount: Int)

    private val credits = ConcurrentHashMap<UUID, MutableList<Credit>>()

    fun add(player: UUID, material: Material, amount: Int): Credit? {
        if (amount <= 0) return null
        val credit = Credit(material, amount)
        credits.compute(player) { _, list -> (list ?: ArrayList()).also { it.add(credit) } }
        return credit
    }

    /** Hands back and forgets everything credited to [player] since the last call. */
    fun consume(player: UUID): Map<Material, Int> {
        val list = credits.remove(player) ?: return emptyMap()
        val out = HashMap<Material, Int>()
        for (c in list) out.merge(c.material, c.amount, Int::plus)
        return out
    }

    /** Drops one credit no diff used, leaving any newer ones for their own diff. */
    fun expire(player: UUID, credit: Credit) {
        credits.computeIfPresent(player) { _, list -> list.remove(credit); if (list.isEmpty()) null else list }
    }
}
