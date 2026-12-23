package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.coroutineScope
import io.lettuce.core.RedisClient
import org.bukkit.Material
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Needs a Redis on localhost:6379, otherwise every test here is skipped. To run it:
 *   docker run -d --name adp-redis -p 6379:6379 redis:7-alpine
 */
class RedisLedgerStorageIntegrationTest {

    private val host = "localhost"
    private val port = 6379
    private val db = 15                       // kept off db 0 so a dev's real data is untouched
    private val logger: Logger = Logger.getLogger("RedisLedgerStorageIntegrationTest")
    private val stores = mutableListOf<LedgerStorage>()

    /** Null when Redis answers, otherwise why it could not be reached. */
    private fun redisUnreachableReason(): String? = try {
        Socket().use { it.connect(InetSocketAddress(host, port), 200) }
        null
    } catch (e: Exception) { e.toString() }

    private fun newStore(): RedisLedgerStorage = runBlocking {
        RedisLedgerStorage.create(host, port, null, db, 5, logger).also { stores += it }
    }

    @BeforeTest
    fun requireRedis() {
        val reason = redisUnreachableReason()
        org.junit.jupiter.api.Assumptions.assumeTrue(reason == null, "no Redis on $host:$port: $reason")
    }

    @AfterTest
    fun cleanup() {
        stores.forEach { runCatching { it.close() } }
        stores.clear()
        runCatching {
            val client = RedisClient.create("redis://$host:$port/$db")
            try { client.connect().use { it.sync().flushdb() } } finally { client.shutdown() }
        }
    }

    @Test
    fun `a verdict survives writes from a server that does not know it`() = runBlocking {
        val serverA = newStore()
        val serverB = newStore()
        val player = UUID.randomUUID()
        val now = System.currentTimeMillis()
        val verdict = SuspicionRecord(player, 0.0, 0L, confirmed = true, confirmedBy = "Mod", confirmedAt = now, reason = "proof")
        serverA.saveSuspicionRecord(verdict)

        serverB.saveSuspicionRecord(SuspicionRecord(player, floor = 12.5, lastFloorBump = now))
        assertEquals(verdict.copy(floor = 12.5, lastFloorBump = now), serverA.loadSuspicionRecord(player))
        serverB.deleteFadedSuspicionRecord(player)
        assertEquals("proof", serverA.loadSuspicionRecord(player)?.reason)

        // One that has ended no longer holds, and staff can always clear.
        serverA.saveSuspicionRecord(verdict.copy(expiresAt = now - 1))
        serverB.saveSuspicionRecord(SuspicionRecord(player, floor = 5.0, lastFloorBump = now))
        assertEquals(false, serverA.loadSuspicionRecord(player)?.confirmed)
        serverB.deleteFadedSuspicionRecord(player)
        assertEquals(null, serverA.loadSuspicionRecord(player))
        serverA.saveSuspicionRecord(verdict)
        serverB.deleteSuspicionRecord(player)
        assertEquals(null, serverA.loadSuspicionRecord(player))
    }

