package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bukkit.Material
import org.bukkit.plugin.java.JavaPlugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * Append-only ledger with one hash chain per player: entries link to that player's previous
 * entry via [LedgerEntry.prevHash], so only same-player appends serialize.
 */
abstract class LedgerStorage protected constructor(protected val logger: Logger) {

    open val backendName: String = "Unknown"

    private val playerLockStripes = Array(LOCK_STRIPES) { Mutex() }

    /**
     * Fixed-size striped lock table so per-player serialization never retains a Mutex for every
     * UUID ever seen on a long-running server.
     */
    protected fun lockFor(player: UUID): Mutex =
        playerLockStripes[(player.hashCode() and 0x7FFFFFFF) % LOCK_STRIPES]

    private val balanceCache = ConcurrentHashMap<UUID, ConcurrentHashMap<Material, AtomicInteger>>()

    /**
     * True when another server process can write the backend. The balance cache is per-JVM with
     * no cross-process invalidation, so shared backends skip it and read the counter every time.
     */
    internal open val sharedBackend: Boolean = false

    suspend fun appendBuilt(
        player: UUID,
        action: LedgerAction,
        material: Material,
        quantity: Int,
        metadata: LedgerMetadata
    ): LedgerEntry {
        try {
            return appendLocked(player) { prevHash ->
                LedgerEntry.create(player, action, material, quantity, metadata, prevHash)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // A failing write means items stop being tracked, so it must reach the owner and
            // the error report even though the caller decides what to do about it.
            com.esmpfun.antidupe.util.ErrorReporter.report("ledger-write", e)
            throw e
        }
    }

    protected fun updateBalanceCache(player: UUID, entry: LedgerEntry) {
        if (!sharedBackend) balanceCache[player]?.get(entry.material)?.addAndGet(entry.quantity)
    }

    /**
     * Serializes tip reading, entry building, and writing for one player. Shared backends override
     * this with a cross-process compare-and-swap (or, for future RDBMS backends such as
     * MariaDB/MySQL/PostgreSQL, a transaction locking the player tip row with
     * `SELECT ... FOR UPDATE`) so concurrent servers cannot fork a chain.
     */
    protected open suspend fun appendLocked(
        player: UUID,
        build: (prevHash: String?) -> LedgerEntry
    ): LedgerEntry = lockFor(player).withLock {
        val tip = readPlayerTip(player)
        val entry = build(tip?.lastHash)
        writeEntry(entry)
        updateBalanceCache(player, entry)
        entry
    }

    /** Most recent entry across all players. Display only: last write wins, unordered. */
    abstract suspend fun getTip(): ChainTip?

    suspend fun getBalance(player: UUID, material: Material): Int {
        if (sharedBackend) return readBalanceFromStorage(player, material)
        balanceCache[player]?.get(material)?.let { return it.get() }
        // Populate under the append lock: an append landing between the storage read and the
        // cache insert would otherwise be missing from the cached value.
        return lockFor(player).withLock {
            val cached = balanceCache.computeIfAbsent(player) { ConcurrentHashMap() }
            cached[material]?.get() ?: run {
                val fromStorage = readBalanceFromStorage(player, material)
                cached.putIfAbsent(material, AtomicInteger(fromStorage))
                cached[material]?.get() ?: fromStorage
            }
        }
    }

    /** Frees a player's cached balances; the next read loads them from storage again. */
    suspend fun forgetCachedBalances(player: UUID) {
        lockFor(player).withLock { balanceCache.remove(player) }
    }

    protected abstract suspend fun readPlayerTip(player: UUID): ChainTip?
    protected abstract suspend fun writeEntry(entry: LedgerEntry)
    protected abstract suspend fun readBalanceFromStorage(player: UUID, material: Material): Int

    /** Players with at least one ledger entry. */
    abstract suspend fun getTrackedPlayers(): Set<UUID>

    abstract suspend fun getEntry(id: UUID): LedgerEntry?
    abstract suspend fun getAllBalances(player: UUID): Map<Material, Int>

    open suspend fun getBalances(player: UUID, materials: Collection<Material>): Map<Material, Int> =
        materials.associateWith { getBalance(player, it) }

    /**
     * Sums acquisitions recorded within the last [windowMs] milliseconds.
     *
     * Recent windows are pruned after [RECENT_RETENTION_MS], so passing a larger [windowMs] will
     * be truncated by retention. On multi-server Redis deployments, keep every server's system
     * clock synced with NTP so acquisition timestamps compare accurately across nodes.
     */
    abstract suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long = TMAR_WINDOW_MINUTES * 60_000L): Int
    abstract suspend fun getPlayerEntries(player: UUID, limit: Long = 100, offset: Long = 0): List<LedgerEntry>

