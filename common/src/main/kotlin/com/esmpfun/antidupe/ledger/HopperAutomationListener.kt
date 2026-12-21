package com.esmpfun.antidupe.ledger

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Entity
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Automated container transfer handling (hoppers, droppers, hopper minecarts) and partial pickup
 * entity consumption recording when a hopper grabs a ground item.
 */
internal class HopperAutomationListener(private val core: LedgerFlowCore) {

    private val hopperTrail = ConcurrentHashMap<String, Long>()

    fun createPartialPickupHook(): Listener = HopperPartialPickupListener()

    fun createModeListener(): Listener? = when (core.hopperMode) {
        LedgerEventHandler.HopperMode.OFF -> null
        LedgerEventHandler.HopperMode.BLOCK -> HopperBlockListener()
        LedgerEventHandler.HopperMode.LOG -> HopperLogListener()
    }

    fun pruneHopperTrail(now: Long = System.currentTimeMillis()) {
        val cutoff = now - (HOPPER_LOG_WINDOW_MS * 2)
        hopperTrail.entries.removeIf { it.value < cutoff }
    }

    internal fun trailSizeForTest(): Int = hopperTrail.size

    private fun recordHopperPartialConsumption(event: InventoryPickupItemEvent) {
        val state = core.dropRegistry.consumePartialState(event.item.uniqueId) ?: return
        core.markEntityConsumedAsync(event.item.uniqueId, state.firstPlayer, state.material, state.consumed.get())
    }

    private fun destinationKey(inv: Inventory, loc: Location?): String {
        val holder = InventoryFlowHelper.fastHolder(inv)
        if (holder is Entity) return "entity:${holder.uniqueId}"
        return loc?.let { "${it.world?.name}:${it.blockX},${it.blockY},${it.blockZ}" } ?: "unknown"
    }

    private inner class HopperPartialPickupListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPickup(event: InventoryPickupItemEvent) {
            recordHopperPartialConsumption(event)
        }
    }

    private inner class HopperBlockListener : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onMove(event: InventoryMoveItemEvent) {
            if (event.source.type == InventoryType.JUKEBOX || event.destination.type == InventoryType.JUKEBOX) return
            val item = event.item
            if (!core.isTracked(item.type) && (!core.mightHoldItems(item) || core.containedTracked(item).isEmpty())) return
            event.isCancelled = true
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onPickup(event: InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            if (!core.isTracked(stack.type) && (!core.mightHoldItems(stack) || core.containedTracked(stack).isEmpty())) return
            event.isCancelled = true
        }
    }

    private inner class HopperLogListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onMove(event: InventoryMoveItemEvent) {
            val stack = event.item
            val outerTracked = core.isTracked(stack.type)
            val nested = if (core.mightHoldItems(stack)) core.tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            val sourceLoc = runCatching { event.source.location }.getOrNull()
            val sourceWhere = destinationKey(event.source, sourceLoc)
            val sourceType = event.source.type.name
            val destination = runCatching { event.destination.location }.getOrNull()
            val where = destinationKey(event.destination, destination)
            val now = System.currentTimeMillis()
            val destType = event.destination.type.name

            if (outerTracked) {
                core.ownershipManager.getOwner(stack)?.let { owner ->
                    logHopperTransfer(
                        owner, stack.type, where, destType, destination, now,
                        "AUTOMATED_TRANSFER:${stack.type.name}|FROM:$sourceType@$sourceWhere",
                    )
                }
            }
            for ((key, _) in nested) {
                logHopperTransfer(
                    key.first, key.second, where, destType, destination, now,
                    "AUTOMATED_TRANSFER:${stack.type.name}->${key.second.name}|FROM:$sourceType@$sourceWhere",
                )
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPickup(event: InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            val outerTracked = core.isTracked(stack.type)
            val nested = if (core.mightHoldItems(stack)) core.tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            val destination = runCatching { event.inventory.location }.getOrNull()
            val where = destinationKey(event.inventory, destination)
            val now = System.currentTimeMillis()
            val destType = event.inventory.type.name

            if (outerTracked) {
                core.ownershipManager.getOwner(stack)?.let { owner ->
                    logHopperTransfer(
                        owner, stack.type, where, destType, destination, now,
                        "AUTOMATED_PICKUP:${stack.type.name}",
                    )
                }
            }
            for ((key, _) in nested) {
                logHopperTransfer(
                    key.first, key.second, where, destType, destination, now,
                    "AUTOMATED_PICKUP:${stack.type.name}->${key.second.name}",
                )
            }
        }

        private fun logHopperTransfer(
            owner: UUID,
            material: Material,
            where: String,
            destType: String,
            destination: Location?,
            now: Long,
            notes: String,
        ) {
            val key = "$owner|${material.name}|$where"
            var shouldLog = false
            hopperTrail.compute(key) { _, last ->
                if (last != null && now - last < HOPPER_LOG_WINDOW_MS) {
                    last
                } else {
                    shouldLog = true
                    now
                }
            }
            if (!shouldLog) return
            if (hopperTrail.size > MAX_HOPPER_TRAIL_ENTRIES) {
                pruneHopperTrail(now)
                if (hopperTrail.size > MAX_HOPPER_TRAIL_ENTRIES) {
                    val iter = hopperTrail.entries.iterator()
                    var dropped = 0
                    val toDrop = hopperTrail.size - MAX_HOPPER_TRAIL_ENTRIES
                    while (iter.hasNext() && dropped < toDrop) {
                        iter.next()
                        iter.remove()
                        dropped++
                    }
                }
            }
            val meta = LedgerMetadata(notes = notes).withContainer(destType, destination)
            core.appendInformationalAsync(owner, LedgerAction.TRANSFER, material, meta)
        }
    }

    private companion object {
        const val HOPPER_LOG_WINDOW_MS = 60_000L
        const val MAX_HOPPER_TRAIL_ENTRIES = 10_000
    }
}
