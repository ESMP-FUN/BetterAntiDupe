package com.esmpfun.antidupe.ledger

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertEquals

class SuspicionManagerTest {

    private val player: UUID = UUID.fromString("00000000-0000-0000-0000-000000000002")
    private val day = SuspicionManager.FLOOR_HALF_LIFE_MS

    @Test
    fun `an automatic floor halves after a clean day`() {
        val s = SuspicionManager()
        s.bumpFloor(player, 40.0, now = 0)
        s.decay(now = day - 1)
        assertEquals(40.0, s.floor(player))
        s.decay(now = day)
        assertEquals(20.0, s.floor(player))
        s.decay(now = 2 * day)
        assertEquals(10.0, s.floor(player))
    }

    @Test
    fun `a new detection restarts the clean day`() {
        val s = SuspicionManager()
        s.bumpFloor(player, 40.0, now = 0)
        s.bumpFloor(player, 10.0, now = day - 10)
        s.decay(now = day)
        assertEquals(50.0, s.floor(player))
    }

    @Test
    fun `a confirmed duper stays pinned high`() {
        val s = SuspicionManager()
        s.confirm(player)
        repeat(10) { s.decay(now = (it + 1) * day) }
        assertEquals(SuspicionManager.CONFIRM_FLOOR, s.suspicion(player))
    }

    @Test
    fun `a faded false alarm no longer lowers the threshold`() {
        val s = SuspicionManager()
        s.bumpFloor(player, 50.0, now = 0)
        repeat(12) { s.decay(now = (it + 1) * day) }
        assertEquals(5.0, s.effectiveThreshold(player, 5))
    }

