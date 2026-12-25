package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.Container
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.InventoryHolder
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Isolated optional Paper-only ledger listeners (Beacon effect payment, Crafter output
 * authorization, Trial Spawner / Vault loot authorization) extracted from `WorldAndEntityListener`
 * (`S07-17`).
 */
internal class PaperLedgerListeners(private val core: LedgerFlowCore) {

    private val degradedHooksList = CopyOnWriteArrayList<String>()

    val degradedHooks: List<String> get() = degradedHooksList.toList()

    fun registerOptional(
        register: (Listener) -> Unit,
        createSpigotBeacon: () -> Listener,
        sulfurCubeListener: SulfurCubeLedgerListener?
    ) {
        degradedHooksList.clear()
        if (SulfurCubeAccess.bucketMaterial != null) {
            if (sulfurCubeListener != null) {
                sulfurCubeListener.registerSwallowListener()
                register(sulfurCubeListener)
            }
            if (!SulfurCubeAccess.hasContentsSupport || sulfurCubeListener?.hasShearSupport() != true) {
                degradedHooksList.add("Sulfur Cubes (Paper 26.2+ required)")
                core.logger.warning(
                    "[Ledger] Sulfur Cube tracking needs Paper 26.2 or newer on this server build." +
                        " Sulfur Cube swallows, shears, and bucket contents will not be tracked."
                )
            }
        }
        val beaconRegistered = try {
            Class.forName("io.papermc.paper.event.player.PlayerChangeBeaconEffectEvent")
            register(BeaconListener())
            true
        } catch (_: ClassNotFoundException) {
            false
        } catch (_: LinkageError) {
            false
        }
        if (!beaconRegistered) {
            try {
                register(createSpigotBeacon())
                core.logger.info("[Ledger] Using Spigot beacon payment fallback")
            } catch (e: Exception) {
                degradedHooksList.add("Beacon payments")
                core.logger.warning("[Ledger] Could not start beacon payment tracking: ${e.message}")
            }
        }
        try {
            Class.forName("org.bukkit.event.block.CrafterCraftEvent")
            register(CrafterListener())
        } catch (_: ClassNotFoundException) {
            degradedHooksList.add("Crafters")
            core.logger.warning("[Ledger] Crafter tracking is unavailable on this server build; items crafted by crafters will not be pre-authorized.")
        } catch (_: LinkageError) {
            degradedHooksList.add("Crafters")
            core.logger.warning("[Ledger] Crafter tracking is unavailable on this server build; items crafted by crafters will not be pre-authorized.")
        }
        try {
            Class.forName("org.bukkit.event.block.BlockDispenseLootEvent")
            register(DispenseLootListener())
        } catch (_: ClassNotFoundException) {
            degradedHooksList.add("Trial Spawner/Vault loot")
            core.logger.warning("[Ledger] Trial Spawner and Vault loot tracking is unavailable on this server build; those rewards will not be pre-authorized.")
        } catch (_: LinkageError) {
            degradedHooksList.add("Trial Spawner/Vault loot")
            core.logger.warning("[Ledger] Trial Spawner and Vault loot tracking is unavailable on this server build; those rewards will not be pre-authorized.")
        }
    }

    private inner class BeaconListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPay(event: io.papermc.paper.event.player.PlayerChangeBeaconEffectEvent) {
            if (!event.willConsumeItem()) return
            val player = event.player
            if (core.shouldSkip(player)) return
            val top = player.openInventory.topInventory
            if (top.type != InventoryType.BEACON) return
            val payment = top.getItem(0) ?: return
            if (!core.isTracked(payment.type) || core.ownershipManager.getOwner(payment) == null) return
            core.recordWindowLoss(player.uniqueId, payment, 1)
            val meta = LedgerMetadata.fromLocation(event.beacon.location).copy(containerType = "BEACON", notes = "BEACON_PAYMENT")
            if (core.isOwn(payment, player.uniqueId)) core.appendAsync(player.uniqueId, LedgerAction.CONSUME, payment.type, -1, meta)
        }
    }

    private inner class CrafterListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onCraft(event: org.bukkit.event.block.CrafterCraftEvent) {
            val state = event.block.state as? Container
            if (state != null && core.worldStock != null) {
                val used = HashMap<Pair<UUID, Material>, Int>()
                for (stack in state.inventory.contents) {
                    if (stack == null || stack.type.isAir || !core.isTracked(stack.type)) continue
                    val owner = core.ownershipManager.getOwner(stack) ?: continue
                    used.merge(owner to stack.type, 1, Int::plus)
                }
                if (used.isNotEmpty()) core.drawDown(used)
            }
            val result = event.result
            if (result.type.isAir) return
            // A dyed shulker box keeps its owner, so it is stored under its new colour from here on.
            if (core.isTracked(result.type)) core.ownershipManager.getOwner(result)?.let {
                core.stockOut(mapOf((it to result.type) to result.amount))
            }
            val crafterData = event.block.blockData as? org.bukkit.block.data.type.Crafter ?: return
            val facing = runCatching { BlockFace.valueOf(crafterData.orientation.name.substringBefore('_')) }.getOrNull() ?: return
            val targetBlock = event.block.getRelative(facing)
            if (targetBlock.state !is InventoryHolder) {
                core.authorizeItemAndContents(result, targetBlock.location, null, "CRAFTER")
            }
        }
    }

    private inner class DispenseLootListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onDispenseLoot(event: org.bukkit.event.block.BlockDispenseLootEvent) {
            val loc = event.block.location
            val sourcePlayer = event.player?.uniqueId
            val ctx = "TRIAL_LOOT:${event.block.type.name}"
            for (item in event.dispensedLoot) {
                if (item == null || item.type.isAir) continue
                core.authorizeItemAndContents(item, loc, sourcePlayer, ctx, ExpectedDropRegistry.DropSourceCategory.WORLD_LOOT)
            }
        }
    }
}