    @Test
    fun `verifying a chain while another server writes to it does not report a break`() = runBlocking {
        val writer = newStore()
        val reader = newStore()
        val player = UUID.randomUUID()
        val writing = launch(Dispatchers.IO) {
            repeat(300) { writer.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata()) }
        }
        val checking = async(Dispatchers.IO) {
            while (writing.isActive) {
                val result = reader.verifyChainIntegrity(player)
                if (!result.valid) return@async result.error
            }
            null
        }
        assertEquals(null, checking.await())
        writing.join()
    }

    @Test
    fun `servers sharing Redis agree on one mark signing key`() = runBlocking {
        val a = newStore()
        val b = newStore()
        val first = a.sharedSecret("mark-signing-key", "from-a")
        val second = b.sharedSecret("mark-signing-key", "from-b")
        assertEquals("from-a", first)
        assertEquals("from-a", second)
    }

    @Test
    fun `balances written before the index existed are still found`() = runBlocking {
        val store = newStore()
        val player = UUID.randomUUID()
        store.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
        store.appendBuilt(player, LedgerAction.PICKUP, Material.NETHERITE_INGOT, 2, LedgerMetadata())
        val client = RedisClient.create("redis://$host:$port/$db")
        try { client.connect().use { it.sync().del("ledger:balance-index:$player") } } finally { client.shutdown() }
        val expected = mapOf(Material.DIAMOND_BLOCK to 3, Material.NETHERITE_INGOT to 2)
        assertEquals(expected, store.getAllBalances(player))
        store.appendBuilt(player, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata())
        assertEquals(expected + (Material.BEACON to 1), store.getAllBalances(player))
    }

    @Test
    fun `world stock is shared between servers and can be reset`() = runBlocking {
        val serverA = newStore()
        val serverB = newStore()
        val owner = UUID.randomUUID()
        serverA.adjustWorldStock(owner, Material.DIAMOND_BLOCK, 10)
        assertEquals(4, serverB.adjustWorldStock(owner, Material.DIAMOND_BLOCK, -6))
        serverB.setWorldStock(owner, Material.DIAMOND_BLOCK, 0)
        assertEquals(0, serverA.adjustWorldStock(owner, Material.DIAMOND_BLOCK, 0))
    }

    @Test
    fun `two servers baselining the same new player credit it once`() = runBlocking {
        val serverA = JoinBaseline(newStore())
        val serverB = JoinBaseline(newStore())
        val player = UUID.randomUUID()
        val snapshot: suspend () -> Map<Material, Int> = { kotlinx.coroutines.delay(50); mapOf(Material.DIAMOND_BLOCK to 10) }

        val results = coroutineScope {
            val scope = this
            listOf(serverA, serverB, serverA, serverB).map { server ->
                scope.async(Dispatchers.IO) { server.run(player, snapshot) }
            }.map { it.await() }
        }

        assertEquals(1, results.count { it })
        assertEquals(10, stores.first().getBalance(player, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `concurrent appends across players keep every chain intact`() = runBlocking {
        val store = newStore()
        val players = List(6) { UUID.randomUUID() }
        val perPlayer = 15

        coroutineScope {
            players.forEach { p ->
                repeat(perPlayer) {
                    launch(Dispatchers.Default) {
                        store.appendBuilt(p, LedgerAction.PICKUP, Material.DIAMOND, 1, LedgerMetadata())
                    }
                }
            }
        }

        players.forEach { p ->
            val result = store.verifyChainIntegrity(p)
            assertTrue(result.valid, "chain for $p reported invalid: ${result.error}")
            assertEquals(perPlayer, result.entriesVerified, "wrong entry count for $p")
        }
    }

    @Test
    fun `a balance written by one client is visible to another`() = runBlocking {
        val writer = newStore()
        val reader = newStore()
        val player = UUID.randomUUID()

        writer.appendBuilt(player, LedgerAction.PICKUP, Material.EMERALD, 10, LedgerMetadata())
        assertEquals(10, reader.getBalance(player, Material.EMERALD), "second client did not see the first write")

        writer.appendBuilt(player, LedgerAction.PICKUP, Material.EMERALD, 5, LedgerMetadata())
        assertEquals(15, reader.getBalance(player, Material.EMERALD), "second client served a stale cached balance")
    }

    @Test
    fun `two servers appending for the same player keep the hash chain intact`() = runBlocking {
        val serverA = newStore()
        val serverB = newStore()
        val player = UUID.randomUUID()
        val perServer = 12

        coroutineScope {
            repeat(perServer) {
                launch(Dispatchers.IO) {
                    serverA.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND, 1, LedgerMetadata())
                }
                launch(Dispatchers.IO) {
                    serverB.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND, 1, LedgerMetadata())
                }
            }
        }

        val result = serverA.verifyChainIntegrity(player)
        assertTrue(result.valid, "chain for $player forked across servers: ${result.error}")
        assertEquals(perServer * 2, result.entriesVerified)
        assertEquals(perServer * 2, serverB.getBalance(player, Material.DIAMOND))
    }

    @Test
    fun `four writers persist every movement even under sustained contention`() = runBlocking {
        val clients = List(4) { newStore() }
        val player = UUID.randomUUID()
        val attempts = 100
        kotlinx.coroutines.withTimeout(60_000) {
            coroutineScope {
                clients.forEach { client ->
                    launch(Dispatchers.IO) {
                        repeat(attempts) {
                            client.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND, 1, LedgerMetadata())
                        }
                    }
                }
            }
        }
        val expected = attempts * clients.size
        val reader = clients.first()
        val result = reader.verifyChainIntegrity(player)
        assertTrue(result.valid, result.error)
        assertEquals(expected, result.entriesVerified)
        assertEquals(expected, reader.getPlayerEntries(player, expected.toLong(), 0).distinctBy { it.id }.size)
        assertEquals(expected, reader.getBalance(player, Material.DIAMOND))
    }
}

/** The shared storage rules, on Redis. Skipped like the tests above when no Redis is running. */
class RedisLedgerStorageContractTest : LedgerStorageContract() {
    private val host = "localhost"
    private val port = 6379
    private val db = 15

    override fun create(): LedgerStorage = runBlocking { RedisLedgerStorage.create(host, port, null, db, 5, logger) }

    @BeforeTest
    fun requireRedis() {
        val reachable = runCatching { Socket().use { it.connect(InetSocketAddress(host, port), 200) } }.isSuccess
        org.junit.jupiter.api.Assumptions.assumeTrue(reachable, "no Redis on $host:$port")
    }

    @AfterTest
    fun flush() {
        runCatching {
            val client = RedisClient.create("redis://$host:$port/$db")
            try { client.connect().use { it.sync().flushdb() } } finally { client.shutdown() }
        }
    }
}
