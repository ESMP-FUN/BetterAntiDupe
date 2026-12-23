package com.esmpfun.antidupe.ledger

import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.Ageable
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockShearEntityEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerShearEntityEvent
import org.bukkit.inventory.ItemStack
import java.lang.reflect.Method

/**
 * Isolated listener for Minecraft 26.2+ Sulfur Cube interactions (swallow, player/dispenser shear,
 * bucket capture, and bucket empty) extracted from `WorldAndEntityListener` (`S07-17`).
 */
internal class SulfurCubeLedgerListener(private val core: LedgerFlowCore) : Listener {

    private val shearDropsMethod: Method? by lazy {
        runCatching { PlayerShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }
    private val blockShearDropsMethod: Method? by lazy {
        runCatching { BlockShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }

    fun hasShearSupport(): Boolean = shearDropsMethod != null

    fun registerSwallowListener() {
        SulfurCubeAccess.listenForSwallow(core.plugin) { player, cube, oldItem, newItem ->
            try {
                onSulfurCubeSwallow(player, cube, oldItem, newItem)
            } catch (e: Exception) {
                core.logger.warning("[Ledger] could not record a sulfur cube swallow: ${e.message}")
            }
        }
    }

    private fun onSulfurCubeSwallow(player: Player, cube: Entity, oldItem: ItemStack?, newItem: ItemStack) {
        if (core.shouldSkip(player)) return
        if ((cube as? Ageable)?.isAdult == false) return
        val old = oldItem?.takeIf { !it.type.isAir }
        if (old != null && old.type == newItem.type) return

        val inventory = player.inventory
        val held = listOf(inventory.itemInMainHand, inventory.itemInOffHand)
            .firstOrNull { !it.type.isAir && it.isSimilar(newItem) }
        val loc = cube.location
        val where = "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"

        if (held != null) {
            val oneStack = core.singleCopy(held)
            if (core.isTracked(oneStack.type) || core.containedTracked(oneStack).isNotEmpty()) {
                val one = core.tally(oneStack)
                if (player.gameMode != GameMode.CREATIVE) {
                    core.recordWindowLoss(player.uniqueId, oneStack, 1)
                    val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "SULFUR_CUBE", containerLocation = where)
                    core.appendDebits(player.uniqueId, LedgerAction.ENTITY_PUT, oneStack.type, core.ownByMaterial(one, player.uniqueId), meta)
                }
                core.stockOut(one)
            }
        }
        if (old != null) {
            core.authorizeItemAndContents(old, loc, player.uniqueId, "SULFUR_CUBE_EJECT:$where")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSulfurCubeShear(event: PlayerShearEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val loc = event.entity.location
        @Suppress("UNCHECKED_CAST")
        val drops = shearDropsMethod?.let { runCatching { it.invoke(event) as? List<ItemStack> }.getOrNull() } ?: return
        val ctx = "SULFUR_CUBE_SHEAR:${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"
        for (drop in drops) core.authorizeItemAndContents(drop, loc, event.player.uniqueId, ctx)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockShearEntity(event: BlockShearEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val loc = event.entity.location
        @Suppress("UNCHECKED_CAST")
        val drops = blockShearDropsMethod?.let { runCatching { it.invoke(event) as? List<ItemStack> }.getOrNull() } ?: return
        val ctx = "SULFUR_CUBE_DISPENSER_SHEAR:${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"
        for (drop in drops) core.authorizeItemAndContents(drop, loc, null, ctx)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val player = event.player
        if (core.shouldSkip(player)) return
        val inner = SulfurCubeAccess.absorbedItem(event.entityBucket, core.logger) ?: return
        val outerTracked = core.isTracked(inner.type)
        val nested = core.containedTracked(inner)
        if (!outerTracked && nested.isEmpty()) return

        val ceiling = HashMap<Material, Int>()
        if (outerTracked) ceiling.merge(inner.type, inner.amount, Int::plus)
        for ((m, c) in nested) ceiling.merge(m, c, Int::plus)
        val loc = event.entity.location
        core.scheduleSideDiff(
            player = player,
            materials = ceiling.keys.toSet(),
            label = "SULFUR_CUBE",
            loc = loc,
            ceiling = ceiling,
            isEntity = true,
            trackStock = true,
        )
        if (player.inventory.firstEmpty() < 0) {
            core.authorizeItemAndContents(inner, loc, player.uniqueId, "SULFUR_CUBE_BUCKET_SPILL")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) {
        val bucketMat = SulfurCubeAccess.bucketMaterial ?: return
        if (event.bucket != bucketMat) return
        val player = event.player
        if (core.shouldSkip(player)) return
        val hand = event.hand
        val bucket = listOfNotNull(core.heldIn(player, hand), event.itemStack)
            .firstOrNull { it.type == bucketMat } ?: return
        val inner = SulfurCubeAccess.absorbedItem(bucket, core.logger) ?: return
        val outerTracked = core.isTracked(inner.type)
        val nested = core.containedTracked(inner)
        if (!outerTracked && nested.isEmpty()) return

        val trackedMats = buildSet {
            if (outerTracked) add(inner.type)
            addAll(nested.keys)
        }
        val creative = player.gameMode == GameMode.CREATIVE
        val innerTally = core.tally(inner)
        val loc = event.block.location
        val playerId = player.uniqueId
        core.sideDiffCoordinator.scheduleVerifiedPut(
            player = player,
            trackedMats = trackedMats,
            creativePolicy = SideDiffCoordinator.CreativePolicy.STOCK_ONLY_NO_LEDGER,
            verify = { true },
            onConfirmed = { _, preSnap, window ->
                if (!creative) {
                    val postSnap = core.snapshotSide(player, trackedMats)
                    val preTotal = preSnap.markCounts.values.sumOf { it.total }
                    val postTotal = postSnap.markCounts.values.sumOf { it.total }
                    val adjustTotal = trackedMats.sumOf { window.adjust[it]?.total ?: 0 }
                    if (postTotal - preTotal - adjustTotal >= 0) return@scheduleVerifiedPut
                    val meta = LedgerMetadata.fromLocation(loc).withContainer("SULFUR_CUBE", loc)
                    core.appendDebits(playerId, LedgerAction.ENTITY_PUT, inner.type, core.ownByMaterial(innerTally, playerId), meta)
                }
                core.stockOut(innerTally)
            }
        )
    }
}
