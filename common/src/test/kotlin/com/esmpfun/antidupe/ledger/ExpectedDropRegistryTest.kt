package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ExpectedDropRegistryTest {

    @Test
    fun `a box on the ground stands for everything packed in it`() {
        val reg = ExpectedDropRegistry()
        val now = 1_000_000L
        val box = UUID.randomUUID()
        for ((m, n) in listOf(Material.DIAMOND_BLOCK to 64, Material.BEACON to 2)) {
            reg.authorizeEntityDrop(box, m, n, "world", 10.0, 64.0, 10.0, null, "MINE:SHULKER_BOX", now = now)
        }
        // A single block mined next to it is no measure for what the box holds.
        reg.authorizeDrop(Material.DIAMOND_BLOCK, 1, "world", 10.0, 64.0, 10.0, null, "MINE:DIAMOND_BLOCK", now = now)
        assertEquals(0, reg.matchPickup(box, Material.DIAMOND_BLOCK, 64, "world", 10.0, 64.0, 10.0, now)?.excess)
        assertEquals(0, reg.matchPickup(box, Material.BEACON, 2, "world", 10.0, 64.0, 10.0, now)?.excess)
        assertEquals(0, reg.entityDropCount())
    }

    @Test
    fun `concurrent tryConsume never over-claims an expected drop`() {
        val reg = ExpectedDropRegistry()
        val now = 1_000_000L
        reg.authorizeDrop(Material.DIAMOND_BLOCK, 100, "world", 10.0, 64.0, 10.0, null, "MINE:DIAMOND_BLOCK", now = now)

        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val latch = CountDownLatch(1)
        val claimed = AtomicInteger(0)
        val futures = (0 until threads).map {
            pool.submit {
                latch.await()
                val match = reg.matchPickup(Material.DIAMOND_BLOCK, 25, "world", 10.0, 64.0, 10.0, now)
                if (match != null) claimed.addAndGet(25 - match.excess)
            }
        }
        latch.countDown()
        futures.forEach { it.get() }
        pool.shutdown()

        assertEquals(100, claimed.get())
    }

    @Test
    fun `per-chunk cap bounds growth and concurrent prune does not lose new inserts`() {
        val reg = ExpectedDropRegistry(maxDropsPerChunk = 128)
        val now = 2_000_000L
        for (i in 0 until 500) {
            reg.authorizeDrop(Material.DIAMOND_BLOCK, 1, "world", 5.0, 64.0, 5.0, null, "EXPLODE:$i", now = now)
        }
        assertTrue(reg.dropCountInChunk("world", 5, 5) <= 128)

        val pool = Executors.newFixedThreadPool(2)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val pruner = pool.submit {
            while (!stop.get()) reg.pruneAuthorizedDrops(now)
        }
        for (i in 0 until 200) {
            reg.authorizeDrop(Material.BEACON, 1, "world", 100.0 + i * 32, 64.0, 100.0, null, "FRESH:$i", now = now + 10)
        }
        stop.set(true)
        pruner.get()
        pool.shutdown()

        var matched = 0
        for (i in 0 until 200) {
            if (reg.matchPickup(Material.BEACON, 1, "world", 100.0 + i * 32, 64.0, 100.0, now + 10)?.excess == 0) matched++
        }
        assertEquals(200, matched)
    }

    @Test
    fun `matching prefers nearest then newest and summarizes multiple source contexts`() {
        val reg = ExpectedDropRegistry()
        val now = 3_000_000L
        reg.authorizeDrop(Material.NETHER_STAR, 2, "world", 10.0, 64.0, 0.0, null, "FAR", now = now)
        reg.authorizeDrop(Material.NETHER_STAR, 1, "world", 1.0, 64.0, 0.0, null, "NEAR_OLD", now = now)
        reg.authorizeDrop(Material.NETHER_STAR, 1, "world", 1.0, 64.0, 0.0, null, "NEAR_NEW", now = now + 5)
        reg.authorizeDrop(Material.NETHER_STAR, 1, "world", 2.0, 64.0, 0.0, null, "MID_1", now = now + 6)
        reg.authorizeDrop(Material.NETHER_STAR, 1, "world", 3.0, 64.0, 0.0, null, "MID_2", now = now + 7)

        val match = reg.matchPickup(Material.NETHER_STAR, 5, "world", 0.0, 64.0, 0.0, now + 10)
        assertNotNull(match)
        assertEquals(0, match.excess)
        assertEquals(listOf("NEAR_NEW", "NEAR_OLD", "MID_1", "MID_2", "FAR"), match.sourceContexts)
        assertEquals("NEAR_NEW, NEAR_OLD, MID_1 (+2 more)", match.sourceContext)
    }

    @Test
    fun `item merge preserves thrown amounts and updates active pickup receipts`() {
        val reg = ExpectedDropRegistry()
        val receipt = PickupReceipt(offered = 10, remaining = 20)
        val target = UUID.randomUUID()
        val source = UUID.randomUUID()
        reg.registerPickupReceipt(target, receipt)
        reg.recordThrown(source, 8)
        reg.onItemMerge(source, 8, sourceHasThrower = true, targetUuid = target, targetAmount = 20, targetHasThrower = false)
        // After merge, 20 remaining + 8 merged = 28 left on ground -> 10 offered were still picked up.
        assertEquals(10, receipt.confirmed(after = 28, cancelled = false))
        reg.unregisterPickupReceipt(target, receipt)

        assertEquals(8, reg.consumeThrown(target, fallbackThrown = false, consumed = 12, finalPickup = false))
        assertEquals(0, reg.consumeThrown(target, fallbackThrown = false, consumed = 4, finalPickup = true))
    }

    @Test
    fun `partial pickup state tracks cumulative consumption and flags exceeding initial stack`() {
        val reg = ExpectedDropRegistry()
        val entity = UUID.randomUUID()
        val alice = UUID.randomUUID()
        assertFalse(reg.recordPartialPickup(entity, 10, 4, Material.DIAMOND_BLOCK, alice).exceededInitial)
        assertFalse(reg.recordPartialPickup(entity, 10, 6, Material.DIAMOND_BLOCK, alice).exceededInitial)
        assertTrue(reg.recordPartialPickup(entity, 10, 1, Material.DIAMOND_BLOCK, alice).exceededInitial)
        val consumed = reg.consumePartialState(entity)
        assertNotNull(consumed)
        assertEquals(11, consumed.consumed.get())
        assertNull(reg.consumePartialState(entity))
    }

    @Test
    fun `entity-linked drops match precisely, respect categories, and propagate on merge`() {
        val reg = ExpectedDropRegistry()
        val now = 5_000_000L
        val entityA = UUID.randomUUID()
        val entityB = UUID.randomUUID()
        reg.authorizeEntityDrop(
            entityUuid = entityA,
            material = Material.DIAMOND_BLOCK,
            amount = 3,
            worldName = "world",
            x = 0.0, y = 64.0, z = 0.0,
            sourcePlayer = null,
            sourceContext = "MINE:DIAMOND_BLOCK",
            category = ExpectedDropRegistry.DropSourceCategory.MINED,
            now = now
        )
        assertEquals(1, reg.entityDropCount())

        // Distant unmatched spatial drop does not steal entityA's authorization.
        val unrelated = reg.matchPickup(entityB, Material.DIAMOND_BLOCK, 2, "world", 50.0, 64.0, 50.0, now + 5)
        assertNull(unrelated)
        assertEquals(1, reg.entityDropCount())

        // Merging entityA into entityB transfers the entity-linked authorization cleanly.
        reg.onItemMerge(entityA, 3, sourceHasThrower = false, targetUuid = entityB, targetAmount = 1, targetHasThrower = false, now = now + 7)
        val matched = reg.matchPickup(entityB, Material.DIAMOND_BLOCK, 3, "world", 50.0, 64.0, 50.0, now + 10)
        assertNotNull(matched)
        assertEquals(0, matched.excess)
        assertEquals(listOf("MINE:DIAMOND_BLOCK"), matched.sourceContexts)
    }

    @Test
    fun `a stack that merges in after a partial pickup raises what may still be taken`() {
        val reg = ExpectedDropRegistry()
        val target = UUID.randomUUID()
        val alice = UUID.randomUUID()
        reg.recordPartialPickup(target, 10, 4, Material.DIAMOND_BLOCK, alice)
        reg.onItemMerge(UUID.randomUUID(), 8, sourceHasThrower = false, targetUuid = target, targetAmount = 6, targetHasThrower = false)
        assertFalse(reg.recordPartialPickup(target, 14, 14, Material.DIAMOND_BLOCK, alice).exceededInitial)
        assertTrue(reg.recordPartialPickup(target, 14, 1, Material.DIAMOND_BLOCK, alice).exceededInitial)
    }
}
