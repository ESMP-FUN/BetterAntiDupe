package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlaceNestedAccountingTest {
    private val alice: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000a")
    private val bob: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000b")

    @Test
    fun `normal loaded shulker box stocks out and debits its nested items`() {
        val spec = PlacedNestedSpec(
            outer = Material.SHULKER_BOX,
            outerTracked = true,
            nestedTally = mapOf((alice to Material.DIAMOND_BLOCK) to 4)
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(Material.DIAMOND_BLOCK to 4),
            remainingOwnerDecrease = mutableMapOf((alice to Material.DIAMOND_BLOCK) to 4)
        )
        assertEquals(mapOf((alice to Material.DIAMOND_BLOCK) to 4), result.stockOut)
        assertEquals(mapOf((Material.SHULKER_BOX to Material.DIAMOND_BLOCK) to 4), result.debitsByOuterAndMaterial)
    }

    @Test
    fun `someone else's items in a placed box count as stored but cost the placer nothing`() {
        val spec = PlacedNestedSpec(Material.SHULKER_BOX, true, mapOf((bob to Material.DIAMOND_BLOCK) to 4))
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(),
            remainingOwnerDecrease = mutableMapOf((bob to Material.DIAMOND_BLOCK) to 4)
        ) { it == alice }
        assertEquals(mapOf((bob to Material.DIAMOND_BLOCK) to 4), result.stockOut)
        assertTrue(result.debitsByOuterAndMaterial.isEmpty())
    }

    @Test
    fun `reverted loaded box alongside placed empty box does not stock out nested items`() {
        val spec = PlacedNestedSpec(
            outer = Material.SHULKER_BOX,
            outerTracked = true,
            nestedTally = mapOf((alice to Material.DIAMOND_BLOCK) to 8)
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(),
            remainingOwnerDecrease = mutableMapOf()
        )
        assertTrue(result.stockOut.isEmpty())
        assertTrue(result.debitsByOuterAndMaterial.isEmpty())
    }

    @Test
    fun `dropping empty untracked chest during reverted loaded chest placement stocks out nothing`() {
        val spec = PlacedNestedSpec(
            outer = Material.CHEST,
            outerTracked = false,
            nestedTally = mapOf((alice to Material.BEACON) to 3)
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(Material.CHEST to 1),
            remainingDebit = mutableMapOf(),
            remainingOwnerDecrease = mutableMapOf()
        )
        assertTrue(result.stockOut.isEmpty())
        assertTrue(result.debitsByOuterAndMaterial.isEmpty())
    }

    @Test
    fun `picking up empty untracked chest during loaded chest placement still records real nested leave`() {
        val spec = PlacedNestedSpec(
            outer = Material.CHEST,
            outerTracked = false,
            nestedTally = mapOf((alice to Material.BEACON) to 3)
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(),
            remainingDebit = mutableMapOf(Material.BEACON to 3),
            remainingOwnerDecrease = mutableMapOf((alice to Material.BEACON) to 3)
        )
        assertEquals(mapOf((alice to Material.BEACON) to 3), result.stockOut)
        assertEquals(mapOf((Material.CHEST to Material.BEACON) to 3), result.debitsByOuterAndMaterial)
    }

    @Test
    fun `multi-owner allocation is deterministic and capped per owner`() {
        val spec = PlacedNestedSpec(
            outer = Material.SHULKER_BOX,
            outerTracked = true,
            nestedTally = linkedMapOf(
                (bob to Material.DIAMOND_BLOCK) to 5,
                (alice to Material.DIAMOND_BLOCK) to 5
            )
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(Material.DIAMOND_BLOCK to 6),
            remainingOwnerDecrease = mutableMapOf(
                (alice to Material.DIAMOND_BLOCK) to 5,
                (bob to Material.DIAMOND_BLOCK) to 5
            )
        )
        assertEquals(5, result.stockOut[alice to Material.DIAMOND_BLOCK])
        assertEquals(1, result.stockOut[bob to Material.DIAMOND_BLOCK])
        assertEquals(6, result.debitsByOuterAndMaterial[Material.SHULKER_BOX to Material.DIAMOND_BLOCK])
    }

    @Test
    fun `stacked container single placement only counts one copy decrease`() {
        val spec = PlacedNestedSpec(
            outer = Material.SHULKER_BOX,
            outerTracked = true,
            nestedTally = mapOf((alice to Material.DIAMOND_BLOCK) to 2)
        )
        val result = PlaceNestedAccounting.settle(
            listOf(spec, spec),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(Material.DIAMOND_BLOCK to 4),
            remainingOwnerDecrease = mutableMapOf((alice to Material.DIAMOND_BLOCK) to 4)
        )
        assertEquals(mapOf((alice to Material.DIAMOND_BLOCK) to 2), result.stockOut)
        assertEquals(mapOf((Material.SHULKER_BOX to Material.DIAMOND_BLOCK) to 2), result.debitsByOuterAndMaterial)
    }

    @Test
    fun `a box that came back does not use up the slot of one that really left`() {
        val reverted = PlacedNestedSpec(Material.SHULKER_BOX, true, mapOf((alice to Material.BEACON) to 1))
        val placed = PlacedNestedSpec(Material.SHULKER_BOX, true, mapOf((alice to Material.DIAMOND_BLOCK) to 5))
        val result = PlaceNestedAccounting.settle(
            listOf(reverted, placed),
            totalDecrease = mutableMapOf(Material.SHULKER_BOX to 1),
            remainingDebit = mutableMapOf(Material.DIAMOND_BLOCK to 5),
            remainingOwnerDecrease = mutableMapOf((alice to Material.DIAMOND_BLOCK) to 5)
        )
        assertEquals(mapOf((alice to Material.DIAMOND_BLOCK) to 5), result.stockOut)
    }
}
