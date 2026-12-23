package com.esmpfun.antidupe

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LifecycleHelpersTest {

    private class CapturingLogger : Logger("lifecycle-test", null) {
        val records = mutableListOf<LogRecord>()
        init {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { records.add(record) }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    @Test
    fun `legacy migration copies nested files and keeps backup`(@TempDir tempDir: Path) {
        val legacy = tempDir.resolve("AntiDupePro")
        val target = tempDir.resolve("BetterAntiDupe")
        Files.createDirectories(legacy.resolve("sub"))
        Files.writeString(legacy.resolve("config.yml"), "shadow_mode: false\n")
        Files.writeString(legacy.resolve("sub/data.txt"), "hello")

        val log = CapturingLogger()
        assertTrue(LegacyFolderMigration.migrate(target.toFile(), log))
        assertTrue(Files.exists(target.resolve("config.yml")))
        assertEquals("hello", Files.readString(target.resolve("sub/data.txt")))
        assertTrue(Files.exists(legacy.resolve("config.yml")))
    }

    @Test
    fun `legacy migration rejects symlink root and skips nested symlinks`(@TempDir tempDir: Path) {
        val outside = tempDir.resolve("outside")
        Files.createDirectories(outside)
        Files.writeString(outside.resolve("secret.txt"), "top-secret")

        val plugins = tempDir.resolve("plugins")
        Files.createDirectories(plugins)
        val symlinkRoot = plugins.resolve("AntiDupePro")
        val target = plugins.resolve("BetterAntiDupe")
        Files.createSymbolicLink(symlinkRoot, outside)

        val log = CapturingLogger()
        assertFalse(LegacyFolderMigration.migrate(target.toFile(), log))
        assertFalse(Files.exists(target))
        assertTrue(log.records.any { it.level == Level.SEVERE && it.message.contains("symbolic link") })

        // Now test a normal legacy folder containing nested file and cyclic directory symlinks.
        Files.delete(symlinkRoot)
        Files.createDirectories(symlinkRoot)
        Files.writeString(symlinkRoot.resolve("ok.txt"), "ok")
        Files.createSymbolicLink(symlinkRoot.resolve("secret-link.txt"), outside.resolve("secret.txt"))
        Files.createSymbolicLink(symlinkRoot.resolve("loop"), symlinkRoot)

        assertTrue(LegacyFolderMigration.migrate(target.toFile(), log))
        assertEquals("ok", Files.readString(target.resolve("ok.txt")))
        assertFalse(Files.exists(target.resolve("secret-link.txt")))
        assertFalse(Files.exists(target.resolve("loop")))
    }

    @Test
    fun `legacy migration is a noop when target exists or legacy missing`(@TempDir tempDir: Path) {
        val log = CapturingLogger()
        val target = tempDir.resolve("BetterAntiDupe")
        assertTrue(LegacyFolderMigration.migrate(target.toFile(), log))
        assertFalse(Files.exists(target))

        Files.createDirectories(tempDir.resolve("AntiDupePro"))
        Files.createDirectories(target)
        assertTrue(LegacyFolderMigration.migrate(target.toFile(), log))
        assertTrue(log.records.isEmpty())
    }

    @Test
    fun `checkDataFolderUsable reports null for directory and reason for file`(@TempDir tempDir: Path) {
        assertNull(checkDataFolderUsable(tempDir.resolve("writable").toFile()))
        val file = tempDir.resolve("not-a-dir").toFile()
        file.writeText("x")
        val reason = checkDataFolderUsable(file)
        assertNotNull(reason)
        assertTrue(reason.contains("Not a directory"))
    }

    @Test
    fun `unclean shutdown tracker preserves prior crash marker across failed boot`(@TempDir tempDir: Path) {
        val folder = tempDir.toFile()
        val log = CapturingLogger()

        // Run 1 starts cleanly and crashes (no cleanupOnShutdown).
        val run1 = UncleanShutdownTracker(folder, log)
        assertFalse(run1.checkOnStartup(nowMs = 1_000L))
        run1.markStarted()
        assertTrue(run1.markerFile().exists())

        // Run 2 sees the crash marker, fails before markStarted, and shuts down.
        val run2 = UncleanShutdownTracker(folder, log)
        assertTrue(run2.checkOnStartup(nowMs = 2_000L))
        assertTrue(run2.recentlyCrashed(nowMs = 3_000L))
        run2.cleanupOnShutdown()
        assertTrue(run2.markerFile().exists(), "failed boot must preserve prior crash marker")

        // Run 3 still sees the crash marker, finishes cleanly, and deletes it on shutdown.
        val run3 = UncleanShutdownTracker(folder, log)
        assertTrue(run3.checkOnStartup(nowMs = 4_000L))
        run3.markStarted()
        run3.cleanupOnShutdown()
        assertFalse(run3.markerFile().exists())

        // Run 4 starts clean and reports no crash after window expires.
        val run4 = UncleanShutdownTracker(folder, log, crashNoteMinutes = 30L)
        assertFalse(run4.checkOnStartup(nowMs = 5_000L))
        assertFalse(run3.recentlyCrashed(nowMs = 4_000L + 31L * 60_000L))
    }

    @Test
    fun `isCrashEligible skips post-restart origin timestamps`(@TempDir tempDir: Path) {
        val folder = tempDir.toFile()
        val log = CapturingLogger()
        val tracker = UncleanShutdownTracker(folder, log, crashNoteMinutes = 30L)
        tracker.markerFile().writeText("running")
        assertTrue(tracker.checkOnStartup(nowMs = 10_000L))
        assertTrue(tracker.isCrashEligible(originTimestamp = null, nowMs = 11_000L))
        assertTrue(tracker.isCrashEligible(originTimestamp = 9_999L, nowMs = 11_000L))
        assertFalse(tracker.isCrashEligible(originTimestamp = 10_500L, nowMs = 11_000L))
    }

    @Test
    fun `the crash message follows the configured pause`(@TempDir tempDir: Path) {
        fun messageFor(minutes: Long): String {
            val log = CapturingLogger()
            val tracker = UncleanShutdownTracker(tempDir.toFile(), log)
            tracker.markerFile().writeText("running")
            tracker.checkOnStartup()
            assertTrue(log.records.isEmpty())
            tracker.crashNoteMinutes = minutes
            tracker.announceUncleanStart()
            return log.records.single().message
        }
        assertTrue("60 minute" in messageFor(60L))
        assertFalse("nothing is taken away" in messageFor(0L))
    }
}
