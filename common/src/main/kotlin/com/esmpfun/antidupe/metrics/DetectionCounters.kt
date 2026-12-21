package com.esmpfun.antidupe.metrics

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tallies uploaded by [MetricsService]. Every value is a plain count and nothing else: no player,
 * no UUID, no world or coordinates, no server name.
 */
object DetectionCounters {

    internal data class Snapshot(
        val detections: Long,
        val itemsRemoved: Long,
        val byType: Map<String, Long>,
        val bySeverity: Map<String, Long>,
        val byMaterial: Map<String, Long>,
        val itemsRemovedByMaterial: Map<String, Long>,
        val preventionBlocks: Map<String, Long>,
        val preventionReasons: Map<String, Long> = emptyMap(),
        val takenAtNanos: Long
    )

    data class SessionStatsSnapshot(
        val startedAtMs: Long,
        val detections: Long,
        val itemsRemoved: Long,
        val byType: Map<String, Long>,
        val bySeverity: Map<String, Long>,
        val byMaterial: Map<String, Long>,
        val itemsRemovedByMaterial: Map<String, Long>,
        val preventionBlocks: Map<String, Long>,
        val preventionReasons: Map<String, Long>
    )

    private const val SNAPSHOT_REUSE_NS = 2_000_000_000L

    @Volatile private var startedAtMs: Long = System.currentTimeMillis()
    private val detections = AtomicLong()
    private val itemsRemoved = AtomicLong()
    private val byType = ConcurrentHashMap<String, AtomicLong>()
    private val bySeverity = ConcurrentHashMap<String, AtomicLong>()
    private val byMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val itemsRemovedByMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val preventionBlocks = ConcurrentHashMap<String, AtomicLong>()
    private val preventionReasons = ConcurrentHashMap<String, AtomicLong>()
    // Non-resetting counts for the current server run (shown in /adp ledger status, /adp stats, Prometheus).
    private val sessionDetections = AtomicLong()
    private val sessionItemsRemoved = AtomicLong()
    private val sessionByType = ConcurrentHashMap<String, AtomicLong>()
    private val sessionBySeverity = ConcurrentHashMap<String, AtomicLong>()
    private val sessionByMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val sessionItemsRemovedByMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val sessionPreventionBlocks = ConcurrentHashMap<String, AtomicLong>()
    private val sessionPreventionReasons = ConcurrentHashMap<String, AtomicLong>()

    @Volatile private var pendingFlush: Snapshot? = null

    private fun ConcurrentHashMap<String, AtomicLong>.bump(key: String, by: Long = 1) {
        compute(key) { _, cur ->
            val next = cur ?: AtomicLong()
            next.addAndGet(by)
            next
        }
    }

    private fun ConcurrentHashMap<String, AtomicLong>.subtract(sent: Map<String, Long>) {
        for ((key, amount) in sent) {
            if (amount <= 0) continue
            computeIfPresent(key) { _, cur ->
                val remaining = cur.addAndGet(-amount)
                if (remaining <= 0L) null else cur
            }
        }
    }

    private fun AtomicLong.subtractClamped(amount: Long) {
        if (amount <= 0) return
        updateAndGet { cur -> (cur - amount).coerceAtLeast(0L) }
    }

    /** All three must be enum names, never free text: they are uploaded verbatim. */
    fun recordDetection(type: String, severity: String, material: String) {
        detections.incrementAndGet()
        byType.bump(type)
        bySeverity.bump(severity)
        byMaterial.bump(material)
        sessionDetections.incrementAndGet()
        sessionByType.bump(type)
        sessionBySeverity.bump(severity)
        sessionByMaterial.bump(material)
    }

    fun recordItemsRemoved(material: String, count: Int) {
        if (count <= 0) return
        itemsRemoved.addAndGet(count.toLong())
        itemsRemovedByMaterial.bump(material, count.toLong())
        sessionItemsRemoved.addAndGet(count.toLong())
        sessionItemsRemovedByMaterial.bump(material, count.toLong())
    }

    /**
     * [kind] is one of the stable tags `rail`, `carpet`, `tnt`, `gravity`, `string`,
     * `container_desync`, `hidden_menu`, `reverted_placement`, `disconnect`.
     * When [reason] is provided, a granular sub-counter `$kind:$reason` is recorded alongside
     * the top-level rollup.
     */
    fun recordPreventionBlock(kind: String, reason: String? = null) {
        preventionBlocks.bump(kind)
        sessionPreventionBlocks.bump(kind)
        if (!reason.isNullOrBlank()) {
            val subKey = "$kind:$reason"
            preventionReasons.bump(subKey)
            sessionPreventionReasons.bump(subKey)
        }
    }

