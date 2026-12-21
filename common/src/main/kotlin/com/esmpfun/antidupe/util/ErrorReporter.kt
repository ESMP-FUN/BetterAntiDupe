package com.esmpfun.antidupe.util

import com.esmpfun.antidupe.metrics.MetricsService
import kotlinx.coroutines.CoroutineExceptionHandler
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Level
import java.util.logging.Logger

/**
 * One route for every failure that is not already handled where it happens. Both sinks are
 * throttled per site and exception type, because the failures worth catching here are the ones
 * that repeat every tick: a full disk, an unreachable database.
 */
object ErrorReporter {

    private const val LOG_INTERVAL_NS = 60_000_000_000L
    private const val REPORT_INTERVAL_NS = 600_000_000_000L
    private const val MAX_CAUSE_DEPTH = 10
    private const val MAX_THROTTLE_KEYS = 256

    private class State(
        val logger: Logger? = null,
        val metrics: () -> MetricsService? = { null },
        val paths: List<Pair<String, String>> = emptyList()
    )

    private data class ThrottleSlot(val firedAtNanos: Long, val suppressed: Int = 0)

    @Volatile private var state = State()
    @Volatile internal var clockNanos: () -> Long = System::nanoTime
    private val lastLogged = ConcurrentHashMap<String, ThrottleSlot>()
    private val lastReported = ConcurrentHashMap<String, ThrottleSlot>()

    private val isWindows: Boolean =
        System.getProperty("os.name", "").contains("win", ignoreCase = true)

    private val URI_CREDENTIALS = Regex("""((?:rediss?|https?|jdbc:[a-z0-9]+)://)[^\s@]+@""", RegexOption.IGNORE_CASE)
    private val DISCORD_WEBHOOK = Regex("""https?://(?:(?:ptb|canary)\.)?discord(?:app)?\.com/api/webhooks/\S+""", RegexOption.IGNORE_CASE)
    private val SLACK_WEBHOOK = Regex("""https?://hooks\.slack\.com/services/\S+""", RegexOption.IGNORE_CASE)
    private val TELEGRAM_BOT_PATH = Regex("""/bot\d+:[^/\s]+""", RegexOption.IGNORE_CASE)
    private val BEARER_TOKEN = Regex("""((?:authorization\s*[:=]\s*)?\bbearer\s+)\S+""", RegexOption.IGNORE_CASE)
    private val KV_SECRET = Regex(
        """(["']?(?:password|pass|pwd|token|secret|api[_-]?key|signing[_-]?key|hmac|auth)["']?\s*[:=]\s*["']?)[^\s"',;}\]]+""",
        RegexOption.IGNORE_CASE
    )
    private val MAC_HOME = Regex("""/Users/[^/\s]+""", RegexOption.IGNORE_CASE)
    private val HOSTING_PATH = Regex("""/(?:srv|opt|var/lib|root)/[^\s:]+""")

    fun init(logger: Logger, dataFolder: File, metrics: () -> MetricsService?) {
        val mappings = LinkedHashMap<String, String>()
        fun addPathVariants(raw: String?, replacement: String) {
            if (raw.isNullOrBlank()) return
            val trimmed = raw.trimEnd('/', '\\')
            if (trimmed.isEmpty()) return
            mappings.putIfAbsent(trimmed, replacement)
            val forward = trimmed.replace('\\', '/')
            if (forward != trimmed) mappings.putIfAbsent(forward, replacement)
        }

        val pluginLabel = "plugins/${dataFolder.name}"
        val absData = dataFolder.absoluteFile.toPath().normalize()
        addPathVariants(absData.toString(), pluginLabel)
        addPathVariants(absData.parent?.parent?.toString(), ".")

        runCatching { dataFolder.canonicalFile.toPath().normalize() }.getOrNull()?.let { canonData ->
            addPathVariants(canonData.toString(), pluginLabel)
            addPathVariants(canonData.parent?.parent?.toString(), ".")
        }

        listOf(
            System.getProperty("user.home") to "~",
            System.getProperty("java.io.tmpdir") to "<temp>"
        ).forEach { (dir, label) ->
            if (!dir.isNullOrBlank()) {
                val file = File(dir)
                addPathVariants(file.absoluteFile.toPath().normalize().toString(), label)
                runCatching { file.canonicalFile.toPath().normalize().toString() }.getOrNull()?.let {
                    addPathVariants(it, label)
                }
            }
        }

        // Longest first, so the plugin folder wins over the server folder inside it.
        val sortedPaths = mappings.entries
            .map { it.key to it.value }
            .sortedByDescending { it.first.length }

        state = State(logger = logger, metrics = metrics, paths = sortedPaths)
        lastLogged.clear()
        lastReported.clear()
    }

    /** Releases the plugin, so a server reload can let go of the old copy of it. */
    fun shutdown() {
        state = State()
        lastLogged.clear()
        lastReported.clear()
    }

    /** [where] is a fixed label, never a player, world or file name: it is the throttle key. */
    fun report(where: String, t: Throwable) {
        val current = state
        val now = clockNanos()
        val key = "$where:${t.javaClass.simpleName}"

        val logSuppressed = due(lastLogged, key, now, LOG_INTERVAL_NS)
        if (logSuppressed >= 0) {
            val suffix = if (logSuppressed > 0) " ($logSuppressed similar error(s) suppressed)" else ""
            val safeForConsole = sanitizeInternal(t, MAX_CAUSE_DEPTH, stripPaths = false, visited = identitySet())
            current.logger?.log(Level.WARNING, "Something went wrong in $where$suffix", safeForConsole)
        }

        val m = current.metrics() ?: return
        val reportSuppressed = due(lastReported, key, now, REPORT_INTERVAL_NS)
        if (reportSuppressed >= 0) {
            m.report(where, sanitize(t, MAX_CAUSE_DEPTH))
        }
    }

