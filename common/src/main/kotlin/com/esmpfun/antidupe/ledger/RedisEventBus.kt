package com.esmpfun.antidupe.ledger

import io.lettuce.core.RedisClient
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.pubsub.RedisPubSubAdapter
import io.lettuce.core.pubsub.StatefulRedisPubSubConnection
import org.bukkit.Material
import org.json.JSONObject
import java.util.UUID
import java.util.logging.Logger

/**
 * Optional Redis Pub/Sub event bus for live cross-server sync of alerts, suspicion updates/clears,
 * and mark keyring rotations (`S10-18`). Uses `origin` node filtering to ignore self-echoes.
 */
internal class RedisEventBus(
    private val prefix: String,
    private val instanceId: String,
    private val logger: Logger,
    private val publisher: StatefulRedisConnection<String, String>,
    client: RedisClient? = null,
    database: Int = 0,
    private val onListener: () -> EventBusListener? = { null }
) : AutoCloseable {

    // Redis channels are shared by every numbered database, so the number has to be in the name.
    private val channelBase = "${prefix}ledger:events:db$database"
    val channelAlerts = "$channelBase:alerts"
    val channelSuspicion = "$channelBase:suspicion"
    val channelKeyring = "$channelBase:keyring"

    private var pubSubConn: StatefulRedisPubSubConnection<String, String>? = null

    init {
        if (client != null) {
            try {
                val sub = client.connectPubSub()
                pubSubConn = sub
                sub.addListener(object : RedisPubSubAdapter<String, String>() {
                    override fun message(channel: String, message: String) {
                        handleIncoming(channel, message)
                    }
                })
                sub.sync().subscribe(channelAlerts, channelSuspicion, channelKeyring)
                logger.info("[Ledger] Cross-server Redis Pub/Sub sync active.")
            } catch (e: Exception) {
                logger.warning("[Ledger] Redis Pub/Sub sync unavailable (${e.message}); continuing without live cross-server alerts.")
                runCatching { pubSubConn?.close() }
                pubSubConn = null
            }
        }
    }

    internal fun handleIncoming(channel: String, message: String) {
        val listener = onListener() ?: return
        val obj = runCatching { JSONObject(message) }.getOrNull() ?: return
        if (obj.optString("origin", "") == instanceId) return
        try {
            when (channel) {
                channelAlerts -> decodeAlert(obj)?.let { listener.onRemoteAlert(it) }
                channelSuspicion -> {
                    val playerId = runCatching { UUID.fromString(obj.getString("playerId")) }.getOrNull() ?: return
                    val record = if (obj.optBoolean("cleared", false)) null else decodeSuspicion(playerId, obj)
                    listener.onRemoteSuspicion(playerId, record)
                }
                channelKeyring -> listener.onRemoteKeyringUpdate()
            }
        } catch (e: Exception) {
            logger.fine("[Ledger] Ignored malformed Redis Pub/Sub event on $channel: ${e.message}")
        }
    }

    fun publishAlert(alert: DupeAlert) {
        val payload = encodeAlert(instanceId, alert)
        runCatching { publisher.async().publish(channelAlerts, payload) }
            .onFailure { logger.fine("[Ledger] Could not publish alert event: ${it.message}") }
    }

    fun publishSuspicion(playerId: UUID, record: SuspicionRecord?) {
        val payload = encodeSuspicion(instanceId, playerId, record)
        runCatching { publisher.async().publish(channelSuspicion, payload) }
            .onFailure { logger.fine("[Ledger] Could not publish suspicion event: ${it.message}") }
    }

    fun publishKeyringUpdate() {
        val payload = JSONObject().put("origin", instanceId).put("ts", System.currentTimeMillis()).toString()
        runCatching { publisher.async().publish(channelKeyring, payload) }
            .onFailure { logger.fine("[Ledger] Could not publish keyring event: ${it.message}") }
    }

    override fun close() {
        val sub = pubSubConn ?: return
        pubSubConn = null
        runCatching { sub.sync().unsubscribe(channelAlerts, channelSuspicion, channelKeyring) }
        runCatching { sub.close() }
    }

    companion object {
        internal fun encodeAlert(origin: String, alert: DupeAlert): String {
            val ph = JSONObject()
            alert.placeholders.forEach { (k, v) -> ph.put(k, v) }
            return JSONObject()
                .put("origin", origin)
                .put("type", alert.type.name)
                .put("player", alert.player.toString())
                .put("playerName", alert.playerName)
                .put("material", alert.material.name)
                .put("details", alert.details)
                .put("severity", alert.severity.name)
                .put("timestamp", alert.timestamp)
                .put("excess", alert.excess)
                .put("messageKey", alert.messageKey)
                .put("placeholders", ph)
                .put("afterUncleanShutdown", alert.afterUncleanShutdown)
                .toString()
        }

        internal fun decodeAlert(obj: JSONObject): DupeAlert? {
            val type = runCatching { AlertType.valueOf(obj.getString("type")) }.getOrNull() ?: return null
            val player = runCatching { UUID.fromString(obj.getString("player")) }.getOrNull() ?: return null
            val material = runCatching { Material.valueOf(obj.getString("material")) }.getOrNull() ?: Material.AIR
            val severity = runCatching { Severity.valueOf(obj.getString("severity")) }.getOrNull() ?: Severity.HIGH
            val phObj = obj.optJSONObject("placeholders")
            val placeholders = LinkedHashMap<String, String>()
            if (phObj != null) {
                for (key in phObj.keys()) placeholders[key] = phObj.optString(key, "")
            }
            return DupeAlert(
                type = type,
                player = player,
                playerName = obj.optString("playerName", player.toString()),
                material = material,
                details = obj.optString("details", ""),
                severity = severity,
                timestamp = obj.optLong("timestamp", System.currentTimeMillis()),
                excess = obj.optInt("excess", 0),
                messageKey = obj.optString("messageKey", ""),
                placeholders = placeholders,
                afterUncleanShutdown = obj.optBoolean("afterUncleanShutdown", false)
            )
        }

        internal fun encodeSuspicion(origin: String, playerId: UUID, record: SuspicionRecord?): String {
            val obj = JSONObject()
                .put("origin", origin)
                .put("playerId", playerId.toString())
            if (record == null) {
                obj.put("cleared", true)
            } else {
                obj.put("cleared", false)
                    .put("floor", record.floor)
                    .put("lastFloorBump", record.lastFloorBump)
                    .put("confirmed", record.confirmed)
                    .put("confirmedBy", record.confirmedBy ?: JSONObject.NULL)
                    .put("confirmedAt", record.confirmedAt)
                    .put("expiresAt", record.expiresAt)
                    .put("reason", record.reason ?: JSONObject.NULL)
            }
            return obj.toString()
        }

        internal fun decodeSuspicion(playerId: UUID, obj: JSONObject): SuspicionRecord = SuspicionRecord(
            playerId = playerId,
            floor = obj.optDouble("floor", 0.0),
            lastFloorBump = obj.optLong("lastFloorBump", 0L),
            confirmed = obj.optBoolean("confirmed", false),
            confirmedBy = obj.optString("confirmedBy", "").takeIf { it.isNotBlank() && !obj.isNull("confirmedBy") },
            confirmedAt = obj.optLong("confirmedAt", 0L),
            expiresAt = obj.optLong("expiresAt", 0L),
            reason = obj.optString("reason", "").takeIf { it.isNotBlank() && !obj.isNull("reason") }
        )
    }
}
