package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.KeyedThrottle
import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Compares a player's real inventory against their ledger balance; a surplus is a dupe candidate. */
class ReconciliationEngine(
    private val plugin: Plugin,
    private val ledgerStorage: LedgerStorage,
    private val ownershipManager: OwnershipManager,
    private val trackedMaterials: Set<Material>,
    @Volatile private var tmarLimits: Map<Material, Int>,
    private val logger: Logger,
    private val scope: CoroutineScope,
    private val scheduler: PlatformScheduler,
    private val suspicion: SuspicionManager,
    @Volatile private var reconciliationCooldown: Long = 5000L,
    @Volatile private var alertThresholds: Map<Material, Int> = emptyMap(),
    @Volatile private var defaultAlertThreshold: Int = 5,
    private val settle: SettleTracker = SettleTracker(),
    private val onContested: (UUID) -> Unit = {},
    private val onClearVerdict: (UUID) -> Unit = {},
) {
    fun reloadTuning(
        tmarLimits: Map<Material, Int>,
        alertThresholds: Map<Material, Int>,
        defaultAlertThreshold: Int,
        reconciliationCooldownMs: Long
    ) {
        this.tmarLimits = HashMap(tmarLimits)
        this.alertThresholds = HashMap(alertThresholds)
        this.defaultAlertThreshold = defaultAlertThreshold.coerceAtLeast(1)
        this.reconciliationCooldown = reconciliationCooldownMs.coerceAtLeast(0L)
    }
    private val activeReconciliations = ConcurrentHashMap<UUID, Long>()
    private val writers = ConcurrentHashMap<UUID, Mutex>()
    private val suspects = ConcurrentHashMap<UUID, SuspectProfile>()
    private val alertListeners = CopyOnWriteArrayList<(DupeAlert, () -> Unit) -> Unit>()

    @Volatile var healLogLevel: Level = Level.FINE

    /** With leaving_creative_mode: ALERT, leaving creative with more than the record showed alerts. */
    @Volatile var alertOnLeavingCreative: Boolean = false

    private class LeavingCreative(val since: Long, val token: Long)

    /** Players between leaving creative mode and their record being reset, with when they left and a generation token. */
    private val leavingCreative = ConcurrentHashMap<UUID, LeavingCreative>()
    private val leavingTokenSeq = AtomicLong(0L)

    private data class SurplusMemory(val amount: Int, val seenAt: Long)
    private data class Washed(val amount: Int, val since: Long)

    /** The largest unexplained surplus seen per player and material within [WASH_WINDOW_MS]. */
    private val recentSurplus = ConcurrentHashMap<Pair<UUID, Material>, SurplusMemory>()

    /** Surplus written off by a negative-ledger heal that followed it, summed within the window. */
    private val washedSurplus = ConcurrentHashMap<Pair<UUID, Material>, Washed>()

    private val forgedAlertAt = ConcurrentHashMap<Pair<UUID, Material>, Long>()
    private val consecutiveSettleTimeouts = ConcurrentHashMap<UUID, AtomicInteger>()
    private val machineCopyThrottle = KeyedThrottle(30_000L)
    private val settleTimeoutWarnThrottle = KeyedThrottle(5 * 60_000L)

    internal val settleTracker: SettleTracker get() = settle

    internal suspend fun <T> withPlayerLock(playerId: UUID, block: suspend () -> T): T =
        writers.computeIfAbsent(playerId) { Mutex() }.withLock { block() }

    private companion object {
        const val WASH_WINDOW_MS = 86_400_000L
        const val SETTLE_WAIT_MS = 10_000L
        const val SETTLE_POLL_MS = 50L
        const val LEAVING_CREATIVE_STALE_MS = 30_000L
        const val LEAVING_CREATIVE_TRIES = 6
        const val FORGED_ALERT_EVERY_MS = 10 * 60_000L
        const val MAX_SUSPECTS = 5_000
        const val SETTLE_TIMEOUT_WARN_COUNT = 3
        const val WASH_HISTORY_SCAN_LIMIT = 100L
    }

    fun addAlertListener(listener: (DupeAlert) -> Unit) = addAlertGate { alert, accepted ->
        listener(alert)
        accepted()
    }

    /** Like [addAlertListener], but the alert only counts against the player once `accepted` is called. */
    fun addAlertGate(listener: (DupeAlert, accepted: () -> Unit) -> Unit) {
        alertListeners.add(listener)
    }

    private fun emitAlert(alert: DupeAlert, accepted: () -> Unit = {}) {
        alertListeners.forEach { it(alert, accepted) }
    }

    private class PlayerRetiredException : Exception()

    private class InventorySnapshot(
        val ownedCounts: Map<Material, Int>,
        val foreignItems: List<ForeignItem>,
        val forged: List<ForgedMark>,
        val settleVersion: Long,
        val settling: Boolean,
        val creative: Boolean
    )

    private sealed class SettledResult {
        class Ready(val snapshot: InventorySnapshot, val balances: Map<Material, Int>) : SettledResult()
        object Retired : SettledResult()
        object TimedOut : SettledResult()
    }

    private class PlannedMaterial(
        val material: Material,
        val ledgerBalance: Int,
        val actualCount: Int,
        val expected: Int,
        val heal: BaselineHeal?,
        val discrepancy: Discrepancy?,
        val alertWorthy: Boolean
    )

    private sealed class Evaluation {
        class Skipped(val result: ReconciliationResult) : Evaluation()
        class Ready(
            val now: Long,
            val snapshot: InventorySnapshot,
            val legacy: Boolean,
            val baseSuspicion: Double,
            val materials: List<PlannedMaterial>,
            val discrepancies: List<Discrepancy>,
            val alertWorthy: List<Discrepancy>,
            val tmarViolations: List<TmarViolation>,
            val foreignAlerts: List<ForeignItemAlert>
        ) : Evaluation()
    }

    /**
     * Must run on the player's own thread: Bukkit inventories and the BlockStateMeta
     * deserialization the deep scan performs are unsafe off-thread, and on Folia touching
     * them from Dispatchers.IO is a cross-region violation. Everything after this snapshot
     * works on the immutable copy, so storage I/O and threshold math stay off-thread.
     */
    private suspend fun snapshotInventory(player: Player, signOwn: Boolean = true): InventorySnapshot =
        suspendCancellableCoroutine { cont ->
            scheduler.runForEntity(
                player,
                Runnable {
                    if (!cont.isActive) return@Runnable
                    try {
                        // Read on the player's thread, where their clicks are handled, so no movement can
                        // start between these and the count.
                        val version = settle.version(player.uniqueId)
                        val settling = settle.isSettling(player.uniqueId)
                        // Same thread and same moment as the count, so signing changes nothing it sees.
                        val deep = ownershipManager.snapshotPlayerDeep(player, trackedMaterials, signOwn = signOwn)
                        val snap = InventorySnapshot(
                            ownedCounts = deep.ownedCounts,
                            foreignItems = deep.foreignItems,
                            forged = deep.forged,
                            settleVersion = version,
                            settling = settling,
                            creative = player.gameMode == GameMode.CREATIVE
                        )
                        if (cont.isActive) cont.resume(snap)
                    } catch (t: Throwable) {
                        if (cont.isActive) cont.resumeWithException(t)
                    }
                },
                onRetired = Runnable {
                    if (cont.isActive) cont.resumeWithException(PlayerRetiredException())
                }
            )
        }

    /** Returns null when the player leaves or retires before the snapshot executes. */
    suspend fun snapshotOwned(player: Player): Map<Material, Int>? = try {
        snapshotInventory(player, signOwn = false).ownedCounts
    } catch (_: PlayerRetiredException) {
        null
    }

    /**
     * Items that just moved are in the inventory before their ledger entry is written, and a
     * movement after the count changes the ledger before it is read. Either way the two disagree,
     * so a count and its balances only stand if nothing was settling and nothing moved between
     * them.
     */
    private suspend fun settledSnapshot(player: Player, started: Long, signOwn: Boolean): SettledResult {
        val playerId = player.uniqueId
        while (true) {
            if (!settle.isSettling(playerId)) {
                val candidate = try {
                    snapshotInventory(player, signOwn = signOwn)
                } catch (_: PlayerRetiredException) {
                    return SettledResult.Retired
                }
                if (!candidate.settling) {
                    val balances = ledgerStorage.getBalances(playerId, trackedMaterials)
                    if (!settle.isSettling(playerId) && settle.version(playerId) == candidate.settleVersion) {
                        consecutiveSettleTimeouts.remove(playerId)
                        return SettledResult.Ready(candidate, balances)
                    }
                }
            }
            if (System.currentTimeMillis() - started >= SETTLE_WAIT_MS) {
                val streak = consecutiveSettleTimeouts.computeIfAbsent(playerId) { AtomicInteger(0) }.incrementAndGet()
                if (streak >= SETTLE_TIMEOUT_WARN_COUNT && settleTimeoutWarnThrottle.allow(playerId.toString())) {
                    logger.warning(
                        "[CoC] Balance checks for ${player.name} have timed out $streak times in a row" +
                            " because items kept moving continuously."
                    )
                }
                return SettledResult.TimedOut
            }
            delay(SETTLE_POLL_MS)
        }
    }

    /**
     * Pure read-only evaluation of [player]'s current balances against what they carry.
     * Mutates nothing: no signing, no cooldown claims, no DB writes, no alerts, no suspicion edits.
     */
    private suspend fun evaluate(player: Player, started: Long, signOwn: Boolean, includeTmar: Boolean): Evaluation {
        val playerId = player.uniqueId
        leavingCreative[playerId]?.let { state ->
            if (started - state.since < LEAVING_CREATIVE_STALE_MS) return Evaluation.Skipped(
                ReconciliationResult(
                    player = playerId,
                    timestamp = started,
                    skipped = true,
                    reason = "Player is leaving creative mode",
                    reasonKey = "commands.reconcile.skip-leaving-creative"
                )
            )
            leavingCreative.remove(playerId, state)
        }

        val settled = settledSnapshot(player, started, signOwn = signOwn)
        val (snapshot, balances) = when (settled) {
            is SettledResult.Ready -> settled.snapshot to settled.balances
            SettledResult.Retired -> return Evaluation.Skipped(
                ReconciliationResult(
                    player = playerId,
                    timestamp = System.currentTimeMillis(),
                    skipped = true,
                    reason = "Player is no longer online",
                    reasonKey = "commands.reconcile.skip-offline"
                )
            )
            SettledResult.TimedOut -> return Evaluation.Skipped(
                ReconciliationResult(
                    player = playerId,
                    timestamp = System.currentTimeMillis(),
                    skipped = true,
                    reason = "Player is still moving items",
                    reasonKey = "commands.reconcile.skip-moving-items"
                )
            )
        }

        // Anything can be made in creative, so what they carry is only judged after they leave it.
        if (snapshot.creative) return Evaluation.Skipped(
            ReconciliationResult(
                player = playerId,
                timestamp = System.currentTimeMillis(),
                skipped = true,
                reason = "Player is in creative mode",
                reasonKey = "commands.reconcile.skip-creative"
            )
        )

        val now = System.currentTimeMillis()
        val legacy = CountingRules.isLegacy(ledgerStorage, playerId)
        val baseSuspicion = suspicion.suspicion(playerId)

        val planned = ArrayList<PlannedMaterial>(trackedMaterials.size)
        val discrepancies = mutableListOf<Discrepancy>()
        val alertWorthy = mutableListOf<Discrepancy>()
        val tmarViolations = mutableListOf<TmarViolation>()

        for (material in trackedMaterials.sortedBy { it.name }) {
            val ledgerBalance = balances[material] ?: 0
            val actualCount = snapshot.ownedCounts[material] ?: 0
            val heal = BaselineHeals.plan(ledgerBalance, actualCount, legacy)
            val expected = heal?.checkAgainst ?: ledgerBalance
            var disc: Discrepancy? = null
            var worthy = false
            if (actualCount > expected) {
                val excess = actualCount - expected
                disc = Discrepancy(material, expected, actualCount, excess)
                discrepancies.add(disc)
                val threshold = suspicion.effectiveThresholdFor(baseSuspicion, getAlertThreshold(material))
                if (excess >= threshold) {
                    worthy = true
                    alertWorthy.add(disc)
                }
            }
            planned.add(PlannedMaterial(material, ledgerBalance, actualCount, expected, heal, disc, worthy))

            if (includeTmar) {
                val tmarLimit = lookupMaterialSetting(tmarLimits, material)
                if (tmarLimit != null) {
                    val recentAcquisitions = ledgerStorage.getRecentAcquisitions(playerId, material)
                    if (recentAcquisitions > tmarLimit) {
                        tmarViolations.add(TmarViolation(material, recentAcquisitions, tmarLimit, LedgerStorage.TMAR_WINDOW_MINUTES))
                    }
                }
            }
        }

        val foreignAlerts = snapshot.foreignItems.map { foreign ->
            ForeignItemAlert(
                material = foreign.material,
                amount = foreign.amount,
                originalOwner = foreign.originalOwner,
                slot = foreign.slot
            )
        }

        return Evaluation.Ready(
            now = now,
            snapshot = snapshot,
            legacy = legacy,
            baseSuspicion = baseSuspicion,
            materials = planned,
            discrepancies = discrepancies,
            alertWorthy = alertWorthy,
            tmarViolations = tmarViolations,
            foreignAlerts = foreignAlerts
        )
    }

    /**
     * [ignoreCooldown] is for admin commands, which must always see a fresh count. A [quiet] run
     * only counts: it writes nothing, signs nothing, alerts nobody and leaves suspicion alone.
     */
    suspend fun reconcile(player: Player, ignoreCooldown: Boolean = false, quiet: Boolean = false): ReconciliationResult {
        if (quiet) {
            return when (val eval = evaluate(player, System.currentTimeMillis(), signOwn = false, includeTmar = true)) {
                is Evaluation.Skipped -> eval.result
                is Evaluation.Ready -> ReconciliationResult(
                    player = player.uniqueId,
                    timestamp = eval.now,
                    discrepancies = eval.discrepancies,
                    tmarViolations = eval.tmarViolations,
                    foreignItems = eval.foreignAlerts,
                    dupeDetected = eval.alertWorthy.isNotEmpty()
                )
            }
        }
        // One writing run per player at a time: two runs reading the same balance would each
        // heal it or each act on the same surplus.
        return withPlayerLock(player.uniqueId) {
            val playerId = player.uniqueId
            val started = System.currentTimeMillis()
            var onCooldown = false
            activeReconciliations.compute(playerId) { _, last ->
                if (!ignoreCooldown && last != null && started - last < reconciliationCooldown) {
                    onCooldown = true
                    last
                } else started
            }
            if (onCooldown) {
                return@withPlayerLock ReconciliationResult(
                    player = playerId,
                    timestamp = started,
                    skipped = true,
                    reason = "Cooldown active",
                    reasonKey = "commands.reconcile.skip-cooldown"
                )
            }
            when (val eval = evaluate(player, started, signOwn = true, includeTmar = true)) {
                is Evaluation.Skipped -> eval.result
                is Evaluation.Ready -> applyReconciliation(player, eval)
            }
        }
    }

    private suspend fun applyReconciliation(player: Player, eval: Evaluation.Ready): ReconciliationResult {
        val playerId = player.uniqueId
        val now = eval.now

        if (eval.snapshot.forged.isNotEmpty()) {
            val eligible = eval.snapshot.forged.filter { canAlertForged(playerId, it.material, now) }
            val names = if (eligible.isEmpty()) {
                emptyMap()
            } else {
                resolveOwnerNames(eligible.map { it.claimedOwner }.distinct())
            }
            flagForgedMarks(playerId, player.name, eval.snapshot.forged, names)
        }

        val acceptedAlerts = CopyOnWriteArrayList<Discrepancy>()
        for (item in eval.materials) {
            val material = item.material
            val key = playerId to material
            val heal = item.heal
            if (heal != null) {
                if (!eval.legacy && washedSurplus[key] == null) {
                    hydrateWashedHistory(playerId, material, now)
                }
                ledgerStorage.appendBuilt(
                    player = playerId,
                    action = LedgerAction.ADMIN_GIVE,
                    material = material,
                    quantity = heal.correction,
                    metadata = LedgerMetadata(notes = "BASELINE_HEAL: ledger ${item.ledgerBalance} -> ${item.ledgerBalance + heal.correction}")
                )
                if (eval.legacy && item.actualCount >= getAlertThreshold(material)) {
                    val level = if (item.actualCount >= 2 * getAlertThreshold(material)) Level.WARNING else Level.INFO
                    logger.log(
                        level,
                        "[CoC] Legacy record migration for ${player.name}/${humanizeEnumName(material.name)}: " +
                            "adopted ${item.actualCount} held item(s) (old balance ${item.ledgerBalance})."
                    )
                } else {
                    logger.log(
                        healLogLevel,
                        "[CoC] Re-baselined ${player.name}/$material: ledger was ${item.ledgerBalance}, now ${item.ledgerBalance + heal.correction} (incomplete-acquisition gap)"
                    )
                }
                val writtenOff = if (eval.legacy) heal.correction else -item.ledgerBalance
                checkWashedSurplus(player, material, writtenOff, now, eval.legacy, eval.baseSuspicion)
            }

            val disc = item.discrepancy
            if (disc != null) {
                recentSurplus.compute(key) { _, memory ->
                    if (memory == null || now - memory.seenAt > WASH_WINDOW_MS) SurplusMemory(disc.excess, now)
                    else SurplusMemory(maxOf(memory.amount, disc.excess), now)
                }
                if (item.alertWorthy) {
                    val friendly = humanizeEnumName(material.name)
                    emitAlert(DupeAlert(
                        type = AlertType.BALANCE_DISCREPANCY,
                        player = playerId,
                        playerName = player.name,
                        material = material,
                        details = "Carrying ${disc.actual} $friendly, but only ${disc.expected} accounted for (${disc.excess} extra)",
                        severity = calculateSeverity(material, disc.excess),
                        timestamp = now,
                        excess = disc.excess,
                        messageKey = "alerts.balance-discrepancy",
                        placeholders = mapOf(
                            "actual" to "${disc.actual}",
                            "expected" to "${disc.expected}",
                            "excess" to "${disc.excess}"
                        )
                    )) { acceptedAlerts.add(disc) }
                }
            }
        }

        // Apply suspicion bumps/heat after evaluating every material against the frozen threshold
        // so alert decisions never depend on material iteration order.
        for (d in acceptedAlerts) {
            suspicion.bumpFloor(playerId, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2)
        }
        // Legitimate farms and shop buyouts burst hard, so a rate breach only nudges heat.
        for (@Suppress("UNUSED_VARIABLE") violation in eval.tmarViolations) {
            suspicion.addHeat(playerId)
        }

        if (eval.legacy) CountingRules.markCurrent(ledgerStorage, playerId)

        val dupeDetected = acceptedAlerts.isNotEmpty()
        if (dupeDetected) {
            val profile = suspects.computeIfAbsent(playerId) { SuspectProfile(playerId, player.name) }
            profile.recordViolation(acceptedAlerts.toList(), eval.tmarViolations)
            onContested(playerId)
            ledgerStorage.appendBuilt(
                player = playerId,
                action = LedgerAction.RECONCILE,
                material = acceptedAlerts.first().material,
                quantity = 0,
                metadata = LedgerMetadata(notes = "Reconciliation: ${acceptedAlerts.size} alert-worthy discrepancies")
            )
        }

        return ReconciliationResult(
            player = playerId,
            timestamp = now,
            discrepancies = eval.discrepancies,
            tmarViolations = eval.tmarViolations,
            foreignItems = eval.foreignAlerts,
            dupeDetected = dupeDetected
        )
    }

    private suspend fun resolveOwnerNames(owners: List<UUID>): Map<UUID, String> =
        suspendCancellableCoroutine { cont ->
            scheduler.runMain(Runnable {
                if (!cont.isActive) return@Runnable
                val resolved = try {
                    owners.associateWith { id ->
                        plugin.server.getPlayer(id)?.name
                            ?: runCatching { plugin.server.getOfflinePlayer(id).name }.getOrNull()
                            ?: id.toString()
                    }
                } catch (_: Throwable) {
                    owners.associateWith { it.toString() }
                }
                if (cont.isActive) cont.resume(resolved)
            })
        }

    private suspend fun hydrateWashedHistory(playerId: UUID, material: Material, now: Long) {
        val entries = try {
            ledgerStorage.getPlayerEntries(playerId, limit = WASH_HISTORY_SCAN_LIMIT)
        } catch (_: Exception) {
            return
        }
        val cutoff = now - WASH_WINDOW_MS
        var priorTotal = 0
        var oldestTs = now
        val alertMarker = "WASHED_SURPLUS_ALERT:${material.name}"
        for (entry in entries) {
            if (entry.timestamp < cutoff) break
            val note = entry.metadata.notes.orEmpty()
            if (entry.action == LedgerAction.LEFT_CREATIVE || note == "VERDICT_CLEARED" || note == alertMarker) {
                break
            }
            if (entry.action == LedgerAction.ADMIN_GIVE &&
                entry.material == material &&
                entry.quantity > 0 &&
                note.startsWith("BASELINE_HEAL:")
            ) {
                priorTotal += entry.quantity
                if (entry.timestamp < oldestTs) oldestTs = entry.timestamp
            }
        }
        if (priorTotal > 0) {
            washedSurplus.putIfAbsent(playerId to material, Washed(priorTotal, oldestTs))
        }
    }

    suspend fun quickCheck(player: Player, material: Material): QuickCheckResult {
        val settled = settledSnapshot(player, System.currentTimeMillis(), signOwn = false)
        return when (settled) {
            is SettledResult.Ready -> {
                val ledgerBalance = settled.balances[material] ?: 0
                val actualCount = settled.snapshot.ownedCounts[material] ?: 0
                QuickCheckResult(
                    material = material,
                    ledgerBalance = ledgerBalance,
                    actualCount = actualCount,
                    valid = actualCount <= ledgerBalance
                )
            }
            SettledResult.Retired, SettledResult.TimedOut ->
                QuickCheckResult(material = material, ledgerBalance = 0, actualCount = 0, valid = true)
        }
    }

    suspend fun checkTmar(player: Player, material: Material, addingAmount: Int): TmarCheckResult {
        val playerId = player.uniqueId
        val limit = lookupMaterialSetting(tmarLimits, material) ?: return TmarCheckResult(allowed = true)

        val currentRate = ledgerStorage.getRecentAcquisitions(playerId, material)
        val projectedRate = currentRate + addingAmount

        return TmarCheckResult(
            allowed = projectedRate <= limit,
            currentRate = currentRate,
            projectedRate = projectedRate,
            limit = limit,
            excess = if (projectedRate > limit) projectedRate - limit else 0
        )
    }

    fun getSuspect(playerId: UUID): SuspectProfile? = suspects[playerId]

    fun getAllSuspects(): List<SuspectProfile> = suspects.values.toList()

    fun clearSuspect(playerId: UUID) {
        suspects.remove(playerId)
    }

    fun reconcileAsync(
        player: Player,
        ignoreCooldown: Boolean = false,
        quiet: Boolean = false,
        callback: ((ReconciliationResult) -> Unit)? = null
    ) {
        scope.launch {
            val result = try {
                reconcile(player, ignoreCooldown, quiet)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warning("[CoC] Check of ${player.name} failed: ${e.message}")
                com.esmpfun.antidupe.util.ErrorReporter.report("reconcile", e)
                ReconciliationResult(
                    player = player.uniqueId,
                    timestamp = System.currentTimeMillis(),
                    skipped = true,
                    reason = "The check failed",
                    reasonKey = "commands.reconcile.skip-failed"
                )
            }
            callback?.invoke(result)
        }
    }

    /** Call on the player's thread as they leave creative, so no check lands before the reset. */
    fun beginLeavingCreative(playerId: UUID): Long {
        val token = leavingTokenSeq.incrementAndGet()
        leavingCreative[playerId] = LeavingCreative(System.currentTimeMillis(), token)
        return token
    }

    fun endLeavingCreative(playerId: UUID, token: Long? = null) {
        if (token == null) {
            leavingCreative.remove(playerId)
        } else {
            leavingCreative.computeIfPresent(playerId) { _, state -> if (state.token == token) null else state }
        }
    }

    internal fun isLeavingCreative(playerId: UUID): Boolean = leavingCreative.containsKey(playerId)

    /**
     * Makes what the player carries after creative mode their record. Items made in creative
     * cannot be told apart from earned ones, so the difference is written down rather than judged.
     */
    suspend fun adoptAfterCreative(player: Player, token: Long? = null) {
        val playerId = player.uniqueId
        try {
            if (token != null && leavingCreative[playerId]?.token != token) return
            var settled = settledSnapshot(player, System.currentTimeMillis(), signOwn = true)
            var tries = 1
            // Giving up would leave creative items looking like a surplus, so keep checks away and wait.
            while (settled is SettledResult.TimedOut && tries++ < LEAVING_CREATIVE_TRIES) {
                val state = leavingCreative[playerId]
                if (token != null && state?.token != token) return
                if (state != null) leavingCreative.replace(playerId, state, LeavingCreative(System.currentTimeMillis(), state.token))
                settled = settledSnapshot(player, System.currentTimeMillis(), signOwn = true)
            }
            val (snapshot, balances) = when (val result = settled) {
                is SettledResult.Ready -> result.snapshot to result.balances
                SettledResult.Retired -> return
                SettledResult.TimedOut -> {
                    logger.warning("[CoC] ${player.name} kept moving items after leaving creative mode, so their record was not reset")
                    return
                }
            }
            if (snapshot.creative) return
            if (token != null && leavingCreative[playerId]?.token != token) return
            val now = System.currentTimeMillis()
            val changes = mutableListOf<String>()
            for (material in trackedMaterials) {
                val recorded = balances[material] ?: 0
                val held = snapshot.ownedCounts[material] ?: 0
                if (held == recorded) continue
                ledgerStorage.appendBuilt(
                    player = playerId,
                    action = LedgerAction.LEFT_CREATIVE,
                    material = material,
                    quantity = held - recorded,
                    metadata = LedgerMetadata(notes = "LEFT_CREATIVE: ledger $recorded -> $held")
                )
                changes += "$material $recorded -> $held"
                val gained = held - recorded
                if (alertOnLeavingCreative && gained >= getAlertThreshold(material)) {
                    val friendly = humanizeEnumName(material.name)
                    // excess stays 0 and no suspicion is added: this is not proof of a dupe.
                    emitAlert(DupeAlert(
                        type = AlertType.BALANCE_DISCREPANCY,
                        player = playerId,
                        playerName = player.name,
                        material = material,
                        details = "Left creative mode carrying $gained more $friendly than their record showed",
                        severity = calculateSeverity(material, gained),
                        timestamp = now,
                        messageKey = "alerts.left-creative",
                        placeholders = mapOf("excess" to "$gained", "material" to friendly)
                    ))
                }
            }
            if (changes.isNotEmpty()) {
                logger.log(healLogLevel, "[CoC] ${player.name} left creative mode, record reset: ${changes.joinToString()}")
            }
        } finally {
            endLeavingCreative(playerId, token)
        }
    }

    /** Highest-confidence signal we produce, so it alerts unconditionally. */
    fun flagEntityDupe(player: Player, material: Material, amount: Int, previous: PreviousPickup) {
        val now = System.currentTimeMillis()
        activeReconciliations[player.uniqueId] = now
        val seconds = ((now - previous.pickedUpAt) / 1000).coerceAtLeast(0L)
        val friendly = humanizeEnumName(material.name)
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "Picked up an exact copy of $amount $friendly already picked up ${seconds}s earlier",
            severity = Severity.CRITICAL,
            timestamp = now,
            excess = amount,
            messageKey = "alerts.entity-dupe",
            placeholders = mapOf("seconds" to "$seconds"),
            originTimestamp = previous.pickedUpAt
        )) { holdAgainst(player, material, amount, SuspicionManager.DETERMINISTIC_FLOOR_BUMP, now) }
    }

    /**
     * A hopper or mob took a ground item that had been taken before. Nobody is standing there to
     * blame, so this is an alert only: no suspicion is added and nothing is removed.
     */
    internal fun flagMachineCopy(
        material: Material, amount: Int, first: GroundItemCopies.Taken, ownerName: String?, firstTaker: String?, where: String
    ) {
        if (!machineCopyThrottle.allow("$where|$material")) return
        val now = System.currentTimeMillis()
        val seconds = ((now - first.at) / 1000).coerceAtLeast(0L)
        val friendly = humanizeEnumName(material.name)
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = UUID(0L, 0L),
            playerName = "world",
            material = material,
            details = "A hopper or mob at $where took an exact copy of $amount $friendly belonging to ${ownerName ?: "?"}," +
                " already picked up ${seconds}s earlier by ${firstTaker ?: "a hopper or mob"}",
            severity = Severity.HIGH,
            timestamp = now,
            excess = amount,
            messageKey = "alerts.entity-dupe-world",
            placeholders = mapOf(
                "seconds" to "$seconds", "excess" to "$amount", "material" to friendly,
                "owner" to (ownerName ?: "?"), "where" to where
            ),
            originTimestamp = first.at
        ))
    }

    /**
     * Pickup beyond what nearby sources could have produced. Gated rather than unconditional:
     * re-picking up your own dropped item next to a mob death looks the same.
     */
    fun flagDropExcess(player: Player, material: Material, excess: Int, source: String) {
        val now = System.currentTimeMillis()
        suspicion.addHeat(player.uniqueId, SuspicionManager.HEAT_PER_SIGNAL * 3, now)
        val threshold = suspicion.effectiveThreshold(player.uniqueId, getAlertThreshold(material))
        if (excess < threshold) return

        activeReconciliations[player.uniqueId] = now
        val friendly = humanizeEnumName(material.name)
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "Picked up $excess extra $friendly beyond what nearby sources produced ($source)",
            severity = if (excess >= 4) Severity.CRITICAL else Severity.HIGH,
            timestamp = now,
            excess = excess,
            messageKey = "alerts.drop-excess",
            placeholders = mapOf(
                "excess" to "$excess", "material" to friendly, "source" to source
            )
        )) { holdAgainst(player, material, excess, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2, now) }
    }

    private suspend fun checkWashedSurplus(
        player: Player,
        material: Material,
        writtenOff: Int,
        now: Long,
        legacy: Boolean,
        baseSuspicion: Double
    ) {
        val key = player.uniqueId to material
        var seenAmount = 0
        recentSurplus.computeIfPresent(key) { _, memory ->
            if (now - memory.seenAt > WASH_WINDOW_MS) {
                null
            } else {
                seenAmount = memory.amount
                val remaining = memory.amount - minOf(writtenOff, memory.amount)
                if (remaining <= 0) null else memory.copy(amount = remaining)
            }
        }
        val washedNow = BaselineHeals.washedAmount(writtenOff, seenAmount, legacy)
        if (washedNow <= 0) return

        if (!legacy) {
            suspicion.addHeat(player.uniqueId, SuspicionManager.HEAT_PER_SIGNAL, now)
        }

        var alertedTotal = 0
        val threshold = suspicion.effectiveThresholdFor(baseSuspicion, getAlertThreshold(material))
        washedSurplus.compute(key) { _, w ->
            val current = if (w == null || now - w.since > WASH_WINDOW_MS) Washed(washedNow, now)
            else w.copy(amount = w.amount + washedNow)
            logger.fine("[CoC] ${player.name}/$material: $washedNow unexplained surplus written off by a heal (${current.amount} within a day)")
            if (current.amount >= threshold) {
                alertedTotal = current.amount
                null
            } else {
                current
            }
        }
        if (alertedTotal <= 0) return

        ledgerStorage.appendBuilt(
            player = player.uniqueId,
            action = LedgerAction.RECONCILE,
            material = material,
            quantity = 0,
            metadata = LedgerMetadata(notes = "WASHED_SURPLUS_ALERT:${material.name}")
        )
        val friendly = humanizeEnumName(material.name)
        // excess stays 0: the items were already stored away and adopted, so there is nothing
        // in the inventory that removal could safely take.
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "$alertedTotal $friendly had no recorded source and were stored away before reconciliation",
            severity = calculateSeverity(material, alertedTotal),
            timestamp = now,
            messageKey = "alerts.washed-surplus",
            placeholders = mapOf("excess" to "$alertedTotal", "material" to friendly)
        )) { holdAgainst(player, material, alertedTotal, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2, now) }
    }

    private fun holdAgainst(player: Player, material: Material, amount: Int, floorBump: Double, now: Long) {
        suspicion.bumpFloor(player.uniqueId, floorBump, now)
        val profile = suspects.computeIfAbsent(player.uniqueId) { SuspectProfile(player.uniqueId, player.name) }
        profile.recordViolation(listOf(Discrepancy(material, 0, amount, amount)), emptyList())
        onContested(player.uniqueId)
    }

    /**
     * More of [owner]'s tagged items came back out of containers, frames or the ground than ever
     * went in, so copies were made outside anyone's inventory. Alert only: the taker may be
     * innocent, so no suspicion is added and nothing is removed.
     */
    fun flagWorldStockDeficit(
        actor: UUID, actorName: String, ownerName: String, material: Material, deficit: Int, where: String?
    ) {
        val friendly = humanizeEnumName(material.name)
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = actor,
            playerName = actorName,
            material = material,
            details = "$deficit $friendly belonging to $ownerName came out of storage beyond what was put in" +
                (where?.let { " (last taken at $it)" } ?: ""),
            severity = calculateSeverity(material, deficit),
            timestamp = System.currentTimeMillis(),
            messageKey = "alerts.world-stock",
            placeholders = mapOf(
                "excess" to "$deficit", "material" to friendly,
                "owner" to ownerName, "where" to (where ?: "?")
            )
        ))
    }

    /** Non-mutating check so callers can skip offline-name lookups while rate-limited. */
    fun canAlertForged(actor: UUID, material: Material, now: Long = System.currentTimeMillis()): Boolean {
        val last = forgedAlertAt[actor to material] ?: return true
        return now - last >= FORGED_ALERT_EVERY_MS
    }

    /**
     * Items with a mark that does not verify were made outside normal play: creative mode, an item
     * editor, a command. They already count as unmarked, so this only tells staff. The holder may
     * have been handed them, so no suspicion is added.
     */
    fun flagForgedMarks(actor: UUID, actorName: String, forged: List<ForgedMark>, ownerNames: Map<UUID, String>) {
        if (forged.isEmpty()) return
        ownershipManager.forgedReported.addAndGet(forged.size.toLong())
        val now = System.currentTimeMillis()
        for ((material, stacksForMat) in forged.groupBy { it.material }) {
            val alertKey = actor to material
            var allowed = false
            forgedAlertAt.compute(alertKey) { _, last ->
                if (last != null && now - last < FORGED_ALERT_EVERY_MS) {
                    last
                } else {
                    allowed = true
                    now
                }
            }
            if (!allowed) continue
            val byOwner = stacksForMat.groupBy { it.claimedOwner }
            val primary = byOwner.maxByOrNull { (_, list) -> list.sumOf { it.amount } } ?: continue
            val amount = primary.value.sumOf { it.amount }
            val owner = ownerNames[primary.key] ?: primary.key.toString()
            val extraStacks = stacksForMat.size - 1
            val friendly = humanizeEnumName(material.name)
            val placeholders = mutableMapOf(
                "amount" to "$amount",
                "material" to friendly,
                "owner" to owner
            )
            if (extraStacks > 0) placeholders["extra_stacks"] = "$extraStacks"
            emitAlert(DupeAlert(
                type = AlertType.FORGED_MARK,
                player = actor,
                playerName = actorName,
                material = material,
                details = "$amount $friendly with a fake owner mark claiming to belong to $owner" +
                    if (extraStacks > 0) " (and $extraStacks more stack(s) with fake marks)" else "",
                severity = Severity.HIGH,
                timestamp = now,
                messageKey = "alerts.forged-mark",
                placeholders = placeholders
            ))
        }
        if (forgedAlertAt.size > 1000) {
            forgedAlertAt.entries.removeIf { now - it.value >= FORGED_ALERT_EVERY_MS }
        }
    }

    fun flagWitnessPattern(player: UUID) = suspicion.addHeat(player)

    fun confirmSuspect(player: UUID, confirmedBy: String? = null, reason: String? = null) {
        suspicion.confirm(player, confirmedBy = confirmedBy, reason = reason)
        onContested(player)
    }

    fun suspicionRecord(player: UUID): SuspicionRecord? = suspicion.recordOf(player)
    fun allSuspicionRecords(): List<SuspicionRecord> = suspicion.allRecords()

    fun clearVerdict(player: UUID) {
        suspicion.clear(player)
        suspects.remove(player)
        recentSurplus.keys.removeIf { it.first == player }
        washedSurplus.keys.removeIf { it.first == player }
        onClearVerdict(player)
        scope.launch {
            runCatching {
                ledgerStorage.appendBuilt(
                    player = player,
                    action = LedgerAction.RECONCILE,
                    material = Material.AIR,
                    quantity = 0,
                    metadata = LedgerMetadata(notes = "VERDICT_CLEARED")
                )
            }
        }
    }

    fun suspicionOf(player: UUID): Double = suspicion.suspicion(player)
    fun decaySuspicion() = suspicion.decay()

    fun alertThresholdFor(material: Material): Int = getAlertThreshold(material)

    private fun <T> lookupMaterialSetting(map: Map<Material, T>, material: Material): T? =
        map[material] ?: if (material != Material.SHULKER_BOX && material.name.endsWith("_SHULKER_BOX")) {
            map[Material.SHULKER_BOX]
        } else null

    private fun getAlertThreshold(material: Material): Int =
        lookupMaterialSetting(alertThresholds, material) ?: defaultAlertThreshold

    private fun calculateSeverity(material: Material, excess: Int): Severity {
        val threshold = getAlertThreshold(material).coerceAtLeast(1)
        val ratio = excess.toDouble() / threshold
        return when {
            ratio >= 4.0 -> Severity.CRITICAL
            ratio >= 2.0 -> Severity.HIGH
            ratio >= 1.0 -> Severity.MEDIUM
            else -> Severity.LOW
        }
    }

    fun pruneMaintenance() {
        val now = System.currentTimeMillis()
        val cutoff = now - 3_600_000L
        activeReconciliations.entries.removeIf { it.value < cutoff }
        writers.entries.removeIf { !it.value.isLocked && !activeReconciliations.containsKey(it.key) }
        recentSurplus.entries.removeIf { now - it.value.seenAt > WASH_WINDOW_MS }
        washedSurplus.entries.removeIf { now - it.value.since > WASH_WINDOW_MS }
        forgedAlertAt.entries.removeIf { now - it.value >= FORGED_ALERT_EVERY_MS }
        consecutiveSettleTimeouts.entries.removeIf { !activeReconciliations.containsKey(it.key) }
        leavingCreative.entries.removeIf { now - it.value.since > LEAVING_CREATIVE_STALE_MS }
        if (suspects.size > MAX_SUSPECTS) {
            val overflow = suspects.size - MAX_SUSPECTS
            suspects.entries
                .sortedBy { it.value.lastViolation }
                .take(overflow)
                .forEach { suspects.remove(it.key, it.value) }
        }
        settle.prune()
    }
}

