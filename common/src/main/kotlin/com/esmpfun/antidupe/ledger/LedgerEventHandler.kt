package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BlockFace
import org.bukkit.block.Container
import org.bukkit.block.DecoratedPot
import org.bukkit.block.DoubleChest
import org.bukkit.entity.AbstractHorse
import org.bukkit.entity.Boat
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.minecart.HopperMinecart
import org.bukkit.entity.minecart.StorageMinecart
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockDispenseEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.block.BlockExplodeEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.enchantment.EnchantItemEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityExplodeEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.ItemDespawnEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.inventory.FurnaceExtractEvent
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import org.bukkit.event.vehicle.VehicleDestroyEvent
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.logging.Logger

class LedgerEventHandler(
    private val plugin: Plugin,
    private val ledgerStorage: LedgerStorage,
    private val ownershipManager: OwnershipManager,
    private val reconciliationEngine: ReconciliationEngine,
    private val witnessManager: WitnessManager,
    private val trackedMaterials: Set<Material>,
    private val logger: Logger,
    private val scope: CoroutineScope,
    private val scheduler: PlatformScheduler,
    private val reconcileOnPickup: Boolean = true,
    private val reconcileOnInventoryClose: Boolean = false,
    private val flagSuspiciousPatterns: Boolean = true,
    private val hopperMode: HopperMode = HopperMode.LOG,
    private val blockCollectToCursor: Boolean = false,
    private val settle: SettleTracker = SettleTracker(),
    private val worldStock: WorldStock? = null
) : Listener {

    enum class HopperMode {
        OFF,
        LOG,
        BLOCK
    }

    private fun isTracked(material: Material): Boolean = material in trackedMaterials
    /** Creative is recorded like survival; the record is reset when the player leaves it. */
    private fun shouldSkip(player: Player): Boolean = player.gameMode == GameMode.SPECTATOR

    private fun witnessedMetadata(
        player: Player,
        action: LedgerAction,
        base: LedgerMetadata,
        itemDetails: String
    ): LedgerMetadata {
        val actionId = UUID.randomUUID()
        val attestation = witnessManager.attestAction(player, actionId, action, player.location, itemDetails)
        return base.withWitnesses(attestation.witnesses, attestation.trustLevel.name, attestation.signature)
    }

    private fun appendAsync(
        player: UUID,
        action: LedgerAction,
        material: Material,
        quantity: Int,
        metadata: LedgerMetadata
    ) {
        settle.begin(player)
        scope.launch {
            try {
                ledgerStorage.appendBuilt(player, action, material, quantity, metadata)
            } catch (e: Exception) {
                logger.warning("[Ledger] append failed: ${e.message}")
            } finally {
                settle.end(player)
            }
        }
    }

    private fun tally(stack: ItemStack?): MutableMap<Pair<UUID, Material>, Int> =
        HashMap<Pair<UUID, Material>, Int>().also { ownershipManager.tallyOwners(stack, ::isTracked, it) }

    private fun singleCopy(stack: ItemStack): ItemStack =
        if (stack.amount > 1) stack.clone().also { it.amount = 1 } else stack

    /** Tally of a stack that moves one item at a time, as into a frame or a pot. */
    private fun tallySingle(stack: ItemStack): Map<Pair<UUID, Material>, Int> =
        tally(singleCopy(stack))

    /** Only what a single placed block carries inside it; the block itself comes back as a freshly mined drop. */
    private fun tallyNested(stack: ItemStack): Map<Pair<UUID, Material>, Int> {
        val one = singleCopy(stack)
        val t = tally(one)
        val owner = ownershipManager.getOwner(one)
        if (owner != null && isTracked(one.type)) t.merge(owner to one.type, -1, Int::plus)
        return t.filterValues { it > 0 }
    }

    /** How many of [stack]'s tracked items, nested ones included, carry a trusted mark, by material. */
    private fun markedByMaterial(stack: ItemStack): Map<Material, Int> =
        byMaterial(tally(stack))

    private fun byMaterial(tally: Map<Pair<UUID, Material>, Int>): Map<Material, Int> {
        val out = HashMap<Material, Int>()
        for ((key, n) in tally) if (n > 0) out.merge(key.second, n, Int::plus)
        return out
    }

    /** [stack]'s tracked items, nested ones included, split by mark as seen from [holder]. */
    private fun markCountsOf(stack: ItemStack, holder: UUID): Map<Material, MarkCounts> {
        val totals = HashMap<Material, Int>()
        if (isTracked(stack.type)) totals[stack.type] = stack.amount
        for ((m, c) in containedTracked(stack)) totals.merge(m, c, Int::plus)
        return splitByMark(totals, tally(stack), holder)
    }

    private fun splitByMark(
        totals: Map<Material, Int>, owners: Map<Pair<UUID, Material>, Int>, holder: UUID
    ): Map<Material, MarkCounts> = totals.mapValues { (mat, total) ->
        var own = 0
        var foreign = 0
        for ((key, n) in owners) {
            if (key.second != mat) continue
            if (key.first == holder) own += n else foreign += n
        }
        MarkCounts(own, foreign, maxOf(0, total - own - foreign))
    }

    /** The player's side (inventory, cursor, optional station input slots, and anything packed inside) split by mark. */
    private fun sideCounts(
        player: Player,
        materials: Set<Material>,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false
    ): Map<Material, MarkCounts> {
        val totals = materials.associateWith { countPlayerSide(player, it, cursor, includePersonalInputs) }
        return splitByMark(totals, tallyPlayerSide(player, materials, cursor, includePersonalInputs), player.uniqueId)
    }

    /** Debits only the marked part of what left: unmarked items were never credited. */
    private fun appendDebits(
        player: UUID, action: LedgerAction, outer: Material?, debits: Map<Material, Int>, meta: LedgerMetadata
    ) {
        for ((material, count) in debits) {
            if (count <= 0) continue
            val m = if (outer != null && material != outer) meta.copy(notes = listOfNotNull(meta.notes, "CONTENTS_OF:$outer").joinToString("|")) else meta
            appendAsync(player, action, material, -count, m)
        }
    }

    private fun tallyPlayerSide(
        player: Player,
        materials: Set<Material>,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false
    ): MutableMap<Pair<UUID, Material>, Int> {
        val sink = HashMap<Pair<UUID, Material>, Int>()
        fun consider(stack: ItemStack?) {
            if (stack == null || (stack.type !in materials && !mightHoldItems(stack))) return
            ownershipManager.tallyOwners(stack, ::isTracked, sink)
        }
        player.inventory.contents.forEach { consider(it) }
        consider(cursor)
        if (includePersonalInputs) {
            val top = player.openInventory.topInventory
            for (slot in ownershipManager.personalInputSlots(top)) consider(top.getItem(slot))
        }
        sink.keys.removeIf { it.second !in materials }
        return sink
    }

    private fun locationLabel(loc: Location): String =
        "${loc.world?.name ?: "?"} ${loc.blockX}, ${loc.blockY}, ${loc.blockZ}"

    private val stockQueue = SerialQueue(scope)

    private fun stockOut(tally: Map<Pair<UUID, Material>, Int>) {
        val ws = worldStock ?: return
        if (tally.isEmpty()) return
        stockQueue.enqueue {
            try { ws.out(tally) } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    private fun stockBack(actor: UUID, tally: Map<Pair<UUID, Material>, Int>, where: String?) {
        val ws = worldStock ?: return
        if (tally.isEmpty()) return
        stockQueue.enqueue {
            try { ws.back(actor, tally, where) } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    /**
     * Books the change in who owns the tagged items on a player's side. [after] must be counted
     * before any retagging, or the taker's new tag hides whose items came out.
     */
    private fun settleStock(
        actor: UUID,
        before: Map<Pair<UUID, Material>, Int>,
        after: Map<Pair<UUID, Material>, Int>,
        adjust: Map<Pair<UUID, Material>, Int>,
        where: String?,
        ceiling: Map<Material, Int>?
    ) {
        val ws = worldStock ?: return
        val out = HashMap<Pair<UUID, Material>, Int>()
        val back = HashMap<Pair<UUID, Material>, Int>()
        for (key in before.keys + after.keys + adjust.keys) {
            val d = (after[key] ?: 0) - (before[key] ?: 0) - (adjust[key] ?: 0)
            if (d < 0) out[key] = -d else if (d > 0) back[key] = d
        }
        if (ceiling != null) {
            // Nothing can come out of a container beyond what it held.
            for ((material, cap) in ceiling) {
                var room = cap
                for (key in back.keys.filter { it.second == material }) {
                    val taken = minOf(back.getValue(key), room)
                    back[key] = taken
                    room -= taken
                }
            }
            back.entries.removeIf { it.value <= 0 }
        }
        if (out.isEmpty() && back.isEmpty()) return
        stockQueue.enqueue {
            try { ws.applySettle(actor, out, back, where) } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    private fun mightHoldItems(type: Material): Boolean =
        type.name.endsWith("SHULKER_BOX") || type.name.endsWith("BUNDLE") ||
        type == SulfurCubeAccess.bucketMaterial

    private fun mightHoldItems(stack: ItemStack): Boolean {
        if (mightHoldItems(stack.type)) return true
        if (!stack.hasItemMeta()) return false
        val meta = stack.itemMeta ?: return false
        return meta is BlockStateMeta && meta.hasBlockState()
    }

    /**
     * Tracked materials stored inside an item, recursively. The deep inventory scan counts these
     * as the holder's possessions, so every ledger move of the outer item must move them too.
     */
    private fun containedTracked(
        stack: ItemStack,
        depth: Int = 0,
        budget: OwnershipManager.ScanBudget = OwnershipManager.ScanBudget()
    ): Map<Material, Int> {
        if (depth + 1 >= OwnershipManager.MAX_RECURSION_DEPTH || !mightHoldItems(stack) || !budget.tryConsume()) return emptyMap()
        val meta = stack.itemMeta ?: return emptyMap()
        val multiplier = stack.amount.coerceAtLeast(1)
        val counts = HashMap<Material, Int>()
        fun addInner(inner: ItemStack?) {
            if (inner == null || inner.type.isAir) return
            if (isTracked(inner.type)) {
                counts.merge(inner.type, OwnershipManager.safeMultiply(inner.amount, multiplier), Int::plus)
            }
            for ((m, c) in containedTracked(inner, depth + 1, budget)) {
                counts.merge(m, OwnershipManager.safeMultiply(c, multiplier), Int::plus)
            }
        }
        if (meta is BlockStateMeta && meta.hasBlockState()) {
            when (val state = runCatching { meta.blockState }.getOrNull()) {
                is org.bukkit.inventory.BlockInventoryHolder ->
                    runCatching { state.inventory.contents }.getOrNull()?.forEach { addInner(it) }
                is org.bukkit.block.Campfire ->
                    for (slot in 0 until state.size) addInner(state.getItem(slot))
                is org.bukkit.block.BrushableBlock ->
                    addInner(runCatching { state.item }.getOrNull())
            }
        }
        if (meta is BundleMeta) meta.items.forEach { addInner(it) }
        addInner(SulfurCubeAccess.absorbedItem(stack, logger))
        return counts
    }

    private fun appendContents(
        player: UUID, action: LedgerAction,
        contents: Map<Material, Int>, sign: Int, meta: LedgerMetadata
    ) {
        for ((material, count) in contents) appendAsync(player, action, material, sign * count, meta)
    }

    /**
     * BlockDropItemEvent rather than BlockBreakEvent plus `block.getDrops(tool)`: getDrops rolls
     * fresh random loot that can disagree with what actually dropped, and the stacks it returns
     * are detached copies, so tagging them never reaches the real item entities.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDropItem(event: BlockDropItemEvent) {
        val player = event.player
        if (shouldSkip(player)) return

        val brokenType = event.blockState.type
        val tool = player.inventory.itemInMainHand
        val minedTally = HashMap<Pair<UUID, Material>, Int>()
        for (itemEntity in event.items) {
            val stack = itemEntity.itemStack
            if (!isTracked(stack.type)) continue
            val existingOwner = ownershipManager.getOwner(stack)
            if (existingOwner == null) {
                ownershipManager.setOwner(stack, player.uniqueId)
                itemEntity.itemStack = stack
                // Freshly tagged and lying in the world, so it counts as stored until picked up.
                minedTally.merge(player.uniqueId to stack.type, stack.amount, Int::plus)
            } else if (stack.type == brokenType) {
                // A placed block that kept its tag, like a shulker box. Placing it only counted its
                // contents, so the box itself re-enters the world here, still its owner's.
                minedTally.merge(existingOwner to stack.type, stack.amount, Int::plus)
            }
            // A tagged drop of another type was stored inside the block, like a pot's contents, and
            // was counted when it went in, so it keeps its owner and changes nothing here.

            // No MINE entry on purpose: the credit happens at pickup, which inherits the
            // source context through the expected drop.
            authorizeDrop(
                material = stack.type, amount = stack.amount,
                loc = itemEntity.location, sourcePlayer = player.uniqueId,
                sourceAction = LedgerAction.MINE,
                sourceContext = "MINE:${brokenType.name}|TOOL:${tool.type.name}"
            )
        }
        stockOut(minedTally)
    }

    /**
     * Credited from what really lands on the player's side a tick later, not from the click: a
     * click with a full inventory, a held item that does not match, or a shift-click with no room
     * crafts nothing, yet still fires this event.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCraft(event: CraftItemEvent) {
        val player = event.whoClicked as? Player ?: return
        if (shouldSkip(player)) return
        if (event.action == InventoryAction.NOTHING) return

        // Tag the computed result, never a clone of event.recipe.result: recipes that build the
        // result dynamically copy data onto it that the static one lacks, and the shulker recolor
        // recipe carries the input's contents that way. Overwriting with recipe.result loses them.
        var actual = event.currentItem ?: event.recipe.result
        if (actual.type.isAir) return
        // A dye recipe copies the source box's components, including its old material signature.
        // Correct the computed result before either normal or shift-click processing.
        if (actual.type.name.endsWith("SHULKER_BOX")) {
            ownershipManager.recoloredBox(event.inventory.matrix, actual)?.let {
                actual = it
                event.currentItem = it
            }
        }
        val output = actual.type
        val outputTracked = isTracked(output)

        val materials = HashSet<Material>()
        if (outputTracked) materials.add(output)
        materials.addAll(containedTracked(actual).keys)
        for (stack in event.inventory.matrix) {
            if (stack == null || stack.type.isAir) continue
            if (isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(containedTracked(stack).keys)
        }
        if (materials.isEmpty()) return

        val outputInMatrix = event.inventory.matrix.any { it != null && it.type == output }
        if (outputTracked && !event.isShiftClick && !outputInMatrix) {
            // Lets repeated clicks stack onto a held result. A shift-craft rebuilds the rest from
            // the recipe untagged; those are retagged once they land.
            val taggedResult = actual.clone()
            ownershipManager.setOwner(taggedResult, player.uniqueId)
            event.currentItem = taggedResult
        }

        scheduleStationDiff(
            player = player,
            inv = event.view.topInventory,
            type = event.view.topInventory.type,
            isCraft = true,
            materials = materials,
            outputMaterial = if (outputTracked) output else null
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player ?: return
        if (shouldSkip(player)) return

        val item = event.item.itemStack
        val outerTracked = isTracked(item.type)
        val pickedContents = containedTracked(item)
        // An untracked holder such as a bundle still carries tracked contents that must move.
        if (!outerTracked && pickedContents.isEmpty()) return
        val pickedTally = tally(item)

        val previousOwner = if (outerTracked) ownershipManager.getOwner(item)
            else ownershipManager.firstNestedOwner(item, player.uniqueId, ::isTracked)
        val base = LedgerMetadata.fromLocation(event.item.location).let {
            if (previousOwner != null && previousOwner != player.uniqueId) it.withRelatedPlayer(previousOwner) else it
        }
        var meta = witnessedMetadata(player, LedgerAction.PICKUP, base, "${item.amount}x${item.type.name}")

        if (outerTracked && previousOwner == null && meta.trustLevel == "SOLO") {
            meta = meta.copy(notes = "UNTRACKED_SOLO_PICKUP")
            logger.warning("[PoW] ${player.name} picked up untracked ${item.type} with no witnesses")
        }

        val receipt = PickupReceipt(item.amount, event.remaining)
        val pickupAt = System.currentTimeMillis()
        // Only part fits: the rest stays on the ground with its own owner's mark, so the part that
        // arrives is given the picker's mark once it is in the inventory instead.
        val partial = event.remaining > 0
        if (!partial) {
            if (outerTracked) ownershipManager.setOwner(item, player.uniqueId)
            // The contents are credited below, so they must count as the picker's own too.
            if (pickedContents.isNotEmpty()) ownershipManager.retagNested(item, player.uniqueId, ::isTracked)
            // getItemStack can hand back a detached copy, so write the tagged stack back.
            event.item.itemStack = item
        }

        val itemEntity = event.item
        val capturedMaterial = item.type
        val capturedPlayerId = player.uniqueId
        // Settlement may run before the item's scheduled task. Use the final cancellation
        // state and the same capped measurement for retagging, click diffs and the credit.
        fun confirmed(): Int {
            if (event.isCancelled) return 0
            // Never inspect a different region's item from a player callback.
            if (scheduler.isFolia && !org.bukkit.Bukkit.isOwnedByCurrentRegion(itemEntity)) return receipt.offered
            return receipt.confirmed(if (itemEntity.isValid) itemEntity.itemStack.amount else 0, false)
        }
        for (window in windowsOf(capturedPlayerId)) {
            window.pickups.add {
                val arriving = confirmed()
                if (arriving > 0 && outerTracked) {
                    val arrivingAs = when {
                        !partial || previousOwner == capturedPlayerId -> MarkCounts(own = arriving)
                        previousOwner != null -> MarkCounts(foreign = arriving)
                        else -> MarkCounts(unmarked = arriving)
                    }
                    window.adjust.merge(capturedMaterial, arrivingAs, MarkCounts::plus)
                    val ownerKey = if (!partial) capturedPlayerId else previousOwner
                    if (ownerKey != null) window.ownerAdjust.merge(ownerKey to capturedMaterial, arriving, Int::plus)
                }
                if (!partial && arriving > 0) {
                    for ((m, c) in pickedContents) {
                        window.adjust.merge(m, MarkCounts(own = c), MarkCounts::plus)
                        window.ownerAdjust.merge(capturedPlayerId to m, c, Int::plus)
                    }
                }
            }
        }
        // Deferred a tick because a plugin at a later priority can cancel the pickup, after which
        // the item survives in the player's hitbox and the event re-fires every tick. Acting at
        // event time would credit items that never arrived and flag every re-fire as a dupe.
        val baseMeta = meta
        val capturedContents = pickedContents
        val entityUuid = itemEntity.uniqueId
        val pickupLoc = itemEntity.location.clone()
        val checkAfterCredit = reconcileOnPickup
        // Items a player threw are their own drop coming back, already debited when thrown, and
        // never part of what a block or a mob produced nearby.
        val thrown = runCatching { itemEntity.thrower }.getOrNull() != null

        settle.begin(capturedPlayerId)
        scheduler.runForEntityLater(itemEntity, 1, Runnable {
            val survived = itemEntity.isValid
            val amountAfter = if (survived) itemEntity.itemStack.amount else 0
            val consumed = receipt.confirmed(amountAfter, event.isCancelled)
            val finalPickup = receipt.finalPickup(survived)
            if (consumed <= 0) {
                settle.end(capturedPlayerId)
                return@Runnable
            }

            val match = if (thrown) null else matchPickup(capturedMaterial, consumed, pickupLoc)
            val excess = match?.excess ?: 0
            val creditAmount = (consumed - excess).coerceAtLeast(0)

            var deferredMeta = baseMeta
            if (excess > 0) {
                val src = match?.sourceContext ?: "UNKNOWN_SOURCE"
                logger.warning("[DUPE] ${player.name} picked up $excess $capturedMaterial beyond what nearby sources produced ($src)")
                reconciliationEngine.flagDropExcess(player, capturedMaterial, excess, src)
                deferredMeta = deferredMeta.copy(notes = listOfNotNull(deferredMeta.notes, "SOURCE_EXCESS:$excess", match?.sourceContext)
                    .joinToString("|"))
            } else if (match != null) {
                deferredMeta = deferredMeta.copy(notes = listOfNotNull(deferredMeta.notes, match.sourceContext).joinToString("|").ifBlank { null })
            }
            val finalMeta = deferredMeta
            // A box picked up beyond what any source dropped is itself a copy, and so is all it holds.
            val creditContents = !(outerTracked && excess > 0 && creditAmount == 0)

            fun finalizePickup(actualOuterCredit: Int) {
                scope.launch {
                    var credited = false
                    try {
                        // A partial pickup leaves the remainder on the ground under the same entity UUID,
                        // so only record consumption once the entity is gone, while still checking if
                        // this UUID was already consumed earlier.
                        val prev = try {
                            if (finalPickup) {
                                ledgerStorage.markEntityPickup(entityUuid, capturedPlayerId, capturedMaterial, consumed)
                            } else {
                                // The last collector may already have recorded the same entity.
                                ledgerStorage.getEntityPickup(entityUuid)?.takeIf { it.pickedUpAt < pickupAt }
                            }
                        } catch (e: Exception) {
                            logger.warning("[Ledger] entity pickup check failed: ${e.message}")
                            null
                        }

                        if (prev != null) {
                            val nowMs = System.currentTimeMillis()
                            flaggedDupeEntities.entries.removeIf { nowMs - it.value > dupeAlertSuppressMs }
                            if (flaggedDupeEntities.putIfAbsent(entityUuid, nowMs) == null) {
                                scheduler.runMain(Runnable {
                                    val online = plugin.server.getPlayer(capturedPlayerId) ?: return@Runnable
                                    logger.severe("[DUPE] ${online.name} picked up entity $entityUuid which was previously consumed by ${prev.playerUuid} ${(System.currentTimeMillis() - prev.pickedUpAt) / 1000}s ago")
                                    reconciliationEngine.flagEntityDupe(online, capturedMaterial, consumed, prev)
                                })
                            }
                            return@launch
                        }

                        if (actualOuterCredit > 0 && outerTracked) {
                            try {
                                ledgerStorage.appendBuilt(capturedPlayerId, LedgerAction.PICKUP, capturedMaterial, actualOuterCredit, finalMeta)
                            } catch (e: Exception) {
                                logger.warning("[Ledger] PICKUP append failed: ${e.message}")
                            }
                        }
                        if (capturedContents.isNotEmpty() && creditContents) {
                            val contentsMeta = finalMeta.copy(notes = listOfNotNull(finalMeta.notes, "CONTENTS_OF:$capturedMaterial").joinToString("|"))
                            for ((material, count) in capturedContents) {
                                try {
                                    ledgerStorage.appendBuilt(capturedPlayerId, LedgerAction.PICKUP, material, count, contentsMeta)
                                } catch (e: Exception) {
                                    logger.warning("[Ledger] PICKUP append failed: ${e.message}")
                                }
                            }
                        }
                        credited = true
                    } finally {
                        settle.end(capturedPlayerId)
                    }
                    // Only once the credit is written: checking at event time sees the tagged item
                    // but not yet the credit, and alerts on every pickup above the threshold.
                    if (credited) {
                        val cameBack = if (!finalPickup) {
                            val outer = previousOwner?.let { it to capturedMaterial }
                            if (outer != null && pickedTally.containsKey(outer)) mapOf(outer to consumed) else emptyMap()
                        } else pickedTally
                        stockBack(capturedPlayerId, cameBack, locationLabel(pickupLoc))
                    }
                    if (credited && checkAfterCredit && player.isOnline) reconciliationEngine.reconcileAsync(player)
                }
            }

            if (partial && outerTracked && previousOwner != capturedPlayerId && creditAmount > 0) {
                try {
                    scheduler.runForEntity(
                        player,
                        Runnable {
                            val retagged = try {
                                retagTaken(player, capturedMaterial, creditAmount).retagged
                            } catch (e: Exception) {
                                logger.warning("[Ledger] partial pickup retag failed: ${e.message}")
                                0
                            }
                            finalizePickup(retagged)
                        },
                        onRetired = Runnable { finalizePickup(0) }
                    )
                } catch (e: Exception) {
                    settle.end(capturedPlayerId)
                    throw e
                }
            } else {
                finalizePickup(creditAmount)
            }
        })

        // Playing alone never adds suspicion: the pattern only counts when someone could have seen it.
        if (flagSuspiciousPatterns && witnessManager.othersNearby(player)) {
            val pattern = witnessManager.hasSuspiciousPattern(player.uniqueId)
            if (pattern.suspicious) {
                logger.fine("[PoW] Pattern signal for ${player.name}: ${pattern.reason}")
                reconciliationEngine.flagWitnessPattern(player.uniqueId)
            }
        }

    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDeath(event: org.bukkit.event.entity.EntityDeathEvent) {
        if ((event as? org.bukkit.event.Cancellable)?.isCancelled == true) return
        if (event is org.bukkit.event.entity.PlayerDeathEvent && event.keepInventory) return
        val dead = event.entity
        val killer = dead.killer?.uniqueId
        val loc = dead.location
        for (drop in event.drops) {
            if (!isTracked(drop.type)) continue
            authorizeDrop(
                material = drop.type, amount = drop.amount,
                loc = loc, sourcePlayer = killer,
                sourceAction = LedgerAction.LOOT,
                sourceContext = "MOB_DEATH:${dead.type.name}"
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLootGenerate(event: org.bukkit.event.world.LootGenerateEvent) {
        val loc = (event.inventoryHolder as? org.bukkit.block.BlockState)?.location
            ?: event.entity?.location
            ?: return
        for (item in event.loot) {
            if (item == null || !isTracked(item.type)) continue
            authorizeDrop(
                material = item.type, amount = item.amount,
                loc = loc, sourcePlayer = null,
                sourceAction = LedgerAction.LOOT,
                sourceContext = "LOOT_TABLE"
            )
        }
    }

    private class PendingPlaceDiff(val location: Location) : SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        val containerPre = ConcurrentHashMap<Material, Int>()
        val ownerPre = ConcurrentHashMap<Pair<UUID, Material>, Int>()
        val ownerPreMaterials: MutableSet<Material> = ConcurrentHashMap.newKeySet()
        val expectedOuterMarked = ConcurrentHashMap<Material, Int>()
        val nestedPending = java.util.Collections.synchronizedList(ArrayList<PlacedNestedSpec>())
        @Volatile var settled = false
    }

    private val pendingPlaces = ConcurrentHashMap<UUID, PendingPlaceDiff>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        // The server puts a refused placement back once the event returns.
        if (!event.canBuild()) return
        // A block placed against a shelf, bookshelf or jukebox means the click did not use it
        // (sneaking, or an item it does not take), so its move would only repeat this one.
        pendingSides[player.uniqueId]?.takeIf { it.location == event.blockAgainst.location }
            ?.let { discardSideDiff(player.uniqueId, it) }
        val item = event.itemInHand
        val placedOne = singleCopy(item)
        val outerTracked = isTracked(item.type)
        val contents = containedTracked(placedOne)
        if (!outerTracked && contents.isEmpty()) return

        val nestedTally = if (contents.isEmpty()) emptyMap() else tallyNested(placedOne)
        if (player.gameMode == GameMode.CREATIVE) {
            stockOut(nestedTally)
            return
        }

        val material = item.type
        val playerId = player.uniqueId
        val loc = event.blockPlaced.location
        val materials = HashSet<Material>()
        if (outerTracked) materials.add(material)
        materials.addAll(contents.keys)

        val pending = pendingPlaces.computeIfAbsent(playerId) {
            val fresh = PendingPlaceDiff(loc)
            openWindow(playerId, fresh)
            settle.begin(playerId)
            scheduler.runForEntityLater(player, 1, Runnable { settlePlaceDiff(player, fresh) })
            fresh
        }
        val freshMats = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (freshMats.isNotEmpty()) {
            for ((mat, counts) in sideCounts(player, freshMats)) pending.pre.putIfAbsent(mat, counts)
        }
        if (contents.isNotEmpty()) {
            val freshNestedMats = contents.keys.filter { pending.ownerPreMaterials.add(it) }.toSet()
            if (freshNestedMats.isNotEmpty()) {
                for ((key, amount) in tallyPlayerSide(player, freshNestedMats)) {
                    pending.ownerPre.putIfAbsent(key, amount)
                }
            }
        }
        if (contents.isNotEmpty() && !outerTracked && !pending.containerPre.containsKey(material)) {
            pending.containerPre.putIfAbsent(material, countPlayerSide(player, material))
        }
        if (outerTracked && ownershipManager.getOwner(item) != null) {
            pending.expectedOuterMarked.merge(material, 1, Int::plus)
        }
        if (contents.isNotEmpty()) {
            pending.nestedPending.add(PlacedNestedSpec(material, outerTracked, nestedTally))
        }
    }

    private fun settlePlaceDiff(player: Player, pending: PendingPlaceDiff) {
        try {
            if (pending.settled) return
            pending.settled = true
            val playerId = player.uniqueId
            pendingPlaces.remove(playerId, pending)
            closeWindow(playerId, pending)

            val post = sideCounts(player, pending.pre.keys)
            val remainingDebit = HashMap<Material, Int>()
            val totalDecrease = HashMap<Material, Int>()
            for ((mat, pre) in pending.pre) {
                val p = post[mat] ?: MarkCounts.ZERO
                val adj = pending.adjust[mat] ?: MarkCounts.ZERO
                val move = SideAccounting.settle(pre, p, adj)
                if (move.debit > 0) remainingDebit[mat] = move.debit
                val dec = maxOf(0, pre.total - p.total + adj.total)
                if (dec > 0) totalDecrease[mat] = dec
            }
            for ((outerMat, preCount) in pending.containerPre) {
                val dec = maxOf(0, preCount - countPlayerSide(player, outerMat))
                if (dec > 0) totalDecrease[outerMat] = dec
            }

            val meta = LedgerMetadata.fromLocation(pending.location)
            for ((mat, expected) in pending.expectedOuterMarked) {
                val avail = remainingDebit[mat] ?: 0
                val debit = minOf(avail, expected)
                if (debit <= 0) continue
                remainingDebit[mat] = avail - debit
                appendAsync(playerId, LedgerAction.PLACE, mat, -debit, meta)
            }
            val nestedSnapshot = synchronized(pending.nestedPending) { pending.nestedPending.toList() }
            if (nestedSnapshot.isNotEmpty()) {
                val ownerPost = tallyPlayerSide(player, pending.ownerPreMaterials)
                val remainingOwnerDecrease = HashMap<Pair<UUID, Material>, Int>()
                for (key in pending.ownerPre.keys + ownerPost.keys + pending.ownerAdjust.keys) {
                    val dec = (pending.ownerPre[key] ?: 0) - (ownerPost[key] ?: 0) + (pending.ownerAdjust[key] ?: 0)
                    if (dec > 0) remainingOwnerDecrease[key] = dec
                }
                val settledNested = PlaceNestedAccounting.settle(
                    nestedSnapshot, totalDecrease, remainingDebit, remainingOwnerDecrease
                )
                stockOut(settledNested.stockOut)
                for ((outerAndMat, debit) in settledNested.debitsByOuterAndMaterial) {
                    val (outer, mat) = outerAndMat
                    val m = if (mat != outer) meta.copy(notes = listOfNotNull(meta.notes, "CONTENTS_OF:$outer").joinToString("|")) else meta
                    appendAsync(playerId, LedgerAction.PLACE, mat, -debit, m)
                }
            }
        } finally {
            settle.end(player.uniqueId)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        val item = event.itemDrop.itemStack
        val outerTracked = isTracked(item.type)
        val contents = containedTracked(item)
        if (!outerTracked && contents.isEmpty()) return
        val dropTally = tally(item)
        val playerId = player.uniqueId
        val counts = markCountsOf(item, playerId)
        for (window in windowsOf(playerId)) {
            for ((m, c) in counts) {
                window.adjust.merge(m, StationAccounting.dropAdjustment(c), MarkCounts::plus)
            }
            for ((k, n) in dropTally) window.ownerAdjust.merge(k, -n, Int::plus)
        }
        // Written at once: a second drop can merge into the first, or the item can burn, within
        // the tick, and it left the inventory all the same.
        stockOut(dropTally)
        appendDebits(playerId, LedgerAction.DROP, item.type, byMaterial(dropTally),
            LedgerMetadata.fromLocation(event.itemDrop.location))
    }

    private val creativeExitTokens = ConcurrentHashMap<UUID, Long>()

    /**
     * Two ticks later, so a plugin that keeps a separate creative inventory has put the other one
     * back before it is counted.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGameModeChange(event: PlayerGameModeChangeEvent) {
        val player = event.player
        val playerId = player.uniqueId
        if (event.newGameMode == GameMode.CREATIVE) {
            creativeExitTokens.remove(playerId)
            reconciliationEngine.endLeavingCreative(playerId)
            return
        }
        if (player.gameMode != GameMode.CREATIVE) return
        val token = reconciliationEngine.beginLeavingCreative(playerId)
        creativeExitTokens[playerId] = token
        scheduler.runForEntityLater(
            player,
            2,
            Runnable {
                if (creativeExitTokens[playerId] != token) return@Runnable
                if (!player.isOnline || player.gameMode == GameMode.CREATIVE) {
                    creativeExitTokens.remove(playerId, token)
                    reconciliationEngine.endLeavingCreative(playerId, token)
                    return@Runnable
                }
                // Claim BEFORE closing so any overflow dropped from cursor/inputs already carries the mark.
                claimCarried(player)
                val top = player.openInventory.topInventory
                val cursorCount = if (!player.itemOnCursor.type.isAir) 1 else 0
                val personalInputs = ownershipManager.personalInputSlots(top)
                val inputCount = personalInputs.count { slot ->
                    top.getItem(slot)?.let { !it.type.isAir } == true
                }
                val outsideCount = cursorCount + inputCount
                if (outsideCount > 0) {
                    val emptyStorage = player.inventory.storageContents.count { it == null || it.type.isAir }
                    if (emptyStorage >= outsideCount) player.closeInventory()
                }
                scope.launch {
                    try {
                        reconciliationEngine.adoptAfterCreative(player, token)
                    } catch (e: Exception) {
                        reconciliationEngine.endLeavingCreative(playerId, token)
                        logger.warning("[Ledger] could not reset ${player.name}'s record after creative mode: ${e.message}")
                    } finally {
                        creativeExitTokens.remove(playerId, token)
                    }
                }
            },
            onRetired = Runnable {
                if (creativeExitTokens.remove(playerId, token)) {
                    reconciliationEngine.endLeavingCreative(playerId, token)
                }
            }
        )
    }

    /** Everything carried out of creative becomes the player's, including cursor, personal inputs, and nested items. */
    internal fun claimCarried(player: Player) {
        val id = player.uniqueId
        fun claimOne(stack: ItemStack): Boolean {
            if (stack.type.isAir) return false
            var changed = false
            if (isTracked(stack.type) && ownershipManager.getOwner(stack) != id) {
                ownershipManager.setOwner(stack, id)
                changed = true
            }
            if (mightHoldItems(stack) && ownershipManager.retagNested(stack, id, ::isTracked).changed) changed = true
            return changed
        }
        val inv = player.inventory
        val contents = inv.contents
        for (slot in contents.indices) {
            val stack = contents[slot] ?: continue
            if (claimOne(stack)) inv.setItem(slot, stack)
        }
        val cursor = player.itemOnCursor
        if (claimOne(cursor)) player.setItemOnCursor(cursor)
        val top = player.openInventory.topInventory
        for (slot in ownershipManager.personalInputSlots(top)) {
            val stack = top.getItem(slot) ?: continue
            if (claimOne(stack)) top.setItem(slot, stack)
        }
    }

    /**
     * PlayerDeathEvent extends EntityDeathEvent, so [onEntityDeath] has already authorized these
     * drops; this only adds the debit that keeps re-collecting them net zero.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerDeath(event: org.bukkit.event.entity.PlayerDeathEvent) {
        if (event.keepInventory) return
        val player = event.entity
        if (shouldSkip(player)) return
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = "DEATH_DROP")
        for (drop in event.drops) {
            val dropTally = tally(drop)
            stockOut(dropTally)
            appendDebits(player.uniqueId, LedgerAction.DROP, drop.type, byMaterial(dropTally), meta)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onConsume(event: PlayerItemConsumeEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        val item = event.item
        if (!isTracked(item.type) || ownershipManager.getOwner(item) == null) return

        appendAsync(
            player.uniqueId, LedgerAction.CONSUME, item.type, -1,
            LedgerMetadata.fromLocation(player.location)
        )
    }

    /**
     * Container transfers are recorded by snapshot-diff of the clicking player's own inventory and
     * cursor, not of the container: several players, hoppers and copper golems can change a
     * container in the same tick, but only this player changes their own side. Plugin GUIs (null
     * or custom holders) are deliberately not classified, because their item flow is
     * plugin-internal and a shop plugin declares grants through [ChainOfCustody.recordSystemGrant].
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        if (shouldSkip(player)) return
        // A creative middle-click copy takes nothing out, and the creative inventory screen never
        // touches a container.
        if (event is InventoryCreativeEvent || event.action == InventoryAction.CLONE_STACK) return

        val topInv = event.view.topInventory

        val stationResult = STATION_RESULT_SLOTS[topInv.type]
        if (stationResult != null) {
            handleStationClick(player, event, topInv.type, stationResult)
            return
        }

        val target = classifyTopInventory(topInv) ?: return

        val materials = HashSet<Material>()
        fun consider(stack: ItemStack?) {
            if (stack == null || stack.type == Material.AIR) return
            if (isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(containedTracked(stack).keys)
        }
        consider(event.currentItem)
        consider(event.cursor)
        if (event.click == ClickType.NUMBER_KEY && event.hotbarButton >= 0) {
            consider(player.inventory.getItem(event.hotbarButton))
        }
        if (event.click == ClickType.SWAP_OFFHAND) {
            consider(player.inventory.itemInOffHand)
        }
        if (materials.isEmpty()) return

        scheduleContainerDiff(player, topInv, target, materials)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryDrag(event: InventoryDragEvent) {
        val player = event.whoClicked as? Player ?: return
        if (shouldSkip(player)) return

        val topInv = event.view.topInventory
        val target = classifyTopInventory(topInv) ?: return
        if (event.rawSlots.none { it < topInv.size }) return

        val mat = event.oldCursor.type
        if (mat == Material.AIR) return
        val materials = HashSet<Material>()
        if (isTracked(mat)) materials.add(mat)
        materials.addAll(containedTracked(event.oldCursor).keys)
        if (materials.isEmpty()) return
        if (player.gameMode == GameMode.CREATIVE) countCreativeCopies(event, topInv.size)
        // The server shortens the held stack before this event fires, so count from the stack as it was.
        scheduleContainerDiff(player, topInv, target, materials, event.oldCursor)
    }

    /**
     * A creative middle-button drag fills slots without using up the held stack. Copies left in the
     * container count as stored, so taking them out later is not read as a storage dupe.
     */
    private fun countCreativeCopies(event: InventoryDragEvent, topSize: Int) {
        var topAdded = 0
        var bottomAdded = 0
        for ((raw, stack) in event.newItems) {
            val added = stack.amount - (event.view.getItem(raw)?.amount ?: 0)
            if (raw < topSize) topAdded += added else bottomAdded += added
        }
        val cursorUsed = event.oldCursor.amount - (event.cursor?.amount ?: 0)
        val copies = topAdded - (cursorUsed - bottomAdded).coerceIn(0, maxOf(topAdded, 0))
        if (copies <= 0) return
        val perCopy = tally(event.oldCursor.clone().also { it.amount = 1 })
        if (perCopy.isNotEmpty()) stockOut(perCopy.mapValues { it.value * copies })
    }

    /** Pickups and drops that move a player's side by themselves while a measured move settles. */
    private open class SideWindow {
        val pickups = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val adjust = ConcurrentHashMap<Material, MarkCounts>()
        /** The same by owner, for the stored-item count. */
        val ownerAdjust = ConcurrentHashMap<Pair<UUID, Material>, Int>()
    }

    private val sideWindows = ConcurrentHashMap<UUID, MutableSet<SideWindow>>()

    private fun openWindow(player: UUID, window: SideWindow) {
        sideWindows.compute(player) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(window) } }
    }

    private fun closeWindow(player: UUID, window: SideWindow) {
        sideWindows.computeIfPresent(player) { _, set -> set.remove(window); if (set.isEmpty()) null else set }
        while (true) (window.pickups.poll() ?: break).invoke()
    }

    private fun windowsOf(player: UUID): Collection<SideWindow> = sideWindows[player] ?: emptySet()

    /**
     * A marked drop from a container slot (Q over the chest) counts as a take this way, which is
     * right: the drop debit and a later pickup then net to zero.
     */
    private class PendingContainerDiff(
        val inventory: Inventory,
        val target: StorageTarget
    ) : SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        /** The container's count at every click in the window, summed: nobody can take more. */
        val takeCeiling = ConcurrentHashMap<Material, Int>()
        /** Who owned the tagged items on the player's side at the first click. */
        val ownerPre = ConcurrentHashMap<Pair<UUID, Material>, Int>()
        @Volatile var settled = false
    }

    private val pendingDiffs = ConcurrentHashMap<UUID, PendingContainerDiff>()
    private val stationCredits = StationCredits()
    private val shearDropsMethod: java.lang.reflect.Method? by lazy {
        runCatching { org.bukkit.event.player.PlayerShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }
    private val blockShearDropsMethod: java.lang.reflect.Method? by lazy {
        runCatching { org.bukkit.event.block.BlockShearEntityEvent::class.java.getMethod("getDrops") }.getOrNull()
    }

    private fun countInInventory(inv: Inventory, material: Material): Int {
        var total = 0
        for (stack in inv.contents) {
            if (stack == null) continue
            if (stack.type == material) total += stack.amount
            if (mightHoldItems(stack)) total += containedTracked(stack)[material] ?: 0
        }
        return total
    }

    private fun countPlayerSide(
        player: Player,
        material: Material,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false
    ): Int {
        var total = countInInventory(player.inventory, material)
        if (cursor.type == material) total += cursor.amount
        if (mightHoldItems(cursor)) total += containedTracked(cursor)[material] ?: 0
        if (includePersonalInputs) {
            val top = player.openInventory.topInventory
            for (slot in ownershipManager.personalInputSlots(top)) {
                val stack = top.getItem(slot) ?: continue
                if (stack.type == material) total += stack.amount
                if (mightHoldItems(stack)) total += containedTracked(stack)[material] ?: 0
            }
        }
        return total
    }

    private fun scheduleContainerDiff(
        player: Player, inv: Inventory, target: StorageTarget, materials: Set<Material>,
        cursor: ItemStack = player.itemOnCursor
    ) {
        val id = player.uniqueId
        pendingStations[id]?.let { settleStationDiffNow(player, it) }
        val existing = pendingDiffs[id]
        val pending = if (existing != null && existing.inventory === inv) existing else {
            // A second container within the same tick: the first one's clicks are all applied by
            // now, so it is settled here rather than both measuring the same end state.
            if (existing != null) settleContainerDiffNow(player, existing)
            val fresh = PendingContainerDiff(inv, target)
            pendingDiffs[id] = fresh
            openWindow(id, fresh)
            settle.begin(id)
            scheduler.runForEntityLater(player, 1, Runnable { settleContainerDiff(player, fresh) })
            fresh
        }
        // Each click is applied after this MONITOR handler returns, so these are pre-click counts.
        val fresh = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (fresh.isNotEmpty()) {
            for ((mat, counts) in sideCounts(player, fresh, cursor)) pending.pre.putIfAbsent(mat, counts)
            if (worldStock != null) {
                for ((key, amount) in tallyPlayerSide(player, fresh, cursor)) pending.ownerPre.merge(key, amount, Int::plus)
            }
        }
        for (mat in materials) pending.takeCeiling.merge(mat, countInInventory(inv, mat), ::maxOf)
    }

    private fun settleContainerDiff(player: Player, pending: PendingContainerDiff) {
        try {
            settleContainerDiffNow(player, pending)
        } finally {
            settle.end(player.uniqueId)
        }
    }

    private fun settleContainerDiffNow(player: Player, pending: PendingContainerDiff) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingDiffs.remove(id, pending)
        closeWindow(id, pending)
        if (worldStock != null) {
            settleStock(
                id, pending.ownerPre, tallyPlayerSide(player, pending.pre.keys),
                pending.ownerAdjust, pending.target.location?.let(::locationLabel), pending.takeCeiling
            )
        }
        val stationOutput = stationCredits.consume(id)
        val post = sideCounts(player, pending.pre.keys)
        for ((mat, pre) in pending.pre) {
            // Counted before any retagging, which would move items between the mark classes.
            val move = SideAccounting.settle(
                pre, post[mat] ?: MarkCounts.ZERO, pending.adjust[mat] ?: MarkCounts.ZERO,
                pending.takeCeiling[mat] ?: 0, stationOutput[mat] ?: 0
            )
            val retag = if (move.retag > 0) retagTaken(player, mat, move.retag) else RetagResult.NONE
            val credit = SideAccounting.creditAfterRetag(move, retag.retagged)
            if (move.debit > 0) recordPut(player, mat, move.debit, pending.target)
            if (credit > 0) recordTake(player, mat, credit, pending.target, retag.previousOwner)
        }
    }

    /**
     * Gives the taker's tag to up to [amount] of [material] they hold under someone else's tag or
     * none, so balance checks count what they were just credited for. Every slot counts, armor and
     * the second hand included. Loose stacks go first and an oversized one is split into a free
     * slot; whatever is left of the amount is then taken from inside shulker boxes and bundles.
     * Returns how many were retagged and one previous owner, if any.
     */
    private fun retagTaken(player: Player, material: Material, amount: Int): RetagResult {
        val id = player.uniqueId
        var remaining = amount
        var previous: UUID? = null

        val cursor = player.itemOnCursor
        if (cursor.type == material && cursor.amount <= remaining) {
            val owner = ownershipManager.getOwner(cursor)
            if (owner != id) {
                ownershipManager.setOwner(cursor, id)
                player.setItemOnCursor(cursor)
                remaining -= cursor.amount
                previous = owner
            }
        }

        val inv = player.inventory
        for (slot in 0 until inv.size) {
            if (remaining <= 0) break
            val stack = inv.getItem(slot) ?: continue
            if (stack.type != material) continue
            val owner = ownershipManager.getOwner(stack)
            if (owner == id) continue
            if (stack.amount <= remaining) {
                ownershipManager.setOwner(stack, id)
                inv.setItem(slot, stack)
                remaining -= stack.amount
            } else {
                val free = inv.firstEmpty()
                if (free < 0) continue
                val split = stack.clone().also { it.amount = remaining }
                ownershipManager.setOwner(split, id)
                stack.amount -= remaining
                inv.setItem(slot, stack)
                inv.setItem(free, split)
                remaining = 0
            }
            if (previous == null) previous = owner
        }
        if (remaining > 0) {
            val budget = hashMapOf(material to remaining)
            val holder = player.itemOnCursor
            if (mightHoldItems(holder)) {
                val result = ownershipManager.retagNested(holder, id, ::isTracked, budget)
                if (result.changed) {
                    player.setItemOnCursor(holder)
                    if (previous == null) previous = result.previousOwner
                }
            }
            for (slot in 0 until inv.size) {
                if ((budget[material] ?: 0) <= 0) break
                val stack = inv.getItem(slot) ?: continue
                if (!mightHoldItems(stack)) continue
                val result = ownershipManager.retagNested(stack, id, ::isTracked, budget)
                if (result.changed) {
                    inv.setItem(slot, stack)
                    if (previous == null) previous = result.previousOwner
                }
            }
            remaining = budget[material] ?: 0
        }
        if (remaining > 0) {
            logger.fine("[Ledger] ${player.name}: $remaining x $material taken could not be retagged")
        }
        return RetagResult(amount - remaining, previous)
    }

    private class RetagResult(val retagged: Int, val previousOwner: UUID?) {
        companion object { val NONE = RetagResult(0, null) }
    }

    private sealed class StorageTarget(val label: String, val location: Location?, val isEntity: Boolean)
    private class BlockContainerTarget(c: Container) : StorageTarget(c.type.name,
        try { c.location } catch (e: Exception) { null }, false)
    private class DoubleChestTarget(dc: DoubleChest) : StorageTarget("DOUBLE_CHEST",
        try { dc.location } catch (e: Exception) { null }, false)
    private class EntityContainerTarget(e: Entity) : StorageTarget(e.type.name, e.location, true)
    private object EnderChestTarget : StorageTarget("ENDER_CHEST", null, false)

    private fun classifyTopInventory(topInv: Inventory): StorageTarget? {
        if (topInv.type == InventoryType.ENDER_CHEST) return EnderChestTarget
        val holder = topInv.holder ?: return null
        if (holder is Container) return BlockContainerTarget(holder)
        // A double chest's combined inventory is held by DoubleChest, an InventoryHolder that is
        // not a Container, so it needs its own branch.
        if (holder is DoubleChest) return DoubleChestTarget(holder)
        val asEntity = holder as? Entity ?: return null
        if (asEntity is Player) return null
        // Only the storage and hopper minecart subtypes implement InventoryHolder, so the broad
        // Minecart interface is no good here. ChestBoat extends Boat, so `is Boat` covers it.
        val isStorage = asEntity is AbstractHorse || asEntity is Boat ||
            asEntity is StorageMinecart || asEntity is HopperMinecart
        if (!isStorage) return null
        return EntityContainerTarget(asEntity)
    }

    private companion object {
        private const val HOPPER_LOG_WINDOW_MS = 60_000L
        private val SHELF_NEIGHBOR_FACES = arrayOf(
            BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
        )

        /** Result-slot index per station; every slot below it is an input slot. */
        private val STATION_RESULT_SLOTS = mapOf(
            InventoryType.ANVIL to 2,
            InventoryType.SMITHING to 3,
            InventoryType.LOOM to 3,
            InventoryType.STONECUTTER to 1,
            InventoryType.CARTOGRAPHY to 2,
            InventoryType.GRINDSTONE to 2,
            InventoryType.MERCHANT to 2,
        )
    }

    private class PendingStationDiff(
        val inventory: Inventory,
        val type: InventoryType,
        val isCraft: Boolean,
        val location: Location
    ) : SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        val outputs: MutableSet<Material> = ConcurrentHashMap.newKeySet()
        @Volatile var settled = false
    }

    private val pendingStations = ConcurrentHashMap<UUID, PendingStationDiff>()

    private fun scheduleStationDiff(
        player: Player,
        inv: Inventory,
        type: InventoryType,
        isCraft: Boolean,
        materials: Set<Material>,
        outputMaterial: Material?
    ) {
        val id = player.uniqueId
        pendingDiffs[id]?.let { settleContainerDiffNow(player, it) }
        val existing = pendingStations[id]
        val pending = if (existing != null && existing.inventory === inv && existing.isCraft == isCraft) existing else {
            if (existing != null) settleStationDiffNow(player, existing)
            val fresh = PendingStationDiff(inv, type, isCraft, player.location)
            pendingStations[id] = fresh
            openWindow(id, fresh)
            settle.begin(id)
            scheduler.runForEntityLater(player, 1, Runnable { settleStationDiff(player, fresh) })
            fresh
        }
        val fresh = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (fresh.isNotEmpty()) {
            for ((mat, counts) in sideCounts(player, fresh, includePersonalInputs = true)) {
                pending.pre.putIfAbsent(mat, counts)
            }
        }
        if (outputMaterial != null) pending.outputs.add(outputMaterial)
    }

    private fun settleStationDiff(player: Player, pending: PendingStationDiff) {
        try {
            settleStationDiffNow(player, pending)
        } finally {
            settle.end(player.uniqueId)
        }
    }

    private fun settleStationDiffNow(player: Player, pending: PendingStationDiff) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingStations.remove(id, pending)
        closeWindow(id, pending)

        val post = sideCounts(player, pending.pre.keys, includePersonalInputs = true)
        for ((mat, pre) in pending.pre) {
            val move = StationAccounting.settle(pre, post[mat] ?: MarkCounts.ZERO, pending.adjust[mat] ?: MarkCounts.ZERO)
            val isOutput = mat in pending.outputs
            val retagged = if (isOutput && move.retag > 0) retagTaken(player, mat, move.retag).retagged else 0
            val credit = SideAccounting.creditAfterRetag(move, retagged)
            if (isOutput && credit > 0) {
                when {
                    pending.isCraft -> {
                        val meta = witnessedMetadata(
                            player, LedgerAction.CRAFT,
                            LedgerMetadata.fromLocation(pending.location),
                            "${credit}x${mat.name}"
                        )
                        appendAsync(id, LedgerAction.CRAFT, mat, credit, meta)
                        scope.launch {
                            val tmar = reconciliationEngine.checkTmar(player, mat, credit)
                            if (!tmar.allowed) {
                                logger.warning("[TMAR] ${player.name} exceeded $mat: ${tmar.projectedRate}/${tmar.limit}")
                            }
                        }
                    }
                    pending.type == InventoryType.MERCHANT -> {
                        val meta = LedgerMetadata.fromLocation(pending.location)
                            .copy(notes = "VILLAGER:MERCHANT")
                        appendAsync(id, LedgerAction.VILLAGER_TRADE, mat, credit, meta)
                    }
                    else -> {
                        val meta = LedgerMetadata.fromLocation(pending.location)
                            .copy(containerType = pending.type.name, notes = "STATION:${pending.type.name}")
                        appendAsync(id, LedgerAction.STATION_OUTPUT, mat, credit, meta)
                    }
                }
            }
            if (move.debit > 0) {
                val note = when {
                    pending.isCraft -> "CRAFT_INGREDIENT"
                    pending.type == InventoryType.MERCHANT -> "VILLAGER_PAYMENT"
                    else -> "STATION_INPUT:${pending.type.name}"
                }
                val meta = LedgerMetadata.fromLocation(pending.location)
                    .copy(containerType = if (pending.isCraft) null else pending.type.name, notes = note)
                appendAsync(id, LedgerAction.CONSUME, mat, -move.debit, meta)
            }
        }
    }

    private fun handleStationClick(player: Player, event: InventoryClickEvent, type: InventoryType, resultSlot: Int) {
        if (event.rawSlot != resultSlot || event.action == InventoryAction.NOTHING) return
        val current = event.currentItem ?: return
        if (current.type == Material.AIR) return
        val top = event.view.topInventory
        val output = current.type
        val outputTracked = isTracked(output)

        val materials = HashSet<Material>()
        if (outputTracked) materials.add(output)
        materials.addAll(containedTracked(current).keys)
        for (slot in 0 until minOf(resultSlot, top.size)) {
            val stack = top.getItem(slot) ?: continue
            if (stack.type.isAir) continue
            if (isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(containedTracked(stack).keys)
        }
        if (materials.isEmpty()) return

        scheduleStationDiff(
            player = player,
            inv = top,
            type = type,
            isCraft = false,
            materials = materials,
            outputMaterial = if (outputTracked) output else null
        )
    }

    private val subListeners = mutableListOf<Listener>()

    fun unregisterListeners() {
        org.bukkit.event.HandlerList.unregisterAll(this)
        subListeners.forEach { org.bukkit.event.HandlerList.unregisterAll(it) }
        subListeners.clear()
    }

    fun registerCollectBlocker() {
        if (!blockCollectToCursor) return
        val listener = CollectBlocker()
        subListeners.add(listener)
        plugin.server.pluginManager.registerEvents(listener, plugin)
        logger.info("[Ledger] Double-click gather is blocked for watched items")
    }

    private inner class CollectBlocker : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onCollect(event: InventoryClickEvent) {
            if (event.action != InventoryAction.COLLECT_TO_CURSOR) return
            val player = event.whoClicked as? Player ?: return
            if (shouldSkip(player)) return
            val gathered = event.cursor?.takeIf { it.type != Material.AIR } ?: event.currentItem ?: return
            if (!isTracked(gathered.type)) return
            event.isCancelled = true
        }
    }

    fun registerHopperListener() {
        val listener: Listener = when (hopperMode) {
            HopperMode.OFF -> return
            // Blocking runs at HIGH so other plugins still see the cancellation; logging runs at
            // MONITOR so it sees the settled outcome.
            HopperMode.BLOCK -> HopperBlockListener()
            HopperMode.LOG -> HopperLogListener()
        }
        subListeners.add(listener)
        plugin.server.pluginManager.registerEvents(listener, plugin)
        logger.info("[Ledger] Automated-transfer tracking: ${hopperMode.name}")
    }

    private val hopperTrail = ConcurrentHashMap<String, Long>()

    private inner class HopperBlockListener : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onMove(event: org.bukkit.event.inventory.InventoryMoveItemEvent) {
            if (!isTracked(event.item.type) && containedTracked(event.item).isEmpty()) return
            event.isCancelled = true
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onPickup(event: org.bukkit.event.inventory.InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            if (!isTracked(stack.type) && containedTracked(stack).isEmpty()) return
            event.isCancelled = true
        }
    }

    private inner class HopperLogListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onMove(event: org.bukkit.event.inventory.InventoryMoveItemEvent) {
            val stack = event.item
            val outerTracked = isTracked(stack.type)
            val nested = if (mightHoldItems(stack)) tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            val destination = try { event.destination.location } catch (e: Exception) { null }
            val where = destination?.let { "${it.world?.name}:${it.blockX},${it.blockY},${it.blockZ}" } ?: "unknown"
            val now = System.currentTimeMillis()
            val destType = event.destination.type.name

            if (outerTracked) {
                ownershipManager.getOwner(stack)?.let { owner ->
                    logHopperTransfer(owner, stack.type, where, destType, destination, now,
                        "AUTOMATED_TRANSFER:${stack.type.name}")
                }
            }
            for ((key, _) in nested) {
                logHopperTransfer(key.first, key.second, where, destType, destination, now,
                    "AUTOMATED_TRANSFER:${stack.type.name}->${key.second.name}")
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPickup(event: org.bukkit.event.inventory.InventoryPickupItemEvent) {
            val stack = event.item.itemStack
            val outerTracked = isTracked(stack.type)
            val nested = if (mightHoldItems(stack)) tallyNested(stack) else emptyMap()
            if (!outerTracked && nested.isEmpty()) return

            val destination = try { event.inventory.location } catch (e: Exception) { null }
            val where = destination?.let { "${it.world?.name}:${it.blockX},${it.blockY},${it.blockZ}" } ?: "unknown"
            val now = System.currentTimeMillis()
            val destType = event.inventory.type.name

            if (outerTracked) {
                ownershipManager.getOwner(stack)?.let { owner ->
                    logHopperTransfer(owner, stack.type, where, destType, destination, now,
                        "AUTOMATED_PICKUP:${stack.type.name}")
                }
            }
            for ((key, _) in nested) {
                logHopperTransfer(key.first, key.second, where, destType, destination, now,
                    "AUTOMATED_PICKUP:${stack.type.name}->${key.second.name}")
            }
        }

        private fun logHopperTransfer(
            owner: UUID,
            material: Material,
            where: String,
            destType: String,
            destination: Location?,
            now: Long,
            notes: String
        ) {
            val key = "$owner|${material.name}|$where"
            val last = hopperTrail[key]
            if (last != null && now - last < HOPPER_LOG_WINDOW_MS) return
            hopperTrail[key] = now

            // Quantity zero: the item moves between two containers, so no balance changes. The
            // entry exists only so the route shows up in the item's history.
            val meta = LedgerMetadata(notes = notes)
                .withContainer(destType, destination)
            appendAsync(owner, LedgerAction.TRANSFER, material, 0, meta)
        }
    }

    fun pruneHopperTrail() {
        val cutoff = System.currentTimeMillis() - (HOPPER_LOG_WINDOW_MS * 2)
        hopperTrail.entries.removeIf { it.value < cutoff }
    }

    /** Set while the server stops: every menu is closed then, and nobody is left to check. */
    @Volatile var shuttingDown = false

    @EventHandler(priority = EventPriority.MONITOR)
    fun onInventoryClose(event: org.bukkit.event.inventory.InventoryCloseEvent) {
        if (shuttingDown) return
        val player = event.player as? Player ?: return
        if (shouldSkip(player)) return
        val top = event.view.topInventory
        val inputSlots = ownershipManager.personalInputSlots(top)
        if (inputSlots.isNotEmpty() && pendingStations[player.uniqueId]?.inventory !== top) {
            val materials = HashSet<Material>()
            for (slot in inputSlots) {
                val stack = top.getItem(slot) ?: continue
                if (stack.type.isAir) continue
                if (isTracked(stack.type)) materials.add(stack.type)
                materials.addAll(containedTracked(stack).keys)
            }
            if (materials.isNotEmpty()) {
                val id = player.uniqueId
                val window = SideWindow()
                val pre = sideCounts(player, materials, includePersonalInputs = true)
                val ownersBefore = if (worldStock != null) {
                    tallyPlayerSide(player, materials, includePersonalInputs = true)
                } else emptyMap()
                val loc = player.location
                openWindow(id, window)
                settle.begin(id)
                scheduler.runForEntityLater(player, 1, Runnable {
                    try {
                        closeWindow(id, window)
                        val post = sideCounts(player, materials, includePersonalInputs = false)
                        val meta = LedgerMetadata.fromLocation(loc).copy(notes = "MENU_CLOSE_SPILL")
                        for ((mat, before) in pre) {
                            val move = SideAccounting.settle(before, post[mat] ?: MarkCounts.ZERO, window.adjust[mat] ?: MarkCounts.ZERO)
                            if (move.debit > 0) appendAsync(id, LedgerAction.DROP, mat, -move.debit, meta)
                        }
                        if (worldStock != null) {
                            val ownersAfter = tallyPlayerSide(player, materials, includePersonalInputs = false)
                            val out = HashMap<Pair<UUID, Material>, Int>()
                            for (key in ownersBefore.keys + ownersAfter.keys + window.ownerAdjust.keys) {
                                val d = (ownersAfter[key] ?: 0) - (ownersBefore[key] ?: 0) - (window.ownerAdjust[key] ?: 0)
                                if (d < 0) out[key] = -d
                            }
                            stockOut(out)
                        }
                    } finally {
                        settle.end(id)
                    }
                })
            }
        }
        if (!reconcileOnInventoryClose) return
        if (classifyTopInventory(top) == null) return
        reconciliationEngine.reconcileAsync(player)
    }

    /**
     * Registers listeners for Paper-only events reflectively so the class still loads on Spigot.
     * Villager trades are handled uniformly through STATION_RESULT_SLOTS for InventoryType.MERCHANT.
     */
    fun registerPaperOnlyListeners() {
        registerSulfurCubeSwallow()
        try {
            Class.forName("io.papermc.paper.event.player.PlayerChangeBeaconEffectEvent")
            val listener = BeaconListener()
            subListeners.add(listener)
            plugin.server.pluginManager.registerEvents(listener, plugin)
        } catch (e: ClassNotFoundException) {
            logger.fine("[Ledger] PlayerChangeBeaconEffectEvent unavailable - beacon payments won't be debited")
        }
        try {
            Class.forName("org.bukkit.event.block.CrafterCraftEvent")
            val listener = CrafterListener()
            subListeners.add(listener)
            plugin.server.pluginManager.registerEvents(listener, plugin)
        } catch (e: ClassNotFoundException) {
            logger.fine("[Ledger] CrafterCraftEvent unavailable - items used up by crafters stay counted as stored")
        }
    }

    private inner class BeaconListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onPay(event: io.papermc.paper.event.player.PlayerChangeBeaconEffectEvent) {
            if (!event.willConsumeItem()) return
            val player = event.player
            if (shouldSkip(player)) return
            val top = player.openInventory.topInventory
            if (top.type != InventoryType.BEACON) return
            val payment = top.getItem(0) ?: return
            if (!isTracked(payment.type) || ownershipManager.getOwner(payment) == null) return
            val meta = LedgerMetadata.fromLocation(event.beacon.location).copy(containerType = "BEACON", notes = "BEACON_PAYMENT")
            appendAsync(player.uniqueId, LedgerAction.CONSUME, payment.type, -1, meta)
        }
    }

    /**
     * Items put in a crafter count as stored. Each craft uses one item from every filled slot,
     * which then no longer exists anywhere, so it comes off the stored count without an alert.
     */
    private inner class CrafterListener : Listener {
        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onCraft(event: org.bukkit.event.block.CrafterCraftEvent) {
            val ws = worldStock ?: return
            val inventory = (event.block.state as? Container)?.inventory ?: return
            val used = HashMap<Pair<UUID, Material>, Int>()
            for (stack in inventory.contents) {
                if (stack == null || stack.type.isAir || !isTracked(stack.type)) continue
                val owner = ownershipManager.getOwner(stack) ?: continue
                used.merge(owner to stack.type, 1, Int::plus)
            }
            if (used.isEmpty()) return
            scope.launch {
                try {
                    for ((key, n) in used) ws.drawDown(key.first, key.second, n)
                } catch (e: Exception) {
                    logger.warning("[Ledger] world stock update failed: ${e.message}")
                }
            }
        }
    }

    /** A totem of undying used up in the hand. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onResurrect(event: org.bukkit.event.entity.EntityResurrectEvent) {
        val player = event.entity as? Player ?: return
        if (shouldSkip(player)) return
        val hand = event.hand ?: return
        val totem = heldIn(player, hand) ?: return
        if (!isTracked(totem.type) || ownershipManager.getOwner(totem) == null) return
        appendAsync(player.uniqueId, LedgerAction.CONSUME, totem.type, -1,
            LedgerMetadata.fromLocation(player.location).copy(notes = "TOTEM"))
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onItemBreak(event: org.bukkit.event.player.PlayerItemBreakEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        val broken = event.brokenItem
        if (!isTracked(broken.type) || ownershipManager.getOwner(broken) == null) return
        appendAsync(player.uniqueId, LedgerAction.DESTROY, broken.type, -1,
            LedgerMetadata.fromLocation(player.location).copy(notes = "BROKE"))
    }

    /** Only Paper 26.2 and newer have the swallow event; the adapter registers it there. */
    private fun registerSulfurCubeSwallow() {
        SulfurCubeAccess.listenForSwallow(plugin) { player, cube, oldItem, newItem ->
            try {
                onSulfurCubeSwallow(player, cube, oldItem, newItem)
            } catch (e: Exception) {
                logger.warning("[Ledger] could not record a sulfur cube swallow: ${e.message}")
            }
        }
    }

    private fun onSulfurCubeSwallow(player: Player, cube: org.bukkit.entity.Entity, oldItem: ItemStack?, newItem: ItemStack) {
        if (shouldSkip(player)) return
        // Vanilla swallows nothing for a baby cube or a block of the type it already holds.
        if ((cube as? org.bukkit.entity.Ageable)?.isAdult == false) return
        val old = oldItem?.takeIf { it.type != Material.AIR }
        if (old != null && old.type == newItem.type) return
        // The held stack only loses one when no other plugin replaced the swallowed item.
        val inventory = player.inventory
        val held = listOf(inventory.itemInMainHand, inventory.itemInOffHand)
            .firstOrNull { it.type != Material.AIR && it.isSimilar(newItem) }

        val loc = cube.location
        val where = "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"
        if (held != null && isTracked(held.type)) {
            val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "SULFUR_CUBE", containerLocation = where)
            val one = tallySingle(held)
            appendDebits(player.uniqueId, LedgerAction.ENTITY_PUT, held.type, byMaterial(one), meta)
            stockOut(one)
        }
        if (old != null && isTracked(old.type)) {
            authorizeDrop(
                material = old.type, amount = 1, loc = loc, sourcePlayer = player.uniqueId,
                sourceAction = LedgerAction.ENTITY_TAKE, sourceContext = "SULFUR_CUBE_EJECT:$where"
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onSulfurCubeShear(event: org.bukkit.event.player.PlayerShearEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val loc = event.entity.location
        // getDrops is Paper-only; Spigot has sulfur cubes too, and calling it there throws.
        @Suppress("UNCHECKED_CAST")
        val drops = shearDropsMethod?.let { runCatching { it.invoke(event) as? List<ItemStack> }.getOrNull() } ?: return
        for (drop in drops) {
            if (!isTracked(drop.type)) continue
            authorizeDrop(
                material = drop.type, amount = drop.amount, loc = loc, sourcePlayer = event.player.uniqueId,
                sourceAction = LedgerAction.ENTITY_TAKE,
                sourceContext = "SULFUR_CUBE_SHEAR:${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockShearEntity(event: org.bukkit.event.block.BlockShearEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val loc = event.entity.location
        @Suppress("UNCHECKED_CAST")
        val drops = blockShearDropsMethod?.let { runCatching { it.invoke(event) as? List<ItemStack> }.getOrNull() } ?: return
        for (drop in drops) {
            if (!isTracked(drop.type)) continue
            authorizeDrop(
                material = drop.type, amount = drop.amount, loc = loc, sourcePlayer = null,
                sourceAction = LedgerAction.ENTITY_TAKE,
                sourceContext = "SULFUR_CUBE_DISPENSER_SHEAR:${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}"
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEntity(event: org.bukkit.event.player.PlayerBucketEntityEvent) {
        if (event.entity.type.name != "SULFUR_CUBE") return
        val player = event.player
        if (shouldSkip(player)) return
        val inner = SulfurCubeAccess.absorbedItem(event.entityBucket, logger) ?: return
        val outerTracked = isTracked(inner.type)
        val nested = containedTracked(inner)
        if (!outerTracked && nested.isEmpty()) return

        val loc = event.entity.location
        val innerTally = tally(inner)
        val previousOwner = ownershipManager.getOwner(inner)
        var meta = LedgerMetadata.fromLocation(player.location).withContainer("SULFUR_CUBE", loc)
        if (previousOwner != null && previousOwner != player.uniqueId) meta = meta.withRelatedPlayer(previousOwner)

        if (outerTracked) {
            appendAsync(player.uniqueId, LedgerAction.ENTITY_TAKE, inner.type, inner.amount, meta)
        }
        if (nested.isNotEmpty()) {
            appendContents(player.uniqueId, LedgerAction.ENTITY_TAKE, nested, 1,
                meta.copy(notes = "CONTENTS_OF:${inner.type}"))
        }
        stockBack(player.uniqueId, innerTally, locationLabel(loc))

        val bucketMat = SulfurCubeAccess.bucketMaterial ?: return
        val budget = HashMap<Material, Int>()
        if (outerTracked) budget.merge(inner.type, inner.amount, Int::plus)
        for ((m, c) in nested) budget.merge(m, c, Int::plus)
        settle.begin(player.uniqueId)
        scheduler.runForEntityLater(player, 1, Runnable {
            try {
                retagBucketContents(player, bucketMat, budget)
            } finally {
                settle.end(player.uniqueId)
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBucketEmpty(event: org.bukkit.event.player.PlayerBucketEmptyEvent) {
        val bucketMat = SulfurCubeAccess.bucketMaterial ?: return
        if (event.bucket != bucketMat) return
        val player = event.player
        if (shouldSkip(player)) return
        val hand = event.hand
        val bucket = listOfNotNull(heldIn(player, hand), event.itemStack)
            .firstOrNull { it.type == bucketMat } ?: return
        val inner = SulfurCubeAccess.absorbedItem(bucket, logger) ?: return
        val outerTracked = isTracked(inner.type)
        val nested = containedTracked(inner)
        if (!outerTracked && nested.isEmpty()) return

        val innerTally = tally(inner)
        val loc = event.block.location
        val playerId = player.uniqueId
        val window = SideWindow()
        val before = countPlayerSide(player, bucketMat)
        openWindow(playerId, window)
        settle.begin(playerId)
        scheduler.runForEntityLater(player, 1, Runnable {
            try {
                closeWindow(playerId, window)
                val after = countPlayerSide(player, bucketMat)
                val adjust = window.adjust[bucketMat]?.total ?: 0
                if (after - before - adjust >= 0) return@Runnable
                val meta = LedgerMetadata.fromLocation(loc).withContainer("SULFUR_CUBE", loc)
                appendDebits(playerId, LedgerAction.ENTITY_PUT, inner.type, byMaterial(innerTally), meta)
                stockOut(innerTally)
            } finally {
                settle.end(playerId)
            }
        })
    }

    private fun retagBucketContents(player: Player, bucketMat: Material, budget: MutableMap<Material, Int>) {
        val id = player.uniqueId
        val cursor = player.itemOnCursor
        if (cursor.type == bucketMat && ownershipManager.retagNested(cursor, id, ::isTracked, budget).changed) {
            player.setItemOnCursor(cursor)
        }
        val inv = player.inventory
        for (slot in 0 until inv.size) {
            if (budget.values.all { it <= 0 }) break
            val stack = inv.getItem(slot) ?: continue
            if (stack.type != bucketMat) continue
            if (ownershipManager.retagNested(stack, id, ::isTracked, budget).changed) {
                inv.setItem(slot, stack)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEnchant(event: EnchantItemEvent) {
        val player = event.enchanter
        if (shouldSkip(player)) return
        val before = event.item.type
        val after = if (before == Material.BOOK) Material.ENCHANTED_BOOK else before
        if (after == before) return

        val meta = LedgerMetadata.fromLocation(event.enchantBlock.location)
            .copy(notes = "ENCHANT:${before.name}")
        if (isTracked(after)) appendAsync(player.uniqueId, LedgerAction.STATION_OUTPUT, after, 1, meta)
        if (isTracked(before) && ownershipManager.getOwner(event.item) != null) {
            appendAsync(player.uniqueId, LedgerAction.CONSUME, before, -1, meta)
        }

        val inv = event.inventory
        scheduler.runForEntityLater(player, 1, Runnable {
            val slot = inv.getItem(0) ?: return@Runnable
            if (slot.type == after && isTracked(after)) {
                ownershipManager.setOwner(slot, player.uniqueId)
                inv.setItem(0, slot)
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnaceExtract(event: FurnaceExtractEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        if (!isTracked(event.itemType)) return

        val meta = LedgerMetadata.fromLocation(event.block.location)
            .copy(containerType = event.block.type.name, notes = "FURNACE:${event.block.type.name}")
        appendAsync(player.uniqueId, LedgerAction.STATION_OUTPUT, event.itemType, event.itemAmount, meta)
        // The open furnace is also a container, so keep its diff from booking the same items as a take.
        val credit = stationCredits.add(player.uniqueId, event.itemType, event.itemAmount) ?: return
        scheduler.runForEntityLater(player, 2, Runnable { stationCredits.expire(player.uniqueId, credit) })
    }

    /**
     * Judged a tick later from the pot and the player's whole side, like a lectern: sneaking with
     * an item in hand skips the pot, and an item it will not take stays with the player, yet both
     * fire this event.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onPotRightClick(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        if (block.type != Material.DECORATED_POT) return

        val player = event.player
        if (shouldSkip(player)) return
        val hand = event.hand ?: return
        val held = heldIn(player, hand) ?: return
        if (held.type == Material.AIR) return
        if (!isTracked(held.type) && containedTracked(held).isEmpty()) return

        val state = block.state as? DecoratedPot ?: return
        val potBefore = state.inventory.item?.takeIf { it.type == held.type }?.amount ?: 0
        val type = held.type
        val playerId = player.uniqueId
        val preTotal = countPlayerSide(player, type)
        val one = tallySingle(held)
        val loc = block.location
        val window = SideWindow()
        openWindow(playerId, window)
        settle.begin(playerId)
        scheduler.runAtLocationLater(loc, 1, Runnable {
            var handedOff = false
            try {
                val potAfter = (loc.block.state as? DecoratedPot)?.inventory?.item
                    ?.takeIf { it.type == type }?.amount ?: 0
                if (potAfter <= potBefore) return@Runnable
                val finish = Runnable {
                    try {
                        closeWindow(playerId, window)
                        val postTotal = countPlayerSide(player, type)
                        val adjust = window.adjust[type]?.total ?: 0
                        if (postTotal - preTotal - adjust >= 0) return@Runnable
                        val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "DECORATED_POT")
                        appendDebits(playerId, LedgerAction.CONTAINER_PUT, type, byMaterial(one), meta)
                        stockOut(one)
                    } finally {
                        settle.end(playerId)
                    }
                }
                handedOff = true
                if (scheduler.isFolia) {
                    scheduler.runForEntity(player, finish, onRetired = Runnable {
                        closeWindow(playerId, window)
                        settle.end(playerId)
                    })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) {
                    closeWindow(playerId, window)
                    settle.end(playerId)
                }
            }
        })
    }

    // Copper golem sorting is deliberately not handled: a golem only moves items between two
    // chests, never a player inventory, so no balance changes when it works. It also leaves a
    // chest alone while a player has it open (verified on Paper 26.2 for both ends of a trip).

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLecternTake(event: PlayerTakeLecternBookEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        val item = event.book ?: return
        if (!isTracked(item.type)) return

        val meta = LedgerMetadata.fromLocation(event.lectern.location).copy(containerType = "LECTERN")
        appendAsync(player.uniqueId, LedgerAction.CONTAINER_TAKE, item.type, item.amount, meta)
        stockBack(player.uniqueId, tally(item), locationLabel(event.lectern.location))
        retagLater(player, item.type, item.amount)
    }

    /** Putting a book on a lectern fires no inventory event, so it is judged from the hand and the lectern a tick later. */
    /** Spigot declares this nullable, Paper does not. */
    private fun heldIn(player: Player, hand: org.bukkit.inventory.EquipmentSlot): ItemStack? = player.inventory.getItem(hand)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onLecternPut(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        if (block.type != Material.LECTERN) return
        val player = event.player
        if (shouldSkip(player)) return
        val hand = event.hand ?: return
        val held = heldIn(player, hand) ?: return
        if (held.type == Material.AIR || !isTracked(held.type)) return
        val lectern = block.state as? org.bukkit.block.Lectern ?: return
        if (lectern.inventory.getItem(0)?.type?.isAir == false) return

        val type = held.type
        val playerId = player.uniqueId
        val preTotal = countPlayerSide(player, type)
        val stored = tallySingle(held)
        val loc = block.location
        val window = SideWindow()
        openWindow(playerId, window)
        settle.begin(playerId)
        scheduler.runAtLocationLater(loc, 1, Runnable {
            var handedOff = false
            try {
                val book = (loc.block.state as? org.bukkit.block.Lectern)?.inventory?.getItem(0)
                if (book?.type != type) return@Runnable
                val finish = Runnable {
                    try {
                        closeWindow(playerId, window)
                        val postTotal = countPlayerSide(player, type)
                        val adjust = window.adjust[type]?.total ?: 0
                        if (!StationAccounting.lecternBookPlaced(false, true, preTotal, postTotal - adjust)) return@Runnable
                        val meta = LedgerMetadata.fromLocation(loc).copy(containerType = "LECTERN")
                        appendDebits(playerId, LedgerAction.CONTAINER_PUT, type, byMaterial(stored), meta)
                        stockOut(stored)
                    } finally {
                        settle.end(playerId)
                    }
                }
                handedOff = true
                if (scheduler.isFolia) {
                    scheduler.runForEntity(player, finish, onRetired = Runnable {
                        closeWindow(playerId, window)
                        settle.end(playerId)
                    })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) {
                    closeWindow(playerId, window)
                    settle.end(playerId)
                }
            }
        })
    }

    /**
     * A shelf swaps items straight between the hand (or whole hotbar on powered shelves) and
     * up to three connected shelves without opening an inventory, so no click event fires and
     * the move has to be measured from the player's side. A chiseled bookshelf and a jukebox
     * take and give items through the hand the same way. Uses InventoryHolder rather than
     * org.bukkit.block.Shelf so one jar works on 1.21.1 through 26.x.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onShelfInteract(event: org.bukkit.event.player.PlayerInteractEvent) {
        if (event.action != org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK) return
        if (event.useInteractedBlock() == org.bukkit.event.Event.Result.DENY) return
        val block = event.clickedBlock ?: return
        val shelf = block.type.name.endsWith("_SHELF")
        if (!shelf && block.type != Material.CHISELED_BOOKSHELF && block.type != Material.JUKEBOX) return
        // Each hand fires its own event; the main hand's covers the whole move.
        if (event.hand != org.bukkit.inventory.EquipmentSlot.HAND) return

        val player = event.player
        if (shouldSkip(player)) return
        val holder = block.state as? InventoryHolder ?: return

        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        fun consider(stack: ItemStack?, stored: Boolean) {
            if (stack == null || stack.type == Material.AIR) return
            val inside = HashMap<Material, Int>()
            if (isTracked(stack.type)) inside[stack.type] = stack.amount
            for ((m, c) in containedTracked(stack)) inside.merge(m, c, Int::plus)
            materials.addAll(inside.keys)
            if (stored) for ((m, c) in inside) ceiling.merge(m, c, Int::plus)
        }
        for (slot in 0..8) consider(player.inventory.getItem(slot), false)
        consider(player.inventory.itemInOffHand, false)
        holder.inventory.contents.forEach { consider(it, true) }
        if (shelf) {
            // Powered shelves can link up to two adjacent neighbors sideways, swapping up to 9 stacks.
            for (face in SHELF_NEIGHBOR_FACES) {
                var current = block
                for (step in 1..2) {
                    current = current.getRelative(face)
                    if (!current.type.name.endsWith("_SHELF")) break
                    (current.state as? InventoryHolder)?.inventory?.contents?.forEach { consider(it, true) }
                }
            }
        }
        if (materials.isEmpty()) return
        val label = if (shelf) "SHELF" else block.type.name
        scheduleSideDiff(player, materials, label, block.location, ceiling, isEntity = false)
    }

    /** An allay takes the held item and hands it back through the hand, without any inventory event. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onAllayInteract(event: PlayerInteractEntityEvent) {
        val allay = event.rightClicked as? org.bukkit.entity.LivingEntity ?: return
        if (allay.type.name != "ALLAY") return
        if (event.hand != org.bukkit.inventory.EquipmentSlot.HAND) return
        val player = event.player
        if (shouldSkip(player)) return
        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        considerTracked(player.inventory.itemInMainHand, null, materials)
        considerTracked(player.inventory.itemInOffHand, null, materials)
        considerTracked(allay.equipment?.itemInMainHand, ceiling, materials)
        if (materials.isEmpty()) return
        scheduleSideDiff(player, materials, "ALLAY", allay.location, ceiling, isEntity = true)
    }

    /** Adds the tracked materials in [stack] to [materials], and their counts to [ceiling] when it is the stored side. */
    private fun considerTracked(stack: ItemStack?, ceiling: MutableMap<Material, Int>?, materials: MutableSet<Material>) {
        if (stack == null || stack.type.isAir) return
        if (isTracked(stack.type)) {
            materials.add(stack.type)
            ceiling?.merge(stack.type, stack.amount, Int::plus)
        }
        for ((m, c) in containedTracked(stack)) {
            materials.add(m)
            ceiling?.merge(m, c, Int::plus)
        }
    }

    /** Armor stands, end crystals, boats and minecarts use up the held item when placed. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityPlace(event: org.bukkit.event.entity.EntityPlaceEvent) {
        val player = event.player ?: return
        if (shouldSkip(player)) return
        val materials = listOf(player.inventory.itemInMainHand, player.inventory.itemInOffHand)
            .map { it.type }.filter { isTracked(it) }.toSet()
        if (materials.isEmpty()) return
        scheduleSideDiff(player, materials, event.entity.type.name, event.entity.location,
            materials.associateWith { 0 }, isEntity = true)
    }

    private class PendingSideDiff(
        val materials: Set<Material>,
        val label: String,
        val location: Location,
        val ceiling: Map<Material, Int>,
        val isEntity: Boolean,
        val pre: Map<Material, MarkCounts>,
        val ownersBefore: Map<Pair<UUID, Material>, Int>
    ) : SideWindow() {
        @Volatile var settled = false
    }

    private val pendingSides = ConcurrentHashMap<UUID, PendingSideDiff>()

    /**
     * Measures a move between the player's side and something without an inventory screen, a tick
     * later, with same-tick pickups and drops taken back out. Nothing beyond [ceiling] can come
     * out of the other side.
     */
    private fun scheduleSideDiff(
        player: Player, materials: Set<Material>, label: String, loc: Location,
        ceiling: Map<Material, Int>, isEntity: Boolean
    ) {
        val id = player.uniqueId
        // A second interaction in the same tick only fires once the first has applied, so the
        // first settles here; measuring both against the next tick would count it twice.
        pendingSides[id]?.let { settleSideDiffNow(player, it) }
        val pending = PendingSideDiff(
            materials, label, loc, ceiling, isEntity, sideCounts(player, materials),
            if (worldStock != null) tallyPlayerSide(player, materials) else emptyMap()
        )
        pendingSides[id] = pending
        openWindow(id, pending)
        settle.begin(id)
        scheduler.runForEntityLater(player, 1, Runnable {
            try {
                settleSideDiffNow(player, pending)
            } finally {
                settle.end(id)
            }
        })
    }

    private fun discardSideDiff(id: UUID, pending: PendingSideDiff) {
        if (pending.settled) return
        pending.settled = true
        pendingSides.remove(id, pending)
        closeWindow(id, pending)
    }

    private fun settleSideDiffNow(player: Player, pending: PendingSideDiff) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingSides.remove(id, pending)
        closeWindow(id, pending)
        val materials = pending.materials
        val loc = pending.location
        if (worldStock != null) {
            settleStock(id, pending.ownersBefore, tallyPlayerSide(player, materials), pending.ownerAdjust,
                locationLabel(loc), pending.ceiling)
        }
        val post = sideCounts(player, materials)
        val meta = LedgerMetadata.fromLocation(player.location).withContainer(pending.label, loc)
        for (mat in materials) {
            val move = SideAccounting.settle(
                pending.pre[mat] ?: MarkCounts.ZERO, post[mat] ?: MarkCounts.ZERO,
                pending.adjust[mat] ?: MarkCounts.ZERO, pending.ceiling[mat] ?: 0
            )
            val retag = if (move.retag > 0) retagTaken(player, mat, move.retag) else RetagResult.NONE
            val credit = SideAccounting.creditAfterRetag(move, retag.retagged)
            val previousOwner = retag.previousOwner
            if (move.debit > 0) {
                appendAsync(id, if (pending.isEntity) LedgerAction.ENTITY_PUT else LedgerAction.CONTAINER_PUT,
                    mat, -move.debit, meta)
            }
            if (credit > 0) {
                val takeMeta = if (previousOwner != null && previousOwner != id) meta.withRelatedPlayer(previousOwner) else meta
                appendAsync(id, if (pending.isEntity) LedgerAction.ENTITY_TAKE else LedgerAction.CONTAINER_TAKE,
                    mat, credit, takeMeta)
            }
        }
    }

    /** Items credited as they arrive are given the player's mark once they have landed. */
    private fun retagLater(player: Player, material: Material, amount: Int) {
        if (amount <= 0 || !isTracked(material)) return
        val id = player.uniqueId
        val retag = PendingRetag(material, amount)
        pendingRetags.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(retag) } }
        settle.begin(id)
        scheduler.runForEntityLater(player, 1, Runnable {
            try { runRetag(player, retag) } finally { settle.end(id) }
        })
    }

    private class PendingRetag(val material: Material, val amount: Int) {
        @Volatile var done = false
    }

    private val pendingRetags = ConcurrentHashMap<UUID, MutableSet<PendingRetag>>()

    private fun runRetag(player: Player, retag: PendingRetag) {
        if (retag.done) return
        retag.done = true
        pendingRetags.computeIfPresent(player.uniqueId) { _, set -> set.remove(retag); if (set.isEmpty()) null else set }
        retagTaken(player, retag.material, retag.amount)
    }

    /**
     * Credited items get their mark a tick later, but a player who leaves is saved right away,
     * so everything still waiting is settled now or the saved items would stay unmarked.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuitSettle(event: PlayerQuitEvent) {
        val player = event.player
        val id = player.uniqueId
        pendingSides[id]?.let { settleSideDiffNow(player, it) }
        pendingDiffs[id]?.let { settleContainerDiffNow(player, it) }
        pendingStations[id]?.let { settleStationDiffNow(player, it) }
        pendingRetags[id]?.toList()?.forEach { runRetag(player, it) }
        creativeExitTokens.remove(id)
        reconciliationEngine.endLeavingCreative(id)
    }

    /**
     * Gives [player] the mark on the unmarked tracked items they carry and credits them, so the
     * marked items are not read as a surplus. Player's thread only. Returns how many were marked.
     */
    fun fixStacks(player: Player): Int {
        val claimed = ownershipManager.claimUnmarked(player, ::isTracked)
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = "FIXSTACKS")
        for ((material, n) in claimed) appendAsync(player.uniqueId, LedgerAction.ADMIN_GIVE, material, n, meta)
        return claimed.values.sum()
    }

    /**
     * Another plugin declared a grant of items it hands out unmarked; they get the player's mark,
     * so they are counted as held and come off the record again when they leave.
     */
    fun claimGranted(playerId: UUID, material: Material, amount: Int) {
        val player = plugin.server.getPlayer(playerId) ?: return
        scheduler.runForEntity(player, Runnable { retagLater(player, material, amount) })
    }

    private fun recordTake(player: Player, mat: Material, qty: Int, target: StorageTarget, previousOwner: UUID?) {
        val action = if (target.isEntity) LedgerAction.ENTITY_TAKE else LedgerAction.CONTAINER_TAKE
        var meta = LedgerMetadata.fromLocation(player.location).withContainer(target.label, target.location)
        if (previousOwner != null && previousOwner != player.uniqueId) meta = meta.withRelatedPlayer(previousOwner)
        appendAsync(player.uniqueId, action, mat, qty, meta)
    }

    private fun recordPut(player: Player, mat: Material, qty: Int, target: StorageTarget) {
        val action = if (target.isEntity) LedgerAction.ENTITY_PUT else LedgerAction.CONTAINER_PUT
        val meta = LedgerMetadata.fromLocation(player.location).withContainer(target.label, target.location)
        appendAsync(player.uniqueId, action, mat, -qty, meta)
    }

    /**
     * A record that this much of this material may legitimately be acquired near here within a
     * time window. Pickups consume these, and whatever a pickup cannot match is the source-bound
     * excess: more items on the ground than any legitimate source produced.
     */
    private data class ExpectedDrop(
        val material: Material,
        val expectedAmount: Int,
        @Volatile var matchedAmount: Int,
        val worldName: String,
        val x: Double, val y: Double, val z: Double,
        val sourcePlayer: UUID?,
        val sourceAction: LedgerAction?,
        val sourceContext: String?,
        val expiresAt: Long
    ) {
        val remaining: Int get() = (expectedAmount - matchedAmount).coerceAtLeast(0)
    }

    private data class DropMatch(val excess: Int, val sourceAction: LedgerAction?, val sourceContext: String?)

    private data class FrameContent(
        val material: Material,
        val amount: Int,
        val placedBy: UUID,
        val contents: Map<Material, Int> = emptyMap()
    )

    private val frameContents = ConcurrentHashMap<UUID, FrameContent>()

    private val flaggedDupeEntities = ConcurrentHashMap<UUID, Long>()
    private val dupeAlertSuppressMs = 60_000L

    private val authorizedDrops = ConcurrentHashMap<String, ConcurrentLinkedDeque<ExpectedDrop>>()

    // Deliberately generous: farm items travel by water stream or drop chute, so a tight radius
    // would false-flag honest collection. The quantity bound does the real work.
    private val dropMatchRadius = 24.0
    private val dropMatchRadiusSq = dropMatchRadius * dropMatchRadius
    private val dropChunkRadius = Math.ceil(dropMatchRadius / 16.0).toInt()
    private val dropWindowMs = 300_000L  // 5 minutes

    private fun chunkKey(worldName: String, blockX: Int, blockZ: Int): String =
        "$worldName:${blockX shr 4}:${blockZ shr 4}"

    /**
     * Full sweep from the maintenance loop. [pruneExpiredDropsIn] only touches a chunk when
     * something new is authorized there, so a chunk mined once would keep its deque forever.
     */
    fun pruneAuthorizedDrops() {
        val now = System.currentTimeMillis()
        val iter = authorizedDrops.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            entry.value.removeIf { it.expiresAt < now || it.remaining <= 0 }
            if (entry.value.isEmpty()) iter.remove()
        }
    }

    private fun pruneExpiredDropsIn(key: String) {
        val deque = authorizedDrops[key] ?: return
        val now = System.currentTimeMillis()
        deque.removeIf { it.expiresAt < now || it.remaining <= 0 }
        if (deque.isEmpty()) authorizedDrops.remove(key)
    }

    private fun matchPickup(material: Material, amount: Int, loc: Location): DropMatch? {
        val world = loc.world ?: return null
        val worldName = world.name
        val cx = loc.blockX shr 4
        val cz = loc.blockZ shr 4
        val now = System.currentTimeMillis()

        var remaining = amount
        var matchedAny = false
        var ctxAction: LedgerAction? = null
        var ctx: String? = null

        for (dcx in (cx - dropChunkRadius)..(cx + dropChunkRadius)) {
            for (dcz in (cz - dropChunkRadius)..(cz + dropChunkRadius)) {
                if (remaining <= 0) break
                val deque = authorizedDrops["$worldName:$dcx:$dcz"] ?: continue
                for (drop in deque) {
                    if (remaining <= 0) break
                    if (drop.material != material || drop.expiresAt < now || drop.remaining <= 0) continue
                    val dx = drop.x - loc.x; val dy = drop.y - loc.y; val dz = drop.z - loc.z
                    if (dx * dx + dy * dy + dz * dz > dropMatchRadiusSq) continue
                    val take = minOf(drop.remaining, remaining)
                    drop.matchedAmount += take
                    remaining -= take
                    if (!matchedAny) { matchedAny = true; ctxAction = drop.sourceAction; ctx = drop.sourceContext }
                }
            }
        }

        if (!matchedAny) return null
        return DropMatch(excess = remaining, sourceAction = ctxAction, sourceContext = ctx)
    }

    private fun authorizeDrop(
        material: Material,
        amount: Int,
        loc: Location,
        sourcePlayer: UUID?,
        sourceAction: LedgerAction? = null,
        sourceContext: String? = null
    ) {
        if (amount <= 0) return
        val world = loc.world ?: return
        val key = chunkKey(world.name, loc.blockX, loc.blockZ)
        pruneExpiredDropsIn(key)
        authorizedDrops.computeIfAbsent(key) { ConcurrentLinkedDeque() }.add(ExpectedDrop(
            material = material, expectedAmount = amount, matchedAmount = 0,
            worldName = world.name, x = loc.x, y = loc.y, z = loc.z,
            sourcePlayer = sourcePlayer,
            sourceAction = sourceAction,
            sourceContext = sourceContext,
            expiresAt = System.currentTimeMillis() + dropWindowMs
        ))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameRightClick(event: PlayerInteractEntityEvent) {
        val frame = event.rightClicked as? ItemFrame ?: return
        val player = event.player
        if (shouldSkip(player)) return

        if (frame.isFixed) return
        if (frame.item.type != Material.AIR) return  // rotation, not a transfer

        val held = event.hand.let { hand ->
            when (hand) {
                org.bukkit.inventory.EquipmentSlot.HAND -> player.inventory.itemInMainHand
                org.bukkit.inventory.EquipmentSlot.OFF_HAND -> player.inventory.itemInOffHand
                else -> return
            }
        }
        if (held.type == Material.AIR) return
        val outerTracked = isTracked(held.type)
        val contents = containedTracked(held)
        if (!outerTracked && contents.isEmpty()) return

        val type = held.type
        val playerId = player.uniqueId
        val loc = frame.location
        val one = tallySingle(held)
        val creative = player.gameMode == GameMode.CREATIVE
        val preTotal = countPlayerSide(player, type)
        val window = SideWindow()
        openWindow(playerId, window)
        settle.begin(playerId)
        scheduler.runForEntityLater(player, 1, Runnable {
            try {
                closeWindow(playerId, window)
                if (frame.item.type != type) return@Runnable
                if (!creative) {
                    val postTotal = countPlayerSide(player, type)
                    val adjust = window.adjust[type]?.total ?: 0
                    if (postTotal - preTotal - adjust >= 0) return@Runnable
                }
                // A frame stores no stack count because exactly one item ever goes in.
                val meta = LedgerMetadata.fromLocation(loc)
                    .copy(containerType = "ITEM_FRAME", containerLocation = "${loc.world?.name},${loc.blockX},${loc.blockY},${loc.blockZ}")
                appendDebits(playerId, LedgerAction.FRAME_PUT, type, byMaterial(one), meta)
                stockOut(one)
                frameContents[frame.uniqueId] = FrameContent(type, 1, playerId, contents)
            } finally {
                settle.end(playerId)
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameDamageByPlayer(event: EntityDamageByEntityEvent) {
        val frame = event.entity as? ItemFrame ?: return
        val damagerPlayer = event.damager as? Player
        if (damagerPlayer != null && shouldSkip(damagerPlayer)) return
        val sourcePlayer = damagerPlayer
            ?: ((event.damager as? org.bukkit.entity.Projectile)?.shooter as? Player)

        val item = frame.item
        if (item.type == Material.AIR) return
        val outerTracked = isTracked(item.type)
        val contents = containedTracked(item)
        if (!outerTracked && contents.isEmpty()) return

        val ctx = "FRAME_TAKE:${frame.location.world?.name},${frame.location.blockX},${frame.location.blockY},${frame.location.blockZ}"
        if (outerTracked) {
            authorizeDrop(
                material = item.type, amount = item.amount.coerceAtLeast(1), loc = frame.location,
                sourcePlayer = sourcePlayer?.uniqueId, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
            )
        }
        for ((m, c) in contents) {
            authorizeDrop(
                material = m, amount = c, loc = frame.location,
                sourcePlayer = sourcePlayer?.uniqueId, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
            )
        }
        frameContents.remove(frame.uniqueId)
    }

    /** Authorizes spilled contents from broken containers so they do not trip pickup-beyond-source alerts. */
    private fun authorizeContainerSpill(block: org.bukkit.block.Block, source: UUID?, action: String) {
        val type = block.type
        if (type.name.endsWith("SHULKER_BOX")) return
        val state = block.state as? Container ?: return
        val inv = (state as? org.bukkit.block.Chest)?.blockInventory ?: state.inventory
        val loc = block.location
        val ctx = "$action:${type.name}"
        for (stack in inv.contents) {
            if (stack == null || stack.type.isAir) continue
            if (isTracked(stack.type)) {
                authorizeDrop(stack.type, stack.amount, loc, source, LedgerAction.CONTAINER_TAKE, ctx)
            }
            for ((m, c) in containedTracked(stack)) {
                authorizeDrop(m, c, loc, source, LedgerAction.CONTAINER_TAKE, ctx)
            }
        }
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
            if (isTracked(stack.type)) {
                authorizeDrop(stack.type, stack.amount, loc, source, LedgerAction.ENTITY_TAKE, ctx)
            }
            for ((m, c) in containedTracked(stack)) {
                authorizeDrop(m, c, loc, source, LedgerAction.ENTITY_TAKE, ctx)
            }
        }
    }

    /** A dispenser placing a shulker box moves it from storage into the world block without a break event. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDispense(event: BlockDispenseEvent) {
        val ws = worldStock ?: return
        val item = event.item
        if (!item.type.name.endsWith("SHULKER_BOX")) return
        val owner = ownershipManager.getOwner(item) ?: return
        val facing = (event.block.blockData as? org.bukkit.block.data.Directional)?.facing ?: return
        val target = event.block.getRelative(facing).location
        val shulkerType = item.type
        scheduler.runAtLocationLater(target, 1, Runnable {
            if (target.block.type != shulkerType) return@Runnable
            scope.launch {
                try {
                    ws.drawDown(owner, shulkerType, 1)
                } catch (e: Exception) {
                    logger.warning("[Ledger] world stock update failed: ${e.message}")
                    com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-update", e)
                }
            }
        })
    }

    /** Despawned ground items leave the world forever, so draw them down from WorldStock. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onItemDespawn(event: ItemDespawnEvent) {
        drawDownGroundItem(event.entity.itemStack)
    }

    /**
     * Ground items burnt, blown up, killed or fallen out of the world are gone too. Removals by
     * other plugins are left alone: item stacking plugins remove items to merge them.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    fun onItemDestroyed(event: org.bukkit.event.entity.EntityRemoveEvent) {
        val item = event.entity as? org.bukkit.entity.Item ?: return
        val cause = event.cause
        if (cause != org.bukkit.event.entity.EntityRemoveEvent.Cause.DEATH &&
            cause != org.bukkit.event.entity.EntityRemoveEvent.Cause.OUT_OF_WORLD) return
        drawDownGroundItem(item.itemStack)
    }

    private fun drawDownGroundItem(stack: ItemStack) {
        val ws = worldStock ?: return
        if (!isTracked(stack.type) && containedTracked(stack).isEmpty()) return
        val lost = tally(stack)
        if (lost.isEmpty()) return
        scope.launch {
            try {
                for ((key, amount) in lost) ws.drawDown(key.first, key.second, amount)
            } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameBreakByEntity(event: HangingBreakByEntityEvent) {
        val frame = event.entity as? ItemFrame ?: return
        recordFrameBreakDrop(frame, (event.remover as? Player)?.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFrameBreak(event: HangingBreakEvent) {
        if (event is HangingBreakByEntityEvent) return  // handled above to avoid double-count
        val frame = event.entity as? ItemFrame ?: return
        recordFrameBreakDrop(frame, null)
    }

    private fun recordFrameBreakDrop(frame: ItemFrame, source: UUID?) {
        val cached = frameContents.remove(frame.uniqueId)
        val item = frame.item
        val ctx = "FRAME_BREAK:${frame.location.world?.name},${frame.location.blockX},${frame.location.blockY},${frame.location.blockZ}"
        if (cached != null) {
            if (isTracked(cached.material)) {
                authorizeDrop(
                    material = cached.material, amount = cached.amount, loc = frame.location,
                    sourcePlayer = source, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
                )
            }
            for ((m, c) in cached.contents) {
                authorizeDrop(
                    material = m, amount = c, loc = frame.location,
                    sourcePlayer = source, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
                )
            }
        } else if (item.type != Material.AIR) {
            if (isTracked(item.type)) {
                authorizeDrop(
                    material = item.type, amount = item.amount.coerceAtLeast(1), loc = frame.location,
                    sourcePlayer = source, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
                )
            }
            for ((m, c) in containedTracked(item)) {
                authorizeDrop(
                    material = m, amount = c, loc = frame.location,
                    sourcePlayer = source, sourceAction = LedgerAction.FRAME_TAKE, sourceContext = ctx
                )
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onArmorStandManipulate(event: org.bukkit.event.player.PlayerArmorStandManipulateEvent) {
        val player = event.player
        if (shouldSkip(player)) return
        // The stand can still refuse the swap after this event (a held stack of more than one onto
        // a filled slot), and Creative places a copy, so the move is measured rather than read here.
        val materials = HashSet<Material>()
        val ceiling = HashMap<Material, Int>()
        considerTracked(event.playerItem, null, materials)
        considerTracked(event.armorStandItem, ceiling, materials)
        if (materials.isEmpty()) return
        scheduleSideDiff(player, materials, "ARMOR_STAND", event.rightClicked.location, ceiling, isEntity = true)
    }

}
