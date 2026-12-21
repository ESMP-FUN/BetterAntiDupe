package com.esmpfun.antidupe.update

import io.github.darkstarworks.pluginpulse.UpdateCheckResult
import io.github.darkstarworks.pluginpulse.UpdateInfo
import io.github.darkstarworks.pluginpulse.UpdateMode
import io.github.darkstarworks.pluginpulse.UpdateSubcommand
import io.github.darkstarworks.pluginpulse.Updater
import io.github.darkstarworks.pluginpulse.engine.EngineSettings
import io.github.darkstarworks.pluginpulse.engine.SourceConfig
import io.github.darkstarworks.pluginpulse.engine.UpdateEngine
import io.github.darkstarworks.pluginpulse.i18n.MessageResolver
import io.github.darkstarworks.pluginpulse.notify.NoticeTemplates
import io.github.darkstarworks.pluginpulse.notify.UpdateNotifier
import io.github.darkstarworks.pluginpulse.platform.SchedulerAdapter
import io.github.darkstarworks.pluginpulse.source.HttpSupport
import io.github.darkstarworks.pluginpulse.version.ServerVersion
import io.github.darkstarworks.pluginpulse.version.Version
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Consumer
import java.util.logging.Level
import java.util.logging.Logger

internal fun shouldNotifyPlus(
    currentVersion: String,
    coreLatestVersion: String?,
    plusVersion: String
): Boolean {
    val plus = Version.parse(plusVersion)
    val current = Version.parse(currentVersion)
    if (!plus.isNewerThan(current)) return false
    if (!coreLatestVersion.isNullOrBlank()) {
        val coreLatest = Version.parse(coreLatestVersion)
        if (!plus.isNewerThan(coreLatest)) return false
    }
    return true
}

/**
 * Coordinates the PluginPulse updater for BetterAntiDupe Core alongside an optional,
 * read-only update check for Better Anti-Dupe Plus using an isolated state directory.
 */
