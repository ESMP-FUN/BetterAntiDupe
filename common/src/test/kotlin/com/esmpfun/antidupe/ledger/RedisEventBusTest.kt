package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.notify.AlertAuditLog
import io.lettuce.core.api.StatefulRedisConnection
import org.bukkit.Material
import org.json.JSONObject
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RedisEventBusTest {

    @Test
    fun `encode and decode round-trip alerts and suspicion while filtering self echoes`() {
        val logger = Logger.getAnonymousLogger()
        val conn = Proxy.newProxyInstance(
            StatefulRedisConnection::class.java.classLoader,
            arrayOf(StatefulRedisConnection::class.java)
        ) { _, _, _ -> null } as StatefulRedisConnection<String, String>

        var receivedAlert: DupeAlert? = null
        var receivedSuspicion: Pair<UUID, SuspicionRecord?>? = null
        var keyringUpdates = 0

        val bus = RedisEventBus("adp:", "node-a", logger, conn, client = null) {
            object : EventBusListener {
                override fun onRemoteAlert(alert: DupeAlert) { receivedAlert = alert }
                override fun onRemoteSuspicion(playerId: UUID, record: SuspicionRecord?) { receivedSuspicion = playerId to record }
                override fun onRemoteKeyringUpdate() { keyringUpdates++ }
            }
        }

        val alice = UUID.randomUUID()
        val alert = DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = alice,
            playerName = "Alice",
            material = Material.DIAMOND_BLOCK,
            details = "extra 5",
            severity = Severity.HIGH,
            timestamp = 1_700_000_000_000L,
            excess = 5,
            messageKey = "alerts.balance-discrepancy",
            placeholders = mapOf("excess" to "5")
        )

        // Another network on the same Redis server but a different database.
        val other = RedisEventBus("adp:", "node-c", logger, conn, client = null, database = 2)
        bus.handleIncoming(other.channelAlerts, RedisEventBus.encodeAlert("node-c", alert))
        assertNull(receivedAlert)

        // Self-echo from node-a is ignored.
        bus.handleIncoming(bus.channelAlerts, RedisEventBus.encodeAlert("node-a", alert))
        assertNull(receivedAlert)

        // Remote alert from node-b is delivered.
        bus.handleIncoming(bus.channelAlerts, RedisEventBus.encodeAlert("node-b", alert))
        assertEquals("Alice", receivedAlert?.playerName)
        assertEquals("5", receivedAlert?.placeholders?.get("excess"))

        val rec = SuspicionRecord(alice, floor = 40.0, lastFloorBump = 100L, confirmed = true, confirmedBy = "Mod", confirmedAt = 200L, expiresAt = 999L, reason = "test")
        bus.handleIncoming(bus.channelSuspicion, RedisEventBus.encodeSuspicion("node-b", alice, rec))
        assertEquals(alice, receivedSuspicion?.first)
        assertEquals("Mod", receivedSuspicion?.second?.confirmedBy)
        assertEquals("test", receivedSuspicion?.second?.reason)

        bus.handleIncoming(bus.channelSuspicion, RedisEventBus.encodeSuspicion("node-b", alice, null))
        assertEquals(alice, receivedSuspicion?.first)
        assertNull(receivedSuspicion?.second)

        bus.handleIncoming(bus.channelKeyring, JSONObject().put("origin", "node-a").toString())
        assertEquals(0, keyringUpdates)
        bus.handleIncoming(bus.channelKeyring, JSONObject().put("origin", "node-b").toString())
        assertEquals(1, keyringUpdates)
        assertNotNull(AlertAuditLog.formatJsonLine(alert))
    }
}
