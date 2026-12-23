package com.esmpfun.antidupe.notify

import com.esmpfun.antidupe.BetterAntiDupe
import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import org.bukkit.configuration.ConfigurationSection
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class AlertNotifier internal constructor(
    config: ConfigurationSection?,
    private val scope: CoroutineScope,
    private val logger: Logger,
    private val clock: () -> Long = System::currentTimeMillis,
    private val formatPlainText: (DupeAlert) -> String = ::defaultPlainText,
    private val discordTitle: () -> String = { runCatching { Messages.msg("alerts.discord-title") }.getOrDefault("BetterAntiDupe alert") },
    private val httpPost: (suspend (url: String, body: String) -> HttpOutcome)? = null,
    private val httpPostWithHeaders: (suspend (url: String, body: String, headers: Map<String, String>) -> HttpOutcome)? = null
) : AutoCloseable {

    constructor(
        config: ConfigurationSection?,
        scope: CoroutineScope,
        logger: Logger
    ) : this(config, scope, logger, System::currentTimeMillis)

    internal data class HttpOutcome(val statusCode: Int, val retryAfterSeconds: Long? = null)

    private data class RateWindow(val sentAt: Long, val suppressed: Int = 0)
    internal data class DigestItem(val alert: DupeAlert, val suppressedCount: Int)

    private val minSeverity: Severity = config?.getString("min_severity", "HIGH")
        ?.uppercase()?.let { runCatching { Severity.valueOf(it) }.getOrNull() } ?: Severity.HIGH
    private val rateLimitMs: Long = (config?.getLong("rate_limit_seconds", 30L) ?: 30L)
        .coerceIn(0L, MAX_RATE_LIMIT_SECONDS) * 1000L
    private val serverName: String = config?.getString("server_name", "")?.trim().orEmpty()
    private val digestWindowMs: Long = (config?.getLong("digest_window_seconds", 0L) ?: 0L)
        .coerceIn(0L, MAX_DIGEST_WINDOW_SECONDS) * 1000L

    private val discordUrl = config.enabledUrl("discord", "webhook_url", "Discord")
    private val slackUrl = config.enabledUrl("slack", "webhook_url", "Slack")
    private val genericUrl = config.enabledUrl("generic", "url", "generic webhook")
    private val genericSigningSecret: String = config?.getConfigurationSection("generic")
        ?.getString("signing_secret", "")?.takeIf { it.isNotBlank() }.orEmpty()
    private val telegramToken: String?
    private val telegramChatId: String?

    init {
        val tg = config?.getConfigurationSection("telegram")
        val tgEnabled = tg?.getBoolean("enabled", false) == true
        telegramToken = if (tgEnabled) tg.getString("bot_token")?.takeIf { it.isNotBlank() } else null
        telegramChatId = if (tgEnabled) tg.getString("chat_id")?.takeIf { it.isNotBlank() } else null
        if (tgEnabled && (telegramToken == null || telegramChatId == null)) {
            logger.warning(
                "[Notify] Telegram notifications are enabled in config.yml, but bot_token or chat_id is blank - skipping Telegram."
            )
        }

        if (targets.isNotEmpty()) {
            logger.info("[Notify] Alert notifications enabled: ${targets.joinToString(", ")} (min severity $minSeverity)")
        }
    }

    private fun ConfigurationSection?.enabledUrl(section: String, key: String, label: String): String? {
        val s = this?.getConfigurationSection(section) ?: return null
        if (!s.getBoolean("enabled", false)) return null
        val url = s.getString(key)?.takeIf { it.isNotBlank() }
        if (url == null) {
            logger.warning(
                "[Notify] $label notifications are enabled in config.yml, but notifications.$section.$key is blank - skipping $label."
            )
        }
        return url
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

    internal val httpClientLazy = lazy {
        HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build()
    }
    private val httpClient: HttpClient by httpClientLazy

    private val digestLock = Any()
    private val digestBuffer = ArrayList<DigestItem>()
    private var digestFlushScheduled = false
    private var digestTimer: Job? = null
    @Volatile private var shuttingDown = false
    private val sends = ConcurrentHashMap.newKeySet<Job>()

    /** Sends what the digest still holds and stops collecting. Call while the scope still runs. */
    fun flushForShutdown() {
        shuttingDown = true
        synchronized(digestLock) { digestTimer?.cancel() }
        flushDigestNow()
    }

    /** Sends already under way, and what the digest still held, go out before the connection closes. */
    override fun close() {
        flushForShutdown()
        val waiting = sends.toList()
        if (waiting.isEmpty()) closeClient()
        else scope.launch { waiting.joinAll() }.invokeOnCompletion { closeClient() }
    }

    private fun launchSend(block: suspend () -> Unit) {
        val job = scope.launch { block() }
        sends.add(job)
        job.invokeOnCompletion { sends.remove(job) }
    }

    private fun closeClient() {
        if (httpClientLazy.isInitialized()) {
            try {
                httpClient.close()
            } catch (_: Throwable) {
            }
        }
    }

    /** Keyed by player, alert type and material, so one burst sends a single notification. */
    private val lastSent = ConcurrentHashMap<String, RateWindow>()
    private val lastCleanupAt = AtomicLong(0L)
    private val lastFailureLog = ConcurrentHashMap<String, Long>()
    private val channelBlockedUntil = ConcurrentHashMap<String, Long>()

    fun handle(alert: DupeAlert) {
        if (!anyEnabled) return
        if (alert.severity.ordinal < minSeverity.ordinal) return

        val key = "${alert.player}|${alert.type}|${alert.material}"
        val now = clock()
        var allowed = false
        var suppressedCount = 0
        lastSent.compute(key) { _, prev ->
            if (prev == null || now - prev.sentAt >= rateLimitMs) {
                allowed = true
                suppressedCount = prev?.suppressed ?: 0
                RateWindow(now, 0)
            } else {
                prev.copy(suppressed = prev.suppressed + 1)
            }
        }
        if (!allowed) return
        maybeCleanupRateMap(now)

        if (digestWindowMs > 0L && !shuttingDown) {
            enqueueDigest(DigestItem(alert, suppressedCount))
        } else {
            launchSend { sendAll(alert, suppressedCount = suppressedCount, isTest = false) }
        }
    }

    private fun enqueueDigest(item: DigestItem) {
        var immediate: List<DigestItem>? = null
        var shouldSchedule = false
        synchronized(digestLock) {
            digestBuffer.add(item)
            if (digestBuffer.size >= MAX_DIGEST_BATCH) {
                immediate = digestBuffer.toList()
                digestBuffer.clear()
                digestFlushScheduled = false
            } else if (!digestFlushScheduled) {
                digestFlushScheduled = true
                shouldSchedule = true
            }
        }
        if (immediate != null) {
            val batch = immediate!!
            launchSend { sendDigestOrSingle(batch) }
        } else if (shouldSchedule) {
            val timer = scope.launch {
                delay(digestWindowMs)
                flushDigestNow()
            }
            synchronized(digestLock) { digestTimer = timer }
            if (shuttingDown) flushForShutdown()
        }
    }

    internal fun flushDigestNow() {
        val batch = synchronized(digestLock) {
            if (digestBuffer.isEmpty()) {
                digestFlushScheduled = false
                return
            }
            val copy = digestBuffer.toList()
            digestBuffer.clear()
            digestFlushScheduled = false
            copy
        }
        launchSend { sendDigestOrSingle(batch) }
    }

    private suspend fun sendDigestOrSingle(batch: List<DigestItem>) {
        if (batch.isEmpty()) return
        if (batch.size == 1) {
            val only = batch.first()
            sendAll(only.alert, suppressedCount = only.suppressedCount, isTest = false)
            return
        }
        sendDigest(batch)
    }

    internal suspend fun sendDigest(batch: List<DigestItem>) = supervisorScope {
        val totalSuppressed = batch.sumOf { it.suppressedCount }
        val players = batch.map { it.alert.playerName }.distinct()
        val materials = batch.mapNotNull { if (it.alert.material.isAir) null else humanizeEnumName(it.alert.material.name) }.distinct()
        val highest = batch.maxByOrNull { it.alert.severity.ordinal }?.alert?.severity ?: Severity.HIGH
        val prefix = if (serverName.isNotEmpty()) "[$serverName] " else ""
        val summaryText = buildString {
            append("${prefix}BetterAntiDupe digest: ${batch.size} alerts (highest: ${highest.name})")
            if (players.isNotEmpty()) append(" | Players: ${players.take(10).joinToString(", ")}")
            if (materials.isNotEmpty()) append(" | Items: ${materials.take(10).joinToString(", ")}")
            if (totalSuppressed > 0) append(" (+$totalSuppressed suppressed)")
        }

        fun sendAsync(target: String, url: String, body: String, extraHeaders: Map<String, String> = emptyMap()) {
            launch { postWithRetry(target, url, body, isTest = false, extraHeaders = extraHeaders) }
        }

        discordUrl?.let { sendAsync("Discord", it, discordDigestPayload(batch, players, materials, highest, totalSuppressed)) }
        if (telegramToken != null && telegramChatId != null) {
            val tgBody = JSONObject()
                .put("chat_id", telegramChatId)
                .put("text", truncate(summaryText, MAX_TELEGRAM_TEXT))
                .toString()
            sendAsync("Telegram", "https://api.telegram.org/bot$telegramToken/sendMessage", tgBody)
        }
        slackUrl?.let {
            val slackBody = JSONObject().put("text", truncate(escapeSlack(summaryText), MAX_SLACK_TEXT)).toString()
            sendAsync("Slack", it, slackBody)
        }
        genericUrl?.let {
            val body = genericDigestPayload(batch, totalSuppressed)
            sendAsync("generic webhook", it, body, genericSignatureHeaders(body))
        }
    }

    private fun maybeCleanupRateMap(now: Long) {
        if (lastSent.size <= MAX_RATE_ENTRIES) return
        val minGap = rateLimitMs.coerceAtLeast(10_000L)
        val last = lastCleanupAt.get()
        if (now - last < minGap || !lastCleanupAt.compareAndSet(last, now)) return
        lastSent.entries.removeIf { now - it.value.sentAt >= rateLimitMs }
    }

    /**
     * Skips the severity floor and the repeat limit, so a test always goes out. [onResult] is
     * called once per channel with null for success or the reason it failed.
     */
    fun sendTest(alert: DupeAlert, onResult: (target: String, failure: String?) -> Unit) {
        launchSend { sendAll(alert, suppressedCount = 0, isTest = true, onResult = onResult) }
    }

    internal suspend fun sendAll(
        alert: DupeAlert,
        suppressedCount: Int = 0,
        isTest: Boolean = false,
        onResult: ((String, String?) -> Unit)? = null
    ) = supervisorScope {
        val prefix = if (serverName.isNotEmpty()) "[$serverName] " else ""
        val baseText = prefix + formatPlainText(alert)
        val text = if (suppressedCount > 0) "$baseText (+$suppressedCount similar alert(s) suppressed)" else baseText

        fun sendAsync(target: String, url: String, body: String, extraHeaders: Map<String, String> = emptyMap()) {
            launch {
                val failure = postWithRetry(target, url, body, isTest, extraHeaders)
                onResult?.invoke(target, failure)
            }
        }

        discordUrl?.let { sendAsync("Discord", it, discordPayload(alert, text, suppressedCount, isTest)) }
        if (telegramToken != null && telegramChatId != null) {
            val tgBody = JSONObject()
                .put("chat_id", telegramChatId)
                .put("text", truncate(text, MAX_TELEGRAM_TEXT))
                .toString()
            sendAsync("Telegram", "https://api.telegram.org/bot$telegramToken/sendMessage", tgBody)
        }
        slackUrl?.let {
            val slackBody = JSONObject().put("text", truncate(escapeSlack(text), MAX_SLACK_TEXT)).toString()
            sendAsync("Slack", it, slackBody)
        }
        genericUrl?.let {
            val body = genericPayload(alert, suppressedCount)
            sendAsync("generic webhook", it, body, genericSignatureHeaders(body))
        }
    }

    internal fun discordPayload(
        alert: DupeAlert,
        text: String,
        suppressedCount: Int = 0,
        isTest: Boolean = false
    ): String {
        val color = when (alert.severity) {
            Severity.CRITICAL -> 0xE74C3C
            Severity.HIGH -> 0xE67E22
            Severity.MEDIUM -> 0xF1C40F
            Severity.LOW -> 0x95A5A6
        }
        val fields = JSONArray()
        if (serverName.isNotEmpty()) {
            fields.put(JSONObject().put("name", "Server").put("value", escapeDiscordMarkdown(serverName)).put("inline", true))
        }
        val worldOrigin = alert.player == UUID(0L, 0L)
        if (!worldOrigin) {
            fields.put(JSONObject().put("name", "Player").put("value", escapeDiscordMarkdown(alert.playerName)).put("inline", true))
        }
        fields.put(JSONObject().put("name", "Severity").put("value", alert.severity.name).put("inline", true))
        if (!alert.material.isAir) {
            fields.put(JSONObject().put("name", "Item").put("value", humanizeEnumName(alert.material.name)).put("inline", true))
        }
        if (suppressedCount > 0) {
            fields.put(JSONObject().put("name", "Repeated").put("value", "$suppressedCount suppressed").put("inline", true))
        }
        if (alert.afterUncleanShutdown) {
            fields.put(
                JSONObject()
                    .put("name", "Note")
                    .put("value", "The server did not shut down cleanly shortly before this, which can cause this alert by itself.")
                    .put("inline", false)
            )
        }

        val embed = JSONObject()
            .put("title", truncate(stripColors(discordTitle()), MAX_DISCORD_TITLE))
            .put("description", truncate(escapeDiscordMarkdown(text), MAX_DISCORD_DESC))
            .put("color", color)
            .put("timestamp", Instant.ofEpochMilli(alert.timestamp).toString())
            .put("fields", fields)

        if (!worldOrigin && !isTest) {
            embed.put("footer", JSONObject().put("text", "Next step: /adp ledger history ${alert.playerName}"))
        }
        // No @everyone, @here, role or user pings, whatever ends up in the text.
        return JSONObject().put("embeds", JSONArray().put(embed))
            .put("allowed_mentions", JSONObject().put("parse", JSONArray()))
            .toString()
    }

    private fun discordDigestPayload(
        batch: List<DigestItem>,
        players: List<String>,
        materials: List<String>,
        highest: Severity,
        totalSuppressed: Int
    ): String {
        val color = when (highest) {
            Severity.CRITICAL -> 0xE74C3C
            Severity.HIGH -> 0xE67E22
            Severity.MEDIUM -> 0xF1C40F
            Severity.LOW -> 0x95A5A6
        }
        val fields = JSONArray()
        if (serverName.isNotEmpty()) {
            fields.put(JSONObject().put("name", "Server").put("value", escapeDiscordMarkdown(serverName)).put("inline", true))
        }
        fields.put(JSONObject().put("name", "Alerts").put("value", "${batch.size}").put("inline", true))
        fields.put(JSONObject().put("name", "Highest Severity").put("value", highest.name).put("inline", true))
        if (players.isNotEmpty()) {
            fields.put(JSONObject().put("name", "Players").put("value", escapeDiscordMarkdown(players.take(10).joinToString(", "))).put("inline", false))
        }
        if (materials.isNotEmpty()) {
            fields.put(JSONObject().put("name", "Items").put("value", escapeDiscordMarkdown(materials.take(10).joinToString(", "))).put("inline", false))
        }
        if (totalSuppressed > 0) {
            fields.put(JSONObject().put("name", "Suppressed").put("value", "$totalSuppressed").put("inline", true))
        }
        val desc = batch.take(10).joinToString("\n") { item ->
            escapeDiscordMarkdown("[${item.alert.severity.name}] ${item.alert.playerName}: ${item.alert.details}")
        } + if (batch.size > 10) "\n...and ${batch.size - 10} more" else ""
        val embed = JSONObject()
            .put("title", truncate("${stripColors(discordTitle())} (digest)", MAX_DISCORD_TITLE))
            .put("description", truncate(desc, MAX_DISCORD_DESC))
            .put("color", color)
            .put("timestamp", Instant.ofEpochMilli(clock()).toString())
            .put("fields", fields)
        return JSONObject().put("embeds", JSONArray().put(embed))
            .put("allowed_mentions", JSONObject().put("parse", JSONArray()))
            .toString()
    }

    private fun genericSignatureHeaders(body: String): Map<String, String> {
        if (genericSigningSecret.isEmpty()) return emptyMap()
        val tsSeconds = clock() / 1000L
        return mapOf(
            "X-BetterAntiDupe-Timestamp" to tsSeconds.toString(),
            "X-BetterAntiDupe-Signature" to computeGenericSignature(genericSigningSecret, tsSeconds, body)
        )
    }

    private fun genericAlertObject(alert: DupeAlert, suppressedCount: Int): JSONObject = JSONObject()
        .put("plugin", "BetterAntiDupe")
        .put("type", alert.type.name)
        .put("severity", alert.severity.name)
        .put("player", alert.playerName)
        .put("playerUuid", alert.player.toString())
        .put("material", alert.material.name)
        .put("details", alert.details)
        .put("timestamp", alert.timestamp)
        .put("afterUncleanShutdown", alert.afterUncleanShutdown)
        .put("suppressedRepeats", suppressedCount)
        .apply { if (serverName.isNotEmpty()) put("server", serverName) }

    internal fun genericPayload(alert: DupeAlert, suppressedCount: Int): String =
        genericAlertObject(alert, suppressedCount).toString()

    internal fun genericDigestPayload(batch: List<DigestItem>, totalSuppressed: Int): String {
        val alertsArr = JSONArray()
        batch.forEach { alertsArr.put(genericAlertObject(it.alert, it.suppressedCount)) }
        return JSONObject()
            .put("plugin", "BetterAntiDupe")
            .put("type", "DIGEST")
            .put("count", batch.size)
            .put("suppressedRepeats", totalSuppressed)
            .put("timestamp", clock())
            .apply { if (serverName.isNotEmpty()) put("server", serverName) }
            .put("alerts", alertsArr)
            .toString()
    }

    /** Returns null on success, or why it failed. */
    private suspend fun postWithRetry(
        target: String,
        url: String,
        body: String,
        isTest: Boolean,
        extraHeaders: Map<String, String> = emptyMap()
    ): String? {
        if (!isTest) {
            val blockedUntil = channelBlockedUntil[target] ?: 0L
            val waitMs = blockedUntil - clock()
            if (waitMs in 1L..MAX_PRE_WAIT_MS) delay(waitMs)
        }

        var retriedTransient = false
        for (attempt in 0..MAX_RETRIES) {
            try {
                val outcome = when {
                    httpPostWithHeaders != null -> httpPostWithHeaders.invoke(url, body, extraHeaders)
                    httpPost != null -> httpPost.invoke(url, body)
                    else -> sendHttpAsync(url, body, extraHeaders)
                }
                val code = outcome.statusCode
                if (code in 200..299) return null
                if (code == 429 && attempt < MAX_RETRIES) {
                    val retrySec = (outcome.retryAfterSeconds ?: 2L).coerceIn(1L, MAX_RETRY_AFTER_SECONDS)
                    val waitMs = retrySec * 1000L
                    channelBlockedUntil[target] = clock() + waitMs
                    delay(waitMs)
                    continue
                }
                if (code in 500..599 && !retriedTransient && attempt < MAX_RETRIES) {
                    retriedTransient = true
                    delay(TRANSIENT_RETRY_DELAY_MS)
                    continue
                }
                return "HTTP $code".also { warnThrottled(target, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (!retriedTransient && attempt < MAX_RETRIES) {
                    retriedTransient = true
                    delay(TRANSIENT_RETRY_DELAY_MS)
                    continue
                }
                val raw = e.message ?: e.javaClass.simpleName
                warnThrottled(target, redact(raw, "<the address you set>"))
                return redact(raw, safeRedactedPlaceholder())
            } catch (e: Exception) {
                val raw = e.message ?: e.javaClass.simpleName
                warnThrottled(target, redact(raw, "<the address you set>"))
                return redact(raw, safeRedactedPlaceholder())
            }
        }
        return "Retry limit reached".also { warnThrottled(target, it) }
    }

    private fun safeRedactedPlaceholder(): String =
        runCatching { Messages.msg("commands.test.redacted-url") }.getOrDefault("<the address you set>")

    /** The HTTP client wraps network errors, which hid them from the retry above. */
    private fun unwrap(error: Throwable): Throwable =
        (error as? java.util.concurrent.CompletionException)?.cause ?: error

    private suspend fun sendHttpAsync(url: String, body: String, extraHeaders: Map<String, String> = emptyMap()): HttpOutcome {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Content-Type", "application/json")
            .header("User-Agent", "BetterAntiDupe")
        for ((k, v) in extraHeaders) builder.header(k, v)
        val request = builder
            .POST(HttpRequest.BodyPublishers.ofString(body))
            .build()
        val response = suspendCancellableCoroutine<HttpResponse<String>> { cont ->
            val future = httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            cont.invokeOnCancellation { future.cancel(true) }
            future.whenComplete { resp, err ->
                if (!cont.isActive) return@whenComplete
                if (err != null) cont.resumeWithException(unwrap(err)) else cont.resume(resp)
            }
        }
        val retryAfter = response.headers().firstValue("Retry-After").orElse(null)
            ?: response.headers().firstValue("X-RateLimit-Reset-After").orElse(null)
        val retrySeconds = retryAfter?.trim()?.toDoubleOrNull()?.let { kotlin.math.ceil(it).toLong() }
        return HttpOutcome(response.statusCode(), retrySeconds)
    }

    /**
     * A webhook address is itself a password, and a bad one is reported by quoting it back in
     * full. Console logs get pasted into support channels, so keep addresses out of them.
     */
    private fun redact(reason: String, placeholder: String): String = WEB_ADDRESS.replace(reason, placeholder)

    private fun warnThrottled(target: String, reason: String) {
        val now = clock()
        var log = false
        lastFailureLog.compute(target) { _, prev ->
            if (prev == null || now - prev >= 60_000L) { log = true; now } else prev
        }
        if (log) logger.warning("[Notify] $target notification failed: $reason")
    }

    internal companion object {
        private const val MAX_RATE_LIMIT_SECONDS = 86_400L
        private const val MAX_DIGEST_WINDOW_SECONDS = 3_600L
        private const val MAX_DIGEST_BATCH = 50
        private const val MAX_RATE_ENTRIES = 1_000
        private const val MAX_RETRIES = 2
        private const val MAX_RETRY_AFTER_SECONDS = 30L
        private const val MAX_PRE_WAIT_MS = 15_000L
        private const val TRANSIENT_RETRY_DELAY_MS = 1_000L
        private const val MAX_DISCORD_TITLE = 256
        private const val MAX_DISCORD_DESC = 4_000
        private const val MAX_TELEGRAM_TEXT = 4_000
        private const val MAX_SLACK_TEXT = 4_000

        private val COLOR_CODES = Regex("(?:§x(?:§[0-9a-f]){6}|&#[0-9a-f]{6}|[§&][0-9a-fk-orx])", RegexOption.IGNORE_CASE)
        private val WEB_ADDRESS = Regex("""https?://\S*""", RegexOption.IGNORE_CASE)
        private val DISCORD_MARKDOWN = Regex("""([\\*_~`|\[\]()])""")

        private fun stripColors(s: String): String = s.replace(COLOR_CODES, "")

        private fun defaultPlainText(alert: DupeAlert): String {
            val severity = Messages.msg("alerts.severities.${alert.severity.name.lowercase()}")
            val line = BetterAntiDupe.formatAlertLine(alert, recipient = null, includeCriticalSuffix = false)
            return stripColors("$line [$severity]")
        }

        internal fun escapeSlack(text: String): String =
            text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        internal fun escapeDiscordMarkdown(text: String): String =
            DISCORD_MARKDOWN.replace(text) { "\\${it.groupValues[1]}" }

        internal fun truncate(text: String, maxLen: Int): String {
            if (text.length <= maxLen) return text
            return text.substring(0, (maxLen - 3).coerceAtLeast(0)) + "..."
        }

        internal fun computeGenericSignature(secret: String, timestampSeconds: Long, body: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            val digest = mac.doFinal("$timestampSeconds.$body".toByteArray(Charsets.UTF_8))
            return "sha256=${HexFormat.of().formatHex(digest)}"
        }
    }
}
