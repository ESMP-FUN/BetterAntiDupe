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
import java.util.concurrent.atomic.LongAdder

/**
 * Automated container transfer handling (hoppers, droppers, hopper minecarts) and partial pickup
 * entity consumption recording when a hopper grabs a ground item.
 */
internal class HopperAutomationListener(private val core: LedgerFlowCore) {

    data class HopperDiagnostics(
        val mode: LedgerEventHandler.HopperMode,
        val trailSize: Int,
        val maxTrailEntries: Int,
        val logWindowSeconds: Long,
        val eventsSeen: Long,
        val eventsLogged: Long,
        val eventsSuppressedThrottle: Long,
        val eventsSuppressedEndpoint: Long,
        val eventsBlocked: Long,
        val topChunks: List<Pair<String, Long>>,
    )

    private val hopperTrail = ConcurrentHashMap<String, Long>()
    private val eventsSeen = LongAdder()
    private val eventsLogged = LongAdder()
    private val eventsSuppressedThrottle = LongAdder()
    private val eventsSuppressedEndpoint = LongAdder()
    private val eventsBlocked = LongAdder()
    private val chunkChatter = ConcurrentHashMap<String, LongAdder>()

    fun diagnostics(): HopperDiagnostics = HopperDiagnostics(
        mode = core.hopperMode,
        trailSize = hopperTrail.size,
        maxTrailEntries = core.maxHopperTrailEntries,
        logWindowSeconds = core.hopperLogWindowMs / 1000L,
        eventsSeen = eventsSeen.sum(),
        eventsLogged = eventsLogged.sum(),
        eventsSuppressedThrottle = eventsSuppressedThrottle.sum(),
        eventsSuppressedEndpoint = eventsSuppressedEndpoint.sum(),
        eventsBlocked = eventsBlocked.sum(),
        topChunks = chunkChatter.entries
            .map { it.key to it.value.sum() }
            .sortedByDescending { it.second }
            .take(5),
    )

    fun createPartialPickupHook(): Listener = HopperPartialPickupListener()

    fun createModeListener(): Listener? = when (core.hopperMode) {
        LedgerEventHandler.HopperMode.OFF -> null
        LedgerEventHandler.HopperMode.BLOCK -> HopperBlockListener(shulkersOnly = false)
        LedgerEventHandler.HopperMode.BLOCK_SHULKERS -> HopperBlockListener(shulkersOnly = true)
        LedgerEventHandler.HopperMode.LOG -> HopperLogListener(endpointsOnly = false)
        LedgerEventHandler.HopperMode.LOG_ENDPOINTS -> HopperLogListener(endpointsOnly = true)
    }

    fun pruneHopperTrail(now: Long = System.currentTimeMillis()) {
        val cutoff = now - (core.hopperLogWindowMs * 2)
        hopperTrail.entries.removeIf { it.value < cutoff }
    }

    internal fun trailSizeForTest(): Int = hopperTrail.size

    private fun recordChunkChatter(loc: Location?) {
        val world = loc?.world?.name ?: return
        val key = "$world:${loc.blockX shr 4},${loc.blockZ shr 4}"
        chunkChatter[key]?.let {
            it.increment()
            return
        }
        if (chunkChatter.size < MAX_CHATTER_CHUNKS) {
            chunkChatter.computeIfAbsent(key) { LongAdder() }.increment()
        }
    }

    private fun isSameChunk(a: Location?, b: Location?): Boolean {
        if (a == null || b == null) return false
        val wa = a.world?.name ?: return false
        val wb = b.world?.name ?: return false
        return wa == wb && (a.blockX shr 4) == (b.blockX shr 4) && (a.blockZ shr 4) == (b.blockZ shr 4)
    }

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

    private inner class HopperBlockListener(private val shulkersOnly: Boolean) : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onMove(event: InventoryMoveItemEvent) {
            if (event.source.type == InventoryType.JUKEBOX || event.destination.type == InventoryType.JUKEBOX) return
            val item = event.item
            if (shulkersOnly && !core.mightHoldItems(item)) return
            if (!core.isTracked(item.type) && (!core.mightHoldItems(item) || core.containedTracked(item).isEmpty())) return
            eventsSeen.increment()
            eventsBlocked.increment()
            event.isCancelled = true
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onPickup(event: InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            if (shulkersOnly && !core.mightHoldItems(stack)) return
            if (!core.isTracked(stack.type) && (!core.mightHoldItems(stack) || core.containedTracked(stack).isEmpty())) return
            eventsSeen.increment()
            eventsBlocked.increment()
            event.isCancelled = true
        }
    }

    private inner class HopperLogListener(private val endpointsOnly: Boolean) : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onMove(event: InventoryMoveItemEvent) {
            val stack = event.item
            val outerTracked = core.isTracked(stack.type)
            val nested = if (core.mightHoldItems(stack)) core.tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            eventsSeen.increment()
            val sourceLoc = runCatching { event.source.location }.getOrNull()
            val destination = runCatching { event.destination.location }.getOrNull()
            val sourceType = event.source.type
            val destType = event.destination.type
            if (endpointsOnly && sourceType == InventoryType.HOPPER && destType == InventoryType.HOPPER && isSameChunk(sourceLoc, destination)) {
                eventsSuppressedEndpoint.increment()
                return
            }

            val sourceWhere = destinationKey(event.source, sourceLoc)
            val where = destinationKey(event.destination, destination)
            val now = System.currentTimeMillis()
            val destTypeName = destType.name
            recordChunkChatter(destination)

            if (outerTracked) {
                core.ownershipManager.getOwner(stack)?.let { owner ->
                    logHopperTransfer(
                        owner, stack.type, where, destTypeName, destination, now,
                        "AUTOMATED_TRANSFER:${stack.type.name}|FROM:${sourceType.name}@$sourceWhere",
                    )
                }
            }
            for ((key, _) in nested) {
                logHopperTransfer(
                    key.first, key.second, where, destTypeName, destination, now,
                    "AUTOMATED_TRANSFER:${stack.type.name}->${key.second.name}|FROM:${sourceType.name}@$sourceWhere",
                )
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPickup(event: InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            val outerTracked = core.isTracked(stack.type)
            val nested = if (core.mightHoldItems(stack)) core.tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            eventsSeen.increment()
            val destination = runCatching { event.inventory.location }.getOrNull()
            val where = destinationKey(event.inventory, destination)
            val now = System.currentTimeMillis()
            val destType = event.inventory.type.name
            recordChunkChatter(destination)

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
                if (last != null && now - last < core.hopperLogWindowMs) {
                    last
                } else {
                    shouldLog = true
                    now
                }
            }
            if (!shouldLog) {
                eventsSuppressedThrottle.increment()
                return
            }
            if (hopperTrail.size > core.maxHopperTrailEntries) {
                pruneHopperTrail(now)
                if (hopperTrail.size > core.maxHopperTrailEntries) {
                    val iter = hopperTrail.entries.iterator()
                    var dropped = 0
                    val toDrop = hopperTrail.size - core.maxHopperTrailEntries
                    while (iter.hasNext() && dropped < toDrop) {
                        iter.next()
                        iter.remove()
                        dropped++
                    }
                }
            }
            eventsLogged.increment()
            val meta = LedgerMetadata(notes = notes).withContainer(destType, destination)
            core.appendInformationalAsync(owner, LedgerAction.TRANSFER, material, meta)
        }
    }

    private companion object {
        const val MAX_CHATTER_CHUNKS = 256
    }
}
