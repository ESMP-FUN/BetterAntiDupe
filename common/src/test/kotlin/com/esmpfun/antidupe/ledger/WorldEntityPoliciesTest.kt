package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WorldEntityPoliciesTest {

    @Test
    fun `ArmorStandSwapPolicy rejects no-op swaps and survival stack over occupied slot`() {
        assertFalse(WorldEntityPolicies.ArmorStandSwapPolicy.canSwap(heldIsAir = true, heldAmount = 0, slotIsAir = true))
        assertFalse(WorldEntityPolicies.ArmorStandSwapPolicy.canSwap(heldIsAir = false, heldAmount = 2, slotIsAir = false, isCreative = false))
        assertTrue(WorldEntityPolicies.ArmorStandSwapPolicy.canSwap(heldIsAir = false, heldAmount = 2, slotIsAir = false, isCreative = true))
        assertTrue(WorldEntityPolicies.ArmorStandSwapPolicy.canSwap(heldIsAir = false, heldAmount = 1, slotIsAir = false))
        assertTrue(WorldEntityPolicies.ArmorStandSwapPolicy.canSwap(heldIsAir = true, heldAmount = 0, slotIsAir = false))
    }

    @Test
    fun `RetagBudget tracks and bounds consumption per material`() {
        val budget = WorldEntityPolicies.RetagBudget(mapOf(Material.DIAMOND_BLOCK to 3, Material.BEACON to 1))
        assertEquals(4, budget.totalRemaining())
        assertTrue(budget.tryConsume(Material.DIAMOND_BLOCK, 2))
        assertFalse(budget.tryConsume(Material.DIAMOND_BLOCK, 2))
        assertEquals(1, budget.remainingFor(Material.DIAMOND_BLOCK))
        assertFalse(budget.tryConsume(Material.ELYTRA, 1))
        assertFalse(budget.tryConsume(Material.BEACON, 0))
    }

    @Test
    fun `CoalescedSideWindow matches identical target and merges ceilings without doubling`() {
        assertTrue(
            WorldEntityPolicies.CoalescedSideWindow.canCoalesce(
                "SHELF", "world", 1, 64, 2, false, true,
                "SHELF", "world", 1, 64, 2, false, true
            )
        )
        assertFalse(
            WorldEntityPolicies.CoalescedSideWindow.canCoalesce(
                "SHELF", "world", 1, 64, 2, false, true,
                "SHELF", "world", 1, 64, 3, false, true
            )
        )
        val merged = WorldEntityPolicies.CoalescedSideWindow.mergeCeilings(
            mapOf(Material.DIAMOND_BLOCK to 2, Material.BEACON to 1),
            mapOf(Material.DIAMOND_BLOCK to 4, Material.ELYTRA to 1)
        )
        assertEquals(mapOf(Material.DIAMOND_BLOCK to 4, Material.BEACON to 1, Material.ELYTRA to 1), merged)
    }

    @Test
    fun `FrameDropPolicy, PotAndLecternPolicy, blockKey, mode and stock-out delta helpers work`() {
        assertEquals(WorldEntityPolicies.FrameDropPolicy.Outcome.IGNORE, WorldEntityPolicies.FrameDropPolicy.decide(isFixed = true, hasItemOrCached = true, isCreativeBreaker = false))
        assertEquals(WorldEntityPolicies.FrameDropPolicy.Outcome.DRAW_DOWN_ONLY, WorldEntityPolicies.FrameDropPolicy.decide(isFixed = false, hasItemOrCached = true, isCreativeBreaker = true))
        assertEquals(WorldEntityPolicies.FrameDropPolicy.Outcome.AUTHORIZE_DROP, WorldEntityPolicies.FrameDropPolicy.decide(isFixed = false, hasItemOrCached = true, isCreativeBreaker = false))

        assertTrue(WorldEntityPolicies.PotAndLecternPolicy.potAcceptedItem(1, 2, hopperBelow = false, maxStackSize = 64))
        assertTrue(WorldEntityPolicies.PotAndLecternPolicy.potAcceptedItem(1, 1, hopperBelow = true, maxStackSize = 64))
        assertFalse(WorldEntityPolicies.PotAndLecternPolicy.potAcceptedItem(64, 64, hopperBelow = true, maxStackSize = 64))
        assertTrue(WorldEntityPolicies.PotAndLecternPolicy.lecternBookAccepted(true))
        assertEquals("world:10,64,-5", WorldEntityPolicies.blockKey("world", 10, 64, -5))

        assertTrue(WorldEntityPolicies.shouldRecordLedgerInMode(isCreative = false, SideDiffCoordinator.CreativePolicy.STOCK_ONLY_NO_LEDGER))
        assertFalse(WorldEntityPolicies.shouldRecordLedgerInMode(isCreative = true, SideDiffCoordinator.CreativePolicy.STOCK_ONLY_NO_LEDGER))
        assertTrue(WorldEntityPolicies.shouldRecordLedgerInMode(isCreative = true, SideDiffCoordinator.CreativePolicy.RECORD_LIKE_SURVIVAL))

        val alice = UUID.randomUUID()
        val delta = WorldEntityPolicies.computeStockOutDelta(
            before = mapOf((alice to Material.DIAMOND_BLOCK) to 10),
            after = mapOf((alice to Material.DIAMOND_BLOCK) to 6),
            adjust = mapOf((alice to Material.DIAMOND_BLOCK) to -1)
        )
        assertEquals(mapOf((alice to Material.DIAMOND_BLOCK) to 3), delta)
    }
}
