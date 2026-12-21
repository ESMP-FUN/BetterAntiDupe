package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DeliveryAccountingTest {
    @Test
    fun `partial stacks on both sides of half credit the amount that fits`() {
        for (fits in listOf(1, 4, 5, 6, 9)) {
            val receipt = PickupReceipt(fits, 10 - fits)
            assertEquals(fits, receipt.confirmed(10 - fits, false))
            assertEquals(0, receipt.confirmed(10, false))
            assertEquals(0, receipt.confirmed(0, true))
            assertFalse(receipt.finalPickup(true))
        }
    }

    @Test
    fun `another collector finishing the stack cannot increase or finalize a partial receipt`() {
        val first = PickupReceipt(4, 6)
        assertEquals(4, first.confirmed(0, false))
        assertEquals(2, first.confirmed(8, false))
        assertFalse(first.finalPickup(false))
        val last = PickupReceipt(6, 0)
        assertTrue(last.finalPickup(false))
        assertEquals(10, first.confirmed(0, false) + last.confirmed(0, false))
    }

    @Test
    fun `an unrelated earlier owner is protected in either slot order even for oversized stacks`() {
        val material = Material.BEACON
        for (size in listOf(1, 32)) {
            val current = mapOf("alice" to size, "unmarked" to 1)
            for (order in listOf(current.keys.toList(), current.keys.reversed())) {
                val budget = DeliveryBudget(mapOf("alice" to size), current) { material }
                val claimed = order.filter { budget.reserve(it, material, 1) }
                assertEquals(listOf("unmarked"), claimed)
                assertTrue(budget.exhausted())
            }
        }
    }

    @Test
    fun `renaming and moving are not deliveries and a nested stack cannot spend the budget twice`() {
        val mat = Material.DIAMOND_BLOCK
        val previous = mapOf("plain" to 10)
        assertTrue(DeliveryBudget(previous, mapOf("renamed" to 10)) { mat }.exhausted())
        assertTrue(DeliveryBudget(previous, previous) { mat }.exhausted())
        val budget = DeliveryBudget(previous, mapOf("plain" to 11, "other" to 2)) { mat }
        assertFalse(budget.reserve("plain", mat, 2))
        assertTrue(budget.reserve("other", mat, 2))
        assertFalse(budget.reserve("other", mat, 1))
        assertEquals(1, budget.available("plain", mat))
    }

    @Test
    fun `a blocked last scan waits for close or settlement but has a deadline`() {
        assertTrue(DeliveryBaseline.keepWatching(9999, 10000, false, false))
        assertTrue(DeliveryBaseline.keepWatching(10000, 10000, false, true))
        assertTrue(DeliveryBaseline.keepWatching(14999, 10000, false, true))
        assertFalse(DeliveryBaseline.keepWatching(11000, 10000, false, false))
        assertFalse(DeliveryBaseline.keepWatching(15000, 10000, false, true))
        assertTrue(DeliveryBaseline.keepWatching(20000, 10000, true, false))
    }

    @Test
    fun `pickup receipt accounts for items merged into the leftover stack before confirmation`() {
        val receipt = PickupReceipt(offered = 10, remaining = 20)
        receipt.recordMerge(12)
        assertEquals(10, receipt.confirmed(after = 32, cancelled = false))
        assertEquals(6, receipt.confirmed(after = 36, cancelled = false))
        assertEquals(0, receipt.confirmed(after = 32, cancelled = true))
    }
}
