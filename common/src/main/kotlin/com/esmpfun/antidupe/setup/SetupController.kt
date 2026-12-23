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
 * an immutable thread-safe snapshot of setup config values for region-thread reads, catalog-bound
 * atomic writes to `config.yml` with structured audit logging, and reload via [onChanged].
 */
class SetupController(
    private val plugin: JavaPlugin,
    private val scheduler: PlatformScheduler,
    val state: SetupState,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onChanged: () -> Unit,
    private val onTestAlert: ((Player) -> Unit)? = null,
    private val trackedCountProvider: () -> Int = { 0 },
) {
    // In memory; saved on Pause or quit.
    private val progress = ConcurrentHashMap<UUID, Int>()
    private val changedRestartOnly = ConcurrentHashMap.newKeySet<UUID>()

    @Volatile
    private var configSnapshot: Map<String, Any?> = captureSnapshot()

    val stepCount: Int get() = SetupCatalog.count
    val trackedMaterialCount: Int get() = trackedCountProvider()
    fun stepAt(index: Int): SetupStep? = SetupCatalog.stepAt(index)
    fun currentIndex(uuid: UUID): Int = progress[uuid] ?: 0
    fun activeIndex(uuid: UUID): Int? = progress[uuid]
    fun hasActiveSession(uuid: UUID): Boolean = progress.containsKey(uuid)
    fun needsRestart(uuid: UUID): Boolean = uuid in changedRestartOnly

    fun jumpTo(uuid: UUID, index: Int) { progress[uuid] = index.coerceIn(0, SetupCatalog.count - 1) }

    fun isStepVisible(index: Int): Boolean {
        val step = SetupCatalog.stepAt(index) ?: return false
        val predicate = step.skipWhen ?: return true
        return !predicate(this)
    }

    /** First visible step strictly after [fromIndex], or null when done. */
    fun nextVisibleIndex(fromIndex: Int): Int? {
        var i = fromIndex + 1
        while (i < SetupCatalog.count) {
            if (isStepVisible(i)) return i
            i++
        }
        return null
    }

    /** Closest visible step strictly before [fromIndex], or 0 when already at the start. */
    fun prevVisibleIndex(fromIndex: Int): Int {
        var i = (fromIndex - 1).coerceAtMost(SetupCatalog.count - 1)
        while (i >= 0) {
            if (isStepVisible(i)) return i
            i--
        }
        return 0
    }

    /** 1-based position and total count among currently visible steps. */
    fun visiblePosition(index: Int): Pair<Int, Int> {
        var pos = 0
        var total = 0
        for (i in 0 until SetupCatalog.count) {
            if (isStepVisible(i)) {
                total++
                if (i <= index) pos++
            }
        }
        return pos.coerceAtLeast(1) to total.coerceAtLeast(1)
    }

    /** Begin (or restart) at the first step; clears any stale pause and ends first-time reminders. */
    fun start(uuid: UUID) {
        progress[uuid] = 0
        changedRestartOnly.remove(uuid)
        state.clearPausedAndMarkTouched(uuid)
    }

    /** Resume from a saved pause (or in-memory active session); returns the step to show (0 if none). */
    fun resume(uuid: UUID): Int {
        val rawIdx = (state.pausedIndex(uuid) ?: progress[uuid] ?: 0).coerceIn(0, SetupCatalog.count - 1)
        val idx = if (isStepVisible(rawIdx)) rawIdx else prevVisibleIndex(rawIdx)
        progress[uuid] = idx
        state.clearPausedAndMarkTouched(uuid)
        return idx
    }

    fun hasPaused(uuid: UUID): Boolean = state.pausedIndex(uuid) != null

    fun hasResumable(uuid: UUID): Boolean = state.pausedIndex(uuid) != null || progress.containsKey(uuid)

    /** The next visible step, or null when the tour is done. */
    fun advance(uuid: UUID): Int? {
        val next = nextVisibleIndex(currentIndex(uuid))
        if (next == null) {
            complete(uuid)
            return null
        }
        progress[uuid] = next
        return next
    }

    fun back(uuid: UUID): Int {
        val prev = prevVisibleIndex(currentIndex(uuid))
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
        changedRestartOnly.remove(uuid)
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

    fun dismissReminders(actor: Player) {
        progress.remove(actor.uniqueId)
        changedRestartOnly.remove(actor.uniqueId)
        state.dismissAll(actor.uniqueId)
        plugin.logger.info("[Setup] ${actor.name} (${actor.uniqueId}) dismissed setup tour reminders.")
    }

    fun canSendTestAlert(player: Player): Boolean =
        onTestAlert != null && player.hasPermission("antidupe.admin")

    fun sendTestAlert(player: Player) {
        val cb = onTestAlert ?: return
        if (!player.hasPermission("antidupe.admin")) return
        cb(player)
    }

    fun markComplete() { state.completed = true }

    fun onPlayerQuit(uuid: UUID) {
        progress.remove(uuid)?.let { idx -> state.setPaused(uuid, idx) }
        changedRestartOnly.remove(uuid)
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
        val keys = SetupCatalog.steps.map { it.configPath } + EXTRA_SNAPSHOT_KEYS
        return keys.distinct().associateWith { path -> cfg.get(path) }
    }

    val remindersEnabled: Boolean
        get() = (configSnapshot[REMINDER_ENABLED_KEY] as? Boolean) ?: true

    fun activeChannelNames(): List<String> = buildList {
        if ((configSnapshot[DISCORD_ENABLED_KEY] as? Boolean) == true) add("Discord")
        if ((configSnapshot[TELEGRAM_ENABLED_KEY] as? Boolean) == true) add("Telegram")
        if ((configSnapshot[SLACK_ENABLED_KEY] as? Boolean) == true) add("Slack")
        if ((configSnapshot[GENERIC_ENABLED_KEY] as? Boolean) == true) add("Webhook")
    }

    fun applyToggle(
        actor: Player,
        step: SetupStep.Toggle,
        enabled: Boolean,
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) {
        require(step in SetupCatalog.steps) { "Unknown setup step: ${step.id}" }
        applyEntries(
            actor = actor,
            updates = listOf(step.configPath to enabled),
            restartRequired = step.restartRequired,
            redactPaths = if (step.redactInAuditLog) setOf(step.configPath) else emptySet(),
            onError = onError,
            onDone = onDone
        )
    }

    fun applyChoice(
        actor: Player,
        step: SetupStep.Choice,
        option: ChoiceOption,
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) {
        require(step in SetupCatalog.steps) { "Unknown setup step: ${step.id}" }
        require(option in step.options) { "Option '${option.optionId}' does not belong to step '${step.id}'" }
        applyEntries(
            actor = actor,
            updates = listOf(step.configPath to option.value),
            restartRequired = step.restartRequired,
            redactPaths = if (step.redactInAuditLog) setOf(step.configPath) else emptySet(),
            onError = onError,
            onDone = onDone
        )
    }

    fun applyDiscordWebhook(
        actor: Player,
        step: SetupStep.DiscordWebhook,
        rawUrl: String,
        onInvalidUrl: () -> Unit = {},
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) {
        require(step in SetupCatalog.steps) { "Unknown setup step: ${step.id}" }
        val trimmed = rawUrl.trim()
        if (!isValidDiscordWebhookUrl(trimmed)) {
            onInvalidUrl()
            return
        }
        applyEntries(
            actor = actor,
            updates = listOf(step.configPath to trimmed, step.enabledPath to true),
            restartRequired = step.restartRequired,
            redactPaths = setOf(step.configPath),
            onError = onError,
            onDone = onDone
        )
    }

    fun disableDiscordWebhook(
        actor: Player,
        step: SetupStep.DiscordWebhook,
        onError: () -> Unit = {},
        onDone: () -> Unit = {}
    ) {
        require(step in SetupCatalog.steps) { "Unknown setup step: ${step.id}" }
        applyEntries(
            actor = actor,
            updates = listOf(step.enabledPath to false),
            restartRequired = step.restartRequired,
            redactPaths = emptySet(),
            onError = onError,
            onDone = onDone
        )
    }

    private fun applyEntries(
        actor: Player,
        updates: List<Pair<String, Any>>,
        restartRequired: Boolean,
        redactPaths: Set<String>,
        onError: () -> Unit,
        onDone: () -> Unit
    ) {
        val work = Runnable {
            val auditLines = ArrayList<String>()
            var anyChanged = false
            try {
                val configFile = File(plugin.dataFolder, "config.yml")
                if (configFile.exists()) {
                    val diskCfg = YamlConfiguration().apply { load(configFile) }
                    for ((path, value) in updates) {
                        val oldVal = diskCfg.get(path)
                        if (oldVal != value) anyChanged = true
                        auditLines += auditLine(actor, path, oldVal, value, path in redactPaths)
                        diskCfg.set(path, value)
                    }
                    AtomicYamlWriter.writeAtomic(
                        configFile,
                        diskCfg.saveToString(),
                        backup = true,
                        logger = plugin.logger
                    )
                } else {
                    for ((path, value) in updates) {
                        val oldVal = plugin.config.get(path)
                        if (oldVal != value) anyChanged = true
                        auditLines += auditLine(actor, path, oldVal, value, path in redactPaths)
                        plugin.config.set(path, value)
                    }
                    AtomicYamlWriter.writeAtomic(
                        configFile,
                        plugin.config.saveToString(),
                        backup = false,
                        logger = plugin.logger
                    )
                }
                for ((path, value) in updates) plugin.config.set(path, value)
                if (restartRequired && anyChanged) changedRestartOnly.add(actor.uniqueId)
                auditLines.forEach { plugin.logger.info(it) }
            } catch (e: Exception) {
                plugin.logger.warning("[Setup] Could not save ${updates.joinToString { it.first }} to config.yml: ${e.message}")
                onError()
                return@Runnable
            }
            try {
                onChanged()
            } catch (e: Exception) {
                // Saved, but not in use yet, so the tour ends with the restart note.
                changedRestartOnly.add(actor.uniqueId)
                plugin.logger.warning(
                    "[Setup] Saved to config.yml, but the plugin could not load its settings again: ${e.message}." +
                        " Fix that, then restart the server."
                )
            }
            refreshConfigSnapshot()
            onDone()
        }
        if (scheduler.isFolia) scheduler.runMain(work) else work.run()
    }

    private fun auditLine(actor: Player, path: String, oldVal: Any?, newVal: Any, redact: Boolean): String {
        val oldText = if (redact) {
            if (oldVal is String && oldVal.isNotBlank()) "<redacted>" else "<empty>"
        } else oldVal?.toString() ?: "<unset>"
        val newText = if (redact) {
            if (newVal is String && newVal.isNotBlank()) "<redacted>" else "<empty>"
        } else newVal.toString()
        return "[Setup] ${actor.name} (${actor.uniqueId}) changed $path: $oldText -> $newText"
    }

    fun isEnabled(path: String, default: Boolean): Boolean =
        (configSnapshot[path] as? Boolean) ?: default

    fun currentValue(path: String): Any? = configSnapshot[path]

    fun markTouched() { if (!state.touched) state.touched = true }

    companion object {
        const val REMINDER_ENABLED_KEY = "setup.reminder.enabled"
        const val DISCORD_ENABLED_KEY = "notifications.discord.enabled"
        const val TELEGRAM_ENABLED_KEY = "notifications.telegram.enabled"
        const val SLACK_ENABLED_KEY = "notifications.slack.enabled"
        const val GENERIC_ENABLED_KEY = "notifications.generic.enabled"

        private val EXTRA_SNAPSHOT_KEYS = listOf(
            REMINDER_ENABLED_KEY,
            DISCORD_ENABLED_KEY,
            TELEGRAM_ENABLED_KEY,
            SLACK_ENABLED_KEY,
            GENERIC_ENABLED_KEY,
        )

        private val DISCORD_WEBHOOK_REGEX = Regex(
            "^https://(?:canary\\.|ptb\\.)?(?:discord|discordapp)\\.com/api/(?:v\\d+/)?webhooks/\\d+/[A-Za-z0-9_-]+(?:\\?.*)?$"
        )

        internal fun isValidDiscordWebhookUrl(url: String): Boolean =
            DISCORD_WEBHOOK_REGEX.matches(url.trim())
    }
}
