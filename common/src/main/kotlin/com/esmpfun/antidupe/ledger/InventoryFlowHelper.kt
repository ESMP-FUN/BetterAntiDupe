package com.esmpfun.antidupe.ledger

import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Campfire
import org.bukkit.block.Container
import org.bukkit.block.DoubleChest
import org.bukkit.entity.AbstractHorse
import org.bukkit.entity.Boat
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.entity.TNTPrimed
import org.bukkit.entity.minecart.HopperMinecart
import org.bukkit.entity.minecart.StorageMinecart
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
import java.lang.reflect.Method
import java.util.UUID
import java.util.logging.Logger

/**
 * Shared inventory inspection, container classification, and single-pass side snapshotting used
 * by both ledger listeners and [PluginDeliveries].
 */
internal object InventoryFlowHelper {

    data class SideSnapshot(
        val markCounts: Map<Material, MarkCounts>,
        val owners: Map<Pair<UUID, Material>, Int>,
    )

    sealed class StorageTarget(val label: String, val location: Location?, val isEntity: Boolean)
    class BlockContainerTarget(c: Container) : StorageTarget(c.type.name, runCatching { c.location }.getOrNull(), false)
    class DoubleChestTarget(dc: DoubleChest) : StorageTarget("DOUBLE_CHEST", runCatching { dc.location }.getOrNull(), false)
    class EntityContainerTarget(e: Entity) : StorageTarget(e.type.name, e.location, true)
    object EnderChestTarget : StorageTarget("ENDER_CHEST", null, false)

    val MENU_TYPES = setOf(
        InventoryType.CHEST,
        InventoryType.HOPPER,
        InventoryType.DISPENSER,
        InventoryType.DROPPER,
        InventoryType.BARREL,
        InventoryType.SHULKER_BOX,
    )

    private val inventoryGetHolderNoSnapshot: Method? by lazy {
        runCatching { Inventory::class.java.getMethod("getHolder", Boolean::class.javaPrimitiveType) }.getOrNull()
    }

    /** Avoids allocating a CraftBlockState snapshot on Paper; falls back to [Inventory.getHolder] on Spigot. */
    fun fastHolder(inv: Inventory): InventoryHolder? {
        val method = inventoryGetHolderNoSnapshot
        if (method != null) {
            return try {
                method.invoke(inv, false) as? InventoryHolder
            } catch (_: ReflectiveOperationException) {
                inv.holder
            }
        }
        return inv.holder
    }

    fun mightHoldItems(type: Material): Boolean =
        type.name.endsWith("SHULKER_BOX") ||
            type.name.endsWith("BUNDLE") ||
            type == SulfurCubeAccess.bucketMaterial

    fun mightHoldItems(stack: ItemStack): Boolean {
        val type = stack.type
        if (mightHoldItems(type)) return true
        // Non-block items (renamed hopper filter papers, tools, etc.) cannot hold BlockStateMeta.
        if (!type.isBlock || !stack.hasItemMeta()) return false
        val meta = stack.itemMeta ?: return false
        return meta is BlockStateMeta && meta.hasBlockState()
    }

