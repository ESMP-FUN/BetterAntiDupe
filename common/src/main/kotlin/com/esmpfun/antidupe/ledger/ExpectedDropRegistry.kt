package com.esmpfun.antidupe.ledger

import org.bukkit.Location
import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger

/**
 * Tracks authorized world drops, item merges, active pickup receipts, and partial pickup entity
 * consumption safely across concurrent region threads and async maintenance.
 */
internal class ExpectedDropRegistry(
    private val dropMatchRadius: Double = 24.0,
    private val dropWindowMs: Long = 300_000L,
    private val maxDropsPerChunk: Int = 512,
    private val maxTrackedEntities: Int = 16_384,
) {
    private val dropMatchRadiusSq = dropMatchRadius * dropMatchRadius
    private val dropChunkRadius = Math.ceil(dropMatchRadius / 16.0).toInt()

    data class ExpectedDrop(
        val material: Material,
        val expectedAmount: Int,
        val worldName: String,
        val x: Double,
        val y: Double,
        val z: Double,
        val sourcePlayer: UUID?,
        val sourceContext: String?,
        val createdAt: Long,
        val expiresAt: Long,
        val matchedAmount: AtomicInteger = AtomicInteger(0),
    ) {
        val remaining: Int get() = (expectedAmount - matchedAmount.get()).coerceAtLeast(0)

        /** Atomically claims up to [want] items from this drop, returning the amount claimed. */
        fun tryConsume(want: Int): Int {
            if (want <= 0) return 0
            while (true) {
                val cur = matchedAmount.get()
                val avail = expectedAmount - cur
                if (avail <= 0) return 0
                val take = minOf(avail, want)
                if (matchedAmount.compareAndSet(cur, cur + take)) return take
            }
        }
    }

    data class DropMatch(val excess: Int, val sourceContexts: List<String>) {
        val sourceContext: String?
            get() {
                if (sourceContexts.isEmpty()) return null
                val shown = sourceContexts.take(3).joinToString(", ")
                val extra = sourceContexts.size - 3
                return if (extra > 0) "$shown (+$extra more)" else shown
            }
    }

    data class ThrownEntry(val amount: AtomicInteger, @Volatile var seenAt: Long)

    data class PartialPickupState(
        val initialAmount: Int,
        val consumed: AtomicInteger,
        val material: Material,
        val firstPlayer: UUID,
        val seenAt: Long,
    )

    data class PartialPickupOutcome(val exceededInitial: Boolean, val state: PartialPickupState)

    private data class Candidate(val deque: ConcurrentLinkedDeque<ExpectedDrop>, val drop: ExpectedDrop, val distSq: Double)

    private val authorizedDrops = ConcurrentHashMap<String, ConcurrentLinkedDeque<ExpectedDrop>>()
    private val thrownQuantities = ConcurrentHashMap<UUID, ThrownEntry>()
    private val partialEntityConsumed = ConcurrentHashMap<UUID, PartialPickupState>()
    private val pendingReceipts = ConcurrentHashMap<UUID, MutableSet<PickupReceipt>>()

    private fun chunkKey(worldName: String, blockX: Int, blockZ: Int): String =
        "$worldName:${blockX shr 4}:${blockZ shr 4}"

    fun authorizeDrop(
        material: Material,
        amount: Int,
        loc: Location,
        sourcePlayer: UUID?,
        sourceContext: String? = null,
        now: Long = System.currentTimeMillis(),
    ) {
        val world = loc.world ?: return
        authorizeDrop(material, amount, world.name, loc.x, loc.y, loc.z, sourcePlayer, sourceContext, now)
    }

    fun authorizeDrop(
        material: Material,
        amount: Int,
        worldName: String,
        x: Double,
        y: Double,
        z: Double,
        sourcePlayer: UUID?,
        sourceContext: String? = null,
        now: Long = System.currentTimeMillis(),
    ) {
        if (amount <= 0) return
        val key = chunkKey(worldName, Math.floor(x).toInt(), Math.floor(z).toInt())
        val drop = ExpectedDrop(
            material = material,
            expectedAmount = amount,
            worldName = worldName,
            x = x,
            y = y,
            z = z,
            sourcePlayer = sourcePlayer,
            sourceContext = sourceContext,
            createdAt = now,
            expiresAt = now + dropWindowMs,
        )
        authorizedDrops.compute(key) { _, existing ->
            val deque = existing ?: ConcurrentLinkedDeque()
            // Pop a bounded handful of stale entries from the head instead of rescanning the whole deque.
            var popped = 0
            while (popped < HEAD_POP_LIMIT) {
                val head = deque.peekFirst() ?: break
                if (head.expiresAt < now || head.remaining <= 0) {
                    deque.pollFirst()
                    popped++
                } else {
                    break
                }
            }
            while (deque.size >= maxDropsPerChunk) {
                deque.pollFirst() ?: break
            }
            deque.addLast(drop)
            deque
        }
    }

    fun matchPickup(
        material: Material,
        amount: Int,
        loc: Location,
        now: Long = System.currentTimeMillis(),
    ): DropMatch? {
        val world = loc.world ?: return null
        return matchPickup(material, amount, world.name, loc.x, loc.y, loc.z, now)
    }

    fun matchPickup(
        material: Material,
        amount: Int,
        worldName: String,
        x: Double,
        y: Double,
        z: Double,
        now: Long = System.currentTimeMillis(),
    ): DropMatch? {
        if (amount <= 0) return null
        val cx = Math.floor(x).toInt() shr 4
        val cz = Math.floor(z).toInt() shr 4

        val candidates = ArrayList<Candidate>()
        for (dcx in (cx - dropChunkRadius)..(cx + dropChunkRadius)) {
            for (dcz in (cz - dropChunkRadius)..(cz + dropChunkRadius)) {
                val key = "$worldName:$dcx:$dcz"
                val deque = authorizedDrops[key] ?: continue
                for (drop in deque) {
                    if (drop.expiresAt < now || drop.remaining <= 0) {
                        deque.remove(drop)
                        continue
                    }
                    if (drop.material != material) continue
                    val dx = drop.x - x
                    val dy = drop.y - y
                    val dz = drop.z - z
                    val distSq = dx * dx + dy * dy + dz * dz
                    if (distSq > dropMatchRadiusSq) continue
                    candidates.add(Candidate(deque, drop, distSq))
                }
            }
        }
        if (candidates.isEmpty()) return null

        candidates.sortWith(compareBy<Candidate>({ it.distSq }, { -it.drop.createdAt }))
        var remaining = amount
        var matchedAny = false
        val contexts = LinkedHashSet<String>()
        for (c in candidates) {
            if (remaining <= 0) break
            val taken = c.drop.tryConsume(remaining)
            if (taken > 0) {
                matchedAny = true
                remaining -= taken
                c.drop.sourceContext?.let { contexts.add(it) }
                if (c.drop.remaining <= 0) c.deque.remove(c.drop)
            } else if (c.drop.remaining <= 0) {
                c.deque.remove(c.drop)
            }
        }
        if (!matchedAny) return null
        return DropMatch(excess = remaining, sourceContexts = contexts.toList())
    }

    fun pruneAuthorizedDrops(now: Long = System.currentTimeMillis()) {
        for (key in authorizedDrops.keys.toList()) {
            authorizedDrops.computeIfPresent(key) { _, deque ->
                deque.removeIf { it.expiresAt < now || it.remaining <= 0 }
                if (deque.isEmpty()) null else deque
            }
        }
        val entityCutoff = now - dropWindowMs * 2
        thrownQuantities.entries.removeIf { it.value.seenAt < entityCutoff || it.value.amount.get() <= 0 }
        partialEntityConsumed.entries.removeIf { it.value.seenAt < entityCutoff }
    }

    fun chunkCount(): Int = authorizedDrops.size

    fun dropCountInChunk(worldName: String, blockX: Int, blockZ: Int): Int =
        authorizedDrops[chunkKey(worldName, blockX, blockZ)]?.size ?: 0

    fun registerPickupReceipt(entityUuid: UUID, receipt: PickupReceipt) {
        pendingReceipts.compute(entityUuid) { _, existing ->
            (existing ?: ConcurrentHashMap.newKeySet()).also { it.add(receipt) }
        }
    }

    fun unregisterPickupReceipt(entityUuid: UUID, receipt: PickupReceipt) {
        pendingReceipts.computeIfPresent(entityUuid) { _, set ->
            set.remove(receipt)
            if (set.isEmpty()) null else set
        }
    }

    fun recordThrown(entityUuid: UUID, amount: Int, now: Long = System.currentTimeMillis()) {
        if (amount <= 0) return
        if (thrownQuantities.size >= maxTrackedEntities) {
            val cutoff = now - dropWindowMs
            thrownQuantities.entries.removeIf { it.value.seenAt < cutoff || it.value.amount.get() <= 0 }
            if (thrownQuantities.size >= maxTrackedEntities) return
        }
        thrownQuantities.compute(entityUuid) { _, existing ->
            if (existing == null) ThrownEntry(AtomicInteger(amount), now)
            else existing.also { it.amount.addAndGet(amount); it.seenAt = now }
        }
    }

    fun onItemMerge(
        sourceUuid: UUID,
        sourceAmount: Int,
        sourceHasThrower: Boolean,
        targetUuid: UUID,
        targetAmount: Int,
        targetHasThrower: Boolean,
        now: Long = System.currentTimeMillis(),
    ) {
        if (sourceAmount > 0) {
            pendingReceipts[targetUuid]?.forEach { it.recordMerge(sourceAmount) }
        }
        val sourceThrown = thrownQuantities.remove(sourceUuid)?.amount?.get()?.coerceAtLeast(0)
            ?: if (sourceHasThrower) sourceAmount.coerceAtLeast(0) else 0
        val existingTarget = thrownQuantities[targetUuid]
        val targetThrown = existingTarget?.amount?.get()?.coerceAtLeast(0)
            ?: if (targetHasThrower) targetAmount.coerceAtLeast(0) else 0
        val totalThrown = sourceThrown + targetThrown
        if (totalThrown > 0) {
            if (existingTarget != null) {
                existingTarget.amount.set(totalThrown)
                existingTarget.seenAt = now
            } else if (thrownQuantities.size < maxTrackedEntities) {
                thrownQuantities[targetUuid] = ThrownEntry(AtomicInteger(totalThrown), now)
            }
        }
    }

    /** Returns how many items from [consumed] are accounted for as player-thrown drops. */
    fun consumeThrown(entityUuid: UUID, fallbackThrown: Boolean, consumed: Int, finalPickup: Boolean): Int {
        if (consumed <= 0) return 0
        val entry = thrownQuantities[entityUuid]
        if (entry == null) {
            return if (fallbackThrown) consumed else 0
        }
        var taken = 0
        while (true) {
            val cur = entry.amount.get()
            if (cur <= 0) break
            val take = minOf(cur, consumed)
            if (entry.amount.compareAndSet(cur, cur - take)) {
                taken = take
                break
            }
        }
        if (finalPickup || entry.amount.get() <= 0) {
            thrownQuantities.remove(entityUuid, entry)
        }
        return taken
    }

    fun recordPartialPickup(
        entityUuid: UUID,
        initialAmount: Int,
        consumed: Int,
        material: Material,
        player: UUID,
        now: Long = System.currentTimeMillis(),
    ): PartialPickupOutcome {
        val state = partialEntityConsumed.compute(entityUuid) { _, existing ->
            existing ?: PartialPickupState(initialAmount.coerceAtLeast(consumed), AtomicInteger(0), material, player, now)
        }!!
        val total = state.consumed.addAndGet(consumed.coerceAtLeast(0))
        return PartialPickupOutcome(exceededInitial = total > state.initialAmount, state = state)
    }

    fun consumePartialState(entityUuid: UUID): PartialPickupState? = partialEntityConsumed.remove(entityUuid)

    private companion object {
        const val HEAD_POP_LIMIT = 8
    }
}
