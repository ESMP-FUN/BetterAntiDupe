package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.ErrorReporter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Shared state and accounting operations for all ledger flow domain listeners.
 */
internal class LedgerFlowCore(
    val plugin: Plugin,
    val ledgerStorage: LedgerStorage,
    val ownershipManager: OwnershipManager,
    val reconciliationEngine: ReconciliationEngine,
    val witnessManager: WitnessManager,
    val trackedMaterials: Set<Material>,
    val logger: Logger,
    val scope: CoroutineScope,
    val scheduler: PlatformScheduler,
    val reconcileOnPickup: Boolean,
    val reconcileOnInventoryClose: Boolean,
    val flagSuspiciousPatterns: Boolean,
    val hopperMode: LedgerEventHandler.HopperMode,
    val blockCollectToCursor: Boolean,
    val settle: SettleTracker,
    val worldStock: WorldStock?,
) {
    val dropRegistry = ExpectedDropRegistry()
    val stockQueue = SerialQueue(scope)
    val stationCredits = StationCredits()

    @Volatile var shuttingDown = false

    open class SideWindow {
        val pickups = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val adjust = ConcurrentHashMap<Material, MarkCounts>()
        val ownerAdjust = ConcurrentHashMap<Pair<UUID, Material>, Int>()

        /** Only windows that already track [material] accept adjustments for it. */
        open fun acceptsMaterial(material: Material): Boolean = true
    }

    class PendingSideDiff(
        val materials: Set<Material>,
        val label: String,
        val location: Location,
        val ceiling: Map<Material, Int>,
        val isEntity: Boolean,
        val pre: Map<Material, MarkCounts>,
        val ownersBefore: Map<Pair<UUID, Material>, Int>,
        val trackStock: Boolean = true,
    ) : SideWindow() {
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = material in materials
    }

    class PendingRetag(val material: Material, val amount: Int) {
        @Volatile var done = false
    }

    class RetagResult(val retagged: Int, val previousOwner: UUID?) {
        companion object { val NONE = RetagResult(0, null) }
    }

    private val sideWindows = ConcurrentHashMap<UUID, MutableSet<SideWindow>>()
    val pendingSides = ConcurrentHashMap<UUID, PendingSideDiff>()
    val pendingRetags = ConcurrentHashMap<UUID, MutableSet<PendingRetag>>()
    private val flushHandlers = java.util.concurrent.CopyOnWriteArrayList<(Player, Boolean) -> Unit>()

    fun registerFlushHandler(handler: (player: Player, fromQuit: Boolean) -> Unit) {
        flushHandlers.add(handler)
    }

    /** Synchronously settles all pending windows and retags before a quit save or death drop. */
    fun flushAllPending(player: Player, fromQuit: Boolean) {
        val id = player.uniqueId
        pendingSides[id]?.let { settleSideDiffNow(player, it, fromQuit = fromQuit) }
        for (handler in flushHandlers) handler(player, fromQuit)
        pendingRetags[id]?.toList()?.forEach { runRetag(player, it) }
    }

    fun isTracked(material: Material): Boolean = material in trackedMaterials

    /** Creative is recorded like survival; the record is reset when the player leaves it. */
    fun shouldSkip(player: Player): Boolean = player.gameMode == GameMode.SPECTATOR

    fun singleCopy(stack: ItemStack): ItemStack =
        if (stack.amount > 1) stack.clone().also { it.amount = 1 } else stack

    fun heldIn(player: Player, hand: org.bukkit.inventory.EquipmentSlot): ItemStack? =
        player.inventory.getItem(hand)

    fun locationLabel(loc: Location): String =
        "${loc.world?.name ?: "?"} ${loc.blockX}, ${loc.blockY}, ${loc.blockZ}"

    fun mightHoldItems(type: Material): Boolean = InventoryFlowHelper.mightHoldItems(type)
    fun mightHoldItems(stack: ItemStack): Boolean = InventoryFlowHelper.mightHoldItems(stack)

    fun containedTracked(stack: ItemStack): Map<Material, Int> =
        InventoryFlowHelper.containedTracked(stack, ::isTracked, logger)

    fun tally(stack: ItemStack?): MutableMap<Pair<UUID, Material>, Int> =
        HashMap<Pair<UUID, Material>, Int>().also { ownershipManager.tallyOwners(stack, ::isTracked, it) }

    fun tallySingle(stack: ItemStack): Map<Pair<UUID, Material>, Int> = tally(singleCopy(stack))

    fun tallyNested(stack: ItemStack): Map<Pair<UUID, Material>, Int> {
        val one = singleCopy(stack)
        val t = tally(one)
        val owner = ownershipManager.getOwner(one)
        if (owner != null && isTracked(one.type)) t.merge(owner to one.type, -1, Int::plus)
        return t.filterValues { it > 0 }
    }

    fun byMaterial(tally: Map<Pair<UUID, Material>, Int>): Map<Material, Int> {
        val out = HashMap<Material, Int>()
        for ((key, n) in tally) if (n > 0) out.merge(key.second, n, Int::plus)
        return out
    }

    fun markCountsOf(stack: ItemStack, holder: UUID): Map<Material, MarkCounts> {
        val totals = HashMap<Material, Int>()
        if (isTracked(stack.type)) totals[stack.type] = stack.amount
        for ((m, c) in containedTracked(stack)) totals.merge(m, c, Int::plus)
        return InventoryFlowHelper.splitByMark(totals, tally(stack), holder)
    }

    fun snapshotSide(
        player: Player,
        materials: Set<Material>,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false,
    ): InventoryFlowHelper.SideSnapshot = InventoryFlowHelper.snapshotSide(
        player, materials, ownershipManager, ::isTracked, logger, cursor, includePersonalInputs
    )

    fun sideCounts(
        player: Player,
        materials: Set<Material>,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false,
    ): Map<Material, MarkCounts> = snapshotSide(player, materials, cursor, includePersonalInputs).markCounts

    fun countMaterialsInInventory(inv: org.bukkit.inventory.Inventory, materials: Set<Material>): Map<Material, Int> =
        InventoryFlowHelper.countMaterialsInInventory(inv, materials, ::isTracked, logger)

    fun countPlayerSide(
        player: Player,
        material: Material,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false,
    ): Int = sideCounts(player, setOf(material), cursor, includePersonalInputs)[material]?.total ?: 0

    fun considerTracked(stack: ItemStack?, ceiling: MutableMap<Material, Int>?, materials: MutableSet<Material>) {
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

    fun openWindow(player: UUID, window: SideWindow) {
        sideWindows.compute(player) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(window) } }
    }

    fun closeWindow(player: UUID, window: SideWindow) {
        sideWindows.computeIfPresent(player) { _, set -> set.remove(window); if (set.isEmpty()) null else set }
        while (true) (window.pickups.poll() ?: break).invoke()
    }

    fun windowsOf(player: UUID): Collection<SideWindow> = sideWindows[player] ?: emptySet()

    /** Records a synchronous loss (consume, totem, item break, beacon, lapis) in active side windows. */
    fun recordWindowLoss(playerId: UUID, stack: ItemStack, count: Int = 1) {
        if (count <= 0 || stack.type.isAir) return
        val windows = windowsOf(playerId)
        if (windows.isEmpty()) return
        val scaled = if (stack.amount == count) stack else stack.clone().also { it.amount = count }
        val counts = markCountsOf(scaled, playerId)
        val ownerTally = tally(scaled)
        for (window in windows) {
            for ((m, c) in counts) {
                if (!window.acceptsMaterial(m)) continue
                window.adjust.merge(m, StationAccounting.dropAdjustment(c), MarkCounts::plus)
            }
            for ((k, n) in ownerTally) {
                if (!window.acceptsMaterial(k.second)) continue
                window.ownerAdjust.merge(k, -n, Int::plus)
            }
        }
    }

    fun appendAsync(
        player: UUID,
        action: LedgerAction,
        material: Material,
        quantity: Int,
        metadata: LedgerMetadata,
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

    /** Appends an informational zero-quantity entry without disturbing [SettleTracker]. */
    fun appendInformationalAsync(
        player: UUID,
        action: LedgerAction,
        material: Material,
        metadata: LedgerMetadata,
    ) {
        scope.launch {
            try {
                ledgerStorage.appendBuilt(player, action, material, 0, metadata)
            } catch (e: Exception) {
                logger.warning("[Ledger] append failed: ${e.message}")
            }
        }
    }

    fun appendDebits(
        player: UUID,
        action: LedgerAction,
        outer: Material?,
        debits: Map<Material, Int>,
        meta: LedgerMetadata,
    ) {
        for ((material, count) in debits) {
            if (count <= 0) continue
            val m = if (outer != null && material != outer) {
                meta.copy(notes = listOfNotNull(meta.notes, "CONTENTS_OF:$outer").joinToString("|"))
            } else meta
            appendAsync(player, action, material, -count, m)
        }
    }

    fun appendContents(
        player: UUID,
        action: LedgerAction,
        contents: Map<Material, Int>,
        sign: Int,
        meta: LedgerMetadata,
    ) {
        for ((material, count) in contents) appendAsync(player, action, material, sign * count, meta)
    }

    fun stockOut(tally: Map<Pair<UUID, Material>, Int>) {
        val ws = worldStock ?: return
        if (tally.isEmpty()) return
        stockQueue.enqueue {
            try {
                ws.out(tally)
            } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    fun stockBack(actor: UUID, tally: Map<Pair<UUID, Material>, Int>, where: String?) {
        val ws = worldStock ?: return
        if (tally.isEmpty()) return
        stockQueue.enqueue {
            try {
                ws.back(actor, tally, where)
            } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    fun drawDown(tally: Map<Pair<UUID, Material>, Int>) {
        val ws = worldStock ?: return
        if (tally.isEmpty()) return
        stockQueue.enqueue {
            try {
                for ((key, amount) in tally) {
                    if (amount > 0) ws.drawDown(key.first, key.second, amount)
                }
            } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    fun settleStock(
        actor: UUID,
        before: Map<Pair<UUID, Material>, Int>,
        after: Map<Pair<UUID, Material>, Int>,
        adjust: Map<Pair<UUID, Material>, Int>,
        where: String?,
        ceiling: Map<Material, Int>?,
    ) {
        val ws = worldStock ?: return
        val plan = WorldStockSettlement.plan(actor, before, after, adjust, ceiling)
        if (plan.out.isEmpty() && plan.back.isEmpty()) return
        stockQueue.enqueue {
            try {
                ws.applySettle(actor, plan.out, plan.back, where)
            } catch (e: Exception) {
                logger.warning("[Ledger] world stock update failed: ${e.message}")
                ErrorReporter.report("world-stock-update", e)
            }
        }
    }

    fun authorizeDrop(
        material: Material,
        amount: Int,
        loc: Location,
        sourcePlayer: UUID?,
        sourceContext: String? = null,
    ) {
        dropRegistry.authorizeDrop(material, amount, loc, sourcePlayer, sourceContext)
    }

    fun authorizeItemAndContents(
        stack: ItemStack,
        loc: Location,
        sourcePlayer: UUID?,
        sourceContext: String?,
    ) {
        if (isTracked(stack.type)) authorizeDrop(stack.type, stack.amount, loc, sourcePlayer, sourceContext)
        for ((m, c) in containedTracked(stack)) authorizeDrop(m, c, loc, sourcePlayer, sourceContext)
    }

    fun markEntityConsumedAsync(entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int) {
        scope.launch {
            try {
                ledgerStorage.markEntityPickup(entityUuid, playerUuid, material, amount)
            } catch (e: Exception) {
                logger.warning("[Ledger] entity pickup record failed: ${e.message}")
            }
        }
    }

    /**
     * Gives the taker's tag to up to [amount] of [material] that is claimable (unmarked or trusted
     * foreign mark). Forged, unknown-key, and rejected unsigned marks are left untouched so they
     * cannot be laundered into valid signatures.
     */
    fun retagTaken(
        player: Player,
        material: Material,
        amount: Int,
        includePersonalInputs: Boolean = false,
    ): RetagResult {
        val id = player.uniqueId
        var remaining = amount
        var previous: UUID? = null
        val inv = player.inventory

        fun tryClaimLoose(stack: ItemStack, writeBack: (ItemStack) -> Unit) {
            if (remaining <= 0 || stack.type != material) return
            val mark = ownershipManager.readMark(stack)
            when {
                mark.state == OwnershipManager.MarkState.FORGED -> {
                    ownershipManager.reportForged(id, mark, stack)
                    return
                }
                mark.state == OwnershipManager.MarkState.OTHER_KEY -> return
                mark.state == OwnershipManager.MarkState.UNSIGNED && mark.trusted == null -> return
                mark.trusted == id -> return
            }
            if (stack.amount <= remaining) {
                ownershipManager.setOwner(stack, id)
                writeBack(stack)
                remaining -= stack.amount
                if (previous == null) previous = mark.trusted
            } else {
                val free = inv.firstEmpty()
                if (free < 0) return
                val split = stack.clone().also { it.amount = remaining }
                ownershipManager.setOwner(split, id)
                stack.amount -= remaining
                writeBack(stack)
                inv.setItem(free, split)
                remaining = 0
                if (previous == null) previous = mark.trusted
            }
        }

        val cursor = player.itemOnCursor
        if (!cursor.type.isAir) tryClaimLoose(cursor) { player.setItemOnCursor(it) }

        for (slot in 0 until inv.size) {
            if (remaining <= 0) break
            val stack = inv.getItem(slot) ?: continue
            if (stack.type.isAir) continue
            tryClaimLoose(stack) { inv.setItem(slot, it) }
        }
        if (includePersonalInputs && remaining > 0) {
            val top = player.openInventory.topInventory
            for (slot in ownershipManager.personalInputSlots(top)) {
                if (remaining <= 0) break
                val stack = top.getItem(slot) ?: continue
                if (stack.type.isAir) continue
                tryClaimLoose(stack) { top.setItem(slot, it) }
            }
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
            if (includePersonalInputs && (budget[material] ?: 0) > 0) {
                val top = player.openInventory.topInventory
                for (slot in ownershipManager.personalInputSlots(top)) {
                    if ((budget[material] ?: 0) <= 0) break
                    val stack = top.getItem(slot) ?: continue
                    if (!mightHoldItems(stack)) continue
                    val result = ownershipManager.retagNested(stack, id, ::isTracked, budget)
                    if (result.changed) {
                        top.setItem(slot, stack)
                        if (previous == null) previous = result.previousOwner
                    }
                }
            }
            remaining = budget[material] ?: 0
        }
        if (remaining > 0) {
            logger.fine("[Ledger] ${player.name}: $remaining x $material taken could not be retagged")
        }
        return RetagResult(amount - remaining, previous)
    }

    fun scheduleSideDiff(
        player: Player,
        materials: Set<Material>,
        label: String,
        loc: Location,
        ceiling: Map<Material, Int>,
        isEntity: Boolean,
        trackStock: Boolean = true,
    ) {
        val id = player.uniqueId
        pendingSides[id]?.let { settleSideDiffNow(player, it) }
        val snap = snapshotSide(player, materials)
        val pending = PendingSideDiff(
            materials = materials,
            label = label,
            location = loc,
            ceiling = ceiling,
            isEntity = isEntity,
            pre = snap.markCounts,
            ownersBefore = if (trackStock && worldStock != null) snap.owners else emptyMap(),
            trackStock = trackStock,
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

    fun discardSideDiff(id: UUID, pending: PendingSideDiff) {
        if (pending.settled) return
        pending.settled = true
        pendingSides.remove(id, pending)
        closeWindow(id, pending)
    }

    fun settleSideDiffNow(player: Player, pending: PendingSideDiff, fromQuit: Boolean = false) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingSides.remove(id, pending)
        closeWindow(id, pending)
        if (!fromQuit && !player.isOnline) return
        val materials = pending.materials
        val loc = pending.location
        val snap = snapshotSide(player, materials)
        if (pending.trackStock && worldStock != null) {
            settleStock(id, pending.ownersBefore, snap.owners, pending.ownerAdjust, locationLabel(loc), pending.ceiling)
        }
        val meta = LedgerMetadata.fromLocation(player.location).withContainer(pending.label, loc)
        for (mat in materials) {
            val move = SideAccounting.settle(
                pending.pre[mat] ?: MarkCounts.ZERO,
                snap.markCounts[mat] ?: MarkCounts.ZERO,
                pending.adjust[mat] ?: MarkCounts.ZERO,
                pending.ceiling[mat] ?: 0,
            )
            val retag = if (move.retag > 0) retagTaken(player, mat, move.retag) else RetagResult.NONE
            val credit = SideAccounting.creditAfterRetag(move, retag.retagged)
            val previousOwner = retag.previousOwner
            if (move.debit > 0) {
                appendAsync(
                    id,
                    if (pending.isEntity) LedgerAction.ENTITY_PUT else LedgerAction.CONTAINER_PUT,
                    mat,
                    -move.debit,
                    meta,
                )
            }
            if (credit > 0) {
                val takeMeta = if (previousOwner != null && previousOwner != id) meta.withRelatedPlayer(previousOwner) else meta
                appendAsync(
                    id,
                    if (pending.isEntity) LedgerAction.ENTITY_TAKE else LedgerAction.CONTAINER_TAKE,
                    mat,
                    credit,
                    takeMeta,
                )
            }
        }
    }

    fun retagLater(player: Player, material: Material, amount: Int) {
        if (amount <= 0 || !isTracked(material)) return
        val id = player.uniqueId
        val retag = PendingRetag(material, amount)
        pendingRetags.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(retag) } }
        settle.begin(id)
        scheduler.runForEntityLater(player, 1, Runnable {
            try {
                runRetag(player, retag)
            } finally {
                settle.end(id)
            }
        })
    }

    fun runRetag(player: Player, retag: PendingRetag) {
        if (retag.done) return
        retag.done = true
        pendingRetags.computeIfPresent(player.uniqueId) { _, set -> set.remove(retag); if (set.isEmpty()) null else set }
        retagTaken(player, retag.material, retag.amount)
    }

    fun recordTake(
        player: Player,
        mat: Material,
        qty: Int,
        target: InventoryFlowHelper.StorageTarget,
        previousOwner: UUID?,
    ) {
        val action = if (target.isEntity) LedgerAction.ENTITY_TAKE else LedgerAction.CONTAINER_TAKE
        var meta = LedgerMetadata.fromLocation(player.location).withContainer(target.label, target.location)
        if (previousOwner != null && previousOwner != player.uniqueId) meta = meta.withRelatedPlayer(previousOwner)
        appendAsync(player.uniqueId, action, mat, qty, meta)
    }

    fun recordPut(player: Player, mat: Material, qty: Int, target: InventoryFlowHelper.StorageTarget) {
        val action = if (target.isEntity) LedgerAction.ENTITY_PUT else LedgerAction.CONTAINER_PUT
        val meta = LedgerMetadata.fromLocation(player.location).withContainer(target.label, target.location)
        appendAsync(player.uniqueId, action, mat, -qty, meta)
    }
}
