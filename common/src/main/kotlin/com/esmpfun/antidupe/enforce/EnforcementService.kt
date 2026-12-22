package com.esmpfun.antidupe.enforce

import com.esmpfun.antidupe.KeyedThrottle
import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.isSafeCommandName
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.InventoryFlowHelper
import com.esmpfun.antidupe.ledger.OwnershipManager
import com.esmpfun.antidupe.ledger.PendingEnforcement
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import kotlin.coroutines.resume

/**
 * Takes a confirmed surplus back out of the player's inventory: plain main storage stacks first,
 * then hotbar, cursor, personal input slots, armor/offhand, and finally filled containers and
 * nested items inside shulker boxes and bundles.
 */
class EnforcementService(
    @Volatile var settings: Settings,
    private val ownershipManager: OwnershipManager,
    private val scheduler: PlatformScheduler,
    private val scope: CoroutineScope,
    private val logger: Logger,
    /** Where a copy of every removal is written before anything else happens; null keeps none. */
    private val backupDir: java.io.File? = null,
    private val playerLookup: (UUID) -> Player? = { Bukkit.getPlayer(it) },
    /** How many of the wanted items listeners of the removal event let us take. */
    private val removalAmountResolver: (Player, Material, Int, Severity) -> Int =
        com.esmpfun.antidupe.integration.ApiEvents::resolveRemovalAmount,
    private val commandDispatcher: (String) -> Unit = { cmd ->
        Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd)
    },
    private val clock: () -> Long = System::currentTimeMillis
) {

    enum class EscalationAction { ALERT, QUARANTINE, QUARANTINE_AND_COMMAND }

    data class EscalationConfig(
        val enabled: Boolean = false,
        val medium: EscalationAction = EscalationAction.ALERT,
        val high: EscalationAction = EscalationAction.QUARANTINE,
        val critical: EscalationAction = EscalationAction.QUARANTINE,
        val command: String = "",
        val commandCooldownSeconds: Long = 300L
    )

    /** [maxItemsPerAction] 0 means no cap; empty [allowedSignals] permits every countable alert signal. */
    data class Settings(
        val shadowMode: Boolean = true,
        val autoDelete: Boolean = false,
        val minSeverity: Severity = Severity.HIGH,
        val maxItemsPerAction: Int = 0,
        val notifyPlayer: Boolean = true,
        val takeFromBoxes: Boolean = true,
        val allowedSignals: Set<String> = emptySet(),
        val quarantineEnabled: Boolean = true,
        val quarantineRetentionDays: Int = QuarantineVault.DEFAULT_RETENTION_DAYS,
        val escalation: EscalationConfig = EscalationConfig()
    ) {
        val active: Boolean get() = autoDelete && !shadowMode
    }

    private data class PendingRemoval(
        val wanted: Int,
        val severity: Severity,
        val messageKey: String,
        val createdAt: Long
    )

    private class RemovalOutcome(val removed: Int, val removedFilledContainer: Boolean)
    /** [unreachable] is surplus that is still there but could not be taken. */
    data class ManualRemovalResult(val removed: Int, val caseId: String?, val unreachable: Int = 0)
    /** [finished] is false when the removal could not run to its end and should be tried again. */
    private data class AutoRemovalResult(val removed: Int, val caseId: String?, val finished: Boolean = true)

    private class LooseCandidate(
        val slotKind: Int,
        val slotIndex: Int,
        val stack: ItemStack,
        val hasNestedContents: Boolean,
        val isEnhanced: Boolean,
        val remove: (take: Int) -> Unit
    )

    @Volatile private var chainOfCustody: ChainOfCustody? = null
    @Volatile private var pausedUntilEpochMs: Long = 0L
    @Volatile private var pausedBy: String? = null
    private val pendingOnJoin = ConcurrentHashMap<Pair<UUID, Material>, PendingRemoval>()
    private val joiningProtected = ConcurrentHashMap<UUID, Long>()
    private val escalationThrottle = KeyedThrottle(60_000L)
    val quarantineVault: QuarantineVault? = backupDir?.let { QuarantineVault(it, logger) }

    /** True when automatic enforcement is temporarily paused via `/adp pause`. */
    fun isPaused(now: Long = clock()): Boolean {
        val until = pausedUntilEpochMs
        if (until == 0L) return false
        if (until == Long.MAX_VALUE || now < until) return true
        pausedUntilEpochMs = 0L
        pausedBy = null
        return false
    }

    /** Remaining pause duration in ms, [Long.MAX_VALUE] if indefinite, or null when active. */
    fun pauseRemainingMs(now: Long = clock()): Long? {
        if (!isPaused(now)) return null
        val until = pausedUntilEpochMs
        return if (until == Long.MAX_VALUE) Long.MAX_VALUE else (until - now).coerceAtLeast(0L)
    }

    fun pausedActor(): String? = if (isPaused()) pausedBy else null

    /** Temporarily pauses automatic enforcement in memory without modifying `config.yml`. */
    fun pause(actor: String, durationMinutes: Int? = null) {
        val now = clock()
        pausedBy = actor
        if (durationMinutes == null) {
            pausedUntilEpochMs = Long.MAX_VALUE
            logger.warning("[Enforce] Automatic enforcement paused indefinitely by $actor (use /adp resume to re-enable).")
        } else {
            val clamped = durationMinutes.coerceIn(1, 1440)
            pausedUntilEpochMs = now + clamped.toLong() * 60_000L
            logger.warning("[Enforce] Automatic enforcement paused for $clamped minute(s) by $actor (use /adp resume to re-enable early).")
        }
    }

    /** Resumes automatic enforcement; returns false when it was not paused. */
    fun resume(actor: String): Boolean {
        val wasPaused = isPaused()
        pausedUntilEpochMs = 0L
        pausedBy = null
        if (wasPaused) {
            logger.info("[Enforce] Automatic enforcement resumed by $actor.")
        }
        return wasPaused
    }

    fun setChainOfCustody(coc: ChainOfCustody) {
        chainOfCustody = coc
    }

    fun clearPending(player: UUID) {
        pendingOnJoin.keys.removeIf { it.first == player }
        val coc = chainOfCustody ?: return
        scope.launch { runCatching { coc.clearPendingEnforcements(player) } }
    }

    fun pendingCount(): Int = pendingOnJoin.size

    fun isJoinEnforcementProtected(playerId: UUID, now: Long = System.currentTimeMillis()): Boolean {
        val until = joiningProtected[playerId] ?: return false
        if (now < until) return true
        joiningProtected.remove(playerId, until)
        return false
    }

    fun createJoinGuardListener(): Listener = object : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onDrop(event: PlayerDropItemEvent) {
            if (isJoinEnforcementProtected(event.player.uniqueId)) event.isCancelled = true
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onClick(event: InventoryClickEvent) {
            val player = event.whoClicked as? Player ?: return
            if (!isJoinEnforcementProtected(player.uniqueId)) return
            if (InventoryFlowHelper.classifyTopInventory(event.view.topInventory) != null) {
                event.isCancelled = true
            }
        }
    }

    fun handle(alert: DupeAlert) {
        val currentSettings = settings
        if (!currentSettings.active || isPaused()) return
        if (alert.excess <= 0) return
        // World-origin alerts (such as Dragon respawn container restores) do not belong to a player.
        if (alert.player == UUID(0L, 0L)) return
        if (!signalAllowed(alert.messageKey, currentSettings.allowedSignals)) return
        val action = resolveEscalation(alert.severity, currentSettings)
        if (action == EscalationAction.ALERT) return
        // After a crash the surplus may be the player's own items rolled back, not copies.
        if (alert.afterUncleanShutdown) {
            logger.info(
                "[Enforce] Auto-removal paused for ${alert.playerName}'s ${humanizeEnumName(alert.material.name)}" +
                    " (${alert.excess} extra): the server did not shut down cleanly recently." +
                    " Review with /adp ledger remove ${alert.playerName}"
            )
            return
        }

        val wanted = if (currentSettings.maxItemsPerAction > 0)
            minOf(alert.excess, currentSettings.maxItemsPerAction) else alert.excess

        scope.launch {
            val result = executeAutomatic(
                playerId = alert.player,
                playerName = alert.playerName,
                material = alert.material,
                wanted = wanted,
                severity = alert.severity,
                messageKey = alert.messageKey,
                fromJoin = false
            )
            if (action == EscalationAction.QUARANTINE_AND_COMMAND && result.removed > 0) {
                maybeRunEscalationCommand(alert, currentSettings.escalation, result.removed, result.caseId)
            }
        }
    }

    private fun maybeRunEscalationCommand(alert: DupeAlert, esc: EscalationConfig, removed: Int, caseId: String?) {
        val template = esc.command.trim().removePrefix("/")
        if (template.isEmpty()) return
        if ("{player}" in template && !isSafeCommandName(alert.playerName)) {
            logger.warning(
                "[Enforce] Escalation command not run: the name '${alert.playerName}' has a space or symbol in it" +
                    " that could change what the command does. Use {uuid} instead of {player} in" +
                    " enforcement.escalation.command, or run it by hand."
            )
            return
        }
        val cooldownMs = esc.commandCooldownSeconds.coerceAtLeast(10L) * 1000L
        val key = "${alert.player}:${cooldownMs}"
        val now = System.currentTimeMillis()
        if (!escalationThrottle.allow(key, now, windowMsOverride = cooldownMs)) return
        val resolved = template
            .replace("{player}", alert.playerName)
            .replace("{uuid}", alert.player.toString())
            .replace("{material}", alert.material.name)
            .replace("{excess}", alert.excess.toString())
            .replace("{amount}", removed.toString())
            .replace("{severity}", alert.severity.name)
            .replace("{case_id}", caseId ?: "none")
        logger.warning("[Enforce] Escalation command triggered for ${alert.playerName} (${alert.severity}): /$resolved")
        scheduler.runMain(Runnable {
            runCatching { commandDispatcher(resolved) }
                .onFailure { logger.warning("[Enforce] Escalation command failed: ${it.message}") }
        })
    }

    /** Processes any surplus removals deferred because the player disconnected before enforcement ran. */
    fun onPlayerJoin(player: Player) {
        val currentSettings = settings
        if (!currentSettings.active || isPaused()) return
        val now = System.currentTimeMillis()
        val memEntries = pendingOnJoin.entries
            .filter { it.key.first == player.uniqueId }
            .mapNotNull { entry ->
                val removed = pendingOnJoin.remove(entry.key) ?: return@mapNotNull null
                if (now - removed.createdAt > PENDING_TTL_MS) null else entry.key.second to removed
            }
        val coc = chainOfCustody
        if (memEntries.isEmpty() && coc == null) return
        // Armed before the storage lookup, or the first clicks after joining would slip past it.
        joiningProtected[player.uniqueId] = now + JOIN_GUARD_MS
        scope.launch {
            val combined = LinkedHashMap<Material, PendingRemoval>()
            for ((mat, p) in memEntries) combined[mat] = p
            if (coc != null) {
                val persisted = runCatching { coc.getPendingEnforcements(player.uniqueId) }.getOrDefault(emptyList())
                for (rec in persisted) {
                    if (now - rec.createdAt > PENDING_TTL_MS) {
                        runCatching { coc.deletePendingEnforcement(player.uniqueId, rec.material) }
                        continue
                    }
                    val existing = combined[rec.material]
                    combined[rec.material] = if (existing == null) {
                        PendingRemoval(rec.wanted, rec.severity, rec.messageKey, rec.createdAt)
                    } else {
                        PendingRemoval(
                            maxOf(existing.wanted, rec.wanted),
                            if (existing.severity.ordinal > rec.severity.ordinal) existing.severity else rec.severity,
                            existing.messageKey,
                            maxOf(existing.createdAt, rec.createdAt)
                        )
                    }
                }
            }
            if (combined.isEmpty()) {
                joiningProtected.remove(player.uniqueId)
                return@launch
            }
            joiningProtected[player.uniqueId] = System.currentTimeMillis() + JOIN_GUARD_MS
            try {
                for ((material, pending) in combined) {
                    val result = executeAutomatic(
                        playerId = player.uniqueId,
                        playerName = player.name,
                        material = material,
                        wanted = pending.wanted,
                        severity = pending.severity,
                        messageKey = pending.messageKey,
                        fromJoin = true
                    )
                    if (coc != null && result.finished) {
                        runCatching { coc.deletePendingEnforcement(player.uniqueId, material) }
                    }
                }
            } finally {
                joiningProtected.remove(player.uniqueId)
            }
        }
    }

    private fun enqueuePending(playerId: UUID, playerName: String, material: Material, wanted: Int, severity: Severity, messageKey: String) {
        val now = System.currentTimeMillis()
        pendingOnJoin.entries.removeIf { now - it.value.createdAt > PENDING_TTL_MS }
        if (pendingOnJoin.size >= MAX_PENDING_ENTRIES) return
        val stored = pendingOnJoin.compute(playerId to material) { _, existing ->
            val maxWanted = maxOf(existing?.wanted ?: 0, wanted)
            val maxSev = if (existing != null && existing.severity.ordinal > severity.ordinal) existing.severity else severity
            PendingRemoval(maxWanted, maxSev, messageKey, now)
        }
        val coc = chainOfCustody
        if (coc != null && stored != null) {
            scope.launch {
                runCatching {
                    coc.savePendingEnforcement(
                        PendingEnforcement(playerId, playerName, material, stored.wanted, stored.severity, stored.messageKey, stored.createdAt)
                    )
                }
            }
        }
    }

    private suspend fun executeAutomatic(
        playerId: UUID,
        playerName: String,
        material: Material,
        wanted: Int,
        severity: Severity,
        messageKey: String,
        fromJoin: Boolean
    ): AutoRemovalResult {
        return try {
            val coc = chainOfCustody
            if (coc != null) {
                coc.reconciliationEngine.withPlayerLock(playerId) {
                    runAutomaticLocked(coc, playerId, playerName, material, wanted, severity, messageKey, fromJoin)
                }
            } else {
                runAutomaticLocked(null, playerId, playerName, material, wanted, severity, messageKey, fromJoin)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warning("[Enforce] Removal failed for $playerName: ${e.message}")
            AutoRemovalResult(0, null, finished = false)
        }
    }

    private suspend fun runAutomaticLocked(
        coc: ChainOfCustody?,
        playerId: UUID,
        playerName: String,
        material: Material,
        wanted: Int,
        severity: Severity,
        messageKey: String,
        fromJoin: Boolean
    ): AutoRemovalResult {
        val latestBalance = if (coc != null) coc.getBalance(playerId, material).coerceAtLeast(0) else null
        val executed = withTimeoutOrNull(DISPATCH_TIMEOUT_MS) {
            suspendCancellableCoroutine<AutoRemovalResult?> { cont ->
                scheduler.runMain(Runnable {
                    if (!cont.isActive) return@Runnable
                    val player = playerLookup(playerId)
                    if (player == null) {
                        if (cont.isActive) cont.resume(null)
                        return@Runnable
                    }
                    scheduler.runForEntity(
                        player,
                        Runnable {
                            if (!cont.isActive) return@Runnable
                            val settle = coc?.reconciliationEngine?.settleTracker
                            settle?.begin(playerId)
                            var result = AutoRemovalResult(0, null)
                            try {
                                val initialWanted = if (latestBalance != null) {
                                    val liveOwned = ownershipManager.countOwnedInInventoryDeep(player, material)
                                    val liveSurplus = (liveOwned - latestBalance).coerceAtLeast(0)
                                    minOf(wanted, liveSurplus)
                                } else wanted
                                if (initialWanted <= 0) {
                                    if (cont.isActive) cont.resume(result)
                                    return@Runnable
                                }
                                val effectiveWanted = removalAmountResolver(player, material, initialWanted, severity)
                                    .coerceIn(0, initialWanted)
                                if (effectiveWanted <= 0) {
                                    logger.info("[Enforce] Another plugin kept ${player.name}'s ${material.name} from being removed")
                                    if (cont.isActive) cont.resume(result)
                                    return@Runnable
                                }
                                val taken = ArrayList<ItemStack>()
                                val outcome = removeOwned(player, material, effectiveWanted, taken)
                                if (outcome.removed <= 0) {
                                    logUnreachable(player.name, material, effectiveWanted)
                                    if (cont.isActive) cont.resume(result)
                                    return@Runnable
                                }
                                val savedCase = saveCopy(player, material, outcome.removed, "automatic, severity $severity", taken)
                                result = AutoRemovalResult(outcome.removed, savedCase?.caseId)
                                val containerNote = if (outcome.removedFilledContainer) {
                                    " (included a filled container; its contents were saved to quarantine)"
                                } else ""
                                logger.warning(
                                    "[Enforce] Removed ${outcome.removed} x ${material.name} from ${player.name}" +
                                        " (wanted $effectiveWanted, severity $severity)" + containerNote + caseNote(savedCase)
                                )
                                report(player, material, outcome.removed, effectiveWanted, severity.name, taken)
                            } catch (e: Exception) {
                                logger.warning("[Enforce] Removal failed for ${player.name}: ${e.message}")
                                result = result.copy(finished = false)
                            } finally {
                                settle?.end(playerId)
                            }
                            if (cont.isActive) cont.resume(result)
                        },
                        onRetired = Runnable {
                            if (cont.isActive) cont.resume(null)
                        }
                    )
                })
            }
        }
        if (executed == null) {
            if (!fromJoin) {
                enqueuePending(playerId, playerName, material, wanted, severity, messageKey)
                logger.warning(
                    "[Enforce] Could not remove $wanted x ${material.name} from $playerName:" +
                        " player went offline before removal ran. Queued for their next join."
                )
            } else {
                enqueuePending(playerId, playerName, material, wanted, severity, messageKey)
                logger.warning(
                    "[Enforce] Deferred removal of $wanted x ${material.name} for $playerName skipped:" +
                        " player went offline again. Kept queued for their next join."
                )
            }
            return AutoRemovalResult(0, null, finished = false)
        }
        return executed
    }

    /**
     * Admin-ordered removal, deliberately not gated by shadow mode or the severity floor.
     * Must run on [player]'s own thread. Returns how many were actually taken.
     */
    fun removeSurplusNow(player: Player, material: Material, amount: Int, admin: String): Int =
        removeSurplusWithCase(player, material, amount, admin).removed

    /** Same as [removeSurplusNow], also returning the quarantine case ID when saved. */
    fun removeSurplusWithCase(player: Player, material: Material, amount: Int, admin: String): ManualRemovalResult {
        if (amount <= 0) return ManualRemovalResult(0, null)
        val taken = ArrayList<ItemStack>()
        val outcome = removeOwned(player, material, amount, taken)
        if (outcome.removed <= 0) {
            logUnreachable(player.name, material, amount)
            return ManualRemovalResult(0, null, amount)
        }
        val savedCase = saveCopy(player, material, outcome.removed, "by hand, $admin", taken)
        val containerNote = if (outcome.removedFilledContainer) {
            " (included a filled container; its contents were saved to quarantine)"
        } else ""
        logger.warning("[Enforce] $admin removed ${outcome.removed} x ${material.name} from ${player.name} by hand" + containerNote + caseNote(savedCase))
        report(player, material, outcome.removed, amount, "MANUAL:$admin", taken)
        return ManualRemovalResult(outcome.removed, savedCase?.caseId, amount - outcome.removed)
    }

    /**
     * Admin-ordered removal of up to [wanted] of each material, never more than is extra right
     * now. Null when the player left before it could run.
     */
    suspend fun removeSurplusChecked(
        coc: ChainOfCustody, player: Player, wanted: Map<Material, Int>, admin: String
    ): Map<Material, ManualRemovalResult>? {
        val playerId = player.uniqueId
        return coc.reconciliationEngine.withPlayerLock(playerId) {
            val balances = wanted.keys.associateWith { coc.getBalance(playerId, it).coerceAtLeast(0) }
            withTimeoutOrNull(DISPATCH_TIMEOUT_MS) {
                suspendCancellableCoroutine<Map<Material, ManualRemovalResult>?> { cont ->
                    scheduler.runForEntity(player, Runnable {
                        if (!cont.isActive) return@Runnable
                        if (!player.isOnline) {
                            cont.resume(null)
                            return@Runnable
                        }
                        val settle = coc.reconciliationEngine.settleTracker
                        settle.begin(playerId)
                        val results = LinkedHashMap<Material, ManualRemovalResult>()
                        try {
                            for ((material, amount) in wanted) {
                                results[material] = try {
                                    val extra = ownershipManager.countOwnedInInventoryDeep(player, material) - (balances[material] ?: 0)
                                    removeSurplusWithCase(player, material, minOf(amount, extra), admin)
                                } catch (e: Exception) {
                                    logger.warning("[Enforce] Manual removal failed for ${player.name}: ${e.message}")
                                    ManualRemovalResult(0, null, amount)
                                }
                            }
                        } finally {
                            settle.end(playerId)
                        }
                        if (cont.isActive) cont.resume(results)
                    }, onRetired = Runnable { if (cont.isActive) cont.resume(null) })
                }
            }
        }
    }

    private fun logUnreachable(playerName: String, material: Material, unreachable: Int) {
        logger.warning(
            "[Enforce] $unreachable x ${material.name} of $playerName's surplus" +
                " could not be reached: it is no longer in their inventory, or packed in a" +
                " shulker box or bundle with enforcement.take_from_boxes off." +
                " Review it by hand with /adp ledger balance $playerName"
        )
    }

    private fun caseNote(caseMeta: QuarantineVault.CaseMeta?): String =
        if (caseMeta != null) ". Saved as quarantine case #${caseMeta.caseId} (${caseMeta.file.path})" else ""

    /**
     * Writes what was taken into [QuarantineVault] so items removed by mistake can be restored
     * with `/adp ledger restore <caseId>`. Runs before the history entry, which is written async.
     */
    private fun saveCopy(
        player: Player, material: Material, amount: Int, how: String, items: List<ItemStack>
    ): QuarantineVault.CaseMeta? {
        if (!settings.quarantineEnabled) return null
        val vault = quarantineVault ?: return null
        return vault.store(
            playerUuid = player.uniqueId,
            playerName = player.name,
            material = material,
            amount = amount,
            reason = how,
            items = items,
            retentionDays = settings.quarantineRetentionDays
        )
    }

    private fun isEnhanced(stack: ItemStack): Boolean {
        if (!stack.hasItemMeta()) return false
        val meta = stack.itemMeta ?: return false
        return runCatching { meta.hasEnchants() || meta.hasDisplayName() }.getOrDefault(false)
    }

    private fun removeOwned(player: Player, material: Material, wanted: Int, taken: MutableList<ItemStack>): RemovalOutcome {
        val inventory = player.inventory
        var remaining = wanted
        var touchedExternal = false
        var removedFilledContainer = false

        val candidates = ArrayList<LooseCandidate>()
        for (slot in 0 until inventory.size) {
            val stack = inventory.getItem(slot) ?: continue
            if (stack.type != material) continue
            // Untagged stacks were never counted by reconciliation, so they are not surplus.
            if (!ownershipManager.isOwnedBy(stack, player.uniqueId)) continue
            val slotKind = when (slot) {
                in 9..35 -> 0
                in 0..8 -> 1
                else -> 4
            }
            candidates.add(
                LooseCandidate(
                    slotKind = slotKind,
                    slotIndex = slot,
                    stack = stack,
                    hasNestedContents = ownershipManager.hasAnyNestedItems(stack),
                    isEnhanced = isEnhanced(stack),
                    remove = { take ->
                        if (take >= stack.amount) {
                            inventory.setItem(slot, null)
                        } else {
                            stack.amount -= take
                            inventory.setItem(slot, stack)
                        }
                    }
                )
            )
        }
        val cursor = player.itemOnCursor
        if (cursor.type == material && ownershipManager.isOwnedBy(cursor, player.uniqueId)) {
            candidates.add(
                LooseCandidate(
                    slotKind = 2,
                    slotIndex = 0,
                    stack = cursor,
                    hasNestedContents = ownershipManager.hasAnyNestedItems(cursor),
                    isEnhanced = isEnhanced(cursor),
                    remove = { take ->
                        touchedExternal = true
                        cursor.amount -= take
                        player.setItemOnCursor(if (cursor.amount > 0) cursor else null)
                    }
                )
            )
        }
        val top = player.openInventory.topInventory
        for (slot in ownershipManager.personalInputSlots(top)) {
            val stack = top.getItem(slot) ?: continue
            if (stack.type != material || !ownershipManager.isOwnedBy(stack, player.uniqueId)) continue
            candidates.add(
                LooseCandidate(
                    slotKind = 3,
                    slotIndex = slot,
                    stack = stack,
                    hasNestedContents = ownershipManager.hasAnyNestedItems(stack),
                    isEnhanced = isEnhanced(stack),
                    remove = { take ->
                        touchedExternal = true
                        stack.amount -= take
                        top.setItem(slot, if (stack.amount > 0) stack else null)
                    }
                )
            )
        }

        candidates.sortWith(
            compareBy<LooseCandidate> { it.hasNestedContents }
                .thenBy { it.isEnhanced }
                .thenBy { it.slotKind }
                .thenBy { it.slotIndex }
        )

        for (candidate in candidates) {
            if (remaining <= 0) break
            val take = minOf(candidate.stack.amount, remaining)
            if (take <= 0) continue
            remaining -= take
            taken.add(candidate.stack.clone().also { it.amount = take })
            if (candidate.hasNestedContents) removedFilledContainer = true
            candidate.remove(take)
        }

        if (remaining > 0 && settings.takeFromBoxes) {
            val holders = (0 until inventory.size).map { it to inventory.getItem(it) } + listOf(-1 to player.itemOnCursor)
            for ((slot, stack) in holders) {
                if (remaining <= 0) break
                if (stack == null || stack.type.isAir) continue
                val n = ownershipManager.takeOwnedNested(stack, player.uniqueId, material, remaining, taken)
                if (n > 0) {
                    remaining -= n
                    if (slot < 0) {
                        touchedExternal = true
                        player.setItemOnCursor(stack)
                    } else {
                        inventory.setItem(slot, stack)
                    }
                }
                if (slot >= 0 && remaining > 0 && stack.amount > 1) {
                    val free = inventory.firstEmpty()
                    if (free >= 0) {
                        val single = stack.clone().apply { amount = 1 }
                        val splitTaken = ownershipManager.takeOwnedNested(single, player.uniqueId, material, remaining, taken)
                        if (splitTaken > 0) {
                            stack.amount -= 1
                            inventory.setItem(slot, stack)
                            inventory.setItem(free, single)
                            remaining -= splitTaken
                        }
                    }
                }
            }
            if (remaining > 0) {
                val topInv = player.openInventory.topInventory
                for (slot in ownershipManager.personalInputSlots(topInv)) {
                    if (remaining <= 0) break
                    val stack = topInv.getItem(slot) ?: continue
                    if (stack.type.isAir) continue
                    val n = ownershipManager.takeOwnedNested(stack, player.uniqueId, material, remaining, taken)
                    if (n <= 0) continue
                    remaining -= n
                    touchedExternal = true
                    topInv.setItem(slot, stack)
                }
            }
        }
        if (touchedExternal) {
            runCatching { player.updateInventory() }
        }
        return RemovalOutcome(wanted - remaining, removedFilledContainer)
    }

    // Spigot provides Material.getTranslationKey(), whereas translationKey() is Paper-only.
    @Suppress("DEPRECATION")
    private fun translationKey(material: Material): String =
        runCatching { material.getTranslationKey() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: ((if (material.isBlock) "block" else "item") + ".minecraft." + material.name.lowercase())

    /** Player's thread only: [taken] is compared with what they still carry. */
    private fun report(
        player: Player, material: Material, removed: Int, wanted: Int, reason: String, taken: List<ItemStack>
    ) {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordItemsRemoved(material.name, removed)
        if (removed < wanted) {
            logUnreachable(player.name, material, wanted - removed)
        }

        if (settings.notifyPlayer) {
            val template = Messages.msgFor(player, "enforcement.items-removed", "amount" to "$removed")
            val components = Chat.withTranslatable(
                template, "{material}", translationKey(material), humanizeEnumName(material.name)
            )
            with(Chat) { player.sendChat(components) }
        }

        val coc = chainOfCustody ?: return
        val playerId = player.uniqueId
        // A filled box takes its contents along, and some of those may have been on the record.
        val alongWith = HashMap<Material, Int>()
        for (stack in taken) {
            for ((type, count) in ownershipManager.collectOwnedCountsDeep(stack, playerId, coc.trackedMaterials)) {
                alongWith.merge(type, count, Int::plus)
            }
        }
        alongWith.computeIfPresent(material) { _, count -> (count - removed).takeIf { it > 0 } }
        val stillHeld = alongWith.keys.associateWith { ownershipManager.countOwnedInInventoryDeep(player, it) }
        val settle = coc.reconciliationEngine.settleTracker
        settle.begin(playerId)
        scope.launch {
            try {
                coc.recordEnforcement(playerId, material, removed, reason)
                for ((type, count) in alongWith) {
                    val recorded = coc.getBalance(playerId, type) - (stillHeld[type] ?: 0)
                    coc.recordSystemRemoval(playerId, type, recorded.coerceIn(0, count), "removed-with-container")
                }
            } catch (e: Exception) {
                logger.warning("[Enforce] Audit entry failed: ${e.message}")
            } finally {
                settle.end(playerId)
            }
        }
    }

    internal companion object {
        const val PENDING_TTL_MS = 24L * 3_600_000L
        const val MAX_PENDING_ENTRIES = 2_000
        const val DISPATCH_TIMEOUT_MS = 5_000L
        const val JOIN_GUARD_MS = 2_000L

        fun resolveEscalation(severity: Severity, settings: Settings): EscalationAction {
            if (!settings.active) return EscalationAction.ALERT
            val esc = settings.escalation
            if (!esc.enabled) {
                return if (severity.ordinal >= settings.minSeverity.ordinal) EscalationAction.QUARANTINE
                else EscalationAction.ALERT
            }
            return when (severity) {
                Severity.LOW -> EscalationAction.ALERT
                Severity.MEDIUM -> esc.medium
                Severity.HIGH -> esc.high
                Severity.CRITICAL -> esc.critical
            }
        }

        fun signalKeyFor(messageKey: String): String? = when (messageKey) {
            "alerts.entity-dupe" -> "entity-dupe"
            "alerts.balance-discrepancy" -> "balance-discrepancy"
            "alerts.drop-excess" -> "drop-excess"
            else -> null
        }

        fun signalAllowed(messageKey: String, allowedSignals: Set<String>): Boolean {
            if (allowedSignals.isEmpty()) return true
            val slug = signalKeyFor(messageKey) ?: return false
            return slug in allowedSignals
        }
    }
}
