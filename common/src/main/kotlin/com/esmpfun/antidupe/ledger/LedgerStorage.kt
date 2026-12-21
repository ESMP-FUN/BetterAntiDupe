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

    private val playerLocks = ConcurrentHashMap<UUID, Mutex>()

    /**
     * Must stay [ConcurrentHashMap.computeIfAbsent], not Kotlin's `getOrPut`: the stdlib
     * extension is a plain get-then-put, so simultaneous appends for one player can take
     * different locks and fork that player's chain, which verification reports as tampering.
     */
    private fun lockFor(player: UUID): Mutex = playerLocks.computeIfAbsent(player) { Mutex() }

    private val balanceCache = ConcurrentHashMap<UUID, ConcurrentHashMap<Material, AtomicInteger>>()

    /**
     * True when another server process can write the backend. The balance cache is per-JVM with
     * no cross-process invalidation, so shared backends skip it and read the counter every time.
     */
    protected open val sharedBackend: Boolean = false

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

    /**
     * Serializes tip reading, entry building, and writing for one player. Shared backends override
     * this with a cross-process compare-and-swap so concurrent servers cannot fork a chain.
     */
    protected open suspend fun appendLocked(
        player: UUID,
        build: (prevHash: String?) -> LedgerEntry
    ): LedgerEntry = lockFor(player).withLock {
        val tip = readPlayerTip(player)
        val entry = build(tip?.lastHash)
        writeEntry(entry)
        if (!sharedBackend) balanceCache[player]?.get(entry.material)?.addAndGet(entry.quantity)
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
    abstract suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long = TMAR_WINDOW_MINUTES * 60_000L): Int
    abstract suspend fun getPlayerEntries(player: UUID, limit: Long = 100, offset: Long = 0): List<LedgerEntry>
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

    /**
     * A secret every server on this backend must share. Stores [candidate] when none exists yet
     * and returns whichever one is stored. A local backend has nobody to share with.
     */
    open suspend fun sharedSecret(name: String, candidate: String): String = candidate

    private val worldStockFallback = ConcurrentHashMap<Pair<UUID, Material>, AtomicInteger>()

    /**
     * Adds [delta] to how many of [owner]'s tagged [material] are outside every player inventory,
     * in containers, frames or on the ground, and returns the new count.
     */
    open suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int =
        worldStockFallback.computeIfAbsent(owner to material) { AtomicInteger() }.addAndGet(delta)

    open suspend fun setWorldStock(owner: UUID, material: Material, value: Int) {
        worldStockFallback.computeIfAbsent(owner to material) { AtomicInteger() }.set(value)
    }

    abstract fun close()

    /**
     * Verify one player's hash chain from its most recent reset point forward. Entries before
     * that reset are kept for history and balance but never re-verified, which is how the
     * legacy global-chain prevHashes are skipped.
     */
    open suspend fun verifyChainIntegrity(player: UUID): IntegrityResult {
        val full = getPlayerChainOrdered(player)
        val resetIdx = full.indexOfLast { it.isChainReset() }
        val entries = if (resetIdx >= 0) full.subList(resetIdx, full.size) else full

        var prevHash: String? = null
        var lastValid: UUID? = null
        for (entry in entries) {
            if (!entry.verifyIntegrity()) {
                return IntegrityResult(
                    valid = false,
                    error = "Entry ${entry.id} hash mismatch",
                    brokenAt = entry.id,
                    lastValidEntry = lastValid,
                    errorKey = "commands.verify.error-hash-mismatch",
                    errorArgs = mapOf("entry" to entry.id.toString())
                )
            }
            if (prevHash != null && entry.prevHash != prevHash) {
                return IntegrityResult(
                    valid = false,
                    error = "Chain break at ${entry.id}: expected $prevHash, got ${entry.prevHash}",
                    brokenAt = entry.id,
                    lastValidEntry = lastValid,
                    errorKey = "commands.verify.error-chain-break",
                    errorArgs = mapOf(
                        "entry" to entry.id.toString(),
                        "expected" to prevHash,
                        "actual" to (entry.prevHash ?: "")
                    )
                )
            }
            prevHash = entry.hash
            lastValid = entry.id
        }
        return IntegrityResult(valid = true, entriesVerified = entries.size)
    }

    /** Stops at the first failing chain. */
    open suspend fun verifyAllChains(): IntegrityResult {
        var total = 0
        for (player in getTrackedPlayers()) {
            val result = verifyChainIntegrity(player)
            if (!result.valid) return result
            total += result.entriesVerified
        }
        return IntegrityResult(valid = true, entriesVerified = total)
    }

    /**
     * A player's entries oldest first. Backends must order by a monotonic insertion key (SQLite
     * rowid, Redis and Memory list order), not timestamp, or same-millisecond bursts read as
     * chain breaks.
     */
    protected abstract suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry>

    companion object {
        /** materials.yml calls tmar_limits a one-minute allowance. */
        const val TMAR_WINDOW_MINUTES = 1

        /**
         * Only items that came into being count toward the rate. Taking your own items back out of
         * a chest, a frame or a mob, a plugin delivery and the plugin's own corrections do not.
         */
        private val NOT_ACQUISITIONS = setOf(
            LedgerAction.CONTAINER_TAKE, LedgerAction.ENTITY_TAKE, LedgerAction.FRAME_TAKE,
            LedgerAction.ADMIN_GIVE, LedgerAction.RECEIVE, LedgerAction.LEFT_CREATIVE, LedgerAction.RECONCILE
        )

        fun countsTowardRate(entry: LedgerEntry): Boolean =
            entry.quantity > 0 && entry.action !in NOT_ACQUISITIONS

        suspend fun create(plugin: JavaPlugin): LedgerStorage {
            val backend = (plugin.config.getString("storage.backend", "SQLITE") ?: "SQLITE").uppercase()
            val logger = plugin.logger
            return when (backend) {
                "REDIS" -> {
                    val host = plugin.config.getString("redis.host", "localhost") ?: "localhost"
                    val port = plugin.config.getInt("redis.port", 6379)
                    if (port !in 1..65535) {
                        logger.severe("[Ledger] Invalid redis.port ($port) in config.yml. Must be between 1 and 65535.")
                        logger.severe("[Ledger] The plugin will not fall back to a default port or local file.")
                        throw IllegalArgumentException("Invalid redis.port ($port): must be between 1 and 65535")
                    }
                    val pw = plugin.config.getString("redis.password", "")
                    // Older configs carry both keys, but only ledger.redis_database was ever
                    // read, so it must keep winning or those servers silently change database.
                    val db = (if (plugin.config.contains("ledger.redis_database"))
                        plugin.config.getInt("ledger.redis_database", 1)
                    else plugin.config.getInt("redis.database", 1)).coerceAtLeast(0)
                    val timeout = plugin.config.getLong("redis.timeout", 10L).coerceAtLeast(1L)
                    try {
                        RedisLedgerStorage.create(
                            host, port, pw, db, timeout, logger,
                            username = plugin.config.getString("redis.username", ""),
                            tls = plugin.config.getBoolean("redis.tls", false)
                        )
                    } catch (e: Exception) {
                        logger.severe("[Ledger] Could not reach the Redis database at $host:$port.")
                        logger.severe("[Ledger] Check that Redis is running, and that redis.host, redis.port and redis.password in config.yml are right.")
                        logger.severe("[Ledger] The plugin will not fall back to its own file, because that would quietly split your records across servers.")
                        throw e
                    }
                }
                "MEMORY" -> MemoryLedgerStorage(logger)
                "SQLITE" -> createSqlite(plugin, logger)
                else -> {
                    logger.severe("[Ledger] Unknown storage.backend '$backend' in config.yml. Valid values are SQLITE, REDIS, or MEMORY.")
                    logger.severe("[Ledger] Refusing to fall back to SQLITE automatically. Fix storage.backend and restart.")
                    throw IllegalArgumentException("Unknown storage.backend '$backend'")
                }
            }
        }

        private suspend fun createSqlite(plugin: JavaPlugin, logger: Logger): LedgerStorage = try {
            SqliteLedgerStorage.create(plugin, logger)
        } catch (e: Exception) {
            logger.severe("[Ledger] Could not open the ledger database in ${plugin.dataFolder.absolutePath}.")
            logger.severe("[Ledger] The usual causes are a full disk, a read-only plugin folder, or a second server using the same folder.")
            throw e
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
    val errorArgs: Map<String, String> = emptyMap()
)
