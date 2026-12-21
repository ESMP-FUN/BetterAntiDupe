package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals

class WorldStockTest {

    private val alice: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000a")
    private val bob: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000b")
    private val block = Material.DIAMOND_BLOCK

    private class Alert(val actor: UUID, val owner: UUID, val deficit: Int)

    private fun stock(storage: LedgerStorage, alerts: MutableList<Alert>, threshold: Int = 3) =
        WorldStock(storage, { threshold }, Logger.getAnonymousLogger()) { actor, owner, _, deficit, _ ->
            alerts += Alert(actor, owner, deficit)
        }.also { it.ready = true }

    @Test
    fun `storing and taking back your own items is quiet`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val ws = stock(MemoryLedgerStorage(Logger.getAnonymousLogger()), alerts)
        ws.out(mapOf((alice to block) to 10))
        ws.back(alice, mapOf((alice to block) to 10), null)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `a chest trade is quiet`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val ws = stock(MemoryLedgerStorage(Logger.getAnonymousLogger()), alerts)
        ws.out(mapOf((alice to block) to 10))
        ws.back(bob, mapOf((alice to block) to 10), null)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `more coming out than went in alerts once, naming owner and taker`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val ws = stock(storage, alerts)
        ws.out(mapOf((alice to block) to 10))
        ws.back(bob, mapOf((alice to block) to 20), "world 1, 2, 3")
        assertEquals(1, alerts.size)
        assertEquals(bob, alerts[0].actor)
        assertEquals(alice, alerts[0].owner)
        assertEquals(10, alerts[0].deficit)
        assertEquals(0, storage.adjustWorldStock(alice, block, 0))
    }

    @Test
    fun `small gaps add up to an alert`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val ws = stock(MemoryLedgerStorage(Logger.getAnonymousLogger()), alerts, threshold = 5)
        ws.back(bob, mapOf((alice to block) to 3), null)
        assertEquals(0, alerts.size)
        ws.back(bob, mapOf((alice to block) to 3), null)
        assertEquals(1, alerts.size)
        assertEquals(6, alerts[0].deficit)
    }

    @Test
    fun `before the history is counted a gap is reset quietly`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val ws = stock(storage, alerts).also { it.ready = false }
        ws.back(bob, mapOf((alice to block) to 50), null)
        assertEquals(0, alerts.size)
        assertEquals(0, storage.adjustWorldStock(alice, block, 0))
    }

    @Test
    fun `history counts puts, takes by owner and skips mined pickups, once`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        storage.appendBuilt(alice, LedgerAction.CONTAINER_PUT, block, -10, LedgerMetadata())
        storage.appendBuilt(alice, LedgerAction.PICKUP, block, 4, LedgerMetadata(notes = "MINE:DIAMOND_BLOCK|TOOL:IRON_PICKAXE"))
        storage.appendBuilt(bob, LedgerAction.CONTAINER_TAKE, block, 6, LedgerMetadata(relatedPlayer = alice))
        val alerts = mutableListOf<Alert>()
        val ws = stock(storage, alerts).also { it.ready = false }

        ws.seedIfNeeded(setOf(alice, bob))
        ws.seedIfNeeded(setOf(alice, bob))

        assertEquals(4, storage.adjustWorldStock(alice, block, 0))
        ws.back(bob, mapOf((alice to block) to 4), null)
        assertEquals(0, alerts.size)
    }

    @Test
    fun `a history count cut short runs again on the next start`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        storage.appendBuilt(alice, LedgerAction.CONTAINER_PUT, block, -10, LedgerMetadata())
        storage.adjustWorldStock(WorldStock.SEED_MARKER, Material.AIR, 1)
        storage.setWorldStock(WorldStock.SEED_MARKER, Material.STONE, 1)
        val ws = stock(storage, mutableListOf()).also { it.ready = false }

        ws.seedIfNeeded(setOf(alice))
        ws.seedIfNeeded(setOf(alice))

        assertEquals(10, storage.adjustWorldStock(alice, block, 0))
    }

    @Test
    fun `drawing down takes only what was stored, quietly`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val ws = stock(storage, alerts)
        ws.out(mapOf((alice to block) to 3))
        assertEquals(3, ws.drawDown(alice, block, 5))
        assertEquals(0, storage.adjustWorldStock(alice, block, 0))
        assertEquals(0, ws.drawDown(alice, block, 2))
        assertEquals(0, storage.adjustWorldStock(alice, block, 0))
        assertEquals(0, alerts.size)
    }

    @Test
    fun `drawing down leaves an earlier shortfall as it was`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val ws = stock(storage, mutableListOf())
        storage.adjustWorldStock(alice, block, -2)
        assertEquals(0, ws.drawDown(alice, block, 4))
        assertEquals(-2, storage.adjustWorldStock(alice, block, 0))
    }

    @Test
    fun `serial queue keeps rapid out and back operations ordered with zero false alerts`() = runBlocking {
        val alerts = mutableListOf<Alert>()
        val logger = Logger.getAnonymousLogger()
        val backing = MemoryLedgerStorage(logger)
        val delayedStorage = object : LedgerStorage(logger) {
            override fun close() = backing.close()
            override suspend fun readPlayerTip(player: UUID): ChainTip? = throw UnsupportedOperationException()
            override suspend fun getTip(): ChainTip? = backing.getTip()
            override suspend fun getTrackedPlayers(): Set<UUID> = backing.getTrackedPlayers()
            override suspend fun writeEntry(entry: LedgerEntry) = throw UnsupportedOperationException()
            override suspend fun getEntry(id: UUID): LedgerEntry? = backing.getEntry(id)
            override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int = throw UnsupportedOperationException()
            override suspend fun getAllBalances(player: UUID): Map<Material, Int> = backing.getAllBalances(player)
            override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int =
                backing.getRecentAcquisitions(player, material, windowMs)
            override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> =
                backing.getPlayerEntries(player, limit, offset)
            override suspend fun pruneRecentWindows() = backing.pruneRecentWindows()
            override suspend fun markEntityPickup(entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int): PreviousPickup? =
                backing.markEntityPickup(entityUuid, playerUuid, material, amount)
            override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? = backing.getEntityPickup(entityUuid)
            override suspend fun prunePickupHistory(olderThanMs: Long) = backing.prunePickupHistory(olderThanMs)
            override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> = throw UnsupportedOperationException()
            override suspend fun setWorldStock(owner: UUID, material: Material, value: Int) =
                backing.setWorldStock(owner, material, value)
            override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int {
                if (delta > 0) kotlinx.coroutines.delay(1)
                return backing.adjustWorldStock(owner, material, delta)
            }
        }
        val ws = stock(delayedStorage, alerts, threshold = 1)
        val queue = SerialQueue(this)
        repeat(100) {
            queue.enqueue { ws.out(mapOf((alice to block) to 2)) }
            queue.enqueue { ws.back(bob, mapOf((alice to block) to 2), "world 0, 64, 0") }
        }
        // Enqueue a sentinel to ensure all previous tasks finished.
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
        queue.enqueue { done.complete(Unit) }
        done.await()
        assertEquals(0, alerts.size)
        assertEquals(0, backing.adjustWorldStock(alice, block, 0))
    }

    @Test
    fun `seedIfNeeded respects cutoffMs so live entries are not double counted`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        storage.appendBuilt(alice, LedgerAction.CONTAINER_PUT, block, -5, LedgerMetadata())
        val cutoff = System.currentTimeMillis() + 1L
        kotlinx.coroutines.delay(5)
        storage.appendBuilt(alice, LedgerAction.CONTAINER_PUT, block, -7, LedgerMetadata())
        val ws = stock(storage, mutableListOf()).also { it.ready = false }

        ws.seedIfNeeded(setOf(alice), cutoffMs = cutoff)
        assertEquals(5, storage.adjustWorldStock(alice, block, 0))
        assertEquals(true, ws.ready)
    }

    @Test
    fun `seedIfNeeded waits while another server holds the seed lease`() = runBlocking {
        val logger = Logger.getAnonymousLogger()
        val backing = MemoryLedgerStorage(logger)
        backing.appendBuilt(alice, LedgerAction.CONTAINER_PUT, block, -8, LedgerMetadata())
        var calls = 0
        val leased = object : LedgerStorage(logger) {
            override fun close() = backing.close()
            override suspend fun readPlayerTip(player: UUID): ChainTip? = null
            override suspend fun getTip(): ChainTip? = backing.getTip()
            override suspend fun getTrackedPlayers(): Set<UUID> = backing.getTrackedPlayers()
            override suspend fun writeEntry(entry: LedgerEntry) = throw UnsupportedOperationException()
            override suspend fun getEntry(id: UUID): LedgerEntry? = backing.getEntry(id)
            override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int = 0
            override suspend fun getAllBalances(player: UUID): Map<Material, Int> = emptyMap()
            override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int = 0
            override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> =
                backing.getPlayerEntries(player, limit, offset)
            override suspend fun getPlayerEntriesAscending(player: UUID, limit: Long, offset: Long): List<LedgerEntry> =
                backing.getPlayerEntriesAscending(player, limit, offset)
            override suspend fun pruneRecentWindows() {}
            override suspend fun markEntityPickup(entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int): PreviousPickup? = null
            override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? = null
            override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> =
                backing.getPlayerEntriesAscending(player, Long.MAX_VALUE, 0)
            override suspend fun tryClaimWorldStockSeed(leaseSeconds: Long): SeedClaim {
                calls++
                return if (calls < 3) SeedClaim.IN_PROGRESS else SeedClaim.ALREADY_DONE
            }
        }
        val ws = stock(leased, mutableListOf()).also { it.ready = false }
        ws.seedIfNeeded(setOf(alice), pollDelayMs = 1L, maxWaitAttempts = 5)
        assertEquals(3, calls)
        assertEquals(true, ws.ready)
    }
}
