package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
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
    private val tmarLimits: Map<Material, Int>,
    private val logger: Logger,
    private val scope: CoroutineScope,
    private val scheduler: PlatformScheduler,
    private val suspicion: SuspicionManager,
    private val reconciliationCooldown: Long = 5000L,
    private val alertThresholds: Map<Material, Int> = emptyMap(),
    private val defaultAlertThreshold: Int = 5,
    private val settle: SettleTracker = SettleTracker()
) {
    private val activeReconciliations = ConcurrentHashMap<UUID, Long>()
    private val suspects = ConcurrentHashMap<UUID, SuspectProfile>()
    private val alertListeners = CopyOnWriteArrayList<(DupeAlert) -> Unit>()

    @Volatile var healLogLevel: Level = Level.FINE

    /** With leaving_creative_mode: ALERT, leaving creative with more than the record showed alerts. */
    @Volatile var alertOnLeavingCreative: Boolean = false

    private class LeavingCreative(val since: Long, val token: Long)

    /** Players between leaving creative mode and their record being reset, with when they left and a generation token. */
    private val leavingCreative = ConcurrentHashMap<UUID, LeavingCreative>()
    private val leavingTokenSeq = AtomicLong(0L)

    private class SurplusMemory(@Volatile var amount: Int, @Volatile var seenAt: Long)
    private class Washed(@Volatile var amount: Int, @Volatile var since: Long)

    /** The largest unexplained surplus seen per player and material within [WASH_WINDOW_MS]. */
    private val recentSurplus = ConcurrentHashMap<Pair<UUID, Material>, SurplusMemory>()

    /** Surplus written off by a negative-ledger heal that followed it, summed within the window. */
    private val washedSurplus = ConcurrentHashMap<Pair<UUID, Material>, Washed>()

    private companion object {
        const val WASH_WINDOW_MS = 86_400_000L
        const val SETTLE_WAIT_MS = 10_000L
        const val SETTLE_POLL_MS = 50L
        const val LEAVING_CREATIVE_STALE_MS = 30_000L
        const val FORGED_ALERT_EVERY_MS = 10 * 60_000L
    }

    fun addAlertListener(listener: (DupeAlert) -> Unit) {
        alertListeners.add(listener)
    }

    private fun emitAlert(alert: DupeAlert) {
        alertListeners.forEach { it(alert) }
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

    /**
     * Must run on the player's own thread: Bukkit inventories and the BlockStateMeta
     * deserialization the deep scan performs are unsafe off-thread, and on Folia touching
     * them from Dispatchers.IO is a cross-region violation. Everything after this snapshot
     * works on the immutable copy, so storage I/O and threshold math stay off-thread.
     */
    private suspend fun snapshotInventory(player: Player): InventorySnapshot =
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
                        val deep = ownershipManager.snapshotPlayerDeep(player, trackedMaterials, signOwn = true)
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

    suspend fun snapshotOwned(player: Player): Map<Material, Int> =
        snapshotInventory(player).ownedCounts

    /**
     * Items that just moved are in the inventory before their ledger entry is written, and a
     * movement after the count changes the ledger before it is read. Either way the two disagree,
     * so a count and its balances only stand if nothing was settling and nothing moved between
     * them. Null when the player never stopped moving items for [SETTLE_WAIT_MS] or left.
     */
    private suspend fun settledSnapshot(player: Player, started: Long): Pair<InventorySnapshot, Map<Material, Int>>? {
        val playerId = player.uniqueId
        while (true) {
            if (!settle.isSettling(playerId)) {
                val candidate = try {
                    snapshotInventory(player)
                } catch (_: PlayerRetiredException) {
                    return null
                }
                if (!candidate.settling) {
                    val balances = trackedMaterials.associateWith { ledgerStorage.getBalance(playerId, it) }
                    if (!settle.isSettling(playerId) && settle.version(playerId) == candidate.settleVersion) {
                        return candidate to balances
                    }
                }
            }
            if (System.currentTimeMillis() - started >= SETTLE_WAIT_MS) return null
            delay(SETTLE_POLL_MS)
        }
    }

    /**
     * [ignoreCooldown] is for admin commands, which must always see a fresh count. A [quiet] run
     * only counts: it writes nothing, alerts nobody and leaves suspicion alone.
     */
    suspend fun reconcile(player: Player, ignoreCooldown: Boolean = false, quiet: Boolean = false): ReconciliationResult {
        if (quiet) return reconcileNow(player, ignoreCooldown, quiet = true)
        // One writing run per player at a time: two runs reading the same balance would each
        // heal it or each act on the same surplus.
        return writers.computeIfAbsent(player.uniqueId) { Mutex() }.withLock {
            reconcileNow(player, ignoreCooldown, quiet = false)
        }
    }

    private val writers = ConcurrentHashMap<UUID, Mutex>()

    private suspend fun reconcileNow(player: Player, ignoreCooldown: Boolean, quiet: Boolean): ReconciliationResult {
        val playerId = player.uniqueId
        val started = System.currentTimeMillis()

        leavingCreative[playerId]?.let { state ->
            if (started - state.since < LEAVING_CREATIVE_STALE_MS) return ReconciliationResult(
                player = playerId,
                timestamp = started,
                skipped = true,
                reason = "Player is leaving creative mode",
                reasonKey = "commands.reconcile.skip-leaving-creative"
            )
            leavingCreative.remove(playerId, state)
        }

        // One atomic check-and-claim, so two checks landing together cannot both act on one surplus.
        var onCooldown = false
        if (!quiet) activeReconciliations.compute(playerId) { _, last ->
            if (!ignoreCooldown && last != null && started - last < reconciliationCooldown) {
                onCooldown = true
                last
            } else started
        }
        if (onCooldown) {
            return ReconciliationResult(
                player = playerId,
                timestamp = started,
                skipped = true,
                reason = "Cooldown active",
                reasonKey = "commands.reconcile.skip-cooldown"
            )
        }

        val (snapshot, balances) = settledSnapshot(player, started)
            ?: return ReconciliationResult(
                player = playerId,
                timestamp = System.currentTimeMillis(),
                skipped = true,
                reason = "Player is still moving items",
                reasonKey = "commands.reconcile.skip-moving-items"
            )
        if (snapshot.forged.isNotEmpty() && !quiet) {
            val names = snapshot.forged.map { it.claimedOwner }.distinct()
                .associateWith { plugin.server.getOfflinePlayer(it).name ?: it.toString() }
            flagForgedMarks(playerId, player.name, snapshot.forged, names)
        }
        // Anything can be made in creative, so what they carry is only judged after they leave it.
        if (snapshot.creative) return ReconciliationResult(
            player = playerId,
            timestamp = System.currentTimeMillis(),
            skipped = true,
            reason = "Player is in creative mode",
            reasonKey = "commands.reconcile.skip-creative"
        )
        val now = System.currentTimeMillis()
        val legacy = CountingRules.isLegacy(ledgerStorage, playerId)

        val discrepancies = mutableListOf<Discrepancy>()
        val tmarViolations = mutableListOf<TmarViolation>()

        for (material in trackedMaterials) {
            val ledgerBalance = balances[material] ?: 0
            val actualCount = snapshot.ownedCounts[material] ?: 0

            val key = playerId to material

            var expected = ledgerBalance
            val heal = BaselineHeals.plan(ledgerBalance, actualCount, legacy)
            if (heal != null) {
                expected = heal.checkAgainst
                if (!quiet) {
                    ledgerStorage.appendBuilt(
                        player = playerId,
                        action = LedgerAction.ADMIN_GIVE,
                        material = material,
                        quantity = heal.correction,
                        metadata = LedgerMetadata(notes = "BASELINE_HEAL: ledger $ledgerBalance -> ${ledgerBalance + heal.correction}")
                    )
                    logger.log(healLogLevel, "[CoC] Re-baselined ${player.name}/$material: ledger was $ledgerBalance, now ${ledgerBalance + heal.correction} (incomplete-acquisition gap)")
                    checkWashedSurplus(player, material, -ledgerBalance, now, legacy)
                }
            }

            if (actualCount > expected) {
                val excess = actualCount - expected
                discrepancies.add(Discrepancy(material, expected, actualCount, excess))
                if (quiet) continue
                recentSurplus.compute(key) { _, memory ->
                    if (memory == null || now - memory.seenAt > WASH_WINDOW_MS) SurplusMemory(excess, now)
                    else memory.also { it.amount = maxOf(it.amount, excess); it.seenAt = now }
                }

                val threshold = suspicion.effectiveThreshold(playerId, getAlertThreshold(material))
                if (excess >= threshold) {
                    suspicion.bumpFloor(playerId, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2)
                    emitAlert(DupeAlert(
                        type = AlertType.BALANCE_DISCREPANCY,
                        player = playerId,
                        playerName = player.name,
                        material = material,
                        details = "Has $actualCount but ledger shows $expected (excess: $excess)",
                        severity = calculateSeverity(material, excess),
                        timestamp = now,
                        excess = excess,
                        messageKey = "alerts.balance-discrepancy",
                        placeholders = mapOf(
                            "actual" to "$actualCount", "expected" to "$expected", "excess" to "$excess"
                        )
                    ))
                }
            }
            if (quiet) continue

            // Legitimate farms and shop buyouts burst hard, so a rate breach only nudges heat.
            // It deliberately never fires an alert of its own.
            val tmarLimit = tmarLimits[material]
            if (tmarLimit != null) {
                val recentAcquisitions = ledgerStorage.getRecentAcquisitions(playerId, material)
                if (recentAcquisitions > tmarLimit) {
                    tmarViolations.add(TmarViolation(material, recentAcquisitions, tmarLimit, LedgerStorage.TMAR_WINDOW_MINUTES))
                    suspicion.addHeat(playerId)
                }
            }
        }
        if (legacy && !quiet) CountingRules.markCurrent(ledgerStorage, playerId)

        val foreignAlerts = snapshot.foreignItems.map { foreign ->
            ForeignItemAlert(
                material = foreign.material,
                amount = foreign.amount,
                originalOwner = foreign.originalOwner,
                slot = foreign.slot
            )
        }

        val alertWorthy = discrepancies.filter {
            it.excess >= suspicion.effectiveThreshold(playerId, getAlertThreshold(it.material))
        }
        val dupeDetected = alertWorthy.isNotEmpty()

        if (dupeDetected && !quiet) {
            val profile = suspects.computeIfAbsent(playerId) { SuspectProfile(playerId, player.name) }
            profile.recordViolation(alertWorthy, tmarViolations)
            ledgerStorage.appendBuilt(
                player = playerId,
                action = LedgerAction.RECONCILE,
                material = alertWorthy.first().material,
                quantity = 0,
                metadata = LedgerMetadata(notes = "Reconciliation: ${alertWorthy.size} alert-worthy discrepancies")
            )
        }

        return ReconciliationResult(
            player = playerId,
            timestamp = now,
            discrepancies = discrepancies,
            tmarViolations = tmarViolations,
            foreignItems = foreignAlerts,
            dupeDetected = dupeDetected
        )
    }

    suspend fun quickCheck(player: Player, material: Material): QuickCheckResult {
        val playerId = player.uniqueId
        val ledgerBalance = ledgerStorage.getBalance(playerId, material)
        val actualCount = snapshotInventory(player).ownedCounts[material] ?: 0

        return QuickCheckResult(
            material = material,
            ledgerBalance = ledgerBalance,
            actualCount = actualCount,
            valid = actualCount <= ledgerBalance
        )
    }

    suspend fun checkTmar(player: Player, material: Material, addingAmount: Int): TmarCheckResult {
        val playerId = player.uniqueId
        val limit = tmarLimits[material] ?: return TmarCheckResult(allowed = true)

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
            } catch (e: kotlinx.coroutines.CancellationException) {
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
            val (snapshot, balances) = settledSnapshot(player, System.currentTimeMillis()) ?: run {
                logger.warning("[CoC] ${player.name} kept moving items after leaving creative mode, so their record was not reset")
                return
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
                    // excess stays 0 and no suspicion is added: this is not proof of a dupe.
                    emitAlert(DupeAlert(
                        type = AlertType.BALANCE_DISCREPANCY,
                        player = playerId,
                        playerName = player.name,
                        material = material,
                        details = "Left creative mode carrying $gained more ${material.name} than their record showed",
                        severity = calculateSeverity(material, gained),
                        timestamp = now,
                        messageKey = "alerts.left-creative",
                        placeholders = mapOf("excess" to "$gained", "material" to material.name)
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
        suspicion.bumpFloor(player.uniqueId)
        val profile = suspects.computeIfAbsent(player.uniqueId) { SuspectProfile(player.uniqueId, player.name) }
        profile.recordViolation(
            listOf(Discrepancy(material, 0, amount, amount)), emptyList()
        )
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "Chunk-load / drop-race dupe: entity-UUID re-used ${(now - previous.pickedUpAt) / 1000}s after original pickup",
            severity = Severity.CRITICAL,
            timestamp = now,
            excess = amount,
            messageKey = "alerts.entity-dupe",
            placeholders = mapOf("seconds" to "${(now - previous.pickedUpAt) / 1000}")
        ))
    }

    /**
     * Pickup beyond what nearby sources could have produced. Gated rather than unconditional:
     * re-picking up your own dropped item next to a mob death looks the same.
     */
    fun flagDropExcess(player: Player, material: Material, excess: Int, source: String) {
        val now = System.currentTimeMillis()
        suspicion.addHeat(player.uniqueId, SuspicionManager.HEAT_PER_SIGNAL * 3)
        val threshold = suspicion.effectiveThreshold(player.uniqueId, getAlertThreshold(material))
        if (excess < threshold) return

        activeReconciliations[player.uniqueId] = now
        suspicion.bumpFloor(player.uniqueId, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2)
        val profile = suspects.computeIfAbsent(player.uniqueId) { SuspectProfile(player.uniqueId, player.name) }
        profile.recordViolation(listOf(Discrepancy(material, 0, excess, excess)), emptyList())
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "$excess ${material.name} picked up beyond nearby source output ($source)",
            severity = if (excess >= 4) Severity.CRITICAL else Severity.HIGH,
            timestamp = now,
            excess = excess,
            messageKey = "alerts.drop-excess",
            placeholders = mapOf(
                "excess" to "$excess", "material" to material.name, "source" to source
            )
        ))
    }

    private fun checkWashedSurplus(player: Player, material: Material, writtenOff: Int, now: Long, legacy: Boolean) {
        val key = player.uniqueId to material
        val memory = recentSurplus[key]?.let {
            if (now - it.seenAt > WASH_WINDOW_MS) {
                recentSurplus.remove(key)
                null
            } else it
        }
        val washedNow = BaselineHeals.washedAmount(writtenOff, memory?.amount ?: 0, legacy)
        if (washedNow <= 0) return
        if (memory != null) {
            memory.amount -= minOf(writtenOff, memory.amount)
            if (memory.amount <= 0) recentSurplus.remove(key)
        }

        val total = washedSurplus.compute(key) { _, w ->
            if (w == null || now - w.since > WASH_WINDOW_MS) Washed(washedNow, now)
            else w.also { it.amount += washedNow }
        }!!.amount
        logger.fine("[CoC] ${player.name}/$material: $washedNow unexplained surplus written off by a heal ($total within a day)")

        if (total < suspicion.effectiveThreshold(player.uniqueId, getAlertThreshold(material))) return
        washedSurplus.remove(key)
        suspicion.bumpFloor(player.uniqueId, SuspicionManager.DETERMINISTIC_FLOOR_BUMP / 2)
        val profile = suspects.computeIfAbsent(player.uniqueId) { SuspectProfile(player.uniqueId, player.name) }
        profile.recordViolation(listOf(Discrepancy(material, 0, total, total)), emptyList())
        // excess stays 0: the items were already stored away and adopted, so there is nothing
        // in the inventory that removal could safely take.
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = player.uniqueId,
            playerName = player.name,
            material = material,
            details = "$total ${material.name} carried without explanation, then stored away and written off",
            severity = calculateSeverity(material, total),
            timestamp = now,
            messageKey = "alerts.washed-surplus",
            placeholders = mapOf("excess" to "$total", "material" to material.name)
        ))
    }

    /**
     * More of [owner]'s tagged items came back out of containers, frames or the ground than ever
     * went in, so copies were made outside anyone's inventory. Alert only: the taker may be
     * innocent, so no suspicion is added and nothing is removed.
     */
    fun flagWorldStockDeficit(
        actor: UUID, actorName: String, ownerName: String, material: Material, deficit: Int, where: String?
    ) {
        emitAlert(DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = actor,
            playerName = actorName,
            material = material,
            details = "$deficit ${material.name} belonging to $ownerName came out of storage beyond what was ever put in" +
                (where?.let { " (last taken at $it)" } ?: ""),
            severity = calculateSeverity(material, deficit),
            timestamp = System.currentTimeMillis(),
            messageKey = "alerts.world-stock",
            placeholders = mapOf(
                "excess" to "$deficit", "material" to material.name,
                "owner" to ownerName, "where" to (where ?: "?")
            )
        ))
    }

    private val forgedAlertAt = ConcurrentHashMap<UUID, Long>()

    /**
     * Items with a mark that does not verify were made outside normal play: creative mode, an item
     * editor, a command. They already count as unmarked, so this only tells staff. The holder may
     * have been handed them, so no suspicion is added.
     */
    fun flagForgedMarks(actor: UUID, actorName: String, forged: List<ForgedMark>, ownerNames: Map<UUID, String>) {
        if (forged.isEmpty()) return
        val now = System.currentTimeMillis()
        val last = forgedAlertAt[actor]
        if (last != null && now - last < FORGED_ALERT_EVERY_MS) return
        forgedAlertAt[actor] = now
        ownershipManager.forgedReported.addAndGet(forged.size.toLong())
        if (forgedAlertAt.size > 1000) forgedAlertAt.entries.removeIf { now - it.value > FORGED_ALERT_EVERY_MS }
        val first = forged.first()
        val amount = forged.filter { it.material == first.material }.sumOf { it.amount }
        val owner = ownerNames[first.claimedOwner] ?: first.claimedOwner.toString()
        emitAlert(DupeAlert(
            type = AlertType.FORGED_MARK,
            player = actor,
            playerName = actorName,
            material = first.material,
            details = "$amount ${first.material.name} with a fake owner mark claiming to belong to $owner" +
                if (forged.size > 1) " (and ${forged.size - 1} more stack(s) with fake marks)" else "",
            severity = Severity.HIGH,
            timestamp = now,
            messageKey = "alerts.forged-mark",
            placeholders = mapOf("amount" to "$amount", "material" to first.material.name, "owner" to owner)
        ))
    }

    fun flagWitnessPattern(player: UUID) = suspicion.addHeat(player)

    fun confirmSuspect(player: UUID) = suspicion.confirm(player)

    fun clearVerdict(player: UUID) {
        suspicion.clear(player)
        suspects.remove(player)
        recentSurplus.keys.removeIf { it.first == player }
        washedSurplus.keys.removeIf { it.first == player }
    }

    fun suspicionOf(player: UUID): Double = suspicion.suspicion(player)
    fun decaySuspicion() = suspicion.decay()

    fun alertThresholdFor(material: Material): Int = getAlertThreshold(material)

    private fun getAlertThreshold(material: Material): Int =
        alertThresholds[material] ?: defaultAlertThreshold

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
        leavingCreative.entries.removeIf { now - it.value.since > LEAVING_CREATIVE_STALE_MS }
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
    val afterUncleanShutdown: Boolean = false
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
    var lastViolation: Long = firstViolation
        private set
    var violationCount: Int = 0
        private set

    private val violations = mutableListOf<ViolationRecord>()

    fun recordViolation(discrepancies: List<Discrepancy>, tmarViolations: List<TmarViolation>) {
        val now = System.currentTimeMillis()
        lastViolation = now
        violationCount++

        violations.add(ViolationRecord(
            timestamp = now,
            discrepancies = discrepancies.toList(),
            tmarViolations = tmarViolations.toList()
        ))

        if (violations.size > 100) {
            violations.removeAt(0)
        }
    }

    fun getRecentViolations(count: Int = 10): List<ViolationRecord> {
        return violations.takeLast(count)
    }

    fun getTotalExcess(): Map<Material, Int> {
        val totals = mutableMapOf<Material, Int>()
        for (violation in violations) {
            for (d in violation.discrepancies) {
                totals[d.material] = (totals[d.material] ?: 0) + d.excess
            }
        }
        return totals
    }
}

data class ViolationRecord(
    val timestamp: Long,
    val discrepancies: List<Discrepancy>,
    val tmarViolations: List<TmarViolation>
)