data class ReconciliationResult(
    val player: UUID,
    val timestamp: Long,
    val discrepancies: List<Discrepancy> = emptyList(),
    val tmarViolations: List<TmarViolation> = emptyList(),
    val foreignItems: List<ForeignItemAlert> = emptyList(),
    val dupeDetected: Boolean = false,
    val skipped: Boolean = false,
    val reason: String? = null,
    val reasonKey: String? = null
)

data class Discrepancy(
    val material: Material,
    val expected: Int,
    val actual: Int,
    val excess: Int
)

data class TmarViolation(
    val material: Material,
    val acquired: Int,
    val limit: Int,
    val windowMinutes: Int
)

data class ForeignItemAlert(
    val material: Material,
    val amount: Int,
    val originalOwner: UUID,
    val slot: Int
)

data class QuickCheckResult(
    val material: Material,
    val ledgerBalance: Int,
    val actualCount: Int,
    val valid: Boolean
)

data class TmarCheckResult(
    val allowed: Boolean,
    val currentRate: Int = 0,
    val projectedRate: Int = 0,
    val limit: Int = 0,
    val excess: Int = 0
)

data class DupeAlert(
    val type: AlertType,
    val player: UUID,
    val playerName: String,
    val material: Material,
    val details: String,
    val severity: Severity,
    val timestamp: Long,
    // Enforcement removes at most this many items; 0 means no countable surplus and is
    // never acted on automatically.
    val excess: Int = 0,
    // The display layer formats messageKey plus placeholders through messages.yml, while
    // `details` stays English so console logs remain searchable.
    val messageKey: String = "",
    val placeholders: Map<String, String> = emptyMap(),
    val afterUncleanShutdown: Boolean = false,
    // When known (for example an earlier entity pickup), lets crash-window gating skip
    // alerts whose original event happened after the server restarted.
    val originTimestamp: Long? = null
)

