package com.esmpfun.antidupe

import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.Block
import org.bukkit.block.DoubleChest
import org.bukkit.block.Jukebox
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.entity.Player
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.entity.Item
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockMultiPlaceEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * PaperMC/Paper#13586: a placement that overwrites other blocks (the last eye of ender fills
 * the portal middle) drops each block, and what was inside it, before the place event fires.
 * When any plugin cancels that event the blocks come back: containers on Paper still full, on
 * Spigot empty. Either way one tick later the world is put back as it was: every block holds
 * its items and nothing extra lies on the ground.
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

    // Vanilla can emit the drops before the cancellation event. Record their spawn block,
    // identity and exact stack for one tick. Proximity or age alone never proves a spill.
    internal data class Spawn<T>(val spot: SpotKey, val tick: Long, val stack: T, val roots: Boolean, val loose: Boolean = false) {
        fun matches(origin: SpotKey, at: Long, current: T, isRoots: Boolean): Boolean =
            roots == isRoots && tick == at && stack == current && if (roots) {
                spot.world == origin.world && kotlin.math.abs(spot.x - origin.x) +
                    kotlin.math.abs(spot.y - origin.y) + kotlin.math.abs(spot.z - origin.z) <= 1
            } else spot == origin

        /** Jukeboxes and lecterns let go of their item above themselves. */
        fun matchesInsert(origin: SpotKey, at: Long, current: T): Boolean =
            !roots && tick == at && stack == current && spot.world == origin.world &&
                spot.x == origin.x && spot.z == origin.z && spot.y - origin.y in 0..INSERT_LIFT
    }

    private fun belongs(spawn: Spawn<ItemStack>, origin: SpotKey, tick: Long, current: ItemStack, expected: Material): Boolean =
        if (isInsert(expected, current.type)) spawn.matchesInsert(origin, tick, current)
        else spawn.matches(origin, tick, current, expected == Material.ROOTED_DIRT)

    private val drops = ConcurrentHashMap<UUID, Spawn<ItemStack>>()
    private val spawnedEntities = ConcurrentHashMap<UUID, WeakReference<Item>>()
    private val denied = ConcurrentHashMap<SpotKey, Long>()
    private val guarded = ConcurrentHashMap.newKeySet<UUID>()
    private val logThrottle = KeyedThrottle(10_000L)
    private val alertThrottle = KeyedThrottle(30_000L)

    internal fun trackSpawnForTest(item: Item, spot: SpotKey, tick: Long, roots: Boolean, loose: Boolean = false) {
        val id = item.uniqueId
        drops[id] = Spawn(spot, tick, item.itemStack.clone(), roots, loose)
        spawnedEntities[id] = WeakReference(item)
    }

    internal fun collectSpilledCandidates(
        world: org.bukkit.World,
        box: BoundingBox,
        allowedIds: Set<UUID>
    ): List<Item> {
        val found = LinkedHashMap<UUID, Item>()
        for (entity in world.getNearbyEntities(box)) {
            if (entity is Item) found[entity.uniqueId] = entity
        }
        for (id in allowedIds) {
            if (found.containsKey(id)) continue
            val tracked = spawnedEntities[id]?.get() ?: continue
            if (!tracked.isValid || tracked.world != world) continue
            if (scheduler.isFolia && !scheduler.isOwnedByCurrentRegion(tracked)) continue
            found[id] = tracked
        }
        return found.values.toList()
    }

    private fun spotKey(loc: Location) = SpotKey(loc.world!!.name, loc.blockX, loc.blockY, loc.blockZ)

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSpawn(event: ItemSpawnEvent) {
        val item = event.entity
        if (item.thrower != null || !maySpill(item)) return
        val source = NmsStackMatcher.revertedDropSource() ?: return
        val roots = source == NmsStackMatcher.RevertedDropSource.HOE
        if (roots && item.itemStack.type != Material.HANGING_ROOTS) return
        val loc = event.location
        val id = item.uniqueId
        val spawn = Spawn(spotKey(loc), item.world.gameTime, item.itemStack.clone(), roots, source == NmsStackMatcher.RevertedDropSource.CONTENTS)
        drops[id] = spawn
        spawnedEntities[id] = WeakReference(item)
        if (!roots && denied[spawn.spot] == spawn.tick) guarded.add(id)
        scheduler.runAtLocationLater(loc, 2L, Runnable {
            drops.remove(id, spawn)
            spawnedEntities.remove(id)
            guarded.remove(id)
        })
    }

    // Reading the call stack costs too much to do for every item in a busy world, so only
    // spawns that one of the three known spills could produce are looked at.
    private val eyeUsedAt = ConcurrentHashMap<UUID, Long>()

    @EventHandler(priority = EventPriority.LOWEST)
    fun onEyeUse(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.item?.type != Material.ENDER_EYE) return
        val block = event.clickedBlock ?: return
        if (block.type == Material.END_PORTAL_FRAME) eyeUsedAt[block.world.uid] = block.world.gameTime
    }

    private fun maySpill(item: Item): Boolean {
        if (item.itemStack.type == Material.HANGING_ROOTS) return true
        val world = item.world
        if (eyeUsedAt[world.uid] == world.gameTime) return true
        // The dragon respawn rebuilds the exit portal and the obsidian pillars around it.
        if (world.environment != org.bukkit.World.Environment.THE_END) return false
        val loc = item.location
        return kotlin.math.abs(loc.blockX) <= END_REBUILD_RADIUS && kotlin.math.abs(loc.blockZ) <= END_REBUILD_RADIUS
    }

    private fun scheduleRestore(player: Player?, spot: Location, expected: Material) {
        val origin = spotKey(spot)
        val tick = spot.world!!.gameTime
        val roots = expected == Material.ROOTED_DIRT
        val candidates = drops.filterValues { belongs(it, origin, tick, it.stack, expected) }
        // Paper can fire BlockDestroyEvent before the actual spill. Observe only this
        // block during the rest of the tick, and still require a vanilla portal drop.
        if (candidates.isEmpty() && player != null) return
        if (ApiEvents.stepAside(Protection.REVERTED_PLACEMENT, player, spot, expected, "reverted-placement")) return
        if (player == null) denied[origin] = tick
        guarded.addAll(candidates.keys)
        frozen[origin] = tick
        scheduler.runAtLocationLater(spot, 1L, Runnable {
            try {
                val block = spot.block
                if (block.type != expected) return@Runnable
                val box = BoundingBox.of(block).expand(3.0)
                val trackedMap = if (player == null) drops else candidates
                val blocks = mutableSetOf<UUID>()
                val fresh = collectSpilledCandidates(block.world, box, trackedMap.keys).filter { item ->
                    val spawn = trackedMap[item.uniqueId] ?: return@filter false
                    if (!item.isValid || !belongs(spawn, origin, tick, item.itemStack, expected)) return@filter false
                    if (!drops.remove(item.uniqueId, spawn)) return@filter false
                    spawnedEntities.remove(item.uniqueId)
                    guarded.remove(item.uniqueId)
                    if (!spawn.loose) blocks.add(item.uniqueId)
                    true
                }
                if (fresh.isEmpty()) return@Runnable
                if (roots && player != null) removeRoots(player, spot, fresh)
                else if (!roots) restore(player, spot, fresh.toMutableList(), blocks)
            } finally {
                if (player == null) denied.remove(origin, tick)
                frozen.remove(origin, tick)
                guarded.removeAll(candidates.keys)
            }
        })
    }

    /**
     * Registers Paper's BlockDestroyEvent reflectively so Spigot keeps loading this class.
     * Covers Ender Dragon respawn overwriting containers placed on the End podium when cancelled.
     */
    fun registerPaperListeners(plugin: Plugin) {
        PaperCapabilities.registerBlockDestroyListener(
            plugin = plugin,
            listener = this,
            priority = EventPriority.MONITOR,
            ignoreCancelled = false,
            logger = logger
        ) { block, cancelled ->
            if (!cancelled) return@registerBlockDestroyListener
            if (NmsStackMatcher.revertedDropSource() == NmsStackMatcher.RevertedDropSource.BLOCK &&
                block.state is BlockInventoryHolder
            ) {
                scheduleRestore(null, block.location, block.type)
            }
        }
    }

    /** Blocks waiting to be checked against their spill; nobody may use, empty or break them until then. */
    private val frozen = ConcurrentHashMap<SpotKey, Long>()

    private fun isFrozen(inv: org.bukkit.inventory.Inventory): Boolean {
        if (frozen.isEmpty()) return false
        // A double chest reports the middle of its two halves as its location.
        val holder = inv.holder
        if (holder is DoubleChest) {
            return listOf(holder.leftSide, holder.rightSide).any { (it as? BlockInventoryHolder)?.block?.let(::isFrozen) == true }
        }
        val loc = try { inv.location } catch (_: Exception) { null } ?: return false
        return loc.world != null && frozen.containsKey(spotKey(loc))
    }

    private fun isFrozen(block: Block): Boolean = frozen.isNotEmpty() && frozen.containsKey(spotKey(block.location))

    internal fun freezeForTest(spot: SpotKey) { frozen[spot] = 0L }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFrozenBreak(event: BlockBreakEvent) {
        if (isFrozen(event.block)) event.isCancelled = true
    }

    // Shelves, bookshelves, pots, jukeboxes and lecterns hand items over without a menu.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onFrozenUse(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.clickedBlock?.let(::isFrozen) == true) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHopperMove(event: org.bukkit.event.inventory.InventoryMoveItemEvent) {
        if (isFrozen(event.source) || isFrozen(event.destination)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFrozenClick(event: org.bukkit.event.inventory.InventoryClickEvent) {
        if (isFrozen(event.view.topInventory)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onFrozenDrag(event: org.bukkit.event.inventory.InventoryDragEvent) {
        if (isFrozen(event.view.topInventory)) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHopperVacuum(event: InventoryPickupItemEvent) {
        if (event.item.uniqueId in guarded) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEntityPickup(event: EntityPickupItemEvent) {
        if (event.item.uniqueId in guarded) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onMerge(event: ItemMergeEvent) {
        if (event.entity.uniqueId in guarded || event.target.uniqueId in guarded) event.isCancelled = true
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlace(event: BlockPlaceEvent) {
        if ((!event.isCancelled && event.canBuild()) || drops.isEmpty()) return
        val replaced = if (event is BlockMultiPlaceEvent) event.replacedBlockStates else listOf(event.blockReplacedState)
        for (state in replaced) scheduleRestore(event.player, state.location, state.type)
    }

    internal fun restore(player: Player?, spot: Location, fresh: MutableList<Item>, blocks: Set<UUID>) {
        val block = spot.block
        val state = block.state
        var removed = 0
        var returned = 0

        for (item in fresh.filter { isInsert(block.type, it.itemStack.type) }) {
            fresh.remove(item)
            val inside = (state as? BlockInventoryHolder)?.inventory?.getItem(0)
            if (inside != null && !inside.type.isAir) {
                if (!inside.isSimilar(item.itemStack)) continue
                removed += item.itemStack.amount
                item.remove()
            } else if (state is Jukebox) {
                state.setRecord(item.itemStack.clone())
                if (!state.update(true, false)) continue
                returned += item.itemStack.amount
                item.remove()
            }
        }

        // The block itself is back, so what breaking it dropped is extra: the block, or an ore's gems.
        val holder = state as? BlockInventoryHolder
        for (item in fresh.filter { it.uniqueId in blocks && (holder == null || it.itemStack.type != block.type) }) {
            fresh.remove(item)
            removed += item.itemStack.amount
            item.remove()
        }
        if (holder == null) {
            if (removed > 0) report(player, block.type, spot, removed, returned)
            return
        }
        val inventory = blockInventoryOf(holder)

        // The dropped container item is a copy of the block that came back. On Spigot a shulker
        // box carries the contents inside it while the restored one is empty, so they move over.
        // A chest can itself contain chest items. Only the block drop can be the outer copy.
        val boxes = fresh.filter { it.uniqueId in blocks && it.itemStack.type == block.type }
        fresh.removeAll { it.uniqueId in blocks }
        boxes.singleOrNull()?.let { copy ->
            val stack = copy.itemStack
            // A chest or barrel item carries no contents unless it was saved with some.
            val inner = (stack.itemMeta as? BlockStateMeta)?.takeIf { it.hasBlockState() }
                ?.let { (it.blockState as? BlockInventoryHolder)?.inventory?.contents }
                ?.takeIf { slots -> slots.any { it != null && !it.type.isAir } }
            if (inner != null && !compatibleContents(inventory.contents.toList(), inner.toList())) {
                return@let
            }
            if (inventory.isEmpty) {
                inner?.forEachIndexed { slot, item ->
                    if (item != null && slot < inventory.size) {
                        inventory.setItem(slot, item)
                        returned += item.amount
                    }
                }
            }
            if (stack.amount <= 1) copy.remove() else copy.itemStack = stack.clone().apply { amount -= 1 }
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

    private fun removeRoots(player: Player, spot: Location, roots: List<Item>) {
        var removed = 0
        for (item in roots) {
            removed += item.itemStack.amount
            item.remove()
        }
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement", "roots")
        val chunkKey = "roots|${player.uniqueId}|${spot.world?.name}|${spot.blockX shr 4}|${spot.blockZ shr 4}"
        if (!logThrottle.allow(chunkKey)) return
        logger.warning("[DuperPrevention] ${player.name} used a hoe on rooted dirt where they may not build [reason=reverted_placement:roots], at " +
            "${spot.world?.name},${spot.blockX},${spot.blockY},${spot.blockZ}. The dirt came back, so the $removed " +
            "hanging roots it dropped were removed.")
    }

    internal fun report(player: Player?, type: Material, spot: Location, removed: Int, returned: Int) {
        val reason = if (player == null) "container_world" else "container"
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement", reason)
        val where = "${spot.world?.name},${spot.blockX},${spot.blockY},${spot.blockZ}"
        val chunk = "${spot.world?.name}|${spot.blockX shr 4}|${spot.blockZ shr 4}"
        val actorName = player?.name ?: "world"
        val actorId = player?.uniqueId ?: UUID(0L, 0L)
        val blockName = humanizeEnumName(type.name)
        val details = if (player == null) {
            "Blocked world change at $where would have copied a $blockName; $removed copied item(s) removed and $returned returned"
        } else {
            "Blocked placement at $where would have copied a $blockName; $removed copied item(s) removed and $returned returned"
        }
        if (logThrottle.allow("report|$actorId|$chunk")) {
            val lead = if (player == null) {
                "A blocked world change (such as an Ender Dragon respawn)"
            } else {
                "A blocked placement by ${player.name}"
            }
            logger.warning("[DuperPrevention] $lead would have copied a $blockName [reason=reverted_placement:$reason]" +
                " at $where. $removed copied item(s) were removed, $returned item(s) went back inside, and the" +
                " $blockName stays as it was.")
        }
        if (!alertThrottle.allow("$actorId|$chunk")) return
        alert(DupeAlert(
            type = AlertType.REVERTED_PLACEMENT,
            player = actorId,
            playerName = actorName,
            material = type,
            details = details,
            severity = Severity.MEDIUM,
            timestamp = System.currentTimeMillis(),
            messageKey = if (player == null) "alerts.reverted-placement-world" else "alerts.reverted-placement",
            placeholders = mapOf(
                "count" to "$removed",
                "returned" to "$returned",
                "material" to blockName,
                "where" to where,
                "reason" to reason
            )
        ))
    }

    companion object {
        private const val END_REBUILD_RADIUS = 64
        private const val INSERT_LIFT = 2

        internal fun isInsert(block: Material, item: Material): Boolean = when (block) {
            Material.JUKEBOX -> item.name.startsWith("MUSIC_DISC_")
            Material.LECTERN -> item == Material.WRITTEN_BOOK || item == Material.WRITABLE_BOOK
            else -> false
        }

        /** For a double chest, Chest.inventory returns both halves; blockInventory stays local. */
        internal fun blockInventoryOf(holder: BlockInventoryHolder): org.bukkit.inventory.Inventory =
            (holder as? org.bukkit.block.Chest)?.blockInventory ?: holder.inventory

        // A nonempty restored box must still contain exactly the dropped contents.
        // On Spigot the empty restored box can instead accept the original payload.
        internal fun <T> compatibleContents(restored: List<T?>, dropped: List<T?>): Boolean =
            restored == dropped || (restored.all { it == null } && dropped.size <= restored.size)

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
