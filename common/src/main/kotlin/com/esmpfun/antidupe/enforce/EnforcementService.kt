package com.esmpfun.antidupe.enforce

import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.OwnershipManager
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.logging.Logger

/**
 * Takes a confirmed surplus back out of the player's inventory: loose stacks first, then the
 * held item and an open crafting grid, then inside shulker boxes and bundles, the same places
 * reconciliation counted.
 */
class EnforcementService(
    @Volatile var settings: Settings,
    private val ownershipManager: OwnershipManager,
    private val scheduler: PlatformScheduler,
    private val scope: CoroutineScope,
    private val logger: Logger,
    /** Where a copy of every removal is written before anything else happens; null keeps none. */
    private val backupDir: java.io.File? = null
) {

    /** [maxItemsPerAction] 0 means no cap. */
    data class Settings(
        val shadowMode: Boolean = true,
        val autoDelete: Boolean = false,
        val minSeverity: Severity = Severity.HIGH,
        val maxItemsPerAction: Int = 0,
        val notifyPlayer: Boolean = true,
        val takeFromBoxes: Boolean = true
    ) {
        val active: Boolean get() = autoDelete && !shadowMode
    }

    private var chainOfCustody: ChainOfCustody? = null

    fun setChainOfCustody(coc: ChainOfCustody) {
        chainOfCustody = coc
    }

    fun handle(alert: DupeAlert) {
        val settings = settings
        if (!settings.active) return
        if (alert.excess <= 0) return
        // World-origin alerts (such as Dragon respawn container restores) do not belong to a player.
        if (alert.player == java.util.UUID(0L, 0L)) return
        // After a crash the surplus may be the player's own items rolled back, not copies.
        if (alert.afterUncleanShutdown) return
        if (alert.severity.ordinal < settings.minSeverity.ordinal) return

        val wanted = if (settings.maxItemsPerAction > 0)
            minOf(alert.excess, settings.maxItemsPerAction) else alert.excess

        // Alerts arrive on a coroutine. On Folia, reading the player roster off the global region
        // thread or touching an inventory off the player's own thread is a cross-region violation.
        scheduler.runMain(Runnable {
            val player = Bukkit.getPlayer(alert.player) ?: return@Runnable
            scheduler.runForEntity(player, Runnable {
                if (!com.esmpfun.antidupe.integration.ApiEvents.removalAllowed(player, alert.material, wanted, alert.severity)) {
                    logger.info("[Enforce] Another plugin kept ${player.name}'s ${alert.material.name} from being removed")
                    return@Runnable
                }
                val taken = ArrayList<ItemStack>()
                val removed = try {
                    removeOwned(player, alert.material, wanted, taken)
                } catch (e: Exception) {
                    logger.warning("[Enforce] Removal failed for ${player.name}: ${e.message}")
                    return@Runnable
                }
                if (removed <= 0) return@Runnable
                val copy = saveCopy(player, alert.material, removed, "automatic, severity ${alert.severity}", taken)
                logger.warning(
                    "[Enforce] Removed $removed x ${alert.material.name} from ${player.name}" +
                        " (surplus ${alert.excess}, severity ${alert.severity})" + copyNote(copy)
                )
                report(player, alert.material, removed, wanted, alert.severity.name)
            })
        })
    }

    /**
     * Admin-ordered removal, deliberately not gated by shadow mode or the severity floor.
     * Must run on [player]'s own thread. Returns how many were actually taken.
     */
    fun removeSurplusNow(player: Player, material: Material, amount: Int, admin: String): Int {
        if (amount <= 0) return 0
        val taken = ArrayList<ItemStack>()
        val removed = removeOwned(player, material, amount, taken)
        if (removed <= 0) return 0
        val copy = saveCopy(player, material, removed, "by hand, $admin", taken)
        logger.warning("[Enforce] $admin removed $removed x ${material.name} from ${player.name} by hand" + copyNote(copy))
        report(player, material, removed, amount, "MANUAL:$admin")
        return removed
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

    private fun removeOwned(player: Player, material: Material, wanted: Int, taken: MutableList<ItemStack>): Int {
        val inventory = player.inventory
        var remaining = wanted

        for (slot in 0 until inventory.size) {
            if (remaining <= 0) break
            val stack = inventory.getItem(slot) ?: continue
            if (stack.type != material) continue
            // Untagged stacks were never counted by reconciliation, so they are not surplus.
            if (!ownershipManager.isOwnedBy(stack, player.uniqueId)) continue

            val take = minOf(stack.amount, remaining)
            remaining -= take
            taken.add(stack.clone().also { it.amount = take })
            if (take >= stack.amount) {
                inventory.setItem(slot, null)
            } else {
                stack.amount -= take
                inventory.setItem(slot, stack)
            }
        }
        if (remaining > 0) {
            val cursor = player.itemOnCursor
            if (cursor.type == material && ownershipManager.isOwnedBy(cursor, player.uniqueId)) {
                val take = minOf(cursor.amount, remaining)
                remaining -= take
                taken.add(cursor.clone().also { it.amount = take })
                cursor.amount -= take
                player.setItemOnCursor(if (cursor.amount > 0) cursor else null)
            }
        }
        if (remaining > 0) {
            val top = player.openInventory.topInventory
            for (slot in ownershipManager.personalInputSlots(top)) {
                if (remaining <= 0) break
                val stack = top.getItem(slot) ?: continue
                if (stack.type != material || !ownershipManager.isOwnedBy(stack, player.uniqueId)) continue
                val take = minOf(stack.amount, remaining)
                remaining -= take
                taken.add(stack.clone().also { it.amount = take })
                stack.amount -= take
                top.setItem(slot, if (stack.amount > 0) stack else null)
            }
        }
        if (remaining > 0 && settings.takeFromBoxes) {
            val holders = (0 until inventory.size).map { it to inventory.getItem(it) } + listOf(-1 to player.itemOnCursor)
            for ((slot, stack) in holders) {
                if (remaining <= 0) break
                if (stack == null || stack.type.isAir) continue
                val n = ownershipManager.takeOwnedNested(stack, player.uniqueId, material, remaining, taken)
                if (n > 0) {
                    remaining -= n
                    if (slot < 0) player.setItemOnCursor(stack) else inventory.setItem(slot, stack)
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
                val top = player.openInventory.topInventory
                for (slot in ownershipManager.personalInputSlots(top)) {
                    if (remaining <= 0) break
                    val stack = top.getItem(slot) ?: continue
                    if (stack.type.isAir) continue
                    val n = ownershipManager.takeOwnedNested(stack, player.uniqueId, material, remaining, taken)
                    if (n <= 0) continue
                    remaining -= n
                    top.setItem(slot, stack)
                }
            }
        }
        return wanted - remaining
    }

    private fun friendlyName(material: Material): String =
        material.name.split('_').joinToString(" ") { word ->
            word.lowercase().replaceFirstChar { it.uppercase() }
        }

    // Spigot provides Material.getTranslationKey(), whereas translationKey() is Paper-only.
    @Suppress("DEPRECATION")
    private fun translationKey(material: Material): String =
        runCatching { material.getTranslationKey() }.getOrNull()?.takeIf { it.isNotBlank() }
            ?: ((if (material.isBlock) "block" else "item") + ".minecraft." + material.name.lowercase())

    private fun report(player: Player, material: Material, removed: Int, wanted: Int, reason: String) {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordItemsRemoved(material.name, removed)
        if (removed < wanted) {
            logger.warning(
                "[Enforce] ${wanted - removed} x ${material.name} of ${player.name}'s surplus" +
                    " could not be reached: it is no longer in their inventory, or packed in a" +
                    " shulker box or bundle with enforcement.take_from_boxes off." +
                    " Review it by hand with /adp ledger balance ${player.name}"
            )
        }

        if (settings.notifyPlayer) {
            val template = Messages.msgFor(player, "enforcement.items-removed", "amount" to "$removed")
            val components = Chat.withTranslatable(
                template, "{material}", translationKey(material), friendlyName(material)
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
}
