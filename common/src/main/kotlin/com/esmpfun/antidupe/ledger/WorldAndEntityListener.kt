package com.esmpfun.antidupe.ledger

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Campfire
import org.bukkit.block.Chest
import org.bukkit.block.Container
import org.bukkit.block.DecoratedPot
import org.bukkit.block.Jukebox
import org.bukkit.block.Lectern
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Powerable
import org.bukkit.entity.Ageable
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockCookEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.BlockPistonRetractEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.BlockShearEntityEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityPlaceEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.hanging.HangingPlaceEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerShearEntityEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles world blocks and non-inventory entities: block placements, containers breaking/exploding,
 * pistons, dispensers, pots, lecterns, shelves, jukeboxes, allays, entity/hanging placement, item
 * frames, armor stands, sulfur cubes, and optional Paper-only listeners (beacon, crafter, trial loot).
 */
internal class WorldAndEntityListener(private val core: LedgerFlowCore) : Listener {

    private class PendingPlaceDiff(val location: Location) : LedgerFlowCore.SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        val containerPre = ConcurrentHashMap<Material, Int>()
        val ownerPre = ConcurrentHashMap<Pair<UUID, Material>, Int>()
        val ownerPreMaterials: MutableSet<Material> = ConcurrentHashMap.newKeySet()
        val expectedOuterMarked = ConcurrentHashMap<Material, Int>()
        val materialLocations = ConcurrentHashMap<Material, Location>()
        val nestedPending = java.util.Collections.synchronizedList(ArrayList<PlacedNestedSpec>())
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = pre.containsKey(material)
    }

    private data class FrameContent(
        val material: Material,
        val amount: Int,
        val placedBy: UUID,
        val contents: Map<Material, Int> = emptyMap(),
        val recordedAt: Long = System.currentTimeMillis(),
    )

    private val pendingPlaces = ConcurrentHashMap<UUID, PendingPlaceDiff>()
    private val frameContents = ConcurrentHashMap<UUID, FrameContent>()
    private val framePoppedAt = ConcurrentHashMap<UUID, Long>()
    private val degradedHooksList = java.util.concurrent.CopyOnWriteArrayList<String>()

    val degradedHooks: List<String> get() = degradedHooksList.toList()

    private val shearDropsMethod: Method? by lazy {
        runCatching { PlayerShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }
    private val blockShearDropsMethod: Method? by lazy {
        runCatching { BlockShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }

    init {
        core.registerFlushHandler { player, fromQuit ->
            pendingPlaces[player.uniqueId]?.let { settlePlaceDiff(player, it, fromQuit = fromQuit) }
        }
    }

    fun pruneCaches(now: Long = System.currentTimeMillis()) {
        val cutoff = now - FRAME_CACHE_TTL_MS
        frameContents.entries.removeIf { it.value.recordedAt < cutoff }
        if (frameContents.size > MAX_FRAME_CACHE_ENTRIES) {
            val iter = frameContents.entries.iterator()
            var drop = frameContents.size - MAX_FRAME_CACHE_ENTRIES
            while (iter.hasNext() && drop > 0) {
                iter.next()
                iter.remove()
                drop--
            }
        }
        framePoppedAt.entries.removeIf { it.value < now - 60_000L }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        val player = event.player
        if (core.shouldSkip(player) || !event.canBuild()) return
        core.pendingSides[player.uniqueId]?.takeIf { it.location == event.blockAgainst.location }
            ?.let { core.discardSideDiff(player.uniqueId, it) }

        val item = event.itemInHand
        val placedOne = core.singleCopy(item)
        val outerTracked = core.isTracked(item.type)
        val contents = core.containedTracked(placedOne)
        if (!outerTracked && contents.isEmpty()) return

        val nestedTally = if (contents.isEmpty()) emptyMap() else core.tallyNested(placedOne)
        if (player.gameMode == GameMode.CREATIVE) {
            core.stockOut(nestedTally)
            return
        }

        val material = item.type
        val playerId = player.uniqueId
        val loc = event.blockPlaced.location
        val materials = HashSet<Material>()
        if (outerTracked) materials.add(material)
        materials.addAll(contents.keys)

        val existing = pendingPlaces[playerId]
        val isNew = existing == null
        val pending = existing ?: PendingPlaceDiff(loc).also { pendingPlaces[playerId] = it }

        val freshMats = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (freshMats.isNotEmpty()) {
            val snap = core.snapshotSide(player, freshMats)
            for ((mat, counts) in snap.markCounts) {
                pending.pre.putIfAbsent(mat, counts)
                pending.materialLocations.putIfAbsent(mat, loc)
            }
            if (contents.isNotEmpty()) {
                for (mat in contents.keys) {
                    if (pending.ownerPreMaterials.add(mat)) {
                        for ((key, amount) in snap.owners) {
                            if (key.second == mat) pending.ownerPre.putIfAbsent(key, amount)
                        }
                    }
                }
            }
        } else if (contents.isNotEmpty()) {
            val freshNestedMats = contents.keys.filter { pending.ownerPreMaterials.add(it) }.toSet()
            if (freshNestedMats.isNotEmpty()) {
                val snap = core.snapshotSide(player, freshNestedMats)
                for ((key, amount) in snap.owners) pending.ownerPre.putIfAbsent(key, amount)
            }
        }
        if (contents.isNotEmpty() && !outerTracked && !pending.containerPre.containsKey(material)) {
            pending.containerPre.putIfAbsent(material, core.countPlayerSide(player, material))
        }
        if (outerTracked && core.ownershipManager.getOwner(item) != null) {
            pending.expectedOuterMarked.merge(material, 1, Int::plus)
        }
        if (contents.isNotEmpty()) {
            pending.nestedPending.add(PlacedNestedSpec(material, outerTracked, nestedTally))
        }

        if (isNew) {
            core.openWindow(playerId, pending)
            core.settle.begin(playerId)
            core.scheduler.runForEntityLater(player, 1, Runnable { settlePlaceDiff(player, pending) })
        }
    }

    private fun settlePlaceDiff(player: Player, pending: PendingPlaceDiff, fromQuit: Boolean = false) {
        try {
            if (pending.settled) return
            pending.settled = true
            val playerId = player.uniqueId
            pendingPlaces.remove(playerId, pending)
            core.closeWindow(playerId, pending)
            if (!fromQuit && !player.isOnline) return

            val allSnapMats = pending.pre.keys + pending.ownerPreMaterials
            val postSnap = core.snapshotSide(player, allSnapMats)
            val remainingDebit = HashMap<Material, Int>()
            val totalDecrease = HashMap<Material, Int>()
            for ((mat, pre) in pending.pre) {
                val p = postSnap.markCounts[mat] ?: MarkCounts.ZERO
                val adj = pending.adjust[mat] ?: MarkCounts.ZERO
                val move = SideAccounting.settle(pre, p, adj)
                if (move.debit > 0) remainingDebit[mat] = move.debit
                val dec = maxOf(0, pre.total - p.total + adj.total)
                if (dec > 0) totalDecrease[mat] = dec
            }
            for ((outerMat, preCount) in pending.containerPre) {
                val dec = maxOf(0, preCount - core.countPlayerSide(player, outerMat))
                if (dec > 0) totalDecrease[outerMat] = dec
            }

            for ((mat, expected) in pending.expectedOuterMarked) {
                val avail = remainingDebit[mat] ?: 0
                val debit = minOf(avail, expected)
                if (debit <= 0) continue
                remainingDebit[mat] = avail - debit
                val meta = LedgerMetadata.fromLocation(pending.materialLocations[mat] ?: pending.location)
                core.appendAsync(playerId, LedgerAction.PLACE, mat, -debit, meta)
            }
            val nestedSnapshot = synchronized(pending.nestedPending) { pending.nestedPending.toList() }
            if (nestedSnapshot.isNotEmpty()) {
                val remainingOwnerDecrease = HashMap<Pair<UUID, Material>, Int>()
                for (key in pending.ownerPre.keys + postSnap.owners.keys + pending.ownerAdjust.keys) {
                    val dec = (pending.ownerPre[key] ?: 0) - (postSnap.owners[key] ?: 0) + (pending.ownerAdjust[key] ?: 0)
                    if (dec > 0) remainingOwnerDecrease[key] = dec
                }
                val settledNested = PlaceNestedAccounting.settle(
                    nestedSnapshot, totalDecrease, remainingDebit, remainingOwnerDecrease
                )
                core.stockOut(settledNested.stockOut)
                for ((outerAndMat, debit) in settledNested.debitsByOuterAndMaterial) {
                    val (outer, mat) = outerAndMat
                    val meta = LedgerMetadata.fromLocation(pending.materialLocations[mat] ?: pending.location)
                    val m = if (mat != outer) meta.copy(notes = listOfNotNull(meta.notes, "CONTENTS_OF:$outer").joinToString("|")) else meta
                    core.appendAsync(playerId, LedgerAction.PLACE, mat, -debit, m)
                }
            }
        } finally {
            core.settle.end(player.uniqueId)
        }
    }

    private fun isSneakingWithItem(player: Player): Boolean =
        player.isSneaking && (!player.inventory.itemInMainHand.type.isAir || !player.inventory.itemInOffHand.type.isAir)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPotRightClick(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        if (block.type != Material.DECORATED_POT) return

        val player = event.player
        if (core.shouldSkip(player) || isSneakingWithItem(player)) return
        val hand = event.hand ?: return
        val held = core.heldIn(player, hand) ?: return
        if (held.type.isAir) return
        val outerTracked = core.isTracked(held.type)
        val contents = core.containedTracked(core.singleCopy(held))
        if (!outerTracked && contents.isEmpty()) return

        val state = block.state as? DecoratedPot ?: return
        val potBefore = state.inventory.item?.takeIf { it.type == held.type }?.amount ?: 0
        val type = held.type
        val maxStack = held.maxStackSize.coerceAtLeast(1)
        val creative = player.gameMode == GameMode.CREATIVE
        val trackedMats = buildSet {
            if (outerTracked) add(type)
            addAll(contents.keys)
        }
        val playerId = player.uniqueId
        val preSnap = core.snapshotSide(player, trackedMats)
        val preTotal = preSnap.markCounts.values.sumOf { it.total }
        val one = core.tallySingle(held)
        val loc = block.location
        val window = LedgerFlowCore.SideWindow()
        core.openWindow(playerId, window)
        core.settle.begin(playerId)
        core.scheduler.runAtLocationLater(loc, 1, Runnable {
            var handedOff = false
            try {
                val potAfter = (loc.block.state as? DecoratedPot)?.inventory?.item
                    ?.takeIf { it.type == type }?.amount ?: 0
                val hopperBelow = loc.block.getRelative(BlockFace.DOWN).type == Material.HOPPER
                if (potAfter <= potBefore && !(hopperBelow && potBefore < maxStack)) return@Runnable
                val finish = Runnable {
                    try {
                        core.closeWindow(playerId, window)
                        if (!creative) {
                            val postSnap = core.snapshotSide(player, trackedMats)
                            val postTotal = postSnap.markCounts.values.sumOf { it.total }
                            val adjustTotal = trackedMats.sumOf { window.adjust[it]?.total ?: 0 }
                            if (postTotal - preTotal - adjustTotal >= 0) return@Runnable
                            val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "DECORATED_POT")
                            core.appendDebits(playerId, LedgerAction.CONTAINER_PUT, type, core.byMaterial(one), meta)
                        }
                        core.stockOut(one)
                    } finally {
                        core.settle.end(playerId)
                    }
                }
                handedOff = true
                if (core.scheduler.isFolia && !core.scheduler.isOwnedByCurrentRegion(player)) {
                    core.scheduler.runForEntity(player, finish, onRetired = Runnable {
                        core.closeWindow(playerId, window)
                        core.settle.end(playerId)
                    })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) {
                    core.closeWindow(playerId, window)
                    core.settle.end(playerId)
                }
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLecternTake(event: PlayerTakeLecternBookEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        val item = event.book ?: return
        if (!core.isTracked(item.type)) return
        val loc = event.lectern.location
        core.scheduleSideDiff(
            player = player,
            materials = setOf(item.type),
            label = "LECTERN",
            loc = loc,
            ceiling = mapOf(item.type to item.amount),
            isEntity = false,
        )
        if (player.inventory.firstEmpty() < 0) {
            core.authorizeDrop(item.type, item.amount, loc, player.uniqueId, "LECTERN_SPILL")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onLecternPut(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        if (block.type != Material.LECTERN) return
        val player = event.player
        if (core.shouldSkip(player) || isSneakingWithItem(player)) return
        val hand = event.hand ?: return
        val held = core.heldIn(player, hand) ?: return
        if (held.type != Material.WRITABLE_BOOK && held.type != Material.WRITTEN_BOOK) return
        if (!core.isTracked(held.type)) return

        val loc = block.location
        if (!core.scheduler.isFolia || core.scheduler.isOwnedByCurrentRegion(loc)) {
            val lectern = block.state as? Lectern ?: return
            if (lectern.inventory.getItem(0)?.type?.isAir == false) return
        }

        val type = held.type
        val creative = player.gameMode == GameMode.CREATIVE
        val playerId = player.uniqueId
        val preTotal = core.countPlayerSide(player, type)
        val stored = core.tallySingle(held)
        val window = LedgerFlowCore.SideWindow()
        core.openWindow(playerId, window)
        core.settle.begin(playerId)
        core.scheduler.runAtLocationLater(loc, 1, Runnable {
            var handedOff = false
            try {
                val book = (loc.block.state as? Lectern)?.inventory?.getItem(0)
                if (book?.type != type) return@Runnable
                val finish = Runnable {
                    try {
                        core.closeWindow(playerId, window)
                        if (!creative) {
                            val postTotal = core.countPlayerSide(player, type)
                            val adjust = window.adjust[type]?.total ?: 0
                            if (!StationAccounting.lecternBookPlaced(false, true, preTotal, postTotal - adjust)) return@Runnable
                            val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "LECTERN")
                            core.appendDebits(playerId, LedgerAction.CONTAINER_PUT, type, core.byMaterial(stored), meta)
                        }
                        core.stockOut(stored)
                    } finally {
                        core.settle.end(playerId)
                    }
                }
                handedOff = true
                if (core.scheduler.isFolia && !core.scheduler.isOwnedByCurrentRegion(player)) {
                    core.scheduler.runForEntity(player, finish, onRetired = Runnable {
                        core.closeWindow(playerId, window)
                        core.settle.end(playerId)
                    })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) {
                    core.closeWindow(playerId, window)
                    core.settle.end(playerId)
                }
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onShelfInteract(event: PlayerInteractEvent) {
        if (event.action != Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        val shelf = block.type.name.endsWith("_SHELF")
        if (!shelf && block.type != Material.CHISELED_BOOKSHELF && block.type != Material.JUKEBOX) return
        if (event.hand != EquipmentSlot.HAND) return

        val player = event.player
        if (core.shouldSkip(player) || isSneakingWithItem(player)) return

        if (block.type == Material.JUKEBOX) {
            val jukebox = block.state as? Jukebox
            if (jukebox != null && (jukebox.hasRecord() || !jukebox.record.type.isAir)) {
                core.authorizeItemAndContents(jukebox.record, block.location, player.uniqueId, "JUKEBOX_EJECT")
                return
            }
        }

        val holder = block.state as? InventoryHolder ?: return
        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        fun consider(stack: ItemStack?, stored: Boolean) {
            core.considerTracked(stack, if (stored) ceiling else null, materials)
        }
        for (slot in 0..8) consider(player.inventory.getItem(slot), false)
        consider(player.inventory.itemInOffHand, false)
        holder.inventory.contents.forEach { consider(it, true) }

        if (shelf) {
            val blockData = block.blockData
            val powered = (blockData as? Powerable)?.isPowered == true
            val facing = (blockData as? Directional)?.facing
            val sideways = if (powered && facing != null) ShelfLinkage.sidewaysFaces(facing) else null
            if (sideways != null) {
                var linked = 0
                for (face in listOf(sideways.first, sideways.second)) {
                    var current = block
                    for (step in 1..2) {
                        if (linked >= 2) break
                        current = current.getRelative(face)
                        if (!current.type.name.endsWith("_SHELF")) break
                        val neighborData = current.blockData
                        if ((neighborData as? Powerable)?.isPowered != true) break
                        if ((neighborData as? Directional)?.facing != facing) break
                        (current.state as? InventoryHolder)?.inventory?.contents?.forEach { consider(it, true) }
                        linked++
                    }
                }
            }
        }
        if (materials.isEmpty()) return
        val label = if (shelf) "SHELF" else block.type.name
        core.scheduleSideDiff(player, materials, label, block.location, ceiling, isEntity = false)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onAllayInteract(event: PlayerInteractEntityEvent) {
        val allay = event.rightClicked as? LivingEntity ?: return
        if (allay.type.name != "ALLAY") return
        if (event.hand != EquipmentSlot.HAND) return
        val player = event.player
        if (core.shouldSkip(player)) return
        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        core.considerTracked(player.inventory.itemInMainHand, null, materials)
        core.considerTracked(player.inventory.itemInOffHand, null, materials)
        core.considerTracked(allay.equipment?.itemInMainHand, ceiling, materials)
        if (materials.isEmpty()) return
        core.scheduleSideDiff(player, materials, "ALLAY", allay.location, ceiling, isEntity = true)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityPlace(event: EntityPlaceEvent) {
        val player = event.player ?: return
        if (core.shouldSkip(player)) return
        val hand = event.hand
        val held = if (hand != null) listOfNotNull(core.heldIn(player, hand))
            else listOf(player.inventory.itemInMainHand, player.inventory.itemInOffHand)
        val materials = held.map { it.type }.filter { core.isTracked(it) }.toSet()
        if (materials.isEmpty()) return
        core.scheduleSideDiff(
            player = player,
            materials = materials,
            label = event.entity.type.name,
            loc = event.entity.location,
            ceiling = materials.associateWith { 0 },
            isEntity = true,
            trackStock = false,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onHangingPlace(event: HangingPlaceEvent) {
        val player = event.player ?: return
        if (core.shouldSkip(player)) return
        val hand = event.hand ?: return
        val held = core.heldIn(player, hand) ?: return
        if (!core.isTracked(held.type)) return
        core.scheduleSideDiff(
            player = player,
            materials = setOf(held.type),
            label = event.entity.type.name,
            loc = event.entity.location,
            ceiling = mapOf(held.type to 0),
            isEntity = true,
            trackStock = false,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onArmorStandManipulate(event: org.bukkit.event.player.PlayerArmorStandManipulateEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        core.considerTracked(event.playerItem, null, materials)
        core.considerTracked(event.armorStandItem, ceiling, materials)
        if (materials.isEmpty()) return
        core.scheduleSideDiff(player, materials, "ARMOR_STAND", event.rightClicked.location, ceiling, isEntity = true)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameRightClick(event: PlayerInteractEntityEvent) {
        val frame = event.rightClicked as? ItemFrame ?: return
        val player = event.player
        if (core.shouldSkip(player) || frame.isFixed) return
        if (!frame.item.type.isAir) return

        val held = core.heldIn(player, event.hand) ?: return
        if (held.type.isAir) return
        val outerTracked = core.isTracked(held.type)
        val contents = core.containedTracked(core.singleCopy(held))
        if (!outerTracked && contents.isEmpty()) return

        val trackedMats = buildSet {
            if (outerTracked) add(held.type)
            addAll(contents.keys)
        }
        val type = held.type
        val frameUuid = frame.uniqueId
        val startedAt = System.currentTimeMillis()
        val playerId = player.uniqueId
        val loc = frame.location
        val one = core.tallySingle(held)
        val creative = player.gameMode == GameMode.CREATIVE
        val preSnap = core.snapshotSide(player, trackedMats)
        val preTotal = preSnap.markCounts.values.sumOf { it.total }
        val window = LedgerFlowCore.SideWindow()
        core.openWindow(playerId, window)
        core.settle.begin(playerId)
        core.scheduler.runForEntityLater(frame, 1, Runnable {
            var handedOff = false
            try {
                val liveMatch = frame.isValid && frame.item.type == type
                val poppedSameTick = (framePoppedAt[frameUuid] ?: 0L) >= startedAt
                if (!liveMatch && !poppedSameTick) return@Runnable
                val finish = Runnable {
                    try {
                        core.closeWindow(playerId, window)
                        if (!creative) {
                            val postSnap = core.snapshotSide(player, trackedMats)
                            val postTotal = postSnap.markCounts.values.sumOf { it.total }
                            val adjustTotal = trackedMats.sumOf { window.adjust[it]?.total ?: 0 }
                            if (postTotal - preTotal - adjustTotal >= 0) return@Runnable
                            val meta = LedgerMetadata.fromLocation(loc)
                                .copy(containerType = "ITEM_FRAME", containerLocation = "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}")
                            core.appendDebits(playerId, LedgerAction.FRAME_PUT, type, core.byMaterial(one), meta)
                        }
                        core.stockOut(one)
                        if (liveMatch) frameContents[frameUuid] = FrameContent(type, 1, playerId, contents)
                    } finally {
                        core.settle.end(playerId)
                    }
                }
                handedOff = true
                if (core.scheduler.isFolia && !core.scheduler.isOwnedByCurrentRegion(player)) {
                    core.scheduler.runForEntity(player, finish, onRetired = Runnable {
                        core.closeWindow(playerId, window)
                        core.settle.end(playerId)
                    })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) {
                    core.closeWindow(playerId, window)
                    core.settle.end(playerId)
                }
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameDamageByPlayer(event: EntityDamageByEntityEvent) {
        val frame = event.entity as? ItemFrame ?: return
        if (frame.isFixed) return
        val damagerPlayer = event.damager as? Player
        if (damagerPlayer != null && core.shouldSkip(damagerPlayer)) return
        val item = frame.item
        if (item.type.isAir) return
        val outerTracked = core.isTracked(item.type)
        val contents = core.containedTracked(item)
        if (!outerTracked && contents.isEmpty()) return

        framePoppedAt[frame.uniqueId] = System.currentTimeMillis()
        frameContents.remove(frame.uniqueId)
        if (damagerPlayer?.gameMode == GameMode.CREATIVE) {
            core.drawDown(core.tally(item))
            return
        }
        val sourcePlayer = InventoryFlowHelper.resolveSourcePlayer(event.damager)
        val ctx = "FRAME_TAKE:${frame.location.world?.name},${frame.location.blockX},${frame.location.blockY},${frame.location.blockZ}"
        core.authorizeItemAndContents(item, frame.location, sourcePlayer, ctx)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameDamageNonEntity(event: EntityDamageEvent) {
        if (event is EntityDamageByEntityEvent) return
        val frame = event.entity as? ItemFrame ?: return
        if (frame.isFixed) return
        val item = frame.item
        if (item.type.isAir) return
        val outerTracked = core.isTracked(item.type)
        val contents = core.containedTracked(item)
        if (!outerTracked && contents.isEmpty()) return

        framePoppedAt[frame.uniqueId] = System.currentTimeMillis()
        frameContents.remove(frame.uniqueId)
        val ctx = "FRAME_TAKE:${frame.location.world?.name},${frame.location.blockX},${frame.location.blockY},${frame.location.blockZ}"
        core.authorizeItemAndContents(item, frame.location, null, ctx)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameBreakByEntity(event: HangingBreakByEntityEvent) {
        val frame = event.entity as? ItemFrame ?: return
        val removerPlayer = event.remover as? Player
        recordFrameBreakDrop(frame, InventoryFlowHelper.resolveSourcePlayer(event.remover), creativeBreak = removerPlayer?.gameMode == GameMode.CREATIVE)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameBreak(event: HangingBreakEvent) {
        if (event is HangingBreakByEntityEvent) return
        val frame = event.entity as? ItemFrame ?: return
        recordFrameBreakDrop(frame, null, creativeBreak = false)
    }

    private fun recordFrameBreakDrop(frame: ItemFrame, source: UUID?, creativeBreak: Boolean) {
        framePoppedAt[frame.uniqueId] = System.currentTimeMillis()
        val cached = frameContents.remove(frame.uniqueId)
        val item = frame.item
        val ctx = "FRAME_BREAK:${frame.location.world?.name},${frame.location.blockX},${frame.location.blockY},${frame.location.blockZ}"
        if (!item.type.isAir) {
            if (creativeBreak) {
                core.drawDown(core.tally(item))
            } else {
                core.authorizeItemAndContents(item, frame.location, source, ctx)
            }
        } else if (cached != null && !creativeBreak) {
            if (core.isTracked(cached.material)) {
                core.authorizeDrop(cached.material, cached.amount, frame.location, source, ctx)
            }
            for ((m, c) in cached.contents) {
                core.authorizeDrop(m, c, frame.location, source, ctx)
            }
        }
        if (!creativeBreak) {
            val frameMat = if (frame is org.bukkit.entity.GlowItemFrame) Material.GLOW_ITEM_FRAME else Material.ITEM_FRAME
            if (core.isTracked(frameMat)) core.authorizeDrop(frameMat, 1, frame.location, source, ctx)
        }
    }

    private fun authorizeContainerSpill(block: org.bukkit.block.Block, source: UUID?, action: String) {
        val type = block.type
        if (type.name.endsWith("SHULKER_BOX")) return
        val loc = block.location
        val ctx = "$action:${type.name}"
        when (val state = block.state) {
            is BlockInventoryHolder -> {
                val inv = (state as? Chest)?.blockInventory ?: runCatching { state.inventory }.getOrNull() ?: return
                for (stack in inv.contents) {
                    if (stack == null || stack.type.isAir) continue
                    core.authorizeItemAndContents(stack, loc, source, ctx)
                }
            }
            is Campfire -> {
                for (slot in 0 until state.size) {
                    val stack = state.getItem(slot) ?: continue
                    if (stack.type.isAir) continue
                    core.authorizeItemAndContents(stack, loc, source, ctx)
                }
            }
            is BrushableBlock -> {
                val stack = runCatching { state.item }.getOrNull() ?: return
                if (stack.type.isAir) return
                core.authorizeItemAndContents(stack, loc, source, ctx)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockCook(event: BlockCookEvent) {
        val type = event.block.type
        if (type != Material.CAMPFIRE && type != Material.SOUL_CAMPFIRE) return
        val source = event.source
        if (core.isTracked(source.type) || core.containedTracked(source).isNotEmpty()) {
            core.drawDown(core.tallySingle(source))
        }
        core.authorizeItemAndContents(event.result, event.block.location, null, "CAMPFIRE_COOK")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onContainerBreak(event: BlockBreakEvent) {
        authorizeContainerSpill(event.block, event.player.uniqueId, "CONTAINER_BREAK")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onContainerEntityExplode(event: EntityExplodeEvent) {
        for (block in event.blockList()) authorizeContainerSpill(block, null, "CONTAINER_EXPLODE")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onContainerBlockExplode(event: BlockExplodeEvent) {
        for (block in event.blockList()) authorizeContainerSpill(block, null, "CONTAINER_EXPLODE")
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onVehicleContainerDestroy(event: VehicleDestroyEvent) {
        val holder = event.vehicle as? InventoryHolder ?: return
        val loc = event.vehicle.location
        val source = (event.attacker as? Player)?.uniqueId
        val ctx = "VEHICLE_BREAK:${event.vehicle.type.name}"
        for (stack in holder.inventory.contents) {
            if (stack == null || stack.type.isAir) continue
            core.authorizeItemAndContents(stack, loc, source, ctx)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDispense(event: BlockDispenseEvent) {
        val item = event.item
        val facing = (event.block.blockData as? Directional)?.facing
        val targetBlock = facing?.let { event.block.getRelative(it) }
        if (item.type.name.endsWith("SHULKER_BOX") && targetBlock != null && core.worldStock != null) {
            val owner = core.ownershipManager.getOwner(item)
            val targetLoc = targetBlock.location
            val shulkerType = item.type
            if (owner != null) {
                core.scheduler.runAtLocationLater(targetLoc, 1, Runnable {
                    if (targetLoc.block.type == shulkerType) {
                        core.drawDown(mapOf((owner to shulkerType) to 1))
                    } else if (targetLoc.block.state !is InventoryHolder) {
                        core.authorizeItemAndContents(item, targetLoc, null, "DISPENSER:${event.block.type.name}")
                    }
                })
                return
            }
        }
        if (targetBlock != null && targetBlock.state !is InventoryHolder) {
            core.authorizeItemAndContents(item, targetBlock.location, null, "DISPENSER:${event.block.type.name}")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonExtend(event: BlockPistonExtendEvent) {
        for (block in event.blocks) authorizePistonBreak(block)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPistonRetract(event: BlockPistonRetractEvent) {
        for (block in event.blocks) authorizePistonBreak(block)
    }

    private fun authorizePistonBreak(block: org.bukkit.block.Block) {
        val type = block.type
        if (!type.name.endsWith("SHULKER_BOX") && type != Material.DRAGON_EGG) return
        if (core.isTracked(type)) core.authorizeDrop(type, 1, block.location, null, "PISTON_BREAK:${type.name}")
    }

    fun registerSulfurCubeSwallow() {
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
                    core.appendDebits(player.uniqueId, LedgerAction.ENTITY_PUT, oneStack.type, core.byMaterial(one), meta)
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
        val preSnap = core.snapshotSide(player, trackedMats)
        val preTotal = preSnap.markCounts.values.sumOf { it.total }
        val window = LedgerFlowCore.SideWindow()
        core.openWindow(playerId, window)
        core.settle.begin(playerId)
        core.scheduler.runForEntityLater(player, 1, Runnable {
            try {
                core.closeWindow(playerId, window)
                if (!creative) {
                    val postSnap = core.snapshotSide(player, trackedMats)
                    val postTotal = postSnap.markCounts.values.sumOf { it.total }
                    val adjustTotal = trackedMats.sumOf { window.adjust[it]?.total ?: 0 }
                    if (postTotal - preTotal - adjustTotal >= 0) return@Runnable
                    val meta = LedgerMetadata.fromLocation(loc).withContainer("SULFUR_CUBE", loc)
                    core.appendDebits(playerId, LedgerAction.ENTITY_PUT, inner.type, core.byMaterial(innerTally), meta)
                }
                core.stockOut(innerTally)
            } finally {
                core.settle.end(playerId)
            }
        })
    }

    fun registerOptionalListeners(register: (Listener) -> Unit, createSpigotBeacon: () -> Listener) {
        degradedHooksList.clear()
        registerSulfurCubeSwallow()
        if (SulfurCubeAccess.bucketMaterial != null &&
            (!SulfurCubeAccess.hasContentsSupport || shearDropsMethod == null)
        ) {
            degradedHooksList.add("Sulfur Cubes (Paper 26.2+ required)")
            core.logger.warning(
                "[Ledger] Sulfur Cube tracking needs Paper 26.2 or newer on this server build." +
                    " Sulfur Cube swallows, shears, and bucket contents will not be tracked."
            )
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
            core.appendAsync(player.uniqueId, LedgerAction.CONSUME, payment.type, -1, meta)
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
                core.authorizeItemAndContents(item, loc, sourcePlayer, ctx)
            }
        }
    }

    private companion object {
        const val FRAME_CACHE_TTL_MS = 30 * 60_000L
        const val MAX_FRAME_CACHE_ENTRIES = 4_096
    }
}