    /**
     * Tracked materials stored inside an item, recursively. Multiplies by container stack amount
     * so stacked containers count every copy.
     */
    fun containedTracked(
        stack: ItemStack,
        isTracked: (Material) -> Boolean,
        logger: Logger? = null,
        depth: Int = 0,
        budget: OwnershipManager.ScanBudget = OwnershipManager.ScanBudget(),
    ): Map<Material, Int> {
        if (depth + 1 >= OwnershipManager.MAX_RECURSION_DEPTH || !mightHoldItems(stack) || !budget.tryConsume()) {
            return emptyMap()
        }
        val meta = if (stack.hasItemMeta()) stack.itemMeta else null
        if (meta == null && stack.type != SulfurCubeAccess.bucketMaterial) return emptyMap()
        val multiplier = stack.amount.coerceAtLeast(1)
        val counts = HashMap<Material, Int>()
        fun addInner(inner: ItemStack?) {
            if (inner == null || inner.type.isAir) return
            if (isTracked(inner.type)) {
                counts.merge(inner.type, OwnershipManager.safeMultiply(inner.amount, multiplier), Int::plus)
            }
            for ((m, c) in containedTracked(inner, isTracked, logger, depth + 1, budget)) {
                counts.merge(m, OwnershipManager.safeMultiply(c, multiplier), Int::plus)
            }
        }
        if (meta is BlockStateMeta && meta.hasBlockState()) {
            when (val state = runCatching { meta.blockState }.getOrNull()) {
                is BlockInventoryHolder ->
                    runCatching { state.inventory.contents }.getOrNull()?.forEach { addInner(it) }
                is Campfire ->
                    for (slot in 0 until state.size) addInner(state.getItem(slot))
                is BrushableBlock ->
                    addInner(runCatching { state.item }.getOrNull())
            }
        }
        if (meta is BundleMeta) meta.items.forEach { addInner(it) }
        SulfurCubeAccess.absorbedItem(stack, logger)?.let { addInner(it) }
        return counts
    }

    /** Single-pass scan over [inv] counting total amounts (including nested) for every material in [materials]. */
    fun countMaterialsInInventory(
        inv: Inventory,
        materials: Set<Material>,
        isTracked: (Material) -> Boolean,
        logger: Logger? = null,
    ): Map<Material, Int> {
        if (materials.isEmpty()) return emptyMap()
        val totals = HashMap<Material, Int>()
        for (stack in inv.contents) {
            if (stack == null || stack.type.isAir) continue
            if (stack.type in materials) totals.merge(stack.type, stack.amount, Int::plus)
            if (mightHoldItems(stack)) {
                for ((m, c) in containedTracked(stack, isTracked, logger)) {
                    if (m in materials) totals.merge(m, c, Int::plus)
                }
            }
        }
        return totals
    }

    fun splitByMark(
        totals: Map<Material, Int>,
        owners: Map<Pair<UUID, Material>, Int>,
        holder: UUID,
    ): Map<Material, MarkCounts> = totals.mapValues { (mat, total) ->
        var own = 0
        var foreign = 0
        for ((key, n) in owners) {
            if (key.second != mat) continue
            if (key.first == holder) own += n else foreign += n
        }
        MarkCounts(own, foreign, maxOf(0, total - own - foreign))
    }

