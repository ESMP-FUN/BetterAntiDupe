package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import org.bukkit.Material
import org.bukkit.plugin.java.JavaPlugin
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.logging.Logger

class SqliteLedgerStorage private constructor(
    private val conn: Connection,
    logger: Logger
) : LedgerStorage(logger) {

    /**
     * One thread for all SQLite access. The per-player append mutex leaves different players'
     * writes concurrent, and those would interleave autoCommit and commit on this single shared
     * connection, cross-committing each other's half-finished transactions.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val db: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(1)

    companion object {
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
                System.setProperty("org.sqlite.tmpdir", nativeDir.absolutePath)
            }
            Class.forName("org.sqlite.JDBC")
            val c = DriverManager.getConnection("jdbc:sqlite:${path.absolutePath}")
            c.autoCommit = true
            c.createStatement().use { st ->
                // A backup tool or a DB browser reading the file must not make a write fail at once.
                st.execute("PRAGMA busy_timeout=5000")
                enableWriteAheadLog(st, logger)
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
            logger.info("[Ledger] Connected to SQLite at ${path.name}")
            SqliteLedgerStorage(c, logger)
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

    override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int = withContext(db) {
        conn.prepareStatement(
            "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                "ON CONFLICT(owner, material) DO UPDATE SET amount = amount + excluded.amount"
        ).use { st ->
            st.setString(1, owner.toString()); st.setString(2, material.name); st.setInt(3, delta)
            st.executeUpdate()
        }
        conn.prepareStatement("SELECT amount FROM world_stock WHERE owner=? AND material=?").use { st ->
            st.setString(1, owner.toString()); st.setString(2, material.name)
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
        var primary: Exception? = null
        conn.autoCommit = false
        try {
            val current = conn.prepareStatement("SELECT amount FROM world_stock WHERE owner=? AND material=?").use { st ->
                st.setString(1, owner.toString())
                st.setString(2, material.name)
                st.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
            }
            if (current <= 0) {
                conn.commit()
                return@withContext 0
            }
            val drawn = minOf(current, amount)
            conn.prepareStatement("UPDATE world_stock SET amount=? WHERE owner=? AND material=?").use { st ->
                st.setInt(1, current - drawn)
                st.setString(2, owner.toString())
                st.setString(3, material.name)
                st.executeUpdate()
            }
            conn.commit()
            drawn
        } catch (e: Exception) {
            primary = e
            runCatching { conn.rollback() }
            throw e
        } finally {
            runCatching { conn.autoCommit = true }.onFailure { primary?.addSuppressed(it) }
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
        var primary: Exception? = null
        conn.autoCommit = false
        try {
            conn.prepareStatement(
                "INSERT INTO world_stock(owner, material, amount) VALUES(?, ?, ?) " +
                    "ON CONFLICT(owner, material) DO UPDATE SET amount = amount + excluded.amount"
            ).use { st ->
                st.setString(1, owner.toString())
                st.setString(2, material.name)
                st.setInt(3, -amount)
                st.executeUpdate()
            }
            val left = conn.prepareStatement("SELECT amount FROM world_stock WHERE owner=? AND material=?").use { st ->
                st.setString(1, owner.toString())
                st.setString(2, material.name)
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
            conn.commit()
            reported
        } catch (e: Exception) {
            primary = e
            runCatching { conn.rollback() }
            throw e
        } finally {
            runCatching { conn.autoCommit = true }.onFailure { primary?.addSuppressed(it) }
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
        var primary: Exception? = null
        conn.autoCommit = false
        try {
            val progress = readWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE)
            if (progress == 2) {
                conn.commit()
                return@withContext SeedClaim.ALREADY_DONE
            }
            val legacyClaim = readWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR)
            if (legacyClaim >= 1 && progress == 0) {
                upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 2)
                conn.commit()
                return@withContext SeedClaim.ALREADY_DONE
            }
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR, 1)
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 1)
            conn.commit()
            SeedClaim.CLAIMED
        } catch (e: Exception) {
            primary = e
            runCatching { conn.rollback() }
            throw e
        } finally {
            runCatching { conn.autoCommit = true }.onFailure { primary?.addSuppressed(it) }
        }
    }

    override suspend fun completeWorldStockSeed(): Unit = withContext(db) {
        var primary: Exception? = null
        conn.autoCommit = false
        try {
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.AIR, 1)
            upsertWorldStockLocked(WorldStock.SEED_MARKER, Material.STONE, 2)
            conn.commit()
        } catch (e: Exception) {
            primary = e
            runCatching { conn.rollback() }
            throw e
        } finally {
            runCatching { conn.autoCommit = true }.onFailure { primary?.addSuppressed(it) }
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

    override fun close() {
        try { conn.close() } catch (e: Exception) { logger.warning("[Ledger] SQLite close: ${e.message}") }
    }

    override suspend fun writeEntry(entry: LedgerEntry) = withContext(db) {
        conn.autoCommit = false
        try {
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
            conn.commit()
        } catch (e: Exception) {
            try { conn.rollback() } catch (_: Exception) {}
            throw e
        } finally {
            conn.autoCommit = true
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
                    try { out[Material.valueOf(rs.getString(1))] = rs.getInt(2) } catch (_: IllegalArgumentException) {}
                }
            }
        }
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
            "WHERE player=? ORDER BY ts DESC LIMIT ? OFFSET ?"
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
        val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
        conn.prepareStatement("DELETE FROM ledger_recent WHERE ts < ?").use { st ->
            st.setLong(1, cutoff); st.executeUpdate()
        }
        Unit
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
                    material = try { Material.valueOf(rs.getString(2)) } catch (e: Exception) { Material.AIR },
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
        Unit
    }

    private val warnedUnknownMaterials = java.util.Collections.newSetFromMap(java.util.concurrent.ConcurrentHashMap<String, Boolean>())

    /**
     * A material this server no longer knows must not throw, or one row renamed by a Minecraft
     * upgrade takes that player's whole history with it. Unresolved names become AIR for balance
     * purposes while materialRaw keeps the original, leaving the row hash-verifiable.
     */
    private fun rowToEntry(rs: java.sql.ResultSet): LedgerEntry {
        val matStr = rs.getString(5)
        val material = LedgerEntry.materialOrNull(matStr) ?: Material.AIR
        if (material == Material.AIR && matStr != "AIR" && warnedUnknownMaterials.add(matStr)) {
            logger.warning("[Ledger] The history mentions an item called '$matStr' that this server does not" +
                " have, so it was probably renamed or removed by a Minecraft update. The history still reads" +
                " fine, and that item counts as none held.")
        }
        val (action, actionRaw) = LedgerEntry.actionOrUnknown(rs.getString(4))
        return LedgerEntry(
            id = UUID.fromString(rs.getString(1)),
            player = UUID.fromString(rs.getString(2)),
            timestamp = rs.getLong(3),
            action = action,
            material = material,
            materialRaw = matStr.takeIf { it != material.name },
            actionRaw = actionRaw,
            quantity = rs.getInt(6),
            prevHash = rs.getString(7),
            hash = rs.getString(8),
            metadata = LedgerMetadata.fromJson(org.json.JSONObject(rs.getString(9))),
            hashVersion = rs.getInt(10)
        )
    }
}
