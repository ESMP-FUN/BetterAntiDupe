package com.esmpfun.antidupe.ledger

import kotlin.test.Test
import kotlin.test.assertEquals

class StationSettlementTest {
    @Test
    fun `throwing an unmarked merchant result pays once and earns nothing until pickup`() {
        val payment = StationAccounting.settle(MarkCounts(own = 2), MarkCounts.ZERO, MarkCounts.ZERO)
        assertEquals(SideMovement(0, 2, 0), payment)
        val drop = StationAccounting.dropAdjustment(MarkCounts(unmarked = 1))
        val result = StationAccounting.settle(MarkCounts.ZERO, MarkCounts.ZERO, drop)
        assertEquals(SideMovement(0, 0, 0), result)
        // A later pickup records its own credit, even within this settlement window.
        val pickup = MarkCounts(own = 1)
        val sameTick = StationAccounting.settle(MarkCounts.ZERO, pickup, drop + pickup)
        assertEquals(SideMovement(0, 0, 0), sameTick)
    }

    @Test
    fun `only retained unmarked results are credited and marked drop debits are offset`() {
        val drop = StationAccounting.dropAdjustment(MarkCounts(own = 1, foreign = 2, unmarked = 3))
        assertEquals(MarkCounts(own = -1, foreign = -2), drop)
        val move = StationAccounting.settle(MarkCounts.ZERO, MarkCounts(unmarked = 4), drop)
        assertEquals(4, move.credit - 1)
        assertEquals(4, move.retag)
    }

    @Test
    fun `station settlement credits nothing when the item returns to input or leaves no net gain`() {
        val pre = MarkCounts(own = 2, unmarked = 1)
        val post = MarkCounts(own = 2, unmarked = 1)
        assertEquals(SideMovement(0, 0, 0), StationAccounting.settle(pre, post, MarkCounts.ZERO))
    }

    @Test
    fun `station settlement debits marked inputs and credits only the delivered output`() {
        // Two marked inputs consumed to produce one unmarked output in the same settled tick.
        val inputMove = StationAccounting.settle(MarkCounts(own = 2), MarkCounts(own = 0), MarkCounts.ZERO)
        assertEquals(SideMovement(credit = 0, debit = 2), inputMove)
        val outputMove = StationAccounting.settle(MarkCounts(own = 0), MarkCounts(unmarked = 1), MarkCounts.ZERO)
        assertEquals(SideMovement(credit = 1, debit = 0, retagUnmarked = 1), outputMove)
    }

    @Test
    fun `multiple same-tick container clicks cap takes at the max observed count rather than summing`() {
        val ceiling = listOf(10, 10, 10).reduce(::maxOf)
        val move = SideAccounting.settle(MarkCounts(), MarkCounts(unmarked = 25), ceiling = ceiling)
        assertEquals(SideMovement(credit = 10, debit = 0, retagUnmarked = 10), move)
    }

    @Test
    fun `full-inventory shift-craft or partial pickup caps credit to actually retagged count`() {
        val move = StationAccounting.settle(MarkCounts(), MarkCounts(unmarked = 8), MarkCounts.ZERO)
        assertEquals(SideMovement(credit = 8, debit = 0, retagUnmarked = 8), move)
        assertEquals(0, SideAccounting.creditAfterRetag(move, retagged = 0))
        assertEquals(3, SideAccounting.creditAfterRetag(move, retagged = 3))
    }
}
