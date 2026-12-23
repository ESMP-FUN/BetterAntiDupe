package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SideAccountingTest {

    @Test
    fun `putting one copy away no longer forgives the rest`() {
        // 64 marked copies held on a balance of 0, one stored: the balance reads -1 with 63 held.
        val heal = BaselineHeals.plan(balance = -1, held = 63, legacy = false)!!
        assertEquals(1, heal.correction)
        assertEquals(0, heal.checkAgainst)
        assertEquals(63, 63 - heal.checkAgainst)
    }

    @Test
    fun `records from before the change get the old heal once`() {
        val heal = BaselineHeals.plan(balance = -54, held = 10, legacy = true)!!
        assertEquals(64, heal.correction)
        assertEquals(10, heal.checkAgainst)
        assertNull(BaselineHeals.plan(balance = 0, held = 10, legacy = false))
    }

    @Test
    fun `storing unmarked items debits nothing`() {
        val move = SideAccounting.settle(MarkCounts(own = 10, unmarked = 64), MarkCounts(own = 10))
        assertEquals(SideMovement(credit = 0, debit = 0), move)
    }

    @Test
    fun `storing marked items debits only the player's own`() {
        val move = SideAccounting.settle(MarkCounts(own = 10, foreign = 2), MarkCounts(own = 4))
        assertEquals(SideMovement(credit = 0, debit = 6), move)
    }

    @Test
    fun `swapping unmarked items for your own stored ones credits what came back`() {
        val move = SideAccounting.settle(MarkCounts(unmarked = 10), MarkCounts(own = 10), ceiling = 10)
        assertEquals(SideMovement(credit = 10, debit = 0), move)
    }

    @Test
    fun `taking someone else's items credits and retags them`() {
        val move = SideAccounting.settle(MarkCounts(own = 5), MarkCounts(own = 5, foreign = 3, unmarked = 2), ceiling = 64)
        assertEquals(SideMovement(credit = 5, debit = 0, retagForeign = 3, retagUnmarked = 2), move)
    }

    @Test
    fun `the player's own items come first under a ceiling`() {
        val move = SideAccounting.settle(MarkCounts(), MarkCounts(own = 3, foreign = 5), ceiling = 5)
        assertEquals(SideMovement(credit = 5, debit = 0, retagForeign = 2), move)
    }

    @Test
    fun `dropping unmarked items straight out of a chest credits nothing`() {
        val adjust = StationAccounting.dropAdjustment(MarkCounts(unmarked = 16))
        assertEquals(SideMovement(0, 0), SideAccounting.settle(MarkCounts(), MarkCounts(), adjust, ceiling = 64))
    }

    @Test
    fun `nothing is retagged beyond what arrived on the player's side`() {
        val adjust = StationAccounting.dropAdjustment(MarkCounts(foreign = 3))
        val move = SideAccounting.settle(MarkCounts(), MarkCounts(), adjust, ceiling = 64)
        assertEquals(SideMovement(credit = 0, debit = 0), move)
        // Two others already held must not be marked in place of the ones that left again.
        assertEquals(SideMovement(0, 0), SideAccounting.settle(MarkCounts(foreign = 2), MarkCounts(foreign = 2), adjust, ceiling = 64))
    }

    @Test
    fun `items that could not be retagged keep no credit`() {
        val move = SideMovement(credit = 5, debit = 0, retagUnmarked = 5)
        assertEquals(2, SideAccounting.creditAfterRetag(move, retagged = 2))
        assertEquals(5, SideAccounting.creditAfterRetag(move, retagged = 5))
        assertEquals(4, SideAccounting.creditAfterRetag(SideMovement(credit = 4, debit = 0), retagged = 0))
    }

    @Test
    fun `a result click that hands nothing out credits nothing`() {
        val held = MarkCounts(own = 7, unmarked = 1)
        assertEquals(SideMovement(0, 0), SideAccounting.settle(held, held))
    }

    @Test
    fun `a pickup or a drop in the same tick is taken back out`() {
        // One block crafted while another, already marked, is thrown away.
        val move = SideAccounting.settle(
            pre = MarkCounts(own = 3), post = MarkCounts(own = 3), adjust = MarkCounts(own = -1)
        )
        assertEquals(1, move.credit)
        val picked = SideAccounting.settle(MarkCounts(own = 3), MarkCounts(own = 9), MarkCounts(own = 6), ceiling = 64)
        assertEquals(SideMovement(0, 0), picked)
    }

    @Test
    fun `nothing comes out beyond what the other side held`() {
        val move = SideAccounting.settle(MarkCounts(), MarkCounts(unmarked = 20), ceiling = 5)
        assertEquals(SideMovement(credit = 5, debit = 0, retagUnmarked = 5), move)
        val furnace = SideAccounting.settle(MarkCounts(), MarkCounts(unmarked = 8), ceiling = 8, alreadyCredited = 8)
        assertEquals(SideMovement(credit = 0, debit = 0, retagUnmarked = 8), furnace)
    }

    @Test
    fun `a new record follows the current counting rule, an old one does not`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val fresh = UUID.fromString("00000000-0000-0000-0000-000000000011")
        val old = UUID.fromString("00000000-0000-0000-0000-000000000012")
        JoinBaseline(storage).run(fresh) { mapOf(Material.DIAMOND_BLOCK to 3) }
        storage.appendBuilt(old, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
        assertFalse(CountingRules.isLegacy(storage, fresh))
        assertTrue(CountingRules.isLegacy(storage, old))
        CountingRules.markCurrent(storage, old)
        assertFalse(CountingRules.isLegacy(storage, old))
        assertEquals(3, storage.getBalance(old, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `taking your own items back out of a chest is not counted toward the rate`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val player = UUID.fromString("00000000-0000-0000-0000-000000000013")
        storage.appendBuilt(player, LedgerAction.CONTAINER_TAKE, Material.DIAMOND_BLOCK, 64, LedgerMetadata())
        storage.appendBuilt(player, LedgerAction.ADMIN_GIVE, Material.DIAMOND_BLOCK, 10, LedgerMetadata(notes = "BASELINE_HEAL"))
        storage.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 4, LedgerMetadata())
        assertEquals(4, storage.getRecentAcquisitions(player, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `delivery baseline claims only positive increases over what was already held`() {
        val baseline = mapOf(Material.DIAMOND_BLOCK to 5, Material.BEACON to 2)
        val current = mapOf(Material.DIAMOND_BLOCK to 8, Material.BEACON to 1, Material.NETHER_STAR to 3)
        assertEquals(
            mapOf(Material.DIAMOND_BLOCK to 3, Material.NETHER_STAR to 3),
            DeliveryBaseline.claimBudget(baseline, current)
        )
    }

    @Test
    fun `non-legacy negative balance write-off counts as washed surplus without prior memory`() {
        assertEquals(12, BaselineHeals.washedAmount(writtenOff = 12, recentSurplus = 0, legacy = false))
        assertEquals(0, BaselineHeals.washedAmount(writtenOff = 12, recentSurplus = 0, legacy = true))
        assertEquals(5, BaselineHeals.washedAmount(writtenOff = 12, recentSurplus = 5, legacy = true))
        assertEquals(0, BaselineHeals.washedAmount(writtenOff = 0, recentSurplus = 5, legacy = false))
    }

    @Test
    fun `getEntityPickup detects a previously consumed entity without overwriting it`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val entity = UUID.randomUUID()
        val alice = UUID.randomUUID()
        assertNull(storage.getEntityPickup(entity))
        assertNull(storage.markEntityPickup(entity, alice, Material.DIAMOND_BLOCK, 64))
        val prev = storage.getEntityPickup(entity)
        assertEquals(alice, prev?.playerUuid)
        assertEquals(64, prev?.amount)
    }
}
