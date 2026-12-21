package com.esmpfun.antidupe.ledger

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettleTrackerTest {

    private val player: UUID = UUID.fromString("00000000-0000-0000-0000-000000000004")

    @Test
    fun `settling until every begun movement has ended`() {
        var now = 0L
        val tracker = SettleTracker(staleAfterMs = 5_000, clock = { now })
        assertFalse(tracker.isSettling(player))
        tracker.begin(player)
        tracker.begin(player)
        tracker.end(player)
        assertTrue(tracker.isSettling(player))
        tracker.end(player)
        assertFalse(tracker.isSettling(player))
    }

    @Test
    fun `a movement that never ended stops counting once stale`() {
        var now = 0L
        val tracker = SettleTracker(staleAfterMs = 5_000, clock = { now })
        tracker.begin(player)
        now = 4_999
        assertTrue(tracker.isSettling(player))
        now = 5_000
        assertFalse(tracker.isSettling(player))
    }

    @Test
    fun `the version moves with every movement, finished or not`() {
        val tracker = SettleTracker()
        val before = tracker.version(player)
        tracker.begin(player)
        tracker.end(player)
        assertTrue(tracker.version(player) > before)
        assertFalse(tracker.isSettling(player))
    }

    @Test
    fun `an extra end does not go negative and hide the next movement`() {
        val tracker = SettleTracker()
        tracker.end(player)
        tracker.begin(player)
        tracker.end(player)
        tracker.end(player)
        tracker.begin(player)
        assertTrue(tracker.isSettling(player))
    }

    @Test
    fun `a leaked begin expires even when new paired movements keep arriving`() {
        var now = 0L
        val tracker = SettleTracker(staleAfterMs = 5_000, clock = { now })
        // Leaked begin at t=0.
        tracker.begin(player)
        now = 2_000
        tracker.begin(player)
        tracker.end(player)
        assertTrue(tracker.isSettling(player))
        now = 4_999
        tracker.begin(player)
        tracker.end(player)
        assertTrue(tracker.isSettling(player))
        now = 5_000
        assertFalse(tracker.isSettling(player))
    }

    @Test
    fun `prune keeps versions monotonic across idle evictions`() {
        var now = 0L
        val tracker = SettleTracker(staleAfterMs = 1_000, clock = { now })
        tracker.begin(player)
        tracker.end(player)
        val beforePrune = tracker.version(player)
        now = 20_000
        tracker.prune()
        tracker.begin(player)
        assertTrue(tracker.version(player) > beforePrune)
    }
}
