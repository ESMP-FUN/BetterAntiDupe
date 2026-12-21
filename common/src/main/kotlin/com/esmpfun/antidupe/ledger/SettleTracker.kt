package com.esmpfun.antidupe.ledger

import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Tracks, per player, item movements whose ledger entries are not written yet. Each active
 * movement keeps its own start timestamp so one leaked begin expires on its own and can never
 * be revived by later paired movements.
 */
class SettleTracker(
    private val staleAfterMs: Long = 5_000L,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private class State {
        val active = ArrayDeque<Long>()
        @Volatile var version: Long = 0L
        var lastActivity: Long = 0L
    }

    private val states = ConcurrentHashMap<UUID, State>()
    private val versionSeq = AtomicLong(0L)

    private fun evictExpired(state: State, now: Long) {
        while (state.active.isNotEmpty() && now - state.active.peekFirst() >= staleAfterMs) {
            state.active.removeFirst()
        }
    }

    fun begin(player: UUID) {
        val now = clock()
        states.compute(player) { _, existing ->
            val state = existing ?: State()
            evictExpired(state, now)
            state.active.addLast(now)
            state.lastActivity = now
            // Move version after recording the active token so concurrent readers never observe
            // the bumped version without seeing the in-flight movement.
            state.version = versionSeq.incrementAndGet()
            state
        }
    }

    /** Goes up with every movement, monotonic across prunes, so checks detect any interleaving. */
    fun version(player: UUID): Long = states[player]?.version ?: 0L

    fun end(player: UUID) {
        val now = clock()
        states.computeIfPresent(player) { _, state ->
            evictExpired(state, now)
            // Remove the newest token so an older leaked begin at the front expires on schedule
            // instead of being kept alive by later paired calls.
            if (state.active.isNotEmpty()) state.active.removeLast()
            state.lastActivity = now
            state.version = versionSeq.incrementAndGet()
            state
        }
    }

    /** Work older than [staleAfterMs] is ignored, so one missed [end] cannot blind checks for good. */
    fun isSettling(player: UUID): Boolean {
        if (!states.containsKey(player)) return false
        val now = clock()
        var settling = false
        states.computeIfPresent(player) { _, state ->
            evictExpired(state, now)
            settling = state.active.isNotEmpty()
            state
        }
        return settling
    }

    fun prune() {
        val now = clock()
        val idleCutoff = staleAfterMs * 12
        for (player in states.keys.toList()) {
            states.computeIfPresent(player) { _, state ->
                evictExpired(state, now)
                if (state.active.isEmpty() && now - state.lastActivity > idleCutoff) null else state
            }
        }
    }
}
