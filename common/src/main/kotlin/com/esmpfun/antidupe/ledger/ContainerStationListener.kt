package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.launch
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.enchantment.EnchantItemEvent
import org.bukkit.event.inventory.ClickType
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.inventory.FurnaceBurnEvent
import org.bukkit.event.inventory.FurnaceExtractEvent
import org.bukkit.event.inventory.FurnaceSmeltEvent
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryCreativeEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles containers, crafting, stations, enchanting, furnaces, collect-to-cursor blocking,
 * and Spigot beacon payment fallback.
 */
internal class ContainerStationListener(private val core: LedgerFlowCore) : Listener {

    private class PendingContainerDiff(
        val inventory: Inventory,
        val target: InventoryFlowHelper.StorageTarget,
    ) : LedgerFlowCore.SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        /** Highest count seen in the container across clicks in this window: nobody can take more. */
        val takeCeiling = ConcurrentHashMap<Material, Int>()
        val ownerPre = ConcurrentHashMap<Pair<UUID, Material>, Int>()
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = pre.containsKey(material)
    }

    private class PendingStationDiff(
        val inventory: Inventory,
        val type: InventoryType,
        val isCraft: Boolean,
        val location: Location,
    ) : LedgerFlowCore.SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        val outputs: MutableSet<Material> = ConcurrentHashMap.newKeySet()
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = pre.containsKey(material)
    }

    private class PendingEnchantRetag(
        val inv: Inventory,
        val playerId: UUID,
        val after: Material,
    ) {
        @Volatile var done = false
    }

    private val pendingDiffs = ConcurrentHashMap<UUID, PendingContainerDiff>()
    private val pendingStations = ConcurrentHashMap<UUID, PendingStationDiff>()
    private val pendingEnchantRetags = ConcurrentHashMap<UUID, MutableSet<PendingEnchantRetag>>()
    private val furnaceDropTicks = ConcurrentHashMap<UUID, Long>()

    init {
        core.registerFlushHandler { player, fromQuit ->
            val id = player.uniqueId
            pendingDiffs[id]?.let { settleContainerDiffNow(player, it, fromQuit = fromQuit) }
            pendingStations[id]?.let { settleStationDiffNow(player, it, fromQuit = fromQuit) }
            pendingEnchantRetags[id]?.toList()?.forEach { runEnchantRetag(player, it) }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCraft(event: CraftItemEvent) {
        val player = event.whoClicked as? Player ?: return
        if (core.shouldSkip(player)) return
        if (event.action == InventoryAction.NOTHING) return

        var actual = event.currentItem?.takeUnless { it.type.isAir }
            ?: event.inventory.result?.takeUnless { it.type.isAir }
            ?: runCatching { event.recipe.result }.getOrNull()?.takeUnless { it.type.isAir }
            ?: return
        var alreadyReSigned = false
        if (actual.type.name.endsWith("SHULKER_BOX")) {
            core.ownershipManager.recoloredBox(event.inventory.matrix, actual)?.let {
                actual = it
                event.currentItem = it
                alreadyReSigned = true
            }
        }
        val output = actual.type
        val outputTracked = core.isTracked(output)
        val nestedOutput = core.containedTracked(actual).keys

        val materials = HashSet<Material>()
        if (outputTracked) materials.add(output)
        materials.addAll(nestedOutput)
        for (stack in event.inventory.matrix) {
            if (stack == null || stack.type.isAir) continue
            if (core.isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(core.containedTracked(stack).keys)
        }
        if (materials.isEmpty()) return

        val outputInMatrix = event.inventory.matrix.any { it != null && it.type == output }
        if (outputTracked && !event.isShiftClick && !outputInMatrix && !alreadyReSigned &&
            canPreTagForCursor(player.uniqueId, actual, event.cursor)
        ) {
            val taggedResult = actual.clone()
            core.ownershipManager.setOwner(taggedResult, player.uniqueId)
            event.currentItem = taggedResult
        }

        val outputMaterials = HashSet<Material>(nestedOutput.size + 1)
        if (outputTracked) outputMaterials.add(output)
        outputMaterials.addAll(nestedOutput)

        scheduleStationDiff(
            player = player,
            inv = event.view.topInventory,
            type = event.view.topInventory.type,
            isCraft = true,
            materials = materials,
            outputMaterials = outputMaterials,
        )
    }

    private fun canPreTagForCursor(playerId: UUID, result: ItemStack, cursor: ItemStack?): Boolean {
        if (!core.ownershipManager.isClaimable(result, playerId)) return false
        if (cursor == null || cursor.type.isAir || cursor.type != result.type) return true
        return core.ownershipManager.getOwner(cursor) == playerId
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onInventoryClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        if (core.shouldSkip(player)) return
        if (event is InventoryCreativeEvent || event.action == InventoryAction.CLONE_STACK) return

        val topInv = event.view.topInventory
        if (topInv.type in FURNACE_TYPES && event.rawSlot == 2 &&
            (event.action == InventoryAction.DROP_ONE_SLOT || event.action == InventoryAction.DROP_ALL_SLOT)
        ) {
            furnaceDropTicks[player.uniqueId] = currentTick(player)
        }

        val stationResult = STATION_RESULT_SLOTS[topInv.type]
        if (stationResult != null) {
            handleStationClick(player, event, topInv.type, stationResult)
            return
        }

        val target = InventoryFlowHelper.classifyTopInventory(topInv) ?: return
        val materials = HashSet<Material>()
        fun consider(stack: ItemStack?) {
            if (stack == null || stack.type.isAir) return
            if (core.isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(core.containedTracked(stack).keys)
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
        if (core.shouldSkip(player)) return

        val topInv = event.view.topInventory
        val target = InventoryFlowHelper.classifyTopInventory(topInv) ?: return
        if (event.rawSlots.none { it < topInv.size }) return

        val mat = event.oldCursor.type
        if (mat.isAir) return
        val materials = HashSet<Material>()
        if (core.isTracked(mat)) materials.add(mat)
        materials.addAll(core.containedTracked(event.oldCursor).keys)
        if (materials.isEmpty()) return

        val creativeCopies = if (player.gameMode == GameMode.CREATIVE) {
            countCreativeCopies(event, topInv.size)
        } else null

        val pending = scheduleContainerDiff(player, topInv, target, materials, dragOldCursor = event.oldCursor)
        if (creativeCopies != null && creativeCopies.bottomCopies > 0) {
            val one = core.singleCopy(event.oldCursor)
            val counts = core.markCountsOf(one, player.uniqueId)
            val owners = core.tally(one)
            for ((m, c) in counts) {
                if (!pending.acceptsMaterial(m)) continue
                pending.adjust.merge(
                    m,
                    MarkCounts(c.own * creativeCopies.bottomCopies, c.foreign * creativeCopies.bottomCopies, c.unmarked * creativeCopies.bottomCopies),
                    MarkCounts::plus,
                )
            }
            for ((k, n) in owners) {
                if (!pending.acceptsMaterial(k.second)) continue
                pending.ownerAdjust.merge(k, n * creativeCopies.bottomCopies, Int::plus)
            }
        }
    }

    private fun countCreativeCopies(event: InventoryDragEvent, topSize: Int): CreativeDragAccounting.Copies {
        var topAdded = 0
        var bottomAdded = 0
        for ((raw, stack) in event.newItems) {
            val added = stack.amount - (event.view.getItem(raw)?.amount ?: 0)
            if (raw < topSize) topAdded += added else bottomAdded += added
        }
        val cursorUsed = event.oldCursor.amount - (event.cursor?.amount ?: 0)
        val copies = CreativeDragAccounting.compute(topAdded, bottomAdded, cursorUsed)
        if (copies.topCopies > 0) {
            val perCopy = core.tally(core.singleCopy(event.oldCursor))
            if (perCopy.isNotEmpty()) core.stockOut(perCopy.mapValues { it.value * copies.topCopies })
        }
        return copies
    }

    private fun scheduleContainerDiff(
        player: Player,
        inv: Inventory,
        target: InventoryFlowHelper.StorageTarget,
        materials: Set<Material>,
        dragOldCursor: ItemStack? = null,
    ): PendingContainerDiff {
        val id = player.uniqueId
        var settledPrior = false
        pendingStations[id]?.let {
            settleStationDiffNow(player, it)
            settledPrior = true
        }
        val existing = pendingDiffs[id]
        val pending = if (existing != null && existing.inventory === inv) existing else {
            if (existing != null) {
                settleContainerDiffNow(player, existing)
                settledPrior = true
            }
            val fresh = PendingContainerDiff(inv, target)
            pendingDiffs[id] = fresh
            core.openWindow(id, fresh)
            core.settle.begin(id)
            core.scheduler.runForEntityLater(player, 1, Runnable { settleContainerDiff(player, fresh) })
            fresh
        }
        val effectiveCursor = resolveEffectiveCursor(player, dragOldCursor, settledPrior)
        val freshMats = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (freshMats.isNotEmpty()) {
            val snap = core.snapshotSide(player, freshMats, cursor = effectiveCursor)
            for ((mat, counts) in snap.markCounts) pending.pre.putIfAbsent(mat, counts)
            if (core.worldStock != null) {
                for ((key, amount) in snap.owners) pending.ownerPre.merge(key, amount, Int::plus)
            }
        }
        val invCounts = core.countMaterialsInInventory(inv, materials)
        for (mat in materials) pending.takeCeiling.merge(mat, invCounts[mat] ?: 0, ::maxOf)
        return pending
    }

    /** After a synchronous settlement may have retagged the cursor, refresh a drag's oldCursor mark state. */
    private fun resolveEffectiveCursor(player: Player, dragOldCursor: ItemStack?, settledPrior: Boolean): ItemStack {
        if (dragOldCursor == null) return player.itemOnCursor
        if (!settledPrior) return dragOldCursor
        val live = player.itemOnCursor
        if (live.type == dragOldCursor.type) {
            return live.clone().also { it.amount = dragOldCursor.amount }
        }
        return dragOldCursor
    }

    private fun settleContainerDiff(player: Player, pending: PendingContainerDiff) {
        try {
            settleContainerDiffNow(player, pending)
        } finally {
            core.settle.end(player.uniqueId)
        }
    }

    private fun settleContainerDiffNow(player: Player, pending: PendingContainerDiff, fromQuit: Boolean = false) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingDiffs.remove(id, pending)
        core.closeWindow(id, pending)
        if (!fromQuit && !player.isOnline) return
        val stationOutput = core.stationCredits.consume(id)
        val snap = core.snapshotSide(player, pending.pre.keys)
        if (core.worldStock != null) {
            core.settleStock(
                id, pending.ownerPre, snap.owners,
                pending.ownerAdjust, pending.target.location?.let(core::locationLabel), pending.takeCeiling,
            )
        }
        for ((mat, pre) in pending.pre) {
            val move = SideAccounting.settle(
                pre, snap.markCounts[mat] ?: MarkCounts.ZERO, pending.adjust[mat] ?: MarkCounts.ZERO,
                pending.takeCeiling[mat] ?: 0, stationOutput[mat] ?: 0,
            )
            val retag = if (move.retag > 0) core.retagTaken(player, mat, move.retag) else LedgerFlowCore.RetagResult.NONE
            val credit = SideAccounting.creditAfterRetag(move, retag.retagged)
            if (move.debit > 0) core.recordPut(player, mat, move.debit, pending.target)
            if (credit > 0) core.recordTake(player, mat, credit, pending.target, retag.previousOwner)
        }
    }

    private fun scheduleStationDiff(
        player: Player,
        inv: Inventory,
        type: InventoryType,
        isCraft: Boolean,
        materials: Set<Material>,
        outputMaterials: Set<Material>,
    ) {
        val id = player.uniqueId
        pendingDiffs[id]?.let { settleContainerDiffNow(player, it) }
        val existing = pendingStations[id]
        val pending = if (existing != null && existing.inventory === inv && existing.isCraft == isCraft) existing else {
            if (existing != null) settleStationDiffNow(player, existing)
            val fresh = PendingStationDiff(inv, type, isCraft, player.location)
            pendingStations[id] = fresh
            core.openWindow(id, fresh)
            core.settle.begin(id)
            core.scheduler.runForEntityLater(player, 1, Runnable { settleStationDiff(player, fresh) })
            fresh
        }
        val fresh = materials.filter { !pending.pre.containsKey(it) }.toSet()
        if (fresh.isNotEmpty()) {
            val snap = core.snapshotSide(player, fresh, includePersonalInputs = true)
            for ((mat, counts) in snap.markCounts) {
                pending.pre.putIfAbsent(mat, counts)
            }
        }
        pending.outputs.addAll(outputMaterials)
    }

    private fun settleStationDiff(player: Player, pending: PendingStationDiff) {
        try {
            settleStationDiffNow(player, pending)
        } finally {
            core.settle.end(player.uniqueId)
        }
    }

    private fun settleStationDiffNow(player: Player, pending: PendingStationDiff, fromQuit: Boolean = false) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingStations.remove(id, pending)
        core.closeWindow(id, pending)
        if (!fromQuit && !player.isOnline) return

        val snap = core.snapshotSide(player, pending.pre.keys, includePersonalInputs = true)
        for ((mat, pre) in pending.pre) {
            val move = StationAccounting.settle(
                pre, snap.markCounts[mat] ?: MarkCounts.ZERO, pending.adjust[mat] ?: MarkCounts.ZERO
            )
            val isOutput = mat in pending.outputs
            val retagged = if (isOutput && move.retag > 0) {
                core.retagTaken(player, mat, move.retag, includePersonalInputs = true).retagged
            } else 0
            val credit = SideAccounting.creditAfterRetag(move, retagged)
            if (isOutput && credit > 0) {
                when {
                    pending.isCraft -> {
                        val meta = core.witnessManager.attestAction(
                            player, UUID.randomUUID(), LedgerAction.CRAFT, pending.location, "${credit}x${mat.name}"
                        )
                        val entryMeta = LedgerMetadata.fromLocation(pending.location)
                            .withWitnesses(meta.witnesses, meta.trustLevel.name, meta.signature)
                        core.appendAsync(id, LedgerAction.CRAFT, mat, credit, entryMeta)
                        core.scope.launch {
                            val tmar = core.reconciliationEngine.checkTmar(player, mat, credit)
                            if (!tmar.allowed) {
                                core.logger.warning("[TMAR] ${player.name} exceeded $mat: ${tmar.projectedRate}/${tmar.limit}")
                            }
                        }
                    }
                    pending.type == InventoryType.MERCHANT -> {
                        val meta = LedgerMetadata.fromLocation(pending.location).copy(notes = "VILLAGER:MERCHANT")
                        core.appendAsync(id, LedgerAction.VILLAGER_TRADE, mat, credit, meta)
                    }
                    else -> {
                        val meta = LedgerMetadata.fromLocation(pending.location)
                            .copy(containerType = pending.type.name, notes = "STATION:${pending.type.name}")
                        core.appendAsync(id, LedgerAction.STATION_OUTPUT, mat, credit, meta)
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
                core.appendAsync(id, LedgerAction.CONSUME, mat, -move.debit, meta)
            }
        }
    }

    private fun handleStationClick(player: Player, event: InventoryClickEvent, type: InventoryType, resultSlot: Int) {
        if (event.rawSlot != resultSlot || event.action == InventoryAction.NOTHING) return
        val current = event.currentItem ?: return
        if (current.type.isAir) return
        val top = event.view.topInventory
        val output = current.type
        val outputTracked = core.isTracked(output)
        val nestedOutput = core.containedTracked(current).keys

        val materials = HashSet<Material>()
        if (outputTracked) materials.add(output)
        materials.addAll(nestedOutput)
        var outputInInputs = false
        for (slot in 0 until minOf(resultSlot, top.size)) {
            val stack = top.getItem(slot) ?: continue
            if (stack.type.isAir) continue
            if (stack.type == output) outputInInputs = true
            if (core.isTracked(stack.type)) materials.add(stack.type)
            materials.addAll(core.containedTracked(stack).keys)
        }
        if (materials.isEmpty()) return

        if (type in REPEATABLE_STACK_STATIONS && outputTracked && !event.isShiftClick &&
            event.action in SINGLE_TAKE_ACTIONS && !outputInInputs && current.maxStackSize > 1 &&
            canPreTagForCursor(player.uniqueId, current, event.cursor)
        ) {
            val taggedResult = current.clone()
            core.ownershipManager.setOwner(taggedResult, player.uniqueId)
            event.currentItem = taggedResult
        }

        val outputMaterials = HashSet<Material>(nestedOutput.size + 1)
        if (outputTracked) outputMaterials.add(output)
        outputMaterials.addAll(nestedOutput)

        scheduleStationDiff(
            player = player,
            inv = top,
            type = type,
            isCraft = false,
            materials = materials,
            outputMaterials = outputMaterials,
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onInventoryClose(event: InventoryCloseEvent) {
        if (core.shuttingDown) return
        val player = event.player as? Player ?: return
        if (core.shouldSkip(player)) return
        val top = event.view.topInventory
        val id = player.uniqueId
        // Settle any pending station diff on this inventory before checking leftover inputs for spills.
        pendingStations[id]?.takeIf { it.inventory === top }?.let { settleStationDiffNow(player, it) }

        val inputSlots = core.ownershipManager.personalInputSlots(top)
        if (inputSlots.isNotEmpty()) {
            val materials = HashSet<Material>()
            for (slot in inputSlots) {
                val stack = top.getItem(slot) ?: continue
                if (stack.type.isAir) continue
                if (core.isTracked(stack.type)) materials.add(stack.type)
                materials.addAll(core.containedTracked(stack).keys)
            }
            if (materials.isNotEmpty()) {
                val window = LedgerFlowCore.SideWindow()
                val preSnap = core.snapshotSide(player, materials, includePersonalInputs = true)
                val loc = player.location
                core.openWindow(id, window)
                core.settle.begin(id)
                core.scheduler.runForEntityLater(player, 1, Runnable {
                    try {
                        core.closeWindow(id, window)
                        val postSnap = core.snapshotSide(player, materials, includePersonalInputs = false)
                        val meta = LedgerMetadata.fromLocation(loc).copy(notes = "MENU_CLOSE_SPILL")
                        for ((mat, before) in preSnap.markCounts) {
                            val move = SideAccounting.settle(
                                before, postSnap.markCounts[mat] ?: MarkCounts.ZERO, window.adjust[mat] ?: MarkCounts.ZERO
                            )
                            if (move.debit > 0) core.appendAsync(id, LedgerAction.DROP, mat, -move.debit, meta)
                        }
                        if (core.worldStock != null) {
                            val out = HashMap<Pair<UUID, Material>, Int>()
                            for (key in preSnap.owners.keys + postSnap.owners.keys + window.ownerAdjust.keys) {
                                val d = (postSnap.owners[key] ?: 0) - (preSnap.owners[key] ?: 0) - (window.ownerAdjust[key] ?: 0)
                                if (d < 0) out[key] = -d
                            }
                            core.stockOut(out)
                        }
                    } finally {
                        core.settle.end(id)
                    }
                })
            }
        }
        if (!core.reconcileOnInventoryClose) return
        if (InventoryFlowHelper.classifyTopInventory(top) == null) return
        core.reconciliationEngine.reconcileAsync(player)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEnchant(event: EnchantItemEvent) {
        val player = event.enchanter
        if (core.shouldSkip(player)) return
        val id = player.uniqueId
        val meta = LedgerMetadata.fromLocation(event.enchantBlock.location)
            .copy(notes = "ENCHANT:${event.item.type.name}")

        if (player.gameMode != GameMode.CREATIVE && core.isTracked(Material.LAPIS_LAZULI)) {
            val lapisSlot = event.inventory.getItem(1)
            val cost = (event.whichButton() + 1).coerceIn(1, 3)
            if (lapisSlot != null && lapisSlot.type == Material.LAPIS_LAZULI &&
                core.ownershipManager.getOwner(lapisSlot) != null
            ) {
                val used = minOf(cost, lapisSlot.amount)
                if (used > 0) {
                    core.recordWindowLoss(id, lapisSlot, used)
                    core.appendAsync(
                        id, LedgerAction.CONSUME, Material.LAPIS_LAZULI, -used,
                        meta.copy(notes = "ENCHANT_LAPIS"),
                    )
                }
            }
        }

        val before = event.item.type
        val after = if (before == Material.BOOK) Material.ENCHANTED_BOOK else before
        if (after == before) return

        if (core.isTracked(after)) core.appendAsync(id, LedgerAction.STATION_OUTPUT, after, 1, meta)
        if (core.isTracked(before) && core.ownershipManager.getOwner(event.item) != null) {
            core.appendAsync(id, LedgerAction.CONSUME, before, -1, meta)
        }

        if (!core.isTracked(after)) return
        val pending = PendingEnchantRetag(event.inventory, id, after)
        pendingEnchantRetags.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(pending) } }
        core.settle.begin(id)
        core.scheduler.runForEntityLater(player, 1, Runnable {
            try {
                runEnchantRetag(player, pending)
            } finally {
                core.settle.end(id)
            }
        })
    }

    private fun runEnchantRetag(player: Player, pending: PendingEnchantRetag) {
        if (pending.done) return
        pending.done = true
        pendingEnchantRetags.computeIfPresent(pending.playerId) { _, set ->
            set.remove(pending)
            if (set.isEmpty()) null else set
        }
        val slot = pending.inv.getItem(0)
        if (slot != null && slot.type == pending.after) {
            val mark = core.ownershipManager.readMark(slot)
            if (mark.state == OwnershipManager.MarkState.FORGED) {
                core.ownershipManager.reportForged(pending.playerId, mark, slot)
                return
            }
            if (mark.state == OwnershipManager.MarkState.OTHER_KEY ||
                (mark.state == OwnershipManager.MarkState.UNSIGNED && mark.trusted == null)
            ) {
                return
            }
            core.ownershipManager.setOwner(slot, pending.playerId)
            pending.inv.setItem(0, slot)
        } else {
            core.retagTaken(player, pending.after, 1, includePersonalInputs = true)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnaceExtract(event: FurnaceExtractEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        if (!core.isTracked(event.itemType)) return

        // Q-dropping directly from a furnace output slot puts the unmarked item on the ground,
        // where PICKUP credits it once.
        val dropTick = furnaceDropTicks.remove(player.uniqueId)
        if (dropTick != null && dropTick == currentTick(player)) return

        val meta = LedgerMetadata.fromLocation(event.block.location)
            .copy(containerType = event.block.type.name, notes = "FURNACE:${event.block.type.name}")
        core.appendAsync(player.uniqueId, LedgerAction.STATION_OUTPUT, event.itemType, event.itemAmount, meta)
        val credit = core.stationCredits.add(player.uniqueId, event.itemType, event.itemAmount) ?: return
        core.scheduler.runForEntityLater(player, 2, Runnable { core.stationCredits.expire(player.uniqueId, credit) })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnaceSmelt(event: FurnaceSmeltEvent) {
        val source = event.source
        if (!core.isTracked(source.type) && core.containedTracked(source).isEmpty()) return
        core.drawDown(core.tallySingle(source))
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onFurnaceBurn(event: FurnaceBurnEvent) {
        val fuel = event.fuel
        if (!core.isTracked(fuel.type) && core.containedTracked(fuel).isEmpty()) return
        core.drawDown(core.tallySingle(fuel))
    }

    private fun currentTick(player: Player): Long =
        runCatching { player.world.fullTime }.getOrDefault(System.currentTimeMillis() / 50L)

    fun createCollectBlocker(): Listener = CollectBlocker()

    private inner class CollectBlocker : Listener {
        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        fun onCollect(event: InventoryClickEvent) {
            if (event.action != InventoryAction.COLLECT_TO_CURSOR) return
            val player = event.whoClicked as? Player ?: return
            if (core.shouldSkip(player)) return
            // Allow double-click sorting inside the player's own inventory.
            if (InventoryFlowHelper.classifyTopInventory(event.view.topInventory) == null) return
            val gathered = event.cursor?.takeIf { !it.type.isAir } ?: event.currentItem ?: return
            if (!core.isTracked(gathered.type) && core.containedTracked(gathered).isEmpty()) return
            event.isCancelled = true
        }
    }

    fun createSpigotBeaconListener(): Listener = SpigotBeaconListener()

    private class BeaconSession(val location: Location?, val inv: Inventory) : LedgerFlowCore.SideWindow() {
        val pre = ConcurrentHashMap<Material, MarkCounts>()
        override fun acceptsMaterial(material: Material): Boolean = pre.containsKey(material)
    }

    /**
     * Spigot fallback for servers without Paper's PlayerChangeBeaconEffectEvent. Snapshots tracked
     * items while a beacon is open and debits any payment that disappears when the beacon closes.
     */
    private inner class SpigotBeaconListener : Listener {
        private val sessions = ConcurrentHashMap<UUID, BeaconSession>()

        private fun track(player: Player, inv: Inventory, candidate: ItemStack?) {
            if (inv.type != InventoryType.BEACON || core.shouldSkip(player)) return
            val id = player.uniqueId
            val mats = HashSet<Material>()
            inv.getItem(0)?.takeIf { !it.type.isAir && core.isTracked(it.type) }?.let { mats.add(it.type) }
            candidate?.takeIf { !it.type.isAir && core.isTracked(it.type) }?.let { mats.add(it.type) }
            if (mats.isEmpty()) return
            val session = sessions.computeIfAbsent(id) {
                BeaconSession(runCatching { inv.location }.getOrNull(), inv).also { core.openWindow(id, it) }
            }
            val fresh = mats.filter { !session.pre.containsKey(it) }.toSet()
            if (fresh.isNotEmpty()) {
                val snap = core.snapshotSide(player, fresh, includePersonalInputs = true)
                for ((m, c) in snap.markCounts) session.pre.putIfAbsent(m, c)
            }
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onOpen(event: InventoryOpenEvent) {
            val player = event.player as? Player ?: return
            track(player, event.view.topInventory, null)
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onClick(event: InventoryClickEvent) {
            val player = event.whoClicked as? Player ?: return
            track(player, event.view.topInventory, event.currentItem ?: event.cursor)
        }

        @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
        fun onDrag(event: InventoryDragEvent) {
            val player = event.whoClicked as? Player ?: return
            track(player, event.view.topInventory, event.oldCursor)
        }

        @EventHandler(priority = EventPriority.MONITOR)
        fun onClose(event: InventoryCloseEvent) {
            val player = event.player as? Player ?: return
            val id = player.uniqueId
            val session = sessions.remove(id) ?: return
            if (session.inv !== event.view.topInventory) {
                core.closeWindow(id, session)
                return
            }
            core.settle.begin(id)
            core.scheduler.runForEntityLater(player, 1, Runnable {
                try {
                    core.closeWindow(id, session)
                    val post = core.snapshotSide(player, session.pre.keys, includePersonalInputs = false)
                    val meta = LedgerMetadata.fromLocation(session.location ?: player.location)
                        .copy(containerType = "BEACON", notes = "BEACON_PAYMENT")
                    for ((mat, before) in session.pre) {
                        val move = SideAccounting.settle(
                            before, post.markCounts[mat] ?: MarkCounts.ZERO, session.adjust[mat] ?: MarkCounts.ZERO
                        )
                        if (move.debit > 0) core.appendAsync(id, LedgerAction.CONSUME, mat, -move.debit, meta)
                    }
                } finally {
                    core.settle.end(id)
                }
            })
        }
    }

    private companion object {
        val FURNACE_TYPES = setOf(InventoryType.FURNACE, InventoryType.BLAST_FURNACE, InventoryType.SMOKER)

        val REPEATABLE_STACK_STATIONS = setOf(
            InventoryType.MERCHANT,
            InventoryType.STONECUTTER,
            InventoryType.LOOM,
            InventoryType.CARTOGRAPHY,
        )

        val SINGLE_TAKE_ACTIONS = setOf(
            InventoryAction.PICKUP_ALL,
            InventoryAction.PICKUP_ONE,
            InventoryAction.PICKUP_HALF,
            InventoryAction.PICKUP_SOME,
        )

        val STATION_RESULT_SLOTS = mapOf(
            InventoryType.ANVIL to 2,
            InventoryType.SMITHING to 3,
            InventoryType.LOOM to 3,
            InventoryType.STONECUTTER to 1,
            InventoryType.CARTOGRAPHY to 2,
            InventoryType.GRINDSTONE to 2,
            InventoryType.MERCHANT to 2,
        )
    }
}
