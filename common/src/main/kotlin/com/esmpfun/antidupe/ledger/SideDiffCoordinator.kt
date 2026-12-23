package com.esmpfun.antidupe.ledger

import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Unified state machine for non-GUI world/entity side-diff flows, verified puts (pots, lecterns,
 * frames, sulfur cube buckets), and menu-close spills (`S07-16`).
 *
 * Guarantees consistent coalescing (preventing same-tick double-counting), creative handling,
 * Folia region hops with `onRetired` cleanup, and synchronous quit flushing.
 */
internal class SideDiffCoordinator(private val core: LedgerFlowCore) {

    enum class StockPolicy { TRACK, NONE }

    enum class CreativePolicy {
        /** Creative interactions write ledger entries like survival (reset on exit). */
        RECORD_LIKE_SURVIVAL,
        /** Creative interactions only update WorldStock, never player ledger balances. */
        STOCK_ONLY_NO_LEDGER
    }

    class PendingSideDiff(
        val materials: MutableSet<Material>,
        val label: String,
        val location: Location,
        val ceiling: MutableMap<Material, Int>,
        val isEntity: Boolean,
        val pre: MutableMap<Material, MarkCounts>,
        val ownersBefore: MutableMap<Pair<UUID, Material>, Int>,
        val stockPolicy: StockPolicy = StockPolicy.TRACK,
        val creativePolicy: CreativePolicy = CreativePolicy.RECORD_LIKE_SURVIVAL,
    ) : LedgerFlowCore.SideWindow() {
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = material in materials
    }

    class PendingVerifiedPut(
        val playerId: UUID,
        val trackedMats: Set<Material>,
        val preSnap: InventoryFlowHelper.SideSnapshot,
        val creative: Boolean,
        val creativePolicy: CreativePolicy,
        val onConfirmed: (player: Player, pre: InventoryFlowHelper.SideSnapshot, window: LedgerFlowCore.SideWindow) -> Unit,
        /** Verifies right away when the player quits first; false where this thread may not look. */
        val verifyOnQuit: () -> Boolean = { false },
    ) : LedgerFlowCore.SideWindow() {
        /** Atomic because on Folia the target's thread and the player's can settle at the same time. */
        val settled = AtomicBoolean(false)
        override fun acceptsMaterial(material: Material): Boolean = material in trackedMats
    }

    class PendingCloseSpill(
        val playerId: UUID,
        val location: Location,
        val materials: Set<Material>,
        val preSnap: InventoryFlowHelper.SideSnapshot,
    ) : LedgerFlowCore.SideWindow() {
        @Volatile var settled = false
        override fun acceptsMaterial(material: Material): Boolean = material in materials
    }

    val pendingSides = ConcurrentHashMap<UUID, PendingSideDiff>()
    private val pendingVerifiedPuts = ConcurrentHashMap<UUID, MutableSet<PendingVerifiedPut>>()
    private val pendingCloseSpills = ConcurrentHashMap<UUID, MutableSet<PendingCloseSpill>>()

    fun scheduleSideDiff(
        player: Player,
        materials: Set<Material>,
        label: String,
        loc: Location,
        ceiling: Map<Material, Int>,
        isEntity: Boolean,
        stockPolicy: StockPolicy = StockPolicy.TRACK,
        creativePolicy: CreativePolicy = CreativePolicy.RECORD_LIKE_SURVIVAL,
    ) {
        if (materials.isEmpty()) return
        val id = player.uniqueId
        val existing = pendingSides[id]
        if (existing != null && !existing.settled) {
            val sameTarget = WorldEntityPolicies.CoalescedSideWindow.canCoalesce(
                existingLabel = existing.label,
                existingWorld = existing.location.world?.name,
                existingX = existing.location.blockX,
                existingY = existing.location.blockY,
                existingZ = existing.location.blockZ,
                existingIsEntity = existing.isEntity,
                existingTrackStock = existing.stockPolicy == StockPolicy.TRACK,
                newLabel = label,
                newWorld = loc.world?.name,
                newX = loc.blockX,
                newY = loc.blockY,
                newZ = loc.blockZ,
                newIsEntity = isEntity,
                newTrackStock = stockPolicy == StockPolicy.TRACK,
            )
            if (sameTarget) {
                // Coalesce into the existing window, preserving original pre-snapshots for already-tracked materials.
                val freshMats = materials.filter { it !in existing.materials }.toSet()
                if (freshMats.isNotEmpty()) {
                    val snap = core.snapshotSide(player, freshMats)
                    existing.materials.addAll(freshMats)
                    for ((m, c) in snap.markCounts) existing.pre.putIfAbsent(m, c)
                    if (existing.stockPolicy == StockPolicy.TRACK && core.worldStock != null) {
                        for ((k, v) in snap.owners) existing.ownersBefore.putIfAbsent(k, v)
                    }
                }
                val mergedCeiling = WorldEntityPolicies.CoalescedSideWindow.mergeCeilings(existing.ceiling, ceiling)
                existing.ceiling.clear()
                existing.ceiling.putAll(mergedCeiling)
                return
            }
            settleSideDiffNow(player, existing)
        }

        val snap = core.snapshotSide(player, materials)
        val pending = PendingSideDiff(
            materials = ConcurrentHashMap.newKeySet<Material>().apply { addAll(materials) },
            label = label,
            location = loc,
            ceiling = ConcurrentHashMap<Material, Int>(ceiling),
            isEntity = isEntity,
            pre = ConcurrentHashMap<Material, MarkCounts>(snap.markCounts),
            ownersBefore = if (stockPolicy == StockPolicy.TRACK && core.worldStock != null) {
                ConcurrentHashMap(snap.owners)
            } else ConcurrentHashMap(),
            stockPolicy = stockPolicy,
            creativePolicy = creativePolicy,
        )
        pendingSides[id] = pending
        core.openWindow(id, pending)
        core.settle.begin(id)
        core.scheduler.runForEntityLater(player, 1, Runnable {
            try {
                settleSideDiffNow(player, pending)
            } finally {
                core.settle.end(id)
            }
        }, onRetired = Runnable {
            settleSideDiffNow(player, pending, fromQuit = true)
            core.settle.end(id)
        })
    }

