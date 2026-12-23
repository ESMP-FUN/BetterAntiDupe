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
    private val confirmedFile: java.io.File? = null,
    /** Optional verdict TTL in days; 0 means verdicts stay until cleared. */
    @Volatile var verdictTtlDays: Int = 0,
    private val onPersist: ((SuspicionRecord) -> Unit)? = null,
    private val onDelete: ((UUID) -> Unit)? = null,
    /** A score that wore off by itself, unlike [onDelete], which staff ask for. */
    private val onFade: ((UUID) -> Unit)? = onDelete
) {

    private data class Score(
        val floor: Double = 0.0,
        val confirmed: Boolean = false,
        val confirmedBy: String? = null,
        val confirmedAt: Long = 0L,
        val expiresAt: Long = 0L,
        val reason: String? = null,
        val heat: Double = 0.0,
        val lastSignal: Long = 0L,
        val lastFloorBump: Long = 0L
    ) {
        fun isVerdictExpired(now: Long): Boolean = confirmed && expiresAt > 0L && now >= expiresAt

        fun withoutVerdict(): Score =
            copy(confirmed = false, confirmedBy = null, confirmedAt = 0L, expiresAt = 0L, reason = null)

        fun toRecord(playerId: UUID): SuspicionRecord = SuspicionRecord(
            playerId = playerId,
            floor = floor,
            lastFloorBump = lastFloorBump,
            confirmed = confirmed,
            confirmedBy = confirmedBy,
            confirmedAt = confirmedAt,
            expiresAt = expiresAt,
            reason = reason
        )
    }

    private val scores = ConcurrentHashMap<UUID, Score>()

    /** The database [confirmedFile] is only a copy of; null while the file still has to be imported. */
    @Volatile private var copyOf: String? = null

    init {
        val file = confirmedFile
        if (file != null && file.isFile) {
            val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
            copyOf = lines.firstOrNull { it.startsWith(COPY_HEADER) }?.removePrefix(COPY_HEADER)?.trim()
            lines
                .mapNotNull { runCatching { UUID.fromString(it.trim()) }.getOrNull() }
                .forEach { scores[it] = Score(confirmed = true) }
        }
    }

    /**
     * Loads persisted records from storage, expires stale verdicts, and returns file entries that
     * [database] does not have yet. Call [importFinished] once those are saved. A null [database]
     * keeps nothing itself, so the file stays the record.
     */
    fun hydrate(
        records: Collection<SuspicionRecord>,
        now: Long = System.currentTimeMillis(),
        database: String? = null
    ): List<SuspicionRecord> {
        val alreadyImported = database != null && copyOf == database
        if (!alreadyImported) copyOf = null
        val toMigrate = ArrayList<SuspicionRecord>()
        val existingIds = HashSet<UUID>()
        for (rec in records) {
            existingIds.add(rec.playerId)
            val expired = rec.confirmed && rec.expiresAt > 0L && now >= rec.expiresAt
            val next = Score(
                floor = rec.floor,
                confirmed = rec.confirmed && !expired,
                confirmedBy = if (expired) null else rec.confirmedBy,
                confirmedAt = if (expired) 0L else rec.confirmedAt,
                expiresAt = if (expired) 0L else rec.expiresAt,
                reason = if (expired) null else rec.reason,
                lastFloorBump = rec.lastFloorBump
            )
            if (next.confirmed || next.floor > 0.0) {
                scores[rec.playerId] = next
            } else {
                // The file knows no end date, so an ended verdict would come back as a permanent one.
                scores.computeIfPresent(rec.playerId) { _, s ->
                    if (s.confirmed && s.confirmedAt == 0L) null else s
                }
            }
            if (expired) {
                if (next.floor > 0.0) onPersist?.invoke(next.toRecord(rec.playerId))
                else onFade?.invoke(rec.playerId)
            }
        }
        for ((id, s) in scores) {
            if (!s.confirmed || id in existingIds) continue
            if (!alreadyImported) {
                toMigrate.add(s.toRecord(id))
            } else if (s.confirmedAt == 0L) {
                // Cleared or ended on another server while this one was off.
                scores.remove(id, s)
            }
        }
        if (toMigrate.isEmpty() && database != null) {
            importFinished(database)
        } else if (records.isNotEmpty() || toMigrate.isNotEmpty()) {
            runCatching { saveConfirmed() }
        }
        return toMigrate
    }

    /** From here on the file is only a copy, so a verdict missing from [database] stays gone. */
    fun importFinished(database: String) {
        copyOf = database
        runCatching { saveConfirmed() }
    }

    fun recordOf(player: UUID, now: Long = System.currentTimeMillis()): SuspicionRecord? {
        val s = scores[player] ?: return null
        if (s.isVerdictExpired(now)) return null
        if (!s.confirmed && s.floor <= 0.0) return null
        return s.toRecord(player)
    }

    fun allRecords(now: Long = System.currentTimeMillis()): List<SuspicionRecord> =
        scores.entries.mapNotNull { (id, s) ->
            if (s.isVerdictExpired(now)) null
            else if (!s.confirmed && s.floor <= 0.0) null
            else s.toRecord(id)
        }

    /**
     * A record without a verdict never lifts one held here: the sender may simply not know about
     * it. Verdicts end by their own end date or through [applyRemoteClear].
     */
    fun applyRemoteUpdate(record: SuspicionRecord, now: Long = System.currentTimeMillis()) {
        val expired = record.confirmed && record.expiresAt > 0L && now >= record.expiresAt
        scores.compute(record.playerId) { _, cur ->
            val base = (cur ?: Score()).let { if (it.isVerdictExpired(now)) it.withoutVerdict() else it }
            val mergedFloor = maxOf(base.floor, record.floor)
            val mergedBump = maxOf(base.lastFloorBump, record.lastFloorBump)
            if (!record.confirmed || expired) {
                if (!base.confirmed && mergedFloor == 0.0 && base.heat == 0.0) null
                else base.copy(floor = mergedFloor, lastFloorBump = mergedBump)
            } else {
                base.copy(
                    floor = mergedFloor,
                    lastFloorBump = mergedBump,
                    confirmed = true,
                    confirmedBy = record.confirmedBy,
                    confirmedAt = record.confirmedAt,
                    expiresAt = record.expiresAt,
                    reason = record.reason
                )
            }
        }
        runCatching { saveConfirmed() }
    }

    fun applyRemoteClear(player: UUID) {
        if (scores.remove(player)?.confirmed == true) {
            runCatching { saveConfirmed() }
        }
    }

    @Synchronized
    private fun saveConfirmed() {
        val file = confirmedFile ?: return
        val ids = scores.filterValues { it.confirmed }.keys.map { it.toString() }.sorted()
        file.parentFile?.mkdirs()
        val tmp = java.io.File(file.parentFile, file.name + ".tmp")
        val lines = listOfNotNull(copyOf?.let { "$COPY_HEADER $it" }) + ids
        tmp.writeText(lines.joinToString("") { "$it\n" })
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
        private const val COPY_HEADER = "# Copy of the confirmed dupers kept in"
        const val DETERMINISTIC_FLOOR_BUMP = 25.0
        const val CONFIRM_FLOOR = 90.0
        const val HEAT_PER_SIGNAL = 1.0
        const val HEAT_DECAY_PER_TICK = 1.0         // removed per decay call, which runs every 5 min
        const val HEAT_REPEAT_WINDOW_MS = 60_000L   // a nudge only counts if another landed this recently
        const val IDLE_BEFORE_DECAY_MS = 300_000L
        const val FLOOR_HALF_LIFE_MS = 86_400_000L
        const val MAX = 100.0
    }

    fun suspicion(player: UUID, now: Long = System.currentTimeMillis()): Double {
        val s = scores[player] ?: return 0.0
        val activeConfirmed = s.confirmed && !s.isVerdictExpired(now)
        val floor = if (activeConfirmed) maxOf(s.floor, CONFIRM_FLOOR) else s.floor
        return (floor + s.heat).coerceIn(0.0, MAX)
    }

    fun floor(player: UUID, now: Long = System.currentTimeMillis()): Double {
        val s = scores[player] ?: return 0.0
        val activeConfirmed = s.confirmed && !s.isVerdictExpired(now)
        return if (activeConfirmed) maxOf(s.floor, CONFIRM_FLOOR) else s.floor
    }

    fun bumpFloor(player: UUID, amount: Double = DETERMINISTIC_FLOOR_BUMP, now: Long = System.currentTimeMillis()) {
        val updated = scores.compute(player) { _, cur ->
            val s = cur ?: Score()
            s.copy(
                floor = (s.floor + amount).coerceIn(0.0, MAX),
                lastSignal = now,
                lastFloorBump = now
            )
        }
        if (updated != null) onPersist?.invoke(updated.toRecord(player))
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
        var confirmedChanged = false
        for (player in scores.keys.toList()) {
            var persistAfter: SuspicionRecord? = null
            var deleteAfter = false
            scores.computeIfPresent(player) { _, s ->
                val verdictExpired = s.isVerdictExpired(now)
                val nextConfirmed = s.confirmed && !verdictExpired
                if (verdictExpired) confirmedChanged = true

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
                if (!nextConfirmed && nextFloor == 0.0 && nextHeat == 0.0 && !keepForRepeat) {
                    if (s.confirmed || s.floor > 0.0) deleteAfter = true
                    null
                } else {
                    val next = s.copy(
                        floor = nextFloor,
                        heat = nextHeat,
                        lastFloorBump = nextLastFloorBump,
                        confirmed = nextConfirmed,
                        confirmedBy = if (verdictExpired) null else s.confirmedBy,
                        confirmedAt = if (verdictExpired) 0L else s.confirmedAt,
                        expiresAt = if (verdictExpired) 0L else s.expiresAt,
                        reason = if (verdictExpired) null else s.reason
                    )
                    if (verdictExpired || nextFloor != s.floor) {
                        persistAfter = next.toRecord(player)
                    }
                    next
                }
            }
            if (deleteAfter) onFade?.invoke(player)
            else if (persistAfter != null) onPersist?.invoke(persistAfter!!)
        }
        if (confirmedChanged) runCatching { saveConfirmed() }
    }

    fun confirm(
        player: UUID,
        confirmedBy: String? = null,
        reason: String? = null,
        ttlMs: Long? = null,
        now: Long = System.currentTimeMillis()
    ) {
        val effectiveTtlMs = ttlMs ?: if (verdictTtlDays > 0) verdictTtlDays.toLong() * 86_400_000L else 0L
        val expiresAt = if (effectiveTtlMs > 0L) now + effectiveTtlMs else 0L
        var changed = false
        val updated = scores.compute(player) { _, cur ->
            val s = (cur ?: Score()).let { if (it.isVerdictExpired(now)) it.withoutVerdict() else it }
            if (s.confirmed && s.confirmedBy == confirmedBy && s.reason == reason && s.expiresAt == expiresAt) {
                s
            } else {
                changed = true
                s.copy(
                    confirmed = true,
                    confirmedBy = confirmedBy ?: s.confirmedBy,
                    confirmedAt = if (s.confirmedAt > 0L && confirmedBy == null) s.confirmedAt else now,
                    expiresAt = expiresAt,
                    reason = reason ?: s.reason
                )
            }
        }
        if (changed) {
            runCatching { saveConfirmed() }
            if (updated != null) onPersist?.invoke(updated.toRecord(player))
        }
    }

    fun clear(player: UUID) {
        val removed = scores.remove(player)
        if (removed?.confirmed == true) runCatching { saveConfirmed() }
        if (removed != null) onDelete?.invoke(player)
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
