package com.esmpfun.antidupe.ledger

import io.lettuce.core.ExperimentalLettuceCoroutinesApi
import io.lettuce.core.Range
import io.lettuce.core.RedisClient
import io.lettuce.core.RedisNoScriptException
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.coroutines
import io.lettuce.core.api.coroutines.RedisCoroutinesCommands
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.future.await
import org.bukkit.Material
import org.json.JSONObject
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.logging.Logger
import kotlin.random.Random

@OptIn(ExperimentalLettuceCoroutinesApi::class)
class RedisLedgerStorage internal constructor(
    private val client: RedisClient,
    private val connection: StatefulRedisConnection<String, String>,
    private val redis: RedisCoroutinesCommands<String, String>,
    logger: Logger,
    keyPrefix: String = "",
    pubSubSync: Boolean = true,
    database: Int = 0
) : LedgerStorage(logger) {

    override val backendName: String = "Redis"
    internal override val sharedBackend: Boolean = true
    private val instanceId: String = UUID.randomUUID().toString()
    private val pfx: String = normalizePrefix(keyPrefix)
    @Volatile private var eventBusListener: EventBusListener? = null
    private val eventBus: RedisEventBus? = if (pubSubSync) {
        RedisEventBus(pfx, instanceId, logger, connection, client, database) { eventBusListener }
    } else null

    private val keyEntry = "${pfx}ledger:entry:"
    private val keySecret = "${pfx}ledger:secret:"
    private val keyPlayerEntries = "${pfx}ledger:player:"   // {uuid}:entries (ZSET by ts), {uuid}:chain (LIST insertion order)
    private val keyGlobalTip = "${pfx}ledger:tip"            // display only, last-write-wins
    private val keyPlayerTip = "${pfx}ledger:tip:"           // {uuid} -> per-player chain tip
    private val keyBalance = "${pfx}balance:"
    private val keyRecent = "${pfx}ledger:recent:"
    private val keyBaselineClaim = "${pfx}ledger:baseline-claim:"
    private val keyWorldStock = "${pfx}ledger:worldstock:"
    private val keySeedState = "${pfx}ledger:worldstock:seed-state"
    private val keySeedLease = "${pfx}ledger:worldstock:seed-lease"
    private val keyMetaChainMigrated = "${pfx}ledger:meta:chain-migration-done"
    /** Per player, the materials they have a balance key for, so reading them needs no SCAN. */
    private val keyBalanceIndex = "${pfx}ledger:balance-index:"
    private val keyPickup = "${pfx}pickup:"
    private val keyPendingEnforce = "${pfx}ledger:pending-enforce:"
    private val keySuspicion = "${pfx}ledger:suspicion"

    companion object {
        /** In the index once it was filled from a SCAN, which covers balances written before it existed. */
        private const val INDEX_COMPLETE = "_"
        /** Long enough for the snapshot and the marker write; the marker guards every later join. */
        private const val BASELINE_CLAIM_SECONDS = 60L
        private const val SCAN_BATCH = 500L
        private const val MGET_BATCH = 500
        private const val MAX_CAS_RETRIES = 200

        internal fun normalizePrefix(raw: String): String {
            val trimmed = raw.trim()
            return if (trimmed.isEmpty() || trimmed.endsWith(":")) trimmed else "$trimmed:"
        }

        internal fun rangeStop(offset: Long, limit: Long): Long =
            if (limit - 1L > Long.MAX_VALUE - offset) Long.MAX_VALUE else offset + limit - 1L

        private fun sha1(script: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(script.toByteArray(Charsets.UTF_8)))

        /**
         * Atomic compare-and-swap ledger append. Avoids WATCH/MULTI/EXEC across auto-reconnects
         * and prevents partial writes or JVM-wide blocking on one mutex.
         */
        private val APPEND_SCRIPT = """
            if ARGV[1] == '1' then
              local tip = redis.call('GET', KEYS[4])
              local cur = ''
              if tip then
                cur = string.match(tip, '"lastHash"%s*:%s*"([^"]*)"') or ''
              end
              if cur ~= ARGV[2] then
                return 0
              end
            end
            redis.call('SET', KEYS[1], ARGV[3])
            redis.call('ZADD', KEYS[2], tonumber(ARGV[4]), ARGV[5])
            redis.call('RPUSH', KEYS[3], ARGV[5])
            redis.call('SET', KEYS[4], ARGV[6])
            redis.call('SET', KEYS[5], ARGV[6])
            redis.call('INCRBY', KEYS[6], tonumber(ARGV[7]))
            redis.call('SADD', KEYS[7], ARGV[8])
            if ARGV[9] == '1' then
              redis.call('ZADD', KEYS[8], tonumber(ARGV[4]), ARGV[10])
              redis.call('ZREMRANGEBYSCORE', KEYS[8], '-inf', tonumber(ARGV[11]))
              redis.call('EXPIRE', KEYS[8], tonumber(ARGV[12]))
            end
            return 1
        """.trimIndent()
        private val APPEND_SHA = sha1(APPEND_SCRIPT)

        /**
         * Swaps the oldest ARGV[1] chain ids for the given ones, newest first, in one step. Does
         * nothing if the last of them is no longer ARGV[2]: another server compacted it first.
         */
        private val REPLACE_PREFIX_SCRIPT = """
            if redis.call('LINDEX', KEYS[1], tonumber(ARGV[1]) - 1) ~= ARGV[2] then return 0 end
            redis.call('LTRIM', KEYS[1], tonumber(ARGV[1]), -1)
            for i = 3, #ARGV do redis.call('LPUSH', KEYS[1], ARGV[i]) end
            return 1
        """.trimIndent()
        private val REPLACE_PREFIX_SHA = sha1(REPLACE_PREFIX_SCRIPT)

        private val DRAWDOWN_SCRIPT = """
            local cur = tonumber(redis.call('HGET', KEYS[1], ARGV[1]) or '0')
            local amt = tonumber(ARGV[2])
            if cur <= 0 or amt <= 0 then return 0 end
            local drawn = math.min(cur, amt)
            redis.call('HSET', KEYS[1], ARGV[1], tostring(cur - drawn))
            return drawn
        """.trimIndent()
        private val DRAWDOWN_SHA = sha1(DRAWDOWN_SCRIPT)

        private val CONSUME_SCRIPT = """
            local amt = tonumber(ARGV[2])
            local thresh = tonumber(ARGV[3])
            local rdy = ARGV[4] == '1'
            if amt <= 0 then return 0 end
            local left = redis.call('HINCRBY', KEYS[1], ARGV[1], -amt)
            if left >= 0 then return 0 end
            if not rdy then
              redis.call('HSET', KEYS[1], ARGV[1], '0')
              return 0
            end
            local deficit = -left
            if deficit < thresh then return 0 end
            redis.call('HSET', KEYS[1], ARGV[1], '0')
            return deficit
        """.trimIndent()
        private val CONSUME_SHA = sha1(CONSUME_SCRIPT)

        private val LIVE_VERDICT_LUA = """
            local function liveVerdict(raw, now)
              if not raw then return nil end
              local ok, rec = pcall(cjson.decode, raw)
              if not ok or type(rec) ~= 'table' or rec.confirmed ~= true then return nil end
              local ends = tonumber(rec.expiresAt) or 0
              if ends > 0 and now >= ends then return nil end
              return rec
            end
        """.trimIndent()

        private val SAVE_SUSPICION_SCRIPT = LIVE_VERDICT_LUA + "\n" + """
            local json = ARGV[2]
            if ARGV[3] == '0' then
              local old = liveVerdict(redis.call('HGET', KEYS[1], ARGV[1]), tonumber(ARGV[4]))
              if old then
                local rec = cjson.decode(json)
                for _, f in ipairs({'confirmed', 'confirmedBy', 'confirmedAt', 'expiresAt', 'reason'}) do
                  rec[f] = old[f]
                end
                json = cjson.encode(rec)
              end
            end
            redis.call('HSET', KEYS[1], ARGV[1], json)
            return 1
        """.trimIndent()
        private val SAVE_SUSPICION_SHA = sha1(SAVE_SUSPICION_SCRIPT)

        private val FADE_SUSPICION_SCRIPT = LIVE_VERDICT_LUA + "\n" + """
            if liveVerdict(redis.call('HGET', KEYS[1], ARGV[1]), tonumber(ARGV[2])) then return 0 end
            return redis.call('HDEL', KEYS[1], ARGV[1])
        """.trimIndent()
        private val FADE_SUSPICION_SHA = sha1(FADE_SUSPICION_SCRIPT)

        private val RENEW_LEASE_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('EXPIRE', KEYS[1], tonumber(ARGV[2]))
            end
            return 0
        """.trimIndent()
        private val RENEW_LEASE_SHA = sha1(RENEW_LEASE_SCRIPT)

        private val RELEASE_LEASE_SCRIPT = """
            if redis.call('GET', KEYS[1]) == ARGV[1] then
              return redis.call('DEL', KEYS[1])
            end
            return 0
        """.trimIndent()
        private val RELEASE_LEASE_SHA = sha1(RELEASE_LEASE_SCRIPT)

        suspend fun create(
            host: String, port: Int, password: String?, database: Int,
            timeoutSeconds: Long, logger: Logger, username: String? = null, tls: Boolean = false,
            keyPrefix: String = "", pubSubSync: Boolean = true
        ): RedisLedgerStorage {
            val cmdTimeout = java.time.Duration.ofSeconds(timeoutSeconds.coerceAtLeast(1))
            val normalizedPrefix = normalizePrefix(keyPrefix)
            // Built field by field, so a password with @, # or / in it works as typed and never
            // ends up in an error message.
            val uri = io.lettuce.core.RedisURI.builder()
                .withHost(host)
                .withPort(port)
                .withDatabase(database)
                .withTimeout(cmdTimeout)
                .withSsl(tls)
                .apply {
                    if (!password.isNullOrBlank()) {
                        if (username.isNullOrBlank()) withPassword(password.toCharArray())
                        else withAuthentication(username, password.toCharArray())
                    }
                }
                .build()
            val client = RedisClient.create(uri)
            var connection: StatefulRedisConnection<String, String>? = null
            try {
                connection = client.connect().apply { timeout = cmdTimeout }
                val coroutines = connection.coroutines()
                val pong = coroutines.ping()
                if (pong != "PONG") {
                    throw IllegalStateException("Redis connection failed: expected PONG, got $pong")
                }
                val prefixNote = if (normalizedPrefix.isEmpty()) "" else ", prefix '$normalizedPrefix'"
                val tlsNote = if (tls) ", TLS" else ""
                logger.info("[Ledger] Connected to Redis at $host:$port (database $database$prefixNote$tlsNote)")
                val evictionPolicy = runCatching {
                    coroutines.configGet("maxmemory-policy")?.get("maxmemory-policy")?.lowercase()
                }.getOrNull()
                if (evictionPolicy != null && evictionPolicy != "noeviction") {
                    logger.warning(
                        "[Ledger] Redis maxmemory-policy is '$evictionPolicy'. Set it to 'noeviction' so Redis" +
                            " never deletes ledger records or the shared mark-signing key when memory fills up."
                    )
                }
                return RedisLedgerStorage(client, connection, coroutines, logger, normalizedPrefix, pubSubSync, database)
            } catch (t: Throwable) {
                runCatching { connection?.close() }
                runCatching { client.shutdown(100, 500, TimeUnit.MILLISECONDS) }
                throw t
            }
        }
    }

    private fun isNoScript(t: Throwable?): Boolean {
        var cur = t
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur is RedisNoScriptException) return true
            if (cur.message?.contains("NOSCRIPT", ignoreCase = true) == true) return true
            cur = cur.cause
            depth++
        }
        return false
    }

    private suspend fun evalLong(script: String, sha: String, keys: Array<String>, vararg args: String): Long {
        val async = connection.async()
        return try {
            async.evalsha<Long>(sha, ScriptOutputType.INTEGER, keys, *args).await() ?: 0L
        } catch (e: Exception) {
            if (!isNoScript(e)) throw e
            async.eval<Long>(script, ScriptOutputType.INTEGER, keys, *args).await() ?: 0L
        }
    }

    override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int =
        clampToInt(redis.hincrby(keyWorldStock + owner, material.name, delta.toLong()) ?: 0L)

    override suspend fun setWorldStock(owner: UUID, material: Material, value: Int) {
        redis.hset(keyWorldStock + owner, material.name, value.toString())
    }

    override suspend fun drawDownWorldStock(owner: UUID, material: Material, amount: Int): Int {
        if (amount <= 0) return 0
        return clampToInt(evalLong(DRAWDOWN_SCRIPT, DRAWDOWN_SHA, arrayOf(keyWorldStock + owner), material.name, amount.toString()))
    }

    override suspend fun consumeWorldStock(
        owner: UUID,
        material: Material,
        amount: Int,
        threshold: Int,
        ready: Boolean
    ): Int {
        if (amount <= 0) return 0
        return clampToInt(
            evalLong(
                CONSUME_SCRIPT,
                CONSUME_SHA,
                arrayOf(keyWorldStock + owner),
                material.name,
                amount.toString(),
                threshold.coerceAtLeast(1).toString(),
                if (ready) "1" else "0"
            )
        )
    }

    override suspend fun tryClaimWorldStockSeed(leaseSeconds: Long): SeedClaim {
        if (isWorldStockSeedDone()) return SeedClaim.ALREADY_DONE
        val ttl = leaseSeconds.coerceAtLeast(10L)
        val acquired = redis.set(keySeedLease, instanceId, SetArgs().nx().ex(ttl)) == "OK"
        if (!acquired) return SeedClaim.IN_PROGRESS
        if (isWorldStockSeedDone()) {
            releaseWorldStockSeedLease()
            return SeedClaim.ALREADY_DONE
        }
        return SeedClaim.CLAIMED
    }

    private suspend fun isWorldStockSeedDone(): Boolean {
        if (redis.get(keySeedState) == "DONE") return true
        val legacyStone = redis.hget(keyWorldStock + WorldStock.SEED_MARKER, Material.STONE.name)?.toIntOrNull()
        if (legacyStone == 2) return true
        val legacyAir = redis.hget(keyWorldStock + WorldStock.SEED_MARKER, Material.AIR.name)?.toIntOrNull()
        return legacyAir != null && legacyAir >= 1 && legacyStone == null
    }

    override suspend fun renewWorldStockSeedLease(leaseSeconds: Long) {
        evalLong(RENEW_LEASE_SCRIPT, RENEW_LEASE_SHA, arrayOf(keySeedLease), instanceId, leaseSeconds.coerceAtLeast(10L).toString())
    }

    override suspend fun completeWorldStockSeed() {
        redis.set(keySeedState, "DONE")
        redis.hset(keyWorldStock + WorldStock.SEED_MARKER, Material.AIR.name, "1")
        redis.hset(keyWorldStock + WorldStock.SEED_MARKER, Material.STONE.name, "2")
        releaseWorldStockSeedLease()
    }

    override suspend fun releaseWorldStockSeedLease() {
        evalLong(RELEASE_LEASE_SCRIPT, RELEASE_LEASE_SHA, arrayOf(keySeedLease), instanceId)
    }

    override suspend fun isLegacyChainMigrationDone(): Boolean = redis.get(keyMetaChainMigrated) == "1"

    override suspend fun markLegacyChainMigrationDone() {
        redis.set(keyMetaChainMigrated, "1")
    }

    override suspend fun claimBaseline(player: UUID): Boolean =
        redis.set(keyBaselineClaim + player, "1", SetArgs().nx().ex(BASELINE_CLAIM_SECONDS)) == "OK"

    override suspend fun releaseBaselineClaim(player: UUID) {
        redis.del(keyBaselineClaim + player)
    }

    override suspend fun sharedSecret(name: String, candidate: String): String {
        val key = keySecret + name
        redis.set(key, candidate, SetArgs().nx())
        return redis.get(key) ?: candidate
    }

    override suspend fun readSharedValue(name: String): String? =
        redis.get(keySecret + name)

    override suspend fun writeSharedValue(name: String, value: String) {
        redis.set(keySecret + name, value)
    }

    override fun setEventBusListener(listener: EventBusListener?) {
        eventBusListener = listener
    }

    override suspend fun publishAlertEvent(alert: DupeAlert) {
        eventBus?.publishAlert(alert)
    }

    override suspend fun publishSuspicionEvent(record: SuspicionRecord?, playerId: UUID) {
        eventBus?.publishSuspicion(playerId, record)
    }

    override suspend fun publishKeyringEvent() {
        eventBus?.publishKeyringUpdate()
    }

    override suspend fun savePendingEnforcement(record: PendingEnforcement) {
        val key = keyPendingEnforce + record.playerId
        val existingRaw = redis.hget(key, record.material.name)
        val merged = if (existingRaw != null) {
            val prev = runCatching { JSONObject(existingRaw) }.getOrNull()
            if (prev != null) {
                val prevSev = runCatching { Severity.valueOf(prev.optString("severity", "HIGH")) }.getOrDefault(Severity.HIGH)
                record.copy(
                    wanted = maxOf(prev.optInt("wanted", 0), record.wanted),
                    severity = if (prevSev.ordinal > record.severity.ordinal) prevSev else record.severity,
                    createdAt = maxOf(prev.optLong("createdAt", 0L), record.createdAt)
                )
            } else record
        } else record
        val json = JSONObject()
            .put("playerName", merged.playerName)
            .put("wanted", merged.wanted)
            .put("severity", merged.severity.name)
            .put("messageKey", merged.messageKey)
            .put("createdAt", merged.createdAt)
            .toString()
        redis.hset(key, merged.material.name, json)
        redis.expire(key, 86_400L)
    }

    override suspend fun getPendingEnforcements(player: UUID): List<PendingEnforcement> {
        val key = keyPendingEnforce + player
        val items = redis.hgetall(key).toList()
        return items.mapNotNull { kv ->
            val raw = kv.getValueOrElse(null) ?: return@mapNotNull null
            val mat = LedgerEntry.materialOrNull(kv.key) ?: return@mapNotNull null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@mapNotNull null
            val sev = runCatching { Severity.valueOf(obj.optString("severity", "HIGH")) }.getOrDefault(Severity.HIGH)
            PendingEnforcement(
                playerId = player,
                playerName = obj.optString("playerName", player.toString()),
                material = mat,
                wanted = obj.optInt("wanted", 0),
                severity = sev,
                messageKey = obj.optString("messageKey", ""),
                createdAt = obj.optLong("createdAt", System.currentTimeMillis())
            )
        }
    }

    override suspend fun deletePendingEnforcement(player: UUID, material: Material) {
        redis.hdel(keyPendingEnforce + player, material.name)
    }

    override suspend fun clearPendingEnforcements(player: UUID) {
        redis.del(keyPendingEnforce + player)
    }

    override suspend fun saveSuspicionRecord(record: SuspicionRecord) {
        val json = JSONObject()
            .put("floor", record.floor)
            .put("lastFloorBump", record.lastFloorBump)
            .put("confirmed", record.confirmed)
            .put("confirmedBy", record.confirmedBy ?: JSONObject.NULL)
            .put("confirmedAt", record.confirmedAt)
            .put("expiresAt", record.expiresAt)
            .put("reason", record.reason ?: JSONObject.NULL)
            .toString()
        evalLong(
            SAVE_SUSPICION_SCRIPT, SAVE_SUSPICION_SHA, arrayOf(keySuspicion),
            record.playerId.toString(), json, if (record.confirmed) "1" else "0", System.currentTimeMillis().toString()
        )
    }

    override suspend fun loadSuspicionRecord(player: UUID): SuspicionRecord? {
        val raw = redis.hget(keySuspicion, player.toString()) ?: return null
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        return RedisEventBus.decodeSuspicion(player, obj)
    }

    override suspend fun loadAllSuspicionRecords(): List<SuspicionRecord> {
        val all = redis.hgetall(keySuspicion).toList()
        return all.mapNotNull { kv ->
            val raw = kv.getValueOrElse(null) ?: return@mapNotNull null
            val id = runCatching { UUID.fromString(kv.key) }.getOrNull() ?: return@mapNotNull null
            val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return@mapNotNull null
            RedisEventBus.decodeSuspicion(id, obj)
        }
    }

    override suspend fun deleteSuspicionRecord(player: UUID) {
        redis.hdel(keySuspicion, player.toString())
    }

    override suspend fun deleteFadedSuspicionRecord(player: UUID) {
        evalLong(
            FADE_SUSPICION_SCRIPT, FADE_SUSPICION_SHA, arrayOf(keySuspicion),
            player.toString(), System.currentTimeMillis().toString()
        )
    }

    override suspend fun compactHistory(cutoffMs: Long, archiveDir: java.io.File?): CompactionResult {
        var playersCompacted = 0
        var entriesPruned = 0
        val archive = PrunedArchive(archiveDir)
        archive.use {
            for (player in getTrackedPlayers()) {
                val chainKey = "${keyPlayerEntries}$player:chain"
                val entriesKey = "${keyPlayerEntries}$player:entries"
                val ids = redis.lrange(chainKey, 0, -1).toList()
                if (ids.isEmpty()) continue
                val entries = fetchEntriesBatched(ids)
                // The chain is trimmed by position, so a missing entry would shift every index.
                if (entries.size != ids.size) continue
                val plan = planCompaction(player, entries, cutoffMs) ?: continue
                archive.write(plan.history)

                plan.checkpoint?.let {
                    redis.set("$keyEntry${it.id}", it.toJson())
                    redis.zadd(entriesKey, it.timestamp.toDouble(), it.id.toString())
                }
                val head = (plan.keptFromPrefix + listOfNotNull(plan.checkpoint)).map { it.id.toString() }
                val replaced = evalLong(
                    REPLACE_PREFIX_SCRIPT, REPLACE_PREFIX_SHA, arrayOf(chainKey),
                    plan.prefixSize.toString(), ids[plan.prefixSize - 1], *head.asReversed().toTypedArray()
                )
                if (replaced == 0L) {
                    plan.checkpoint?.let {
                        redis.zrem(entriesKey, it.id.toString())
                        redis.unlink("$keyEntry${it.id}")
                    }
                    continue
                }
                for (chunk in plan.pruned.map { it.id.toString() }.chunked(500)) {
                    redis.zrem(entriesKey, *chunk.toTypedArray())
                    redis.unlink(*chunk.map { "$keyEntry$it" }.toTypedArray())
                }
                playersCompacted++
                entriesPruned += plan.history.size
            }
        }
        return CompactionResult(playersCompacted, entriesPruned, archive.file)
    }

    override fun close() {
        runCatching { eventBus?.close() }
        try { connection.close() } catch (e: Exception) { logger.warning("[Ledger] connection close: ${e.message}") }
        try { client.shutdown(100, 500, TimeUnit.MILLISECONDS) } catch (e: Exception) { logger.warning("[Ledger] client shutdown: ${e.message}") }
    }

    override suspend fun appendLocked(
        player: UUID,
        build: (prevHash: String?) -> LedgerEntry
    ): LedgerEntry {
        var backoff = 2L
        repeat(MAX_CAS_RETRIES) {
            val prevHash = readPlayerTip(player)?.lastHash
            val entry = build(prevHash)
            val result = evalEntryAppend(entry, checkPrev = true, expectedPrevHash = prevHash)
            if (result == 1L) return entry
            delay(Random.nextLong(1L, backoff + 1))
            backoff = minOf(100L, backoff * 2)
        }
        throw IllegalStateException("Redis ledger append exceeded $MAX_CAS_RETRIES CAS retries for $player")
    }

    override suspend fun writeEntry(entry: LedgerEntry) {
        evalEntryAppend(entry, checkPrev = false, expectedPrevHash = null)
    }

    private suspend fun evalEntryAppend(entry: LedgerEntry, checkPrev: Boolean, expectedPrevHash: String?): Long {
        val keys = arrayOf(
            "$keyEntry${entry.id}",
            "${keyPlayerEntries}${entry.player}:entries",
            "${keyPlayerEntries}${entry.player}:chain",
            "$keyPlayerTip${entry.player}",
            keyGlobalTip,
            "$keyBalance${entry.player}:${entry.material.name}",
            "$keyBalanceIndex${entry.player}",
            "$keyRecent${entry.player}:${entry.material.name}"
        )
        val tipJson = JSONObject().apply {
            put("lastEntryId", entry.id.toString())
            put("lastHash", entry.hash)
            put("timestamp", entry.timestamp)
        }.toString()
        val rateCounted = countsTowardRate(entry)
        val cutoff = System.currentTimeMillis() - RECENT_RETENTION_MS
        return evalLong(
            APPEND_SCRIPT,
            APPEND_SHA,
            keys,
            if (checkPrev) "1" else "0",
            expectedPrevHash.orEmpty(),
            entry.toJson(),
            entry.timestamp.toString(),
            entry.id.toString(),
            tipJson,
            entry.quantity.toString(),
            entry.material.name,
            if (rateCounted) "1" else "0",
            "${entry.quantity}:${entry.id}",
            cutoff.toString(),
            RECENT_TTL_SECONDS.toString()
        )
    }

    override suspend fun readPlayerTip(player: UUID): ChainTip? {
        val tipJson = redis.get("$keyPlayerTip$player") ?: return null
        val obj = JSONObject(tipJson)
        return ChainTip(UUID.fromString(obj.getString("lastEntryId")), obj.getString("lastHash"), obj.getLong("timestamp"))
    }

    override suspend fun getTip(): ChainTip? {
        val tipJson = redis.get(keyGlobalTip) ?: return null
        val obj = JSONObject(tipJson)
        return ChainTip(UUID.fromString(obj.getString("lastEntryId")), obj.getString("lastHash"), obj.getLong("timestamp"))
    }

    override suspend fun getTrackedPlayers(): Set<UUID> {
        return scanKeys("${keyPlayerEntries}*:entries").mapNotNullTo(mutableSetOf()) { key ->
            val uuidStr = key.removePrefix(keyPlayerEntries).removeSuffix(":entries")
            try { UUID.fromString(uuidStr) } catch (e: IllegalArgumentException) { null }
        }
    }

    override suspend fun getEntry(id: UUID): LedgerEntry? {
        val json = redis.get("$keyEntry$id") ?: return null
        return LedgerEntry.fromJson(json)
    }

    override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int {
        val aliases = LedgerEntry.legacyNamesFor(material)
        if (aliases.isEmpty()) {
            return redis.get("$keyBalance$player:${material.name}")?.toLongOrNull()?.let(::clampToInt) ?: 0
        }
        val keys = Array(1 + aliases.size) { i ->
            val name = if (i == 0) material.name else aliases[i - 1]
            "$keyBalance$player:$name"
        }
        val sum = redis.mget(*keys).toList().sumOf { kv ->
            kv.getValueOrElse(null)?.toLongOrNull() ?: 0L
        }
        return clampToInt(sum)
    }

    override suspend fun getBalances(player: UUID, materials: Collection<Material>): Map<Material, Int> {
        if (materials.isEmpty()) return emptyMap()
        val list = materials.toList()
        val keyList = ArrayList<String>(list.size)
        val keyOwners = ArrayList<Material>(list.size)
        for (material in list) {
            keyList.add("$keyBalance$player:${material.name}")
            keyOwners.add(material)
            for (legacy in LedgerEntry.legacyNamesFor(material)) {
                keyList.add("$keyBalance$player:$legacy")
                keyOwners.add(material)
            }
        }
        val totals = HashMap<Material, Long>(list.size)
        for (m in list) totals[m] = 0L
        var idx = 0
        while (idx < keyList.size) {
            val end = minOf(idx + MGET_BATCH, keyList.size)
            val chunkKeys = Array(end - idx) { keyList[idx + it] }
            val values = redis.mget(*chunkKeys).toList()
            for (i in 0 until (end - idx)) {
                val delta = values.getOrNull(i)?.getValueOrElse(null)?.toLongOrNull() ?: 0L
                if (delta != 0L) {
                    val mat = keyOwners[idx + i]
                    totals[mat] = (totals[mat] ?: 0L) + delta
                }
            }
            idx = end
        }
        val out = HashMap<Material, Int>(list.size)
        for (m in list) out[m] = clampToInt(totals[m] ?: 0L)
        return out
    }

    override suspend fun getAllBalances(player: UUID): Map<Material, Int> {
        val indexKey = "$keyBalanceIndex$player"
        val indexed = redis.smembers(indexKey).toList()
        val keys = if (INDEX_COMPLETE in indexed) {
            indexed.filter { it != INDEX_COMPLETE }.map { "$keyBalance$player:$it" }
        } else {
            scanKeys("$keyBalance$player:*").also { found ->
                redis.sadd(indexKey, INDEX_COMPLETE, *found.map { it.substringAfterLast(":") }.toTypedArray())
            }
        }
        if (keys.isEmpty()) return emptyMap()
        val totals = mutableMapOf<Material, Long>()
        for (chunk in keys.chunked(MGET_BATCH)) {
            val values = redis.mget(*chunk.toTypedArray()).toList()
            for (i in chunk.indices) {
                val mat = LedgerEntry.materialOrNull(chunk[i].substringAfterLast(":")) ?: continue
                val bal = values.getOrNull(i)?.getValueOrElse(null)?.toLongOrNull() ?: 0L
                if (bal != 0L) totals.merge(mat, bal, Long::plus)
            }
        }
        val out = mutableMapOf<Material, Int>()
        for ((mat, sum) in totals) {
            val clamped = clampToInt(sum)
            if (clamped != 0) out[mat] = clamped
        }
        return out
    }

    override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int {
        val recentKey = "$keyRecent$player:${material.name}"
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
        if (limit <= 0 || offset < 0) return emptyList()
        val chainKey = "${keyPlayerEntries}$player:chain"
        val len = redis.llen(chainKey) ?: 0L
        if (len > 0L) {
            if (offset >= len) return emptyList()
            val end = len - 1L - offset
            val start = (end - (limit - 1L).coerceAtMost(end)).coerceAtLeast(0L)
            val ids = redis.lrange(chainKey, start, end).toList().asReversed()
            return fetchEntriesBatched(ids)
        }
        val key = "${keyPlayerEntries}$player:entries"
        val stop = rangeStop(offset, limit)
        @Suppress("DEPRECATION")
        val ids = connection.async().zrevrange(key, offset, stop).await()
        return fetchEntriesBatched(ids)
    }

    override suspend fun getPlayerEntriesAscending(player: UUID, limit: Long, offset: Long): List<LedgerEntry> {
        if (limit <= 0 || offset < 0) return emptyList()
        val chainKey = "${keyPlayerEntries}$player:chain"
        val stop = rangeStop(offset, limit)
        var ids = redis.lrange(chainKey, offset, stop).toList()
        if (ids.isEmpty() && offset == 0L && (redis.llen(chainKey) ?: 0L) == 0L) {
            val entriesKey = "${keyPlayerEntries}$player:entries"
            @Suppress("DEPRECATION")
            ids = connection.async().zrange(entriesKey, offset, stop).await()
        }
        return fetchEntriesBatched(ids)
    }

    // Every write already trims its window and sets it to expire, and reads skip anything older,
    // so walking the whole keyspace for it every few minutes would only add load.
    override suspend fun pruneRecentWindows() {}

    override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> {
        val chainKey = "${keyPlayerEntries}$player:chain"
        val ids = redis.lrange(chainKey, 0, -1).toList()  // insertion order, oldest first
        return fetchEntriesBatched(ids)
    }

    override suspend fun forEachPlayerChainEntry(
        player: UUID,
        afterResetOnly: Boolean,
        consumer: suspend (LedgerEntry) -> Unit
    ) {
        val chainKey = "${keyPlayerEntries}$player:chain"
        val ids = redis.lrange(chainKey, 0, -1).toList()
        if (ids.isEmpty()) return
        if (afterResetOnly) {
            val entries = fetchEntriesBatched(ids)
            val start = entries.indexOfLast { it.isChainReset() }.coerceAtLeast(0)
            for (i in start until entries.size) consumer(entries[i])
            return
        }
        for (chunk in ids.chunked(MGET_BATCH)) {
            val keys = Array(chunk.size) { "$keyEntry${chunk[it]}" }
            val values = redis.mget(*keys).toList()
            for (kv in values) {
                val json = kv.getValueOrElse(null) ?: continue
                consumer(LedgerEntry.fromJson(json))
            }
        }
    }

    override suspend fun readChainForVerification(player: UUID): ChainReadResult {
        val chainKey = "${keyPlayerEntries}$player:chain"
        val ids = redis.lrange(chainKey, 0, -1).toList()
        if (ids.isEmpty()) return ChainReadResult(emptyList())
        val pairs = ArrayList<Pair<String, LedgerEntry?>>(ids.size)
        for (chunk in ids.chunked(MGET_BATCH)) {
            val keys = Array(chunk.size) { "$keyEntry${chunk[it]}" }
            val values = redis.mget(*keys).toList()
            for (i in chunk.indices) {
                val json = values.getOrNull(i)?.getValueOrElse(null)
                pairs.add(chunk[i] to json?.let { LedgerEntry.fromJson(it) })
            }
        }
        val resetIdx = pairs.indexOfLast { it.second?.isChainReset() == true }
        val start = if (resetIdx >= 0) resetIdx else 0
        for (i in start until pairs.size) {
            if (pairs[i].second == null) {
                val missingId = runCatching { UUID.fromString(pairs[i].first) }.getOrElse { UUID(0L, 0L) }
                return ChainReadResult(emptyList(), missingEntryIdAfterReset = missingId)
            }
        }
        return ChainReadResult(pairs.mapNotNull { it.second })
    }

    private suspend fun fetchEntriesBatched(ids: List<String>): List<LedgerEntry> {
        if (ids.isEmpty()) return emptyList()
        val out = ArrayList<LedgerEntry>(ids.size)
        for (chunk in ids.chunked(MGET_BATCH)) {
            val keys = Array(chunk.size) { "$keyEntry${chunk[it]}" }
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
        val key = "$keyPickup$entityUuid"
        val now = System.currentTimeMillis()
        val value = "$playerUuid|${material.name}|$amount|$now"
        val ttlSeconds = 30L * 86_400L
        val setResult = redis.set(key, value, SetArgs.Builder.nx().ex(ttlSeconds))
        if (setResult == "OK") return null
        return getEntityPickup(entityUuid)
    }

    override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? {
        val existing = redis.get("$keyPickup$entityUuid") ?: return null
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