    /**
     * Single-pass snapshot of the player's side (inventory, cursor, optional personal input slots,
     * and nested items) computing both [MarkCounts] and per-owner tallies in one walk so each
     * container item's BlockStateMeta is decoded at most once.
     */
    fun snapshotSide(
        player: Player,
        materials: Set<Material>,
        ownershipManager: OwnershipManager,
        isTracked: (Material) -> Boolean,
        logger: Logger? = null,
        cursor: ItemStack = player.itemOnCursor,
        includePersonalInputs: Boolean = false,
    ): SideSnapshot {
        val totals = HashMap<Material, Int>(materials.size * 2)
        for (m in materials) totals[m] = 0
        val owners = HashMap<Pair<UUID, Material>, Int>()

        fun walk(stack: ItemStack?, depth: Int, multiplier: Int, budget: OwnershipManager.ScanBudget = OwnershipManager.ScanBudget()) {
            if (stack == null || stack.type.isAir || depth >= OwnershipManager.MAX_RECURSION_DEPTH || !budget.tryConsume()) return
            val mat = stack.type
            val hasMeta = stack.hasItemMeta()
            val meta = if (hasMeta) stack.itemMeta else null
            val effectiveAmount = OwnershipManager.safeMultiply(stack.amount, multiplier)
            if (mat in materials) {
                totals.merge(mat, effectiveAmount, Int::plus)
                if (meta != null && isTracked(mat)) {
                    ownershipManager.readMark(stack).trusted?.let { owner ->
                        owners.merge(owner to mat, effectiveAmount, Int::plus)
                    }
                }
            }
            if (depth + 1 >= OwnershipManager.MAX_RECURSION_DEPTH) return
            if (!mightHoldItems(mat) && (meta !is BlockStateMeta || !meta.hasBlockState())) return
            val childMultiplier = OwnershipManager.safeMultiply(multiplier, stack.amount.coerceAtLeast(1))
            if (meta is BlockStateMeta && meta.hasBlockState()) {
                when (val state = runCatching { meta.blockState }.getOrNull()) {
                    is BlockInventoryHolder ->
                        runCatching { state.inventory.contents }.getOrNull()?.forEach { walk(it, depth + 1, childMultiplier, budget) }
                    is Campfire ->
                        for (slot in 0 until state.size) walk(state.getItem(slot), depth + 1, childMultiplier, budget)
                    is BrushableBlock ->
                        walk(runCatching { state.item }.getOrNull(), depth + 1, childMultiplier, budget)
                }
            }
            if (meta is BundleMeta) meta.items.forEach { walk(it, depth + 1, childMultiplier, budget) }
            if (mat == SulfurCubeAccess.bucketMaterial) {
                SulfurCubeAccess.absorbedItem(stack, logger)?.let { walk(it, depth + 1, childMultiplier, budget) }
            }
        }

        player.inventory.contents.forEach { walk(it, 0, 1) }
        walk(cursor, 0, 1)
        if (includePersonalInputs) {
            val top = player.openInventory.topInventory
            for (slot in ownershipManager.personalInputSlots(top)) walk(top.getItem(slot), 0, 1)
        }
        return SideSnapshot(splitByMark(totals, owners, player.uniqueId), owners)
    }

    fun classifyTopInventory(topInv: Inventory): StorageTarget? {
        if (topInv.type == InventoryType.ENDER_CHEST) return EnderChestTarget
        val holder = fastHolder(topInv) ?: return null
        if (holder is Container) return BlockContainerTarget(holder)
        if (holder is DoubleChest) return DoubleChestTarget(holder)
        val asEntity = holder as? Entity ?: return null
        if (asEntity is Player) return null
        val isStorage = asEntity is AbstractHorse || asEntity is Boat ||
            asEntity is StorageMinecart || asEntity is HopperMinecart
        if (!isStorage) return null
        return EntityContainerTarget(asEntity)
    }

    /**
     * A virtual menu created by a plugin rather than a real container block or storage entity.
     * Accepts player-held virtual GUIs (`Bukkit.createInventory(player, ...)`) and virtual
     * barrel/shulker inventories where `location == null`.
     */
    fun isPluginMenu(top: Inventory): Boolean {
        if (top.type !in MENU_TYPES || top.location != null) return false
        val holder = fastHolder(top) ?: return true
        if (holder is Player) return true
        return holder !is Container && holder !is DoubleChest && holder !is Entity && holder !is BlockInventoryHolder
    }

    /** Resolves the responsible player UUID for direct hits, projectiles, and primed TNT. */
    fun resolveSourcePlayer(entity: Entity?): UUID? = when (entity) {
        is Player -> entity.uniqueId
        is Projectile -> (entity.shooter as? Player)?.uniqueId
        is TNTPrimed -> resolveSourcePlayer(entity.source)
        else -> null
    }

    /** Registry-independent check for Curse of Vanishing so headless tests work without a booted server. */
    fun hasVanishingCurse(stack: ItemStack): Boolean {
        if (stack.type.isAir || !stack.hasItemMeta()) return false
        val meta = stack.itemMeta ?: return false
        return runCatching {
            meta.enchants.keys.any { it.key.namespace == "minecraft" && it.key.key == "vanishing_curse" }
        }.getOrDefault(false)
    }
}
