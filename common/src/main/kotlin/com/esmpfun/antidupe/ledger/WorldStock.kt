package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger

/**
 * Per owner and material, how many tagged items are outside every player inventory: in
 * containers, frames, pots or on the ground. Items only leave inventories and come back, so the
 * count can never honestly go below zero. When it does, more of that owner's items came out of
 * storage than ever went in, which is a dupe made outside anyone's inventory, where the
 * per-player ledger cannot see it.
 */
class WorldStock(
    private val storage: LedgerStorage,
    private val threshold: (Material) -> Int,
    private val logger: Logger,
    private val onDeficit: (actor: UUID, owner: UUID, material: Material, deficit: Int, where: String?) -> Unit
) {
    /** False until existing history has been counted once; before that a deficit is history we could not see. */
    @Volatile var ready = false

    private val opMutex = Mutex()

    suspend fun out(tally: Map<Pair<UUID, Material>, Int>) = opMutex.withLock {
        outUnlocked(tally)
    }

    private suspend fun outUnlocked(tally: Map<Pair<UUID, Material>, Int>) {
        for ((key, amount) in tally) {
            if (amount > 0) storage.adjustWorldStock(key.first, key.second, amount)
        }
    }

    /**
     * Takes up to [amount] of [owner]'s stored [material] off the count without raising an alert,
     * for items that left storage some way that was not seen. Returns how many were stored.
     */
    suspend fun drawDown(owner: UUID, material: Material, amount: Int): Int = opMutex.withLock {
        if (amount <= 0) return@withLock 0
        storage.drawDownWorldStock(owner, material, amount)
    }

    /** [actor] took or picked up these, keyed by whose tag they carried. */
    suspend fun back(actor: UUID, tally: Map<Pair<UUID, Material>, Int>, where: String?) = opMutex.withLock {
        backUnlocked(actor, tally, where)
    }

    private suspend fun backUnlocked(actor: UUID, tally: Map<Pair<UUID, Material>, Int>, where: String?) {
        for ((key, amount) in tally) {
            if (amount <= 0) continue
            val (owner, material) = key
            val deficit = storage.consumeWorldStock(owner, material, amount, threshold(material).coerceAtLeast(1), ready)
            if (deficit > 0) {
                onDeficit(actor, owner, material, deficit, where)
            }
        }
    }

    /** Applies [outTally] followed immediately by [backTally] under one lock hold. */
    suspend fun applySettle(
        actor: UUID,
        outTally: Map<Pair<UUID, Material>, Int>,
        backTally: Map<Pair<UUID, Material>, Int>,
        where: String?
    ) = opMutex.withLock {
        if (outTally.isNotEmpty()) outUnlocked(outTally)
        if (backTally.isNotEmpty()) backUnlocked(actor, backTally, where)
    }

    /**
     * Counts what the existing history already put away, once per storage. Errs high: without tag
     * data, a put is assumed to be the putter's own items, and pickups of freshly mined or looted
     * items are left out, so an old dupe can be missed but no honest take reads as one.
     */
    suspend fun seedIfNeeded(
        players: Set<UUID>,
        cutoffMs: Long = Long.MAX_VALUE,
        pollDelayMs: Long = 2_000L,
        maxWaitAttempts: Int = 180
    ) {
        var waits = 0
        while (true) {
            when (storage.tryClaimWorldStockSeed()) {
                SeedClaim.ALREADY_DONE -> {
                    ready = true
                    return
                }
                SeedClaim.IN_PROGRESS -> {
                    waits++
                    if (waits >= maxWaitAttempts) {
                        logger.warning("[Ledger] Another server is still counting stored items from history; storage dupe alerts will stay off until the next check.")
                        return
                    }
                    delay(pollDelayMs)
                }
                SeedClaim.CLAIMED -> {
                    try {
                        val totals = HashMap<Pair<UUID, Material>, Int>()
                        var processed = 0
                        for (player in players) {
                            if (processed > 0 && processed % 25 == 0) {
                                storage.renewWorldStockSeedLease()
                            }
                            var offset = 0L
                            while (true) {
                                val page = storage.getPlayerEntriesAscending(player, limit = PAGE, offset = offset)
                                if (page.isEmpty()) break
                                for (entry in page) {
                                    if (entry.timestamp < cutoffMs) accumulate(entry, totals)
                                }
                                offset += page.size
                            }
                            processed++
                        }
                        var seeded = 0
                        opMutex.withLock {
                            for ((key, amount) in totals) {
                                if (amount <= 0) continue
                                storage.adjustWorldStock(key.first, key.second, amount)
                                seeded++
                            }
                            storage.completeWorldStockSeed()
                        }
                        logger.info("[Ledger] Counted items already stored away from existing history ($seeded owner and item pairs)")
                        ready = true
                        return
                    } catch (e: Throwable) {
                        runCatching { storage.releaseWorldStockSeedLease() }
                        throw e
                    }
                }
            }
        }
    }

    companion object {
        /** Claims the one-time history count for every server sharing the storage. */
        val SEED_MARKER: UUID = UUID(0L, 0L)
        private const val PAGE = 500L
        private val FRESH_SOURCES = listOf("MINE:", "MOB_DEATH:", "LOOT_TABLE")

        internal fun accumulate(entry: LedgerEntry, totals: MutableMap<Pair<UUID, Material>, Int>) {
            val notes = entry.metadata.notes ?: ""
            when (entry.action) {
                LedgerAction.CONTAINER_PUT, LedgerAction.ENTITY_PUT, LedgerAction.FRAME_PUT, LedgerAction.DROP ->
                    if (entry.quantity < 0) totals.merge(entry.player to entry.material, -entry.quantity, Int::plus)
                LedgerAction.PLACE ->
                    if (entry.quantity < 0 && "CONTENTS_OF" in notes) {
                        totals.merge(entry.player to entry.material, -entry.quantity, Int::plus)
                    }
                LedgerAction.CONTAINER_TAKE, LedgerAction.ENTITY_TAKE -> {
                    val owner = entry.metadata.relatedPlayer ?: entry.player
                    if (entry.quantity > 0) totals.merge(owner to entry.material, -entry.quantity, Int::plus)
                }
                LedgerAction.PICKUP -> {
                    if (FRESH_SOURCES.any { it in notes }) return
                    val owner = entry.metadata.relatedPlayer ?: entry.player
                    if (entry.quantity > 0) totals.merge(owner to entry.material, -entry.quantity, Int::plus)
                }
                else -> {}
            }
        }
    }
}

/**
 * Runs enqueued suspend tasks strictly in FIFO order on [scope], spawning a drain coroutine only
 * while work is pending so shutdown never waits on an idle actor loop.
 */
internal class SerialQueue(private val scope: CoroutineScope) {
    private val pending = ConcurrentLinkedQueue<suspend () -> Unit>()
    private val running = AtomicInteger(0)

    fun enqueue(task: suspend () -> Unit) {
        pending.add(task)
        if (running.compareAndSet(0, 1)) {
            startDrain()
        }
    }

    private fun startDrain() {
        scope.launch {
            var released = false
            try {
                while (true) {
                    val next = pending.poll()
                    if (next == null) {
                        running.set(0)
                        if (pending.isNotEmpty() && running.compareAndSet(0, 1)) continue
                        released = true
                        break
                    }
                    try {
                        next()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        // Task implementations handle and log their own errors.
                    }
                }
            } finally {
                // After a normal end another drain may already own the flag, so leave it alone.
                if (!released) {
                    running.set(0)
                    if (pending.isNotEmpty() && running.compareAndSet(0, 1)) startDrain()
                }
            }
        }
    }
}