    @Test
    fun `a confirm survives a restart until it is cleared`() {
        val file = java.io.File.createTempFile("confirmed", ".txt").also { it.delete() }
        try {
            val p = java.util.UUID.fromString("00000000-0000-0000-0000-0000000000c1")
            SuspicionManager(confirmedFile = file).confirm(p)
            val restarted = SuspicionManager(confirmedFile = file)
            kotlin.test.assertTrue(restarted.suspicion(p) >= SuspicionManager.CONFIRM_FLOOR)
            restarted.clear(p)
            kotlin.test.assertEquals(0.0, SuspicionManager(confirmedFile = file).suspicion(p))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `decay preserves repeat window and handles multi-day floor halving`() {
        val s = SuspicionManager()
        s.addHeat(player, 2.0, now = 1_000L)
        assertEquals(0.0, s.suspicion(player))
        // Decay inside the 60s repeat window must not drop lastSignal.
        s.decay(now = 30_000L)
        s.addHeat(player, 2.0, now = 40_000L)
        assertEquals(2.0, s.suspicion(player))

        s.bumpFloor(player, 40.0, now = 100_000L)
        // Jumping 3 days in a single decay call halves 40 -> 20 -> 10 -> 5.
        s.decay(now = 100_000L + 3 * day)
        assertEquals(5.0, s.floor(player))

        s.confirm(player)
        assertEquals(SuspicionManager.CONFIRM_FLOOR, s.floor(player))
    }

    @Test
    fun `verdict TTL expires immediately in suspicion and floor and hydration migrates legacy entries`() {
        val file = java.io.File.createTempFile("legacy-confirmed", ".txt").also { it.delete() }
        try {
            val legacyId = UUID.fromString("00000000-0000-0000-0000-0000000000d1")
            val persistedId = UUID.fromString("00000000-0000-0000-0000-0000000000d2")
            file.writeText("$legacyId\n")
            val manager = SuspicionManager(confirmedFile = file)
            val now = 1_000_000L

            val toMigrate = manager.hydrate(
                listOf(
                    SuspicionRecord(
                        playerId = persistedId,
                        floor = 10.0,
                        lastFloorBump = now,
                        confirmed = true,
                        confirmedBy = "Mod",
                        confirmedAt = now,
                        expiresAt = now + 5_000L,
                        reason = "proof"
                    )
                ),
                now = now
            )
            assertEquals(listOf(legacyId), toMigrate.map { it.playerId })
            assertEquals(SuspicionManager.CONFIRM_FLOOR, manager.suspicion(persistedId, now = now))
            assertEquals(SuspicionManager.CONFIRM_FLOOR, manager.floor(persistedId, now = now))

            // Expired verdict stops pinning immediately even before decay() runs.
            assertEquals(10.0, manager.suspicion(persistedId, now = now + 5_000L))
            assertEquals(10.0, manager.floor(persistedId, now = now + 5_000L))

            // Remote update and clear propagate state cleanly.
            manager.applyRemoteUpdate(
                SuspicionRecord(player, floor = 30.0, lastFloorBump = now, confirmed = true, confirmedBy = "NodeB", confirmedAt = now, reason = "net"),
                now = now
            )
            assertEquals("NodeB", manager.recordOf(player, now = now)?.confirmedBy)
            manager.applyRemoteClear(player)
            assertEquals(0.0, manager.suspicion(player, now = now))
        } finally {
            file.delete()
        }
    }

    @Test
    fun `a verdict cleared on another server while this one was off stays cleared`() {
        val file = java.io.File.createTempFile("confirmed", ".txt")
        try {
            val id = UUID.randomUUID()
            file.writeText("$id\n")
            val first = SuspicionManager(confirmedFile = file)
            assertEquals(listOf(id), first.hydrate(emptyList(), database = "Redis").map { it.playerId })

            val saveFailed = SuspicionManager(confirmedFile = file)
            assertEquals(1, saveFailed.hydrate(emptyList(), database = "Redis").size, "import runs again until it is saved")
            saveFailed.importFinished("Redis")

            val loadFailed = SuspicionManager(confirmedFile = file)
            loadFailed.confirm(id, "Mod", "again")

            val restarted = SuspicionManager(confirmedFile = file)
            assertTrue(restarted.hydrate(emptyList(), database = "Redis").isEmpty())
            assertEquals(0.0, restarted.suspicion(id))
            assertTrue(id.toString() !in file.readText())
        } finally {
            file.delete()
        }
    }

    @Test
    fun `the file is imported again after a move to another database and kept for memory storage`() {
        val file = java.io.File.createTempFile("confirmed", ".txt")
        try {
            val id = UUID.randomUUID()
            file.writeText("$id\n")
            SuspicionManager(confirmedFile = file).apply {
                hydrate(emptyList(), database = "SQLite")
                importFinished("SQLite")
            }
            assertEquals(1, SuspicionManager(confirmedFile = file).hydrate(emptyList(), database = "Redis").size)
            repeat(2) {
                val memory = SuspicionManager(confirmedFile = file)
                memory.hydrate(emptyList(), database = null)
                assertEquals(SuspicionManager.CONFIRM_FLOOR, memory.suspicion(id))
            }
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an ended verdict does not come back as a permanent one`() {
        val file = java.io.File.createTempFile("confirmed", ".txt")
        try {
            val id = UUID.randomUUID()
            file.writeText("$id\n")
            val now = 1_000_000L
            val manager = SuspicionManager(confirmedFile = file)
            val toMigrate = manager.hydrate(
                listOf(SuspicionRecord(id, 0.0, 0L, confirmed = true, confirmedBy = "Mod", confirmedAt = 1L, expiresAt = now - 1, reason = "old")),
                now = now
            )
            assertTrue(toMigrate.isEmpty())
            assertEquals(0.0, manager.suspicion(id, now))
            assertEquals("", file.readText())

            manager.confirm(id, "Mod", "first", ttlMs = 10L, now = now)
            manager.confirm(id, "Mod", null, ttlMs = 1_000L, now = now + 100L)
            assertNull(manager.recordOf(id, now + 100L)?.reason, "the reason of the ended verdict must not carry over")
        } finally {
            file.delete()
        }
    }

    @Test
    fun `an update from a server that never heard of a verdict does not lift it`() {
        val now = 1_000_000L
        val s = SuspicionManager()
        s.confirm(player, "Mod", "proof", ttlMs = 5_000L, now = now)
        val unaware = SuspicionRecord(player, floor = 25.0, lastFloorBump = now)
        s.applyRemoteUpdate(unaware, now = now + 1)
        assertEquals("proof", s.recordOf(player, now + 1)?.reason)
        assertEquals(25.0, s.recordOf(player, now + 1)?.floor)

        s.applyRemoteUpdate(unaware, now = now + 5_000L)
        assertEquals(false, s.recordOf(player, now + 5_000L)?.confirmed)

        s.confirm(player, "Mod", now = now + 6_000L)
        s.applyRemoteClear(player)
        assertNull(s.recordOf(player, now + 6_000L))
    }

    @Test
    fun `a score that wears off is not reported as cleared by staff`() {
        val deleted = mutableListOf<UUID>()
        val faded = mutableListOf<UUID>()
        val s = SuspicionManager(onDelete = { deleted.add(it) }, onFade = { faded.add(it) })
        s.bumpFloor(player, 1.0, now = 0)
        s.decay(now = 3 * day)
        assertEquals(listOf(player), faded)
        assertTrue(deleted.isEmpty())
        s.confirm(player)
        s.clear(player)
        assertEquals(listOf(player), deleted)
    }
}
