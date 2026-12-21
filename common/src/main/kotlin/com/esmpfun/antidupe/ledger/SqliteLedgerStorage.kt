package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.bukkit.Material
import org.bukkit.plugin.java.JavaPlugin
import java.sql.Connection
import java.sql.DriverManager
import java.util.Properties
import java.util.UUID
import java.util.logging.Logger

class SqliteLedgerStorage private constructor(
    private val conn: Connection,
    logger: Logger
) : LedgerStorage(logger) {

    override val backendName: String = "SQLite"

    /**
     * One thread for all SQLite access. The per-player append mutex leaves different players'
     * writes concurrent, and those would interleave autoCommit and commit on this single shared
     * connection, cross-committing each other's half-finished transactions.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val db: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    companion object {
        private const val VERIFY_BATCH_SIZE = 1000
        private const val CLOSE_TIMEOUT_MS = 2_000L

        suspend fun create(plugin: JavaPlugin, logger: Logger): SqliteLedgerStorage {
            val name = plugin.config.getString("storage.sqlite_ledger_file", "ledger.db") ?: "ledger.db"
            return open(java.io.File(plugin.dataFolder, name), logger)
        }

        suspend fun open(path: java.io.File, logger: Logger): SqliteLedgerStorage = withContext(Dispatchers.IO) {
            val dir = path.absoluteFile.parentFile.also { if (!it.exists()) it.mkdirs() }
            // The driver unpacks its native library to a temp directory and loads it from
            // there. Shared hosts often mount /tmp noexec or full, which surfaces as a
            // "no native library found" error naming a path that is actually inside the jar.
            // The data folder is always writable, so point the driver at it unless the owner
            // set the property themselves.
            if (System.getProperty("org.sqlite.tmpdir") == null) {
                val nativeDir = java.io.File(dir, "native").also { it.mkdirs() }
                if (nativeDir.isDirectory && nativeDir.canWrite()) {
                    System.setProperty("org.sqlite.tmpdir", nativeDir.absolutePath)
                } else {
                    logger.warning("[Ledger] Could not use ${nativeDir.absolutePath} for SQLite temporary files; leaving default temp folder.")
                }
            }
            Class.forName("org.sqlite.JDBC")
            val props = Properties().apply {
                setProperty("transaction_mode", "IMMEDIATE")
            }
            val c = DriverManager.getConnection("jdbc:sqlite:${path.absolutePath}", props)
            try {
                c.autoCommit = true
                c.createStatement().use { st ->
                    // A backup tool or a DB browser reading the file must not make a write fail at once.
                    st.execute("PRAGMA busy_timeout=5000")
                    // Only takes effect when creating a new database; lets later prunes reclaim disk pages.
                    runCatching { st.execute("PRAGMA auto_vacuum = INCREMENTAL") }
                    enableWriteAheadLog(st, logger)
                    runCatching { st.execute("PRAGMA journal_size_limit=67108864") }
                    st.execute("PRAGMA synchronous=NORMAL")
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_entries (
                            id TEXT PRIMARY KEY,
                            player TEXT NOT NULL,
                            ts INTEGER NOT NULL,
                            action TEXT NOT NULL,
                            material TEXT NOT NULL,
                            quantity INTEGER NOT NULL,
                            prev_hash TEXT,
                            hash TEXT NOT NULL,
                            metadata TEXT NOT NULL
                        )
                    """.trimIndent())
                    st.execute("CREATE INDEX IF NOT EXISTS idx_entries_player_ts ON ledger_entries(player, ts)")
                    st.execute("CREATE INDEX IF NOT EXISTS idx_entries_player_rowid ON ledger_entries(player)")
                    st.execute("CREATE INDEX IF NOT EXISTS idx_entries_ts ON ledger_entries(ts)")
                    // A new table name, so older databases keep their incompatible global-tip table
                    // instead of colliding with this one.
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_player_tip (
                            player TEXT PRIMARY KEY,
                            last_entry_id TEXT NOT NULL,
                            last_hash TEXT NOT NULL,
                            ts INTEGER NOT NULL
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_global_tip (
                            k INTEGER PRIMARY KEY CHECK (k=0),
                            last_entry_id TEXT NOT NULL,
                            last_hash TEXT NOT NULL,
                            ts INTEGER NOT NULL
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_balance (
                            player TEXT NOT NULL,
                            material TEXT NOT NULL,
                            balance INTEGER NOT NULL DEFAULT 0,
                            PRIMARY KEY (player, material)
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_recent (
                            player TEXT NOT NULL,
                            material TEXT NOT NULL,
                            entry_id TEXT NOT NULL,
                            ts INTEGER NOT NULL,
                            qty INTEGER NOT NULL,
                            PRIMARY KEY (player, material, entry_id)
                        )
                    """.trimIndent())
                    st.execute("CREATE INDEX IF NOT EXISTS idx_recent_ts ON ledger_recent(player, material, ts)")
                    st.execute("CREATE INDEX IF NOT EXISTS idx_recent_ts_only ON ledger_recent(ts)")
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS pickup_history (
                            entity_uuid TEXT PRIMARY KEY,
                            player_uuid TEXT NOT NULL,
                            material TEXT NOT NULL,
                            amount INTEGER NOT NULL,
                            picked_up_at INTEGER NOT NULL
                        )
                    """.trimIndent())
                    st.execute("CREATE INDEX IF NOT EXISTS idx_pickup_ts ON pickup_history(picked_up_at)")
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS world_stock (
                            owner TEXT NOT NULL,
                            material TEXT NOT NULL,
                            amount INTEGER NOT NULL DEFAULT 0,
                            PRIMARY KEY (owner, material)
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS ledger_meta (
                            k TEXT PRIMARY KEY,
                            v TEXT NOT NULL
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS pending_enforcement (
                            player TEXT NOT NULL,
                            player_name TEXT NOT NULL,
                            material TEXT NOT NULL,
                            wanted INTEGER NOT NULL,
                            severity TEXT NOT NULL,
                            message_key TEXT NOT NULL,
                            created_at INTEGER NOT NULL,
                            PRIMARY KEY (player, material)
                        )
                    """.trimIndent())
                    st.execute("""
                        CREATE TABLE IF NOT EXISTS player_suspicion (
                            player TEXT PRIMARY KEY,
                            floor REAL NOT NULL DEFAULT 0,
                            last_floor_bump INTEGER NOT NULL DEFAULT 0,
                            confirmed INTEGER NOT NULL DEFAULT 0,
                            confirmed_by TEXT,
                            confirmed_at INTEGER NOT NULL DEFAULT 0,
                            expires_at INTEGER NOT NULL DEFAULT 0,
                            reason TEXT
                        )
                    """.trimIndent())

                    // SQLite has no ADD COLUMN IF NOT EXISTS, so look first. Rows written before
                    // hash version 2 default to 1: hashes that did not cover the metadata.
                    val hasHashVersion = st.executeQuery("PRAGMA table_info(ledger_entries)").use { rs ->
                        generateSequence { if (rs.next()) rs.getString("name") else null }.any { it == "hash_version" }
                    }
                    if (!hasHashVersion) {
                        st.execute("ALTER TABLE ledger_entries ADD COLUMN hash_version INTEGER NOT NULL DEFAULT 1")
                        logger.info("[Ledger] Added hash_version to ledger_entries (existing rows keep version 1)")
                    }
                }
                migrateRenamedMaterials(c, logger)
                logger.info("[Ledger] Connected to SQLite at ${path.name}")
                SqliteLedgerStorage(c, logger)
            } catch (t: Throwable) {
                runCatching { c.close() }
                throw t
            }
        }

        /**
         * Merges pre-rename keys (for example GRASS into SHORT_GRASS) in balance and world_stock
         * tables so lookups under the current Material name keep finding them. ledger_entries is
         * never rewritten so historical hashes stay verifiable via materialRaw.
         */
        private fun migrateRenamedMaterials(conn: Connection, logger: Logger) {
            val renames = LedgerEntry.renamedMaterialMap()
            if (renames.isEmpty()) return
            val signature = renames.entries.sortedBy { it.key }.joinToString(",") { "${it.key}=${it.value}" }
            val current = conn.prepareStatement("SELECT v FROM ledger_meta WHERE k='renamed_materials_migrated'").use { st ->
                st.executeQuery().use { rs -> if (rs.next()) rs.getString(1) else null }
            }
            if (current == signature) return

            var primary: Throwable? = null
            var movedRows = 0
            conn.autoCommit = false
            try {
                for ((oldName, newName) in renames) {
                    if (runCatching { Material.valueOf(newName) }.getOrNull() == null) continue
                    conn.prepareStatement(
                        "INSERT INTO ledger_balance(player, material, balance) " +
                            "SELECT player, ?, balance FROM ledger_balance WHERE material=? " +
                            "ON CONFLICT(player, material) DO UPDATE SET balance = balance + excluded.balance"
                    ).use { st ->
                        st.setString(1, newName)
                        st.setString(2, oldName)
                        movedRows += st.executeUpdate()
                    }
                    conn.prepareStatement("DELETE FROM ledger_balance WHERE material=?").use { st ->
                        st.setString(1, oldName)
                        st.executeUpdate()
                    }
                    conn.prepareStatement(
                        "INSERT INTO world_stock(owner, material, amount) " +
                            "SELECT owner, ?, amount FROM world_stock WHERE material=? " +
                            "ON CONFLICT(owner, material) DO UPDATE SET amount = amount + excluded.amount"
                    ).use { st ->
                        st.setString(1, newName)
                        st.setString(2, oldName)
                        movedRows += st.executeUpdate()
                    }
                    conn.prepareStatement("DELETE FROM world_stock WHERE material=?").use { st ->
                        st.setString(1, oldName)
                        st.executeUpdate()
                    }
                }
                conn.prepareStatement(
                    "INSERT INTO ledger_meta(k, v) VALUES('renamed_materials_migrated', ?) " +
                        "ON CONFLICT(k) DO UPDATE SET v = excluded.v"
                ).use { st ->
                    st.setString(1, signature)
                    st.executeUpdate()
                }
                conn.commit()
            } catch (t: Throwable) {
                primary = t
                runCatching { conn.rollback() }.onFailure { t.addSuppressed(it) }
                throw t
            } finally {
                val reset = runCatching { conn.autoCommit = true }
                reset.onFailure { err ->
                    if (primary != null) primary.addSuppressed(err) else throw err
                }
            }
            if (movedRows > 0) {
                logger.info("[Ledger] Migrated $movedRows renamed-material row(s) in SQLite balances and world stock.")
            }
        }

        /**
         * Write-ahead logging needs a shared-memory file the database can memory-map and grow.
         * Network storage (NFS, SMB) and some container mounts cannot do that, and a full disk
         * breaks it too, so fall back to the slower journal instead of failing to start.
         */
        private fun enableWriteAheadLog(st: java.sql.Statement, logger: Logger) {
            val mode = try {
                st.executeQuery("PRAGMA journal_mode=WAL").use { rs ->
                    if (rs.next()) rs.getString(1)?.lowercase() else null
                }
            } catch (e: java.sql.SQLException) {
                logger.warning("[Ledger] Could not turn on the faster saving mode: ${e.message}")
                null
            }
            if (mode == "wal") return

            logger.warning("[Ledger] This server's storage does not support the faster way of saving the ledger.")
            logger.warning("[Ledger] Switching to the slower, safe way. Nothing is lost and no setting needs changing.")
            logger.warning("[Ledger] This usually means the plugin folder is on network storage, or the disk is full.")
            try {
                st.execute("PRAGMA journal_mode=DELETE")
            } catch (e: java.sql.SQLException) {
                logger.warning("[Ledger] Could not switch saving modes either: ${e.message}")
            }
        }
    }

    private inline fun <T> inTransaction(block: () -> T): T {
        var primary: Throwable? = null
        conn.autoCommit = false
        return try {
            val result = block()
            conn.commit()
            result
        } catch (t: Throwable) {
            primary = t
            runCatching { conn.rollback() }.onFailure { t.addSuppressed(it) }
            throw t
        } finally {
            val reset = runCatching { conn.autoCommit = true }
            reset.onFailure { err ->
                if (primary != null) primary.addSuppressed(err) else throw err
            }
        }
    }

    override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                "ON CONFLICT(owner, material) DO UPDATE SET amount = amount + excluded.amount " +
                "RETURNING amount"
        ).use { st ->
            st.setString(1, owner.toString()); st.setString(2, material.name); st.setInt(3, delta)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    override suspend fun setWorldStock(owner: UUID, material: Material, value: Int): Unit = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                "ON CONFLICT(owner, material) DO UPDATE SET amount = excluded.amount"
        ).use { st ->
            st.setString(1, owner.toString()); st.setString(2, material.name); st.setInt(3, value)
            st.executeUpdate()
        }
    }

    override suspend fun drawDownWorldStock(owner: UUID, material: Material, amount: Int): Int = withContext(db) {
        if (amount <= 0) return@withContext 0
        inTransaction {
            val current = conn.prepareStatement("SELECT amount FROM world_stock WHERE owner=? AND material=?").use { st ->
                st.setString(1, owner.toString())
                st.setString(2, material.name)
                st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            if (current <= 0) return@inTransaction 0
            val drawn = minOf(current, amount)
            conn.prepareStatement("UPDATE world_stock SET amount=? WHERE owner=? AND material=?").use { st ->
                st.setInt(1, current - drawn)
                st.setString(2, owner.toString())
                st.setString(3, material.name)
                st.executeUpdate()
            }
            drawn
        }
    }

    override suspend fun consumeWorldStock(
        owner: UUID,
        material: Material,
        amount: Int,
        threshold: Int,
        ready: Boolean
    ): Int = withContext(db) {
        if (amount <= 0) return@withContext 0
        val safeThreshold = threshold.coerceAtLeast(1)
        inTransaction {
            val left = conn.prepareStatement(
                "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                    "ON CONFLICT(owner, material) DO UPDATE SET amount = amount + excluded.amount " +
                    "RETURNING amount"
            ).use { st ->
                st.setString(1, owner.toString())
                st.setString(2, material.name)
                st.setInt(3, -amount)
                st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            var reported = 0
            if (left < 0) {
                if (!ready) {
                    resetWorldStockLocked(owner, material)
                } else {
                    val deficit = -left
                    if (deficit >= safeThreshold) {
                        resetWorldStockLocked(owner, material)
                        reported = deficit
                    }
                }
            }
            reported
        }
    }

    private fun resetWorldStockLocked(owner: UUID, material: Material) {
        conn.prepareStatement(
            "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, 0) " +
                "ON CONFLICT(owner, material) DO UPDATE SET amount = 0"
        ).use { st ->
            st.setString(1, owner.toString())
            st.setString(2, material.name)
            st.executeUpdate()
        }
    }

    override suspend fun tryClaimWorldStockSeed(leaseSeconds: Long): SeedClaim = withContext(db) {
        inTransaction {
            val progress = readWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE)
            if (progress == 2) return@inTransaction SeedClaim.ALREADY_DONE
            val legacyClaim = readWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR)
            if (legacyClaim >= 1 && progress == 0) {
                upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 2)
                return@inTransaction SeedClaim.ALREADY_DONE
            }
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR, 1)
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 1)
            SeedClaim.CLAIMED
        }
    }

    override suspend fun completeWorldStockSeed(): Unit = withContext(db) {
        inTransaction {
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR, 1)
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 2)
        }
    }

    private fun readWorldStockLocked(owner: UUID, material: Material): Int =
        conn.prepareStatement("SELECT amount FROM world_stock WHERE owner=? AND material=?").use { st ->
            st.setString(1, owner.toString())
            st.setString(2, material.name)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun upsertWorldStockLocked(owner: UUID, material: Material, value: Int) {
        conn.prepareStatement(
            "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                "ON CONFLICT(owner, material) DO UPDATE SET amount = excluded.amount"
        ).use { st ->
            st.setString(1, owner.toString())
            st.setString(2, material.name)
            st.setInt(3, value)
            st.executeUpdate()
        }
    }

    override suspend fun isLegacyChainMigrationDone(): Boolean = withContext(db) {
        conn.prepareStatement("SELECT v FROM ledger_meta WHERE k='legacy_chain_migrated'").use { st ->
            st.executeQuery().use { rs -> rs.next() && rs.getString(1) == "1" }
        }
    }

    override suspend fun markLegacyChainMigrationDone(): Unit = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO ledger_meta(k, v) VALUES('legacy_chain_migrated', '1') " +
                "ON CONFLICT(k) DO UPDATE SET v = '1'"
        ).use { st -> st.executeUpdate() }
    }

    private fun closeLocked() {
        if (conn.isClosed) return
        runCatching {
            conn.createStatement().use { st ->
                runCatching { st.execute("PRAGMA optimize") }
                runCatching { st.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
            }
        }
        conn.close()
    }

    override fun close() {
        try {
            val closedOnDb = runBlocking {
                withTimeoutOrNull(CLOSE_TIMEOUT_MS) {
                    withContext(db) {
                        closeLocked()
                        true
                    }
                }
            } == true
            if (!closedOnDb && !conn.isClosed) {
                logger.warning("[Ledger] SQLite shutdown wait timed out; closing connection directly.")
                conn.close()
            }
        } catch (e: Exception) {
            logger.warning("[Ledger] SQLite close: ${e.message}")
        }
    }

    override suspend fun writeEntry(entry: LedgerEntry) = withContext(db) {
        inTransaction {
            conn.prepareStatement("""
                INSERT INTO ledger_entries(id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent()).use { st ->
                st.setString(1, entry.id.toString())
                st.setString(2, entry.player.toString())
                st.setLong(3, entry.timestamp)
                st.setString(4, entry.actionRaw ?: entry.action.name)
                // The original name, so re-persisting an entry whose material was renamed since
                // never rewrites history to the remapped or AIR name.
                st.setString(5, entry.materialRaw ?: entry.material.name)
                st.setInt(6, entry.quantity)
                st.setString(7, entry.prevHash)
                st.setString(8, entry.hash)
                st.setString(9, entry.metadata.toJsonObject().toString())
                st.setInt(10, entry.hashVersion)
                st.executeUpdate()
            }
            conn.prepareStatement(
                "INSERT INTO ledger_player_tip(player, last_entry_id, last_hash, ts) VALUES (?, ?, ?, ?) " +
                "ON CONFLICT(player) DO UPDATE SET last_entry_id=excluded.last_entry_id, last_hash=excluded.last_hash, ts=excluded.ts"
            ).use { st ->
                st.setString(1, entry.player.toString())
                st.setString(2, entry.id.toString())
                st.setString(3, entry.hash)
                st.setLong(4, entry.timestamp)
                st.executeUpdate()
            }
            conn.prepareStatement(
                "INSERT INTO ledger_global_tip(k, last_entry_id, last_hash, ts) VALUES (0, ?, ?, ?) " +
                "ON CONFLICT(k) DO UPDATE SET last_entry_id=excluded.last_entry_id, last_hash=excluded.last_hash, ts=excluded.ts"
            ).use { st ->
                st.setString(1, entry.id.toString())
                st.setString(2, entry.hash)
                st.setLong(3, entry.timestamp)
                st.executeUpdate()
            }
            conn.prepareStatement(
                "INSERT INTO ledger_balance(player, material, balance) VALUES (?, ?, ?) " +
                "ON CONFLICT(player, material) DO UPDATE SET balance = balance + excluded.balance"
            ).use { st ->
                st.setString(1, entry.player.toString())
                st.setString(2, entry.material.name)
                st.setInt(3, entry.quantity)
                st.executeUpdate()
            }
            if (countsTowardRate(entry)) {
                conn.prepareStatement(
                    "INSERT OR REPLACE INTO ledger_recent(player, material, entry_id, ts, qty) VALUES (?, ?, ?, ?, ?)"
                ).use { st ->
                    st.setString(1, entry.player.toString())
                    st.setString(2, entry.material.name)
                    st.setString(3, entry.id.toString())
                    st.setLong(4, entry.timestamp)
                    st.setInt(5, entry.quantity)
                    st.executeUpdate()
                }
            }
        }
    }

    override suspend fun readPlayerTip(player: UUID): ChainTip? = withContext(db) {
        conn.prepareStatement("SELECT last_entry_id, last_hash, ts FROM ledger_player_tip WHERE player=?").use { st ->
            st.setString(1, player.toString())
            st.executeQuery().use { rs ->
                if (!rs.next()) null
                else ChainTip(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3))
            }
        }
    }

    override suspend fun getTip(): ChainTip? = withContext(db) {
        conn.createStatement().use { st ->
            st.executeQuery("SELECT last_entry_id, last_hash, ts FROM ledger_global_tip WHERE k=0").use { rs ->
                if (!rs.next()) null
                else ChainTip(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3))
            }
        }
    }

    override suspend fun getTrackedPlayers(): Set<UUID> = withContext(db) {
        val out = mutableSetOf<UUID>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT DISTINCT player FROM ledger_entries").use { rs ->
                while (rs.next()) {
                    try { out.add(UUID.fromString(rs.getString(1))) } catch (_: IllegalArgumentException) {}
                }
            }
        }
        out
    }

    override suspend fun getEntry(id: UUID): LedgerEntry? = withContext(db) {
        conn.prepareStatement(
            "SELECT id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version FROM ledger_entries WHERE id=?"
        ).use { st ->
            st.setString(1, id.toString())
            st.executeQuery().use { rs -> if (rs.next()) rowToEntry(rs) else null }
        }
    }

    override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int = withContext(db) {
        conn.prepareStatement("SELECT balance FROM ledger_balance WHERE player=? AND material=?").use { st ->
            st.setString(1, player.toString())
            st.setString(2, material.name)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    override suspend fun getAllBalances(player: UUID): Map<Material, Int> = withContext(db) {
        val out = mutableMapOf<Material, Int>()
        conn.prepareStatement("SELECT material, balance FROM ledger_balance WHERE player=? AND balance != 0").use { st ->
            st.setString(1, player.toString())
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val mat = LedgerEntry.materialOrNull(rs.getString(1)) ?: continue
                    out.merge(mat, rs.getInt(2), Int::plus)
                }
            }
        }
        out.values.removeIf { it == 0 }
        out
    }

    override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int = withContext(db) {
        val cutoff = System.currentTimeMillis() - windowMs
        conn.prepareStatement(
            "SELECT COALESCE(SUM(qty), 0) FROM ledger_recent WHERE player=? AND material=? AND ts >= ?"
        ).use { st ->
            st.setString(1, player.toString())
            st.setString(2, material.name)
            st.setLong(3, cutoff)
            st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }
    }

    override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> = withContext(db) {
        if (limit <= 0 || offset < 0) return@withContext emptyList()
        val out = mutableListOf<LedgerEntry>()
        conn.prepareStatement(
            "SELECT id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version FROM ledger_entries " +
            "WHERE player=? ORDER BY ts DESC, rowid DESC LIMIT ? OFFSET ?"
        ).use { st ->
            st.setString(1, player.toString())
            st.setLong(2, limit)
            st.setLong(3, offset)
            st.executeQuery().use { rs -> while (rs.next()) out.add(rowToEntry(rs)) }
        }
        out
    }

    override suspend fun getPlayerEntriesAscending(player: UUID, limit: Long, offset: Long): List<LedgerEntry> = withContext(db) {
        if (limit <= 0 || offset < 0) return@withContext emptyList()
        val out = mutableListOf<LedgerEntry>()
        conn.prepareStatement(
            "SELECT id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version FROM ledger_entries " +
            "WHERE player=? ORDER BY rowid ASC LIMIT ? OFFSET ?"
        ).use { st ->
            st.setString(1, player.toString())
            st.setLong(2, limit)
            st.setLong(3, offset)
            st.executeQuery().use { rs -> while (rs.next()) out.add(rowToEntry(rs)) }
        }
        out
    }

    override suspend fun pruneRecentWindows() = withContext(db) {
        val cutoff = System.currentTimeMillis() - RECENT_RETENTION_MS
        conn.prepareStatement("DELETE FROM ledger_recent WHERE ts < ?").use { st ->
            st.setLong(1, cutoff); st.executeUpdate()
        }
        Unit
    }

    override suspend fun verifyChainIntegrity(player: UUID): IntegrityResult {
        val (tip, maxRowId) = withContext(db) {
            val t = conn.prepareStatement("SELECT last_entry_id, last_hash, ts FROM ledger_player_tip WHERE player=?").use { st ->
                st.setString(1, player.toString())
                st.executeQuery().use { rs ->
                    if (!rs.next()) null
                    else ChainTip(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3))
                }
            }
            val max = conn.prepareStatement("SELECT MAX(rowid) FROM ledger_entries WHERE player=?").use { st ->
                st.setString(1, player.toString())
                st.executeQuery().use { rs ->
                    if (!rs.next()) 0L else rs.getLong(1).let { if (rs.wasNull()) 0L else it }
                }
            }
            t to max
        }
        val verifier = StreamingChainVerifier()
        if (maxRowId > 0L) {
            var lastRowId = 0L
            while (lastRowId < maxRowId) {
                val batch = withContext(db) {
                    val out = ArrayList<Pair<Long, LedgerEntry>>()
                    conn.prepareStatement(
                        "SELECT rowid, id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version " +
                            "FROM ledger_entries WHERE player=? AND rowid > ? AND rowid <= ? ORDER BY rowid ASC LIMIT ?"
                    ).use { st ->
                        st.setString(1, player.toString())
                        st.setLong(2, lastRowId)
                        st.setLong(3, maxRowId)
                        st.setInt(4, VERIFY_BATCH_SIZE)
                        st.executeQuery().use { rs ->
                            while (rs.next()) {
                                out.add(rs.getLong(1) to rowToEntry(rs, offset = 1))
                            }
                        }
                    }
                    out
                }
                if (batch.isEmpty()) break
                for ((rowId, entry) in batch) {
                    verifier.accept(entry)
                    lastRowId = rowId
                }
                if (batch.size < VERIFY_BATCH_SIZE) break
            }
        }
        return verifier.finish(tip)
    }

    override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> = withContext(db) {
        val out = mutableListOf<LedgerEntry>()
        // rowid is the insertion sequence, so it gives true chain order even for same-ms ties.
        conn.prepareStatement(
            "SELECT id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version FROM ledger_entries " +
            "WHERE player=? ORDER BY rowid ASC"
        ).use { st ->
            st.setString(1, player.toString())
            st.executeQuery().use { rs -> while (rs.next()) out.add(rowToEntry(rs)) }
        }
        out
    }

    override suspend fun forEachPlayerChainEntry(
        player: UUID,
        afterResetOnly: Boolean,
        consumer: suspend (LedgerEntry) -> Unit
    ) {
        val (startRowId, maxRowId) = withContext(db) {
            val max = conn.prepareStatement("SELECT MAX(rowid) FROM ledger_entries WHERE player=?").use { st ->
                st.setString(1, player.toString())
                st.executeQuery().use { rs ->
                    if (!rs.next()) 0L else rs.getLong(1).let { if (rs.wasNull()) 0L else it }
                }
            }
            val start = if (afterResetOnly) {
                conn.prepareStatement("SELECT MAX(rowid) FROM ledger_entries WHERE player=? AND action='CHAIN_RESET'").use { st ->
                    st.setString(1, player.toString())
                    st.executeQuery().use { rs ->
                        if (!rs.next()) 0L else rs.getLong(1).let { if (rs.wasNull()) 0L else (it - 1L).coerceAtLeast(0L) }
                    }
                }
            } else 0L
            start to max
        }
        if (maxRowId <= 0L) return
        var lastRowId = startRowId
        while (lastRowId < maxRowId) {
            val batch = withContext(db) {
                val out = ArrayList<Pair<Long, LedgerEntry>>()
                conn.prepareStatement(
                    "SELECT rowid, id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version " +
                        "FROM ledger_entries WHERE player=? AND rowid > ? AND rowid <= ? ORDER BY rowid ASC LIMIT ?"
                ).use { st ->
                    st.setString(1, player.toString())
                    st.setLong(2, lastRowId)
                    st.setLong(3, maxRowId)
                    st.setInt(4, VERIFY_BATCH_SIZE)
                    st.executeQuery().use { rs ->
                        while (rs.next()) {
                            out.add(rs.getLong(1) to rowToEntry(rs, offset = 1))
                        }
                    }
                }
                out
            }
            if (batch.isEmpty()) break
            for ((rowId, entry) in batch) {
                consumer(entry)
                lastRowId = rowId
            }
            if (batch.size < VERIFY_BATCH_SIZE) break
        }
    }

    override suspend fun markEntityPickup(
        entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int
    ): PreviousPickup? = withContext(db) {
        val now = System.currentTimeMillis()
        val inserted = conn.prepareStatement(
            "INSERT OR IGNORE INTO pickup_history(entity_uuid, player_uuid, material, amount, picked_up_at) VALUES (?, ?, ?, ?, ?)"
        ).use { st ->
            st.setString(1, entityUuid.toString())
            st.setString(2, playerUuid.toString())
            st.setString(3, material.name)
            st.setInt(4, amount)
            st.setLong(5, now)
            st.executeUpdate() > 0
        }
        if (inserted) return@withContext null
        readEntityPickup(entityUuid)
    }

    override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? = withContext(db) {
        readEntityPickup(entityUuid)
    }

    private fun readEntityPickup(entityUuid: UUID): PreviousPickup? =
        conn.prepareStatement(
            "SELECT player_uuid, material, amount, picked_up_at FROM pickup_history WHERE entity_uuid=?"
        ).use { st ->
            st.setString(1, entityUuid.toString())
            st.executeQuery().use { rs ->
                if (rs.next()) PreviousPickup(
                    playerUuid = UUID.fromString(rs.getString(1)),
                    material = LedgerEntry.materialOrNull(rs.getString(2)) ?: Material.AIR,
                    amount = rs.getInt(3),
                    pickedUpAt = rs.getLong(4)
                ) else null
            }
        }

    override suspend fun prunePickupHistory(olderThanMs: Long) = withContext(db) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        conn.prepareStatement("DELETE FROM pickup_history WHERE picked_up_at < ?").use { st ->
            st.setLong(1, cutoff)
            st.executeUpdate()
        }
        runCatching {
            conn.createStatement().use { it.execute("PRAGMA incremental_vacuum(200)") }
        }
        Unit
    }

    override suspend fun savePendingEnforcement(record: PendingEnforcement): Unit = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO pending_enforcement(player, player_name, material, wanted, severity, message_key, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(player, material) DO UPDATE SET " +
                "player_name = excluded.player_name, " +
                "wanted = MAX(pending_enforcement.wanted, excluded.wanted), " +
                "severity = excluded.severity, " +
                "message_key = excluded.message_key, " +
                "created_at = MAX(pending_enforcement.created_at, excluded.created_at)"
        ).use { st ->
            st.setString(1, record.playerId.toString())
            st.setString(2, record.playerName)
            st.setString(3, record.material.name)
            st.setInt(4, record.wanted)
            st.setString(5, record.severity.name)
            st.setString(6, record.messageKey)
            st.setLong(7, record.createdAt)
            st.executeUpdate()
        }
    }

    override suspend fun getPendingEnforcements(player: UUID): List<PendingEnforcement> = withContext(db) {
        val out = ArrayList<PendingEnforcement>()
        conn.prepareStatement(
            "SELECT player_name, material, wanted, severity, message_key, created_at FROM pending_enforcement WHERE player=?"
        ).use { st ->
            st.setString(1, player.toString())
            st.executeQuery().use { rs ->
                while (rs.next()) {
                    val mat = LedgerEntry.materialOrNull(rs.getString(2)) ?: continue
                    val sev = runCatching { Severity.valueOf(rs.getString(4)) }.getOrDefault(Severity.HIGH)
                    out.add(
                        PendingEnforcement(
                            playerId = player,
                            playerName = rs.getString(1),
                            material = mat,
                            wanted = rs.getInt(3),
                            severity = sev,
                            messageKey = rs.getString(5),
                            createdAt = rs.getLong(6)
                        )
                    )
                }
            }
        }
        out
    }

    override suspend fun deletePendingEnforcement(player: UUID, material: Material): Unit = withContext(db) {
        conn.prepareStatement("DELETE FROM pending_enforcement WHERE player=? AND material=?").use { st ->
            st.setString(1, player.toString())
            st.setString(2, material.name)
            st.executeUpdate()
        }
    }

    override suspend fun clearPendingEnforcements(player: UUID): Unit = withContext(db) {
        conn.prepareStatement("DELETE FROM pending_enforcement WHERE player=?").use { st ->
            st.setString(1, player.toString())
            st.executeUpdate()
        }
    }

    override suspend fun prunePendingEnforcements(olderThanMs: Long): Unit = withContext(db) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        conn.prepareStatement("DELETE FROM pending_enforcement WHERE created_at < ?").use { st ->
            st.setLong(1, cutoff)
            st.executeUpdate()
        }
    }

    override suspend fun saveSuspicionRecord(record: SuspicionRecord): Unit = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO player_suspicion(player, floor, last_floor_bump, confirmed, confirmed_by, confirmed_at, expires_at, reason) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?) " +
                "ON CONFLICT(player) DO UPDATE SET " +
                "floor = excluded.floor, last_floor_bump = excluded.last_floor_bump, " +
                "confirmed = excluded.confirmed, confirmed_by = excluded.confirmed_by, " +
                "confirmed_at = excluded.confirmed_at, expires_at = excluded.expires_at, reason = excluded.reason"
        ).use { st ->
            st.setString(1, record.playerId.toString())
            st.setDouble(2, record.floor)
            st.setLong(3, record.lastFloorBump)
            st.setInt(4, if (record.confirmed) 1 else 0)
            st.setString(5, record.confirmedBy)
            st.setLong(6, record.confirmedAt)
            st.setLong(7, record.expiresAt)
            st.setString(8, record.reason)
            st.executeUpdate()
        }
    }

    override suspend fun loadSuspicionRecord(player: UUID): SuspicionRecord? = withContext(db) {
        conn.prepareStatement(
            "SELECT player, floor, last_floor_bump, confirmed, confirmed_by, confirmed_at, expires_at, reason " +
                "FROM player_suspicion WHERE player=?"
        ).use { st ->
            st.setString(1, player.toString())
            st.executeQuery().use { rs -> if (rs.next()) rowToSuspicion(rs) else null }
        }
    }

    override suspend fun loadAllSuspicionRecords(): List<SuspicionRecord> = withContext(db) {
        val out = ArrayList<SuspicionRecord>()
        conn.createStatement().use { st ->
            st.executeQuery(
                "SELECT player, floor, last_floor_bump, confirmed, confirmed_by, confirmed_at, expires_at, reason FROM player_suspicion"
            ).use { rs ->
                while (rs.next()) {
                    rowToSuspicion(rs)?.let { out.add(it) }
                }
            }
        }
        out
    }

    override suspend fun deleteSuspicionRecord(player: UUID): Unit = withContext(db) {
        conn.prepareStatement("DELETE FROM player_suspicion WHERE player=?").use { st ->
            st.setString(1, player.toString())
            st.executeUpdate()
        }
    }

    private fun rowToSuspicion(rs: java.sql.ResultSet): SuspicionRecord? {
        val uuid = runCatching { UUID.fromString(rs.getString(1)) }.getOrNull() ?: return null
        return SuspicionRecord(
            playerId = uuid,
            floor = rs.getDouble(2),
            lastFloorBump = rs.getLong(3),
            confirmed = rs.getInt(4) != 0,
            confirmedBy = rs.getString(5),
            confirmedAt = rs.getLong(6),
            expiresAt = rs.getLong(7),
            reason = rs.getString(8)
        )
    }

    override suspend fun backupTo(targetFile: java.io.File): BackupResult = withContext(db) {
        val started = System.currentTimeMillis()
        try {
            targetFile.parentFile?.mkdirs()
            if (targetFile.exists()) targetFile.delete()
            conn.prepareStatement("VACUUM INTO ?").use { st ->
                st.setString(1, targetFile.canonicalPath)
                st.execute()
            }
            val elapsed = System.currentTimeMillis() - started
            BackupResult(
                success = true,
                file = targetFile,
                sizeBytes = targetFile.length(),
                durationMs = elapsed
            )
        } catch (e: Exception) {
            BackupResult(success = false, file = targetFile, error = e.message ?: e.javaClass.simpleName)
        }
    }

    override suspend fun compactHistory(cutoffMs: Long, archiveDir: java.io.File?): CompactionResult = withContext(db) {
        val players = ArrayList<UUID>()
        conn.createStatement().use { st ->
            st.executeQuery("SELECT DISTINCT player FROM ledger_entries WHERE ts < $cutoffMs").use { rs ->
                while (rs.next()) {
                    runCatching { UUID.fromString(rs.getString(1)) }.getOrNull()?.let { players.add(it) }
                }
            }
        }
        if (players.isEmpty()) return@withContext CompactionResult(0, 0, null)

        var playersCompacted = 0
        var entriesPruned = 0
        val archiveLines = ArrayList<String>()

        for (player in players) {
            val allRows = ArrayList<Pair<Long, LedgerEntry>>()
            conn.prepareStatement(
                "SELECT rowid, id, player, ts, action, material, quantity, prev_hash, hash, metadata, hash_version " +
                    "FROM ledger_entries WHERE player=? ORDER BY rowid ASC"
            ).use { st ->
                st.setString(1, player.toString())
                st.executeQuery().use { rs ->
                    while (rs.next()) allRows.add(rs.getLong(1) to rowToEntry(rs, offset = 1))
                }
            }
            val prefix = allRows.takeWhile { it.second.timestamp < cutoffMs }
            val prunable = prefix.filterNot { it.second.isChainReset() }
            if (prunable.isEmpty()) continue
            val lastPruned = prunable.last()
            val remaining = allRows.filterNot { pair -> prunable.any { it.second.id == pair.second.id } }
            val firstRemainingIsReset = remaining.firstOrNull()?.second?.isChainReset() == true

            inTransaction {
                val idsToDelete = prunable.dropLast(if (!firstRemainingIsReset) 1 else 0)
                conn.prepareStatement("DELETE FROM ledger_entries WHERE id=?").use { del ->
                    for ((_, entry) in idsToDelete) {
                        del.setString(1, entry.id.toString())
                        del.addBatch()
                    }
                    del.executeBatch()
                }
                if (!firstRemainingIsReset) {
                    val checkpoint = LedgerEntry.create(
                        player = player,
                        action = LedgerAction.CHAIN_RESET,
                        material = Material.AIR,
                        quantity = 0,
                        metadata = LedgerMetadata(notes = "COMPACT:pruned=${prunable.size}|prefixTip=${lastPruned.second.hash}"),
                        prevHash = null
                    )
                    // Replace the last pruned row in-place to preserve exact rowid order ahead of kept rows.
                    conn.prepareStatement(
                        "UPDATE ledger_entries SET id=?, ts=?, action=?, material=?, quantity=?, prev_hash=?, hash=?, metadata=?, hash_version=? WHERE rowid=?"
                    ).use { upd ->
                        upd.setString(1, checkpoint.id.toString())
                        upd.setLong(2, checkpoint.timestamp)
                        upd.setString(3, checkpoint.action.name)
                        upd.setString(4, checkpoint.material.name)
                        upd.setInt(5, 0)
                        upd.setString(6, null)
                        upd.setString(7, checkpoint.hash)
                        upd.setString(8, checkpoint.metadata.toJsonObject().toString())
                        upd.setInt(9, checkpoint.hashVersion)
                        upd.setLong(10, lastPruned.first)
                        upd.executeUpdate()
                    }
                    if (remaining.isEmpty()) {
                        conn.prepareStatement(
                            "INSERT INTO ledger_player_tip(player, last_entry_id, last_hash, ts) VALUES (?, ?, ?, ?) " +
                                "ON CONFLICT(player) DO UPDATE SET last_entry_id=excluded.last_entry_id, last_hash=excluded.last_hash, ts=excluded.ts"
                        ).use { st ->
                            st.setString(1, player.toString())
                            st.setString(2, checkpoint.id.toString())
                            st.setString(3, checkpoint.hash)
                            st.setLong(4, checkpoint.timestamp)
                            st.executeUpdate()
                        }
                    }
                }
            }
            if (archiveDir != null) {
                prunable.forEach { archiveLines.add(it.second.toJson()) }
            }
            playersCompacted++
            entriesPruned += prunable.size
        }

        if (entriesPruned > 0) {
            runCatching { conn.createStatement().use { it.execute("PRAGMA incremental_vacuum(500)") } }
        }
        val archiveFile = if (archiveDir != null && archiveLines.isNotEmpty()) {
            archiveDir.mkdirs()
            val file = java.io.File(archiveDir, "ledger-archive-${System.currentTimeMillis()}.jsonl.gz")
            java.util.zip.GZIPOutputStream(file.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use { writer ->
                archiveLines.forEach { line -> writer.write(line); writer.newLine() }
            }
            file
        } else null
        CompactionResult(playersCompacted, entriesPruned, archiveFile)
    }

    private val warnedUnknownMaterials = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /**
     * A material this server no longer knows must not throw, or one row renamed by a Minecraft
     * upgrade takes that player's whole history with it. Unresolved names become AIR for balance
     * purposes while materialRaw keeps the original, leaving the row hash-verifiable.
     */
    private fun rowToEntry(rs: java.sql.ResultSet, offset: Int = 0): LedgerEntry {
        val matStr = rs.getString(5 + offset)
        val material = LedgerEntry.materialOrNull(matStr) ?: Material.AIR
        if (material == Material.AIR && matStr != "AIR" && warnedUnknownMaterials.add(matStr)) {
            logger.warning("[Ledger] The history mentions an item called '$matStr' that this server does not" +
                " have, so it was probably renamed or removed by a Minecraft update. The history still reads" +
                " fine, and that item counts as none held.")
        }
        val (action, actionRaw) = LedgerEntry.actionOrUnknown(rs.getString(4 + offset))
        return LedgerEntry(
            id = UUID.fromString(rs.getString(1 + offset)),
            player = UUID.fromString(rs.getString(2 + offset)),
            timestamp = rs.getLong(3 + offset),
            action = action,
            material = material,
            materialRaw = matStr.takeIf { it != material.name },
            actionRaw = actionRaw,
            quantity = rs.getInt(6 + offset),
            prevHash = rs.getString(7 + offset),
            hash = rs.getString(8 + offset),
            metadata = LedgerMetadata.fromJson(org.json.JSONObject(rs.getString(9 + offset))),
            hashVersion = rs.getInt(10 + offset)
        )
    }
}
