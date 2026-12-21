package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.util.AtomicYamlWriter
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.logging.Logger

/**
 * Saved tour progress in `setup-state.yml` (not config.yml, so no comments to keep):
 * whether the tour was touched or finished, the reminder counters, and each admin's
 * paused step so `/adp setup continue` works across restarts.
 */
class SetupState(
    private val dataFolder: File,
    private val logger: Logger? = null,
    private val asyncWrites: Boolean = false
) {

    private val lock = Any()
    private val file = File(dataFolder, FILE_NAME)
    private val cfg = YamlConfiguration().apply {
        if (file.exists()) {
            try {
                load(file)
            } catch (e: Exception) {
                logger?.warning(
                    "[Setup] Could not read $FILE_NAME (${e.message}); backing it up to $FILE_NAME.corrupt and starting fresh."
                )
                runCatching {
                    Files.copy(
                        file.toPath(),
                        File(dataFolder, "$FILE_NAME.corrupt").toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }.onFailure { copyErr ->
                    logger?.warning("[Setup] Could not back up broken $FILE_NAME: ${copyErr.message}")
                }
            }
        }
    }

    private val writer: ExecutorService? = if (asyncWrites) {
        Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "BetterAntiDupe-SetupStateWriter").apply { isDaemon = true }
        }
    } else null

    /** Once true (the tour was opened), the first-time reminders stop for good. */
    var touched: Boolean
        get() = synchronized(lock) { cfg.getBoolean("touched", false) }
        set(v) = synchronized(lock) {
            if (cfg.getBoolean("touched", false) == v) return
            cfg.set("touched", v)
            scheduleSave()
        }

    var reminderCount: Int
        get() = synchronized(lock) { cfg.getInt("reminder.count", 0) }
        set(v) = synchronized(lock) {
            if (cfg.getInt("reminder.count", 0) == v) return
            cfg.set("reminder.count", v)
            scheduleSave()
        }

    var lastReminderEpoch: Long
        get() = synchronized(lock) { cfg.getLong("reminder.last-epoch", 0L) }
        set(v) = synchronized(lock) {
            if (cfg.getLong("reminder.last-epoch", 0L) == v) return
            cfg.set("reminder.last-epoch", v)
            scheduleSave()
        }

    var completed: Boolean
        get() = synchronized(lock) { cfg.getBoolean("completed", false) }
        set(v) = synchronized(lock) {
            if (cfg.getBoolean("completed", false) == v) return
            cfg.set("completed", v)
            scheduleSave()
        }

    var dismissed: Boolean
        get() = synchronized(lock) { cfg.getBoolean("dismissed", false) }
        set(v) = synchronized(lock) {
            if (cfg.getBoolean("dismissed", false) == v) return
            cfg.set("dismissed", v)
            scheduleSave()
        }

    /** When set (epoch ms), one "you started but didn't finish" nudge is due after it. 0 = none. */
    var followUpEpoch: Long
        get() = synchronized(lock) { cfg.getLong("follow-up-epoch", 0L) }
        set(v) = synchronized(lock) {
            if (cfg.getLong("follow-up-epoch", 0L) == v) return
            cfg.set("follow-up-epoch", v)
            scheduleSave()
        }

    var followUpShown: Boolean
        get() = synchronized(lock) { cfg.getBoolean("follow-up-shown", false) }
        set(v) = synchronized(lock) {
            if (cfg.getBoolean("follow-up-shown", false) == v) return
            cfg.set("follow-up-shown", v)
            scheduleSave()
        }

    fun pausedIndex(uuid: UUID): Int? = synchronized(lock) {
        if (cfg.contains("paused.$uuid")) cfg.getInt("paused.$uuid") else null
    }

    fun setPaused(uuid: UUID, index: Int) {
        synchronized(lock) {
            if (cfg.contains("paused.$uuid") && cfg.getInt("paused.$uuid") == index) return
            cfg.set("paused.$uuid", index)
            scheduleSave()
        }
    }

    fun clearPaused(uuid: UUID) {
        synchronized(lock) {
            if (!cfg.contains("paused.$uuid")) return
            cfg.set("paused.$uuid", null)
            scheduleSave()
        }
    }

    fun canSendFollowUp(now: Long): Boolean = synchronized(lock) {
        !cfg.getBoolean("completed", false) &&
            !cfg.getBoolean("dismissed", false) &&
            cfg.getBoolean("touched", false) &&
            !cfg.getBoolean("follow-up-shown", false) &&
            cfg.getLong("follow-up-epoch", 0L).let { it != 0L && now >= it }
    }

    fun canSendWeeklyReminder(now: Long, weekMs: Long, maxReminders: Int): Boolean = synchronized(lock) {
        !cfg.getBoolean("completed", false) &&
            !cfg.getBoolean("dismissed", false) &&
            !cfg.getBoolean("touched", false) &&
            cfg.getInt("reminder.count", 0) < maxReminders &&
            now - cfg.getLong("reminder.last-epoch", 0L) >= weekMs
    }

    fun tryClaimFollowUp(now: Long): Boolean = synchronized(lock) {
        if (cfg.getBoolean("completed", false) ||
            cfg.getBoolean("dismissed", false) ||
            !cfg.getBoolean("touched", false) ||
            cfg.getBoolean("follow-up-shown", false)
        ) return false
        val due = cfg.getLong("follow-up-epoch", 0L)
        if (due == 0L || now < due) return false
        cfg.set("follow-up-shown", true)
        scheduleSave()
        true
    }

    fun tryClaimWeeklyReminder(now: Long, weekMs: Long, maxReminders: Int): Boolean = synchronized(lock) {
        if (cfg.getBoolean("completed", false) || cfg.getBoolean("dismissed", false) || cfg.getBoolean("touched", false)) return false
        val count = cfg.getInt("reminder.count", 0)
        if (count >= maxReminders) return false
        if (now - cfg.getLong("reminder.last-epoch", 0L) < weekMs) return false
        cfg.set("reminder.count", count + 1)
        cfg.set("reminder.last-epoch", now)
        scheduleSave()
        true
    }

    fun dismissAll(uuid: UUID) = synchronized(lock) {
        var changed = false
        if (!cfg.getBoolean("dismissed", false)) {
            cfg.set("dismissed", true)
            changed = true
        }
        if (cfg.contains("paused.$uuid")) {
            cfg.set("paused.$uuid", null)
            changed = true
        }
        if (cfg.getLong("follow-up-epoch", 0L) != 0L) {
            cfg.set("follow-up-epoch", 0L)
            changed = true
        }
        if (changed) scheduleSave()
    }

    fun clearPausedAndMarkTouched(uuid: UUID) = synchronized(lock) {
        var changed = false
        if (cfg.contains("paused.$uuid")) {
            cfg.set("paused.$uuid", null)
            changed = true
        }
        if (!cfg.getBoolean("touched", false)) {
            cfg.set("touched", true)
            changed = true
        }
        if (changed) scheduleSave()
    }

    fun markCompletedAndClearPaused(uuid: UUID) = synchronized(lock) {
        var changed = false
        if (!cfg.getBoolean("completed", false)) {
            cfg.set("completed", true)
            changed = true
        }
        if (cfg.contains("paused.$uuid")) {
            cfg.set("paused.$uuid", null)
            changed = true
        }
        if (cfg.getLong("follow-up-epoch", 0L) != 0L) {
            cfg.set("follow-up-epoch", 0L)
            changed = true
        }
        if (changed) scheduleSave()
    }

    fun pauseAndMaybeScheduleFollowUp(uuid: UUID, index: Int, now: Long, weekMs: Long) = synchronized(lock) {
        var changed = false
        if (!cfg.contains("paused.$uuid") || cfg.getInt("paused.$uuid") != index) {
            cfg.set("paused.$uuid", index)
            changed = true
        }
        if (!cfg.getBoolean("completed", false) &&
            !cfg.getBoolean("follow-up-shown", false) &&
            cfg.getLong("follow-up-epoch", 0L) == 0L
        ) {
            cfg.set("follow-up-epoch", now + weekMs)
            changed = true
        }
        if (changed) scheduleSave()
    }

    fun stopAndMaybeScheduleFollowUp(uuid: UUID, now: Long, weekMs: Long, maxReminders: Int) = synchronized(lock) {
        var changed = false
        if (cfg.contains("paused.$uuid")) {
            cfg.set("paused.$uuid", null)
            changed = true
        }
        // Stopped early after the first reminders were used up: one gentle nudge a week from now.
        if (!cfg.getBoolean("completed", false) &&
            !cfg.getBoolean("follow-up-shown", false) &&
            cfg.getInt("reminder.count", 0) >= maxReminders &&
            cfg.getLong("follow-up-epoch", 0L) == 0L
        ) {
            cfg.set("follow-up-epoch", now + weekMs)
            changed = true
        }
        if (changed) scheduleSave()
    }

    private fun scheduleSave() {
        val snapshot = cfg.saveToString()
        val exec = writer
        if (exec != null && !exec.isShutdown) {
            try {
                exec.execute { writeSnapshot(snapshot) }
            } catch (_: Exception) {
                writeSnapshot(snapshot)
            }
        } else {
            writeSnapshot(snapshot)
        }
    }

    private fun writeSnapshot(snapshot: String) {
        try {
            AtomicYamlWriter.writeAtomic(file, snapshot, backup = false, logger = logger)
        } catch (e: Exception) {
            logger?.warning("[Setup] Could not save $FILE_NAME: ${e.message}")
        }
    }

    fun close() {
        val exec = writer ?: return
        exec.shutdown()
        try {
            if (!exec.awaitTermination(2L, TimeUnit.SECONDS)) {
                logger?.warning("[Setup] Timed out waiting to flush $FILE_NAME during shutdown.")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        const val FILE_NAME = "setup-state.yml"
    }
}