    open suspend fun getPlayerEntriesAscending(player: UUID, limit: Long = 500, offset: Long = 0): List<LedgerEntry> {
        if (limit <= 0 || offset < 0) return emptyList()
        return getPlayerChainOrdered(player)
            .drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
            .take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    abstract suspend fun pruneRecentWindows()

    /**
     * Atomically record that an item-entity UUID was picked up. Returns null the first time a
     * UUID is seen, or the earlier record if that UUID was already consumed, which is a dupe.
     */
    abstract suspend fun markEntityPickup(
        entityUuid: UUID,
        playerUuid: UUID,
        material: Material,
        amount: Int
    ): PreviousPickup?

    /** Returns an earlier recorded pickup for [entityUuid] without modifying storage. */
    abstract suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup?

    open suspend fun prunePickupHistory(olderThanMs: Long) { /* default: backend handles TTL */ }

    /**
     * Claims the right to write [player]'s join baseline for every server sharing this storage.
     * A single server's own in-flight guard is enough, so only a shared backend overrides this.
     */
    open suspend fun claimBaseline(player: UUID): Boolean = true

    open suspend fun releaseBaselineClaim(player: UUID) {}

    /**
     * A secret every server on this backend must share. Stores [candidate] when none exists yet
     * and returns whichever one is stored. A local backend has nobody to share with.
     */
    open suspend fun sharedSecret(name: String, candidate: String): String = candidate

    open suspend fun readSharedValue(name: String): String? = null

    open suspend fun writeSharedValue(name: String, value: String) {}

    // --- Pending offline enforcement queue (S08-21) ---
    open suspend fun savePendingEnforcement(record: PendingEnforcement) {}
    open suspend fun getPendingEnforcements(player: UUID): List<PendingEnforcement> = emptyList()
    open suspend fun deletePendingEnforcement(player: UUID, material: Material) {}
    open suspend fun clearPendingEnforcements(player: UUID) {}
    open suspend fun prunePendingEnforcements(olderThanMs: Long) {}

    // --- Persistent suspicion & verdict history (S09-22) ---
    /** On shared storage, a record without a verdict keeps one another server saved that has not ended. */
    open suspend fun saveSuspicionRecord(record: SuspicionRecord) {}
    open suspend fun loadSuspicionRecord(player: UUID): SuspicionRecord? = null
    open suspend fun loadAllSuspicionRecords(): List<SuspicionRecord> = emptyList()
    open suspend fun deleteSuspicionRecord(player: UUID) {}
    /** Like [deleteSuspicionRecord], but leaves a verdict another server saved that has not ended. */
    open suspend fun deleteFadedSuspicionRecord(player: UUID) = deleteSuspicionRecord(player)

    // --- Live backup & checkpoint-preserving compaction (S10-19) ---
    open suspend fun backupTo(targetFile: java.io.File): BackupResult =
        BackupResult(success = false, error = "Live backup is only supported on SQLite storage.")

    open suspend fun compactHistory(cutoffMs: Long, archiveDir: java.io.File?): CompactionResult =
        CompactionResult(playersCompacted = 0, entriesPruned = 0, archiveFile = null)

    /** [checkpoint] stands in for [pruned] ahead of what stays; null when a kept chain reset already does. */
    protected class CompactionPlan(
        val pruned: List<LedgerEntry>,
        val prefixSize: Int,
        val keptFromPrefix: List<LedgerEntry>,
        val checkpoint: LedgerEntry?
    ) {
        /** [pruned] without the older checkpoint that the new one replaces. */
        val history: List<LedgerEntry> = pruned.filterNot { isCompactCheckpoint(it) }
    }

    /**
     * Plans dropping a player's entries older than [cutoffMs], oldest first in [entries]. The
     * player's tip never changes: the checkpoint carries the hash the next entry links to.
     */
    protected fun planCompaction(player: UUID, entries: List<LedgerEntry>, cutoffMs: Long): CompactionPlan? {
        val prefix = entries.takeWhile { it.timestamp < cutoffMs }
        val last = prefix.lastOrNull { !it.isChainReset() } ?: return null
        val linkedByReset = prefix.last().isChainReset() || entries.getOrNull(prefix.size)?.isChainReset() == true
        val kept = prefix.filter { it.isChainReset() && (!isCompactCheckpoint(it) || it === prefix.last()) }
        val pruned = prefix.filter { entry -> kept.none { it === entry } }
        val checkpoint = if (linkedByReset) null else LedgerEntry.create(
            player = player,
            action = LedgerAction.CHAIN_RESET,
            material = Material.AIR,
            quantity = 0,
            metadata = LedgerMetadata(notes = "$COMPACT_NOTE_PREFIX${pruned.count { !isCompactCheckpoint(it) }}|$PREFIX_TIP_MARKER${last.hash}"),
            prevHash = null,
            timestamp = last.timestamp
        )
        return CompactionPlan(pruned, prefix.size, kept, checkpoint)
    }

    /** Keeps pruned entries in [dir], when set. Each player's are on disk before their rows are deleted. */
    protected class PrunedArchive(private val dir: java.io.File?) : AutoCloseable {
        var file: java.io.File? = null
            private set
        private var writer: java.io.BufferedWriter? = null

        fun write(entries: List<LedgerEntry>) {
            val folder = dir ?: return
            if (entries.isEmpty()) return
            val out = writer ?: run {
                folder.mkdirs()
                val target = java.io.File(folder, "ledger-archive-${System.currentTimeMillis()}.jsonl.gz")
                java.util.zip.GZIPOutputStream(target.outputStream().buffered(), 8_192, true)
                    .bufferedWriter(Charsets.UTF_8).also { writer = it; file = target }
            }
            for (entry in entries) {
                out.write(entry.toJson())
                out.newLine()
            }
            out.flush()
        }

        override fun close() {
            writer?.close()
        }
    }

    // --- Cross-server event bus hooks (S10-18) ---
    open fun setEventBusListener(listener: EventBusListener?) {}
    open suspend fun publishAlertEvent(alert: DupeAlert) {}
    open suspend fun publishSuspicionEvent(record: SuspicionRecord?, playerId: UUID) {}
    open suspend fun publishKeyringEvent() {}

    private val worldStockFallback = ConcurrentHashMap<Pair<UUID, Material>, AtomicInteger>()
    private val worldStockLockStripes = Array(WORLD_STOCK_LOCK_STRIPES) { Mutex() }
    private val seedLock = Mutex()

    private fun worldStockLockFor(owner: UUID, material: Material): Mutex =
        worldStockLockStripes[((owner.hashCode() * 31 + material.ordinal) and 0x7FFFFFFF) % WORLD_STOCK_LOCK_STRIPES]

    /**
     * Adds [delta] to how many of [owner]'s tagged [material] are outside every player inventory,
     * in containers, frames or on the ground, and returns the new count.
     */
    open suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int =
        worldStockFallback.computeIfAbsent(owner to material) { AtomicInteger() }.addAndGet(delta)

    open suspend fun setWorldStock(owner: UUID, material: Material, value: Int) {
        worldStockFallback.computeIfAbsent(owner to material) { AtomicInteger() }.set(value)
    }

    /**
     * Atomically reduces stored stock by up to [amount] without dipping below zero or clearing an
     * existing negative deficit. Returns how many items were actually drawn down.
     */
    open suspend fun drawDownWorldStock(owner: UUID, material: Material, amount: Int): Int {
        if (amount <= 0) return 0
        return worldStockLockFor(owner, material).withLock {
            val left = adjustWorldStock(owner, material, -amount)
            if (left >= 0) return@withLock amount
            val had = left + amount
            if (had <= 0) {
                adjustWorldStock(owner, material, amount)
                0
            } else {
                adjustWorldStock(owner, material, -left)
                had
            }
        }
    }

    /**
     * Atomically removes [amount] from stored stock. When [ready] is false, any negative count is
     * quietly reset to 0. When [ready] is true and the count reaches -[threshold] or below, it is
     * reset to 0 and the deficit (positive) is returned. Otherwise returns 0.
     */
    open suspend fun consumeWorldStock(
        owner: UUID,
        material: Material,
        amount: Int,
        threshold: Int,
        ready: Boolean
    ): Int {
        if (amount <= 0) return 0
        val safeThreshold = threshold.coerceAtLeast(1)
        return worldStockLockFor(owner, material).withLock {
            val left = adjustWorldStock(owner, material, -amount)
            if (left >= 0) return@withLock 0
            if (!ready) {
                setWorldStock(owner, material, 0)
                return@withLock 0
            }
            val deficit = -left
            if (deficit < safeThreshold) return@withLock 0
            setWorldStock(owner, material, 0)
            deficit
        }
    }

    open suspend fun tryClaimWorldStockSeed(leaseSeconds: Long = 120L): SeedClaim = seedLock.withLock {
        val progress = adjustWorldStock(WorldStock.SEED_MARKER, Material.STONE, 0)
        if (progress == SEED_DONE) return@withLock SeedClaim.ALREADY_DONE
        val legacyClaim = adjustWorldStock(WorldStock.SEED_MARKER, Material.AIR, 0)
        if (legacyClaim >= 1 && progress == 0) {
            setWorldStock(WorldStock.SEED_MARKER, Material.STONE, SEED_DONE)
            return@withLock SeedClaim.ALREADY_DONE
        }
        setWorldStock(WorldStock.SEED_MARKER, Material.AIR, 1)
        setWorldStock(WorldStock.SEED_MARKER, Material.STONE, SEED_RUNNING)
        SeedClaim.CLAIMED
    }

    open suspend fun renewWorldStockSeedLease(leaseSeconds: Long = 120L) {}

    open suspend fun completeWorldStockSeed() = seedLock.withLock {
        setWorldStock(WorldStock.SEED_MARKER, Material.AIR, 1)
        setWorldStock(WorldStock.SEED_MARKER, Material.STONE, SEED_DONE)
    }

    open suspend fun releaseWorldStockSeedLease() {}

    open suspend fun isLegacyChainMigrationDone(): Boolean = false

    open suspend fun markLegacyChainMigrationDone() {}

    protected open suspend fun readChainForVerification(player: UUID): ChainReadResult =
        ChainReadResult(getPlayerChainOrdered(player))

    abstract fun close()

    /**
     * Asynchronous shutdown hook for backends that drain a connection pool (such as future
     * HikariCP-backed MariaDB/MySQL/PostgreSQL implementations). Defaults to [close].
     */
    open suspend fun closeAsync() {
        close()
    }

    /**
     * Single-pass chain verifier so large histories can be checked batch by batch without
     * holding a player's entire ledger in memory at once.
     */
    protected class StreamingChainVerifier {
        private var totalSeen = 0
        private var entriesSinceReset = 0
        private var resetCount = 0
        private var lastResetTimestamp: Long? = null
        private var seenReset = false
        private var prevHash: String? = null
        private var lastValid: UUID? = null
        private var lastEntry: LedgerEntry? = null
        private var firstFailure: IntegrityResult? = null

        fun acceptMissing(missingId: UUID) {
            if (firstFailure == null) {
                firstFailure = IntegrityResult(
                    valid = false,
                    error = "Missing entry $missingId in chain",
                    brokenAt = missingId,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to missingId.toString(),
                        "expected" to "PRESENT",
                        "actual" to "MISSING"
                    )
                )
            }
        }

        fun accept(entry: LedgerEntry) {
            totalSeen++
            lastEntry = entry
            if (entry.isChainReset()) {
                resetCount++
                lastResetTimestamp = entry.timestamp
                seenReset = true
                firstFailure = null
                entriesSinceReset = 1
                prevHash = null
                lastValid = null
                if (!entry.verifyIntegrity()) {
                    firstFailure = IntegrityResult(
                        valid = false,
                        error = "Entry ${entry.id} hash mismatch",
                        brokenAt = entry.id,
                        lastValidEntry = null,
                        errorKey = "commands.verify.error-hash-mismatch",
                        errorArgs = mapOf("entry" to entry.id.toString())
                    )
                } else {
                    prevHash = compactPrefixTip(entry) ?: entry.hash
                    lastValid = entry.id
                }
                return
            }

            entriesSinceReset++
            if (firstFailure != null) return

            if (!seenReset && totalSeen == 1 && entry.prevHash != null) {
                firstFailure = IntegrityResult(
                    valid = false,
                    error = "Chain head truncated at ${entry.id}: expected GENESIS, got ${entry.prevHash}",
                    brokenAt = entry.id,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to entry.id.toString(),
                        "expected" to "GENESIS",
                        "actual" to entry.prevHash
                    )
                )
                return
            }
            if (!entry.verifyIntegrity()) {
                firstFailure = IntegrityResult(
                    valid = false,
                    error = "Entry ${entry.id} hash mismatch",
                    brokenAt = entry.id,
                    lastValidEntry = lastValid,
                    errorKey = "commands.verify.error-hash-mismatch",
                    errorArgs = mapOf("entry" to entry.id.toString())
                )
                return
            }
            if (prevHash != null && entry.prevHash != prevHash) {
                firstFailure = IntegrityResult(
                    valid = false,
                    error = "Chain break at ${entry.id}: expected $prevHash, got ${entry.prevHash}",
                    brokenAt = entry.id,
                    lastValidEntry = lastValid,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to entry.id.toString(),
                        "expected" to (prevHash ?: ""),
                        "actual" to (entry.prevHash ?: "")
                    )
                )
                return
            }
            prevHash = entry.hash
            lastValid = entry.id
        }

        fun finish(tip: ChainTip?): IntegrityResult {
            firstFailure?.let {
                return it.copy(resetCount = resetCount, lastResetTimestamp = lastResetTimestamp)
            }
            if (tip != null && totalSeen == 0) {
                return IntegrityResult(
                    valid = false,
                    error = "Chain tip expects ${tip.lastHash}, but chain is empty",
                    brokenAt = tip.lastEntryId,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to tip.lastEntryId.toString(),
                        "expected" to tip.lastHash,
                        "actual" to "EMPTY"
                    ),
                    resetCount = resetCount,
                    lastResetTimestamp = lastResetTimestamp
                )
            }
            val last = lastEntry
            if (tip != null && last != null && (compactPrefixTip(last) ?: last.hash) != tip.lastHash) {
                return IntegrityResult(
                    valid = false,
                    error = "Chain tail mismatch at ${last.id}: expected tip ${tip.lastHash}, got ${last.hash}",
                    brokenAt = last.id,
                    lastValidEntry = last.id,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to last.id.toString(),
                        "expected" to tip.lastHash,
                        "actual" to last.hash
                    ),
                    resetCount = resetCount,
                    lastResetTimestamp = lastResetTimestamp
                )
            }
            return IntegrityResult(
                valid = true,
                entriesVerified = entriesSinceReset,
                resetCount = resetCount,
                lastResetTimestamp = lastResetTimestamp
            )
        }
    }

    /**
     * Verify one player's hash chain from its most recent reset point forward. Entries before
     * that reset are kept for history and balance but never re-verified, which is how the
     * legacy global-chain prevHashes are skipped.
     */
    open suspend fun verifyChainIntegrity(player: UUID): IntegrityResult {
        val tip = readPlayerTip(player)
        val read = readChainForVerification(player)
        val verifier = StreamingChainVerifier()
        if (read.missingEntryIdAfterReset != null) {
            verifier.acceptMissing(read.missingEntryIdAfterReset)
            return verifier.finish(null)
        }
        // Entries written after the tip was read would look like a broken end of the chain.
        val writtenMeanwhile = tip != null && readPlayerTip(player)?.lastHash != tip.lastHash
        for (entry in read.entries) {
            verifier.accept(entry)
            if (writtenMeanwhile && entry.hash == tip?.lastHash) break
        }
        return verifier.finish(tip)
    }

    /** Stops at the first failing chain. */
    open suspend fun verifyAllChains(): IntegrityResult {
        var total = 0
        var resets = 0
        var lastReset: Long? = null
        for (player in getTrackedPlayers()) {
            val result = verifyChainIntegrity(player)
            if (!result.valid) return result
            total += result.entriesVerified
            resets += result.resetCount
            val ts = result.lastResetTimestamp
            if (ts != null && (lastReset == null || ts > lastReset)) lastReset = ts
        }
        return IntegrityResult(
            valid = true,
            entriesVerified = total,
            resetCount = resets,
            lastResetTimestamp = lastReset
        )
    }

    /**
     * A player's entries oldest first. Backends must order by a monotonic insertion sequence
     * (SQLite `rowid`, Redis and Memory list order, or `seq BIGINT AUTO_INCREMENT` / `IDENTITY`
     * on future RDBMS backends), never timestamp alone, or same-millisecond bursts read as chain
     * breaks.
     */
    protected abstract suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry>

    /**
     * Streams a player's entries oldest first without requiring the entire chain to sit in memory
     * at once. Backends with large tables or keyspaces should override this to iterate in bounded
     * batches ordered by their monotonic insertion sequence (`rowid` / `seq BIGINT`).
     *
     * When [afterResetOnly] is true, backends may begin at the player's most recent
     * [LedgerAction.CHAIN_RESET] marker rather than scanning pre-reset history.
     */
    protected open suspend fun forEachPlayerChainEntry(
        player: UUID,
        afterResetOnly: Boolean = false,
        consumer: suspend (LedgerEntry) -> Unit
    ) {
        val entries = getPlayerChainOrdered(player)
        val start = if (afterResetOnly) {
            entries.indexOfLast { it.isChainReset() }.coerceAtLeast(0)
        } else 0
        for (i in start until entries.size) {
            consumer(entries[i])
        }
    }

    companion object {
        private const val SEED_RUNNING = 1
        private const val SEED_DONE = 2
        private const val LOCK_STRIPES = 1024
        private const val WORLD_STOCK_LOCK_STRIPES = 256
        private const val COMPACT_NOTE_PREFIX = "COMPACT:pruned="
        private const val PREFIX_TIP_MARKER = "prefixTip="

        private fun isCompactCheckpoint(entry: LedgerEntry): Boolean =
            entry.metadata.notes?.startsWith(COMPACT_NOTE_PREFIX) == true

        /** Hash of the newest entry a compaction checkpoint stands in for; null for other entries. */
        private fun compactPrefixTip(entry: LedgerEntry): String? {
            if (!entry.isChainReset() || !isCompactCheckpoint(entry)) return null
            return entry.metadata.notes?.substringAfter(PREFIX_TIP_MARKER, "")?.substringBefore('|')?.takeIf { it.isNotEmpty() }
        }

        /** materials.yml calls tmar_limits a one-minute allowance. */
        const val TMAR_WINDOW_MINUTES = 1

        /** How long recent-acquisition rows are kept for rate checks across every backend. */
        const val RECENT_RETENTION_MS = 5 * 60 * 1000L

        /** Redis key TTL for recent-acquisition sorted sets (retention plus one minute slack). */
        const val RECENT_TTL_SECONDS = (RECENT_RETENTION_MS / 1000L) + 60L

        /**
         * Only items that came into being count toward the rate. Taking your own items back out of
         * a chest, a frame or a mob, a plugin delivery and the plugin's own corrections do not.
         */
        private val NOT_ACQUISITIONS = setOf(
            LedgerAction.CONTAINER_TAKE, LedgerAction.ENTITY_TAKE, LedgerAction.FRAME_TAKE,
            LedgerAction.ADMIN_GIVE, LedgerAction.RECEIVE, LedgerAction.LEFT_CREATIVE, LedgerAction.RECONCILE,
            LedgerAction.UNKNOWN
        )

        fun countsTowardRate(entry: LedgerEntry): Boolean =
            entry.quantity > 0 && entry.action !in NOT_ACQUISITIONS

        suspend fun create(plugin: JavaPlugin): LedgerStorage =
            LedgerStorageFactory.create(StorageConfig.fromPlugin(plugin), plugin.logger)

        internal fun classifyRedisError(
            e: Throwable,
            host: String,
            port: Int,
            database: Int,
            tls: Boolean
        ): List<String> {
            val causes = generateSequence(e) { it.cause }.take(6).toList()
            val text = causes.joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.lowercase()
            val lines = mutableListOf("[Ledger] Could not reach the Redis database at $host:$port (database $database).")
            when {
                "wrongpass" in text || "noauth" in text || "invalid username-password" in text || "authentication required" in text ->
                    lines += "[Ledger] Redis rejected the login. Check redis.username and redis.password in config.yml."
                "ssl" in text || "tls" in text || "handshake" in text || "pkix" in text || "not an ssl" in text ->
                    lines += if (tls) {
                        "[Ledger] The encrypted connection (TLS) failed. Check whether this Redis port expects redis.tls: false, or verify the server certificate."
                    } else {
                        "[Ledger] The TLS handshake failed. If this Redis server requires encryption, set redis.tls: true in config.yml."
                    }
                "db index is out of range" in text || "invalid db index" in text ->
                    lines += "[Ledger] Redis does not have database $database. Pick a lower redis.database number (usually 0 to 15)."
                "readonly" in text ->
                    lines += "[Ledger] Redis is in read-only mode (often a replica instead of the primary server). Point redis.host at the writable primary."
                causes.any { it is java.net.UnknownHostException } || "unknownhost" in text || "name or service not known" in text ->
                    lines += "[Ledger] Could not look up the host name '$host'. Check redis.host and your server's DNS."
                "connection refused" in text ->
                    lines += "[Ledger] Nothing answered at $host:$port. Check that Redis is running and the port is open."
                "timed out" in text || "timeout" in text ->
                    lines += "[Ledger] Connecting to Redis timed out. Check firewall rules and redis.timeout in config.yml."
                else ->
                    lines += "[Ledger] Check that Redis is running, and that redis.host, redis.port and redis.password in config.yml are right."
            }
            return lines
        }

        internal fun classifySqliteError(e: Throwable, folderPath: String): List<String> {
            val causes = generateSequence(e) { it.cause }.take(6).toList()
            val text = causes.joinToString(" | ") { "${it.javaClass.simpleName}: ${it.message.orEmpty()}" }.lowercase()
            val lines = mutableListOf("[Ledger] Could not open the ledger database in $folderPath.")
            when {
                causes.any { it is UnsatisfiedLinkError } || "no native library" in text || "sqlitejdbc" in text && "native" in text ->
                    lines += "[Ledger] The SQLite native driver could not load. Your host may block executing files in /tmp or the plugin folder."
                "sqlite_corrupt" in text || "sqlite_notadb" in text || "malformed" in text || "not a database" in text ->
                    lines += "[Ledger] The ledger database file appears damaged. Stop the server, restore it from backup (or move it aside to start fresh), and restart."
                "sqlite_full" in text || "no space left" in text || "disk is full" in text ->
                    lines += "[Ledger] The disk is full. Free up storage space and restart the server."
                "sqlite_readonly" in text || "read-only" in text || "permission denied" in text || "access is denied" in text ->
                    lines += "[Ledger] The plugin folder or database file is read-only. Fix file permissions and restart."
                "sqlite_busy" in text || "sqlite_locked" in text || "database is locked" in text ->
                    lines += "[Ledger] Another process or server is holding the database open. Make sure only one server uses this folder."
                else ->
                    lines += "[Ledger] The usual causes are a full disk, a read-only plugin folder, or a second server using the same folder."
            }
            return lines
        }
    }
}

