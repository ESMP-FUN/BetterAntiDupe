package com.esmpfun.antidupe.enforce

import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.OwnershipManager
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
    private val removalAllowedCheck: (Player, Material, Int, Severity) -> Boolean =
        com.esmpfun.antidupe.integration.ApiEvents::removalAllowed
) {

    /** [maxItemsPerAction] 0 means no cap; empty [allowedSignals] permits every countable alert signal. */
    data class Settings(
        val shadowMode: Boolean = true,
        val autoDelete: Boolean = false,
        val minSeverity: Severity = Severity.HIGH,
        val maxItemsPerAction: Int = 0,
        val notifyPlayer: Boolean = true,
        val takeFromBoxes: Boolean = true,
        val allowedSignals: Set<String> = emptySet()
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

    private class LooseCandidate(
        val slotKind: Int,
        val slotIndex: Int,
        val stack: ItemStack,
        val hasNestedContents: Boolean,
        val isEnhanced: Boolean,
        val remove: (take: Int) -> Unit
    )

    @Volatile private var chainOfCustody: ChainOfCustody? = null
    private val pendingOnJoin = ConcurrentHashMap<Pair<UUID, Material>, PendingRemoval>()

    fun setChainOfCustody(coc: ChainOfCustody) {
        chainOfCustody = coc
    }

    fun clearPending(player: UUID) {
        pendingOnJoin.keys.removeIf { it.first == player }
    }

    fun pendingCount(): Int = pendingOnJoin.size

    fun handle(alert: DupeAlert) {
        val currentSettings = settings
        if (!currentSettings.active) return
        if (alert.excess <= 0) return
        // World-origin alerts (such as Dragon respawn container restores) do not belong to a player.
        if (alert.player == UUID(0L, 0L)) return
        if (alert.severity.ordinal < currentSettings.minSeverity.ordinal) return
        if (!signalAllowed(alert.messageKey, currentSettings.allowedSignals)) return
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
            executeAutomatic(
                playerId = alert.player,
                playerName = alert.playerName,
                material = alert.material,
                wanted = wanted,
                severity = alert.severity,
                messageKey = alert.messageKey,
                fromJoin = false
            )
        }
    }

    /** Processes any surplus removals deferred because the player disconnected before enforcement ran. */
    fun onPlayerJoin(player: Player) {
        val currentSettings = settings
        if (!currentSettings.active) return
        val now = System.currentTimeMillis()
        val entries = pendingOnJoin.entries
            .filter { it.key.first == player.uniqueId }
            .mapNotNull { entry ->
                val removed = pendingOnJoin.remove(entry.key) ?: return@mapNotNull null
                if (now - removed.createdAt > PENDING_TTL_MS) null else entry.key.second to removed
            }
        if (entries.isEmpty()) return
        scope.launch {
            for ((material, pending) in entries) {
                executeAutomatic(
                    playerId = player.uniqueId,
                    playerName = player.name,
                    material = material,
                    wanted = pending.wanted,
                    severity = pending.severity,
                    messageKey = pending.messageKey,
                    fromJoin = true
                )
            }
        }
    }

    private fun enqueuePending(playerId: UUID, material: Material, wanted: Int, severity: Severity, messageKey: String) {
        val now = System.currentTimeMillis()
        pendingOnJoin.entries.removeIf { now - it.value.createdAt > PENDING_TTL_MS }
        if (pendingOnJoin.size >= MAX_PENDING_ENTRIES) return
        pendingOnJoin.compute(playerId to material) { _, existing ->
            val maxWanted = maxOf(existing?.wanted ?: 0, wanted)
            val maxSev = if (existing != null && existing.severity.ordinal > severity.ordinal) existing.severity else severity
            PendingRemoval(maxWanted, maxSev, messageKey, now)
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
    ) {
        try {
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
    ) {
        val latestBalance = if (coc != null) coc.getBalance(playerId, material).coerceAtLeast(0) else null
        val executed = withTimeoutOrNull(DISPATCH_TIMEOUT_MS) {
            suspendCancellableCoroutine<Boolean> { cont ->
                scheduler.runMain(Runnable {
                    if (!cont.isActive) return@Runnable
                    val player = playerLookup(playerId)
                    if (player == null) {
                        if (cont.isActive) cont.resume(false)
                        return@Runnable
                    }
                    scheduler.runForEntity(
                        player,
                        Runnable {
                            if (!cont.isActive) return@Runnable
                            val settle = coc?.reconciliationEngine?.settleTracker
                            settle?.begin(playerId)
                            try {
                                val effectiveWanted = if (latestBalance != null) {
                                    val liveOwned = ownershipManager.countOwnedInInventoryDeep(player, material)
                                    val liveSurplus = (liveOwned - latestBalance).coerceAtLeast(0)
                                    minOf(wanted, liveSurplus)
                                } else wanted
                                if (effectiveWanted <= 0) {
                                    if (cont.isActive) cont.resume(true)
                                    return@Runnable
                                }
                                if (!removalAllowedCheck(player, material, effectiveWanted, severity)) {
                                    logger.info("[Enforce] Another plugin kept ${player.name}'s ${material.name} from being removed")
                                    if (cont.isActive) cont.resume(true)
                                    return@Runnable
                                }
                                val taken = ArrayList<ItemStack>()
                                val outcome = removeOwned(player, material, effectiveWanted, taken)
                                if (outcome.removed <= 0) {
                                    logUnreachable(player.name, material, effectiveWanted)
                                    if (cont.isActive) cont.resume(true)
                                    return@Runnable
                                }
                                val copy = saveCopy(player, material, outcome.removed, "automatic, severity $severity", taken)
                                val containerNote = if (outcome.removedFilledContainer) {
                                    " (included a filled container; its contents were saved to the backup copy)"
                                } else ""
                                logger.warning(
                                    "[Enforce] Removed ${outcome.removed} x ${material.name} from ${player.name}" +
                                        " (wanted $effectiveWanted, severity $severity)" + containerNote + copyNote(copy)
                                )
                                report(player, material, outcome.removed, effectiveWanted, severity.name)
                            } catch (e: Exception) {
                                logger.warning("[Enforce] Removal failed for ${player.name}: ${e.message}")
                            } finally {
                                settle?.end(playerId)
                            }
                            if (cont.isActive) cont.resume(true)
                        },
                        onRetired = Runnable {
                            if (cont.isActive) cont.resume(false)
                        }
                    )
                })
            }
        }
        if (executed == false) {
            if (!fromJoin) {
                enqueuePending(playerId, material, wanted, severity, messageKey)
                logger.warning(
                    "[Enforce] Could not remove $wanted x ${material.name} from $playerName:" +
                        " player went offline before removal ran. Queued for their next join."
                )
            } else {
                logger.warning(
                    "[Enforce] Deferred removal of $wanted x ${material.name} for $playerName skipped:" +
                        " player went offline again."
                )
            }
        }
    }

    /**
     * Admin-ordered removal, deliberately not gated by shadow mode or the severity floor.
     * Must run on [player]'s own thread. Returns how many were actually taken.
     */
    fun removeSurplusNow(player: Player, material: Material, amount: Int, admin: String): Int {
        if (amount <= 0) return 0
        val taken = ArrayList<ItemStack>()
        val outcome = removeOwned(player, material, amount, taken)
        if (outcome.removed <= 0) {
            logUnreachable(player.name, material, amount)
            return 0
        }
        val copy = saveCopy(player, material, outcome.removed, "by hand, $admin", taken)
        val containerNote = if (outcome.removedFilledContainer) {
            " (included a filled container; its contents were saved to the backup copy)"
        } else ""
        logger.warning("[Enforce] $admin removed ${outcome.removed} x ${material.name} from ${player.name} by hand" + containerNote + copyNote(copy))
        report(player, material, outcome.removed, amount, "MANUAL:$admin")
        return outcome.removed
    }

    private fun logUnreachable(playerName: String, material: Material, unreachable: Int) {
        logger.warning(
            "[Enforce] $unreachable x ${material.name} of $playerName's surplus" +
                " could not be reached: it is no longer in their inventory, or packed in a" +
                " shulker box or bundle with enforcement.take_from_boxes off." +
                " Review it by hand with /adp ledger balance $playerName"
        )
    }

    private fun copyNote(file: java.io.File?): String =
        if (file != null) ". A copy of the removed items is in ${file.path}" else ""

    /**
     * Writes what was taken to its own file, so items removed by mistake can be given back.
     * Runs before the history entry, which is written in the background.
     */
    private fun saveCopy(
        player: Player, material: Material, amount: Int, how: String, items: List<ItemStack>
    ): java.io.File? {
        val dir = backupDir ?: return null
        return try {
            dir.mkdirs()
            val stamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss"))
            var file = java.io.File(dir, "${stamp}_${player.name}_${material.name.lowercase()}.yml")
            var n = 2
            while (file.exists()) file = java.io.File(dir, "${stamp}_${player.name}_${material.name.lowercase()}_${n++}.yml")
            val yaml = org.bukkit.configuration.file.YamlConfiguration()
            yaml.options().setHeader(listOf(
                "Items BetterAntiDupe took from a player. Kept so they can be given back if",
                "the removal was a mistake. Delete this file once you no longer need it."
            ))
            yaml.set("player", player.name)
            yaml.set("uuid", player.uniqueId.toString())
            yaml.set("removed", how)
            yaml.set("item", material.name)
            yaml.set("amount", amount)
            yaml.set("items", items)
            yaml.save(file)
            file
        } catch (e: Exception) {
            logger.warning("[Enforce] Could not save a copy of the items removed from ${player.name}: ${e.message}")
            null
        }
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

    private fun report(player: Player, material: Material, removed: Int, wanted: Int, reason: String) {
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
        scope.launch {
            try {
                coc.recordEnforcement(player.uniqueId, material, removed, reason)
            } catch (e: Exception) {
                logger.warning("[Enforce] Audit entry failed: ${e.message}")
            }
        }
    }

    internal companion object {
        const val PENDING_TTL_MS = 24L * 3_600_000L
        const val MAX_PENDING_ENTRIES = 2_000
        const val DISPATCH_TIMEOUT_MS = 5_000L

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
