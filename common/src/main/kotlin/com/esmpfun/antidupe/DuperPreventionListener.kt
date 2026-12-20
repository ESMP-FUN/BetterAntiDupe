package com.esmpfun.antidupe

import org.bukkit.Material
import org.bukkit.Tag
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.Container
import org.bukkit.block.DoubleChest
import org.bukkit.entity.Entity
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.entity.EntityChangeBlockEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.entity.ItemSpawnEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.InventoryHolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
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
 * Rails are never stopped that way: the piston keeps running and the duplicate rail is deleted
 * as it drops instead. With TNT dupers allowed carpets get the same treatment. The rail in a TNT
 * duper is only there to deliver a block update, and duped TNT arrives as an entity rather than
 * a dropped item, so the TNT duper is unaffected while no rail of any kind can be duplicated.
 *
 * The cost, documented in config.yml: while TNT dupers are blocked, a piston can no longer move
 * a block with a carpet on top (vanilla pops it off, which is the interaction being abused) or a
 * TNT block, and falling blocks can no longer travel through portals.
 */
class DuperPreventionListener(
    private val preventRail: Boolean,
    private val preventCarpet: Boolean,
    private val preventGravity: Boolean,
    private val preventTnt: Boolean,
    private val preventContainerDesync: Boolean,
    private val scheduler: PlatformScheduler,
    private val logger: Logger
) : Listener {

    // Contraptions clock piston dupers several times a second, so only one console line per 10s
    // window gets through. The counter is still bumped every time; only the log is throttled.
    private val lastLogAt = AtomicLong(0)
    private fun logBlocked(reason: String, block: Block, action: String = "Cancelled piston movement") {
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock(counterKey(reason))
        val now = System.currentTimeMillis()
        val prev = lastLogAt.get()
        if (now - prev < 10_000 || !lastLogAt.compareAndSet(prev, now)) return
        logger.info("[DuperPrevention] $action ($reason) at " +
            "${block.world.name},${block.x},${block.y},${block.z}")
    }

    /** The reason strings are human-facing; the counter needs a short tag that stays stable. */
    private fun counterKey(reason: String) = when {
        reason.startsWith("rail") -> "rail"
        reason.startsWith("carpet") -> "carpet"
        reason.startsWith("TNT") -> "tnt"
        else -> "other"
    }

    private fun protectionFor(reason: String) = when {
        reason.startsWith("rail") -> Protection.RAIL_DUPER
        reason.startsWith("carpet") -> Protection.CARPET_DUPER
        else -> Protection.TNT_DUPER
    }

    private fun isCarpet(m: Material) = m.name.endsWith("_CARPET")

    private fun isSlimeLike(m: Material) = m == Material.SLIME_BLOCK || m == Material.HONEY_BLOCK

    private fun railVector(type: Material): String? =
        if (preventRail && Tag.RAILS.isTagged(type)) "rail duper" else null

    private fun carpetVector(type: Material): String? =
        if (preventCarpet && isCarpet(type)) "carpet duper" else null

    private fun railCarpetVector(type: Material): String? = when {
        preventRail && Tag.RAILS.isTagged(type) -> "rail duper"
        preventCarpet && isCarpet(type) -> "carpet duper"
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

    private inline fun forEachFragile(moved: List<Block>, vector: (Material) -> String?, action: (Block) -> Unit) {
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

    private fun markDrops(moved: List<Block>, headBlock: Block?, vector: (Material) -> String?) {
        if (!preventRail && !preventCarpet) return
        val now = System.currentTimeMillis()
        if (dropSuppressUntil.size > 512) dropSuppressUntil.values.removeIf { it < now }
        val expiry = now + 500
        fun mark(b: Block) { dropSuppressUntil[keyOf(b.world.name, b.x, b.y, b.z)] = expiry }
        forEachFragile(moved, vector) { mark(it) }
        if (headBlock != null && vector(headBlock.type) != null) mark(headBlock)
    }

    /** A short reason string when this piston movement matches a duper signature, else null. */
    private fun dupeVector(moved: List<Block>): Pair<String, Block>? {
        for (block in moved) {
            val type = block.type
            if (preventTnt && type == Material.TNT) return "TNT duper" to block
            val above = block.getRelative(BlockFace.UP)
            carpetVector(above.type)?.let { return it to above }
            if (preventCarpet && isSlimeLike(type)) {
                for (face in slimeDragFaces) {
                    val neighbor = block.getRelative(face)
                    carpetVector(neighbor.type)?.let { return it to neighbor }
                }
            }
        }
        return null
    }

    /**
     * Deletes the duplicate rail or carpet on its way out of a piston that was deliberately left
     * running. Only fires while a mark from that piston is still fresh, so breaking a rail by
     * hand is untouched.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onItemSpawn(event: ItemSpawnEvent) {
        if (dropSuppressUntil.isEmpty()) return
        val type = event.entity.itemStack.type
        val reason = railCarpetVector(type) ?: return
        val block = event.location.block
        val now = System.currentTimeMillis()
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) {
            val until = dropSuppressUntil[keyOf(block.world.name, block.x + dx, block.y + dy, block.z + dz)]
            if (until == null || until < now) continue
            if (ApiEvents.stepAside(protectionFor(reason), null, event.location)) return
            event.isCancelled = true
            logBlocked(reason, block, "Removed duplicated drop")
            return
        }
    }

    // LOWEST so the cancellation is visible to every other plugin's handler.
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        if (!preventTnt) {
            markDrops(event.blocks, null, ::railCarpetVector)
            return
        }
        markDrops(event.blocks, null, ::railVector)
        val vector = dupeVector(event.blocks) ?: return
        if (ApiEvents.stepAside(protectionFor(vector.first), null, vector.second.location)) return
        event.isCancelled = true
        logBlocked(vector.first, vector.second)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        // Carpet-on-piston-arm variant, also used by TNT dupers: the rail or carpet sits on the
        // head block, which never appears in event.blocks, and a plain retract moves nothing at
        // all, yet pulling the arm back is exactly what dislodges and dupes it.
        // getDirection() is the pull direction while a sticky piston drags a block, which points
        // away from the head, so the head is found from the way the piston faces.
        val facing = (event.block.blockData as? org.bukkit.block.data.Directional)?.facing ?: event.direction
        val aboveHead = event.block.getRelative(facing).getRelative(BlockFace.UP)
        if (!preventTnt) {
            markDrops(event.blocks, aboveHead, ::railCarpetVector)
            return
        }
        markDrops(event.blocks, aboveHead, ::railVector)
        carpetVector(aboveHead.type)?.let { reason ->
            if (ApiEvents.stepAside(protectionFor(reason), null, aboveHead.location)) return
            event.isCancelled = true
            logBlocked(reason, aboveHead)
            return
        }
        val vector = dupeVector(event.blocks) ?: return
        if (ApiEvents.stepAside(protectionFor(vector.first), null, vector.second.location)) return
        event.isCancelled = true
        logBlocked(vector.first, vector.second)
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
        closeViewersOf(event.block, "broken")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityExplode(event: EntityExplodeEvent) {
        if (!preventContainerDesync) return
        for (block in event.blockList()) closeViewersOf(block, "exploded")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockExplode(event: BlockExplodeEvent) {
        if (!preventContainerDesync) return
        for (block in event.blockList()) closeViewersOf(block, "exploded")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtendDesync(event: BlockPistonExtendEvent) {
        if (!preventContainerDesync) return
        for (block in event.blocks) closeViewersOf(block, "pushed")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetractDesync(event: BlockPistonRetractEvent) {
        if (!preventContainerDesync) return
        for (block in event.blocks) closeViewersOf(block, "pulled")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityChangeBlock(event: EntityChangeBlockEvent) {
        if (!preventContainerDesync) return
        closeViewersOf(event.block, "changed")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDeath(event: EntityDeathEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, "death")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleDestroy(event: VehicleDestroyEvent) {
        if (!preventContainerDesync) return
        val holder = event.vehicle as? InventoryHolder ?: return
        closeEntityViewers(event.vehicle, holder, "destroy")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityPortalDesync(event: EntityPortalEvent) {
        if (!preventContainerDesync) return
        val holder = event.entity as? InventoryHolder ?: return
        closeEntityViewers(event.entity, holder, "portal travel")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerTeleport(event: PlayerTeleportEvent) {
        if (!preventContainerDesync) return
        val to = event.to ?: return
        val holder = event.player.openInventory.topInventory.holder ?: return
        val containerLoc = when {
            holder is Container -> try { holder.location } catch (_: Exception) { null }
            holder is DoubleChest -> try { holder.location } catch (_: Exception) { null }
            holder is Entity && holder !is Player -> holder.location
            else -> null
        } ?: return
        val sameWorld = containerLoc.world != null && containerLoc.world == to.world
        if (sameWorld && containerLoc.distanceSquared(to) <= 256.0) return
        if (ApiEvents.stepAside(Protection.CONTAINER_DESYNC, event.player, containerLoc)) return
        closeViewer(event.player)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync")
        logger.info("[DuperPrevention] Closed ${event.player.name}'s container view on teleport away from " +
            "${containerLoc.world?.name},${containerLoc.blockX},${containerLoc.blockY},${containerLoc.blockZ}")
    }

    private fun closeViewersOf(block: Block, how: String) {
        val container = block.state as? Container ?: return
        // Copy: closeInventory mutates the live viewer list while we iterate.
        val viewers = container.inventory.viewers.toList()
            .filterNot { ApiEvents.stepAside(Protection.CONTAINER_DESYNC, it as? Player, block.location) }
        if (viewers.isEmpty()) return
        for (viewer in viewers) closeViewer(viewer)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync")
        logger.info("[DuperPrevention] Closed ${viewers.size} viewer(s) of ${block.type} $how at " +
            "${block.world.name},${block.x},${block.y},${block.z}")
    }

    private val liveTileEntitiesMethod: java.lang.reflect.Method? by lazy {
        runCatching { org.bukkit.Chunk::class.java.getMethod("getTileEntities", Boolean::class.javaPrimitiveType) }.getOrNull()
    }

    // Paper can hand out the live block states; Spigot only has copies, which cost a full save
    // of every container in the chunk.
    private fun liveTileEntities(chunk: org.bukkit.Chunk): Array<org.bukkit.block.BlockState> {
        liveTileEntitiesMethod?.let { method ->
            try {
                @Suppress("UNCHECKED_CAST")
                return method.invoke(chunk, false) as Array<org.bukkit.block.BlockState>
            } catch (_: Exception) {
            }
        }
        return chunk.tileEntities
    }

    private fun closeEntityViewers(entity: Entity, holder: InventoryHolder, reason: String) {
        val viewers = holder.inventory.viewers.toList()
            .filterNot { ApiEvents.stepAside(Protection.CONTAINER_DESYNC, it as? Player, entity.location) }
        if (viewers.isEmpty()) return
        for (viewer in viewers) closeViewer(viewer)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("container_desync")
        logger.info("[DuperPrevention] Closed viewer(s) of ${entity.type} inventory on $reason")
    }

    /**
     * A donkey, llama, chest boat, minecart or block container kept open while its chunk unloads
     * leaves the same kind of phantom GUI.
     */
    @EventHandler
    fun onChunkUnload(event: ChunkUnloadEvent) {
        if (!preventContainerDesync) return
        for (entity in event.chunk.entities) {
            val holder = entity as? InventoryHolder ?: continue
            closeEntityViewers(entity, holder, "chunk unload")
        }
        for (state in liveTileEntities(event.chunk)) {
            if ((state as? Container)?.inventory?.viewers?.isEmpty() != false) continue
            closeViewersOf(state.block, "chunk unload")
        }
    }

    private fun closeViewer(viewer: org.bukkit.entity.HumanEntity) {
        if (scheduler.isFolia) {
            scheduler.runForEntity(viewer, Runnable { viewer.closeInventory() })
        } else {
            viewer.closeInventory()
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
        if (ApiEvents.stepAside(Protection.GRAVITY_DUPER, null, event.from)) return
        event.isCancelled = true
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("gravity")
        val loc = event.entity.location
        logger.info("[DuperPrevention] Cancelled falling-block portal travel (gravity duper) at " +
            "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}")
    }
}
