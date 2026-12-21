package com.esmpfun.antidupe.setup

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetupStateTest {

    private fun capturingLogger(): Pair<Logger, MutableList<String>> {
        val messages = mutableListOf<String>()
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { synchronized(messages) { messages.add(record.message) } }
                override fun flush() {}
                override fun close() {}
            })
        }
        return logger to messages
    }

    @Test
    fun `corrupt setup-state yml is logged and backed up`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val stateFile = File(dir, SetupState.FILE_NAME)
        stateFile.writeText("reminder: [broken\n", Charsets.UTF_8)

        val (logger, logs) = capturingLogger()
        val state = SetupState(dir, logger)
        assertFalse(state.touched)
        assertTrue(logs.any { it.contains("Could not read") })
        assertTrue(File(dir, "${SetupState.FILE_NAME}.corrupt").exists())
    }

    @Test
    fun `no-op writes skip saving and batched updates persist cleanly`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val (logger, _) = capturingLogger()
        val state = SetupState(dir, logger)
        val file = File(dir, SetupState.FILE_NAME)
        assertFalse(file.exists())

        state.clearPaused(UUID.randomUUID())
        state.touched = false
        assertFalse(file.exists(), "No-op writes should not create the file")

        val admin = UUID.randomUUID()
        val now = 1_000_000_000L
        val week = SetupReminderService.WEEK_MS
        state.pauseAndMaybeScheduleFollowUp(admin, 3, now, week)
        assertEquals(3, state.pausedIndex(admin))
        assertEquals(now + week, state.followUpEpoch)

        state.markCompletedAndClearPaused(admin)
        assertTrue(state.completed)
        assertNull(state.pausedIndex(admin))
        assertEquals(0L, state.followUpEpoch)

        val reloaded = SetupState(dir, logger)
        assertTrue(reloaded.completed)
        assertNull(reloaded.pausedIndex(admin))
    }

    @Test
    fun `tryClaimWeeklyReminder is atomic under concurrent callers`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val state = SetupState(dir)
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val claimed = AtomicInteger(0)
        val now = 10_000_000_000L
        try {
            val futures = (0 until 8).map {
                pool.submit {
                    start.await()
                    if (state.tryClaimWeeklyReminder(now, SetupReminderService.WEEK_MS, SetupReminderService.MAX_REMINDERS)) {
                        claimed.incrementAndGet()
                    }
                }
            }
            start.countDown()
            futures.forEach { it.get() }
            assertEquals(1, claimed.get())
            assertEquals(1, state.reminderCount)
            assertEquals(now, state.lastReminderEpoch)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `stopAndMaybeScheduleFollowUp respects reminder count and asyncWrites flushes on close`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val admin = UUID.randomUUID()
        val now = 5_000_000_000L
        val week = SetupReminderService.WEEK_MS
        val state = SetupState(dir, asyncWrites = true)

        state.reminderCount = 2
        state.stopAndMaybeScheduleFollowUp(admin, now, week, SetupReminderService.MAX_REMINDERS)
        assertEquals(0L, state.followUpEpoch)

        state.reminderCount = 3
        state.stopAndMaybeScheduleFollowUp(admin, now, week, SetupReminderService.MAX_REMINDERS)
        assertEquals(now + week, state.followUpEpoch)
        state.close()

        val reloaded = SetupState(dir)
        assertEquals(3, reloaded.reminderCount)
        assertEquals(now + week, reloaded.followUpEpoch)
    }
}
