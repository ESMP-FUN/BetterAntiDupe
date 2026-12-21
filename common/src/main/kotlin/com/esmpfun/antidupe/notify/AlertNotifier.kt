package com.esmpfun.antidupe.notify

import com.esmpfun.antidupe.BetterAntiDupe
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.bukkit.configuration.ConfigurationSection
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

class AlertNotifier(
    config: ConfigurationSection?,
    private val scope: CoroutineScope,
    private val logger: Logger
) {

    private val minSeverity: Severity = config?.getString("min_severity", "HIGH")
        ?.uppercase()?.let { runCatching { Severity.valueOf(it) }.getOrNull() } ?: Severity.HIGH
    private val rateLimitMs: Long = (config?.getLong("rate_limit_seconds", 30L) ?: 30L).coerceAtLeast(0L) * 1000L

    private val discordUrl = config.enabledUrl("discord", "webhook_url")
    private val slackUrl = config.enabledUrl("slack", "webhook_url")
    private val genericUrl = config.enabledUrl("generic", "url")
    private val telegramToken: String?
    private val telegramChatId: String?

    init {
        val tg = config?.getConfigurationSection("telegram")
        val tgEnabled = tg?.getBoolean("enabled", false) == true
        telegramToken = if (tgEnabled) tg.getString("bot_token")?.takeIf { it.isNotBlank() } else null
        telegramChatId = if (tgEnabled) tg.getString("chat_id")?.takeIf { it.isNotBlank() } else null

        if (targets.isNotEmpty()) {
            logger.info("[Notify] Alert notifications enabled: ${targets.joinToString(", ")} (min severity $minSeverity)")
        }
    }

    private fun ConfigurationSection?.enabledUrl(section: String, key: String): String? {
        val s = this?.getConfigurationSection(section) ?: return null
        if (!s.getBoolean("enabled", false)) return null
        return s.getString(key)?.takeIf { it.isNotBlank() }
    }

    /** Display names of every channel that is switched on and filled in. */
    val targets: List<String> get() = listOfNotNull(
        discordUrl?.let { "Discord" },
        if (telegramToken != null && telegramChatId != null) "Telegram" else null,
        slackUrl?.let { "Slack" },
        genericUrl?.let { "generic webhook" }
    )

    private val anyEnabled =
        discordUrl != null || slackUrl != null || genericUrl != null ||
        (telegramToken != null && telegramChatId != null)

    private val httpClientLazy = lazy {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
    }
    private val httpClient: HttpClient by httpClientLazy

    fun close() {
        if (httpClientLazy.isInitialized()) {
            try {
                httpClient.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** Keyed by player, alert type and material, so one burst sends a single notification. */
    private val lastSent = ConcurrentHashMap<String, Long>()

    private val lastFailureLog = ConcurrentHashMap<String, Long>()

    fun handle(alert: DupeAlert) {
        if (!anyEnabled) return
        if (alert.severity.ordinal < minSeverity.ordinal) return

        val key = "${alert.player}|${alert.type}|${alert.material}"
        val now = System.currentTimeMillis()
        var allowed = false
        lastSent.compute(key) { _, prev ->
            if (prev == null || now - prev >= rateLimitMs) { allowed = true; now } else prev
        }
        if (!allowed) return
        if (lastSent.size > 1000) lastSent.entries.removeIf { now - it.value >= rateLimitMs }

        scope.launch { sendAll(alert) }
    }

    /**
     * Skips the severity floor and the repeat limit, so a test always goes out. [onResult] is
     * called once per channel with null for success or the reason it failed.
     */
    fun sendTest(alert: DupeAlert, onResult: (target: String, failure: String?) -> Unit) {
        scope.launch { sendAll(alert, onResult) }
    }

    private suspend fun sendAll(alert: DupeAlert, onResult: ((String, String?) -> Unit)? = null) {
        val text = plainText(alert)
        suspend fun send(target: String, url: String, body: String) {
            val failure = post(target, url, body)
            onResult?.invoke(target, failure)
        }
        discordUrl?.let { send("Discord", it, discordPayload(alert, text)) }
        if (telegramToken != null && telegramChatId != null) {
            send("Telegram", "https://api.telegram.org/bot$telegramToken/sendMessage",
                JSONObject().put("chat_id", telegramChatId).put("text", text).toString())
        }
        slackUrl?.let { send("Slack", it, JSONObject().put("text", text).toString()) }
        genericUrl?.let { send("generic webhook", it, genericPayload(alert)) }
    }

    private fun plainText(alert: DupeAlert): String {
        val severity = Messages.msg("alerts.severities.${alert.severity.name.lowercase()}")
        val line = BetterAntiDupe.formatAlertLine(alert, recipient = null, includeCriticalSuffix = false)
        return stripColors("$line [$severity]")
    }

    private fun stripColors(s: String): String = s.replace(COLOR_CODES, "")

    private fun discordPayload(alert: DupeAlert, text: String): String {
        val color = when (alert.severity) {
            Severity.CRITICAL -> 0xE74C3C
            Severity.HIGH -> 0xE67E22
            Severity.MEDIUM -> 0xF1C40F
            Severity.LOW -> 0x95A5A6
        }
        val embed = JSONObject()
            .put("title", stripColors(Messages.msg("alerts.discord-title")))
            .put("description", text)
            .put("color", color)
        // No @everyone, @here, role or user pings, whatever ends up in the text.
        return JSONObject().put("embeds", JSONArray().put(embed))
            .put("allowed_mentions", JSONObject().put("parse", JSONArray()))
            .toString()
    }

    private fun genericPayload(alert: DupeAlert): String = JSONObject()
        .put("plugin", "BetterAntiDupe")
        .put("type", alert.type.name)
        .put("severity", alert.severity.name)
        .put("player", alert.playerName)
        .put("playerUuid", alert.player.toString())
        .put("material", alert.material.name)
        .put("details", alert.details)
        .put("timestamp", alert.timestamp)
        .put("afterUncleanShutdown", alert.afterUncleanShutdown)
        .toString()

    /** Returns null on success, or why it failed. */
    private suspend fun post(target: String, url: String, body: String): String? = withContext(Dispatchers.IO) {
        try {
            val request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build()
            val response = httpClient.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() !in 200..299) {
                "HTTP ${response.statusCode()}".also { warnThrottled(target, it) }
            } else null
        } catch (e: Exception) {
            val raw = e.message ?: e.javaClass.simpleName
            warnThrottled(target, redact(raw, "<the address you set>"))
            redact(raw, Messages.msg("commands.test.redacted-url"))
        }
    }

    /**
     * A webhook address is itself a password, and a bad one is reported by quoting it back in
     * full. Console logs get pasted into support channels, so keep addresses out of them.
     */
    private fun redact(reason: String, placeholder: String): String = WEB_ADDRESS.replace(reason, placeholder)

    private fun warnThrottled(target: String, reason: String) {
        val now = System.currentTimeMillis()
        var log = false
        lastFailureLog.compute(target) { _, prev ->
            if (prev == null || now - prev >= 60_000L) { log = true; now } else prev
        }
        if (log) logger.warning("[Notify] $target notification failed: $reason")
    }

    private companion object {
        private val COLOR_CODES = Regex("(?:§x(?:§[0-9a-f]){6}|&#[0-9a-f]{6}|[§&][0-9a-fk-orx])", RegexOption.IGNORE_CASE)
        private val WEB_ADDRESS = Regex("""https?://\S*""", RegexOption.IGNORE_CASE)
    }
}
