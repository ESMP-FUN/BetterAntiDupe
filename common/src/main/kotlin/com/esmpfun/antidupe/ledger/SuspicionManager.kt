package com.esmpfun.antidupe.ledger

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Per-player suspicion, made of two parts:
 *
 *  - Earned floor, raised by deterministic detections. Halves after each full day without a new
 *    one, so an old false alarm stops lowering the bar. An admin confirm pins it high instead.
 *  - Transient heat, raised by low-confidence signals and eroded once a player goes quiet.
 *
 * Effective suspicion is floor plus heat, clamped to 0..100, and it lowers the alert threshold.
 * [sensitivity] runs 1..100, 50 being balanced, and scales every threshold.
 */
class SuspicionManager(
    @Volatile var sensitivity: Int = 50,
    /** Keeps admin-confirmed players across restarts; null keeps them in memory only. */
    private val confirmedFile: java.io.File? = null
) {

    private data class Score(
        val floor: Double = 0.0,
        val confirmed: Boolean = false,
        val heat: Double = 0.0,
        val lastSignal: Long = 0L,
        val lastFloorBump: Long = 0L
    )

    private val scores = ConcurrentHashMap<UUID, Score>()

    init {
        val file = confirmedFile
        if (file != null && file.isFile) {
            runCatching { file.readLines() }.getOrDefault(emptyList())
                .mapNotNull { runCatching { UUID.fromString(it.trim()) }.getOrNull() }
                .forEach { scores[it] = Score(confirmed = true) }
        }
    }

    @Synchronized
    private fun saveConfirmed() {
        val file = confirmedFile ?: return
        val ids = scores.filterValues { it.confirmed }.keys.map { it.toString() }.sorted()
        file.parentFile?.mkdirs()
        val tmp = java.io.File(file.parentFile, file.name + ".tmp")
        tmp.writeText(ids.joinToString("\n", postfix = if (ids.isEmpty()) "" else "\n"))
        try {
            Files.move(
                tmp.toPath(), file.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val DETERMINISTIC_FLOOR_BUMP = 25.0
        const val CONFIRM_FLOOR = 90.0
        const val HEAT_PER_SIGNAL = 1.0
        const val HEAT_DECAY_PER_TICK = 1.0         // removed per decay call, which runs every 5 min
        const val HEAT_REPEAT_WINDOW_MS = 60_000L   // a nudge only counts if another landed this recently
        const val IDLE_BEFORE_DECAY_MS = 300_000L
        const val FLOOR_HALF_LIFE_MS = 86_400_000L
        const val MAX = 100.0
    }

    fun suspicion(player: UUID): Double {
        val s = scores[player] ?: return 0.0
        val floor = if (s.confirmed) maxOf(s.floor, CONFIRM_FLOOR) else s.floor
        return (floor + s.heat).coerceIn(0.0, MAX)
    }

    fun floor(player: UUID): Double {
        val s = scores[player] ?: return 0.0
        return if (s.confirmed) maxOf(s.floor, CONFIRM_FLOOR) else s.floor
    }

    fun bumpFloor(player: UUID, amount: Double = DETERMINISTIC_FLOOR_BUMP, now: Long = System.currentTimeMillis()) {
        scores.compute(player) { _, cur ->
            val s = cur ?: Score()
            s.copy(
                floor = (s.floor + amount).coerceIn(0.0, MAX),
                lastSignal = now,
                lastFloorBump = now
            )
        }
    }

    /** An isolated burst adds nothing; only a signal repeated inside the window accrues heat. */
    fun addHeat(player: UUID, amount: Double = HEAT_PER_SIGNAL, now: Long = System.currentTimeMillis()) {
        scores.compute(player) { _, cur ->
            val s = cur ?: Score()
            val nextHeat = if (cur != null && s.lastSignal != 0L && now - s.lastSignal <= HEAT_REPEAT_WINDOW_MS) {
                (s.heat + amount).coerceIn(0.0, MAX)
            } else {
                s.heat
            }
            s.copy(heat = nextHeat, lastSignal = now)
        }
    }

    fun decay(now: Long = System.currentTimeMillis()) {
        for (player in scores.keys.toList()) {
            scores.computeIfPresent(player) { _, s ->
                val nextHeat = if (s.heat > 0.0 && now - s.lastSignal >= IDLE_BEFORE_DECAY_MS) {
                    (s.heat - HEAT_DECAY_PER_TICK).coerceAtLeast(0.0)
                } else s.heat

                var nextFloor = s.floor
                var nextLastFloorBump = s.lastFloorBump
                if (nextFloor > 0.0 && now - nextLastFloorBump >= FLOOR_HALF_LIFE_MS) {
                    val periods = ((now - nextLastFloorBump) / FLOOR_HALF_LIFE_MS).coerceAtMost(64L)
                    repeat(periods.toInt()) {
                        nextFloor = if (nextFloor < 1.0) 0.0 else nextFloor / 2.0
                    }
                    nextLastFloorBump += periods * FLOOR_HALF_LIFE_MS
                }

                val keepForRepeat = s.lastSignal != 0L && now - s.lastSignal <= HEAT_REPEAT_WINDOW_MS
                if (!s.confirmed && nextFloor == 0.0 && nextHeat == 0.0 && !keepForRepeat) {
                    null
                } else {
                    s.copy(floor = nextFloor, heat = nextHeat, lastFloorBump = nextLastFloorBump)
                }
            }
        }
    }

    fun confirm(player: UUID) {
        var changed = false
        scores.compute(player) { _, cur ->
            val s = cur ?: Score()
            if (s.confirmed) s else {
                changed = true
                s.copy(confirmed = true)
            }
        }
        if (changed) saveConfirmed()
    }

    fun clear(player: UUID) {
        if (scores.remove(player)?.confirmed == true) saveConfirmed()
    }

    /** How much excess trips an alert. Higher sensitivity or suspicion both lower the bar. */
    fun effectiveThreshold(player: UUID, base: Int): Double =
        effectiveThresholdFor(suspicion(player), base)

    /** Computes the threshold using a previously snapshotted suspicion score so a pass stays order-independent. */
    fun effectiveThresholdFor(suspicionScore: Double, base: Int): Double {
        val sensFactor = (sensitivity.coerceIn(1, 100)) / 50.0
        val suspFactor = 1.0 + suspicionScore.coerceIn(0.0, MAX) / 100.0
        return (base / sensFactor / suspFactor).coerceAtLeast(1.0)
    }
}