enum class AlertType {
    BALANCE_DISCREPANCY,
    TMAR_EXCEEDED,
    FOREIGN_ITEM,
    ORPHAN_ITEM,
    CHAIN_INTEGRITY,
    HIDDEN_MENU,
    REVERTED_PLACEMENT,
    FORGED_MARK,
    DISCONNECT_ACTION
}

enum class Severity {
    LOW, MEDIUM, HIGH, CRITICAL
}

class SuspectProfile(
    val playerId: UUID,
    val playerName: String
) {
    val firstViolation: Long = System.currentTimeMillis()
    @Volatile var lastViolation: Long = firstViolation
        private set
    @Volatile var violationCount: Int = 0
        private set

    private val lock = Any()
    private val violations = ArrayDeque<ViolationRecord>()

    fun recordViolation(discrepancies: List<Discrepancy>, tmarViolations: List<TmarViolation>) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            lastViolation = now
            violationCount++
            violations.addLast(
                ViolationRecord(
                    timestamp = now,
                    discrepancies = discrepancies.toList(),
                    tmarViolations = tmarViolations.toList()
                )
            )
            while (violations.size > 100) {
                violations.removeFirst()
            }
        }
    }

    fun getRecentViolations(count: Int = 10): List<ViolationRecord> {
        if (count <= 0) return emptyList()
        return synchronized(lock) {
            val list = violations.toList()
            list.takeLast(count)
        }
    }

    fun getTotalExcess(): Map<Material, Int> {
        return synchronized(lock) {
            val totals = mutableMapOf<Material, Int>()
            for (violation in violations) {
                for (d in violation.discrepancies) {
                    totals[d.material] = (totals[d.material] ?: 0) + d.excess
                }
            }
            totals
        }
    }
}

data class ViolationRecord(
    val timestamp: Long,
    val discrepancies: List<Discrepancy>,
    val tmarViolations: List<TmarViolation>
)
