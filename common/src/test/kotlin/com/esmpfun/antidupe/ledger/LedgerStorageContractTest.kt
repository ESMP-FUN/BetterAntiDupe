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
    fun `history still verifies after all of it was pruned, now and after new entries`() = runBlocking {
        val s = store()
        repeat(3) { s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 2, LedgerMetadata()) }
        val everything = System.currentTimeMillis() + 60_000L
        assertEquals(3, s.compactHistory(everything, null).entriesPruned)
        val pruned = s.verifyChainIntegrity(alice)
        assertTrue(pruned.valid, pruned.error)
        assertEquals(6, s.getBalance(alice, Material.DIAMOND_BLOCK))

        s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val grown = s.verifyChainIntegrity(alice)
        assertTrue(grown.valid, grown.error)

        // Pruning again replaces the first checkpoint.
        assertEquals(1, s.compactHistory(everything, null).entriesPruned)
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val again = s.verifyChainIntegrity(alice)
        assertTrue(again.valid, again.error)
        assertEquals(0, s.compactHistory(0L, null).entriesPruned)
    }

    @Test
    fun `pruning part of the history keeps the rest in order behind the checkpoint`() = runBlocking {
        val s = store()
        repeat(2) { s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata()) }
        kotlinx.coroutines.delay(20)
        val cutoff = System.currentTimeMillis()
        kotlinx.coroutines.delay(20)
        val kept = List(2) { s.appendBuilt(alice, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata()) }
        assertEquals(2, s.compactHistory(cutoff, null).entriesPruned)
        val result = s.verifyChainIntegrity(alice)
        assertTrue(result.valid, result.error)
        val newestFirst = s.getPlayerEntries(alice, 10)
        assertEquals(kept.map { it.id }.reversed(), newestFirst.take(2).map { it.id })
        assertEquals(LedgerAction.CHAIN_RESET, newestFirst.last().action)
        assertEquals(3, newestFirst.size)
    }

    @Test
    fun `nothing is deleted when the archive cannot be written`() = runBlocking {
        val s = store()
        repeat(3) { s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata()) }
        val notAFolder = java.io.File.createTempFile("adp-archive", ".txt")
        try {
            assertTrue(runCatching { s.compactHistory(System.currentTimeMillis() + 60_000L, notAFolder) }.isFailure)
            assertEquals(3, s.getPlayerEntries(alice, 10).size)
            assertTrue(s.verifyChainIntegrity(alice).valid)
        } finally {
            notAFolder.delete()
        }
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
        assertTrue(s.getPlayerEntries(alice, limit = -5, offset = 0).isEmpty())
        assertTrue(s.getPlayerEntries(alice, limit = 5, offset = -1).isEmpty())
        assertEquals(2, s.getPlayerEntries(alice, limit = Long.MAX_VALUE, offset = 0).size)
    }

    @Test
    fun `same-millisecond entries paginate newest first`() = runBlocking {
        val s = store()
        val ids = mutableListOf<UUID>()
        repeat(5) { idx ->
            val written = s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata(notes = "burst-$idx"))
            ids.add(written.id)
        }
        val page = s.getPlayerEntries(alice, limit = 5, offset = 0)
        assertEquals(ids.asReversed(), page.map { it.id })
    }

    @Test
    fun `closeAsync completes cleanly and LedgerStorageFactory supports decoupled configs`() = runBlocking {
        val s = store()
        s.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        s.closeAsync()

        val tempDir = kotlin.io.path.createTempDirectory("adp-factory-test").toFile()
        try {
            val mem = LedgerStorageFactory.create(StorageConfig(backend = "MEMORY", dataFolder = tempDir), logger)
            assertEquals("Memory", mem.backendName)
            mem.closeAsync()

            val sqlite = LedgerStorageFactory.create(
                StorageConfig(backend = "SQLITE", dataFolder = tempDir, sqliteLedgerFile = "custom.db"),
                logger
            )
            assertEquals("SQLite", sqlite.backendName)
            assertTrue(File(tempDir, "custom.db").exists())
            sqlite.closeAsync()

            val badPort = runCatching {
                LedgerStorageFactory.create(StorageConfig(backend = "REDIS", dataFolder = tempDir, redisPort = 99999), logger)
            }.exceptionOrNull()
            assertTrue(badPort is IllegalArgumentException)

            val unknown = runCatching {
                LedgerStorageFactory.create(StorageConfig(backend = "ORACLE", dataFolder = tempDir), logger)
            }.exceptionOrNull()
            assertTrue(unknown is IllegalArgumentException)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}

class MemoryLedgerStorageContractTest : LedgerStorageContract() {
    override fun create(): LedgerStorage = MemoryLedgerStorage(logger)

    @Test
    fun `pruneRecentWindows removes empty bucket keys and memory cap rotates behind reset`() = runBlocking {
        val cap = 5
        val s = MemoryLedgerStorage(logger, maxEntriesPerPlayer = cap)
        val p = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        repeat(8) { i ->
            s.appendBuilt(p, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata(notes = "m$i"))
        }
        assertEquals(8, s.getBalance(p, Material.DIAMOND_BLOCK))
        val verify = s.verifyChainIntegrity(p)
        assertTrue(verify.valid, verify.error)
        assertTrue(verify.resetCount >= 1)

        // Write an old entry directly into recent window, prune it, and confirm the key is removed.
        val old = LedgerEntry.create(p, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata(), null)
            .copy(timestamp = System.currentTimeMillis() - LedgerStorage.RECENT_RETENTION_MS - 10_000L)
        val recentField = MemoryLedgerStorage::class.java.getDeclaredField("recent").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val recentMap = recentField.get(s) as java.util.concurrent.ConcurrentHashMap<Pair<UUID, Material>, MutableList<LedgerEntry>>
        recentMap[p to Material.BEACON] = java.util.Collections.synchronizedList(mutableListOf(old))
        assertTrue(recentMap.containsKey(p to Material.BEACON))
        s.pruneRecentWindows()
        assertFalse(recentMap.containsKey(p to Material.BEACON))
    }

    @Test
    fun `error classifiers give specific recovery hints`() {
        val auth = LedgerStorage.classifyRedisError(RuntimeException("WRONGPASS invalid username-password pair"), "redis.local", 6379, 1, false)
        assertTrue(auth.any { it.contains("login", ignoreCase = true) })

        val tls = LedgerStorage.classifyRedisError(RuntimeException("SSLHandshakeException: PKIX path building failed"), "redis.local", 6380, 1, true)
        assertTrue(tls.any { it.contains("TLS", ignoreCase = true) })

        val dns = LedgerStorage.classifyRedisError(java.net.UnknownHostException("no-such-host"), "no-such-host", 6379, 1, false)
        assertTrue(dns.any { it.contains("DNS", ignoreCase = true) || it.contains("look up", ignoreCase = true) })

        val corrupt = LedgerStorage.classifySqliteError(RuntimeException("[SQLITE_CORRUPT] database disk image is malformed"), "/tmp/bad")
        assertTrue(corrupt.any { it.contains("damaged", ignoreCase = true) })

        val full = LedgerStorage.classifySqliteError(RuntimeException("[SQLITE_FULL] no space left on device"), "/tmp/full")
        assertTrue(full.any { it.contains("disk is full", ignoreCase = true) })
    }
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

    @Test
    fun `renamed materials migrate into balances and resolve in pickups`() = runBlocking {
        val player = UUID.fromString("00000000-0000-0000-0000-0000000000e1")
        val entity = UUID.fromString("00000000-0000-0000-0000-0000000000e2")
        val first = store()
        first.close()

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("DELETE FROM ledger_meta WHERE k = 'renamed_materials_migrated'")
                st.execute("INSERT INTO ledger_balance(player, material, balance) VALUES ('$player', 'GRASS', 4)")
                st.execute("INSERT INTO ledger_balance(player, material, balance) VALUES ('$player', 'SHORT_GRASS', 3)")
                st.execute("INSERT INTO world_stock(owner, material, amount) VALUES ('$player', 'SCUTE', 5)")
                st.execute("INSERT INTO pending_enforcement(player, player_name, material, wanted, severity, message_key, created_at) VALUES ('$player', 'Al', 'SCUTE', 2, 'HIGH', 'k', 1)")
                st.execute("INSERT INTO pickup_history(entity_uuid, player_uuid, material, amount, picked_up_at) VALUES ('$entity', '$player', 'SCUTE', 2, ${System.currentTimeMillis()})")
            }
        }

        val reopened = store()
        assertEquals(7, reopened.getBalance(player, Material.SHORT_GRASS))
        assertEquals(mapOf(Material.SHORT_GRASS to 7), reopened.getAllBalances(player))
        assertEquals(5, reopened.adjustWorldStock(player, Material.TURTLE_SCUTE, 0))
        reopened.deletePendingEnforcement(player, Material.TURTLE_SCUTE)
        assertTrue(reopened.getPendingEnforcements(player).isEmpty())
        val pickup = assertNotNull(reopened.getEntityPickup(entity))
        assertEquals(Material.TURTLE_SCUTE, pickup.material)
        assertEquals(2, pickup.amount)
    }

    @Test
    fun `indexes exist and streaming verification handles over 1100 entries with reset`() = runBlocking {
        val s = store()
        val p = UUID.fromString("00000000-0000-0000-0000-0000000000e9")
        val first = s.appendBuilt(p, LedgerAction.PICKUP, Material.BEACON, 1, LedgerMetadata(notes = "pre-reset"))
        s.appendBuilt(p, LedgerAction.CHAIN_RESET, Material.AIR, 0, LedgerMetadata(notes = "mid"))
        repeat(1105) { i ->
            s.appendBuilt(p, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata(notes = "i$i"))
        }

        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("UPDATE ledger_entries SET hash = 'corrupted-before-reset' WHERE id = '${first.id}'")
                val recentPlan = st.executeQuery("EXPLAIN QUERY PLAN DELETE FROM ledger_recent WHERE ts < 100").use { rs ->
                    buildString { while (rs.next()) append(rs.getString(4)).append('\n') }
                }
                assertTrue(recentPlan.contains("idx_recent_ts_only"), "Expected idx_recent_ts_only in plan: $recentPlan")
                val chainPlan = st.executeQuery("EXPLAIN QUERY PLAN SELECT id FROM ledger_entries WHERE player='$p' ORDER BY rowid ASC").use { rs ->
                    buildString { while (rs.next()) append(rs.getString(4)).append('\n') }
                }
                assertTrue(chainPlan.contains("idx_entries_player_rowid") || chainPlan.contains("idx_entries_player_ts"), "Expected player index in plan: $chainPlan")
            }
        }

        val res = s.verifyChainIntegrity(p)
        assertTrue(res.valid, res.error)
        assertEquals(1106, res.entriesVerified)
        assertEquals(1, res.resetCount)
    }

    @Test
    fun `close is idempotent and unreachable redis create cleans up without hanging`() = runBlocking {
        val s = store()
        s.close()
        s.close()

        val err = kotlin.runCatching {
            RedisLedgerStorage.create("127.0.0.1", 1, "bad@pass/word", 0, 1L, logger)
        }.exceptionOrNull()
        assertNotNull(err)
    }

    @Test
    fun `pending enforcement, suspicion records, live backup and checkpoint compaction work`() = runBlocking {
        val s = store()
        val p = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        val now = System.currentTimeMillis()

        // Pending enforcement CRUD
        s.savePendingEnforcement(PendingEnforcement(p, "Alice", Material.DIAMOND_BLOCK, 3, Severity.HIGH, "alerts.entity-dupe", now))
        s.savePendingEnforcement(PendingEnforcement(p, "Alice", Material.DIAMOND_BLOCK, 7, Severity.CRITICAL, "alerts.entity-dupe", now + 1))
        val pending = s.getPendingEnforcements(p)
        assertEquals(1, pending.size)
        assertEquals(7, pending.single().wanted)
        assertEquals(Severity.CRITICAL, pending.single().severity)
        s.savePendingEnforcement(PendingEnforcement(p, "Alice", Material.DIAMOND_BLOCK, 1, Severity.MEDIUM, "alerts.entity-dupe", now + 2))
        assertEquals(Severity.CRITICAL, s.getPendingEnforcements(p).single().severity)
        s.deletePendingEnforcement(p, Material.DIAMOND_BLOCK)
        assertTrue(s.getPendingEnforcements(p).isEmpty())

        // Suspicion CRUD
        val rec = SuspicionRecord(p, floor = 25.0, lastFloorBump = now, confirmed = true, confirmedBy = "Admin", confirmedAt = now, expiresAt = now + 86_400_000L, reason = "caught")
        s.saveSuspicionRecord(rec)
        assertEquals("caught", s.loadSuspicionRecord(p)?.reason)
        assertEquals(1, s.loadAllSuspicionRecords().size)
        s.deleteSuspicionRecord(p)
        assertNull(s.loadSuspicionRecord(p))

        // Live SQLite backup
        val backupFile = File(file.parentFile, "backup-test.db")
        s.appendBuilt(p, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val backupRes = s.backupTo(backupFile)
        assertTrue(backupRes.success, backupRes.error)
        assertTrue(backupFile.isFile && backupRes.sizeBytes > 0L)
        assertTrue(s.backupTo(backupFile).success, "a second backup replaces the first")

        // A backup that fails leaves the previous one alone.
        val before = backupFile.readBytes()
        val inTheWay = File(file.parentFile, "backup-test.db.partial").apply { mkdirs() }
        File(inTheWay, "x").writeText("x")
        assertTrue(!s.backupTo(backupFile).success)
        assertTrue(before.contentEquals(backupFile.readBytes()))
        inTheWay.deleteRecursively()

        // Checkpoint-preserving compaction + archive + idempotency
        val oldTs = 1_000_000L
        s.appendBuilt(p, LedgerAction.PICKUP, Material.BEACON, 2, LedgerMetadata())
        s.appendBuilt(p, LedgerAction.PICKUP, Material.ELYTRA, 1, LedgerMetadata())
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { conn ->
            conn.createStatement().use { st ->
                st.execute("UPDATE ledger_entries SET ts = $oldTs WHERE material IN ('DIAMOND_BLOCK', 'BEACON')")
            }
        }
        val archiveDir = File(file.parentFile, "archives")
        val firstCompact = s.compactHistory(cutoffMs = oldTs + 500L, archiveDir = archiveDir)
        assertEquals(1, firstCompact.playersCompacted)
        assertEquals(2, firstCompact.entriesPruned)
        assertNotNull(firstCompact.archiveFile)
        assertTrue(firstCompact.archiveFile!!.isFile)
        val verified = s.verifyChainIntegrity(p)
        assertTrue(verified.valid, verified.error)

        // Second pass over the same cutoff is idempotent.
        val secondCompact = s.compactHistory(cutoffMs = oldTs + 500L, archiveDir = archiveDir)
        assertEquals(0, secondCompact.entriesPruned)
    }
}
