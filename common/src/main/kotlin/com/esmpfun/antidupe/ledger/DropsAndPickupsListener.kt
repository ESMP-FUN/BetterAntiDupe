package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.launch
import org.bukkit.GameMode
import org.bukkit.Material
import org.bukkit.entity.AbstractArrow
import org.bukkit.entity.Item
import org.bukkit.entity.LivingEntity
import org.bukkit.entity.Player
import org.bukkit.entity.Trident
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.entity.EntityDeathEvent
import org.bukkit.event.entity.EntityDropItemEvent
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntityResurrectEvent
import org.bukkit.event.entity.ItemDespawnEvent
import org.bukkit.event.entity.ItemMergeEvent
import org.bukkit.event.entity.PiglinBarterEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerFishEvent
import org.bukkit.event.player.PlayerGameModeChangeEvent
import org.bukkit.event.player.PlayerItemBreakEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerPickupArrowEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.LootGenerateEvent
import org.bukkit.inventory.ItemStack
import java.lang.reflect.Method
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Handles player/mob/loot drops, pickups, item merges, deaths, consumables, totems, item breaks,
 * creative exit, quit flush, despawn/destruction, fishing, bartering, and trident throws/pickups.
 */
internal class DropsAndPickupsListener(private val core: LedgerFlowCore) : Listener {

    private class DeathSnapshot(
        val vanishingTally: Map<Pair<UUID, Material>, Int>,
        val initialDropTally: Map<Pair<UUID, Material>, Int>,
    )

    private val flaggedDupeEntities = ConcurrentHashMap<UUID, Long>()
    private val dupeAlertSuppressMs = 60_000L
    private val creativeExitTokens = ConcurrentHashMap<UUID, Long>()
    private val pendingDeathSnapshots = ConcurrentHashMap<UUID, DeathSnapshot>()

    private val consumeReplacementMethod: Method? by lazy {
        runCatching { PlayerItemConsumeEvent::class.java.getMethod("getReplacement") }.getOrNull()
    }

    private val deathItemsToKeepMethod: Method? by lazy {
        runCatching { PlayerDeathEvent::class.java.getMethod("getItemsToKeep") }.getOrNull()
    }

