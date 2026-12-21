package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.AtomicYamlWriter
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The engine behind `/adp setup`, shared by the Dialog and chat tours: each admin's position,
 * an immutable thread-safe snapshot of setup config values for region-thread reads, and
 * comment-preserving atomic writes to `config.yml` followed by [onChanged].
 */
class SetupController(
    private val plugin: JavaPlugin,
    private val scheduler: PlatformScheduler,
    val state: SetupState,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onChanged: () -> Unit,
) {
    // In memory; saved on Pause or quit.
    private val progress = ConcurrentHashMap<UUID, Int>()

    @Volatile
    private var configSnapshot: Map<String, Any?> = captureSnapshot()

    val stepCount: Int get() = SetupCatalog.count
    fun stepAt(index: Int): SetupStep? = SetupCatalog.stepAt(index)
    fun currentIndex(uuid: UUID): Int = progress[uuid] ?: 0
    fun activeIndex(uuid: UUID): Int? = progress[uuid]
    fun hasActiveSession(uuid: UUID): Boolean = progress.containsKey(uuid)

    fun jumpTo(uuid: UUID, index: Int) { progress[uuid] = index.coerceIn(0, SetupCatalog.count - 1) }

    /** Begin (or restart) at the first step; clears any stale pause and ends first-time reminders. */
    fun start(uuid: UUID) {
        progress[uuid] = 0
        state.clearPausedAndMarkTouched(uuid)
    }

    /** Resume from a saved pause (or in-memory active session); returns the step to show (0 if none). */
    fun resume(uuid: UUID): Int {
        val idx = (state.pausedIndex(uuid) ?: progress[uuid] ?: 0).coerceIn(0, SetupCatalog.count - 1)
        progress[uuid] = idx
        state.clearPausedAndMarkTouched(uuid)
        return idx
    }

    fun hasPaused(uuid: UUID): Boolean = state.pausedIndex(uuid) != null

    fun hasResumable(uuid: UUID): Boolean = state.pausedIndex(uuid) != null || progress.containsKey(uuid)

    /** The next step, or null when the tour is done. */
    fun advance(uuid: UUID): Int? {
        val next = currentIndex(uuid) + 1
        if (next >= SetupCatalog.count) {
            complete(uuid)
            return null
        }
        progress[uuid] = next
        return next
    }

    fun back(uuid: UUID): Int {
        val prev = (currentIndex(uuid) - 1).coerceAtLeast(0)
        progress[uuid] = prev
        return prev
    }

    fun pause(uuid: UUID) {
        val idx = currentIndex(uuid)
        progress.remove(uuid)
        state.pauseAndMaybeScheduleFollowUp(uuid, idx, clock(), SetupReminderService.WEEK_MS)
    }

    fun stop(uuid: UUID) {
        progress.remove(uuid)
        state.stopAndMaybeScheduleFollowUp(
            uuid,
            clock(),
            SetupReminderService.WEEK_MS,
            SetupReminderService.MAX_REMINDERS
        )
    }

    fun complete(uuid: UUID) {
        progress.remove(uuid)
        state.markCompletedAndClearPaused(uuid)
    }

    fun markComplete() { state.completed = true }

    fun onPlayerQuit(uuid: UUID) {
        progress.remove(uuid)?.let { idx -> state.setPaused(uuid, idx) }
    }

    fun runForPlayer(player: Player, action: () -> Unit) {
        if (scheduler.isFolia) {
            scheduler.runForEntity(player, Runnable { if (player.isOnline) action() })
        } else {
            if (player.isOnline) action()
        }
    }

    fun refreshConfigSnapshot() {
        configSnapshot = captureSnapshot()
    }

    private fun captureSnapshot(): Map<String, Any?> {
        val cfg = plugin.config
        val keys = SetupCatalog.steps.map { it.configPath } + REMINDER_ENABLED_KEY
        return keys.associateWith { path -> cfg.get(path) }
    }

    val remindersEnabled: Boolean
        get() = (configSnapshot[REMINDER_ENABLED_KEY] as? Boolean) ?: true

    fun applyToggle(
        path: String,
        enabled: Boolean,
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) = apply(path, enabled, onError, onDone)

    fun applyChoice(
        path: String,
        value: Any,
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) = apply(path, value, onError, onDone)

    private fun apply(path: String, value: Any, onError: () -> Unit, onDone: () -> Unit) {
        val work = Runnable {
            try {
                val configFile = File(plugin.dataFolder, "config.yml")
                if (configFile.exists()) {
                    val diskCfg = YamlConfiguration().apply { load(configFile) }
                    diskCfg.set(path, value)
                    AtomicYamlWriter.writeAtomic(
                        configFile,
                        diskCfg.saveToString(),
                        backup = true,
                        logger = plugin.logger
                    )
                } else {
                    plugin.config.set(path, value)
                    AtomicYamlWriter.writeAtomic(
                        configFile,
                        plugin.config.saveToString(),
                        backup = false,
                        logger = plugin.logger
                    )
                }
                plugin.config.set(path, value)
                onChanged()
                refreshConfigSnapshot()
            } catch (e: Exception) {
                plugin.logger.warning("[Setup] Could not save '$path' to config.yml: ${e.message}")
                onError()
                return@Runnable
            }
            onDone()
        }
        if (scheduler.isFolia) scheduler.runMain(work) else work.run()
    }

    fun isEnabled(path: String, default: Boolean): Boolean =
        (configSnapshot[path] as? Boolean) ?: default

    fun currentValue(path: String): Any? = configSnapshot[path]

    fun markTouched() { if (!state.touched) state.touched = true }

    companion object {
        const val REMINDER_ENABLED_KEY = "setup.reminder.enabled"
    }
}