    fun detections(): Number = detections.get()
    fun itemsRemoved(): Number = itemsRemoved.get()
    fun byType(): Map<String, Number> = byType.mapValues { it.value.get() }
    fun bySeverity(): Map<String, Number> = bySeverity.mapValues { it.value.get() }
    fun byMaterial(): Map<String, Number> = byMaterial.mapValues { it.value.get() }
    fun itemsRemovedByMaterial(): Map<String, Number> = itemsRemovedByMaterial.mapValues { it.value.get() }
    fun preventionBlocks(): Map<String, Number> = preventionBlocks.mapValues { it.value.get() }
    fun preventionReasons(): Map<String, Number> = preventionReasons.mapValues { it.value.get() }
    fun sessionPreventionBlocks(): Map<String, Long> = sessionPreventionBlocks.mapValues { it.value.get() }
    fun sessionPreventionReasons(): Map<String, Long> = sessionPreventionReasons.mapValues { it.value.get() }

    /** Cumulative, non-resetting snapshot for `/adp stats` and Prometheus export. */
    fun sessionSnapshot(): SessionStatsSnapshot = SessionStatsSnapshot(
        startedAtMs = startedAtMs,
        detections = sessionDetections.get(),
        itemsRemoved = sessionItemsRemoved.get(),
        byType = sessionByType.mapValues { it.value.get() },
        bySeverity = sessionBySeverity.mapValues { it.value.get() },
        byMaterial = sessionByMaterial.mapValues { it.value.get() },
        itemsRemovedByMaterial = sessionItemsRemovedByMaterial.mapValues { it.value.get() },
        preventionBlocks = sessionPreventionBlocks.mapValues { it.value.get() },
        preventionReasons = sessionPreventionReasons.mapValues { it.value.get() }
    )

    /** Compact plain-text summary of blocks during this server run, with sub-reasons in parentheses. */
    fun formatSessionPreventionSummary(): String {
        val top = sessionPreventionBlocks()
        if (top.isEmpty()) return ""
        val reasons = sessionPreventionReasons()
        return top.entries
            .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
            .joinToString(", ") { (kind, count) ->
                val prefix = "$kind:"
                val subs = reasons.entries
                    .filter { it.key.startsWith(prefix) && it.value > 0L }
                    .sortedWith(compareByDescending<Map.Entry<String, Long>> { it.value }.thenBy { it.key })
                    .map { "${it.key.removePrefix(prefix)}=${it.value}" }
                if (subs.isEmpty()) "$kind=$count" else "$kind=$count (${subs.joinToString(", ")})"
            }
    }

    /**
     * Returns one consistent snapshot shared across every FastStats metric supplier during a single
     * upload cycle so totals and breakdowns always agree.
     */
    @Synchronized
    internal fun captureForUpload(nowNanos: Long = System.nanoTime()): Snapshot {
        val current = pendingFlush
        if (current != null && nowNanos - current.takenAtNanos < SNAPSHOT_REUSE_NS) return current
        val snap = Snapshot(
            detections = detections.get(),
            itemsRemoved = itemsRemoved.get(),
            byType = byType.mapValues { it.value.get() },
            bySeverity = bySeverity.mapValues { it.value.get() },
            byMaterial = byMaterial.mapValues { it.value.get() },
            itemsRemovedByMaterial = itemsRemovedByMaterial.mapValues { it.value.get() },
            preventionBlocks = preventionBlocks.mapValues { it.value.get() },
            preventionReasons = preventionReasons.mapValues { it.value.get() },
            takenAtNanos = nowNanos
        )
        pendingFlush = snap
        return snap
    }

    /**
     * Subtracts only the counts that were actually uploaded so increments recorded while the HTTP
     * request was in flight are preserved for the next flush.
     */
    @Synchronized
    fun commitFlush() {
        val snap = pendingFlush ?: return
        pendingFlush = null
        detections.subtractClamped(snap.detections)
        itemsRemoved.subtractClamped(snap.itemsRemoved)
        byType.subtract(snap.byType)
        bySeverity.subtract(snap.bySeverity)
        byMaterial.subtract(snap.byMaterial)
        itemsRemovedByMaterial.subtract(snap.itemsRemovedByMaterial)
        preventionBlocks.subtract(snap.preventionBlocks)
        preventionReasons.subtract(snap.preventionReasons)
    }

    @Synchronized
    fun reset() {
        pendingFlush = null
        startedAtMs = System.currentTimeMillis()
        detections.set(0)
        itemsRemoved.set(0)
        byType.clear()
        bySeverity.clear()
        byMaterial.clear()
        itemsRemovedByMaterial.clear()
        preventionBlocks.clear()
        preventionReasons.clear()
        sessionDetections.set(0)
        sessionItemsRemoved.set(0)
        sessionByType.clear()
        sessionBySeverity.clear()
        sessionByMaterial.clear()
        sessionItemsRemovedByMaterial.clear()
        sessionPreventionBlocks.clear()
        sessionPreventionReasons.clear()
    }
}
