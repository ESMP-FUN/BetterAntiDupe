package com.esmpfun.antidupe

import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.block.DoubleChest
import org.bukkit.block.data.type.Tripwire
import org.bukkit.entity.Entity
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntityTeleportEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.Merchant
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.platform.PlatformScheduler

/**
 * Blocks the classic block-duplication contraptions (rail, carpet, TNT and gravity dupers) at
 * the mechanic level.
 *
 * These duplicate blocks in the world, not inventory items: a piston dislodges a fragile
 * attached block in the same tick it moves its support, and the update order leaves both the
 * block and a dropped item. No inventory event fires, so the ledger only ever sees the later
 * pickup surplus; cancelling the piston movement removes the exploit at its root.
 *
 * Rails and carpets are never stopped that way: the piston keeps running and the duplicate is
 * deleted as it drops instead. The rail or carpet in a TNT duper is only there to deliver a block
 * update, and duped TNT arrives as an entity rather than a dropped item, so TNT dupers are still
 * stopped at the piston that moves the TNT. On Paper with piston duplication off no drop is a
 * copy, so none is removed.
 *
 * The cost, documented in config.yml: while TNT dupers are blocked, a piston can no longer move a
 * TNT block, and falling blocks can no longer travel through portals.
 */
class DuperPreventionListener(
    private val preventRail: Boolean,
    private val preventCarpet: Boolean,
    private val preventGravity: Boolean,
    private val preventTnt: Boolean,
    private val preventContainerDesync: Boolean,
    private val scheduler: PlatformScheduler,
    private val logger: Logger,
    /** False on Paper with piston duplication off: then every rail or carpet drop is the only one. */
    private val pistonDuping: Boolean = true,
    private val preventString: Boolean = true
) : Listener {

    private data class ChunkKey(val worldId: UUID, val x: Int, val z: Int)

    // Contraptions clock dupers several times a second, so each kind and chunk gets one line per 10s.
    // The counter is still bumped every time; only the log is throttled.
    private val logThrottle = KeyedThrottle(10_000L)
    private val playerOpenChunks = ConcurrentHashMap<UUID, Set<ChunkKey>>()
    private val chunkViewers = ConcurrentHashMap<ChunkKey, MutableSet<UUID>>()

    internal enum class BlockVector(
        val label: String,
        val counterKey: String,
        val reasonKey: String,
        val protection: Protection
    ) {
        RAIL("rail duper", "rail", "piston_drop", Protection.RAIL_DUPER),
        CARPET("carpet duper", "carpet", "piston_drop", Protection.CARPET_DUPER),
        TNT("TNT duper", "tnt", "piston_move", Protection.TNT_DUPER),
        STRING("string duper", "string", "liquid_flow", Protection.STRING_DUPER)
    }

    internal enum class DesyncReason(val key: String, val label: String) {
        BROKEN("broken", "broken"),
        EXPLODED("exploded", "exploded"),
        PUSHED("pushed", "pushed"),
        PULLED("pulled", "pulled"),
        CHANGED("changed", "changed"),
        REPLACED("replaced", "replaced"),
        DESTROYED("destroyed", "destroyed"),
        CHUNK_UNLOAD("chunk_unload", "chunk unload"),
        TELEPORT("teleport", "teleport"),
        WORLD_CHANGE("world_change", "world change"),
        ENTITY_DEATH("entity_death", "death"),
        ENTITY_DESTROY("entity_destroy", "destroy"),
        ENTITY_PORTAL("entity_portal", "portal travel"),
        ENTITY_TELEPORT("entity_teleport", "teleport"),
        ENTITY_REMOVAL("entity_removal", "removal"),
        ENTITY_TRANSFORM("entity_transform", "transformation"),
        ENTITY_CHUNK_UNLOAD("entity_chunk_unload", "chunk unload")
    }

    private fun logBlocked(vector: BlockVector, block: Block, action: String = "Cancelled piston movement") {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock(vector.counterKey, vector.reasonKey)
        if (!logThrottle.allow("${vector.counterKey}|${block.world.name}|${block.x shr 4}|${block.z shr 4}")) return
        logger.info("[DuperPrevention] $action (${vector.label}) [reason=${vector.counterKey}:${vector.reasonKey}] at " +
            "${block.world.name},${block.x},${block.y},${block.z}")
    }

    private fun isCarpet(m: Material) = m.name.endsWith("_CARPET")

    private fun isSlimeLike(m: Material) = m == Material.SLIME_BLOCK || m == Material.HONEY_BLOCK

    private fun railCarpetVector(type: Material): BlockVector? = when {
        preventRail && Tag.RAILS.isTagged(type) -> BlockVector.RAIL
        preventCarpet && isCarpet(type) -> BlockVector.CARPET
        else -> null
    }

    // Beyond the "on top" case checked for every block: in the observer-driven slime-drag duper
    // the carpet sits beside or beneath the slime column, never on a pushed block.
    private val slimeDragFaces = arrayOf(
        BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    )

    // Positions where a piston just moved a rail or carpet, and the moment that mark expires.
    // The duplicate item appears a couple of ticks after the piston event, once the moving block
    // finishes and the game destroys what could not survive the trip.
    private val dropSuppressUntil = ConcurrentHashMap<String, Long>()

    private fun keyOf(world: String, x: Int, y: Int, z: Int) = "$world|$x|$y|$z"

    private inline fun forEachFragile(moved: List<Block>, vector: (Material) -> BlockVector?, action: (Block) -> Unit) {
        for (block in moved) {
            val above = block.getRelative(BlockFace.UP)
            if (vector(above.type) != null) action(above)
            if (isSlimeLike(block.type)) {
                for (face in slimeDragFaces) {
                    val neighbor = block.getRelative(face)
                    if (vector(neighbor.type) != null) action(neighbor)
                }
            }
        }
    }

    private fun markDrops(moved: List<Block>, headBlock: Block?) {
        val vector = ::railCarpetVector
        if (!pistonDuping || (!preventRail && !preventCarpet)) return
        val now = System.currentTimeMillis()
        if (dropSuppressUntil.size > 512) dropSuppressUntil.values.removeIf { it < now }
        val expiry = now + 500
        fun mark(b: Block) { dropSuppressUntil[keyOf(b.world.name, b.x, b.y, b.z)] = expiry }
        forEachFragile(moved, vector) { mark(it) }
        if (headBlock != null && vector(headBlock.type) != null) mark(headBlock)
    }

    private fun dupeVector(moved: List<Block>): Pair<BlockVector, Block>? {
        if (!preventTnt) return null
        val tnt = moved.firstOrNull { it.type == Material.TNT } ?: return null
        return BlockVector.TNT to tnt
    }

    /**
     * Deletes the duplicate rail or carpet on its way out of a piston that was deliberately left
     * running. Only fires while a mark from that piston is still fresh, so breaking a rail by
     * hand is untouched.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onItemSpawn(event: ItemSpawnEvent) {
        if (dropSuppressUntil.isEmpty()) return
        // Something a player threw is not a piston pop.
        if (event.entity.thrower != null) return
        val type = event.entity.itemStack.type
        val vector = railCarpetVector(type) ?: return
        val block = event.location.block
        val now = System.currentTimeMillis()
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
            val until = dropSuppressUntil[keyOf(block.world.name, block.x + dx, block.y + dy, block.z + dz)]
            if (until == null || until < now) continue
            if (ApiEvents.stepAside(vector.protection, null, event.location, type, "duplicated-drop")) return
            event.isCancelled = true
            logBlocked(vector, block, "Removed duplicated drop")
            return
        }
    }

    // LOWEST so the cancellation is visible to every other plugin's handler.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        val (vector, tnt) = dupeVector(event.blocks) ?: return
        if (ApiEvents.stepAside(vector.protection, null, tnt.location, tnt.type, "piston-extend")) return
        event.isCancelled = true
        logBlocked(vector, tnt)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        val (vector, tnt) = dupeVector(event.blocks) ?: return
        if (ApiEvents.stepAside(vector.protection, null, tnt.location, tnt.type, "piston-retract")) return
        event.isCancelled = true
        logBlocked(vector, tnt)
    }

    private val horizontalFaces = arrayOf(
        BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    )

    internal fun isStringDuperTarget(block: Block): Boolean {
        if (block.type != Material.TRIPWIRE) return false
        val data = block.blockData as? Tripwire ?: return false
        if (data.isDisarmed) return true
        if (!data.isAttached) return false
        return horizontalFaces.any { face ->
            val neighbor = block.getRelative(face)
            neighbor.type == Material.TRIPWIRE && (neighbor.blockData as? Tripwire)?.isDisarmed == true
        }
    }

    /** Stops the 1.21-1.21.1 disarmed tripwire water-flow string duper. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockFromTo(event: BlockFromToEvent) {
        if (!preventString) return
        val to = event.toBlock
        if (!isStringDuperTarget(to)) return
        if (ApiEvents.stepAside(BlockVector.STRING.protection, null, to.location, to.type, "liquid-flow")) return
        event.isCancelled = true
        logBlocked(BlockVector.STRING, to, "Cancelled liquid flow into disarmed tripwire")
    }

    // Marked only once the move really happens, so a piston another plugin stopped leaves no mark.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtendDone(event: BlockPistonExtendEvent) {
        markDrops(event.blocks, null)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetractDone(event: BlockPistonRetractEvent) {
        // Rail or carpet on the piston arm: it sits on the head block, which never appears in
        // event.blocks, and a plain retract moves nothing at all, yet pulling the arm back is
        // exactly what dislodges and dupes it.
        // getDirection() is the pull direction while a sticky piston drags a block, which points
        // away from the head, so the head is found from the way the piston faces.
        val facing = (event.block.blockData as? org.bukkit.block.data.Directional)?.facing ?: event.direction
        markDrops(event.blocks, event.block.getRelative(facing).getRelative(BlockFace.UP))
    }

    /**
     * "Removed container GUI reference" family: a shulker box or chest GUI kept open while the
     * block is destroyed still hands out items, and the dropped box keeps its contents too. The
     * phantom takes are recorded as legitimate CONTAINER_TAKE ledger credits, so reconciliation
     * cannot see this one. Closing the viewers removes the phantom reference; a legitimately
     * open GUI just closes and loses nothing.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onContainerBreak(event: BlockBreakEvent) {
        if (!preventContainerDesync) return
        closeViewersOf(event.block, DesyncReason.BROKEN)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        if (!preventContainerDesync) return
        for (block in event.blockList()) closeViewersOf(block, DesyncReason.EXPLODED)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        if (!preventContainerDesync) return
        for (block in event.blockList()) closeViewersOf(block, DesyncReason.EXPLODED)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtendDesync(event: BlockPistonExtendEvent) {
        if (!preventContainerDesync) return
        for (block in event.blocks) closeViewersOf(block, DesyncReason.PUSHED)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetractDesync(event: BlockPistonRetractEvent) {
        if (!preventContainerDesync) return
        for (block in event.blocks) closeViewersOf(block, DesyncReason.PULLED)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        if (!preventContainerDesync) return
        closeViewersOf(event.block, DesyncReason.CHANGED)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDeath(event: EntityDeathEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, DesyncReason.ENTITY_DEATH)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleDestroy(event: VehicleDestroyEvent) {
        if (!preventContainerDesync) return
        val holder = event.vehicle as? InventoryHolder ?: return
        closeEntityViewers(event.vehicle, holder, DesyncReason.ENTITY_DESTROY)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityPortalDesync(event: EntityPortalEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, DesyncReason.ENTITY_PORTAL)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityTeleport(event: EntityTeleportEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, DesyncReason.ENTITY_TELEPORT)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onEntityRemove(event: EntityRemoveEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, DesyncReason.ENTITY_REMOVAL)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityTransform(event: EntityTransformEvent) {
        if (!preventContainerDesync) return
        val entity = event.entity
        (entity as? InventoryHolder)?.let { closeEntityViewers(entity, it, DesyncReason.ENTITY_TRANSFORM) }
        val trader = (entity as? Merchant)?.trader ?: return
        closeSingleEntityViewer(trader, entity, DesyncReason.ENTITY_TRANSFORM)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlaceDesync(event: BlockPlaceEvent) {
        if (!preventContainerDesync) return
        val replaced = event.blockReplacedState as? BlockInventoryHolder ?: return
        closeViewersOfHolder(event.block, replaced, DesyncReason.REPLACED)
    }

    /** Reflectively listens for Paper's BlockDestroyEvent so Spigot keeps loading this class. */
    fun registerPaperListeners(plugin: Plugin) {
        PaperCapabilities.registerBlockDestroyListener(
            plugin = plugin,
            listener = this,
            priority = EventPriority.MONITOR,
            ignoreCancelled = true,
            logger = logger
        ) { block, _ ->
            if (preventContainerDesync) closeViewersOf(block, DesyncReason.DESTROYED)
        }
    }

    /** With nothing open, the top inventory is the player's own crafting grid, which sits nowhere. */
    private fun isOwnView(top: Inventory): Boolean =
        top.type == InventoryType.CRAFTING || top.type == InventoryType.CREATIVE || top.type == InventoryType.PLAYER

    // Reading a holder in another region throws on Folia; the inventory's own location still works.
    private fun holderOf(top: Inventory): InventoryHolder? = try { top.holder } catch (_: Exception) { null }

    private fun openContainerLocation(top: Inventory): org.bukkit.Location? {
        if (isOwnView(top)) return null
        val holder = holderOf(top)
        return when {
            holder is BlockInventoryHolder -> try { holder.block.location } catch (_: Exception) { null }
            holder is DoubleChest -> try { holder.location } catch (_: Exception) { null }
            holder is Player -> null
            holder is Entity -> holder.location
            else -> try { top.location } catch (_: Exception) { null }
        }
    }

    private fun chunkKeysOf(top: Inventory): Set<ChunkKey> {
        if (isOwnView(top)) return emptySet()
        val holder = holderOf(top)
        fun keyForLoc(loc: org.bukkit.Location?): ChunkKey? {
            val world = loc?.world ?: return null
            return ChunkKey(world.uid, loc.blockX shr 4, loc.blockZ shr 4)
        }
        return when {
            holder is BlockInventoryHolder -> setOfNotNull(keyForLoc(try { holder.block.location } catch (_: Exception) { null }))
            holder is DoubleChest -> {
                val keys = LinkedHashSet<ChunkKey>()
                keyForLoc(try { (holder.leftSide as? BlockInventoryHolder)?.block?.location } catch (_: Exception) { null })?.let { keys.add(it) }
                keyForLoc(try { (holder.rightSide as? BlockInventoryHolder)?.block?.location } catch (_: Exception) { null })?.let { keys.add(it) }
                if (keys.isEmpty()) keyForLoc(try { holder.location } catch (_: Exception) { null })?.let { keys.add(it) }
                keys
            }
            holder is Entity -> emptySet()
            else -> setOfNotNull(keyForLoc(try { top.location } catch (_: Exception) { null }))
        }
    }

    internal fun trackOpenInventory(viewer: HumanEntity, top: Inventory) {
        val id = viewer.uniqueId
        untrackViewer(id)
        val keys = chunkKeysOf(top)
        if (keys.isEmpty()) return
        playerOpenChunks[id] = keys
        for (key in keys) {
            chunkViewers.computeIfAbsent(key) { ConcurrentHashMap.newKeySet() }.add(id)
        }
    }

    internal fun untrackViewer(viewerId: UUID) {
        val old = playerOpenChunks.remove(viewerId) ?: return
        for (key in old) {
            chunkViewers.computeIfPresent(key) { _, set ->
                set.remove(viewerId)
                if (set.isEmpty()) null else set
            }
        }
    }

    fun seedOpenContainers(players: Collection<Player>) {
        if (!preventContainerDesync) return
        for (player in players) {
            scheduler.runForEntity(player, Runnable { trackOpenInventory(player, player.openInventory.topInventory) })
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryOpen(event: InventoryOpenEvent) {
        if (!preventContainerDesync) return
        trackOpenInventory(event.player, event.view.topInventory)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onInventoryClose(event: InventoryCloseEvent) {
        untrackViewer(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onViewerQuit(event: PlayerQuitEvent) {
        untrackViewer(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerTeleport(event: PlayerTeleportEvent) {
        if (!preventContainerDesync) return
        val to = event.to ?: return
        val containerLoc = openContainerLocation(event.player.openInventory.topInventory) ?: return
        val sameWorld = containerLoc.world != null && containerLoc.world == to.world
        if (sameWorld && containerLoc.distanceSquared(to) <= 256.0) return
        if (ApiEvents.stepAside(Protection.CONTAINER_DESYNC, event.player, containerLoc, null, "container=${event.player.openInventory.topInventory.type.name},reason=${DesyncReason.TELEPORT.key}")) return
        closeViewer(event.player)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", DesyncReason.TELEPORT.key)
        if (logThrottle.allow("desync|tp|${event.player.uniqueId}")) {
            logger.info("[DuperPrevention] Closed ${event.player.name}'s container view on teleport [reason=container_desync:${DesyncReason.TELEPORT.key}] away from " +
                "${containerLoc.world?.name},${containerLoc.blockX},${containerLoc.blockY},${containerLoc.blockZ}")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerChangedWorld(event: PlayerChangedWorldEvent) {
        if (!preventContainerDesync) return
        val containerLoc = openContainerLocation(event.player.openInventory.topInventory) ?: return
        if (containerLoc.world == event.player.world) return
        if (ApiEvents.stepAside(Protection.CONTAINER_DESYNC, event.player, containerLoc, null, "container=${event.player.openInventory.topInventory.type.name},reason=${DesyncReason.WORLD_CHANGE.key}")) return
        closeViewer(event.player)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", DesyncReason.WORLD_CHANGE.key)
        if (logThrottle.allow("desync|world|${event.player.uniqueId}")) {
            logger.info("[DuperPrevention] Closed ${event.player.name}'s container view on world change [reason=container_desync:${DesyncReason.WORLD_CHANGE.key}] from " +
                "${containerLoc.world?.name},${containerLoc.blockX},${containerLoc.blockY},${containerLoc.blockZ}")
        }
    }

    private fun closeViewersOf(block: Block, reason: DesyncReason) {
        val container = block.state as? BlockInventoryHolder ?: return
        closeViewersOfHolder(block, container, reason)
    }

    private fun closeViewersOfHolder(block: Block, container: BlockInventoryHolder, reason: DesyncReason) {
        // Copy: closeInventory mutates the live viewer list while we iterate.
        val allViewers = container.inventory.viewers.toList()
        if (allViewers.isEmpty()) return
        val loc = block.location
        val closedNow = closeViewersSafely(allViewers, loc, reason, "desync|${reason.key}|${block.world.name}|${block.x shr 4}|${block.z shr 4}") { count ->
            "Closed $count viewer(s) of ${block.type} ${reason.label} [reason=container_desync:${reason.key}] at ${block.world.name},${block.x},${block.y},${block.z}"
        }
        if (closedNow > 0) {
            com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", reason.key)
        }
    }

    private fun closeViewersSafely(
        viewers: List<HumanEntity>,
        loc: org.bukkit.Location,
        reason: DesyncReason,
        throttleKey: String,
        message: (Int) -> String
    ): Int {
        var closedNow = 0
        for (viewer in viewers) {
            if (scheduler.isFolia && !scheduler.isOwnedByCurrentRegion(viewer)) {
                scheduler.runForEntity(viewer, Runnable {
                    if (ApiEvents.stepAside(Protection.CONTAINER_DESYNC, viewer as? Player, loc, null, "reason=${reason.key}")) return@Runnable
                    viewer.closeInventory()
                    untrackViewer(viewer.uniqueId)
                    com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", reason.key)
                    if (logThrottle.allow(throttleKey)) {
                        logger.info("[DuperPrevention] ${message(1)}")
                    }
                })
            } else {
                if (ApiEvents.stepAside(Protection.CONTAINER_DESYNC, viewer as? Player, loc, null, "reason=${reason.key}")) continue
                viewer.closeInventory()
                untrackViewer(viewer.uniqueId)
                closedNow++
            }
        }
        if (closedNow > 0 && logThrottle.allow(throttleKey)) {
            logger.info("[DuperPrevention] ${message(closedNow)}")
        }
        return closedNow
    }

    private fun closeEntityViewers(entity: Entity, holder: InventoryHolder, reason: DesyncReason) {
        // Players always count as viewers of their own inventory, which is no container.
        val viewers = holder.inventory.viewers.filter { it.uniqueId != entity.uniqueId }
        if (viewers.isEmpty()) return
        val closedNow = closeViewersSafely(viewers, entity.location, reason, "desync|entity|${entity.type}|${reason.key}") { count ->
            "Closed $count viewer(s) of ${entity.type} inventory on ${reason.label} [reason=container_desync:${reason.key}]"
        }
        if (closedNow > 0) {
            com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", reason.key)
        }
    }

    private fun closeSingleEntityViewer(viewer: HumanEntity, entity: Entity, reason: DesyncReason) {
        val closedNow = closeViewersSafely(listOf(viewer), entity.location, reason, "desync|entity|${entity.type}|${reason.key}") {
            "Closed viewer of ${entity.type} trade menu on ${reason.label} [reason=container_desync:${reason.key}]"
        }
        if (closedNow > 0) {
            com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync", reason.key)
        }
    }

    /**
     * A donkey, llama, chest boat, minecart or block container kept open while its chunk unloads
     * leaves the same kind of phantom GUI.
     */
    @EventHandler
    fun onChunkUnload(event: ChunkUnloadEvent) {
        if (!preventContainerDesync) return
        val chunk = event.chunk
        for (entity in chunk.entities) {
            val holder = entity as? InventoryHolder ?: continue
            closeEntityViewers(entity, holder, DesyncReason.ENTITY_CHUNK_UNLOAD)
        }
        val key = ChunkKey(chunk.world.uid, chunk.x, chunk.z)
        if (!chunkViewers.containsKey(key)) return
        for (state in PaperCapabilities.liveTileEntities(chunk)) {
            val holder = state as? BlockInventoryHolder ?: continue
            if (holder.inventory.viewers.isEmpty()) continue
            closeViewersOfHolder(state.block, holder, DesyncReason.CHUNK_UNLOAD)
        }
    }

    private fun closeViewer(viewer: HumanEntity) {
        if (!scheduler.isFolia || scheduler.isOwnedByCurrentRegion(viewer)) {
            viewer.closeInventory()
            untrackViewer(viewer.uniqueId)
        } else {
            scheduler.runForEntity(viewer, Runnable {
                viewer.closeInventory()
                untrackViewer(viewer.uniqueId)
            })
        }
    }

    /**
     * The end-portal sand duper sends a falling block through a portal, which duplicates the
     * entity across the dimension change while the block also lands. Nothing legitimate needs
     * that, so the teleport is cancelled outright. Pistons pushing sand are deliberately left
     * alone (flying machines): those dupers ride on the rail/carpet detach trick instead.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEntityPortal(event: EntityPortalEvent) {
        if (!preventGravity) return
        if (event.entity !is FallingBlock) return
        if (ApiEvents.stepAside(Protection.GRAVITY_DUPER, null, event.from, (event.entity as FallingBlock).blockData.material, "portal")) return
        event.isCancelled = true
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("gravity", "portal")
        val loc = event.entity.location
        if (logThrottle.allow("gravity|${loc.world?.name}|${loc.blockX shr 4}|${loc.blockZ shr 4}")) {
            logger.info("[DuperPrevention] Cancelled falling-block portal travel (gravity duper) [reason=gravity:portal] at " +
                "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}")
        }
    }
}
