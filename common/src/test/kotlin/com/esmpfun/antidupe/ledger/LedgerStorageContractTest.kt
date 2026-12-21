package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import java.io.File
import java.sql.DriverManager
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What every storage backend must do the same way. Redis runs these in its integration test. */
abstract class LedgerStorageContract {

    protected val logger: Logger = Logger.getLogger("LedgerStorageContract")
    private val opened = mutableListOf<LedgerStorage>()

    protected abstract fun create(): LedgerStorage

    protected fun store(): LedgerStorage = create().also { opened += it }

    @AfterTest
    fun closeStores() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    private val alice = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
    private val bob = UUID.fromString("00000000-0000-0000-0000-0000000000b2")

    @Test
    fun `balances add up per player and material`() = runBlocking {
        val s = store()
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 10, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.CONTAINER_PUT, Material.DIAMOND_BLOCK, -4, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.NETHERITE_INGOT, 2, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.DROP, Material.NETHERITE_INGOT, -2, LedgerMetadata())
        s.appendBuilt(bob, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
        assertEquals(6, s.getBalance(alice, Material.DIAMOND_BLOCK))
        assertEquals(3, s.getBalance(bob, Material.DIAMOND_BLOCK))
        assertEquals(mapOf(Material.DIAMOND_BLOCK to 6, Material.BEACON to 1), s.getAllBalances(alice))
        assertTrue(s.getTrackedPlayers().containsAll(setOf(alice, bob)))
    }

    @Test
    fun `entries come back with their details and pages`() = runBlocking {
        val s = store()
        val first = s.appendBuilt(alice, LedgerAction.CONTAINER_TAKE, Material.DIAMOND_BLOCK, 5,
            LedgerMetadata(worldName = "world", x = 1.0, y = 64.0, z = -3.0, relatedPlayer = bob, notes = "TEST"))
        repeat(4) { s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata()) }
        val read = assertNotNull(s.getEntry(first.id))
        assertEquals(first.hash, read.hash)
        assertEquals(bob, read.metadata.relatedPlayer)
        assertEquals("TEST", read.metadata.notes)
        assertEquals(5, s.getPlayerEntries(alice).size)
        assertEquals(2, s.getPlayerEntries(alice, limit = 2).size)
        assertEquals(1, s.getPlayerEntries(alice, limit = 2, offset = 4).size)
    }

    @Test
    fun `a player's chain verifies after many writes`() = runBlocking {
        val s = store()
        repeat(20) { i ->
            s.appendBuilt(alice, if (i % 2 == 0) LedgerAction.PICKUP else LedgerAction.DROP,
                Material.DIAMOND_BLOCK, if (i % 2 == 0) 2 else -1, LedgerMetadata(notes = "n$i"))
        }
        val result = s.verifyChainIntegrity(alice)
        assertTrue(result.valid, result.error)
        assertEquals(20, result.entriesVerified)
    }

    @Test
    fun `only real acquisitions count toward the rate`() = runBlocking {
        val s = store()
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 4, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.CONTAINER_TAKE, Material.DIAMOND_BLOCK, 64, LedgerMetadata())
        s.appendBuilt(alice, LedgerAction.DROP, Material.DIAMOND_BLOCK, -2, LedgerMetadata())
        assertEquals(4, s.getRecentAcquisitions(alice, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `an item entity picked up twice is reported the second time`() = runBlocking {
        val s = store()
        val entity = UUID.randomUUID()
        assertNull(s.markEntityPickup(entity, alice, Material.DIAMOND_BLOCK, 64))
        val again = assertNotNull(s.markEntityPickup(entity, bob, Material.DIAMOND_BLOCK, 64))
        assertEquals(alice, again.playerUuid)
        assertEquals(64, again.amount)
    }

    @Test
    fun `world stock adds up and can be reset`() = runBlocking {
        val s = store()
        assertEquals(10, s.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 10))
        assertEquals(4, s.adjustWorldStock(alice, Material.DIAMOND_BLOCK, -6))
        s.setWorldStock(alice, Material.DIAMOND_BLOCK, 0)
        assertEquals(0, s.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0))
    }

    @Test
    fun `atomic drawDown and consume world stock work consistently`() = runBlocking {
        val s = store()
        s.setWorldStock(alice, Material.DIAMOND_BLOCK, 4)
        assertEquals(4, s.drawDownWorldStock(alice, Material.DIAMOND_BLOCK, 10))
        assertEquals(0, s.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0))
        assertEquals(0, s.consumeWorldStock(alice, Material.DIAMOND_BLOCK, 2, threshold = 5, ready = true))
        assertEquals(5, s.consumeWorldStock(alice, Material.DIAMOND_BLOCK, 3, threshold = 5, ready = true))
        assertEquals(0, s.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0))
    }

    @Test
    fun `getBalances and ascending pagination respect bounds`() = runBlocking {
        val s = store()
        val e1 = s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 2, LedgerMetadata(notes = "1"))
        val e2 = s.appendBuilt(alice, LedgerAction.PICKUP, Material.BEACON, 3, LedgerMetadata(notes = "2"))
        val batch = s.getBalances(alice, listOf(Material.DIAMOND_BLOCK, Material.BEACON, Material.ELYTRA))
        assertEquals(mapOf(Material.DIAMOND_BLOCK to 2, Material.BEACON to 3, Material.ELYTRA to 0), batch)
        assertEquals(listOf(e1.id, e2.id), s.getPlayerEntriesAscending(alice, limit = 10, offset = 0).map { it.id })
        assertTrue(s.getPlayerEntries(alice, limit = 0, offset = 0).isEmpty())
    }
}

