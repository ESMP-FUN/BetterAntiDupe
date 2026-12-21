package com.esmpfun.antidupe.ledger

import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.Range
import io.lettuce.core.RedisClient
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.api.coroutines.RedisCoroutinesCommands
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlin.random.Random
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.bukkit.Material
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

@OptIn(ExperimentalLettuceCoroutinesApi::class)
class RedisLedgerStorage internal constructor(
    private val client: RedisClient,
    private val connection: StatefulRedisConnection<String, String>,
    private val txConnection: StatefulRedisConnection<String, String>,
    private val redis: RedisCoroutinesCommands<String, String>,
    logger: Logger
) : LedgerStorage(logger) {

    override val sharedBackend: Boolean = true

    companion object {
        private const val KEY_ENTRY = "ledger:entry:"
        private const val KEY_SECRET = "ledger:secret:"
        private const val KEY_PLAYER_ENTRIES = "ledger:player:"   // {uuid}:entries (ZSET by ts), {uuid}:chain (LIST insertion order)
        private const val KEY_GLOBAL_TIP = "ledger:tip"            // display only, last-write-wins
        private const val KEY_PLAYER_TIP = "ledger:tip:"           // {uuid} -> per-player chain tip
        private const val KEY_BALANCE = "balance:"
        private const val KEY_RECENT = "ledger:recent:"
        private const val KEY_BASELINE_CLAIM = "ledger:baseline-claim:"
        private const val KEY_WORLD_STOCK = "ledger:worldstock:"
        /** Per player, the materials they have a balance key for, so reading them needs no SCAN. */
        private const val KEY_BALANCE_INDEX = "ledger:balance-index:"
        /** In the index once it was filled from a SCAN, which covers balances written before it existed. */
        private const val INDEX_COMPLETE = "_"
        /** Long enough for the snapshot and the marker write; the marker guards every later join. */
        private const val BASELINE_CLAIM_SECONDS = 60L
        private const val SCAN_BATCH = 500L
        private const val MGET_BATCH = 500
        private const val RECENT_WINDOW_MS = 5 * 60 * 1000L
        private const val RECENT_TTL_SECONDS = 360L

        suspend fun create(
            host: String, port: Int, password: String?, database: Int,
            timeoutSeconds: Long, logger: Logger, username: String? = null, tls: Boolean = false
        ): RedisLedgerStorage {
            // Built field by field, so a password with @, # or / in it works as typed and never
            // ends up in an error message.
            val uri = io.lettuce.core.RedisURI.builder()
                .withHost(host)
                .withPort(port)
                .withDatabase(database)
                .withSsl(tls)
                .apply {
                    if (!password.isNullOrBlank()) {
                        if (username.isNullOrBlank()) withPassword(password.toCharArray())
                        else withAuthentication(username, password.toCharArray())
                    }
                }
                .build()
            val client = RedisClient.create(uri)
            // Lettuce's own default is far too long to hold a ledger write for if the Redis
            // box stops answering.
            val cmdTimeout = java.time.Duration.ofSeconds(timeoutSeconds.coerceAtLeast(1))
            val connection = client.connect().apply { timeout = cmdTimeout }
            // MULTI/EXEC is connection scoped, so writes get their own connection and a
            // concurrent read is never swallowed into a write's transaction.
            val txConnection = client.connect().apply { timeout = cmdTimeout }
            val coroutines = connection.coroutines()
            val pong = coroutines.ping()
            if (pong != "PONG") {
                connection.close(); txConnection.close(); client.shutdown()
                throw IllegalStateException("Redis connection failed: expected PONG, got $pong")
            }
            logger.info("[Ledger] Connected to Redis at $host:$port")
            return RedisLedgerStorage(client, connection, txConnection, coroutines, logger)
        }
    }

    override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int =
        clampToInt(redis.hincrby(KEY_WORLD_STOCK + owner, material.name, delta.toLong()) ?: 0L)

    override suspend fun setWorldStock(owner: UUID, material: Material, value: Int) {
        redis.hset(KEY_WORLD_STOCK + owner, material.name, value.toString())
    }

    override suspend fun claimBaseline(player: UUID): Boolean =
        redis.set(KEY_BASELINE_CLAIM + player, "1", SetArgs().nx().ex(BASELINE_CLAIM_SECONDS)) == "OK"

    override suspend fun sharedSecret(name: String, candidate: String): String {
        val key = KEY_SECRET + name
        redis.set(key, candidate, SetArgs().nx())
        return redis.get(key) ?: candidate
    }

    override fun close() {
        try { connection.close() } catch (e: Exception) { logger.warning("[Ledger] connection close: ${e.message}") }
        try { txConnection.close() } catch (e: Exception) { logger.warning("[Ledger] tx connection close: ${e.message}") }
        try { client.shutdown(100, 500, TimeUnit.MILLISECONDS) } catch (e: Exception) { logger.warning("[Ledger] client shutdown: ${e.message}") }
    }

    /**
     * One mutex for every append, not one per player: transactions are connection scoped, so two
     * players writing at once would interleave on [txConnection]. Writes use the sync command
     * API because lettuce's coroutine API has no transactions.
     */
    private val txMutex = Mutex()

    override suspend fun appendLocked(
        player: UUID,
        build: (prevHash: String?) -> LedgerEntry
    ): LedgerEntry {
        val tipKey = "$KEY_PLAYER_TIP$player"
        var backoff = 2L
        while (true) {
            val committed = txMutex.withLock {
                withContext(Dispatchers.IO) {
                    val sync = txConnection.sync()
                    var inMulti = false
                    try {
                        sync.watch(tipKey)
                        val prevHash = sync.get(tipKey)?.let { JSONObject(it).getString("lastHash") }
                        val entry = build(prevHash)
                        sync.multi()
                        inMulti = true
                        queueEntry(sync, entry)
                        val result = sync.exec()
                        inMulti = false
                        if (result.wasDiscarded()) null else entry
                    } catch (e: Exception) {
                        // A lost EXEC reply might mean the write committed. Never replay it blindly.
                        if (inMulti) try { sync.discard() } catch (_: Exception) {}
                        try { sync.unwatch() } catch (_: Exception) {}
                        throw e
                    }
                }
            }
            if (committed != null) return committed
            // Only an explicit WATCH conflict is safe to retry. Keep the caller pending until
            // success or cancellation, releasing the connection for other players between tries.
            delay(Random.nextLong(1L, backoff + 1))
            backoff = minOf(100L, backoff * 2)
        }
    }

    override suspend fun writeEntry(entry: LedgerEntry): Unit = txMutex.withLock {
        withContext(Dispatchers.IO) {
            val sync = txConnection.sync()
            sync.multi()
            try {
                queueEntry(sync, entry)
                sync.exec()
            } catch (e: Exception) {
                try { sync.discard() } catch (_: Exception) {}
                throw e
            }
        }
    }

    private fun queueEntry(sync: io.lettuce.core.api.sync.RedisCommands<String, String>, entry: LedgerEntry) {
        val entryKey = "$KEY_ENTRY${entry.id}"
        val playerEntriesKey = "${KEY_PLAYER_ENTRIES}${entry.player}:entries"
        val playerChainKey = "${KEY_PLAYER_ENTRIES}${entry.player}:chain"
        val balanceKey = "$KEY_BALANCE${entry.player}:${entry.material.name}"
        val recentKey = "$KEY_RECENT${entry.player}:${entry.material.name}"

        val tipJson = JSONObject().apply {
            put("lastEntryId", entry.id.toString())
            put("lastHash", entry.hash)
            put("timestamp", entry.timestamp)
        }.toString()

        sync.set(entryKey, entry.toJson())
        sync.zadd(playerEntriesKey, entry.timestamp.toDouble(), entry.id.toString())
        // Append-order list for chain verification: the ZSET above ties on same-ms writes.
        sync.rpush(playerChainKey, entry.id.toString())
        sync.set("$KEY_PLAYER_TIP${entry.player}", tipJson)
        sync.set(KEY_GLOBAL_TIP, tipJson)
        sync.incrby(balanceKey, entry.quantity.toLong())
        sync.sadd("$KEY_BALANCE_INDEX${entry.player}", entry.material.name)
        if (countsTowardRate(entry)) {
            sync.zadd(recentKey, entry.timestamp.toDouble(), "${entry.quantity}:${entry.id}")
            val cutoff = System.currentTimeMillis() - RECENT_WINDOW_MS
            sync.zremrangebyscore(recentKey, Range.create(Double.NEGATIVE_INFINITY, cutoff.toDouble()))
            sync.expire(recentKey, RECENT_TTL_SECONDS)
        }
    }

    override suspend fun readPlayerTip(player: UUID): ChainTip? {
        val tipJson = redis.get("$KEY_PLAYER_TIP$player") ?: return null
        val obj = JSONObject(tipJson)
        return ChainTip(UUID.fromString(obj.getString("lastEntryId")), obj.getString("lastHash"), obj.getLong("timestamp"))
    }

    override suspend fun getTip(): ChainTip? {
        val tipJson = redis.get(KEY_GLOBAL_TIP) ?: return null
        val obj = JSONObject(tipJson)
        return ChainTip(UUID.fromString(obj.getString("lastEntryId")), obj.getString("lastHash"), obj.getLong("timestamp"))
    }

    override suspend fun getTrackedPlayers(): Set<UUID> {
        return scanKeys("${KEY_PLAYER_ENTRIES}*:entries").mapNotNullTo(mutableSetOf()) { key ->
            val uuidStr = key.removePrefix(KEY_PLAYER_ENTRIES).removeSuffix(":entries")
            try { UUID.fromString(uuidStr) } catch (e: IllegalArgumentException) { null }
        }
    }

    override suspend fun getEntry(id: UUID): LedgerEntry? {
        val json = redis.get("$KEY_ENTRY$id") ?: return null
        return LedgerEntry.fromJson(json)
    }

    override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int {
        return redis.get("$KEY_BALANCE$player:${material.name}")?.toLongOrNull()?.let(::clampToInt) ?: 0
    }

    override suspend fun getAllBalances(player: UUID): Map<Material, Int> {
        val indexKey = "$KEY_BALANCE_INDEX$player"
        val indexed = redis.smembers(indexKey).toList()
        val keys = if (INDEX_COMPLETE in indexed) {
            indexed.filter { it != INDEX_COMPLETE }.map { "$KEY_BALANCE$player:$it" }
        } else {
            scanKeys("$KEY_BALANCE$player:*").also { found ->
                redis.sadd(indexKey, INDEX_COMPLETE, *found.map { it.substringAfterLast(":") }.toTypedArray())
            }
        }
        if (keys.isEmpty()) return emptyMap()
        val out = mutableMapOf<Material, Int>()
        for (chunk in keys.chunked(MGET_BATCH)) {
            val values = redis.mget(*chunk.toTypedArray()).toList()
            for (i in chunk.indices) {
                val mat = try { Material.valueOf(chunk[i].substringAfterLast(":")) } catch (e: IllegalArgumentException) { continue }
                val bal = values.getOrNull(i)?.getValueOrElse(null)?.toLongOrNull()?.let(::clampToInt) ?: 0
                if (bal != 0) out[mat] = bal
            }
        }
        return out
    }

    override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int {
        val recentKey = "$KEY_RECENT$player:${material.name}"
        val cutoff = System.currentTimeMillis() - windowMs
        // The coroutine API dropped ZRANGEBYSCORE and ZREVRANGE in favour of ZRANGE ... BYSCORE/REV,
        // which needs Redis 6.2. The async calls keep older Redis servers working.
        @Suppress("DEPRECATION")
        val members = connection.async()
            .zrangebyscore(recentKey, Range.create(cutoff.toDouble(), Double.POSITIVE_INFINITY)).await()
        var total = 0
        for (m in members) { m.substringBefore(':').toIntOrNull()?.let { if (it > 0) total += it } }
        return total
    }

    override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> {
        val key = "${KEY_PLAYER_ENTRIES}$player:entries"
        @Suppress("DEPRECATION")
        val ids = connection.async().zrevrange(key, offset, offset + limit - 1).await()
        return fetchEntriesBatched(ids)
    }

    // Every write already trims its window and sets it to expire, and reads skip anything older,
    // so walking the whole keyspace for it every few minutes would only add load.
    override suspend fun pruneRecentWindows() {}

    override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> {
        val chainKey = "${KEY_PLAYER_ENTRIES}$player:chain"
        val ids = redis.lrange(chainKey, 0, -1).toList()  // insertion order, oldest first
        return fetchEntriesBatched(ids)
    }

    private suspend fun fetchEntriesBatched(ids: List<String>): List<LedgerEntry> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<LedgerEntry>(ids.size)
        for (chunk in ids.chunked(MGET_BATCH)) {
            val keys = Array(chunk.size) { "$KEY_ENTRY${chunk[it]}" }
            val values = redis.mget(*keys).toList()
            for (kv in values) {
                val json = kv.getValueOrElse(null) ?: continue
                out.add(LedgerEntry.fromJson(json))
            }
        }
        return out
    }

    override suspend fun markEntityPickup(
        entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int
    ): PreviousPickup? {
        val key = "pickup:$entityUuid"
        val now = System.currentTimeMillis()
        val value = "$playerUuid|${material.name}|$amount|$now"
        val ttlSeconds = 30L * 86_400L
        val setResult = redis.set(key, value, SetArgs.Builder.nx().ex(ttlSeconds))
        if (setResult == "OK") return null
        return getEntityPickup(entityUuid)
    }

    override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? {
        val existing = redis.get("pickup:$entityUuid") ?: return null
        val parts = existing.split("|")
        if (parts.size != 4) return null
        return try {
            PreviousPickup(
                playerUuid = UUID.fromString(parts[0]),
                material = LedgerEntry.materialOrNull(parts[1]) ?: Material.AIR,
                amount = parts[2].toInt(),
                pickedUpAt = parts[3].toLong()
            )
        } catch (e: Exception) { null }
    }

    // No prunePickupHistory override: the TTL set above expires those keys.

    private suspend fun scanKeys(pattern: String): List<String> {
        val out = mutableListOf<String>()
        var cursor: ScanCursor = ScanCursor.INITIAL
        val args = ScanArgs.Builder.matches(pattern).limit(SCAN_BATCH)
        do {
            val result = redis.scan(cursor, args) ?: break
            out.addAll(result.keys)
            cursor = result
        } while (!cursor.isFinished)
        return out
    }

    /** Redis keeps 64-bit counts; a value past the Int range must cap, not read as zero. */
    private fun clampToInt(value: Long): Int = value.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
}
