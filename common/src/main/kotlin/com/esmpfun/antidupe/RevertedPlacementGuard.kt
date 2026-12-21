package com.esmpfun.antidupe

import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.inventory.BlockInventoryHolder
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
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.inventory.InventoryPickupItemEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import java.lang.ref.WeakReference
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

    // Vanilla can emit the drops before the cancellation event. Record their spawn block,
    // identity and exact stack for one tick. Proximity or age alone never proves a spill.
    internal data class Spawn<T>(val spot: SpotKey, val tick: Long, val stack: T, val roots: Boolean, val loose: Boolean = false) {
        fun matches(origin: SpotKey, at: Long, current: T, isRoots: Boolean): Boolean =
            roots == isRoots && tick == at && stack == current && if (roots) {
                spot.world == origin.world && kotlin.math.abs(spot.x - origin.x) +
                    kotlin.math.abs(spot.y - origin.y) + kotlin.math.abs(spot.z - origin.z) <= 1
            } else spot == origin
    }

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
        val source = dropSource() ?: return
        val roots = source == Source.HOE
        if (roots && item.itemStack.type != Material.HANGING_ROOTS) return
        val loc = event.location
        val id = item.uniqueId
        val spawn = Spawn(spotKey(loc), item.world.gameTime, item.itemStack.clone(), roots, source == Source.CONTENTS)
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
    fun onEyeUse(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return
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
        val candidates = drops.filterValues { it.matches(origin, tick, it.stack, roots) }
        // Paper can fire BlockDestroyEvent before the actual spill. Observe only this
        // block during the rest of the tick, and still require a vanilla portal drop.
        if (candidates.isEmpty() && player != null) return
        if (ApiEvents.stepAside(Protection.REVERTED_PLACEMENT, player, spot)) return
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
                    if (!item.isValid || !spawn.matches(origin, tick, item.itemStack, roots)) return@filter false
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
            if (dropSource() == Source.BLOCK && block.state is BlockInventoryHolder) scheduleRestore(null, block.location, block.type)
        }
        try {
            plugin.server.pluginManager.registerEvent(eventClass, this, EventPriority.MONITOR, executor, plugin, false)
        } catch (e: Throwable) {
            logger.fine("[DuperPrevention] Could not listen to BlockDestroyEvent: ${e.message}")
        }
    }

    /** Blocks waiting to be checked against their spill; nothing may move items in or out until then. */
    private val frozen = ConcurrentHashMap<SpotKey, Long>()

    private fun isFrozen(inv: org.bukkit.inventory.Inventory): Boolean {
        if (frozen.isEmpty()) return false
        val loc = try { inv.location } catch (_: Exception) { null } ?: return false
        return loc.world != null && frozen.containsKey(spotKey(loc))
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

    private fun restore(player: Player?, spot: Location, fresh: MutableList<Item>, blocks: Set<UUID>) {
        val block = spot.block
        val restored = block.state as? BlockInventoryHolder ?: return
        val inventory = blockInventoryOf(restored)
        var removed = 0
        var returned = 0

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
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement")
        val chunkKey = "roots|${player.uniqueId}|${spot.world?.name}|${spot.blockX shr 4}|${spot.blockZ shr 4}"
        if (!logThrottle.allow(chunkKey)) return
        logger.warning("[DuperPrevention] ${player.name} used a hoe on rooted dirt where they may not build, at " +
            "${spot.world?.name},${spot.blockX},${spot.blockY},${spot.blockZ}. The dirt came back, so the $removed " +
            "hanging roots it dropped were removed.")
    }

    internal fun report(player: Player?, type: Material, spot: Location, removed: Int, returned: Int) {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("reverted_placement")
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
            logger.warning("[DuperPrevention] $lead would have copied a $blockName" +
                " at $where. $removed copied item(s) were removed, $returned item(s) went back inside, and the" +
                " $blockName keeps its contents.")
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
                "where" to where
            )
        ))
    }

    companion object {
        private const val END_REBUILD_RADIUS = 64

        /** For a double chest, Chest.inventory returns both halves; blockInventory stays local. */
        internal fun blockInventoryOf(holder: BlockInventoryHolder): org.bukkit.inventory.Inventory =
            (holder as? org.bukkit.block.Chest)?.blockInventory ?: holder.inventory

        // A nonempty restored box must still contain exactly the dropped contents.
        // On Spigot the empty restored box can instead accept the original payload.
        internal fun <T> compatibleContents(restored: List<T?>, dropped: List<T?>): Boolean =
            restored == dropped || (restored.all { it == null } && dropped.size <= restored.size)

        private val walker = StackWalker.getInstance()
        private val HOES = setOf("HoeItem", "ItemHoe")
        private val PORTAL_SOURCES = setOf("EnderEyeItem", "ItemEnderEye", "EndDragonFight",
            "EnderDragonBattle", "DragonRespawnAnimation", "EnumDragonRespawn", "EndPodiumFeature")

        private enum class Source { HOE, BLOCK, CONTENTS }

        // The vanilla drop path distinguishes contents from the block itself. Exclude
        // plugin-created items even when a plugin runs inside a portal event.
        private fun dropSource(): Source? = walker.walk { frames ->
            var loose = false
            for (frame in frames) {
                val name = frame.className
                if (name.startsWith("net.minecraft.")) {
                    val type = name.substringAfterLast('.').substringBefore('$')
                    when {
                        type == "Containers" || type == "InventoryUtils" -> loose = true
                        type in HOES -> return@walk Source.HOE
                        type in PORTAL_SOURCES -> return@walk if (loose) Source.CONTENTS else Source.BLOCK
                        type == "MinecraftServer" -> return@walk null
                    }
                } else if (name.startsWith("org.bukkit.craftbukkit.") &&
                    (frame.methodName.startsWith("dropItem") || frame.methodName.startsWith("spawn"))) return@walk null
            }
            null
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