    /** Catches what a coroutine in this scope throws; without one it goes to the JVM's stderr. */
    fun handler(where: String): CoroutineExceptionHandler =
        CoroutineExceptionHandler { _, t -> report(where, t) }

    /** Strips paths, credentials, webhooks, and tokens from [t], its causes, and its suppressed exceptions. */
    fun sanitize(t: Throwable, depth: Int = MAX_CAUSE_DEPTH): Throwable =
        sanitizeInternal(t, depth, stripPaths = true, visited = identitySet())

    /**
     * Error reports carry no server or player detail, but a database or file error quotes the
     * path it failed on, and that names the hosting account. Stack traces hold class names only,
     * so the message is the one part that needs shortening.
     */
    internal fun withoutPaths(t: Throwable, depth: Int): Throwable =
        sanitizeInternal(t, depth, stripPaths = true, visited = identitySet())

    private fun identitySet(): MutableSet<Throwable> =
        Collections.newSetFromMap(IdentityHashMap())

    private fun sanitizeInternal(
        t: Throwable,
        depth: Int,
        stripPaths: Boolean,
        visited: MutableSet<Throwable>
    ): Throwable {
        if (!visited.add(t)) {
            return ReportedFailure(t.javaClass.name, "${t.javaClass.name}: <cyclic cause>", null).also {
                it.stackTrace = t.stackTrace
            }
        }
        val origCause = t.cause
        val sanitizedCause = if (origCause != null && origCause !== t && depth > 0) {
            sanitizeInternal(origCause, depth - 1, stripPaths, visited)
        } else null

        val origSuppressed = t.suppressed
        var suppressedChanged = false
        val sanitizedSuppressed = ArrayList<Throwable>(origSuppressed.size)
        if (depth > 0) {
            for (sup in origSuppressed) {
                if (sup === t || sup in visited) {
                    suppressedChanged = true
                    continue
                }
                val clean = sanitizeInternal(sup, depth - 1, stripPaths, visited)
                if (clean !== sup) suppressedChanged = true
                sanitizedSuppressed.add(clean)
            }
        } else if (origSuppressed.isNotEmpty()) {
            suppressedChanged = true
        }

        val message = t.message
        val cleaned = message?.let { raw ->
            val withPaths = if (stripPaths) shorten(raw) else raw
            redactSecrets(withPaths, stripPaths)
        }

        val causeChanged = sanitizedCause !== origCause
        if (cleaned == message && !causeChanged && !suppressedChanged) return t

        return ReportedFailure(t.javaClass.name, "${t.javaClass.name}: ${cleaned ?: ""}", sanitizedCause).also {
            it.stackTrace = t.stackTrace
            for (sup in sanitizedSuppressed) it.addSuppressed(sup)
        }
    }

    private fun shorten(message: String): String {
        var out = message
        val paths = state.paths
        for ((from, to) in paths) {
            out = if (isWindows) {
                if (out.contains(from, ignoreCase = true)) out.replace(from, to, ignoreCase = true) else out
            } else {
                if (out.contains(from)) out.replace(from, to) else out
            }
        }
        return out
    }

    internal fun redactSecrets(message: String, stripGenericPaths: Boolean = true): String {
        var out = message
        out = URI_CREDENTIALS.replace(out) { "${it.groupValues[1]}[redacted]@" }
        out = DISCORD_WEBHOOK.replace(out, "[webhook hidden]")
        out = SLACK_WEBHOOK.replace(out, "[webhook hidden]")
        out = TELEGRAM_BOT_PATH.replace(out, "/bot[redacted]")
        out = BEARER_TOKEN.replace(out) { "${it.groupValues[1]}[redacted]" }
        out = KV_SECRET.replace(out) { "${it.groupValues[1]}[redacted]" }
        if (stripGenericPaths) {
            out = MAC_HOME.replace(out, "[path hidden]")
            out = HOSTING_PATH.replace(out, "[path hidden]")
        }
        return out
    }

    /** Carries a failure whose text has been sanitized; [originalType] keeps the original class for grouping. */
    internal class ReportedFailure(
        val originalType: String,
        message: String,
        cause: Throwable?
    ) : Exception(message, cause)

    /** Returns -1 when suppressed, or the count of previously suppressed occurrences when firing. */
    private fun due(seen: ConcurrentHashMap<String, ThrottleSlot>, key: String, now: Long, intervalNs: Long): Int {
        if (!seen.containsKey(key) && seen.size >= MAX_THROTTLE_KEYS) {
            seen.entries.removeIf { now - it.value.firedAtNanos >= intervalNs }
            if (seen.size >= MAX_THROTTLE_KEYS) return -1
        }
        var suppressedToReport = -1
        seen.compute(key) { _, previous ->
            if (previous == null || now - previous.firedAtNanos >= intervalNs) {
                suppressedToReport = previous?.suppressed ?: 0
                ThrottleSlot(now, 0)
            } else {
                previous.copy(suppressed = previous.suppressed + 1)
            }
        }
        return suppressedToReport
    }
}