data class ChainTip(val lastEntryId: UUID, val lastHash: String, val timestamp: Long)

/** A pickup of an item entity that was already picked up once, so almost always a dupe. */
data class PreviousPickup(
    val playerUuid: UUID,
    val material: Material,
    val amount: Int,
    val pickedUpAt: Long
)

data class IntegrityResult(
    val valid: Boolean,
    val error: String? = null,
    val brokenAt: UUID? = null,
    val lastValidEntry: UUID? = null,
    val entriesVerified: Int = 0,
    val errorKey: String? = null,
    val errorArgs: Map<String, String> = emptyMap(),
    val resetCount: Int = 0,
    val lastResetTimestamp: Long? = null
)

enum class SeedClaim {
    CLAIMED,
    ALREADY_DONE,
    IN_PROGRESS
}

data class ChainReadResult(
    val entries: List<LedgerEntry>,
    val missingEntryIdAfterReset: UUID? = null
)

data class PendingEnforcement(
    val playerId: UUID,
    val playerName: String,
    val material: Material,
    val wanted: Int,
    val severity: Severity,
    val messageKey: String,
    val createdAt: Long
)

data class SuspicionRecord(
    val playerId: UUID,
    val floor: Double = 0.0,
    val lastFloorBump: Long = 0L,
    val confirmed: Boolean = false,
    val confirmedBy: String? = null,
    val confirmedAt: Long = 0L,
    val expiresAt: Long = 0L,
    val reason: String? = null
)

data class BackupResult(
    val success: Boolean,
    val file: java.io.File? = null,
    val sizeBytes: Long = 0L,
    val durationMs: Long = 0L,
    val error: String? = null
)

data class CompactionResult(
    val playersCompacted: Int,
    val entriesPruned: Int,
    val archiveFile: java.io.File? = null
)

interface EventBusListener {
    fun onRemoteAlert(alert: DupeAlert) {}
    fun onRemoteSuspicion(playerId: UUID, record: SuspicionRecord?) {}
    fun onRemoteKeyringUpdate() {}
}
