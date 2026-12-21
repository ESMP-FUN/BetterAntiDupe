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
        val takenAtNanos: Long
    )

    private const val SNAPSHOT_REUSE_NS = 2_000_000_000L

    private val detections = AtomicLong()
    private val itemsRemoved = AtomicLong()
    private val byType = ConcurrentHashMap<String, AtomicLong>()
    private val bySeverity = ConcurrentHashMap<String, AtomicLong>()
    private val byMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val itemsRemovedByMaterial = ConcurrentHashMap<String, AtomicLong>()
    private val preventionBlocks = ConcurrentHashMap<String, AtomicLong>()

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
    }

    fun recordItemsRemoved(material: String, count: Int) {
        if (count <= 0) return
        itemsRemoved.addAndGet(count.toLong())
        itemsRemovedByMaterial.bump(material, count.toLong())
    }

    /**
     * [kind] is one of the stable tags `rail`, `carpet`, `tnt`, `gravity`, `string`,
     * `container_desync`, `hidden_menu`, `reverted_placement`, `disconnect`.
     */
    fun recordPreventionBlock(kind: String) = preventionBlocks.bump(kind)

    fun detections(): Number = detections.get()
    fun itemsRemoved(): Number = itemsRemoved.get()
    fun byType(): Map<String, Number> = byType.mapValues { it.value.get() }
    fun bySeverity(): Map<String, Number> = bySeverity.mapValues { it.value.get() }
    fun byMaterial(): Map<String, Number> = byMaterial.mapValues { it.value.get() }
    fun itemsRemovedByMaterial(): Map<String, Number> = itemsRemovedByMaterial.mapValues { it.value.get() }
    fun preventionBlocks(): Map<String, Number> = preventionBlocks.mapValues { it.value.get() }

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
    }

    @Synchronized
    fun reset() {
        pendingFlush = null
        detections.set(0)
        itemsRemoved.set(0)
        byType.clear()
        bySeverity.clear()
        byMaterial.clear()
        itemsRemovedByMaterial.clear()
        preventionBlocks.clear()
    }
}
