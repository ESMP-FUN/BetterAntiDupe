package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID

internal data class PlacedNestedSpec(
    val outer: Material,
    val outerTracked: Boolean,
    val nestedTally: Map<Pair<UUID, Material>, Int>
)

internal data class PlaceNestedResult(
    val debitsByOuterAndMaterial: Map<Pair<Material, Material>, Int>,
    val stockOut: Map<Pair<UUID, Material>, Int>
)

/**
 * Computes which nested items actually left a player's inventory when placed containers settle.
 * Stock-out and PLACE debits are capped to the verified decrease per owner and material so a
 * reverted container placement cannot inflate WorldStock or debit items still held. Someone else's
 * items count as stored but are not debited: they were never on this player's record.
 */
internal object PlaceNestedAccounting {
    fun settle(
        specs: List<PlacedNestedSpec>,
        totalDecrease: MutableMap<Material, Int>,
        remainingDebit: MutableMap<Material, Int>,
        remainingOwnerDecrease: MutableMap<Pair<UUID, Material>, Int>,
        isOwn: (UUID) -> Boolean = { true },
    ): PlaceNestedResult {
        val debits = LinkedHashMap<Pair<Material, Material>, Int>()
        val stockOut = LinkedHashMap<Pair<UUID, Material>, Int>()
        for (spec in specs) {
            if (spec.outerTracked) {
                val availContainers = totalDecrease[spec.outer] ?: 0
                if (availContainers <= 0) continue
                // A container whose contents are all still held is the one that came back, so it
                // must not use up the slot of another one that really left.
                val contentsLeft = spec.nestedTally.isEmpty() || spec.nestedTally.any { (key, count) ->
                    count > 0 && (remainingOwnerDecrease[key] ?: 0) > 0 &&
                        (!isOwn(key.first) || (remainingDebit[key.second] ?: 0) > 0)
                }
                if (!contentsLeft) continue
                totalDecrease[spec.outer] = availContainers - 1
            }
            val sorted = spec.nestedTally.entries.sortedWith(
                compareBy({ it.key.second.name }, { it.key.first.toString() })
            )
            for ((key, count) in sorted) {
                if (count <= 0) continue
                val mat = key.second
                val ownerAvail = remainingOwnerDecrease[key] ?: 0
                val own = isOwn(key.first)
                val debitAvail = if (own) remainingDebit[mat] ?: 0 else Int.MAX_VALUE
                val actual = minOf(count, ownerAvail, debitAvail)
                if (actual <= 0) continue
                remainingOwnerDecrease[key] = ownerAvail - actual
                stockOut.merge(key, actual, Int::plus)
                if (!own) continue
                remainingDebit[mat] = debitAvail - actual
                debits.merge(spec.outer to mat, actual, Int::plus)
            }
        }
        return PlaceNestedResult(debits, stockOut)
    }
}
