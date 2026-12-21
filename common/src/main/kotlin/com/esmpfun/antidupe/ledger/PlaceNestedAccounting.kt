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
 * reverted container placement cannot inflate WorldStock or debit items still held.
 */
internal object PlaceNestedAccounting {
    fun settle(
        specs: List<PlacedNestedSpec>,
        totalDecrease: MutableMap<Material, Int>,
        remainingDebit: MutableMap<Material, Int>,
        remainingOwnerDecrease: MutableMap<Pair<UUID, Material>, Int>
    ): PlaceNestedResult {
        val debits = LinkedHashMap<Pair<Material, Material>, Int>()
        val stockOut = LinkedHashMap<Pair<UUID, Material>, Int>()
        for (spec in specs) {
            if (spec.outerTracked) {
                val availContainers = totalDecrease[spec.outer] ?: 0
                if (availContainers <= 0) continue
                totalDecrease[spec.outer] = availContainers - 1
            }
            val sorted = spec.nestedTally.entries.sortedWith(
                compareBy({ it.key.second.name }, { it.key.first.toString() })
            )
            for ((key, count) in sorted) {
                if (count <= 0) continue
                val mat = key.second
                val ownerAvail = remainingOwnerDecrease[key] ?: 0
                val debitAvail = remainingDebit[mat] ?: 0
                val actual = minOf(count, ownerAvail, debitAvail)
                if (actual <= 0) continue
                remainingOwnerDecrease[key] = ownerAvail - actual
                remainingDebit[mat] = debitAvail - actual
                stockOut.merge(key, actual, Int::plus)
                debits.merge(spec.outer to mat, actual, Int::plus)
            }
        }
        return PlaceNestedResult(debits, stockOut)
    }
}