class MemoryLedgerStorageContractTest : LedgerStorageContract() {
    override fun create(): LedgerStorage = MemoryLedgerStorage(logger)
}

class SqliteLedgerStorageContractTest : LedgerStorageContract() {
    private val dir: File = kotlin.io.path.createTempDirectory("adp-sqlite").toFile()
    private val file = File(dir, "ledger.db")

    override fun create(): LedgerStorage = runBlocking { SqliteLedgerStorage.open(file, logger) }

    @AfterTest
    fun deleteFiles() {
        dir.deleteRecursively()
    }

    @Test
    fun `records survive closing and reopening the file`() = runBlocking {
        val player = UUID.fromString("00000000-0000-0000-0000-0000000000c3")
        val first = store()
        repeat(5) { first.appendBuilt(player, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata()) }
        first.close()
        val reopened = store()
        assertEquals(5, reopened.getBalance(player, Material.BEACON))
        reopened.appendBuilt(player, LedgerAction.DROP, Material.BEACON, -1, LedgerMetadata())
        val result = reopened.verifyChainIntegrity(player)
        assertTrue(result.valid, result.error)
        assertEquals(6, result.entriesVerified)
    }

    @Test
    fun `head truncation, tail truncation, and chain reset are reported by verification`() = runBlocking {
        val s = store()
        val pHead = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
        val pTail = UUID.fromString("00000000-0000-0000-0000-0000000000d2")
        val pReset = UUID.fromString("00000000-0000-0000-0000-0000000000d3")

        val h1 = s.appendBuilt(pHead, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        s.appendBuilt(pHead, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        s.appendBuilt(pHead, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())

        s.appendBuilt(pTail, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        val t2 = s.appendBuilt(pTail, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())

        s.appendBuilt(pReset, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        s.appendBuilt(pReset, LedgerAction.CHAIN_RESET, Material.AIR, 0, LedgerMetadata(notes = "manual reset"))
        s.appendBuilt(pReset, LedgerAction.PICKUP, Material.BEACON, 2, LedgerMetadata())

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.prepareStatement("DELETE FROM ledger_entries WHERE id = ?").use { ps ->
                ps.setString(1, h1.id.toString())
                ps.executeUpdate()
                ps.setString(1, t2.id.toString())
                ps.executeUpdate()
            }
        }

        val headRes = s.verifyChainIntegrity(pHead)
        assertFalse(headRes.valid)

        val tailRes = s.verifyChainIntegrity(pTail)
        assertFalse(tailRes.valid)

        val resetRes = s.verifyChainIntegrity(pReset)
        assertTrue(resetRes.valid, resetRes.error)
        assertEquals(1, resetRes.resetCount)
    }
}
