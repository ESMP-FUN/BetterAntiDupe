package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.KeyedThrottle
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Campfire
import org.bukkit.entity.Player
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Tags items with the current owner's UUID and nothing else. A per-item UUID would stop
 * same-owner stacks merging, so ownership history lives in the ledger rather than in NBT.
 *
 * With a [signer], every mark carries a signature beside it, and a mark whose signature does not
 * verify is not trusted: it reads as no owner at all, so a faked mark changes no one's record.
 */
class OwnershipManager(
    private val plugin: Plugin,
    primaryKey: NamespacedKey? = null,
    legacyKeys: List<NamespacedKey> = emptyList(),
    @Volatile private var signer: MarkSigner? = null,
    private val acceptUnsigned: Boolean = true,
) {

    internal class ScanBudget(val limit: Int = MAX_CONTAINER_STACKS) {
        var visited: Int = 0
            private set
        var truncated: Boolean = false
            private set

        fun tryConsume(): Boolean {
            if (visited >= limit) {
                truncated = true
                return false
            }
            visited++
            return true
        }
    }

    data class PlayerDeepSnapshot(
        val ownedCounts: Map<Material, Int>,
        val foreignItems: List<ForeignItem>,
        val forged: List<ForgedMark>
    )

    companion object {
        internal const val MAX_RECURSION_DEPTH = 24
        /**
         * Per top-level item, never shared between slots, or junk in the first slots hides the rest.
         * The fullest box survival allows, 27 bundles of 64 single items, holds 1,756.
         */
        internal const val MAX_CONTAINER_STACKS = 4_096
        internal const val MAX_UNKNOWN_KEY_IDS = 64

        /** Plain-English readiness hints derived from runtime mark diagnostics. */
        fun evaluateReadinessGuidance(diag: MarkDiagnostics): List<String> = buildList {
            val noLegacySeen = diag.unsignedAccepted == 0L && diag.v1Verified == 0L && diag.legacyPdcRead == 0L
            if (noLegacySeen && (diag.trustsUnsigned || diag.acceptsV1)) {
                add("No unsigned, v1, or legacy-key marks seen since startup; safe to tighten unsigned_marks and accept_v1_marks to IGNORE.")
            } else {
                if (diag.unsignedAccepted > 0L && diag.trustsUnsigned) {
                    add("Still seeing unsigned marks (${diag.unsignedAccepted} accepted); wait until they settle before setting unsigned_marks to IGNORE.")
                }
                if (diag.v1Verified > 0L && diag.acceptsV1) {
                    add("Still upgrading v1 marks (${diag.v1Verified} verified); keep accept_v1_marks enabled until counts reach zero.")
                }
                if (diag.legacyPdcRead > 0L) {
                    add("Still reading old PDC key names (${diag.legacyPdcRead} seen); keep legacy_keys configured until migration finishes.")
                }
            }
            when {
                diag.unknownKeyIds.size == 1 -> {
                    val (id, count) = diag.unknownKeyIds.entries.first()
                    add("Seen $count item(s) with unknown key '$id'; copy mark-signing.key from the server using key '$id' if you run multiple servers.")
                }
                diag.unknownKeyIds.size > 1 -> {
                    add("Seen ${diag.unknownKeyIds.size} distinct unknown key IDs (${diag.otherKeySeen} total); investigate possible forgery probing or unsynced servers.")
                }
            }
            if (diag.retiredKeySeen > 0L) {
                add("Seen ${diag.retiredKeySeen} item(s) carrying an intentionally retired key.")
            }
        }

        internal fun safeMultiply(a: Int, b: Int): Int {
            if (a <= 0 || b <= 0) return 0
            val product = a.toLong() * b.toLong()
            return if (product > Int.MAX_VALUE) Int.MAX_VALUE else product.toInt()
        }

        /** Input slots of menus that hand their items back on close; result slots are only a preview. */
        private val PERSONAL_INPUT_SLOTS by lazy { mapOf(
            org.bukkit.event.inventory.InventoryType.CRAFTING to 1..4,
            org.bukkit.event.inventory.InventoryType.WORKBENCH to 1..9,
            org.bukkit.event.inventory.InventoryType.ANVIL to 0..1,
            org.bukkit.event.inventory.InventoryType.SMITHING to 0..2,
            org.bukkit.event.inventory.InventoryType.GRINDSTONE to 0..1,
            org.bukkit.event.inventory.InventoryType.STONECUTTER to 0..0,
            org.bukkit.event.inventory.InventoryType.LOOM to 0..2,
            org.bukkit.event.inventory.InventoryType.CARTOGRAPHY to 0..1,
            org.bukkit.event.inventory.InventoryType.ENCHANTING to 0..1,
            org.bukkit.event.inventory.InventoryType.MERCHANT to 0..1,
            org.bukkit.event.inventory.InventoryType.BEACON to 0..0,
        ) }
        private val NO_MARK = Mark(MarkState.NONE, null, null)

        private val transmuteFamilies = ConcurrentHashMap<Material, List<Material>>()
        // Only gear: a diamond block is not upgraded into a netherite block.
        private val SMITHED_GEAR = setOf(
            "SWORD", "PICKAXE", "AXE", "SHOVEL", "HOE", "SPEAR",
            "HELMET", "CHESTPLATE", "LEGGINGS", "BOOTS",
            "HORSE_ARMOR", "NAUTILUS_ARMOR"
        )

        internal fun transmuteSourceNames(materialName: String): List<String> = when {
            materialName == "ENCHANTED_BOOK" -> listOf("BOOK")
            materialName.startsWith("NETHERITE_") && materialName.removePrefix("NETHERITE_") in SMITHED_GEAR ->
                listOf("DIAMOND_" + materialName.removePrefix("NETHERITE_"))
            else -> emptyList()
        }

        internal fun transmuteSources(material: Material): List<Material> = transmuteFamilies.computeIfAbsent(material) { m ->
            fun family(suffix: String) = Material.values().filter {
                it != m && it.name.endsWith(suffix) && !it.name.startsWith("LEGACY_")
            }
            when {
                m.name.endsWith("SHULKER_BOX") -> family("SHULKER_BOX")
                m.name.endsWith("BUNDLE") -> family("BUNDLE")
                else -> transmuteSourceNames(m.name).mapNotNull { Material.getMaterial(it) }
            }
        }
    }

    data class MarkDiagnostics(
        val resigned: Long,
        val forgedReported: Long,
        val unsignedAccepted: Long,
        val unsignedRejected: Long,
        val v1Verified: Long,
        val transmutedVerified: Long,
        val legacyPdcRead: Long,
        val otherKeySeen: Long,
        val retiredKeySeen: Long,
        val unknownKeyIds: Map<String, Long>,
        val trustsUnsigned: Boolean,
        val acceptsV1: Boolean
    )

    enum class MarkState { NONE, SIGNED, UNSIGNED, FORGED, OTHER_KEY, RETIRED_KEY }

    data class MarkInspection(
        val state: MarkState,
        val claimed: UUID?,
        val trusted: UUID?,
        val outdated: Boolean,
        val keyId: String?,
        val isLegacyPdc: Boolean
    )

    /** [claimed] is whoever the mark names; [trusted] is that owner only when the mark is believed. */
    class Mark(val state: MarkState, val claimed: UUID?, val trusted: UUID?, val outdated: Boolean = false) {
        /** Names an owner that is not believed. Such marks are never overwritten, so nothing may be credited for them. */
        val untrusted: Boolean get() = claimed != null && trusted == null
    }

    private val ownerKey = primaryKey ?: NamespacedKey("antidupepro", "adp_owner")

    /** Older keys still recognized on read; rewritten to [ownerKey] on the next write. */
    private val legacyOwnerKeys = legacyKeys.filter { it != ownerKey }

    private val ownerSigKey = OwnershipKeys.signatureKeyFor(ownerKey)
    private val legacySigKeys = legacyOwnerKeys.map { OwnershipKeys.signatureKeyFor(it) }
    private val allOwnedKeys = listOf(ownerKey, ownerSigKey) + legacyOwnerKeys + legacySigKeys
    private val truncationThrottle = KeyedThrottle(60_000L)

    private fun noteTruncation(budget: ScanBudget, where: String) {
        if (!budget.truncated) return
        if (!truncationThrottle.allow(where)) return
        runCatching { plugin.logger }.getOrNull()?.warning(
            "[Marks] Stopped scanning a deeply packed container during $where after reaching the safety limit of ${budget.limit} items."
        )
    }

    val signing: Boolean get() = signer != null
    val signingKeyId: String? get() = signer?.currentKeyId
    val previousSigningKeys: Int get() = signer?.previousKeyCount ?: 0
    val previousSigningKeyIds: List<String> get() = signer?.previousKeyIds ?: emptyList()
    val retiredSigningKeyIds: Set<String> get() = signer?.retiredIds ?: emptySet()
    val trustsUnsigned: Boolean get() = signer == null || acceptUnsigned
    val acceptsV1: Boolean get() = signer?.acceptV1 ?: false

    fun updateSigner(next: MarkSigner) {
        signer = next
    }

    /** A faked mark is about to be replaced: (the player it now goes to, who the mark claimed, the item). */
    @Volatile var onForgedMark: ((UUID, UUID, ItemStack) -> Unit)? = null

    /** A mark signed with a key this server does not have; usually a missing copy of the key file. */
    @Volatile var onOtherKey: (() -> Unit)? = null

    /** Detailed callback for unknown keys: (keyId, material). */
    @Volatile var onOtherKeyDetail: ((String, Material) -> Unit)? = null

    val resigned = java.util.concurrent.atomic.AtomicLong()
    /** Stacks with a fake mark that staff were told about. */
    val forgedReported = java.util.concurrent.atomic.AtomicLong()
    val unsignedAccepted = java.util.concurrent.atomic.AtomicLong()
    val unsignedRejected = java.util.concurrent.atomic.AtomicLong()
    val v1Verified = java.util.concurrent.atomic.AtomicLong()
    val transmutedVerified = java.util.concurrent.atomic.AtomicLong()
    val legacyPdcRead = java.util.concurrent.atomic.AtomicLong()
    val otherKeySeen = java.util.concurrent.atomic.AtomicLong()
    val retiredKeySeen = java.util.concurrent.atomic.AtomicLong()
    private val unknownKeyIds = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

    fun diagnostics(): MarkDiagnostics = MarkDiagnostics(
        resigned = resigned.get(),
        forgedReported = forgedReported.get(),
        unsignedAccepted = unsignedAccepted.get(),
        unsignedRejected = unsignedRejected.get(),
        v1Verified = v1Verified.get(),
        transmutedVerified = transmutedVerified.get(),
        legacyPdcRead = legacyPdcRead.get(),
        otherKeySeen = otherKeySeen.get(),
        retiredKeySeen = retiredKeySeen.get(),
        unknownKeyIds = unknownKeyIds.mapValues { it.value.get() },
        trustsUnsigned = trustsUnsigned,
        acceptsV1 = acceptsV1
    )

    private fun recordUnknownKey(keyId: String) {
        val normalized = keyId.lowercase()
        unknownKeyIds[normalized]?.let {
            it.incrementAndGet()
            return
        }
        if (unknownKeyIds.size < MAX_UNKNOWN_KEY_IDS) {
            unknownKeyIds.computeIfAbsent(normalized) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()
        }
    }

    fun readMark(item: ItemStack): Mark {
        if (item.type.isAir || !item.hasItemMeta()) return NO_MARK
        val meta = item.itemMeta ?: return NO_MARK
        return readMark(meta.persistentDataContainer, item.type)
    }

    /** Detailed inspection of an item's owner mark for staff diagnostics (`/adp inspect`). */
    fun inspectMark(item: ItemStack): MarkInspection {
        if (item.type.isAir || !item.hasItemMeta()) {
            return MarkInspection(MarkState.NONE, null, null, false, null, false)
        }
        val meta = item.itemMeta ?: return MarkInspection(MarkState.NONE, null, null, false, null, false)
        val pdc = meta.persistentDataContainer
        var raw = pdc.get(ownerKey, PersistentDataType.STRING)
        var sigKey = ownerSigKey
        var isLegacy = false
        if (raw == null) {
            for ((i, key) in legacyOwnerKeys.withIndex()) {
                raw = pdc.get(key, PersistentDataType.STRING) ?: continue
                sigKey = legacySigKeys[i]
                isLegacy = true
                break
            }
        }
        if (raw == null) return MarkInspection(MarkState.NONE, null, null, false, null, false)
        val sig = pdc.get(sigKey, PersistentDataType.STRING)
        val keyId = sig?.let { signer?.extractKeyId(it) }
        val mark = readMark(pdc, item.type)
        return MarkInspection(mark.state, mark.claimed, mark.trusted, mark.outdated, keyId, isLegacy)
    }

    private fun readMark(pdc: PersistentDataContainer, material: Material): Mark {
        var raw = pdc.get(ownerKey, PersistentDataType.STRING)
        var sigKey = ownerSigKey
        if (raw == null) {
            for ((i, key) in legacyOwnerKeys.withIndex()) {
                raw = pdc.get(key, PersistentDataType.STRING) ?: continue
                sigKey = legacySigKeys[i]
                legacyPdcRead.incrementAndGet()
                break
            }
        }
        if (raw == null) return NO_MARK
        val owner = try { UUID.fromString(raw) } catch (e: IllegalArgumentException) { return NO_MARK }
        val activeSigner = signer ?: return Mark(MarkState.SIGNED, owner, owner)
        val signature = pdc.get(sigKey, PersistentDataType.STRING)
        if (signature == null) {
            if (acceptUnsigned) {
                unsignedAccepted.incrementAndGet()
                return Mark(MarkState.UNSIGNED, owner, owner)
            }
            unsignedRejected.incrementAndGet()
            return Mark(MarkState.UNSIGNED, owner, null)
        }
        return when (activeSigner.verify(owner, material, signature)) {
            MarkSigner.Verdict.VALID -> {
                if (activeSigner.isV1Signature(signature)) v1Verified.incrementAndGet()
                Mark(MarkState.SIGNED, owner, owner, activeSigner.isOutdatedMaterialBound(signature))
            }
            MarkSigner.Verdict.FORGED -> {
                val tx = transmuted(activeSigner, owner, material, signature)
                if (tx != null) {
                    transmutedVerified.incrementAndGet()
                    tx
                } else {
                    Mark(MarkState.FORGED, owner, null)
                }
            }
            MarkSigner.Verdict.OTHER_KEY -> {
                otherKeySeen.incrementAndGet()
                val keyId = activeSigner.extractKeyId(signature) ?: "unknown"
                recordUnknownKey(keyId)
                onOtherKeyDetail?.invoke(keyId, material)
                onOtherKey?.invoke()
                Mark(MarkState.OTHER_KEY, owner, null)
            }
            MarkSigner.Verdict.RETIRED_KEY -> {
                retiredKeySeen.incrementAndGet()
                Mark(MarkState.RETIRED_KEY, owner, null)
            }
        }
    }

    // Dyeing or washing a shulker box or bundle, and the netherite upgrade, change the item's type
    // but keep its data, signature included. Such a mark is real and gets signed again.
    private fun transmuted(signer: MarkSigner, owner: UUID, material: Material, signature: String): Mark? {
        if (!signer.hasMatchingKeyId(signature)) return null
        for (from in transmuteSources(material)) {
            if (signer.verify(owner, from, signature) == MarkSigner.Verdict.VALID) {
                return Mark(MarkState.SIGNED, owner, owner, outdated = true)
            }
        }
        return null
    }

    fun getOwner(item: ItemStack): UUID? = readMark(item).trusted

    /** True when [item] carries no mark or a trusted mark belonging to someone other than [owner]. */
    fun isClaimable(item: ItemStack, owner: UUID): Boolean {
        val mark = readMark(item)
        return mark.state == MarkState.NONE || (mark.trusted != null && mark.trusted != owner)
    }

    /** Reports a forged mark without mutating or overwriting the item. */
    internal fun reportForged(actor: UUID, mark: Mark, item: ItemStack) {
        if (signer != null && mark.state == MarkState.FORGED && mark.claimed != null) {
            onForgedMark?.invoke(actor, mark.claimed, item.clone())
        }
    }

    /** Only a signed input and its verified, inherited mark qualify for this transition. */
    internal fun recoloredBox(matrix: Array<out ItemStack?>, result: ItemStack): ItemStack? {
        if (signer == null) return null
        val inputs = matrix.filterNotNull().filter { it.type != Material.AIR }
        val source = ShulkerRecolor.source(inputs.map { it.type }, result.type) ?: return null
        val input = inputs.single { it.type == source }
        val original = readMark(input)
        if (original.state != MarkState.SIGNED) return null
        val meta = result.itemMeta ?: return null
        val inherited = readMark(meta.persistentDataContainer, source)
        val owner = original.trusted ?: return null
        if (inherited.state != MarkState.SIGNED || inherited.trusted != owner) return null
        writeMark(meta.persistentDataContainer, owner, result.type)
        return result.clone().apply { itemMeta = meta }
    }

    fun setOwner(item: ItemStack, owner: UUID) {
        val meta = item.itemMeta ?: return
        val pdc = meta.persistentDataContainer
        if (signer != null) {
            val previous = readMark(pdc, item.type)
            if (previous.state == MarkState.FORGED && previous.claimed != null) {
                onForgedMark?.invoke(owner, previous.claimed, item.clone())
            }
        }
        writeMark(pdc, owner, item.type)
        item.itemMeta = meta
    }

    /**
     * Marks [item] and every nested stack inside containers, bundles, and sulfur cube buckets
     * as owned by [owner], bounded by [MAX_RECURSION_DEPTH] and [MAX_CONTAINER_STACKS].
     */
    fun setOwnerDeep(item: ItemStack, owner: UUID) {
        val budget = ScanBudget(MAX_CONTAINER_STACKS)
        setOwnerDeepRecursive(item, owner, depth = 0, budget = budget)
        noteTruncation(budget, "setOwnerDeep")
    }

    private fun setOwnerDeepRecursive(stack: ItemStack, owner: UUID, depth: Int, budget: ScanBudget): Boolean {
        if (stack.type.isAir || depth >= MAX_RECURSION_DEPTH || !budget.tryConsume()) return false
        val meta = stack.itemMeta ?: return false
        val pdc = meta.persistentDataContainer
        if (signer != null) {
            val previous = readMark(pdc, stack.type)
            if (previous.state == MarkState.FORGED && previous.claimed != null) {
                onForgedMark?.invoke(owner, previous.claimed, stack.clone())
            }
        }
        writeMark(pdc, owner, stack.type)
        return mutateHolderWithChildren(
            holder = stack,
            meta = meta,
            metaAlreadyChanged = true,
            childDepth = depth + 1,
            budget = budget,
            onChild = { inner, childDepth -> setOwnerDeepRecursive(inner, owner, childDepth, budget) }
        )
    }

    /**
     * Marks only tracked items on [item] (and nested stacks inside containers, bundles, and
     * sulfur cube buckets) as owned by [owner]. When [skipForged] is true, stacks carrying a
     * forged mark are reported and left untouched rather than overwritten. Returns the total
     * tracked counts marked (multiplied by container stack amounts). [holder] is who a forged
     * mark is reported against: whoever had the item, not who receives it.
     */
    fun markTrackedDeep(
        item: ItemStack,
        owner: UUID,
        tracked: Set<Material>,
        skipForged: Boolean = true,
        holder: UUID = owner
    ): Map<Material, Int> {
        val counts = LinkedHashMap<Material, Int>()
        val budget = ScanBudget(MAX_CONTAINER_STACKS)
        markTrackedDeepRecursive(item, owner, holder, tracked, skipForged, depth = 0, multiplier = 1, budget = budget, counts = counts)
        noteTruncation(budget, "markTrackedDeep")
        return counts
    }

    private fun markTrackedDeepRecursive(
        stack: ItemStack,
        owner: UUID,
        holder: UUID,
        tracked: Set<Material>,
        skipForged: Boolean,
        depth: Int,
        multiplier: Int,
        budget: ScanBudget,
        counts: MutableMap<Material, Int>
    ): Boolean {
        if (stack.type.isAir || depth >= MAX_RECURSION_DEPTH || !budget.tryConsume()) return false
        val effectiveMultiplier = safeMultiply(multiplier, stack.amount)
        if (effectiveMultiplier <= 0) return false
        val meta = stack.itemMeta ?: return false
        val pdc = meta.persistentDataContainer
        var metaChanged = false
        if (stack.type in tracked) {
            val previous = if (signer != null) readMark(pdc, stack.type) else NO_MARK
            if (previous.state == MarkState.FORGED && previous.claimed != null) {
                onForgedMark?.invoke(holder, previous.claimed, stack.clone())
                if (skipForged) {
                    return mutateHolderWithChildren(
                        holder = stack,
                        meta = meta,
                        metaAlreadyChanged = false,
                        childDepth = depth + 1,
                        budget = budget,
                        onChild = { inner, childDepth ->
                            markTrackedDeepRecursive(inner, owner, holder, tracked, skipForged, childDepth, effectiveMultiplier, budget, counts)
                        }
                    )
                }
            }
            writeMark(pdc, owner, stack.type)
            metaChanged = true
            counts[stack.type] = (counts[stack.type] ?: 0) + effectiveMultiplier
        }
        return mutateHolderWithChildren(
            holder = stack,
            meta = meta,
            metaAlreadyChanged = metaChanged,
            childDepth = depth + 1,
            budget = budget,
            onChild = { inner, childDepth ->
                markTrackedDeepRecursive(inner, owner, holder, tracked, skipForged, childDepth, effectiveMultiplier, budget, counts)
            }
        )
    }

    /** Counts every tracked material carried in [item] including nested container/bundle/sulfur cube contents. */
    fun collectTrackedCountsDeep(item: ItemStack, tracked: Set<Material>): Map<Material, Int> {
        val counts = LinkedHashMap<Material, Int>()
        val budget = ScanBudget(MAX_CONTAINER_STACKS)
        walkStackReadOnly(item, depth = 0, budget = budget) { stack, _, multiplier ->
            if (stack.type in tracked) {
                val qty = safeMultiply(stack.amount, multiplier)
                if (qty > 0) {
                    counts[stack.type] = (counts[stack.type] ?: 0) + qty
                }
            }
        }
        noteTruncation(budget, "collectTrackedCountsDeep")
        return counts
    }

    /** Counts [item] and everything inside it that is in [tracked] and marked as [owner]'s. */
    fun collectOwnedCountsDeep(item: ItemStack, owner: UUID, tracked: Set<Material>): Map<Material, Int> {
        val counts = HashMap<Pair<UUID, Material>, Int>()
        tallyOwners(item, { it in tracked }, counts)
        return counts.filterKeys { it.first == owner }.mapKeys { it.key.second }
    }

    private fun writeMark(pdc: PersistentDataContainer, owner: UUID, material: Material) {
        pdc.set(ownerKey, PersistentDataType.STRING, owner.toString())
        val signer = signer
        if (signer != null) pdc.set(ownerSigKey, PersistentDataType.STRING, signer.sign(owner, material))
        else pdc.remove(ownerSigKey)
        for (legacy in legacyOwnerKeys) pdc.remove(legacy)
        for (legacy in legacySigKeys) pdc.remove(legacy)
    }

    fun clearOwner(item: ItemStack) {
        if (item.type.isAir || !item.hasItemMeta()) return
        val meta = item.itemMeta ?: return
        val pdc = meta.persistentDataContainer
        if (clearOwnerFromPdc(pdc)) item.itemMeta = meta
    }

    private fun clearOwnerFromPdc(pdc: PersistentDataContainer): Boolean {
        var removed = false
        for (key in allOwnedKeys) {
            if (pdc.has(key, PersistentDataType.STRING)) {
                pdc.remove(key)
                removed = true
            }
        }
        return removed
    }

    private fun metaOf(stack: ItemStack): ItemMeta? =
        if (stack.hasItemMeta()) stack.itemMeta else null

    /** Iterates every item stored inside a BlockStateMeta (containers, pots, shelves, campfires, brushable blocks). */
    private fun forEachBlockStateItem(meta: BlockStateMeta, visitor: (ItemStack) -> Unit) {
        if (!meta.hasBlockState()) return
        val state = runCatching { meta.blockState }.getOrNull() ?: return
        when (state) {
            is BlockInventoryHolder -> {
                val contents = runCatching { state.inventory.contents }.getOrNull() ?: return
                for (inner in contents) if (inner != null && !inner.type.isAir) visitor(inner)
            }
            is Campfire -> {
                for (slot in 0 until state.size) {
                    val inner = state.getItem(slot) ?: continue
                    if (!inner.type.isAir) visitor(inner)
                }
            }
            is BrushableBlock -> {
                // Spigot allows getItem() to return null, while Paper marks it non-null.
                val inner = runCatching { state.item }.getOrNull()
                if (inner != null && !inner.type.isAir) visitor(inner)
            }
        }
    }

    /** Mutates items inside a BlockStateMeta, writing the block state back only when [transform] reports a change. */
    private fun mutateBlockStateItems(meta: BlockStateMeta, transform: (ItemStack) -> Boolean): Boolean {
        if (!meta.hasBlockState()) return false
        val state = runCatching { meta.blockState }.getOrNull() ?: return false
        var stateChanged = false
        when (state) {
            is BlockInventoryHolder -> {
                val inv = runCatching { state.inventory }.getOrNull() ?: return false
                for (slot in 0 until inv.size) {
                    val inner = inv.getItem(slot) ?: continue
                    if (inner.type.isAir) continue
                    if (transform(inner)) {
                        inv.setItem(slot, if (inner.amount > 0) inner else null)
                        stateChanged = true
                    }
                }
            }
            is Campfire -> {
                for (slot in 0 until state.size) {
                    val inner = state.getItem(slot) ?: continue
                    if (inner.type.isAir) continue
                    if (transform(inner)) {
                        state.setItem(slot, if (inner.amount > 0) inner else null)
                        stateChanged = true
                    }
                }
            }
            is BrushableBlock -> {
                // Spigot allows getItem() to return null, while Paper marks it non-null.
                val inner = runCatching { state.item }.getOrNull() ?: return false
                if (!inner.type.isAir && transform(inner)) {
                    state.setItem(if (inner.amount > 0) inner else null)
                    stateChanged = true
                }
            }
        }
        if (stateChanged) meta.blockState = state
        return stateChanged
    }

    /**
     * Unified read-only walker over [stack] and all nested containers up to [MAX_RECURSION_DEPTH]
     * (root is depth 0, children are depths 1..9). Fetches ItemMeta at most once per stack and
     * skips meta lookup on plain items while still inspecting sulfur cube buckets.
     */
    private fun walkStackReadOnly(
        stack: ItemStack?,
        depth: Int,
        budget: ScanBudget,
        multiplier: Int = 1,
        shouldStop: () -> Boolean = { false },
        visitor: (stack: ItemStack, meta: ItemMeta?, multiplier: Int) -> Unit
    ) {
        if (stack == null || stack.type.isAir || depth >= MAX_RECURSION_DEPTH || shouldStop() || !budget.tryConsume()) return
        val meta = metaOf(stack)
        visitor(stack, meta, multiplier)
        if (depth + 1 >= MAX_RECURSION_DEPTH || shouldStop()) return
        if (meta == null && stack.type != SulfurCubeAccess.bucketMaterial) return
        walkChildrenReadOnly(stack, meta, depth + 1, budget, safeMultiply(multiplier, stack.amount.coerceAtLeast(1)), shouldStop, visitor)
    }

    private fun walkChildrenReadOnly(
        holder: ItemStack,
        meta: ItemMeta?,
        childDepth: Int,
        budget: ScanBudget,
        childMultiplier: Int,
        shouldStop: () -> Boolean,
        visitor: (stack: ItemStack, meta: ItemMeta?, multiplier: Int) -> Unit
    ) {
        if (childDepth >= MAX_RECURSION_DEPTH || shouldStop()) return
        if (meta is BlockStateMeta) {
            forEachBlockStateItem(meta) { inner ->
                walkStackReadOnly(inner, childDepth, budget, childMultiplier, shouldStop, visitor)
            }
        }
        if (!shouldStop() && meta is BundleMeta) {
            val items = meta.items
            for (inner in items) {
                if (shouldStop()) break
                walkStackReadOnly(inner, childDepth, budget, childMultiplier, shouldStop, visitor)
            }
        }
        if (!shouldStop() && holder.type == SulfurCubeAccess.bucketMaterial) {
            SulfurCubeAccess.absorbedItem(holder)?.let { inner ->
                walkStackReadOnly(inner, childDepth, budget, childMultiplier, shouldStop, visitor)
            }
        }
    }

    /**
     * Mutates nested items inside [meta] (and sulfur cube bucket contents after writing [meta] back
     * so the DataComponent is not reverted). Lazy-copies BundleMeta items only when a child changes.
     * Returns true when [meta] was mutated (caller still writes `holder.itemMeta = meta` before sulfur).
     * This helper writes `holder.itemMeta = meta` itself when [metaChanged] or children changed so
     * callers receive whether [holder] changed as a whole.
     */
    private fun mutateHolderWithChildren(
        holder: ItemStack,
        meta: ItemMeta?,
        metaAlreadyChanged: Boolean,
        childDepth: Int,
        budget: ScanBudget,
        removeEmptyFromBundle: Boolean = false,
        stop: () -> Boolean = { false },
        onChild: (inner: ItemStack, childDepth: Int) -> Boolean,
        onSulfurChild: ((inner: ItemStack, childDepth: Int) -> Boolean)? = null
    ): Boolean {
        var metaChanged = metaAlreadyChanged
        if (childDepth < MAX_RECURSION_DEPTH && !stop()) {
            if (meta is BlockStateMeta && mutateBlockStateItems(meta) { inner ->
                    if (stop()) false else onChild(inner, childDepth)
                }) {
                metaChanged = true
            }
            if (meta is BundleMeta && !stop()) {
                val original = meta.items
                if (original.isNotEmpty()) {
                    var copy: MutableList<ItemStack>? = null
                    for (i in original.indices) {
                        if (stop()) break
                        val candidate = original[i].clone()
                        if (onChild(candidate, childDepth)) {
                            val list = copy ?: original.map { it.clone() }.toMutableList().also { copy = it }
                            list[i] = candidate
                        }
                    }
                    if (copy != null) {
                        val updated = if (removeEmptyFromBundle) copy.filter { it.amount > 0 } else copy
                        meta.setItems(updated)
                        metaChanged = true
                    }
                }
            }
        }
        if (metaChanged && meta != null) holder.itemMeta = meta
        var changed = metaChanged
        if (childDepth < MAX_RECURSION_DEPTH && !stop() && holder.type == SulfurCubeAccess.bucketMaterial) {
            SulfurCubeAccess.absorbedItem(holder)?.let { inner ->
                val handler = onSulfurChild ?: onChild
                if (handler(inner, childDepth) && SulfurCubeAccess.setAbsorbedItem(holder, inner)) {
                    changed = true
                }
            }
        }
        return changed
    }

    private inline fun <T> withSlotBudget(where: String, scan: (ScanBudget) -> T): T {
        val budget = ScanBudget()
        return scan(budget).also { noteTruncation(budget, where) }
    }

    /** Visits every stack in inventory (slot index), cursor (-1), and open personal input slots (-1). */
    private fun forEachPlayerSlot(player: Player, where: String, visitor: (slot: Int, stack: ItemStack, budget: ScanBudget) -> Unit) {
        fun visit(slot: Int, item: ItemStack) = withSlotBudget(where) { visitor(slot, item, it) }
        val contents = player.inventory.contents
        for (slot in contents.indices) {
            val item = contents[slot] ?: continue
            if (!item.type.isAir) visit(slot, item)
        }
        val cursor = player.itemOnCursor
        if (!cursor.type.isAir) visit(-1, cursor)
        val top = player.openInventory.topInventory
        for (slot in personalInputSlots(top)) {
            val item = top.getItem(slot) ?: continue
            if (!item.type.isAir) visit(-1, item)
        }
    }

    /** Mutates inventory, cursor, and personal input slots, writing back only modified slots. */
    private fun mutatePlayerSlots(player: Player, where: String, mutator: (slot: Int, stack: ItemStack, budget: ScanBudget) -> Boolean) {
        fun mutate(slot: Int, item: ItemStack) = withSlotBudget(where) { mutator(slot, item, it) }
        val inventory = player.inventory
        for (slot in 0 until inventory.size) {
            val item = inventory.getItem(slot) ?: continue
            if (item.type.isAir) continue
            if (mutate(slot, item)) inventory.setItem(slot, item)
        }
        val cursor = player.itemOnCursor
        if (!cursor.type.isAir && mutate(-1, cursor)) {
            player.setItemOnCursor(cursor)
        }
        val top = player.openInventory.topInventory
        for (slot in personalInputSlots(top)) {
            val item = top.getItem(slot) ?: continue
            if (item.type.isAir) continue
            if (mutate(-1, item)) top.setItem(slot, item)
        }
    }

    /**
     * Gives [player] the mark on every unmarked item of a [tracked] material they carry (inventory,
     * cursor, and open personal crafting/station inputs), inside shulker boxes and bundles too, then
     * signs their own old marks, so stacks that differ only in marking merge again. Items marked to
     * someone else are left alone. Returns how many items were marked, by material, so the caller
     * can credit them. Player's thread only.
     */
    fun claimUnmarked(player: Player, tracked: (Material) -> Boolean): Map<Material, Int> {
        val owner = player.uniqueId
        val claimed = HashMap<Material, Int>()
        mutatePlayerSlots(player, "claimUnmarked") { _, item, budget ->
            claimStack(item, owner, tracked, claimed, 0, budget, 1)
        }
        signOwnMarks(player)
        return claimed
    }

    private fun claimStack(
        stack: ItemStack, owner: UUID, tracked: (Material) -> Boolean,
        sink: MutableMap<Material, Int>, depth: Int, budget: ScanBudget, multiplier: Int
    ): Boolean {
        if (depth >= MAX_RECURSION_DEPTH || stack.type.isAir || !budget.tryConsume()) return false
        var meta = metaOf(stack)
        var metaChanged = false
        if (tracked(stack.type)) {
            val state = if (meta != null) readMark(meta.persistentDataContainer, stack.type).state else MarkState.NONE
            if (state == MarkState.NONE) {
                if (meta == null) meta = stack.itemMeta
                if (meta != null) {
                    writeMark(meta.persistentDataContainer, owner, stack.type)
                    sink.merge(stack.type, safeMultiply(stack.amount, multiplier), Int::plus)
                    metaChanged = true
                }
            }
        }
        val childMultiplier = safeMultiply(multiplier, stack.amount.coerceAtLeast(1))
        return mutateHolderWithChildren(
            holder = stack,
            meta = meta,
            metaAlreadyChanged = metaChanged,
            childDepth = depth + 1,
            budget = budget,
            onChild = { inner, childDepth ->
                claimStack(inner, owner, tracked, sink, childDepth, budget, childMultiplier)
            }
        )
    }

    /**
     * Signs the trusted but unsigned or outdated marks of [owner]'s own items in their inventory,
     * nested ones included, so older marks catch up without anyone moving them. Only the holder's
     * own marks: signing someone else's unsigned mark would vouch for a mark nobody checked.
     * Must run on the player's thread.
     */
    fun signOwnMarks(player: Player): Int {
        var count = 0
        val owner = player.uniqueId
        mutatePlayerSlots(player, "signOwnMarks") { _, item, budget ->
            val signed = signOwnMarks(item, owner, 0, budget)
            count += signed
            signed > 0
        }
        if (count > 0) resigned.addAndGet(count.toLong())
        return count
    }

    private fun signOwnMarks(holder: ItemStack, owner: UUID, depth: Int, budget: ScanBudget): Int {
        if (depth >= MAX_RECURSION_DEPTH || holder.type.isAir || !budget.tryConsume()) return 0
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return 0
        var count = 0
        var metaChanged = false
        if (meta != null) {
            val mark = readMark(meta.persistentDataContainer, holder.type)
            if (mark.trusted == owner && signer != null && (mark.state == MarkState.UNSIGNED || mark.outdated)) {
                writeMark(meta.persistentDataContainer, owner, holder.type)
                count++
                metaChanged = true
            }
        }
        mutateHolderWithChildren(
            holder = holder,
            meta = meta,
            metaAlreadyChanged = metaChanged,
            childDepth = depth + 1,
            budget = budget,
            onChild = { inner, childDepth ->
                val n = signOwnMarks(inner, owner, childDepth, budget)
                if (n > 0) { count += n; true } else false
            }
        )
        return count
    }

    /**
     * Single-pass inventory + cursor + personal-input + nested scan returning owned counts, foreign
     * items, and forged marks together while optionally re-signing the player's own outdated marks.
     * Must run on the player's thread.
     */
    fun snapshotPlayerDeep(
        player: Player,
        materials: Set<Material>,
        signOwn: Boolean = true
    ): PlayerDeepSnapshot {
        val owner = player.uniqueId
        val ownedCounts = HashMap<Material, Int>()
        val foreignItems = ArrayList<ForeignItem>()
        val forged = ArrayList<ForgedMark>()
        var resignedCount = 0

        fun visitStack(stack: ItemStack, outerSlot: Int, depth: Int, multiplier: Int, budget: ScanBudget): Boolean {
            if (depth >= MAX_RECURSION_DEPTH || stack.type.isAir || !budget.tryConsume()) return false
            val meta = metaOf(stack)
            if (meta == null && stack.type != SulfurCubeAccess.bucketMaterial) return false
            var metaChanged = false
            if (meta != null) {
                val pdc = meta.persistentDataContainer
                val mark = readMark(pdc, stack.type)
                val effectiveAmount = safeMultiply(stack.amount, multiplier)
                if (signer != null && mark.state == MarkState.FORGED && mark.claimed != null) {
                    forged.add(ForgedMark(stack.type, effectiveAmount, mark.claimed))
                }
                val own = mark.trusted == owner
                val resign = signOwn && own && signer != null && (mark.state == MarkState.UNSIGNED || mark.outdated)
                if (resign) {
                    writeMark(pdc, owner, stack.type)
                    resignedCount++
                    metaChanged = true
                }
                val effectiveOwner = mark.trusted
                if (effectiveOwner == owner) {
                    if (stack.type in materials) {
                        ownedCounts.merge(stack.type, effectiveAmount, Int::plus)
                    }
                } else if (effectiveOwner != null) {
                    foreignItems.add(ForeignItem(outerSlot, stack.type, effectiveAmount, effectiveOwner))
                }
            }
            val childMultiplier = safeMultiply(multiplier, stack.amount.coerceAtLeast(1))
            return mutateHolderWithChildren(
                holder = stack,
                meta = meta,
                metaAlreadyChanged = metaChanged,
                childDepth = depth + 1,
                budget = budget,
                onChild = { inner, childDepth ->
                    visitStack(inner, outerSlot, childDepth, childMultiplier, budget)
                }
            )
        }

        mutatePlayerSlots(player, "snapshotPlayerDeep") { slot, item, budget ->
            visitStack(item, slot, 0, 1, budget)
        }
        if (resignedCount > 0) resigned.addAndGet(resignedCount.toLong())
        return PlayerDeepSnapshot(ownedCounts, foreignItems, forged)
    }

    /** Faked marks anywhere in [player]'s inventory, cursor, open personal inputs, and nested items. */
    fun findForgedDeep(player: Player): List<ForgedMark> {
        if (signer == null) return emptyList()
        val found = ArrayList<ForgedMark>()
        forEachPlayerSlot(player, "findForgedDeep") { _, item, budget ->
            walkStackReadOnly(item, 0, budget) { stack, meta, multiplier ->
                if (meta == null) return@walkStackReadOnly
                val mark = readMark(meta.persistentDataContainer, stack.type)
                if (mark.state == MarkState.FORGED && mark.claimed != null) {
                    found.add(ForgedMark(stack.type, safeMultiply(stack.amount, multiplier), mark.claimed))
                }
            }
        }
        return found
    }

    fun isTracked(item: ItemStack): Boolean {
        return getOwner(item) != null
    }

    fun isOwnedBy(item: ItemStack, player: Player): Boolean {
        return getOwner(item) == player.uniqueId
    }

    fun isOwnedBy(item: ItemStack, playerUuid: UUID): Boolean {
        return getOwner(item) == playerUuid
    }

    fun transferOwnership(item: ItemStack, newOwner: UUID): Boolean {
        val currentOwner = getOwner(item) ?: return false
        if (currentOwner == newOwner) return false

        setOwner(item, newOwner)
        return true
    }

    fun tagNewItem(item: ItemStack, owner: UUID): ItemStack {
        val tagged = item.clone()
        setOwner(tagged, owner)
        return tagged
    }

    class NestedRetag(val changed: Boolean, val previousOwner: UUID?)

    /**
     * Read-only lookup for the first trusted owner (other than [excludeOwner]) on a tracked item
     * nested inside [holder]. Never mutates stacks or triggers forged-mark callbacks.
     */
    fun firstNestedOwner(holder: ItemStack, excludeOwner: UUID, isTracked: (Material) -> Boolean): UUID? {
        if (holder.type.isAir) return null
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return null
        val budget = ScanBudget()
        if (!budget.tryConsume()) {
            noteTruncation(budget, "firstNestedOwner")
            return null
        }
        var result: UUID? = null
        walkChildrenReadOnly(holder, meta, 1, budget, 1, shouldStop = { result != null }) { stack, innerMeta, _ ->
            if (result != null || innerMeta == null || !isTracked(stack.type)) return@walkChildrenReadOnly
            val trusted = readMark(innerMeta.persistentDataContainer, stack.type).trusted
            if (trusted != null && trusted != excludeOwner) result = trusted
        }
        noteTruncation(budget, "firstNestedOwner")
        return result
    }

    /**
     * Adds every tagged, tracked item in [stack], nested ones at any depth included, to [sink]
     * keyed by owner and material. Untagged items are left out.
     */
    fun tallyOwners(
        stack: ItemStack?, isTracked: (Material) -> Boolean,
        sink: MutableMap<Pair<UUID, Material>, Int>, depth: Int = 0
    ) {
        val budget = ScanBudget()
        walkStackReadOnly(stack, depth, budget, 1) { current, meta, multiplier ->
            if (meta == null || !isTracked(current.type)) return@walkStackReadOnly
            readMark(meta.persistentDataContainer, current.type).trusted?.let {
                sink.merge(it to current.type, safeMultiply(current.amount, multiplier), Int::plus)
            }
        }
        noteTruncation(budget, "tallyOwners")
    }

    /** Adds every tracked item in [stack] with an untrusted mark to [sink], nested ones and itself included. */
    fun tallyUntrusted(stack: ItemStack?, isTracked: (Material) -> Boolean, sink: MutableMap<Material, Int>) {
        walkStackReadOnly(stack, 0, ScanBudget(), 1) { current, meta, multiplier ->
            if (meta == null || !isTracked(current.type)) return@walkStackReadOnly
            if (readMark(meta.persistentDataContainer, current.type).untrusted) {
                sink.merge(current.type, safeMultiply(current.amount, multiplier), Int::plus)
            }
        }
    }

    /**
     * Gives [owner]'s tag to tracked items nested in a shulker box or bundle held as [holder],
     * at any depth, writing the contents back into the holder. With a [budget], at most that many
     * of each material are retagged and the budget is drawn down; nested stacks are never split,
     * so one too large for the budget keeps its tag. Forged, unknown-key and untrusted unsigned
     * marks are left untouched so they cannot be laundered into valid signatures. A sulfur cube
     * bucket's absorbed block counts as nested too.
     */
    fun retagNested(
        holder: ItemStack, owner: UUID, isTracked: (Material) -> Boolean,
        budget: MutableMap<Material, Int>? = null, depth: Int = 0,
        claimable: ((ItemStack) -> Boolean)? = null
    ): NestedRetag {
        val scanBudget = ScanBudget()
        val result = retagNestedInternal(holder, owner, isTracked, budget, depth, claimable, scanBudget, 1)
        noteTruncation(scanBudget, "retagNested")
        return result
    }

    private fun retagNestedInternal(
        holder: ItemStack, owner: UUID, isTracked: (Material) -> Boolean,
        budget: MutableMap<Material, Int>?, depth: Int,
        claimable: ((ItemStack) -> Boolean)?,
        scanBudget: ScanBudget,
        multiplier: Int
    ): NestedRetag {
        if (depth >= MAX_RECURSION_DEPTH || holder.type.isAir || !scanBudget.tryConsume()) return NestedRetag(false, null)
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return NestedRetag(false, null)
        var previous: UUID? = null
        // A stack of filled shulker boxes holds the contents once per box.
        val copies = safeMultiply(multiplier, holder.amount.coerceAtLeast(1))

        fun claim(inner: ItemStack, childDepth: Int): Boolean {
            var modified = false
            val innerMeta = metaOf(inner)
            if (isTracked(inner.type)) {
                val mark = if (innerMeta != null) readMark(innerMeta.persistentDataContainer, inner.type) else NO_MARK
                when {
                    mark.state == MarkState.FORGED -> {
                        // Leave the fake mark untouched for staff/reconciliation instead of laundering it.
                        if (mark.claimed != null) onForgedMark?.invoke(owner, mark.claimed, inner.clone())
                    }
                    mark.state == MarkState.OTHER_KEY || mark.state == MarkState.RETIRED_KEY -> {
                        // Unknown-key and retired-key marks stay untouched so they are not silently signed as ours.
                    }
                    mark.state == MarkState.UNSIGNED && mark.trusted == null -> {
                        // Rejected unsigned marks stay untouched.
                    }
                    mark.trusted != owner -> {
                        val current = mark.trusted
                        val allowed = budget?.get(inner.type) ?: if (budget == null) Int.MAX_VALUE else 0
                        val amount = safeMultiply(inner.amount, copies)
                        if (amount <= allowed && (claimable == null || claimable(inner))) {
                            setOwner(inner, owner)
                            budget?.merge(inner.type, -amount, Int::plus)
                            if (previous == null) previous = current
                            modified = true
                        }
                    }
                }
            }
            if (childDepth + 1 < MAX_RECURSION_DEPTH) {
                val deeper = retagNestedInternal(inner, owner, isTracked, budget, childDepth, claimable, scanBudget, copies)
                if (deeper.changed) {
                    modified = true
                    if (previous == null) previous = deeper.previousOwner
                }
            }
            return modified
        }

        val changed = mutateHolderWithChildren(
            holder = holder,
            meta = meta,
            metaAlreadyChanged = false,
            childDepth = depth + 1,
            budget = scanBudget,
            onChild = { inner, childDepth -> claim(inner, childDepth) }
        )
        return NestedRetag(changed, previous)
    }

    /** Removes every owner mark from [holder] and anything nested in it. Returns true if one was found. */
    fun clearOwnerDeep(holder: ItemStack, depth: Int = 0): Boolean {
        val budget = ScanBudget()
        val changed = clearOwnerDeepInternal(holder, depth, budget)
        noteTruncation(budget, "clearOwnerDeep")
        return changed
    }

    private fun clearOwnerDeepInternal(holder: ItemStack, depth: Int, budget: ScanBudget): Boolean {
        if (depth >= MAX_RECURSION_DEPTH || holder.type.isAir || !budget.tryConsume()) return false
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return false
        // Any mark, trusted or not: a faked one has no owner but still has to go.
        val metaChanged = meta != null && clearOwnerFromPdc(meta.persistentDataContainer)
        return mutateHolderWithChildren(
            holder = holder,
            meta = meta,
            metaAlreadyChanged = metaChanged,
            childDepth = depth + 1,
            budget = budget,
            onChild = { inner, childDepth -> clearOwnerDeepInternal(inner, childDepth, budget) }
        )
    }

    /**
     * `PlayerInventory.getContents()` already spans storage, armor and offhand, so adding
     * `armorContents` or `itemInOffHand` on top double-counts worn gear.
     */
    fun countOwnedInInventory(player: Player, material: Material): Int {
        var count = 0
        for (item in player.inventory.contents.filterNotNull()) {
            if (item.type == material && isOwnedBy(item, player)) {
                count += item.amount
            }
        }
        return count
    }

    fun countAllInInventory(player: Player, material: Material): Int {
        var count = 0
        for (item in player.inventory.contents.filterNotNull()) {
            if (item.type == material) {
                count += item.amount
            }
        }
        return count
    }

    fun getTrackedInventory(player: Player): Map<Material, Int> {
        val tracked = mutableMapOf<Material, Int>()
        for (item in player.inventory.contents.filterNotNull()) {
            if (isOwnedBy(item, player)) {
                tracked[item.type] = (tracked[item.type] ?: 0) + item.amount
            }
        }
        return tracked
    }

    /** Counts [player]'s owned [material] across inventory, cursor, personal inputs, and nested items. */
    fun countOwnedInInventoryDeep(player: Player, material: Material): Int {
        val ownKey = player.uniqueId
        var count = 0
        forEachPlayerSlot(player, "countOwnedInInventoryDeep") { _, item, budget ->
            walkStackReadOnly(item, 0, budget) { stack, meta, multiplier ->
                if (meta != null && stack.type == material && readMark(meta.persistentDataContainer, stack.type).trusted == ownKey) {
                    count += safeMultiply(stack.amount, multiplier)
                }
            }
        }
        return count
    }

    /** Counts all [material] (marked or not) across inventory, cursor, personal inputs, and nested items. */
    fun countAllInInventoryDeep(player: Player, material: Material): Int {
        var count = 0
        forEachPlayerSlot(player, "countAllInInventoryDeep") { _, item, budget ->
            walkStackReadOnly(item, 0, budget) { stack, _, multiplier ->
                if (stack.type == material) count += safeMultiply(stack.amount, multiplier)
            }
        }
        return count
    }

    /**
     * Must be called on the player's thread; async callers snapshot here, then compute off-thread.
     * Counts the held item on the cursor and the input slots of an open crafting grid or station
     * too: items parked there are still the player's, and come back to the inventory on close.
     */
    fun snapshotOwnedDeep(player: Player, materials: Set<Material>): Map<Material, Int> {
        val counts = HashMap<Material, Int>()
        val ownKey = player.uniqueId
        forEachPlayerSlot(player, "snapshotOwnedDeep") { _, item, budget ->
            walkStackReadOnly(item, 0, budget) { stack, meta, multiplier ->
                if (meta != null && stack.type in materials && readMark(meta.persistentDataContainer, stack.type).trusted == ownKey) {
                    counts.merge(stack.type, safeMultiply(stack.amount, multiplier), Int::plus)
                }
            }
        }
        return counts
    }

    /** The cursor and the input slots of the open crafting grid or station, which belong to the player alone. */
    fun heldOutsideInventory(player: Player): Sequence<ItemStack> = sequence {
        player.itemOnCursor.takeIf { !it.type.isAir }?.let { yield(it) }
        val top = player.openInventory.topInventory
        for (slot in personalInputSlots(top)) top.getItem(slot)?.takeIf { !it.type.isAir }?.let { yield(it) }
    }

    fun personalInputSlots(top: Inventory): List<Int> =
        PERSONAL_INPUT_SLOTS[top.type]?.filter { it < top.size }.orEmpty()

    /** True when [holder] is a container/bundle/sulfur bucket that currently holds at least one non-air item. */
    fun hasAnyNestedItems(holder: ItemStack): Boolean {
        if (holder.type.isAir) return false
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return false
        var found = false
        val budget = ScanBudget()
        walkChildrenReadOnly(
            holder = holder,
            meta = meta,
            childDepth = 1,
            budget = budget,
            childMultiplier = 1,
            shouldStop = { found },
            visitor = { stack, _, _ -> if (!stack.type.isAir) found = true }
        )
        return found
    }

    /**
     * Takes up to [wanted] of [owner]'s [material] out of a shulker box or bundle held as
     * [holder], at any depth, writing the contents back. Copies of what was taken go into
     * [takenItems]. Returns how many were taken. Stacked containers are only modified when
     * every copy can contribute without exceeding [wanted].
     */
    fun takeOwnedNested(
        holder: ItemStack, owner: UUID, material: Material, wanted: Int,
        takenItems: MutableList<ItemStack>? = null, depth: Int = 0
    ): Int {
        val budget = ScanBudget()
        val taken = takeOwnedNestedInternal(holder, owner, material, wanted, takenItems, depth, budget, 1)
        noteTruncation(budget, "takeOwnedNested")
        return taken
    }

    private fun recordTaken(takenItems: MutableList<ItemStack>?, template: ItemStack, total: Int) {
        if (takenItems == null || total <= 0) return
        val maxStack = template.maxStackSize.coerceAtLeast(1)
        var left = total
        while (left > 0) {
            val chunk = minOf(left, maxStack)
            takenItems.add(template.clone().also { it.amount = chunk })
            left -= chunk
        }
    }

    private fun takeOwnedNestedInternal(
        holder: ItemStack, owner: UUID, material: Material, wanted: Int,
        takenItems: MutableList<ItemStack>?, depth: Int, budget: ScanBudget, outerCopies: Int
    ): Int {
        if (wanted <= 0 || depth + 1 >= MAX_RECURSION_DEPTH || holder.type.isAir || !budget.tryConsume()) return 0
        val effectiveCopies = safeMultiply(outerCopies, holder.amount.coerceAtLeast(1))
        if (effectiveCopies <= 0 || wanted < effectiveCopies) return 0
        val meta = metaOf(holder)
        if (meta == null && holder.type != SulfurCubeAccess.bucketMaterial) return 0
        var taken = 0

        fun takeFrom(inner: ItemStack, childDepth: Int): Int {
            var removedTotal = 0
            if (inner.type == material && getOwner(inner) == owner) {
                val perCopy = minOf(inner.amount, (wanted - taken) / effectiveCopies)
                if (perCopy > 0) {
                    removedTotal = safeMultiply(perCopy, effectiveCopies)
                    recordTaken(takenItems, inner, removedTotal)
                    inner.amount -= perCopy
                }
            }
            if (inner.amount > 0 && taken + removedTotal < wanted && childDepth + 1 < MAX_RECURSION_DEPTH) {
                removedTotal += takeOwnedNestedInternal(
                    inner, owner, material, wanted - taken - removedTotal, takenItems, childDepth, budget, effectiveCopies
                )
            }
            return removedTotal
        }

        mutateHolderWithChildren(
            holder = holder,
            meta = meta,
            metaAlreadyChanged = false,
            childDepth = depth + 1,
            budget = budget,
            removeEmptyFromBundle = true,
            stop = { taken >= wanted },
            onChild = { inner, childDepth ->
                val n = takeFrom(inner, childDepth)
                if (n > 0) { taken += n; true } else false
            },
            onSulfurChild = { inner, childDepth ->
                if (inner.type == material && getOwner(inner) == owner) {
                    val perCopy = minOf(inner.amount, (wanted - taken) / effectiveCopies)
                    if (perCopy > 0) {
                        val removedTotal = safeMultiply(perCopy, effectiveCopies)
                        val left = if (perCopy < inner.amount) inner.clone().apply { amount -= perCopy } else ItemStack(Material.AIR)
                        if (SulfurCubeAccess.setAbsorbedItem(holder, left)) {
                            taken += removedTotal
                            recordTaken(takenItems, inner, removedTotal)
                        }
                    }
                    // Already written (or refused) above; return false so mutateHolderWithChildren does not re-write.
                    false
                } else {
                    val nestedTaken = if (childDepth + 1 < MAX_RECURSION_DEPTH) {
                        takeOwnedNestedInternal(inner, owner, material, wanted - taken, takenItems, childDepth, budget, effectiveCopies)
                    } else 0
                    if (nestedTaken > 0) {
                        taken += nestedTaken
                        true
                    } else false
                }
            }
        )
        return taken
    }

    fun findForeignItemsDeep(player: Player): List<ForeignItem> {
        val foreign = mutableListOf<ForeignItem>()
        val ownKey = player.uniqueId
        forEachPlayerSlot(player, "findForeignItemsDeep") { slot, item, budget ->
            walkStackReadOnly(item, 0, budget) { stack, meta, multiplier ->
                if (meta == null) return@walkStackReadOnly
                val owner = readMark(meta.persistentDataContainer, stack.type).trusted
                if (owner != null && owner != ownKey) {
                    foreign.add(ForeignItem(slot = slot, material = stack.type, amount = safeMultiply(stack.amount, multiplier), originalOwner = owner))
                }
            }
        }
        return foreign
    }

    fun findForeignItems(player: Player): List<ForeignItem> {
        val foreign = mutableListOf<ForeignItem>()
        val ownKey = player.uniqueId
        for ((slot, item) in player.inventory.contents.withIndex()) {
            if (item == null || item.type.isAir) continue
            val owner = getOwner(item)
            if (owner != null && owner != ownKey) {
                foreign.add(ForeignItem(
                    slot = slot,
                    material = item.type,
                    amount = item.amount,
                    originalOwner = owner
                ))
            }
        }
        return foreign
    }
}

data class ForgedMark(val material: Material, val amount: Int, val claimedOwner: UUID)

data class ForeignItem(
    val slot: Int,
    val material: Material,
    val amount: Int,
    val originalOwner: UUID
)

fun ItemStack.getOwner(manager: OwnershipManager): UUID? = manager.getOwner(this)
fun ItemStack.setOwner(manager: OwnershipManager, owner: UUID) = manager.setOwner(this, owner)
fun ItemStack.isTracked(manager: OwnershipManager): Boolean = manager.isTracked(this)

internal object ShulkerRecolor {
    fun source(inputs: List<Material>, result: Material): Material? {
        if (inputs.size != 2) return null
        val box = inputs.singleOrNull { it.name.endsWith("SHULKER_BOX") } ?: return null
        val dye = inputs.singleOrNull { it.name.endsWith("_DYE") } ?: return null
        val color = dye.name.removeSuffix("_DYE")
        return box.takeIf { it != result && result.name == "${color}_SHULKER_BOX" }
    }
}
