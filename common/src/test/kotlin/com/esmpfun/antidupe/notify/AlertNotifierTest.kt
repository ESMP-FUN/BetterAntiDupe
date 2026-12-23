package com.esmpfun.antidupe.notify

import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AlertNotifierTest {

    private class CapturingLogger : Logger("notify-test", null) {
        val records = CopyOnWriteArrayList<LogRecord>()
        init {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { records.add(record) }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    private fun sampleAlert(
        player: UUID = UUID.randomUUID(),
        name: String = "Alice_Test",
        crash: Boolean = false
    ) = DupeAlert(
        type = AlertType.BALANCE_DISCREPANCY,
        player = player,
        playerName = name,
        material = Material.DIAMOND_BLOCK,
        details = "Carrying 10 Diamond Block, only 2 accounted for",
        severity = Severity.HIGH,
        timestamp = 1_700_000_000_000L,
        excess = 8,
        afterUncleanShutdown = crash
    )

    @Test
    fun `close on unused notifier never initializes HttpClient and warns on blank enabled URLs`() {
        val cfg = YamlConfiguration().apply {
            set("discord.enabled", true)
            set("discord.webhook_url", "")
            set("telegram.enabled", true)
            set("telegram.bot_token", "")
            set("slack.enabled", true)
            set("slack.webhook_url", "   ")
            set("generic.enabled", true)
            set("generic.url", "")
        }
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(cfg, scope, logger)
            assertFalse(notifier.httpClientLazy.isInitialized())
            notifier.close()
            assertFalse(notifier.httpClientLazy.isInitialized())
            assertEquals(4, logger.records.count { it.level == Level.WARNING && it.message.contains("blank") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `discord embed includes fields, timestamp, footer, crash note, escaping, and truncation`() {
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(
                config = YamlConfiguration(),
                scope = scope,
                logger = logger,
                discordTitle = { "Alert" }
            )
            val payload = JSONObject(notifier.discordPayload(sampleAlert(crash = true), "hello [link](https://x) *bold*", suppressedCount = 3))
            val embed = payload.getJSONArray("embeds").getJSONObject(0)
            assertEquals("2023-11-14T22:13:20Z", embed.getString("timestamp"))
            assertTrue(embed.getString("description").contains("\\[link\\]"))
            assertTrue(embed.getString("description").contains("\\*bold\\*"))
            assertEquals("Next step: /adp ledger history Alice_Test", embed.getJSONObject("footer").getString("text"))
            val fieldNames = (0 until embed.getJSONArray("fields").length())
                .map { embed.getJSONArray("fields").getJSONObject(it).getString("name") }
            assertTrue(fieldNames.containsAll(listOf("Player", "Severity", "Item", "Repeated", "Note")))
            assertEquals("&amp;&lt;!channel&gt;", AlertNotifier.escapeSlack("&<!channel>"))
            assertEquals("abcd...", AlertNotifier.truncate("abcdefghij", 7))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `handles 429 retry, concurrent fan-out, and suppressed repeat counts`() = runBlocking {
        val cfg = YamlConfiguration().apply {
            set("rate_limit_seconds", 60L)
            set("discord.enabled", true)
            set("discord.webhook_url", "https://example.invalid/discord")
            set("slack.enabled", true)
            set("slack.webhook_url", "https://example.invalid/slack")
        }
        val logger = CapturingLogger()
        val bodies = CopyOnWriteArrayList<String>()
        val discordAttempts = AtomicInteger(0)
        var now = 10_000L
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(
                config = cfg,
                scope = scope,
                logger = logger,
                clock = { now },
                formatPlainText = { "alert" },
                httpPost = { url, body ->
                    bodies.add("$url|$body")
                    if (url.endsWith("discord") && discordAttempts.incrementAndGet() == 1) {
                        AlertNotifier.HttpOutcome(429, retryAfterSeconds = 1L)
                    } else {
                        AlertNotifier.HttpOutcome(200)
                    }
                }
            )
            val alert = sampleAlert()
            notifier.handle(alert)
            notifier.handle(alert)
            notifier.handle(alert)
            delay(150)
            // Slack succeeded concurrently while Discord waited to retry.
            assertTrue(bodies.any { it.startsWith("https://example.invalid/slack|") })
            delay(1_200)
            assertEquals(2, discordAttempts.get())

            now += 61_000L
            notifier.handle(alert)
            delay(150)
            assertTrue(bodies.any { it.contains("(+2 similar alert(s) suppressed)") })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `generic webhook includes server name, digest payload, and HMAC signature headers`() = runBlocking {
        val cfg = YamlConfiguration().apply {
            set("server_name", "survival-1")
            set("generic.enabled", true)
            set("generic.url", "https://example.invalid/hook")
            set("generic.signing_secret", "top-secret-key")
        }
        val logger = CapturingLogger()
        val capturedHeaders = CopyOnWriteArrayList<Map<String, String>>()
        val capturedBodies = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(
                config = cfg,
                scope = scope,
                logger = logger,
                clock = { 1_700_000_000_000L },
                httpPostWithHeaders = { _, body, headers ->
                    capturedBodies.add(body)
                    capturedHeaders.add(headers)
                    AlertNotifier.HttpOutcome(200)
                }
            )
            val alert = sampleAlert()
            notifier.handle(alert)
            delay(200)

            assertEquals(1, capturedBodies.size)
            val payload = JSONObject(capturedBodies.single())
            assertEquals("survival-1", payload.getString("server"))
            val headers = capturedHeaders.single()
            assertEquals("1700000000", headers["X-BetterAntiDupe-Timestamp"])
            assertTrue(headers["X-BetterAntiDupe-Signature"]?.startsWith("sha256=") == true)

            val digest = JSONObject(notifier.genericDigestPayload(listOf(AlertNotifier.DigestItem(alert, 2)), totalSuppressed = 2))
            assertEquals("DIGEST", digest.getString("type"))
            assertEquals("survival-1", digest.getString("server"))
            assertEquals(2, digest.getInt("suppressedRepeats"))
            assertEquals(1, digest.getJSONArray("alerts").length())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a waiting digest is sent at shutdown without its timer holding things up`() = runBlocking {
        val cfg = YamlConfiguration().apply {
            set("digest_window_seconds", 300)
            set("generic.enabled", true)
            set("generic.url", "https://example.invalid/hook")
        }
        val bodies = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(
                config = cfg, scope = scope, logger = CapturingLogger(),
                httpPost = { _, body -> bodies.add(body); AlertNotifier.HttpOutcome(200) }
            )
            notifier.handle(sampleAlert())
            notifier.handle(sampleAlert())
            notifier.flushForShutdown()
            kotlinx.coroutines.withTimeout(5_000) {
                scope.coroutineContext[kotlinx.coroutines.Job]!!.children.toList().forEach { it.join() }
            }
            assertEquals("DIGEST", JSONObject(bodies.single()).getString("type"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a dropped connection is tried again`() = runBlocking {
        val requests = AtomicInteger(0)
        val server = java.net.ServerSocket(0, 50, java.net.InetAddress.getLoopbackAddress())
        val thread = Thread {
            runCatching {
                while (true) server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    // The first connection is closed without an answer.
                    if (requests.incrementAndGet() > 1) {
                        socket.getOutputStream().write("HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n".toByteArray())
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val cfg = YamlConfiguration().apply {
            set("generic.enabled", true)
            set("generic.url", "http://127.0.0.1:${server.localPort}/hook")
        }
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            AlertNotifier(cfg, scope, logger).sendAll(sampleAlert())
            assertFalse(logger.records.any { it.message.contains("failed") }, logger.records.joinToString { it.message })
            assertTrue(requests.get() >= 2)
        } finally {
            scope.cancel()
            server.close()
            thread.join(1_000)
        }
    }

    @Test
    fun `closing on reload still delivers the digest over a connection already in use`() = runBlocking {
        val requests = AtomicInteger(0)
        val server = com.sun.net.httpserver.HttpServer.create(
            java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0
        )
        server.createContext("/hook") { ex ->
            ex.requestBody.readBytes()
            requests.incrementAndGet()
            ex.sendResponseHeaders(204, -1)
            ex.close()
        }
        server.start()
        val cfg = YamlConfiguration().apply {
            set("digest_window_seconds", 3600)
            set("generic.enabled", true)
            set("generic.url", "http://127.0.0.1:${server.address.port}/hook")
        }
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        try {
            val notifier = AlertNotifier(cfg, scope, logger)
            notifier.sendAll(sampleAlert())
            assertTrue(notifier.httpClientLazy.isInitialized())
            notifier.handle(sampleAlert())
            notifier.handle(sampleAlert())
            notifier.close()
            // Also proves the hour-long digest timer is gone.
            kotlinx.coroutines.withTimeout(5_000) {
                val job = scope.coroutineContext[kotlinx.coroutines.Job]!!
                while (job.children.any()) delay(10)
            }
            assertEquals(2, requests.get(), logger.records.joinToString { it.message })
            kotlinx.coroutines.withTimeout(5_000) { while (!notifier.httpClientLazy.value.isTerminated) delay(10) }
        } finally {
            scope.cancel()
            server.stop(0)
        }
    }
}
