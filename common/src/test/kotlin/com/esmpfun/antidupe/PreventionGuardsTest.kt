package com.esmpfun.antidupe

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreventionGuardsTest {

    private data class Pile(val kind: String, val amount: Int)

    private fun remove(expected: List<Pile>, dropped: List<Pile>) =
        RevertedPlacementGuard.copiesToRemove(expected, dropped, { it.amount }, { a, b -> a.kind == b.kind })

    @Test
    fun `random piles of one stack are all removed`() {
        val out = remove(listOf(Pile("diamond", 64)), listOf(Pile("diamond", 21), Pile("diamond", 30), Pile("diamond", 13)))
        assertContentEquals(intArrayOf(21, 30, 13), out)
    }

    @Test
    fun `an unrelated drop in the same block is left alone`() {
        val out = remove(listOf(Pile("diamond", 10)), listOf(Pile("dirt", 5), Pile("diamond", 10)))
        assertContentEquals(intArrayOf(0, 10), out)
    }

    @Test
    fun `never removes more than the container held`() {
        val out = remove(listOf(Pile("diamond", 10)), listOf(Pile("diamond", 8), Pile("diamond", 8)))
        assertContentEquals(intArrayOf(8, 2), out)
    }

    @Test
    fun `one pile can be covered by two container slots`() {
        val out = remove(listOf(Pile("iron", 3), Pile("iron", 4)), listOf(Pile("iron", 7)))
        assertContentEquals(intArrayOf(7), out)
    }

    @Test
    fun `grace covers a round trip and is capped`() {
        assertEquals(400L, HiddenMenuGuard.graceMs(0))
        assertEquals(800L, HiddenMenuGuard.graceMs(200))
        assertEquals(2500L, HiddenMenuGuard.graceMs(10_000))
        assertEquals(400L, HiddenMenuGuard.graceMs(-1))
    }

    @Test
    fun `a click inside the menu ends the grace at once`() {
        assertTrue(HiddenMenuGuard.inGrace(openedAt = 0, now = 100, pingMs = 50, clickedInMenu = false))
        assertFalse(HiddenMenuGuard.inGrace(openedAt = 0, now = 100, pingMs = 50, clickedInMenu = true))
        assertFalse(HiddenMenuGuard.inGrace(openedAt = 0, now = 5_000, pingMs = 9_999, clickedInMenu = false))
    }

    @Test
    fun `high-impact actions close hidden menus even during grace`() {
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("command"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("drop"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("swap"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("edit"))
        assertFalse(HiddenMenuGuard.shouldCloseInGrace("hotbar"))
        assertFalse(HiddenMenuGuard.shouldCloseInGrace("sneak"))
    }

    @Test
    fun `guarded spot blocks nearby item pickups only in the same world`() {
        val spot = RevertedPlacementGuard.SpotKey("world", 10, 64, -5)
        assertTrue(RevertedPlacementGuard.isNearSpot(spot, "world", 10.5, 64.5, -4.5))
        assertTrue(RevertedPlacementGuard.isNearSpot(spot, "world", 11.5, 63.5, -4.0))
        assertFalse(RevertedPlacementGuard.isNearSpot(spot, "world_nether", 10.5, 64.5, -4.5))
        assertFalse(RevertedPlacementGuard.isNearSpot(spot, "world", 14.0, 64.5, -4.5))
    }
}