    fun discardSideDiff(id: UUID, pending: PendingSideDiff) {
        if (pending.settled) return
        pending.settled = true
        pendingSides.remove(id, pending)
        core.closeWindow(id, pending)
    }

    fun settleSideDiffNow(player: Player, pending: PendingSideDiff, fromQuit: Boolean = false) {
        if (pending.settled) return
        pending.settled = true
        val id = player.uniqueId
        pendingSides.remove(id, pending)
        core.closeWindow(id, pending)
        if (!fromQuit && !player.isOnline) return
        val materials = pending.materials.toSet()
        val loc = pending.location
        val snap = core.snapshotSide(player, materials)
        val isCreative = player.gameMode == GameMode.CREATIVE
        val recordLedger = WorldEntityPolicies.shouldRecordLedgerInMode(isCreative, pending.creativePolicy)
        if (pending.stockPolicy == StockPolicy.TRACK && core.worldStock != null) {
            core.settleStock(id, pending.ownersBefore, snap.owners, pending.ownerAdjust, core.locationLabel(loc), pending.ceiling)
        }
        if (!recordLedger) return
        val meta = LedgerMetadata.fromLocation(player.location).withContainer(pending.label, loc)
        for (mat in materials) {
            val move = SideAccounting.settle(
                pending.pre[mat] ?: MarkCounts.ZERO,
                snap.markCounts[mat] ?: MarkCounts.ZERO,
                pending.adjust[mat] ?: MarkCounts.ZERO,
                pending.ceiling[mat] ?: 0,
            )
            val retag = if (move.retag > 0) core.retagTaken(player, mat, move.retag) else LedgerFlowCore.RetagResult.NONE
            val credit = SideAccounting.creditAfterRetag(move, retag.retagged)
            val previousOwner = retag.previousOwner
            if (move.debit > 0) {
                core.appendAsync(
                    id,
                    if (pending.isEntity) LedgerAction.ENTITY_PUT else LedgerAction.CONTAINER_PUT,
                    mat,
                    -move.debit,
                    meta,
                )
            }
            if (credit > 0) {
                val takeMeta = if (previousOwner != null && previousOwner != id) meta.withRelatedPlayer(previousOwner) else meta
                core.appendAsync(
                    id,
                    if (pending.isEntity) LedgerAction.ENTITY_TAKE else LedgerAction.CONTAINER_TAKE,
                    mat,
                    credit,
                    takeMeta,
                )
            }
        }
    }