    /** Settle everything before player data is serialized on disconnect. */
    @EventHandler(priority = EventPriority.LOW)
    fun onQuitSettle(event: PlayerQuitEvent) {
        val player = event.player
        val id = player.uniqueId
        core.flushAllPending(player, fromQuit = true)
        creativeExitTokens.remove(id)
        pendingDeathSnapshots.remove(id)
        core.reconciliationEngine.endLeavingCreative(id)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onBlockDropItem(event: BlockDropItemEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return

        val brokenType = event.blockState.type
        val tool = player.inventory.itemInMainHand
        val minedTally = HashMap<Pair<UUID, Material>, Int>()
        val sourceContext = "MINE:${brokenType.name}|TOOL:${tool.type.name}"
        for (itemEntity in event.items) {
            val stack = itemEntity.itemStack
            if (!core.isTracked(stack.type)) {
                for ((m, c) in core.containedTracked(stack)) {
                    core.authorizeEntityDrop(itemEntity.uniqueId, m, c, itemEntity.location, player.uniqueId, sourceContext, ExpectedDropRegistry.DropSourceCategory.MINED)
                }
                continue
            }
            val mark = core.ownershipManager.readMark(stack)
            when {
                mark.state == OwnershipManager.MarkState.FORGED -> {
                    core.ownershipManager.reportForged(player.uniqueId, mark, stack)
                    continue
                }
                mark.state == OwnershipManager.MarkState.OTHER_KEY || mark.state == OwnershipManager.MarkState.RETIRED_KEY -> continue
                mark.state == OwnershipManager.MarkState.UNSIGNED && mark.trusted == null -> continue
                mark.state == OwnershipManager.MarkState.NONE -> {
                    core.ownershipManager.setOwner(stack, player.uniqueId)
                    itemEntity.itemStack = stack
                    minedTally.merge(player.uniqueId to stack.type, stack.amount, Int::plus)
                }
                stack.type == brokenType && mark.trusted != null -> {
                    minedTally.merge(mark.trusted to stack.type, stack.amount, Int::plus)
                }
            }
            core.authorizeEntityDrop(itemEntity.uniqueId, stack.type, stack.amount, itemEntity.location, player.uniqueId, sourceContext, ExpectedDropRegistry.DropSourceCategory.MINED)
        }
        core.stockOut(minedTally)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onItemMerge(event: ItemMergeEvent) {
        val source = event.entity
        val target = event.target
        if (core.isTracked(source.itemStack.type)) {
            core.groundCopies.recordMerge(source.uniqueId, source.itemStack.amount, target.uniqueId)
        }
        val sourceHasThrower = runCatching { source.thrower }.getOrNull() != null
        val targetHasThrower = runCatching { target.thrower }.getOrNull() != null
        core.dropRegistry.onItemMerge(
            sourceUuid = source.uniqueId,
            sourceAmount = source.itemStack.amount,
            sourceHasThrower = sourceHasThrower,
            targetUuid = target.uniqueId,
            targetAmount = target.itemStack.amount,
            targetHasThrower = targetHasThrower,
        )
    }

    private fun takerName(id: UUID): String = if (id == UUID(0L, 0L)) "a hopper or mob" else id.toString()

    /** [contents] of [holder] without the items in it whose mark is not trusted. */
    private fun creditable(holder: ItemStack, contents: Map<Material, Int>): Map<Material, Int> {
        if (contents.isEmpty()) return contents
        val rejected = core.untrustedIn(holder).toMutableMap()
        if (rejected.isEmpty()) return contents
        if (core.isTracked(holder.type) && core.ownershipManager.readMark(holder).untrusted) {
            rejected.merge(holder.type, -holder.amount, Int::plus)
        }
        return contents.mapValues { (m, c) -> c - (rejected[m] ?: 0) }.filterValues { it > 0 }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPickup(event: EntityPickupItemEvent) {
        val player = event.entity as? Player
        if (player == null) {
            core.expectMachinePickup(event.item)
            core.settlePartialRemnant(event.item)
            return
        }
        core.groundCopies.clearExpected(event.item.uniqueId)
        if (core.shouldSkip(player)) return

        val item = event.item.itemStack
        val outerTracked = core.isTracked(item.type)
        val pickedContents = core.containedTracked(item)
        if (!outerTracked && pickedContents.isEmpty()) return
        // The event stack already holds only the part that fits.
        val pickedTally = core.tally(item)

        val outerMark = if (outerTracked) core.ownershipManager.readMark(item) else null
        // These keep their mark, so dropping them never costs anything and picking them up must not pay.
        val outerUntrusted = outerMark?.untrusted == true
        val previousOwner = if (outerTracked) outerMark?.trusted
            else core.ownershipManager.firstNestedOwner(item, player.uniqueId, core::isTracked)
        val base = LedgerMetadata.fromLocation(event.item.location).let {
            if (previousOwner != null && previousOwner != player.uniqueId) it.withRelatedPlayer(previousOwner) else it
        }
        val itemDetails = if (outerTracked) {
            "${item.amount}x${item.type.name}"
        } else {
            pickedContents.entries.joinToString(",") { "${it.value}x${it.key.name}" }
        }
        val preparedAttestation = core.witnessManager.prepareAttestation(
            player, UUID.randomUUID(), LedgerAction.PICKUP, player.location, itemDetails
        )
        val othersNearbyAtEvent = core.flagSuspiciousPatterns && core.witnessManager.othersNearby(player)
        val baseMeta = base.withWitnesses(
            preparedAttestation.attestation.witnesses,
            preparedAttestation.attestation.trustLevel.name,
            preparedAttestation.attestation.signature,
        )
        val untrackedSolo = outerTracked && previousOwner == null &&
            outerMark?.state == OwnershipManager.MarkState.NONE && baseMeta.trustLevel == "SOLO"

        val receipt = PickupReceipt(item.amount, event.remaining)
        val entityUuid = event.item.uniqueId
        val pickupAt = System.currentTimeMillis()
        val partial = event.remaining > 0
        val originalStack = if (!partial) item.clone() else null
        val outerForgedMark = outerMark?.takeIf { it.state == OwnershipManager.MarkState.FORGED }

        if (!partial) {
            if (outerTracked && !outerUntrusted) {
                core.ownershipManager.setOwner(item, player.uniqueId)
            }
            if (pickedContents.isNotEmpty()) {
                core.ownershipManager.retagNested(item, player.uniqueId, core::isTracked)
            }
            event.item.itemStack = item
        }

        val itemEntity = event.item
        val capturedMaterial = item.type
        val capturedPlayerId = player.uniqueId
        val capturedPlayerName = player.name
        val pickupLoc = itemEntity.location.clone()
        val checkAfterCredit = core.reconcileOnPickup
        val fallbackThrown = runCatching { itemEntity.thrower }.getOrNull() != null

        core.dropRegistry.registerPickupReceipt(entityUuid, receipt)

        fun confirmed(): Int {
            if (event.isCancelled) return 0
            if (core.scheduler.isFolia && !core.scheduler.isOwnedByCurrentRegion(itemEntity)) return receipt.offered
            return receipt.confirmed(if (itemEntity.isValid) itemEntity.itemStack.amount else 0, false)
        }
        val creditableContents = creditable(originalStack ?: item, pickedContents)
        val nestedPerCopy = if (partial && pickedContents.isNotEmpty()) {
            core.singleCopy(item).let { creditable(it, core.containedTracked(it)) }
        } else emptyMap()
        val nestedOwnPerCopy = if (nestedPerCopy.isEmpty()) emptyMap()
            else core.ownByMaterial(core.tallySingle(item), player.uniqueId)

        for (window in core.windowsOf(capturedPlayerId)) {
            window.pickups.add {
                val arriving = confirmed()
                if (arriving > 0 && outerTracked && window.acceptsMaterial(capturedMaterial)) {
                    val arrivingAs = when {
                        outerUntrusted -> MarkCounts(unmarked = arriving)
                        !partial || previousOwner == capturedPlayerId -> MarkCounts(own = arriving)
                        previousOwner != null -> MarkCounts(foreign = arriving)
                        else -> MarkCounts(unmarked = arriving)
                    }
                    window.adjust.merge(capturedMaterial, arrivingAs, MarkCounts::plus)
                    val ownerKey = if (!partial && !outerUntrusted) capturedPlayerId else previousOwner
                    if (ownerKey != null) window.ownerAdjust.merge(ownerKey to capturedMaterial, arriving, Int::plus)
                }
                if (arriving > 0 && !partial) {
                    for ((m, c) in pickedContents) {
                        if (!window.acceptsMaterial(m)) continue
                        val own = creditableContents[m] ?: 0
                        window.adjust.merge(m, MarkCounts(own = own, unmarked = c - own), MarkCounts::plus)
                        if (own > 0) window.ownerAdjust.merge(capturedPlayerId to m, own, Int::plus)
                    }
                } else if (arriving > 0 && partial && nestedPerCopy.isNotEmpty()) {
                    for ((m, per) in nestedPerCopy) {
                        if (!window.acceptsMaterial(m)) continue
                        val scaled = OwnershipManager.safeMultiply(per, arriving)
                        if (scaled > 0) window.adjust.merge(m, MarkCounts(unmarked = scaled), MarkCounts::plus)
                    }
                }
            }
        }

        core.settle.begin(capturedPlayerId)
        core.scheduler.runForEntityLater(itemEntity, 1, Runnable {
            var handedOff = false
            try {
                core.dropRegistry.unregisterPickupReceipt(entityUuid, receipt)
                if (event.isCancelled) {
                    if (!partial && originalStack != null && itemEntity.isValid) {
                        itemEntity.itemStack = originalStack
                    }
                    return@Runnable
                }
                val survived = itemEntity.isValid
                val amountAfter = if (survived) itemEntity.itemStack.amount else 0
                val consumed = receipt.confirmed(amountAfter, false)
                val finalPickup = receipt.finalPickup(survived)
                if (consumed <= 0) return@Runnable

                core.witnessManager.commitAttestation(capturedPlayerId, preparedAttestation)
                var deferredMeta = baseMeta
                if (untrackedSolo) {
                    deferredMeta = deferredMeta.copy(notes = "UNTRACKED_SOLO_PICKUP")
                    core.logger.fine("[PoW] $capturedPlayerName picked up untracked $capturedMaterial with no witnesses")
                }
                if (outerForgedMark != null) {
                    core.ownershipManager.reportForged(capturedPlayerId, outerForgedMark, originalStack ?: item)
                }

                val thrownHere = core.dropRegistry.consumeThrown(entityUuid, fallbackThrown, consumed, finalPickup)
                val nonThrown = (consumed - thrownHere).coerceAtLeast(0)

                val match = if (outerTracked && nonThrown > 0) {
                    core.dropRegistry.matchPickup(entityUuid, capturedMaterial, nonThrown, pickupLoc)
                } else null
                val excess = match?.excess ?: 0
                val creditAmount = (consumed - excess).coerceAtLeast(0)
                val pendingExcess = ArrayList<Triple<Material, Int, String>>()

                if (excess > 0) {
                    val src = match?.sourceContext ?: "UNKNOWN_SOURCE"
                    pendingExcess.add(Triple(capturedMaterial, excess, src))
                    deferredMeta = deferredMeta.copy(
                        notes = listOfNotNull(deferredMeta.notes, "SOURCE_EXCESS:$excess", src).joinToString("|")
                    )
                } else if (match?.sourceContext != null) {
                    deferredMeta = deferredMeta.copy(
                        notes = listOfNotNull(deferredMeta.notes, match.sourceContext).joinToString("|").ifBlank { null }
                    )
                }

                val scaledContents = if (partial && nestedPerCopy.isNotEmpty()) {
                    nestedPerCopy.mapValues { OwnershipManager.safeMultiply(it.value, consumed) }
                } else creditableContents

                val contentsToCredit = HashMap<Material, Int>()
                if (scaledContents.isNotEmpty()) {
                    when {
                        outerTracked && excess > 0 && creditAmount == 0 -> {
                            // Entire outer container was excess; do not credit its contents.
                        }
                        outerTracked && excess > 0 && creditAmount < consumed -> {
                            for ((mat, count) in scaledContents) {
                                val scaled = ((count.toLong() * creditAmount.toLong()) / consumed.toLong()).toInt()
                                if (scaled > 0) contentsToCredit[mat] = scaled
                            }
                        }
                        !outerTracked && nonThrown > 0 -> {
                            for ((mat, count) in scaledContents) {
                                val nestedMatch = core.dropRegistry.matchPickup(entityUuid, mat, count, pickupLoc)
                                val nestedExcess = nestedMatch?.excess ?: 0
                                if (nestedExcess > 0) {
                                    val src = nestedMatch?.sourceContext ?: "UNKNOWN_SOURCE"
                                    pendingExcess.add(Triple(mat, nestedExcess, src))
                                }
                                val allowed = (count - nestedExcess).coerceAtLeast(0)
                                if (allowed > 0) contentsToCredit[mat] = allowed
                            }
                        }
                        else -> contentsToCredit.putAll(scaledContents)
                    }
                }
                val finalMeta = deferredMeta
                // Before anything else can merge into what is left on the ground.
                val partialOutcome = if (finalPickup) {
                    core.dropRegistry.consumePartialState(entityUuid)
                    null
                } else core.dropRegistry.recordPartialPickup(
                    entityUuid, receipt.initialAmount, consumed, capturedMaterial, capturedPlayerId, pickupAt
                )
                val mergedIn = core.groundCopies.takeMerged(entityUuid)

                fun finalizePickup(actualOuterCredit: Int, actualNestedRetagged: Map<Material, Int>?) {
                    core.scope.launch {
                        var credited = false
                        var entityDupeDetected = false
                        var copiedAmount = 0
                        try {
                            val prev = try {
                                if (finalPickup) {
                                    core.ledgerStorage.markEntityPickup(entityUuid, capturedPlayerId, capturedMaterial, consumed)
                                } else {
                                    core.ledgerStorage.getEntityPickup(entityUuid)?.takeIf { it.pickedUpAt < pickupAt }
                                } ?: core.groundCopies.takenBefore(entityUuid, pickupAt)?.let {
                                    PreviousPickup(it.player ?: UUID(0L, 0L), it.material, it.amount, it.at)
                                }
                            } catch (e: Exception) {
                                core.logger.warning("[Ledger] entity pickup check failed: ${e.message}")
                                null
                            }
                            val copies = core.takenTwice(
                                mergedIn, GroundItemCopies.Taken(pickupAt, capturedPlayerId, capturedMaterial, consumed)
                            )

                            if (prev != null || partialOutcome?.exceededInitial == true) {
                                entityDupeDetected = true
                                val nowMs = System.currentTimeMillis()
                                flaggedDupeEntities.entries.removeIf { nowMs - it.value > dupeAlertSuppressMs }
                                if (flaggedDupeEntities.putIfAbsent(entityUuid, nowMs) == null) {
                                    val previousRecord = prev ?: PreviousPickup(
                                        capturedPlayerId, capturedMaterial, partialOutcome?.state?.consumed?.get() ?: consumed, pickupAt
                                    )
                                    core.scheduler.runMain(Runnable {
                                        val online = core.plugin.server.getPlayer(capturedPlayerId) ?: return@Runnable
                                        core.logger.severe("[DUPE] ${online.name} picked up entity $entityUuid which was previously consumed by ${takerName(previousRecord.playerUuid)} ${(System.currentTimeMillis() - previousRecord.pickedUpAt) / 1000}s ago")
                                        core.reconciliationEngine.flagEntityDupe(online, capturedMaterial, consumed, previousRecord)
                                    })
                                }
                                return@launch
                            }

                            // Copies that merged into an honest stack: only the rest of the stack counts.
                            copiedAmount = copies?.amount?.coerceAtMost(consumed) ?: 0
                            if (copies != null) {
                                entityDupeDetected = excess <= copiedAmount
                                val first = PreviousPickup(
                                    copies.first.player ?: UUID(0L, 0L), copies.first.material, copies.first.amount, copies.first.at
                                )
                                core.scheduler.runMain(Runnable {
                                    val online = core.plugin.server.getPlayer(capturedPlayerId) ?: return@Runnable
                                    core.logger.severe("[DUPE] ${online.name} picked up a stack holding $copiedAmount $capturedMaterial which was previously consumed by ${takerName(first.playerUuid)}")
                                    core.reconciliationEngine.flagEntityDupe(online, capturedMaterial, copiedAmount, first)
                                })
                            }
                            val outerCredit = minOf(actualOuterCredit, consumed - copiedAmount)
                            if (outerCredit > 0 && outerTracked) {
                                try {
                                    core.ledgerStorage.appendBuilt(capturedPlayerId, LedgerAction.PICKUP, capturedMaterial, outerCredit, finalMeta)
                                } catch (e: Exception) {
                                    core.logger.warning("[Ledger] PICKUP append failed: ${e.message}")
                                }
                            }
                            if (contentsToCredit.isNotEmpty()) {
                                val contentsMeta = finalMeta.copy(notes = listOfNotNull(finalMeta.notes, "CONTENTS_OF:$capturedMaterial").joinToString("|"))
                                for ((material, count) in contentsToCredit) {
                                    val finalCount = actualNestedRetagged?.get(material) ?: count
                                    if (finalCount <= 0) continue
                                    try {
                                        core.ledgerStorage.appendBuilt(capturedPlayerId, LedgerAction.PICKUP, material, finalCount, contentsMeta)
                                    } catch (e: Exception) {
                                        core.logger.warning("[Ledger] PICKUP append failed: ${e.message}")
                                    }
                                }
                            }
                            credited = true
                        } finally {
                            core.settle.end(capturedPlayerId)
                        }
                        if (!entityDupeDetected && pendingExcess.isNotEmpty()) {
                            core.scheduler.runMain(Runnable {
                                val online = core.plugin.server.getPlayer(capturedPlayerId) ?: return@Runnable
                                for ((excMat, excAmount, excSrc) in pendingExcess) {
                                    core.logger.warning("[DUPE] ${online.name} picked up $excAmount $excMat beyond what nearby sources produced ($excSrc)")
                                    core.reconciliationEngine.flagDropExcess(online, excMat, excAmount, excSrc)
                                }
                            })
                        }
                        if (credited) {
                            val cameBack = if (!finalPickup) {
                                val map = HashMap<Pair<UUID, Material>, Int>()
                                val outer = previousOwner?.let { it to capturedMaterial }
                                if (outer != null && pickedTally.containsKey(outer)) map[outer] = consumed
                                if (nestedPerCopy.isNotEmpty()) {
                                    val oneTally = core.tally(core.singleCopy(originalStack ?: item))
                                    for ((key, n) in oneTally) {
                                        if (key.second == capturedMaterial && outerTracked) continue
                                        map.merge(key, OwnershipManager.safeMultiply(n, consumed), Int::plus)
                                    }
                                }
                                map
                            } else pickedTally.toMutableMap()
                            // Already alerted about, so the copies are not reported as coming out of storage too.
                            if (copiedAmount > 0) previousOwner?.let { owner ->
                                cameBack.computeIfPresent(owner to capturedMaterial) { _, n -> (n - copiedAmount).takeIf { it > 0 } }
                            }
                            core.stockBack(capturedPlayerId, cameBack, core.locationLabel(pickupLoc))
                        }
                        if (credited && checkAfterCredit && player.isOnline) core.reconciliationEngine.reconcileAsync(player)
                    }
                }

                val needOuterRetag = partial && outerTracked && previousOwner != capturedPlayerId && creditAmount > 0 && !outerUntrusted
                val needNestedRetag = partial && contentsToCredit.isNotEmpty()
                if (needOuterRetag || needNestedRetag) {
                    handedOff = true
                    core.scheduler.runForEntity(
                        player,
                        Runnable {
                            val retaggedOuter = if (needOuterRetag) {
                                val kind = if (previousOwner == null) LedgerFlowCore.RetagKind.UNMARKED else LedgerFlowCore.RetagKind.FOREIGN
                                runCatching { core.retagTaken(player, capturedMaterial, creditAmount, kind = kind).retagged }
                                    .onFailure { core.logger.warning("[Ledger] partial pickup retag failed: ${it.message}") }
                                    .getOrDefault(0)
                            } else if (outerUntrusted) 0 else creditAmount
                            val retaggedNested = if (needNestedRetag) {
                                contentsToCredit.mapValues { (mat, count) ->
                                    val own = minOf(count, OwnershipManager.safeMultiply(nestedOwnPerCopy[mat] ?: 0, consumed))
                                    runCatching { own + core.retagTaken(player, mat, count - own, nestedOnly = true).retagged }
                                        .onFailure { core.logger.warning("[Ledger] partial nested pickup retag failed: ${it.message}") }
                                        .getOrDefault(0)
                                }
                            } else null
                            finalizePickup(retaggedOuter, retaggedNested)
                        },
                        onRetired = Runnable { finalizePickup(if (needOuterRetag || outerUntrusted) 0 else creditAmount, if (needNestedRetag) emptyMap() else null) },
                    )
                } else {
                    handedOff = true
                    finalizePickup(if (outerUntrusted) 0 else creditAmount, null)
                }

                if (othersNearbyAtEvent) {
                    val pattern = core.witnessManager.hasSuspiciousPattern(capturedPlayerId)
                    if (pattern.suspicious) {
                        core.logger.fine("[PoW] Pattern signal for $capturedPlayerName: ${pattern.reason}")
                        core.reconciliationEngine.flagWitnessPattern(capturedPlayerId)
                    }
                }
            } finally {
                if (!handedOff) core.settle.end(capturedPlayerId)
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDeath(event: EntityDeathEvent) {
        if ((event as? org.bukkit.event.Cancellable)?.isCancelled == true) return
        if (event is PlayerDeathEvent && event.keepInventory && event.drops.isEmpty()) return
        val dead = event.entity
        val killer = dead.killer?.uniqueId
        val loc = dead.location
        val sourceContext = if (dead is Player) "PLAYER_DEATH" else "MOB_DEATH:${dead.type.name}"
        for (drop in event.drops) {
            core.authorizeItemAndContents(drop, loc, killer, sourceContext, ExpectedDropRegistry.DropSourceCategory.MOB_OR_PLAYER_DEATH)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onLootGenerate(event: LootGenerateEvent) {
        // Container loot never hits the ground; it is tracked when clicked out or broken.
        if (event.inventoryHolder != null) return
        val loc = event.entity?.location ?: return
        val tableKey = runCatching { event.lootTable.key.key }.getOrNull()
        val sourceContext = if (!tableKey.isNullOrBlank()) "LOOT_TABLE:$tableKey" else "LOOT_TABLE"
        for (item in event.loot) {
            if (item == null || item.type.isAir) continue
            core.authorizeItemAndContents(item, loc, null, sourceContext, ExpectedDropRegistry.DropSourceCategory.WORLD_LOOT)
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        val item = event.itemDrop.itemStack
        val outerTracked = core.isTracked(item.type)
        val contents = core.containedTracked(item)
        if (!outerTracked && contents.isEmpty()) return
        core.dropRegistry.recordThrown(event.itemDrop.uniqueId, item.amount)
        val dropTally = core.tally(item)
        val playerId = player.uniqueId
        val counts = core.markCountsOf(item, playerId)
        for (window in core.windowsOf(playerId)) {
            for ((m, c) in counts) {
                if (!window.acceptsMaterial(m)) continue
                window.adjust.merge(m, StationAccounting.dropAdjustment(c), MarkCounts::plus)
            }
            for ((k, n) in dropTally) {
                if (!window.acceptsMaterial(k.second)) continue
                window.ownerAdjust.merge(k, -n, Int::plus)
            }
        }
        core.stockOut(dropTally)
        core.appendDebits(
            playerId, LedgerAction.DROP, item.type, core.ownByMaterial(dropTally, playerId),
            LedgerMetadata.fromLocation(event.itemDrop.location),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onGameModeChange(event: PlayerGameModeChangeEvent) {
        val player = event.player
        val playerId = player.uniqueId
        if (event.newGameMode == GameMode.CREATIVE) {
            creativeExitTokens.remove(playerId)
            core.reconciliationEngine.endLeavingCreative(playerId)
            return
        }
        if (player.gameMode != GameMode.CREATIVE) return
        val token = core.reconciliationEngine.beginLeavingCreative(playerId)
        creativeExitTokens[playerId] = token
        core.scheduler.runForEntityLater(
            player,
            2,
            Runnable {
                if (creativeExitTokens[playerId] != token) return@Runnable
                if (!player.isOnline || player.gameMode == GameMode.CREATIVE) {
                    creativeExitTokens.remove(playerId, token)
                    core.reconciliationEngine.endLeavingCreative(playerId, token)
                    return@Runnable
                }
                claimCarried(player)
                val top = player.openInventory.topInventory
                val cursorCount = if (!player.itemOnCursor.type.isAir) 1 else 0
                val personalInputs = core.ownershipManager.personalInputSlots(top)
                val inputCount = personalInputs.count { slot ->
                    top.getItem(slot)?.let { !it.type.isAir } == true
                }
                val outsideCount = cursorCount + inputCount
                if (outsideCount > 0) {
                    val emptyStorage = player.inventory.storageContents.count { it == null || it.type.isAir }
                    if (emptyStorage >= outsideCount) player.closeInventory()
                }
                core.scope.launch {
                    try {
                        core.reconciliationEngine.adoptAfterCreative(player, token)
                    } catch (e: Exception) {
                        core.reconciliationEngine.endLeavingCreative(playerId, token)
                        core.logger.warning("[Ledger] could not reset ${player.name}'s record after creative mode: ${e.message}")
                    } finally {
                        creativeExitTokens.remove(playerId, token)
                    }
                }
            },
            onRetired = Runnable {
                if (creativeExitTokens.remove(playerId, token)) {
                    core.reconciliationEngine.endLeavingCreative(playerId, token)
                }
            },
        )
    }

    /** Everything carried out of creative becomes the player's, leaving forged/unknown marks intact. */
    fun claimCarried(player: Player) {
        val id = player.uniqueId
        fun claimOne(stack: ItemStack): Boolean {
            if (stack.type.isAir) return false
            var changed = false
            if (core.isTracked(stack.type)) {
                val mark = core.ownershipManager.readMark(stack)
                when {
                    mark.state == OwnershipManager.MarkState.FORGED -> core.ownershipManager.reportForged(id, mark, stack)
                    mark.state == OwnershipManager.MarkState.OTHER_KEY || mark.state == OwnershipManager.MarkState.RETIRED_KEY -> {}
                    mark.state == OwnershipManager.MarkState.UNSIGNED && mark.trusted == null -> {}
                    mark.trusted != id -> {
                        core.ownershipManager.setOwner(stack, id)
                        changed = true
                    }
                }
            }
            if (core.mightHoldItems(stack) && core.ownershipManager.retagNested(stack, id, core::isTracked).changed) {
                changed = true
            }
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
        for (slot in core.ownershipManager.personalInputSlots(top)) {
            val stack = top.getItem(slot) ?: continue
            if (claimOne(stack)) top.setItem(slot, stack)
        }
    }

    /** Flush pending windows before death drops and snapshot Curse of Vanishing and initial drops. */
    @EventHandler(priority = EventPriority.LOW)
    fun onPlayerDeathPre(event: PlayerDeathEvent) {
        val player = event.entity
        if (core.shouldSkip(player)) return
        core.flushAllPending(player, fromQuit = false)
        if (event.keepInventory) return
        val vanishing = HashMap<Pair<UUID, Material>, Int>()
        fun checkStack(stack: ItemStack?) {
            if (stack == null || stack.type.isAir || !InventoryFlowHelper.hasVanishingCurse(stack)) return
            for ((k, n) in core.tally(stack)) vanishing.merge(k, n, Int::plus)
        }
        player.inventory.contents.forEach(::checkStack)
        checkStack(player.itemOnCursor)
        val initialDrops = HashMap<Pair<UUID, Material>, Int>()
        for (drop in event.drops) {
            for ((k, n) in core.tally(drop)) initialDrops.merge(k, n, Int::plus)
        }
        pendingDeathSnapshots[player.uniqueId] = DeathSnapshot(vanishing, initialDrops)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerDeath(event: PlayerDeathEvent) {
        val player = event.entity
        val snapshot = pendingDeathSnapshots.remove(player.uniqueId)
        if (core.shouldSkip(player)) return
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = "DEATH_DROP")
        if (event.keepInventory) {
            for (drop in event.drops) {
                val dropTally = core.tally(drop)
                core.stockOut(dropTally)
                core.appendDebits(player.uniqueId, LedgerAction.DROP, drop.type, core.ownByMaterial(dropTally, player.uniqueId), meta)
            }
            return
        }
        val finalDrops = HashMap<Pair<UUID, Material>, Int>()
        for (drop in event.drops) {
            val dropTally = core.tally(drop)
            for ((k, n) in dropTally) finalDrops.merge(k, n, Int::plus)
            core.stockOut(dropTally)
            core.appendDebits(player.uniqueId, LedgerAction.DROP, drop.type, core.ownByMaterial(dropTally, player.uniqueId), meta)
        }
        if (snapshot == null) return
        val keptTally = HashMap<Pair<UUID, Material>, Int>()
        @Suppress("UNCHECKED_CAST")
        val kept = deathItemsToKeepMethod?.let { runCatching { it.invoke(event) as? List<ItemStack> }.getOrNull() }
        kept?.forEach { stack ->
            for ((k, n) in core.tally(stack)) keptTally.merge(k, n, Int::plus)
        }
        val vanishedLost = subtractTally(snapshot.vanishingTally, keptTally)
        if (vanishedLost.isNotEmpty()) {
            core.appendDebits(
                player.uniqueId, LedgerAction.CONSUME, null, core.ownByMaterial(vanishedLost, player.uniqueId),
                LedgerMetadata.fromLocation(player.location).copy(notes = "VANISHING_CURSE"),
            )
        }
        val graveCleared = subtractTally(subtractTally(snapshot.initialDropTally, finalDrops), keptTally)
        // Another plugin took these: a grave, or a soulbound item handed back on respawn. They come
        // back with the player's own mark and no event to credit, so they stay on their record.
        core.stockOut(graveCleared)
    }

    private fun subtractTally(
        base: Map<Pair<UUID, Material>, Int>,
        sub: Map<Pair<UUID, Material>, Int>,
    ): Map<Pair<UUID, Material>, Int> {
        if (base.isEmpty()) return emptyMap()
        val out = HashMap<Pair<UUID, Material>, Int>()
        for ((k, v) in base) {
            val left = v - (sub[k] ?: 0)
            if (left > 0) out[k] = left
        }
        return out
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onConsume(event: PlayerItemConsumeEvent) {
        val player = event.player
        if (core.shouldSkip(player) || player.gameMode == GameMode.CREATIVE) return
        val item = event.item
        val replacement = consumeReplacementMethod?.let { runCatching { it.invoke(event) as? ItemStack }.getOrNull() }
        val retainedSame = replacement != null && !replacement.type.isAir &&
            replacement.type == item.type && replacement.amount >= 1
        if (!retainedSame && core.isTracked(item.type) && core.ownershipManager.getOwner(item) != null) {
            core.recordWindowLoss(player.uniqueId, item, 1)
            if (core.isOwn(item, player.uniqueId)) core.appendAsync(
                player.uniqueId, LedgerAction.CONSUME, item.type, -1,
                LedgerMetadata.fromLocation(player.location),
            )
        }
        if (replacement != null && !replacement.type.isAir && replacement.type != item.type &&
            core.isTracked(replacement.type) && core.ownershipManager.isClaimable(replacement, player.uniqueId)
        ) {
            core.scheduleSideDiff(
                player = player,
                materials = setOf(replacement.type),
                label = "CONSUME_REMAINDER",
                loc = player.location,
                ceiling = mapOf(replacement.type to replacement.amount),
                isEntity = false,
                trackStock = false,
            )
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onResurrect(event: EntityResurrectEvent) {
        val player = event.entity as? Player
        if (player == null) {
            val eq = event.entity.equipment ?: return
            val totem = event.hand?.let { eq.getItem(it) }
                ?: listOf(eq.itemInMainHand, eq.itemInOffHand).firstOrNull { it.type == Material.TOTEM_OF_UNDYING }
                ?: return
            if (totem.type.isAir) return
            if (core.isTracked(totem.type) || core.containedTracked(totem).isNotEmpty()) {
                core.drawDown(core.tallySingle(totem))
            }
            return
        }
        if (core.shouldSkip(player)) return
        val hand = event.hand ?: return
        val totem = core.heldIn(player, hand) ?: return
        if (!core.isTracked(totem.type) || core.ownershipManager.getOwner(totem) == null) return
        core.recordWindowLoss(player.uniqueId, totem, 1)
        if (core.isOwn(totem, player.uniqueId)) core.appendAsync(
            player.uniqueId, LedgerAction.CONSUME, totem.type, -1,
            LedgerMetadata.fromLocation(player.location).copy(notes = "TOTEM"),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onItemBreak(event: PlayerItemBreakEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        val broken = event.brokenItem
        if (!core.isTracked(broken.type) || core.ownershipManager.getOwner(broken) == null) return
        core.recordWindowLoss(player.uniqueId, broken, 1)
        if (core.isOwn(broken, player.uniqueId)) core.appendAsync(
            player.uniqueId, LedgerAction.DESTROY, broken.type, -1,
            LedgerMetadata.fromLocation(player.location).copy(notes = "BROKE"),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onEntityDropItem(event: EntityDropItemEvent) {
        if (event.entity is Player) return
        val stack = event.itemDrop.itemStack
        if (core.isTracked(stack.type)) {
            core.authorizeEntityDrop(event.itemDrop.uniqueId, stack.type, stack.amount, event.itemDrop.location, null, "ENTITY_DROP:${event.entity.type.name}")
        } else {
            core.authorizeItemAndContents(stack, event.itemDrop.location, null, "ENTITY_DROP:${event.entity.type.name}")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerFish(event: PlayerFishEvent) {
        if (event.state != PlayerFishEvent.State.CAUGHT_FISH) return
        val caught = event.caught as? Item ?: return
        val stack = caught.itemStack
        if (core.isTracked(stack.type)) {
            core.authorizeEntityDrop(caught.uniqueId, stack.type, stack.amount, caught.location, event.player.uniqueId, "FISHING")
        } else {
            core.authorizeItemAndContents(stack, caught.location, event.player.uniqueId, "FISHING")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPiglinBarter(event: PiglinBarterEvent) {
        val input = event.input
        if (core.isTracked(input.type) || core.containedTracked(input).isNotEmpty()) {
            core.drawDown(core.tally(input))
        }
        val loc = event.entity.location
        for (out in event.outcome) {
            if (out == null || out.type.isAir) continue
            core.authorizeItemAndContents(out, loc, null, "PIGLIN_BARTER")
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onProjectileLaunch(event: ProjectileLaunchEvent) {
        val trident = event.entity as? Trident ?: return
        val player = trident.shooter as? Player ?: return
        if (core.shouldSkip(player) || player.gameMode == GameMode.CREATIVE) return
        val stack = trident.item
        if (!core.isTracked(stack.type)) return
        val one = core.singleCopy(stack)
        val oneTally = core.tally(one)
        if (oneTally.isEmpty()) return
        core.recordWindowLoss(player.uniqueId, one, 1)
        core.stockOut(oneTally)
        core.appendDebits(
            player.uniqueId, LedgerAction.DROP, one.type, core.ownByMaterial(oneTally, player.uniqueId),
            LedgerMetadata.fromLocation(trident.location).copy(notes = "TRIDENT_THROW"),
        )
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onPlayerPickupArrow(event: PlayerPickupArrowEvent) {
        val player = event.player
        if (core.shouldSkip(player)) return
        val arrow = event.arrow
        val stack = arrow.item
        if (!core.isTracked(stack.type)) return
        val capturedMaterial = stack.type
        val capturedPlayerId = player.uniqueId
        val capturedPlayerName = player.name
        val arrowUuid = arrow.uniqueId
        val pickupLoc = arrow.location.clone()
        val mark = core.ownershipManager.readMark(stack)
        val previousOwner = mark.trusted
        val oneTally = core.tallySingle(stack)
        val note = if (arrow is Trident) "TRIDENT_PICKUP" else "ARROW_PICKUP"
        val baseMeta = LedgerMetadata.fromLocation(pickupLoc).copy(notes = note).let {
            if (previousOwner != null && previousOwner != capturedPlayerId) it.withRelatedPlayer(previousOwner) else it
        }
        core.settle.begin(capturedPlayerId)
        core.scheduler.runForEntityLater(arrow, 1, Runnable {
            var handedOff = false
            try {
                if (event.isCancelled) return@Runnable
                fun finalizeArrow(credit: Int) {
                    core.scope.launch {
                        var credited = false
                        try {
                            val prev = try {
                                core.ledgerStorage.markEntityPickup(arrowUuid, capturedPlayerId, capturedMaterial, 1)
                            } catch (e: Exception) {
                                core.logger.warning("[Ledger] arrow pickup check failed: ${e.message}")
                                null
                            }
                            if (prev != null) {
                                val nowMs = System.currentTimeMillis()
                                flaggedDupeEntities.entries.removeIf { nowMs - it.value > dupeAlertSuppressMs }
                                if (flaggedDupeEntities.putIfAbsent(arrowUuid, nowMs) == null) {
                                    core.scheduler.runMain(Runnable {
                                        val online = core.plugin.server.getPlayer(capturedPlayerId) ?: return@Runnable
                                        core.logger.severe("[DUPE] $capturedPlayerName picked up projectile $arrowUuid previously consumed by ${prev.playerUuid}")
                                        core.reconciliationEngine.flagEntityDupe(online, capturedMaterial, 1, prev)
                                    })
                                }
                                return@launch
                            }
                            if (credit > 0) {
                                core.ledgerStorage.appendBuilt(capturedPlayerId, LedgerAction.PICKUP, capturedMaterial, credit, baseMeta)
                            }
                            credited = true
                        } finally {
                            core.settle.end(capturedPlayerId)
                        }
                        if (credited) core.stockBack(capturedPlayerId, oneTally, core.locationLabel(pickupLoc))
                    }
                }
                handedOff = true
                if (mark.untrusted) {
                    core.ownershipManager.reportForged(capturedPlayerId, mark, stack)
                    finalizeArrow(0)
                } else if (previousOwner != capturedPlayerId) {
                    core.scheduler.runForEntity(
                        player,
                        Runnable {
                            val kind = if (previousOwner == null) LedgerFlowCore.RetagKind.UNMARKED else LedgerFlowCore.RetagKind.FOREIGN
                            val retagged = runCatching { core.retagTaken(player, capturedMaterial, 1, kind = kind).retagged }.getOrDefault(0)
                            finalizeArrow(retagged)
                        },
                        onRetired = Runnable { finalizeArrow(0) },
                    )
                } else {
                    finalizeArrow(1)
                }
            } finally {
                if (!handedOff) core.settle.end(capturedPlayerId)
            }
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onItemDespawn(event: ItemDespawnEvent) {
        val entity = event.entity
        drawDownGroundItem(entity.itemStack)
        core.dropRegistry.consumePartialState(entity.uniqueId)?.let { state ->
            core.markEntityConsumedAsync(entity.uniqueId, state.firstPlayer, state.material, state.consumed.get())
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onItemDestroyed(event: EntityRemoveEvent) {
        val cause = event.cause
        when (val entity = event.entity) {
            is Item -> {
                val expected = core.groundCopies.clearExpected(entity.uniqueId)
                if (cause == EntityRemoveEvent.Cause.PICKUP && expected != null) {
                    core.machineTook(entity.uniqueId, expected, entity.location)
                }
                if (cause != EntityRemoveEvent.Cause.DEATH && cause != EntityRemoveEvent.Cause.OUT_OF_WORLD) return
                drawDownGroundItem(entity.itemStack)
                core.dropRegistry.consumePartialState(entity.uniqueId)?.let { state ->
                    core.markEntityConsumedAsync(entity.uniqueId, state.firstPlayer, state.material, state.consumed.get())
                }
            }
            is AbstractArrow -> {
                if (cause != EntityRemoveEvent.Cause.DESPAWN &&
                    cause != EntityRemoveEvent.Cause.DEATH &&
                    cause != EntityRemoveEvent.Cause.OUT_OF_WORLD
                ) return
                drawDownGroundItem(entity.item)
            }
            is LivingEntity -> {
                if (entity is Player) return
                if (cause != EntityRemoveEvent.Cause.DESPAWN && cause != EntityRemoveEvent.Cause.OUT_OF_WORLD) return
                val eq = entity.equipment ?: return
                val lost = HashMap<Pair<UUID, Material>, Int>()
                fun addStack(stack: ItemStack?) {
                    if (stack == null || stack.type.isAir) return
                    if (!core.isTracked(stack.type) && core.containedTracked(stack).isEmpty()) return
                    for ((k, n) in core.tally(stack)) lost.merge(k, n, Int::plus)
                }
                addStack(eq.itemInMainHand)
                addStack(eq.itemInOffHand)
                eq.armorContents.forEach(::addStack)
                core.drawDown(lost)
            }
        }
    }

    private fun drawDownGroundItem(stack: ItemStack) {
        if (core.worldStock == null) return
        if (!core.isTracked(stack.type) && core.containedTracked(stack).isEmpty()) return
        val lost = core.tally(stack)
        core.drawDown(lost)
    }
}
