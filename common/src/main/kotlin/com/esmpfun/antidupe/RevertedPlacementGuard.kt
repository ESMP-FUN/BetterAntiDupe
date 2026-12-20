package com.esmpfun.antidupe

import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Container
import org.bukkit.entity.Player
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.entity.Item
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * PaperMC/Paper#13586: a placement that overwrites a container (the last eye of ender fills
 * the portal middle) drops the container's contents, and a copy of the container itself, before
 * the place event fires. When any plugin cancels that event the container comes back: on Paper
 * still full, on Spigot empty. Either way one tick later the world is put back as it was: the
 * container holds its items and nothing extra lies on the ground.
 *
 * PaperMC/Paper#13536 is the same leak for a hoe on rooted dirt: the hanging roots drop before
 * the event, the dirt comes back, and the roots stay on the ground, as often as the player clicks.
 */
class RevertedPlacementGuard(
    private val scheduler: PlatformScheduler,
    private val logger: Logger,
    private val alert: (DupeAlert) -> Unit
) : Listener {

    data class SpotKey(val world: String, val x: Int, val y: Int, val z: Int)

    private val guardedSpots = ConcurrentHashMap<SpotKey, Long>()

    private fun spotKey(loc: Location): SpotKey? {
        val world = loc.world ?: return null
        return SpotKey(world.name, loc.blockX, loc.blockY, loc.blockZ)
    }

    private fun markSpot(loc: Location): SpotKey? {
        val key = spotKey(loc) ?: return null
        val now = System.currentTimeMillis()
        if (guardedSpots.size > 256) guardedSpots.values.removeIf { it < now }
        guardedSpots[key] = now + GUARD_TTL_MS
        return key
    }

    private fun isNearGuardedSpot(loc: Location): Boolean {
        if (guardedSpots.isEmpty()) return false
        val world = loc.world?.name ?: return false
        val now = System.currentTimeMillis()
        val iter = guardedSpots.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (entry.value < now) { iter.remove(); continue }
            if (isNearSpot(entry.key, world, loc.x, loc.y, loc.z)) return true
        }
        return false
    }

    /**
     * Registers Paper's BlockDestroyEvent reflectively so Spigot keeps loading this class.
     * Covers Ender Dragon respawn overwriting containers placed on the End podium when cancelled.
     */
    fun registerPaperListeners(plugin: Plugin) {
        val eventClass = try {
            Class.forName("com.destroystokyo.paper.event.block.BlockDestroyEvent").asSubclass(Event::class.java)
        } catch (_: ClassNotFoundException) {
            return
        }
        val getBlock = try { eventClass.getMethod("getBlock") } catch (_: NoSuchMethodException) { return }
        val executor = EventExecutor { _, event ->
            if (!eventClass.isInstance(event)) return@EventExecutor
            if ((event as? Cancellable)?.isCancelled != true) return@EventExecutor
            val block = try { getBlock.invoke(event) as? org.bukkit.block.Block } catch (_: Exception) { null } ?: return@EventExecutor
            val spot = block.location
            val key = markSpot(spot)
            scheduler.runAtLocationLater(spot, 1L, Runnable {
                try {
                    restore(null, spot)
                } finally {
                    if (key != null) guardedSpots.remove(key)
                }
            })
        }
        try {
            plugin.server.pluginManager.registerEvent(eventClass, this, EventPriority.MONITOR, executor, plugin, false)
        } catch (e: Throwable) {
            logger.fine("[DuperPrevention] Could not listen to BlockDestroyEvent: ${e.message}")
        }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHopperVacuum(event: InventoryPickupItemEvent) {
        if (guardedSpots.isEmpty()) return
        val item = event.item
        if (item.ticksLived <= 2 && isNearGuardedSpot(item.location)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEntityPickup(event: EntityPickupItemEvent) {
        if (guardedSpots.isEmpty()) return
        val item = event.item
        if (item.ticksLived <= 2 && isNearGuardedSpot(item.location)) event.isCancelled = true
    }

    // MONITOR and not ignoreCancelled: only a cancelled or refused placement is reverted.
    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlace(event: BlockPlaceEvent) {
        if (!event.isCancelled && event.canBuild()) return
        val replaced = if (event is BlockMultiPlaceEvent) event.replacedBlockStates else listOf(event.blockReplacedState)
        // Spigot's saved copy of a replaced chest is a plain block state, not a container, so
        // every replaced spot is checked once the real block is back.
        val player = event.player
        // The container is restored after this event returns. Run on each spot's own region thread.
        for (state in replaced) {
            val spot = state.location
            val key = markSpot(spot)
            val isRoots = state.type == Material.ROOTED_DIRT
            val fix = Runnable {
                try {
                    if (isRoots) removeRoots(player, spot) else restore(player, spot)
                } finally {
                    if (key != null) guardedSpots.remove(key)
                }
            }
            scheduler.runAtLocationLater(spot, 1L, fix)
        }
    }

    private fun restore(player: Player?, spot: Location) {
        val block = spot.block
        val restored = block.state as? Container ?: return
        val box = BoundingBox.of(block).expand(1.5)
        val fresh = block.world.getNearbyEntities(box) { it is Item && it.isValid && it.ticksLived <= 2 }
            .map { it as Item }.toMutableList()
        if (fresh.isEmpty()) return
        if (ApiEvents.stepAside(Protection.REVERTED_PLACEMENT, player, spot)) return
        val inventory = restored.inventory
        var removed = 0
        var returned = 0

        // The dropped container item is a copy of the block that came back. On Spigot a shulker
        // box carries the contents inside it while the restored one is empty, so they move over.
        fresh.firstOrNull { it.itemStack.type == block.type }?.let { copy ->
            val stack = copy.itemStack
            if (inventory.isEmpty) {
                val inner = ((stack.itemMeta as? BlockStateMeta)?.blockState as? Container)?.inventory?.contents
                inner?.forEachIndexed { slot, item ->
                    if (item != null && slot < inventory.size) {
                        inventory.setItem(slot, item)
                        returned += item.amount
                    }
                }
            }
            if (stack.amount <= 1) copy.remove() else copy.itemStack = stack.clone().apply { amount -= 1 }
            fresh.remove(copy)
            removed++
        }

        if (inventory.isEmpty) {
            // Spigot: the loose drops are the only copy of the contents, so they go back in.
            for (item in fresh) {
                val left = inventory.addItem(item.itemStack.clone())
                val kept = left.values.sumOf { it.amount }
                returned += item.itemStack.amount - kept
                if (kept == 0) item.remove() else item.itemStack = left.values.first()
            }
        } else {
            // Paper: the container is full again, so loose drops matching it are copies.
            val expected = inventory.contents.filterNotNull().filter { !it.type.isAir }.map { it.clone() }
            val stacks = fresh.map { it.itemStack }
            val take = copiesToRemove(expected, stacks, { it.amount }, { a, b -> a.isSimilar(b) })
            for ((i, item) in fresh.withIndex()) {
                val n = take[i]
                if (n <= 0) continue
                if (n >= stacks[i].amount) item.remove() else item.itemStack = stacks[i].clone().apply { amount -= n }
                removed += n
            }
        }
        if (removed > 0 || returned > 0) report(player, block.type, spot, removed, returned)
    }

    private fun removeRoots(player: Player, spot: Location) {
        val block = spot.block
        if (block.type != Material.ROOTED_DIRT) return
        // The roots pop out of whichever face was clicked, half a block or so beyond it.
        val box = BoundingBox.of(block).expand(1.0)
        val roots = block.world.getNearbyEntities(box) {
            it is Item && it.isValid && it.ticksLived <= 2 && it.itemStack.type == Material.HANGING_ROOTS
        }
        if (roots.isEmpty()) return
        if (ApiEvents.stepAside(Protection.REVERTED_PLACEMENT, player, spot)) return
        var removed = 0
        for (item in roots) {
            removed += (item as Item).itemStack.amount
            item.remove()
        }
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement")
        val now = System.currentTimeMillis()
        val prev = lastRootsLogAt.get()
        if (now - prev < 10_000 || !lastRootsLogAt.compareAndSet(prev, now)) return
        logger.warning("[DuperPrevention] ${player.name} used a hoe on rooted dirt where they may not build, at " +
            "${spot.world?.name},${spot.blockX},${spot.blockY},${spot.blockZ}. The dirt came back, so the $removed " +
            "hanging roots it dropped were removed.")
    }

    // Each click repeats it, so one console line per 10 seconds is plenty.
    private val lastRootsLogAt = java.util.concurrent.atomic.AtomicLong(0)

    private fun report(player: Player?, type: Material, spot: Location, removed: Int, returned: Int) {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement")
        val where = "${spot.world?.name},${spot.blockX},${spot.blockY},${spot.blockZ}"
        val actorName = player?.name ?: "world"
        val actorId = player?.uniqueId ?: UUID(0L, 0L)
        logger.warning("[DuperPrevention] A blocked placement by $actorName would have copied a ${type.name}" +
            " at $where. $removed copied item(s) were removed, $returned item(s) went back inside, and the" +
            " ${type.name} keeps its contents.")
        alert(DupeAlert(
            type = AlertType.REVERTED_PLACEMENT,
            player = actorId,
            playerName = actorName,
            material = type,
            details = "Blocked placement at $where would have copied a ${type.name}; $removed copied item(s) removed",
            severity = Severity.MEDIUM,
            timestamp = System.currentTimeMillis(),
            messageKey = "alerts.reverted-placement",
            placeholders = mapOf("count" to "$removed", "material" to type.name, "where" to where)
        ))
    }

    companion object {
        private const val GUARD_TTL_MS = 250L

        /** True when [x],[y],[z] in [world] is within 1.5 blocks of the guarded block center. */
        fun isNearSpot(spot: SpotKey, world: String, x: Double, y: Double, z: Double): Boolean {
            if (spot.world != world) return false
            val dx = kotlin.math.abs(x - (spot.x + 0.5))
            val dy = kotlin.math.abs(y - (spot.y + 0.5))
            val dz = kotlin.math.abs(z - (spot.z + 0.5))
            return dx <= 2.0 && dy <= 2.0 && dz <= 2.0 && (dx + dy + dz) <= 3.5
        }
        /**
         * How much of each dropped stack is a copy of [expected]. Drops are split into random
         * piles, so amounts are matched across piles rather than stack for stack.
         */
        fun <T> copiesToRemove(
            expected: List<T>, dropped: List<T>, amountOf: (T) -> Int, same: (T, T) -> Boolean,
            left: IntArray = expected.map { amountOf(it) }.toIntArray()
        ): IntArray {
            val out = IntArray(dropped.size)
            for ((i, d) in dropped.withIndex()) {
                var need = amountOf(d)
                for ((j, e) in expected.withIndex()) {
                    if (need == 0) break
                    if (left[j] == 0 || !same(e, d)) continue
                    val n = minOf(need, left[j])
                    left[j] -= n
                    need -= n
                    out[i] += n
                }
            }
            return out
        }
    }
}
