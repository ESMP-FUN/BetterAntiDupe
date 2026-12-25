package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Gives a player the mark on items another plugin hands them (auction houses, shops, orders,
 * crates, graves, kits) and credits their record with them, so those items stack with the
 * player's own. Such plugins add items straight to the inventory, often a few ticks later after a
 * database round trip, so each sign of one starts a short watch of the inventory instead of a
 * same-tick diff.
 *
 * Only unmarked items and items with someone else's trusted mark are claimed, and the credit is
 * exactly what was claimed, so a claim never changes a player's surplus. Faked marks are left for
 * the forged-mark check.
 *
 * Items going the other way, into a plugin, are settled when they reach someone else: the
 * previous holder is debited then, unless the items were already counted as put away in the
 * world, as death drops kept in a grave are. Items a shop buys up are debited from a count before
 * and after the sale.
 */
class PluginDeliveries(
    private val plugin: Plugin,
    private val ledgerStorage: LedgerStorage,
    private val ownershipManager: OwnershipManager,
    private val trackedMaterials: Set<Material>,
    private val settle: SettleTracker,
    private val scope: CoroutineScope,
    private val scheduler: PlatformScheduler,
    private val logger: Logger,
    private val worldStock: WorldStock?,
    private val deliveryConfig: DeliveryConfig = DeliveryConfig(),
) : Listener {

    enum class CommandMode { ALLOWLIST, DENYLIST, ALL }

    data class DeliveryConfig(
        val commandMode: CommandMode = CommandMode.DENYLIST,
        val commandList: Set<String> = emptySet(),
        val trustedPlugins: Set<String> = emptySet(),
        val ignoredPlugins: Set<String> = emptySet(),
    ) {
        private val normalizedCommands = commandList.map { it.trim().removePrefix("/").lowercase() }.filter { it.isNotEmpty() }.toSet()
        private val normalizedTrusted = trustedPlugins.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()
        private val normalizedIgnored = ignoredPlugins.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

        fun isCommandAllowed(rawLabel: String): Boolean {
            val typed = rawLabel.trim().removePrefix("/").lowercase()
            // "/essentials:kit" runs the same command as "/kit".
            val label = if (typed in normalizedCommands) typed else typed.substringAfter(':')
            if (label.isEmpty()) return false
            return when (commandMode) {
                CommandMode.ALL -> true
                CommandMode.ALLOWLIST -> label in normalizedCommands
                CommandMode.DENYLIST ->
                    label !in DeliveryWatchPolicy.NON_DELIVERY_COMMANDS && label !in normalizedCommands
            }
        }

        fun isPluginAllowed(pluginName: String?): Boolean {
            if (pluginName.isNullOrBlank()) return true
            val lower = pluginName.trim().lowercase()
            if (lower in normalizedIgnored) return false
            if (normalizedTrusted.isNotEmpty() && lower !in normalizedTrusted) return false
            return true
        }
    }

    private class Watch {
        @Volatile var until = 0L
        /** Separate window for hooked plugin events so generic commands can never extend it. */
        @Volatile var unboundedUntil = 0L
        @Volatile var lastInteractionAt = 0L
        @Volatile var lastFingerprint = 0
        @Volatile var source = ""
        // Keys are detached single-item copies, retaining the prior owner and other metadata.
        @Volatile var baselineClaimable: Map<ItemStack, Int>? = null
        @Volatile var originalSlots: List<ItemStack?> = emptyList()
        /** A player's own items coming back out of a grave, per material. */
        val ownReturns = ConcurrentHashMap<Material, OwnReturn>()
        val graves = java.util.Collections.synchronizedList(ArrayList<GraveTracker>())
    }

    private class GraveTracker(
        val guiRef: WeakReference<Inventory>,
        val initialOwn: Map<Material, Int>,
    )

    /** Up to [expected] items may come back; [baseline] is what the player held of their own before. */
    private class OwnReturn(@Volatile var expected: Int, val baseline: Int) {
        @Volatile var credited = 0
    }

    private class SaleSnapshot(val counts: Map<Pair<UUID, Material>, Int>, val startedAt: Long)

    /** Marked tracked items each player held when a shop sale started, until the sale ends. */
    private val saleSnapshots = ConcurrentHashMap<UUID, SaleSnapshot>()

    private val watches = ConcurrentHashMap<UUID, Watch>()

    /**
     * What players carried of their own when they left, to settle sales made while they are away.
     * Unused with shared storage, where they may have played on another server since.
     */
    private val heldAtQuit: MutableMap<UUID, Map<Material, Int>> = java.util.Collections.synchronizedMap(
        object : LinkedHashMap<UUID, Map<Material, Int>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, Map<Material, Int>>): Boolean =
                size > MAX_HELD_AT_QUIT
        }
    )

    fun pruneMaintenance(now: Long = System.currentTimeMillis()) {
        saleSnapshots.entries.removeIf { now - it.value.startedAt > SALE_SNAPSHOT_TTL_MS }
    }

    /**
     * Watches [player]'s inventory for a few seconds, crediting what arrives to [source]. With
     * [onlyChanges], what the player already held when the watch began is left alone: any
     * command, even a mistyped one, starts a watch. Commands never extend an unbounded hooked-event
     * watch and merge their baseline upward when no plugin menu is open.
     */
    private fun watch(
        player: Player,
        source: String,
        onlyChanges: Boolean = true,
        isCommand: Boolean = false,
        now: Long = System.currentTimeMillis(),
    ): Watch? {
        var started: Watch? = null
        val inMenu = isPluginMenu(player.openInventory.topInventory)
        val watch = watches.compute(player.uniqueId) { _, current ->
            val target = current ?: Watch().also { fresh ->
                started = fresh
                if (onlyChanges) {
                    fresh.baselineClaimable = countClaimable(player)
                    fresh.originalSlots = player.inventory.contents.map { it?.clone() }
                }
            }
            target.lastInteractionAt = now
            target.source = source
            when {
                !onlyChanges -> {
                    target.unboundedUntil = maxOf(target.unboundedUntil, now + DeliveryWatchPolicy.HOOKED_WATCH_MS)
                    target.until = maxOf(target.until, now + DeliveryWatchPolicy.WATCH_MS)
                }
                isCommand -> {
                    target.until = maxOf(target.until, now + DeliveryWatchPolicy.COMMAND_WATCH_MS)
                    if (current != null) {
                        val snap = countClaimable(player)
                        val existing = target.baselineClaimable
                        if (existing == null) {
                            target.baselineClaimable = snap
                            target.originalSlots = player.inventory.contents.map { it?.clone() }
                        } else if (!inMenu) {
                            target.baselineClaimable = DeliveryWatchPolicy.mergeBaselineUpward(existing, snap)
                            target.originalSlots = player.inventory.contents.map { it?.clone() }
                        }
                    }
                }
                else -> {
                    target.until = maxOf(target.until, now + DeliveryWatchPolicy.WATCH_MS)
                    if (current != null && target.baselineClaimable == null) {
                        target.baselineClaimable = countClaimable(player)
                        target.originalSlots = player.inventory.contents.map { it?.clone() }
                    }
                }
            }
            target
        }
        started?.let { scheduler.runForEntityLater(player, FIRST_SCAN_TICKS, scan(player, it)) }
        return watch
    }

    private fun identity(stack: ItemStack): ItemStack = stack.clone().apply { amount = 1 }

    private fun inventoryFingerprint(player: Player): Int {
        var h = 17
        val inv = player.inventory.contents
        for (i in inv.indices) {
            val s = inv[i]
            h = 31 * h + (if (s == null || s.type.isAir) 0 else (s.type.ordinal * 31 + s.amount))
        }
        val cursor = player.itemOnCursor
        h = 31 * h + (if (cursor.type.isAir) 0 else (cursor.type.ordinal * 31 + cursor.amount))
        return h
    }

    private fun countClaimable(player: Player): Map<ItemStack, Int> {
        val owner = player.uniqueId
        val counts = HashMap<ItemStack, Int>()
        val budget = OwnershipManager.ScanBudget(OwnershipManager.MAX_INVENTORY_STACKS)
        fun add(stack: ItemStack?) {
            if (stack == null || stack.type.isAir) return
            if (stack.type in trackedMaterials && ownershipManager.isClaimable(stack, owner)) {
                counts.merge(identity(stack), stack.amount, Int::plus)
            }
            if (mightHoldItems(stack)) collectClaimableNested(stack, owner, counts, 0, budget, stack.amount.coerceAtLeast(1))
        }
        player.inventory.contents.forEach { add(it) }
        ownershipManager.heldOutsideInventory(player).forEach { add(it) }
        return counts
    }

    private fun collectClaimableNested(
        holder: ItemStack,
        owner: UUID,
        counts: MutableMap<ItemStack, Int>,
        depth: Int,
        budget: OwnershipManager.ScanBudget = OwnershipManager.ScanBudget(),
        multiplier: Int = 1,
    ) {
        if (depth + 1 >= OwnershipManager.MAX_RECURSION_DEPTH || !budget.tryConsume()) return
        val meta = if (holder.hasItemMeta()) holder.itemMeta else null
        fun visit(inner: ItemStack?) {
            if (inner == null || inner.type.isAir) return
            if (inner.type in trackedMaterials && ownershipManager.isClaimable(inner, owner)) {
                counts.merge(identity(inner), OwnershipManager.safeMultiply(inner.amount, multiplier), Int::plus)
            }
            if (mightHoldItems(inner)) {
                collectClaimableNested(
                    inner, owner, counts, depth + 1, budget,
                    OwnershipManager.safeMultiply(multiplier, inner.amount.coerceAtLeast(1)),
                )
            }
        }
        if (meta is org.bukkit.inventory.meta.BlockStateMeta && meta.hasBlockState()) {
            when (val state = runCatching { meta.blockState }.getOrNull()) {
                is org.bukkit.inventory.BlockInventoryHolder ->
                    runCatching { state.inventory.contents }.getOrNull()?.forEach { visit(it) }
                is org.bukkit.block.Campfire ->
                    for (slot in 0 until state.size) visit(state.getItem(slot))
                is org.bukkit.block.BrushableBlock ->
                    visit(runCatching { state.item }.getOrNull())
            }
        }
        if (meta is org.bukkit.inventory.meta.BundleMeta) meta.items.forEach { visit(it) }
        SulfurCubeAccess.absorbedItem(holder)?.let { visit(it) }
    }

    private fun scan(player: Player, watch: Watch): Runnable = Runnable {
        if (!player.isOnline) {
            watches.remove(player.uniqueId, watch)
            return@Runnable
        }
        val now = System.currentTimeMillis()
        val top = player.openInventory.topInventory
        val inPluginMenu = isPluginMenu(top)
        val inVanillaContainer = top.type != InventoryType.CRAFTING && top.type != InventoryType.CREATIVE && !inPluginMenu
        val blocked = settle.isSettling(player.uniqueId) || inVanillaContainer
        var idleSkip = false
        if (!blocked) {
            val fp = inventoryFingerprint(player)
            val isIdleMenu = inPluginMenu && watch.ownReturns.isEmpty() &&
                !DeliveryWatchPolicy.isUnboundedActive(now, watch.unboundedUntil) &&
                now - watch.lastInteractionAt > DeliveryWatchPolicy.IDLE_BACKOFF_AFTER_MS &&
                fp == watch.lastFingerprint
            if (isIdleMenu) {
                idleSkip = true
            } else {
                watch.lastFingerprint = fp
                try {
                    claim(player, watch, now)
                    if (watch.ownReturns.isNotEmpty()) creditOwnReturns(player, watch)
                } catch (e: Exception) {
                    logger.warning("[Ledger] could not mark items another plugin gave ${player.name}: ${e.message}")
                    com.esmpfun.antidupe.util.ErrorReporter.report("plugin-delivery-claim", e)
                }
            }
        }
        val keep = watches.computeIfPresent(player.uniqueId) { _, current ->
            if (current !== watch) current
            else if (DeliveryBaseline.keepWatching(now, current.until, inPluginMenu, blocked)) current
            else null
        } === watch
        if (keep) {
            val delay = if (idleSkip) IDLE_SCAN_TICKS else SCAN_TICKS
            scheduler.runForEntityLater(player, delay, scan(player, watch))
        }
    }

    private fun claim(player: Player, watch: Watch, now: Long = System.currentTimeMillis()) {
        if (player.gameMode == org.bukkit.GameMode.SPECTATOR) return
        val source = watch.source
        val useUnbounded = DeliveryWatchPolicy.isUnboundedActive(now, watch.unboundedUntil)
        val baseline = if (useUnbounded) null else watch.baselineClaimable
        val budget = if (baseline != null) {
            DeliveryBudget(baseline, countClaimable(player)) { it.type }.also {
                if (it.exhausted()) return
            }
        } else null
        val id = player.uniqueId
        val claimed = HashMap<Material, Int>()
        val released = HashMap<Pair<UUID, Material>, Int>()
        val inv = player.inventory
        val claimedSlots = ArrayList<Int>()
        for (slot in 0 until inv.size) {
            if (budget != null && budget.exhausted()) break
            val stack = inv.getItem(slot) ?: continue
            if (stack == watch.originalSlots.getOrNull(slot)) continue
            if (claimStack(stack, id, claimed, released, budget, inv, slot, claimedSlots)) {
                inv.setItem(slot, stack)
            }
        }
        val cursor = player.itemOnCursor
        if ((budget == null || !budget.exhausted()) &&
            claimStack(cursor, id, claimed, released, budget, inv, -1, claimedSlots)
        ) {
            player.setItemOnCursor(cursor)
        }
        if (claimed.isEmpty()) return
        mergeClaimed(player, claimedSlots)

        val base = LedgerMetadata.fromLocation(player.location).copy(notes = formatAttribution("PLUGIN_DELIVERY", source))
        for ((material, amount) in claimed) {
            val from = released.keys.filter { it.second == material }.map { it.first }.distinct().singleOrNull()
            append(id, LedgerAction.RECEIVE, material, amount, if (from != null) base.withRelatedPlayer(from) else base)
        }
        for ((key, amount) in released) debitPreviousHolder(key.first, key.second, amount, base.withRelatedPlayer(id))
    }

    internal fun debitPreviousHolder(previous: UUID, material: Material, amount: Int, meta: LedgerMetadata) {
        val ws = worldStock ?: return
        settle.begin(previous)
        val online = plugin.server.getPlayer(previous)
        if (online == null) {
            launchDebit(previous, material, amount, meta, ws, heldAtQuit[previous]?.let { it[material] ?: 0 }, offline = true)
            return
        }
        scheduler.runForEntity(
            online,
            Runnable {
                val held = ownCounts(online, setOf(material), includeMenu = false)[material] ?: 0
                launchDebit(previous, material, amount, meta, ws, held, offline = false)
            },
            Runnable { launchDebit(previous, material, amount, meta, ws, held = null, offline = true) },
        )
    }

    /**
     * An [offline] owner's stored items are never drawn down: whether the sold ones came from there
     * is unknown, and a wrong guess reads as a chest dupe once the owner empties that chest.
     */
    private fun launchDebit(
        previous: UUID,
        material: Material,
        amount: Int,
        meta: LedgerMetadata,
        ws: WorldStock,
        held: Int?,
        offline: Boolean,
    ) {
        scope.launch {
            try {
                if (!ws.ready) return@launch
                val fromInventory = if (held == null) 0
                    else (ledgerStorage.getBalance(previous, material) - held).coerceIn(0, amount)
                val debit = if (offline) fromInventory
                    else amount - ws.drawDown(previous, material, amount - fromInventory)
                if (debit > 0) ledgerStorage.appendBuilt(previous, LedgerAction.GIVE, material, -debit, meta)
            } catch (e: Exception) {
                logger.warning("[Ledger] append failed: ${e.message}")
            } finally {
                settle.end(previous)
            }
        }
    }

    private fun append(player: UUID, action: LedgerAction, material: Material, quantity: Int, meta: LedgerMetadata) {
        settle.begin(player)
        scope.launch {
            try {
                ledgerStorage.appendBuilt(player, action, material, quantity, meta)
            } catch (e: Exception) {
                logger.warning("[Ledger] append failed: ${e.message}")
            } finally {
                settle.end(player)
            }
        }
    }

    /**
     * Credits a player's own items as they come back out of their grave, capped by both the actual
     * decrease observed in the tracked grave GUI(s) and stored WorldStock. Items the grave took
     * before the death was recorded never left the player's record, so only what the record is
     * short of is credited.
     */
    private fun creditOwnReturns(player: Player, watch: Watch) {
        val ws = worldStock ?: return
        if (!ws.ready) return
        val id = player.uniqueId
        val now = ownCounts(player, watch.ownReturns.keys, includeMenu = false)
        val graveRemoved = computeGraveRemoved(id, watch)
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = formatAttribution("PLUGIN_RETURN", watch.source))
        for ((material, ret) in watch.ownReturns) {
            val gained = (now[material] ?: 0) - ret.baseline
            val cap = if (graveRemoved != null) minOf(ret.expected, graveRemoved[material] ?: 0) else ret.expected
            val back = minOf(gained, cap) - ret.credited
            if (back <= 0) continue
            ret.credited += back
            val held = now[material] ?: 0
            settle.begin(id)
            scope.launch {
                try {
                    creditReturn(ws, id, material, back, held, meta)
                } catch (e: Exception) {
                    logger.warning("[Ledger] append failed: ${e.message}")
                } finally {
                    settle.end(id)
                }
            }
        }
    }

    internal suspend fun creditReturn(ws: WorldStock, id: UUID, material: Material, back: Int, held: Int, meta: LedgerMetadata) {
        val fromStorage = ws.drawDown(id, material, back)
        val credit = minOf(fromStorage, held - ledgerStorage.getBalance(id, material))
        if (credit > 0) ledgerStorage.appendBuilt(id, LedgerAction.RECEIVE, material, credit, meta)
    }

    private fun computeGraveRemoved(owner: UUID, watch: Watch): Map<Material, Int>? {
        val snapshot = synchronized(watch.graves) { watch.graves.toList() }
        if (snapshot.isEmpty()) return null
        val removed = HashMap<Material, Int>()
        var sawLiveGui = false
        for (tracker in snapshot) {
            val gui = tracker.guiRef.get() ?: continue
            sawLiveGui = true
            val sink = HashMap<Pair<UUID, Material>, Int>()
            gui.contents.forEach { ownershipManager.tallyOwners(it, ::isTracked, sink) }
            val currentOwn = sink.filterKeys { it.first == owner }.mapKeys { it.key.second }
            for ((mat, initial) in tracker.initialOwn) {
                val delta = initial - (currentOwn[mat] ?: 0)
                if (delta > 0) removed.merge(mat, delta, Int::plus)
            }
        }
        return if (sawLiveGui) removed else null
    }

    private fun markedCounts(player: Player, materials: Set<Material>?, includeMenu: Boolean): Map<Pair<UUID, Material>, Int> {
        val sink = HashMap<Pair<UUID, Material>, Int>()
        player.inventory.contents.forEach { ownershipManager.tallyOwners(it, ::isTracked, sink) }
        ownershipManager.tallyOwners(player.itemOnCursor, ::isTracked, sink)
        if (includeMenu) {
            val top = player.openInventory.topInventory
            if (isPluginMenu(top)) top.contents.forEach { ownershipManager.tallyOwners(it, ::isTracked, sink) }
        }
        if (materials == null) return sink
        return sink.filterKeys { it.second in materials }
    }

    private fun ownCounts(player: Player, materials: Set<Material>?, includeMenu: Boolean): Map<Material, Int> {
        val id = player.uniqueId
        val out = HashMap<Material, Int>()
        for ((key, amount) in markedCounts(player, materials, includeMenu)) {
            if (key.first == id) out.merge(key.second, amount, Int::plus)
        }
        return out
    }

    /**
     * Claims [stack] and anything tracked inside it, adding what became [owner]'s to [claimed]
     * and what someone else's mark gave up to [released]. Appends the actual claimed slot index
     * (`splitTarget` when split, otherwise [slot]) to [claimedSlots].
     */
    private fun claimStack(
        stack: ItemStack,
        owner: UUID,
        claimed: MutableMap<Material, Int>,
        released: MutableMap<Pair<UUID, Material>, Int>,
        budget: DeliveryBudget<ItemStack>?,
        inv: org.bukkit.inventory.PlayerInventory?,
        slot: Int,
        claimedSlots: MutableList<Int>,
    ): Boolean {
        if (stack.type.isAir) return false
        val holder = mightHoldItems(stack)
        val topClaimable = stack.type in trackedMaterials && ownershipManager.isClaimable(stack, owner)
        if (!topClaimable && !holder) return false

        val before = HashMap<Pair<UUID, Material>, Int>()
        ownershipManager.tallyOwners(stack, ::isTracked, before)
        var changed = false
        var splitStack: ItemStack? = null
        var splitTarget: Int? = null
        if (topClaimable) {
            val key = identity(stack)
            val allowed = budget?.available(key, stack.type) ?: Int.MAX_VALUE
            if (allowed > 0) {
                if (stack.amount <= allowed) {
                    budget?.reserve(key, stack.type, stack.amount)
                    ownershipManager.setOwner(stack, owner)
                    changed = true
                } else if (inv != null) {
                    val free = inv.firstEmpty()
                    if (free >= 0) {
                        val split = stack.clone().also { it.amount = allowed }
                        ownershipManager.setOwner(split, owner)
                        stack.amount -= allowed
                        inv.setItem(free, split)
                        budget?.reserve(key, stack.type, allowed)
                        splitStack = split
                        splitTarget = free
                        changed = true
                    }
                }
            }
        }
        if (holder) {
            val copies = stack.amount.coerceAtLeast(1)
            val nested = ownershipManager.retagNested(stack, owner, ::isTracked, claimable = {
                ownershipManager.isClaimable(it, owner) &&
                    (budget == null || budget.reserve(identity(it), it.type, OwnershipManager.safeMultiply(it.amount, copies)))
            })
            if (nested.changed) changed = true
            if (splitStack != null) {
                val splitCopies = splitStack.amount.coerceAtLeast(1)
                val nestedSplit = ownershipManager.retagNested(splitStack, owner, ::isTracked, claimable = {
                    ownershipManager.isClaimable(it, owner) &&
                        (budget == null || budget.reserve(identity(it), it.type, OwnershipManager.safeMultiply(it.amount, splitCopies)))
                })
                if (nestedSplit.changed && inv != null && splitTarget != null) {
                    inv.setItem(splitTarget, splitStack)
                }
            }
        }
        if (!changed) return false

        val after = HashMap<Pair<UUID, Material>, Int>()
        ownershipManager.tallyOwners(stack, ::isTracked, after)
        if (splitStack != null) ownershipManager.tallyOwners(splitStack, ::isTracked, after)
        for ((key, amount) in after) {
            if (key.first != owner) continue
            val gained = amount - (before[key] ?: 0)
            if (gained > 0) claimed.merge(key.second, gained, Int::plus)
        }
        for ((key, amount) in before) {
            if (key.first == owner) continue
            val lost = amount - (after[key] ?: 0)
            if (lost > 0) released.merge(key, lost, Int::plus)
        }
        val targetSlot = splitTarget ?: slot
        if (targetSlot >= 0) claimedSlots.add(targetSlot)
        return true
    }

    private fun mergeClaimed(player: Player, claimedSlots: List<Int>) {
        val inv = player.inventory
        val storage = inv.storageContents.size
        for (from in claimedSlots) {
            if (from >= storage) continue
            val moving = inv.getItem(from) ?: continue
            for (to in 0 until storage) {
                if (to == from) continue
                val target = inv.getItem(to) ?: continue
                if (target.amount >= target.maxStackSize || !target.isSimilar(moving)) continue
                val moved = minOf(target.maxStackSize - target.amount, moving.amount)
                target.amount += moved
                moving.amount -= moved
                inv.setItem(to, target)
                if (moving.amount <= 0) break
            }
            inv.setItem(from, if (moving.amount > 0) moving else null)
        }
    }

    private fun isTracked(material: Material): Boolean = material in trackedMaterials
    private fun mightHoldItems(stack: ItemStack): Boolean = InventoryFlowHelper.mightHoldItems(stack)
    private fun isPluginMenu(top: Inventory): Boolean = InventoryFlowHelper.isPluginMenu(top)

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuOpen(event: InventoryOpenEvent) {
        val player = event.player as? Player ?: return
        if (isPluginMenu(event.inventory)) watchMenuIfAllowed(player, event.inventory)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuClick(event: InventoryClickEvent) {
        val player = event.whoClicked as? Player ?: return
        val top = event.view.topInventory
        if (isPluginMenu(top)) watchMenuIfAllowed(player, top)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuDrag(event: InventoryDragEvent) {
        val player = event.whoClicked as? Player ?: return
        val top = event.view.topInventory
        if (isPluginMenu(top)) watchMenuIfAllowed(player, top)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuClose(event: InventoryCloseEvent) {
        val player = event.player as? Player ?: return
        if (isPluginMenu(event.inventory)) watchMenuIfAllowed(player, event.inventory)
    }

    private fun watchMenuIfAllowed(player: Player, top: Inventory) {
        val pluginName = menuPluginName(top)
        if (!deliveryConfig.isPluginAllowed(pluginName)) return
        val source = if (pluginName != null) "menu of $pluginName" else "menu"
        watch(player, source)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) {
        val label = event.message.removePrefix("/").substringBefore(' ').lowercase()
        if (label.isEmpty() || !deliveryConfig.isCommandAllowed(label)) return
        watch(event.player, "command /$label", onlyChanges = true, isCommand = true)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        watches.remove(event.player.uniqueId)
        saleSnapshots.remove(event.player.uniqueId)
        if (!ledgerStorage.sharedBackend) {
            heldAtQuit[event.player.uniqueId] = ownCounts(event.player, null, includeMenu = false)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: org.bukkit.event.player.PlayerJoinEvent) {
        heldAtQuit.remove(event.player.uniqueId)
    }

    private fun menuPluginName(top: Inventory): String? {
        val holder = InventoryFlowHelper.fastHolder(top) ?: return null
        return pluginOf(holder.javaClass)
    }

    private fun pluginOf(type: Class<*>): String? = try {
        org.bukkit.plugin.java.JavaPlugin.getProvidingPlugin(type).name
    } catch (_: Exception) {
        null
    }

    private val hookedEvents = ConcurrentHashMap.newKeySet<String>()

    fun hookRunningPlugins() {
        val hookedNames = LinkedHashSet<String>()
        for (other in plugin.server.pluginManager.plugins) {
            if (other.isEnabled && hook(other, logEach = false)) hookedNames.add(other.name)
        }
        if (hookedNames.isNotEmpty()) {
            logger.info("[Ledger] Auto-marking deliveries from: ${hookedNames.joinToString(", ")} (plus generic shop/AH menus)")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPluginEnable(event: org.bukkit.event.server.PluginEnableEvent) {
        hook(event.plugin, logEach = true)
    }

    private fun hook(owner: Plugin, logEach: Boolean): Boolean {
        if (!deliveryConfig.isPluginAllowed(owner.name)) return false
        var any = false
        for (known in KNOWN_EVENTS) {
            if (known.plugin != owner.name || known.eventClass in hookedEvents) continue
            val type = try {
                Class.forName(known.eventClass, false, owner.javaClass.classLoader).asSubclass(Event::class.java)
            } catch (e: Throwable) {
                logger.fine("[Ledger] ${owner.name} has no ${known.eventClass}: ${e.message}")
                continue
            }
            val getter = try {
                type.getMethod(known.playerGetter)
            } catch (_: NoSuchMethodException) {
                logger.fine("[Ledger] ${known.eventClass} has no ${known.playerGetter}()")
                continue
            }
            val executor = EventExecutor { _, event ->
                if (!type.isInstance(event)) return@EventExecutor
                val player = try { getter.invoke(event) as? Player } catch (_: Exception) { null } ?: return@EventExecutor
                val handle = Runnable {
                    try {
                        when (known.role) {
                            Role.WATCH -> watch(player, owner.name, onlyChanges = false)
                            Role.SALE_START -> saleStarted(player, owner.name)
                            Role.SALE_END -> saleEnded(player, owner.name)
                            Role.GRAVE -> graveOpened(player, event, owner.name)
                        }
                    } catch (e: Exception) {
                        logger.warning("[Ledger] could not follow a ${owner.name} event for ${player.name}: ${e.message}")
                        com.esmpfun.antidupe.util.ErrorReporter.report("plugin-delivery-event", e)
                    }
                }
                if (!scheduler.isOwnedByCurrentRegion(player)) {
                    scheduler.runForEntity(player, handle)
                } else {
                    handle.run()
                }
            }
            try {
                plugin.server.pluginManager.registerEvent(type, this, EventPriority.MONITOR, executor, plugin, true)
                hookedEvents.add(known.eventClass)
                any = true
            } catch (e: Throwable) {
                logger.fine("[Ledger] could not listen to ${known.eventClass}: ${e.message}")
            }
        }
        if (any && logEach) {
            logger.info("[Ledger] Auto-marking deliveries from ${owner.name}")
        }
        return any
    }

    private fun saleStarted(player: Player, source: String) {
        // Start watching before delivery so non-menu buys (signs, NPCs, API) capture a clean baseline.
        watch(player, source, onlyChanges = true)
        saleSnapshots[player.uniqueId] = SaleSnapshot(
            counts = markedCounts(player, null, includeMenu = true),
            startedAt = System.currentTimeMillis(),
        )
    }

    private fun saleEnded(player: Player, source: String) {
        val snapshot = saleSnapshots.remove(player.uniqueId) ?: return
        val before = snapshot.counts
        val mats = before.keys.mapTo(HashSet()) { it.second }
        val after = markedCounts(player, mats, includeMenu = true)
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = formatAttribution("PLUGIN_SALE", source))
        for ((key, had) in before) {
            val sold = had - (after[key] ?: 0)
            if (sold > 0) append(key.first, LedgerAction.GIVE, key.second, -sold, meta)
        }
        watch(player, source, onlyChanges = true)
    }

    private fun graveOpened(player: Player, event: Event, source: String) {
        val watch = watch(player, source, onlyChanges = false) ?: return
        val grave = event.javaClass.getMethod("getGrave").invoke(event) ?: return
        val owner = (grave.javaClass.getMethod("getPlayer").invoke(grave) as? org.bukkit.OfflinePlayer)?.uniqueId
        if (owner != player.uniqueId) return
        val gui = grave.javaClass.getMethod("getGui").invoke(grave) as? Inventory ?: return
        val sink = HashMap<Pair<UUID, Material>, Int>()
        gui.contents.forEach { ownershipManager.tallyOwners(it, ::isTracked, sink) }
        val inGrave = sink.filterKeys { it.first == owner }.mapKeys { it.key.second }
        if (inGrave.isEmpty()) return
        synchronized(watch.graves) {
            // AxGraves fires two events per opening; counting the grave again would expect its items twice.
            if (watch.graves.any { it.guiRef.get() === gui }) return
            watch.graves.add(GraveTracker(WeakReference(gui), inGrave))
        }
        val held = ownCounts(player, inGrave.keys, includeMenu = false)
        for ((material, amount) in inGrave) {
            watch.ownReturns.compute(material) { _, existing ->
                if (existing == null) OwnReturn(amount, held[material] ?: 0)
                else existing.also { it.expected += amount }
            }
        }
    }

    private enum class Role { WATCH, SALE_START, SALE_END, GRAVE }

    private class KnownEvent(
        val plugin: String,
        val eventClass: String,
        val playerGetter: String,
        val role: Role = Role.WATCH,
    )

    internal companion object {
        const val FIRST_SCAN_TICKS = 1L
        const val SCAN_TICKS = 10L
        const val IDLE_SCAN_TICKS = 40L
        const val SALE_SNAPSHOT_TTL_MS = 30_000L
        const val MAX_HELD_AT_QUIT = 5_000

        internal fun formatAttribution(prefix: String, source: String): String = when {
            source.startsWith("command /") -> "$prefix[command=${source.removePrefix("command ")},trigger=command]"
            source.startsWith("menu of ") -> "$prefix[plugin=${source.removePrefix("menu of ")},trigger=menu]"
            source == "menu" -> "$prefix[trigger=menu]"
            else -> "$prefix[plugin=$source,trigger=event]"
        }

        private val KNOWN_EVENTS = listOf(
            KnownEvent("zAuctionHouse", "fr.maxlego08.zauctionhouse.api.event.events.stats.AuctionItemPurchasedEvent", "getBuyer"),
            KnownEvent("zAuctionHouse", "fr.maxlego08.zauctionhouse.api.event.events.remove.AuctionRemovePurchasedItemEvent", "getPlayer"),
            KnownEvent("zAuctionHouse", "fr.maxlego08.zauctionhouse.api.event.events.remove.AuctionRemoveExpiredItemEvent", "getPlayer"),
            KnownEvent("zAuctionHouse", "fr.maxlego08.zauctionhouse.api.event.events.remove.AuctionRemoveListedItemEvent", "getPlayer"),
            KnownEvent("PhoenixCratesLite", "com.phoenixplugins.phoenixcrates.api.events.items.ItemDeliveryEvent", "getPlayer"),
            KnownEvent("PhoenixCrates", "com.phoenixplugins.phoenixcrates.api.events.items.ItemDeliveryEvent", "getPlayer"),
            KnownEvent("AxGraves", "com.artillexstudios.axgraves.api.events.GraveInteractEvent", "getOpener", Role.GRAVE),
            KnownEvent("AxGraves", "com.artillexstudios.axgraves.api.events.GraveOpenEvent", "getOpener", Role.GRAVE),
            KnownEvent("EconomyShopGUI", "me.gypopo.economyshopgui.api.events.PreTransactionEvent", "getPlayer", Role.SALE_START),
            KnownEvent("EconomyShopGUI", "me.gypopo.economyshopgui.api.events.PostTransactionEvent", "getPlayer", Role.SALE_END),
            KnownEvent("EconomyShopGUI-Premium", "me.gypopo.economyshopgui.api.events.PreTransactionEvent", "getPlayer", Role.SALE_START),
            KnownEvent("EconomyShopGUI-Premium", "me.gypopo.economyshopgui.api.events.PostTransactionEvent", "getPlayer", Role.SALE_END),
            KnownEvent("ShopGUIPlus", "net.brcdev.shopgui.event.ShopPreTransactionEvent", "getPlayer", Role.SALE_START),
            KnownEvent("ShopGUIPlus", "net.brcdev.shopgui.event.ShopPostTransactionEvent", "getPlayer", Role.SALE_END),
            KnownEvent("PlayerAuctions", "com.olziedev.playerauctions.api.events.auction.PlayerAuctionBuyEvent", "getBuyer"),
            KnownEvent("AxAuctions", "com.artillexstudios.axauctions.api.events.AxAuctionsBuyEvent", "getBuyer"),
            KnownEvent("ExcellentCrates", "su.nightexpress.excellentcrates.api.event.CrateObtainRewardEvent", "getPlayer"),
            KnownEvent("CrazyCrates", "com.badbones69.crazycrates.api.events.PlayerPrizeEvent", "getPlayer"),
            KnownEvent("DonutOrders", "me.donut.orders.api.event.OrderCollectEvent", "getPlayer"),
        )
    }
}