    /**
     * Schedules a 1-tick verified put operation (pot, lectern, item frame, sulfur cube bucket).
     * When [targetLocation] is provided, verification runs on that location's region thread; when
     * [targetEntity] is provided, verification runs on that entity's region thread; otherwise on
     * [player]'s thread.
     */
    fun scheduleVerifiedPut(
        player: Player,
        trackedMats: Set<Material>,
        creativePolicy: CreativePolicy = CreativePolicy.STOCK_ONLY_NO_LEDGER,
        targetLocation: Location? = null,
        targetEntity: org.bukkit.entity.Entity? = null,
        verify: () -> Boolean,
        onConfirmed: (player: Player, pre: InventoryFlowHelper.SideSnapshot, window: LedgerFlowCore.SideWindow) -> Unit,
    ) {
        val id = player.uniqueId
        val preSnap = core.snapshotSide(player, trackedMats)
        val creative = player.gameMode == GameMode.CREATIVE
        val pending = PendingVerifiedPut(id, trackedMats, preSnap, creative, creativePolicy, onConfirmed, verifyOnQuit = {
            val reachable = when {
                targetLocation != null -> core.scheduler.isOwnedByCurrentRegion(targetLocation)
                targetEntity != null -> core.scheduler.isOwnedByCurrentRegion(targetEntity)
                else -> true
            }
            reachable && verify()
        })
        pendingVerifiedPuts.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(pending) } }
        core.openWindow(id, pending)
        core.settle.begin(id)

        fun finishCleanup() {
            if (!pending.settled.compareAndSet(false, true)) return
            pendingVerifiedPuts.computeIfPresent(id) { _, set -> set.remove(pending); if (set.isEmpty()) null else set }
            core.closeWindow(id, pending)
            core.settle.end(id)
        }

        val runVerify = Runnable {
            var handedOff = false
            try {
                if (pending.settled.get()) return@Runnable
                if (!verify()) return@Runnable
                val finish = Runnable {
                    if (!pending.settled.compareAndSet(false, true)) return@Runnable
                    try {
                        pendingVerifiedPuts.computeIfPresent(id) { _, set -> set.remove(pending); if (set.isEmpty()) null else set }
                        core.closeWindow(id, pending)
                        pending.onConfirmed(player, pending.preSnap, pending)
                    } finally {
                        core.settle.end(id)
                    }
                }
                handedOff = true
                if (core.scheduler.isFolia && !core.scheduler.isOwnedByCurrentRegion(player)) {
                    core.scheduler.runForEntity(player, finish, onRetired = Runnable { finishCleanup() })
                } else {
                    finish.run()
                }
            } finally {
                if (!handedOff) finishCleanup()
            }
        }

        when {
            targetLocation != null -> core.scheduler.runAtLocationLater(targetLocation, 1, runVerify)
            targetEntity != null -> core.scheduler.runForEntityLater(targetEntity, 1, runVerify, onRetired = Runnable { finishCleanup() })
            else -> core.scheduler.runForEntityLater(player, 1, runVerify, onRetired = Runnable { finishCleanup() })
        }
    }

    /** Schedules a 1-tick menu-close spill check with quit-flush safety. */
    fun scheduleCloseSpill(player: Player, materials: Set<Material>) {
        if (materials.isEmpty()) return
        val id = player.uniqueId
        val preSnap = core.snapshotSide(player, materials, includePersonalInputs = true)
        val pending = PendingCloseSpill(id, player.location, materials, preSnap)
        pendingCloseSpills.compute(id) { _, set -> (set ?: ConcurrentHashMap.newKeySet()).also { it.add(pending) } }
        core.openWindow(id, pending)
        core.settle.begin(id)
        core.scheduler.runForEntityLater(
            player,
            1,
            Runnable {
                try {
                    settleCloseSpillNow(player, pending)
                } finally {
                    core.settle.end(id)
                }
            },
            onRetired = Runnable {
                try {
                    settleCloseSpillNow(player, pending, fromQuit = true)
                } finally {
                    core.settle.end(id)
                }
            }
        )
    }

    private fun settleCloseSpillNow(player: Player, pending: PendingCloseSpill, fromQuit: Boolean = false) {
        if (pending.settled) return
        pending.settled = true
        val id = pending.playerId
        pendingCloseSpills.computeIfPresent(id) { _, set -> set.remove(pending); if (set.isEmpty()) null else set }
        core.closeWindow(id, pending)
        if (!fromQuit && !player.isOnline) return
        val postSnap = core.snapshotSide(player, pending.materials, includePersonalInputs = false)
        val meta = LedgerMetadata.fromLocation(pending.location).copy(notes = "MENU_CLOSE_SPILL")
        for ((mat, before) in pending.preSnap.markCounts) {
            val move = SideAccounting.settle(
                before, postSnap.markCounts[mat] ?: MarkCounts.ZERO, pending.adjust[mat] ?: MarkCounts.ZERO
            )
            if (move.debit > 0) core.appendAsync(id, LedgerAction.DROP, mat, -move.debit, meta)
        }
        if (core.worldStock != null) {
            core.stockOut(WorldEntityPolicies.computeStockOutDelta(pending.preSnap.owners, postSnap.owners, pending.ownerAdjust))
        }
    }

    private fun settleVerifiedPutOnQuit(player: Player, pending: PendingVerifiedPut) {
        if (!pending.settled.compareAndSet(false, true)) return
        core.closeWindow(pending.playerId, pending)
        try {
            if (runCatching(pending.verifyOnQuit).getOrDefault(false)) {
                pending.onConfirmed(player, pending.preSnap, pending)
            }
        } finally {
            core.settle.end(pending.playerId)
        }
    }

    fun flushAll(player: Player, fromQuit: Boolean) {
        val id = player.uniqueId
        pendingSides[id]?.let { settleSideDiffNow(player, it, fromQuit = fromQuit) }
        pendingCloseSpills[id]?.toList()?.forEach { settleCloseSpillNow(player, it, fromQuit = fromQuit) }
        if (fromQuit) pendingVerifiedPuts.remove(id)?.forEach { settleVerifiedPutOnQuit(player, it) }
    }
}