class PluginUpdateManager internal constructor(
    private val plugin: JavaPlugin,
    private val coreUpdater: Updater,
    private val coreSubcommand: UpdateSubcommand,
    private val plusEngine: UpdateEngine<CommandSender>?,
    private val plusNotifier: UpdateNotifier?,
    private val plusMode: UpdateMode?,
    private val scheduler: SchedulerAdapter,
    private val sharedHttp: HttpSupport.SharedClient,
    private val plusStartDelayTicks: Long = DEFAULT_PLUS_START_DELAY_TICKS
) {

    @Volatile private var stopped = false
    private var plusJoinListener: PlusJoinNotifyListener? = null
    private val delayedPlusStartHandle = AtomicReference<SchedulerAdapter.TaskHandle?>()

    fun start() {
        coreUpdater.start()
        val engine = plusEngine ?: return
        val notifier = plusNotifier ?: return
        if (plusMode?.atLeast(UpdateMode.NOTIFY) == true) {
            val listener = PlusJoinNotifyListener(
                engine = engine,
                notifier = notifier,
                scheduler = scheduler,
                coreLatestProvider = ::coreLatestVersion
            )
            plusJoinListener = listener
            Bukkit.getPluginManager().registerEvents(listener, plugin)
        }
        if (plusStartDelayTicks <= 0L) {
            if (!stopped) engine.start()
        } else {
            val fired = AtomicBoolean(false)
            val delay = Duration.ofMillis(plusStartDelayTicks * 50L)
            val handle = scheduler.runAsyncRepeating(
                {
                    if (fired.compareAndSet(false, true)) {
                        delayedPlusStartHandle.getAndSet(null)?.cancel()
                        if (!stopped) engine.start()
                    }
                },
                delay.toMillis() / 50L,
                20L * 60L
            )
            delayedPlusStartHandle.set(handle)
        }
    }

    fun shutdown() {
        stopped = true
        delayedPlusStartHandle.getAndSet(null)?.cancel()
        plusJoinListener?.let {
            HandlerList.unregisterAll(it)
            plusJoinListener = null
        }
        plusEngine?.stop()
        coreUpdater.shutdown()
        sharedHttp.close()
    }

    internal fun coreLatestVersion(): String? =
        coreUpdater.pendingUpdate()?.version()
            ?: coreUpdater.heldUpdate()?.version()
            ?: coreUpdater.lastResult()?.info()?.version()

    fun handleCommand(sender: CommandSender, argsAfterUpdate: Array<String>): Boolean {
        val action = argsAfterUpdate.firstOrNull()?.lowercase(Locale.ROOT) ?: "check"
        return when (action) {
            "check" -> {
                val handled = coreSubcommand.handle(sender, arrayOf("check"))
                plusEngine?.checkNow(sender)
                handled
            }
            "status" -> {
                val handled = coreSubcommand.handle(sender, arrayOf("status"))
                if (plusEngine != null) {
                    sender.sendMessage(formatPlusStatusLine(sender))
                }
                handled
            }
            "plus" -> handlePlusCommand(sender, argsAfterUpdate)
            else -> coreSubcommand.handle(sender, argsAfterUpdate)
        }
    }

    private fun handlePlusCommand(sender: CommandSender, argsAfterUpdate: Array<String>): Boolean {
        val engine = plusEngine
        if (engine == null) {
            sender.sendMessage("Better Anti-Dupe Plus update checks are not enabled.")
            return true
        }
        when (argsAfterUpdate.getOrNull(1)?.lowercase(Locale.ROOT)) {
            "check" -> engine.checkNow(sender)
            "status" -> sender.sendMessage(formatPlusStatusLine(sender))
            "ignore", "unignore" -> engine.handle(sender, argsAfterUpdate.copyOfRange(1, argsAfterUpdate.size))
            else -> sender.sendMessage(PLUS_USAGE)
        }
        return true
    }

    fun tabComplete(argsAfterUpdate: Array<String>): List<String> {
        if (argsAfterUpdate.isEmpty() || argsAfterUpdate.size == 1) {
            val prefix = argsAfterUpdate.firstOrNull()?.lowercase(Locale.ROOT).orEmpty()
            val actions = buildList {
                add("check")
                add("download")
                add("ignore")
                add("unignore")
                add("restore")
                add("status")
                if (plusEngine != null) add("plus")
            }
            return actions.filter { it.startsWith(prefix) }
        }
        val first = argsAfterUpdate[0].lowercase(Locale.ROOT)
        if (argsAfterUpdate.size == 2 && first == "ignore") {
            return coreSubcommand.tabComplete(argsAfterUpdate)
        }
        val engine = plusEngine ?: return emptyList()
        if (first != "plus") return emptyList()
        if (argsAfterUpdate.size == 2) {
            val prefix = argsAfterUpdate[1].lowercase(Locale.ROOT)
            return listOf("check", "status", "ignore", "unignore").filter { it.startsWith(prefix) }
        }
        if (argsAfterUpdate.size == 3 && argsAfterUpdate[1].equals("ignore", ignoreCase = true)) {
            val prefix = argsAfterUpdate[2].lowercase(Locale.ROOT)
            val candidate = engine.pendingUpdate()?.version() ?: engine.heldUpdate()?.version()
            if (candidate != null &&
                shouldNotifyPlus(engine.currentVersion(), coreLatestVersion(), candidate) &&
                candidate.lowercase(Locale.ROOT).startsWith(prefix)
            ) {
                return listOf(candidate)
            }
        }
        return emptyList()
    }

    internal fun formatPlusStatusLine(sender: CommandSender): String {
        val engine = plusEngine ?: return "Plus status: disabled."
        val current = engine.currentVersion()
        val coreLatest = coreLatestVersion()

        val pending = engine.pendingUpdate()
        if (pending != null && shouldNotifyPlus(current, coreLatest, pending.version())) {
            return "Plus status: Better Anti-Dupe Plus ${pending.version()} is available (you are using Core $current)."
        }
        val held = engine.heldUpdate()
        if (held != null && shouldNotifyPlus(current, coreLatest, held.version())) {
            val notice = engine.holdNoticeFor(sender) ?: engine.holdNotice().orEmpty()
            return "Plus status: waiting: $notice"
        }
        val last = engine.lastResult() ?: return "Plus status: no update check has run yet."
        return when (last.status()) {
            UpdateCheckResult.Status.IGNORED -> {
                val info = last.info()
                if (info != null && shouldNotifyPlus(current, coreLatest, info.version())) {
                    "Plus status: Better Anti-Dupe Plus ${info.version()} is on your ignore list (you are using Core $current)."
                } else {
                    "Plus status: no newer Plus release beyond Core."
                }
            }
            UpdateCheckResult.Status.FAILED -> {
                val err = last.error()?.message?.takeIf { it.isNotBlank() }
                val suffix = if (err != null) " (${NoticeTemplates.safePlain(err)})" else ""
                "Plus status: the last check failed$suffix."
            }
            else -> "Plus status: no newer Plus release beyond Core."
        }
    }

    internal class PlusJoinNotifyListener(
        private val engine: UpdateEngine<CommandSender>,
        private val notifier: UpdateNotifier,
        private val scheduler: SchedulerAdapter,
        private val coreLatestProvider: () -> String?
    ) : Listener {

        @EventHandler(priority = EventPriority.MONITOR)
        fun onPlayerJoin(event: PlayerJoinEvent) {
            val pending = engine.pendingUpdate() ?: return
            if (!shouldNotifyPlus(engine.currentVersion(), coreLatestProvider(), pending.version())) return
            val player = event.player
            if (!player.hasPermission(engine.permission())) return
            scheduler.runAtEntity(player) {
                if (!player.isOnline) return@runAtEntity
                val currentPending = engine.pendingUpdate() ?: return@runAtEntity
                if (!shouldNotifyPlus(engine.currentVersion(), coreLatestProvider(), currentPending.version())) {
                    return@runAtEntity
                }
                notifier.notifySender(player, engine.currentVersion(), currentPending, false)
            }
        }
    }

    internal object PlusPlainMessages : MessageResolver {
        override fun rawOrNull(key: String, rawLocale: String?): String? = when (key) {
            "notices.plain-player" -> "{prefix} You are using Core version {current}, latest version is Plus {latest}."
            "notices.plain-page" -> " Show: {page}"
            else -> null
        }

        override fun rawList(key: String, rawLocale: String?): List<String> = emptyList()

        override fun resolveLocale(rawLocale: String?): String = "en"

        override fun isPerPlayer(): Boolean = false

        override fun defaultLanguage(): String = "en"
    }

    internal class PlusUpdateEngine(
        private val plugin: JavaPlugin,
        settings: EngineSettings,
        stateRoot: Path,
        private val scheduler: SchedulerAdapter,
        private val plusNotifier: UpdateNotifier,
        private val coreLatestProvider: () -> String?
    ) : UpdateEngine<CommandSender>(settings, stateRoot, plugin.logger) {

        override fun logger(): Logger = plugin.logger

        override fun pluginEnabled(): Boolean = plugin.isEnabled

        override fun currentJar(): Path {
            throw UnsupportedOperationException("Plus updates cannot be downloaded or staged automatically.")
        }

        override fun stagingFolder(): Path = Bukkit.getUpdateFolderFile().toPath()

        override fun runAsync(task: Runnable) {
            scheduler.runAsync(task)
        }

        override fun runAsyncRepeating(task: Runnable, delay: Duration, period: Duration): Runnable {
            val handle = scheduler.runAsyncRepeating(task, delay.toMillis() / 50L, period.toMillis() / 50L)
            return Runnable { handle.cancel() }
        }

        override fun runGlobal(task: Runnable) {
            scheduler.runGlobal(task)
        }

        override fun hasPermission(sender: CommandSender, permission: String): Boolean =
            sender.hasPermission(permission)

        override fun sendPlain(sender: CommandSender, message: String) {
            sender.sendMessage(message)
        }

        override fun senderLocale(sender: CommandSender): String? = Updater.senderLocale(sender)

        override fun useRichFormatting(): Boolean = UpdateNotifier.isAdventurePresent()

        override fun escapeRichArg(value: String): String = UpdateNotifier.escapeTags(value)

        override fun console(): CommandSender = Bukkit.getConsoleSender()

        override fun forEachAdmin(action: Consumer<CommandSender>) {
            scheduler.runGlobal {
                Bukkit.getOnlinePlayers().forEach { player ->
                    scheduler.runAtEntity(player) {
                        if (player.isOnline && player.hasPermission(permission())) {
                            action.accept(player)
                        }
                    }
                }
            }
        }

        override fun noticeAvailable(sender: CommandSender, info: UpdateInfo) {
            if (!shouldNotifyPlus(currentVersion(), coreLatestProvider(), info.version())) return
            plusNotifier.notifySender(sender, currentVersion(), info, false)
        }

        override fun noticeAvailableConsole(info: UpdateInfo) {
            if (!shouldNotifyPlus(currentVersion(), coreLatestProvider(), info.version())) return
            if (UpdateNotifier.isAdventurePresent()) {
                plusNotifier.notifyConsole(plugin.name, currentVersion(), info)
            } else {
                Bukkit.getConsoleSender().sendMessage(
                    NoticeTemplates.stripTags(plusNotifier.render(UpdateNotifier.KEY_CONSOLE, currentVersion(), info))
                )
            }
        }

        override fun noticeStaged(sender: CommandSender, info: UpdateInfo, canReload: Boolean) = Unit

        override fun noticeStagedConsole(info: UpdateInfo, canReload: Boolean) = Unit

        override fun platform(): SourceConfig.Platform = SourceConfig.Platform.BUKKIT

        override fun restartPhrase(): String = "restart the server"

        override fun stagedNotAppliedHint(): String = ""

        override fun sendFormatted(
            sender: CommandSender,
            key: String,
            fallback: String,
            rawArgs: Map<String, String>?,
            trustedArgs: Map<String, String>?
        ) {
            val raw = rawArgs.orEmpty()
            val trusted = trustedArgs.orEmpty()
            when (key) {
                "engine.check-up-to-date" -> return
                "engine.check-ignored" -> {
                    val latest = raw["latest"].orEmpty()
                    if (!shouldNotifyPlus(currentVersion(), coreLatestProvider(), latest)) return
                    sendPlain(
                        sender,
                        "$PLUS_DISPLAY_NAME: version ${NoticeTemplates.safePlain(latest)} is on your ignore list (you are using Core ${currentVersion()})."
                    )
                }
                "engine.check-held" -> {
                    val held = heldUpdate() ?: return
                    if (!shouldNotifyPlus(currentVersion(), coreLatestProvider(), held.version())) return
                    super.sendFormatted(
                        sender,
                        key,
                        fallback,
                        raw + ("plugin" to PLUS_DISPLAY_NAME),
                        trusted
                    )
                }
                "engine.ignored-version" -> {
                    val ver = NoticeTemplates.safePlain(raw["version"].orEmpty())
                    sendPlain(sender, "Ignoring $PLUS_DISPLAY_NAME version $ver (until a newer release).")
                }
                "engine.unignored-version" -> {
                    val ver = NoticeTemplates.safePlain(raw["version"].orEmpty())
                    sendPlain(sender, "No longer ignoring $PLUS_DISPLAY_NAME version $ver.")
                }
                "engine.usage-ignore" -> sendPlain(sender, "Usage: /adp update plus ignore <version>")
                "engine.usage-unignore" -> sendPlain(sender, "Usage: /adp update plus unignore <version>")
                else -> {
                    val adjusted = if (raw.containsKey("plugin")) raw + ("plugin" to PLUS_DISPLAY_NAME) else raw
                    super.sendFormatted(sender, key, fallback, adjusted, trusted)
                }
            }
        }
    }

    companion object {
        internal const val PLUS_DISPLAY_NAME = "Better Anti-Dupe Plus"
        internal const val PLUS_USER_AGENT_NAME = "BetterAntiDupe-Plus"
        internal const val DEFAULT_PLUS_PREFIX = "<gold>[Better Anti-Dupe Plus]</gold>"
        internal const val DEFAULT_PLUS_FALLBACK_PAGE = "https://esmp.fun/plugins/better-anti-dupe-plus"
        internal const val PLUS_USAGE = "Usage: /adp update plus <check|status|ignore <version>|unignore <version>>"
        private const val DEFAULT_PLUS_START_DELAY_TICKS = 400L

        internal fun plusMessageOverrides(): Map<String, String> = mapOf(
            UpdateNotifier.KEY_PLAYER to (
                "<prefix> <gray>You are using Core version <yellow><current></yellow>, " +
                    "latest version is Plus <green><latest></green>. " +
                    "<click:open_url:'<page>'><hover:show_text:'<gray>View Better Anti-Dupe Plus'>" +
                    "<aqua>[Show]</aqua></hover></click>"
                ),
            UpdateNotifier.KEY_CONSOLE to (
                "<prefix> <gray>You are using Core version <yellow><current></yellow>, " +
                    "latest version is Plus <green><latest></green>. <aqua><page></aqua>"
                )
        )

        internal fun plusNoticeActions(commandRoot: String?): NoticeTemplates.CommandActions {
            val effectiveCommandRoot = commandRoot?.takeIf { it.isNotBlank() } ?: "/adp"
            return NoticeTemplates.CommandActions(
                null,
                "$effectiveCommandRoot update plus ignore <latest>",
                null
            )
        }

        internal fun buildPlusNotifier(prefix: String, commandRoot: String?): UpdateNotifier =
            UpdateNotifier(prefix, null, plusMessageOverrides(), PlusPlainMessages, plusNoticeActions(commandRoot))

        fun bootstrap(plugin: JavaPlugin, jarFileSupplier: (() -> File)? = null): PluginUpdateManager? {
            var sharedHttp: HttpSupport.SharedClient? = null
            return try {
                val input = plugin.getResource("pluginpulse.yml")
                if (input == null) {
                    plugin.logger.warning("PluginPulse: no pluginpulse.yml found in the jar, updater disabled.")
                    return null
                }
                val cfg = InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    YamlConfiguration.loadConfiguration(reader)
                }
                val sources = SourceConfig.sources(
                    cfg::get,
                    SourceConfig.Platform.BUKKIT,
                    plugin.logger,
                    "PluginPulse",
                    "in pluginpulse.yml"
                )
                if (sources.isEmpty()) {
                    plugin.logger.warning("PluginPulse: pluginpulse.yml has no modrinth/github/hangar/builtbybit/jenkins source, updater disabled.")
                    return null
                }

                var modeName = cfg.getString("mode", "notify")
                var intervalHours = cfg.getLong("check-interval-hours", 6L)
                var holdNew = cfg.getBoolean("hold-new-updates", false)
                var holdHours = cfg.getLong("hold-new-updates-hours", 18L)
                try {
                    if (plugin.config.isConfigurationSection("update")) {
                        modeName = plugin.config.getString("update.mode", modeName)
                        intervalHours = plugin.config.getLong("update.check-interval-hours", intervalHours)
                        holdNew = plugin.config.getBoolean("update.hold-new-updates", holdNew)
                        holdHours = plugin.config.getLong("update.hold-new-updates-hours", holdHours)
                    }
                } catch (e: RuntimeException) {
                    plugin.logger.warning(
                        "PluginPulse: could not read update overrides from config.yml (${e.message}); using defaults from pluginpulse.yml."
                    )
                }
                if (!SourceConfig.isKnownMode(modeName)) {
                    plugin.logger.warning("PluginPulse: unknown mode '$modeName', using 'notify'.")
                }
                val mode = SourceConfig.parseMode(modeName) ?: return null

                val interval = Duration.ofHours(maxOf(1L, intervalHours))
                val minAge = if (holdNew) Duration.ofHours(maxOf(1L, holdHours)) else Duration.ZERO
                val permission = trimToNull(cfg.getString("permission"))
                val commandRoot = trimToNull(cfg.getString("command-root"))
                val contact = trimToNull(cfg.getString("user-agent-contact"))
                val prefix = trimToNull(cfg.getString("prefix"))
                val track = trimToNull(cfg.getString("track"))
                val changelogUrl = trimToNull(cfg.getString("changelog-url"))

                val client = HttpSupport.SharedClient()
                sharedHttp = client
                val scheduler = SchedulerAdapter.create(plugin)

                val builder = Updater.builder(plugin)
                    .mode(mode)
                    .checkInterval(interval)
                    .minimumReleaseAge(minAge)
                    .source(sources[0])
                    .selfRegisterCommand(false)
                    .sharedHttpClient(client)
                    .scheduler(scheduler)
                for (i in 1 until sources.size) {
                    builder.fallbackSource(sources[i])
                }
                if (permission != null) builder.permission(permission)
                if (commandRoot != null) builder.commandRoot(commandRoot)
                if (contact != null) builder.userAgentContact(contact)
                if (prefix != null) builder.prefix(prefix)
                if (track != null && ServerVersion.isModernNumbering(ServerVersion.detect())) {
                    builder.track(track)
                }
                if (cfg.contains("match-server-version")) {
                    builder.matchServerVersion(cfg.getBoolean("match-server-version", true))
                }
                if (cfg.contains("require-hash")) {
                    builder.requireHash(cfg.getBoolean("require-hash", true))
                }
                if (cfg.contains("backup-retention")) {
                    builder.backupRetention(cfg.getInt("backup-retention", 3))
                }
                if (changelogUrl != null) builder.changelogUrl(changelogUrl)
                jarFileSupplier?.let { builder.jarFileSupplier(it) }

                val coreUpdater = builder.build()
                val coreSubcommand = UpdateSubcommand(coreUpdater)

                var plusEngine: UpdateEngine<CommandSender>? = null
                var plusNotifier: UpdateNotifier? = null
                var plusMode: UpdateMode? = null
                val plusSection = cfg.getConfigurationSection("plus")
                if (plusSection != null) {
                    val releasesUrl = trimToNull(plusSection.getString("releases-url"))
                    val productId = trimToNull(plusSection.getString("product"))
                    if (releasesUrl != null && productId != null) {
                        val fallbackPage = trimToNull(plusSection.getString("fallback-page")) ?: DEFAULT_PLUS_FALLBACK_PAGE
                        val plusPrefix = trimToNull(plusSection.getString("prefix")) ?: DEFAULT_PLUS_PREFIX
                        val effectivePlusMode = if (mode.atLeast(UpdateMode.NOTIFY)) UpdateMode.NOTIFY else UpdateMode.CHECK_ONLY
                        val effectivePermission = permission ?: coreUpdater.permission()
                        val plusStateRoot = plugin.dataFolder.toPath().resolve("pluginpulse").resolve("plus")
                        val notifier = buildPlusNotifier(plusPrefix, commandRoot)
                        val settings = EngineSettings(
                            PLUS_USER_AGENT_NAME,
                            coreUpdater.currentVersion(),
                            listOf(EsmpReleasesSource(releasesUrl, productId, fallbackPage)),
                            effectivePlusMode,
                            interval,
                            minAge,
                            effectivePermission,
                            null,
                            null,
                            null,
                            contact,
                            true,
                            1,
                            null,
                            client,
                            null,
                            null
                        )
                        plusEngine = PlusUpdateEngine(
                            plugin = plugin,
                            settings = settings,
                            stateRoot = plusStateRoot,
                            scheduler = scheduler,
                            plusNotifier = notifier,
                            coreLatestProvider = {
                                coreUpdater.pendingUpdate()?.version()
                                    ?: coreUpdater.heldUpdate()?.version()
                                    ?: coreUpdater.lastResult()?.info()?.version()
                            }
                        )
                        plusNotifier = notifier
                        plusMode = effectivePlusMode
                    }
                }

                PluginUpdateManager(
                    plugin = plugin,
                    coreUpdater = coreUpdater,
                    coreSubcommand = coreSubcommand,
                    plusEngine = plusEngine,
                    plusNotifier = plusNotifier,
                    plusMode = plusMode,
                    scheduler = scheduler,
                    sharedHttp = client
                ).also { it.start() }
            } catch (t: Throwable) {
                runCatching { sharedHttp?.close() }
                plugin.logger.log(Level.WARNING, "PluginPulse: the updater could not start, so update checks are off.", t)
                null
            }
        }

        private fun trimToNull(value: String?): String? = value?.trim()?.takeIf { it.isNotEmpty() }
    }
}
