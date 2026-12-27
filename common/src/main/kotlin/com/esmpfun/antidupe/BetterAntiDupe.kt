package com.esmpfun.antidupe

import com.esmpfun.antidupe.commands.AdpCommand
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.LedgerStorage
import com.esmpfun.antidupe.notify.AlertNotifier
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.bukkit.Bukkit
import org.bukkit.Material
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.logging.Filter
import java.util.logging.Level

class BetterAntiDupe : JavaPlugin() {

    internal companion object {
        private const val SHUTDOWN_DRAIN_MS = 5_000L
        private const val CRASH_NOTE_MINUTES = 30L
        private const val JOIN_CHECK_DELAY_MS = 5_000L
        private const val FORGET_AFTER_QUIT_MS = 5 * 60_000L

        /** A crash rolls player data back past what the ledger saw, which can raise these by itself. */
        private val CRASH_SENSITIVE_ALERTS = setOf("alerts.entity-dupe", "alerts.entity-dupe-world", "alerts.world-stock", "alerts.balance-discrepancy", "alerts.washed-surplus")

        /** Shared alert formatter for in-game staff chat and external channels (Discord, Telegram, Slack). */
        internal fun formatAlertLine(
            alert: com.esmpfun.antidupe.ledger.DupeAlert,
            recipient: org.bukkit.command.CommandSender? = null,
            includeCriticalSuffix: Boolean = true
        ): String {
            val resolved = when {
                alert.messageKey == "alerts.hidden-menu" -> {
                    val actionId = alert.placeholders["action"]
                    if (actionId != null) {
                        alert.placeholders + ("action" to Messages.msgFor(recipient, "alerts.hidden-menu-actions.$actionId"))
                    } else alert.placeholders
                }
                alert.messageKey == "alerts.disconnect-action" -> {
                    val actionId = alert.placeholders["action"]
                    if (actionId != null) {
                        alert.placeholders + ("action" to Messages.msgFor(recipient, "alerts.disconnect-actions.$actionId"))
                    } else alert.placeholders
                }
                alert.messageKey == "alerts.drop-excess" && alert.placeholders["source"] == "UNKNOWN_SOURCE" ->
                    alert.placeholders + ("source" to Messages.msgFor(recipient, "alerts.unknown-source"))
                else -> alert.placeholders
            }
            val details = if (alert.messageKey.isNotEmpty()) {
                Messages.msgFor(recipient, alert.messageKey, resolved) +
                    if (alert.messageKey == "alerts.forged-mark") {
                        val extra = alert.placeholders["extra_stacks"]?.toIntOrNull() ?: 0
                        if (extra > 0) Messages.msgFor(recipient, "alerts.forged-mark-extra", "count" to "$extra") else ""
                    } else ""
            } else alert.details
            val typeKey = "alerts.types.${alert.type.name.lowercase().replace('_', '-')}"
            val typeLabel = Messages.msgOrNull(recipient, typeKey) ?: alert.type.name
            val format = if (alert.material.isAir) "alerts.broadcast-no-item" else "alerts.broadcast"
            return Messages.msgFor(recipient, format,
                "player" to alert.playerName,
                "type" to typeLabel,
                "material" to humanizeEnumName(alert.material.name),
                "details" to details
            ) + (if (alert.afterUncleanShutdown) Messages.msgFor(recipient, "alerts.after-crash-suffix") else "") +
                if (includeCriticalSuffix && alert.severity == com.esmpfun.antidupe.ledger.Severity.CRITICAL)
                    Messages.msgFor(recipient, "alerts.critical-suffix") else ""
        }
    }

    lateinit var pluginScope: CoroutineScope
        private set

    /** Waits that write nothing, kept apart so shutdown does not wait for them. */
    private val timerScope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    lateinit var materialsConfig: FileConfiguration
        private set

    lateinit var scheduler: PlatformScheduler
        private set

    @Volatile private var chainOfCustody: ChainOfCustody? = null
    private var metrics: com.esmpfun.antidupe.metrics.MetricsService? = null
    @Volatile private var trackedMaterialCount = 0
    @Volatile private var liveLanguage = "en"
    @Volatile private var liveShadowMode = true
    @Volatile private var liveAutoDelete = false
    @Volatile private var liveCheckOnJoin = true
    @Volatile private var liveTagStripperStatus = "disabled"
    private var tagStripper: com.esmpfun.antidupe.net.TagStripAdapter? = null
    private var ownershipKeys: com.esmpfun.antidupe.ledger.OwnershipKeys? = null
    @Volatile private var fallbackOwnershipManager: com.esmpfun.antidupe.ledger.OwnershipManager? = null
    private var bootConfigSnapshot: BootConfigSnapshot? = null
    private var shutdownTracker: UncleanShutdownTracker? = null
    private var shutdownInventories: ShutdownInventories? = null
    private var updateManager: com.esmpfun.antidupe.update.PluginUpdateManager? = null
    private lateinit var adpCommand: AdpCommand
    private var setupState: com.esmpfun.antidupe.setup.SetupState? = null
    private var setupController: com.esmpfun.antidupe.setup.SetupController? = null
    @Volatile private var notifier: AlertNotifier? = null
    @Volatile private var alertAuditLog: com.esmpfun.antidupe.notify.AlertAuditLog? = null
    @Volatile private var prometheusExporter: com.esmpfun.antidupe.metrics.PrometheusTextfileExporter? = null
    @Volatile private var enforcement: com.esmpfun.antidupe.enforce.EnforcementService? = null
    private var serverAdapter: com.esmpfun.antidupe.adapter.ServerAdapter? = null
    private var preventionGuards: PreventionGuardManager? = null
    private var nmsCheckResult: NmsStackMatcher.SymbolCheckResult? = null

    override fun onEnable() {
        @Suppress("DEPRECATION")
        logger.info("=== BetterAntiDupe v${description.version} ===")

        if (!LegacyFolderMigration.migrate(dataFolder, logger)) {
            server.pluginManager.disablePlugin(this)
            return
        }

        val folderError = checkDataFolderUsable(dataFolder)
        if (folderError != null) {
            logger.severe("BetterAntiDupe cannot save anything into its own folder, so it cannot start.")
            logger.severe("The folder is: ${dataFolder.absolutePath}")
            logger.severe("Reason: $folderError")
            logger.severe("Your host may have made the folder read-only, or the disk may be full. Fix that and start the server again.")
            server.pluginManager.disablePlugin(this)
            return
        }

        shutdownTracker = UncleanShutdownTracker(dataFolder, logger, CRASH_NOTE_MINUTES).also {
            it.checkOnStartup()
        }

        try {
            com.esmpfun.antidupe.util.ErrorReporter.init(logger, dataFolder) { metrics }
            pluginScope = CoroutineScope(
                Dispatchers.IO + SupervisorJob() +
                    com.esmpfun.antidupe.util.ErrorReporter.handler("background-task")
            )
            scheduler = PlatformScheduler(this)
            logger.info("✓ Scheduler ready (${scheduler.platformName} mode)")
            val adapter = com.esmpfun.antidupe.adapter.ServerAdapters.pick(logger)
            serverAdapter = adapter
            com.esmpfun.antidupe.ledger.SulfurCubeAccess.install(adapter, logger)

            saveDefaultConfig()
            for (name in listOf("config.yml", "materials.yml")) {
                try {
                    validateYamlFile(File(dataFolder, name))
                } catch (e: Exception) {
                    logger.severe("${e.message}. The built-in default settings are used until you fix it and restart.")
                }
            }
            refreshLiveSettings()
            shutdownTracker?.crashNoteMinutes = config.getLong("enforcement.after_crash_pause_minutes", CRASH_NOTE_MINUTES).coerceIn(0L, 1440L)
            shutdownTracker?.announceUncleanStart()
            Messages.init(this, liveLanguage)
            materialsConfig = loadMaterialsConfig()
            bootConfigSnapshot = BootConfigSnapshot(
                restartOnlySnapshot(config),
                materialsConfig.getStringList("tracked_materials").map { it.trim().uppercase() }
            )
            applyLogLevel()
            validateConfiguration()
            logger.info("✓ Configuration loaded")

            // Started before the risky init below so a crash in item tracking or the tag
            // stripper still gets reported. Suppliers keep values current after /adp reload.
            metrics = com.esmpfun.antidupe.metrics.MetricsService.start(
                plugin = this,
                trackedMaterialCount = { trackedMaterialCount },
                language = { liveLanguage },
                shadowMode = { liveShadowMode },
                autoDelete = { liveAutoDelete },
                tagStripperStatus = { liveTagStripperStatus },
                activePreventionGuards = { preventionGuards?.activeGuardLabels?.toTypedArray() ?: emptyArray() }
            )

            // Created before item tracking so duper-machine guards and /adp test alert still
            // deliver notifications even if item tracking fails to start.
            notifier = AlertNotifier(config.getConfigurationSection("notifications"), pluginScope, logger)
            reloadObservability()

            // Resolved before item tracking so tag concealment always hides the configured keys
            // even if storage fails to open.
            ownershipKeys = com.esmpfun.antidupe.ledger.OwnershipKeys.resolve(this, logger).also { keys ->
                fallbackOwnershipManager = com.esmpfun.antidupe.ledger.OwnershipManager(
                    this,
                    primaryKey = keys.primary,
                    legacyKeys = keys.legacy,
                    signer = null,
                    acceptUnsigned = false
                )
                if (keys.primary.toString() != "${name.lowercase()}:adp_owner") {
                    logger.info(
                        "✓ Ownership tag key: ${keys.primary}" +
                            if (keys.legacy.isNotEmpty()) " (legacy: ${keys.legacy.joinToString()})" else ""
                    )
                }
            }

            adpCommand = AdpCommand(this, pluginScope, scheduler)
            adpCommand.onReload = ::reloadSettings
            adpCommand.onTestAlert = ::sendTestAlert
            val state = com.esmpfun.antidupe.setup.SetupState(dataFolder, logger, asyncWrites = true)
            setupState = state
            val controller = com.esmpfun.antidupe.setup.SetupController(
                plugin = this,
                scheduler = scheduler,
                state = state,
                onChanged = { reloadSettings() },
                onTestAlert = { player -> sendTestAlert(player) },
                trackedCountProvider = { trackedMaterialCount }
            )
            setupController = controller
            val setupCmd = com.esmpfun.antidupe.commands.SetupCommand(scheduler, controller, logger)
            adpCommand.setup = setupCmd
            server.pluginManager.registerEvents(
                com.esmpfun.antidupe.setup.SetupReminderService(scheduler, controller) { setupCmd.onPlayerQuit(it) },
                this
            )
            getCommand("antidupe")?.let { cmd ->
                cmd.setExecutor(adpCommand)
                cmd.tabCompleter = adpCommand
            }

            initializeChainOfCustody()
            registerApi()
            registerJoinBaseline()
            initializeTagStripper()
            prometheusExporter?.writeOnce()
            registerDuperPrevention()
            shutdownInventories = ShutdownInventories(this)
            if (scheduler.isFolia) server.pluginManager.registerEvents(shutdownInventories!!, this)

            // Update checking. Its own settings live in pluginpulse.yml; an `update:` block in
            // config.yml overrides the mode and interval.
            updateManager = com.esmpfun.antidupe.update.PluginUpdateManager.bootstrap(this) { file }
            adpCommand.onUpdate = { sender, args ->
                updateManager?.handleCommand(sender, args)
                    ?: sender.sendMessage("$name: the updater is not active.")
            }
            adpCommand.updateTabComplete = { args -> updateManager?.tabComplete(args).orEmpty() }

            shutdownTracker?.markStarted()

            emitStartupSummary()
            if (chainOfCustody != null) {
                logger.info("=== BetterAntiDupe enabled successfully ===")
            } else {
                logger.warning(
                    "=== BetterAntiDupe started in DEGRADED MODE: item tracking is OFF (see error above)." +
                        " Only machine-dupe blockers are running. ==="
                )
            }
        } catch (e: Exception) {
            logger.log(Level.SEVERE, "Failed to initialize BetterAntiDupe", e)
            metrics?.report("plugin-enable", e)
            server.pluginManager.disablePlugin(this)
        }
    }

    /** Kept so plugins built against 4.5.3 keep working. */
    @Deprecated("Use BetterAntiDupeProvider.get().ledger().recordGrant")
    fun recordGrant(player: java.util.UUID, material: org.bukkit.Material, amount: Int, source: String) {
        api?.recordGrant(player, material, amount, source)
    }

    @Volatile private var api: com.esmpfun.antidupe.integration.ApiImplementation? = null

    /** Registered even when tracking failed, so other plugins can see isTracking() is false. */
    private fun registerApi() {
        val impl = com.esmpfun.antidupe.integration.ApiImplementation(this, pluginScope)
        api = impl
        server.servicesManager.register(
            com.esmpfun.antidupe.api.BetterAntiDupeApi::class.java, impl, this,
            org.bukkit.plugin.ServicePriority.Normal
        )
        logger.info("✓ Public API registered (API level ${com.esmpfun.antidupe.api.BetterAntiDupeApi.API_LEVEL})")
    }

    internal fun getFallbackOwnershipManager(): com.esmpfun.antidupe.ledger.OwnershipManager? = fallbackOwnershipManager

    private fun runDisableStep(step: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            logger.log(Level.WARNING, "Error during shutdown ($step): ${e.message}", e)
        }
    }

    override fun onDisable() {
        logger.info("=== BetterAntiDupe shutting down ===")
        runDisableStep("begin shutdown") { chainOfCustody?.beginShutdown() }
        // A failed menu read must never prevent the ledger drain and storage shutdown.
        if (::scheduler.isInitialized && !scheduler.isFolia) {
            runDisableStep("close inventories") {
                shutdownInventories?.close(server.onlinePlayers.toList())
            }
        }
        runDisableStep("unregister prevention guards") {
            preventionGuards?.shutdown()
            preventionGuards = null
        }
        runDisableStep("unregister API") {
            api?.close()
            server.servicesManager.unregisterAll(this)
            api = null
            fallbackOwnershipManager = null
        }
        runDisableStep("metrics shutdown") {
            metrics?.shutdown()
            metrics = null
        }
        updateManager?.let { mgr ->
            runDisableStep("update checker shutdown") {
                mgr.shutdown()
                updateManager = null
            }
        }
        runDisableStep("tag stripper eject") {
            tagStripper?.let { s ->
                s.close()
                server.onlinePlayers.forEach { player ->
                    try {
                        s.eject(player)
                    } catch (e: Exception) {
                        logger.warning("Could not remove tag handler for ${player.name}: ${e.message}")
                    }
                }
            }
            tagStripper = null
        }
        // Order matters: ledger writes run as coroutines, so stop the endless background
        // loops, let the outstanding writes finish, and only then close storage. Closing
        // first loses every in-flight append, in the exact window the shutdown-duper
        // protection exists to cover.
        runDisableStep("stop background jobs") { chainOfCustody?.stopBackgroundJobs() }
        runDisableStep("cancel timers") { timerScope.cancel() }
        // Both run timers in the worker scope, which the drain below would wait for in vain.
        runDisableStep("prometheus exporter close") {
            prometheusExporter?.close()
            prometheusExporter = null
        }
        runDisableStep("send waiting notifications") { notifier?.flushForShutdown() }
        runDisableStep("drain pending writes") { drainPendingWork() }
        alertAuditLog = null
        runDisableStep("item tracking shutdown") {
            chainOfCustody?.shutdown()
            chainOfCustody = null
        }
        runDisableStep("cancel worker scope") {
            if (::pluginScope.isInitialized) pluginScope.cancel()
        }
        runDisableStep("notifier close") {
            notifier?.close()
            notifier = null
        }
        runDisableStep("setup state flush") {
            setupState?.close()
            setupState = null
        }
        runDisableStep("remove running marker") { shutdownTracker?.cleanupOnShutdown() }
        logger.filter = null
        com.esmpfun.antidupe.util.ErrorReporter.shutdown()
        logger.info("=== BetterAntiDupe disabled ===")
    }

    /** Bounded, because a wedged storage backend must not hang the whole server shutdown. */
    private fun drainPendingWork() {
        if (!::pluginScope.isInitialized) return
        val pending = pluginScope.coroutineContext[kotlinx.coroutines.Job]?.children?.toList().orEmpty()
        if (pending.isEmpty()) return
        val finished = runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(SHUTDOWN_DRAIN_MS) {
                pending.joinAll()
                true
            }
        }
        if (finished == null) {
            logger.warning(
                "Timed out after ${SHUTDOWN_DRAIN_MS}ms waiting for ${pending.size} pending ledger" +
                    " write(s); some very recent item movement may not have been recorded"
            )
        }
    }

    private fun loadMaterialsConfig(): FileConfiguration {
        val file = File(dataFolder, "materials.yml")
        if (!file.exists()) {
            val legacyHasAny = config.contains("tracked_materials") ||
                config.contains("tmar_limits") ||
                config.contains("ledger.alert_thresholds")

            if (legacyHasAny) {
                val migrated = YamlConfiguration()
                config.getStringList("tracked_materials").takeIf { it.isNotEmpty() }?.let {
                    migrated.set("tracked_materials", it)
                }
                config.getConfigurationSection("tmar_limits")?.getKeys(false)?.forEach { k ->
                    migrated.set("tmar_limits.$k", config.getInt("tmar_limits.$k"))
                }
                config.getConfigurationSection("ledger.alert_thresholds")?.getKeys(false)?.forEach { k ->
                    migrated.set("alert_thresholds.$k", config.getInt("ledger.alert_thresholds.$k"))
                }
                migrated.save(file)

                config.set("tracked_materials", null)
                config.set("tmar_limits", null)
                config.set("ledger.alert_thresholds", null)
                saveConfig()

                logger.info("Migrated material lists to materials.yml")
            } else {
                saveResource("materials.yml", false)
            }
        }
        return YamlConfiguration.loadConfiguration(file)
    }

    private fun refreshLiveSettings() {
        liveLanguage = config.getString("language", "en") ?: "en"
        liveShadowMode = config.getBoolean("shadow_mode", true)
        liveAutoDelete = config.getBoolean("auto_delete_dupes", false)
        liveCheckOnJoin = config.getBoolean("ledger.reconciliation.on_join", true)
    }

    private fun parseMaterialLimits(matCfg: FileConfiguration): Triple<Map<Material, Int>, Map<Material, Int>, Int> {
        val tmarLimits = mutableMapOf<Material, Int>()
        matCfg.getConfigurationSection("tmar_limits")?.let { section ->
            section.getKeys(false).forEach { key ->
                val material = parseConfiguredMaterial(key).material ?: return@forEach
                val limit = section.getInt(key)
                if (limit > 0) tmarLimits[material] = limit
            }
        }
        val alertThresholds = mutableMapOf<Material, Int>()
        var defaultAlertThreshold = 5
        matCfg.getConfigurationSection("alert_thresholds")?.let { section ->
            section.getKeys(false).forEach { key ->
                if (key.equals("default", ignoreCase = true)) {
                    defaultAlertThreshold = section.getInt(key, 5).coerceAtLeast(1)
                } else {
                    val material = parseConfiguredMaterial(key).material ?: return@forEach
                    alertThresholds[material] = section.getInt(key).coerceAtLeast(1)
                }
            }
        }
        return Triple(tmarLimits, alertThresholds, defaultAlertThreshold)
    }

    private fun configuredLogLevel(): String =
        (config.getString("console_log_level", "INFO") ?: "INFO").uppercase()

    private fun logEnforcementMode() {
        val shadow = liveShadowMode
        val autoDelete = liveAutoDelete
        when {
            shadow && autoDelete -> logger.warning(
                "SHADOW MODE is on, so auto_delete_dupes is being ignored; nothing will be removed." +
                    " Set shadow_mode: false to let it act."
            )
            shadow -> logger.info("Running in SHADOW MODE - suspects are recorded, nothing is removed")
            autoDelete -> logger.info(
                "AUTO-DELETE enabled - surplus items will be removed at severity " +
                    (config.getString("enforcement.min_severity", "HIGH") ?: "HIGH") + " and above"
            )
            else -> logger.info("Alert-only mode - admins are notified, nothing is removed")
        }
    }

    private fun validateConfiguration() {
        val report = validateStartupConfig(config, materialsConfig)
        report.warnings.forEach { logger.warning(it) }
        if (materialsConfig.getStringList("tracked_materials").isEmpty()) {
            materialsConfig.set("tracked_materials", DEFAULT_TRACKED_MATERIALS)
        }
        logEnforcementMode()
    }

    private fun initializeChainOfCustody() {
        logger.info("Starting item tracking...")
        var createdStorage: LedgerStorage? = null
        var createdCoc: ChainOfCustody? = null
        try {
            var configuredMaterials = materialsConfig.getStringList("tracked_materials")
                .mapNotNull { name -> parseConfiguredMaterial(name).material }
            if (configuredMaterials.isEmpty()) {
                logger.warning("No valid materials remained in tracked_materials; falling back to the default list.")
                configuredMaterials = DEFAULT_TRACKED_MATERIALS.map { Material.valueOf(it) }
            }
            // Every dyed variant is tracked as well, not just SHULKER_BOX. materials.yml says so;
            // they are the primary laundering vector and must never fall out of the ledger.
            val allShulkerBoxes = Material.values().filter {
                it.name.endsWith("SHULKER_BOX") && !it.name.startsWith("LEGACY_")
            }
            val trackedMaterials = java.util.Collections.unmodifiableSet(
                LinkedHashSet<Material>().apply {
                    addAll(configuredMaterials)
                    addAll(allShulkerBoxes)
                }
            )
            trackedMaterialCount = trackedMaterials.size

            val tmarLimits = mutableMapOf<Material, Int>()
            materialsConfig.getConfigurationSection("tmar_limits")?.let { section ->
                section.getKeys(false).forEach { key ->
                    val material = parseConfiguredMaterial(key).material ?: return@forEach
                    val limit = section.getInt(key)
                    if (limit > 0) tmarLimits[material] = limit
                }
            }

            val rawRadius = config.getDouble("ledger.witness.radius", 48.0)
            val witnessRadius = if (rawRadius > 0.0 && rawRadius.isFinite()) rawRadius else 48.0
            val verifiedThreshold = config.getInt("ledger.witness.verified_threshold", 3).coerceAtLeast(1)
            val rawSoloRatio = config.getDouble("ledger.witness.suspicious_solo_ratio", 0.8)
            val suspiciousSoloRatio = if (rawSoloRatio.isFinite()) rawSoloRatio.coerceIn(0.0, 1.0) else 0.8
            val reconciliationCooldownMs = config.getLong("ledger.reconciliation.cooldown_ms", 5000L).coerceAtLeast(0L)
            val reconcileOnPickup = config.getBoolean("ledger.reconciliation.on_pickup", true)
            val reconcileOnClose = config.getBoolean("ledger.reconciliation.on_inventory_close", true)
            val sweepIntervalMinutes = config.getInt("ledger.reconciliation.interval_minutes", 15).coerceAtLeast(0)
            val sweepStaggerMs = config.getLong("ledger.reconciliation.stagger_ms", 250L).coerceAtLeast(0L)
            val flagPatterns = config.getBoolean("ledger.witness.flag_suspicious_patterns", true)
            val hopperMode = parseHopperMode()
            val blockCollect = config.getBoolean("block_collect_to_cursor", false)

            val alertThresholds = mutableMapOf<Material, Int>()
            var defaultAlertThreshold = 5
            materialsConfig.getConfigurationSection("alert_thresholds")?.let { section ->
                section.getKeys(false).forEach { key ->
                    if (key.equals("default", ignoreCase = true)) {
                        defaultAlertThreshold = section.getInt(key, 5).coerceAtLeast(1)
                    } else {
                        val material = parseConfiguredMaterial(key).material ?: return@forEach
                        alertThresholds[material] = section.getInt(key).coerceAtLeast(1)
                    }
                }
            }

            val keys = ownershipKeys ?: com.esmpfun.antidupe.ledger.OwnershipKeys.resolve(this, logger).also {
                ownershipKeys = it
            }

            val deliveryConfig = parseDeliveryConfig()
            val hopperLogWindowMs = config.getLong("hopper_log_window_seconds", 60L).coerceIn(1L, 3600L) * 1000L
            val maxHopperTrailEntries = config.getInt("hopper_trail_max_entries", 10_000).coerceIn(100, 100_000)

            val coc = runBlocking {
                val ledgerStorage = LedgerStorage.create(this@BetterAntiDupe)
                createdStorage = ledgerStorage
                ChainOfCustody.initialize(
                    plugin = this@BetterAntiDupe,
                    scope = pluginScope,
                    scheduler = scheduler,
                    ledgerStorage = ledgerStorage,
                    trackedMaterials = trackedMaterials,
                    tmarLimits = tmarLimits,
                    witnessRadius = witnessRadius,
                    verifiedThreshold = verifiedThreshold,
                    suspiciousSoloRatio = suspiciousSoloRatio,
                    reconciliationCooldownMs = reconciliationCooldownMs,
                    alertThresholds = alertThresholds,
                    defaultAlertThreshold = defaultAlertThreshold,
                    sensitivity = config.getInt("detection.sensitivity", 50).coerceIn(1, 100),
                    logger = logger,
                    ownershipKeys = keys,
                    reconcileOnPickup = reconcileOnPickup,
                    reconcileOnInventoryClose = reconcileOnClose,
                    flagSuspiciousPatterns = flagPatterns,
                    hopperMode = hopperMode,
                    blockCollectToCursor = blockCollect,
                    sweepIntervalMinutes = sweepIntervalMinutes,
                    sweepStaggerMs = sweepStaggerMs,
                    signedMarks = config.getBoolean("ownership.signed_marks", true),
                    unsignedMarks = config.getString("ownership.unsigned_marks", "AUTO") ?: "AUTO",
                    acceptV1Marks = config.getString("ownership.accept_v1_marks", "AUTO") ?: "AUTO",
                    flagUnknownKeysAsForged = config.getBoolean("ownership.flag_unknown_keys_as_forged", false),
                    markPluginDeliveries = config.getBoolean("ownership.mark_plugin_deliveries", true),
                    startImmediately = false,
                    keyRotationGraceDays = config.getInt("ownership.key_rotation_grace_days", 0).coerceAtLeast(0),
                    deliveryConfig = deliveryConfig,
                    hopperLogWindowMs = hopperLogWindowMs,
                    maxHopperTrailEntries = maxHopperTrailEntries,
                    verdictTtlDays = config.getInt("detection.verdict_ttl_days", 0).coerceAtLeast(0),
                    retentionDays = config.getInt("storage.retention_days", 0).coerceAtLeast(0),
                    archivePruned = config.getBoolean("storage.archive_pruned", true),
                    onRemoteAlert = { remoteAlert ->
                        // Local staff chat only: do not re-publish, re-notify webhooks, or re-enforce.
                        scheduler.runMain(Runnable { broadcastAlert(remoteAlert) })
                    }
                )
            }
            createdCoc = coc

            val service = com.esmpfun.antidupe.enforce.EnforcementService(
                settings = enforcementSettings(),
                ownershipManager = coc.ownershipManager,
                scheduler = scheduler,
                scope = pluginScope,
                logger = logger,
                backupDir = File(dataFolder, "removed-items")
            )
            service.setChainOfCustody(coc)
            server.pluginManager.registerEvents(service.createJoinGuardListener(), this)
            coc.onClearVerdictHook = { service.clearPending(it) }
            coc.onMaintenanceHook = {
                service.quarantineVault?.pruneExpired()
            }
            this.enforcement = service
            adpCommand.setEnforcement(service)
            coc.gateDupeAlerts { alert, accepted -> dispatchAlert(alert, accepted) }
            adpCommand.setChainOfCustody(coc)
            coc.reconciliationEngine.healLogLevel = Level.FINE
            coc.reconciliationEngine.alertOnLeavingCreative = alertOnLeavingCreative()

            runBlocking { coc.start() }
            chainOfCustody = coc

            logger.info("✓ Item tracking ready")
            logger.info("  Watching ${trackedMaterials.size} item types (${tmarLimits.size} with per-minute earn-rate limits)")
        } catch (e: Exception) {
            try {
                if (createdCoc != null) createdCoc.shutdown() else createdStorage?.close()
            } catch (cleanupError: Exception) {
                logger.log(Level.FINE, "Could not clean up partial item-tracking startup", cleanupError)
            }
            chainOfCustody = null
            enforcement = null
            logger.log(Level.SEVERE, "Failed to start item tracking", e)
            logger.severe("Item tracking is off for this run: nothing is being recorded and no dupe alerts will fire.")
            logger.severe("The protections that block duping machines are unaffected and still running.")
            logger.severe("The reason is in the lines above. Fix it and restart to get tracking back.")
            metrics?.report("chain-of-custody-init", e)
        }
    }

    fun getChainOfCustody(): ChainOfCustody? = chainOfCustody

    /** Every alert, from the ledger or a blocking guard, goes to staff, webhooks and enforcement here. */
    private fun dispatchAlert(raw: com.esmpfun.antidupe.ledger.DupeAlert, accepted: () -> Unit = {}) {
        // The public alert event is asynchronous, and Bukkit refuses those on the main thread.
        // During shutdown, deliver directly so alerts are not dropped when pluginScope closes.
        if (Bukkit.isPrimaryThread() && isEnabled && ::pluginScope.isInitialized && pluginScope.isActive) {
            pluginScope.launch { deliverAlert(raw, accepted) }
        } else {
            deliverAlert(raw, accepted)
        }
    }

    private fun deliverAlert(raw: com.esmpfun.antidupe.ledger.DupeAlert, accepted: () -> Unit) {
        // A crash rolls the world back past pickups and container moves the ledger already
        // saw, which produces these alerts by itself. Say so rather than suppress.
        val alert = if (raw.messageKey in CRASH_SENSITIVE_ALERTS &&
            shutdownTracker?.isCrashEligible(raw.originTimestamp) == true
        ) raw.copy(afterUncleanShutdown = true) else raw
        if (!com.esmpfun.antidupe.integration.ApiEvents.alertAllowed(alert)) return
        accepted()
        com.esmpfun.antidupe.metrics.DetectionCounters
            .recordDetection(alert.type.name, alert.severity.name, alert.material.name)
        notifier?.handle(alert)
        alertAuditLog?.record(alert)
        enforcement?.handle(alert)
        chainOfCustody?.let { coc ->
            if (isEnabled && ::pluginScope.isInitialized && pluginScope.isActive) {
                pluginScope.launch { runCatching { coc.publishAlertEvent(alert) } }
            }
        }

        // Hop to the main (global region) thread before touching the online-player roster.
        scheduler.runMain(Runnable { broadcastAlert(alert) })

        logger.warning("[DUPE] ${alert.playerName}: ${alert.details}" +
            if (alert.afterUncleanShutdown) " (the server did not shut down cleanly shortly before this)" else "")
    }

    /**
     * antidupe.admin inherits antidupe.alerts, while the ledger commands are gated separately,
     * so an alerts-only mod gets the plain line without buttons they could not use.
     */
    private fun broadcastAlert(alert: com.esmpfun.antidupe.ledger.DupeAlert) {
        val name = alert.playerName
        val worldOrigin = alert.player == java.util.UUID(0L, 0L)
        Bukkit.getOnlinePlayers()
            .filter { it.hasPermission("antidupe.alerts") }
            .forEach { player ->
                val message = formatAlertLine(alert, player)
                if (!worldOrigin && player.hasPermission("antidupe.ledger.view")) {
                    val withButtons = com.esmpfun.antidupe.util.Chat.line()
                        .text(message).text(" ")
                        .clickRunCommand(Messages.msgFor(player, "alerts.buttons.history"), "/adp ledger history $name",
                            hover = Messages.msgFor(player, "alerts.buttons.history-hover", "player" to name), player = name)
                        .text(" ")
                        .clickRunCommand(Messages.msgFor(player, "alerts.buttons.stash"), "/adp ledger stash $name",
                            hover = Messages.msgFor(player, "alerts.buttons.stash-hover", "player" to name), player = name)
                        .build()
                    with(com.esmpfun.antidupe.util.Chat) { player.sendChat(withButtons) }
                } else {
                    player.sendMessage(message)
                }
            }
    }

    /** Shown to the sender and pushed to every enabled channel; never counted or enforced. */
    fun sendTestAlert(sender: org.bukkit.command.CommandSender) {
        val alert = com.esmpfun.antidupe.ledger.DupeAlert(
            type = com.esmpfun.antidupe.ledger.AlertType.BALANCE_DISCREPANCY,
            player = (sender as? org.bukkit.entity.Player)?.uniqueId ?: java.util.UUID(0L, 0L),
            playerName = sender.name,
            material = Material.DIAMOND_BLOCK,
            details = "Test alert sent with /adp test alert. Nothing happened and nobody is suspected.",
            severity = com.esmpfun.antidupe.ledger.Severity.HIGH,
            timestamp = System.currentTimeMillis(),
            messageKey = "alerts.test"
        )
        sender.sendMessage(formatAlertLine(alert, sender))
        val n = notifier
        val targets = n?.targets.orEmpty()
        fun displayTarget(target: String) =
            if (target == "generic webhook") Messages.msgFor(sender, "commands.test.generic-webhook") else target
        if (n == null || targets.isEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.test.no-channels"))
            return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.test.sending", "targets" to targets.joinToString(", ") { displayTarget(it) }))
        n.sendTest(alert) { target, failure ->
            val label = displayTarget(target)
            val line = if (failure == null) Messages.msgFor(sender, "commands.test.delivered", "target" to label)
                else Messages.msgFor(sender, "commands.test.failed", "target" to label, "reason" to failure)
            scheduler.runMain(Runnable { sender.sendMessage(line) })
        }
    }

    /**
     * Re-reads config.yml, messages.yml and the alert and removal settings. Returns the
     * changed settings that only take effect after a restart.
     */
    fun reloadSettings(): List<String> {
        validateYamlFile(File(dataFolder, "config.yml"))
        validateYamlFile(File(dataFolder, "materials.yml"))
        reloadConfig()
        materialsConfig = loadMaterialsConfig()
        refreshLiveSettings()
        setupController?.refreshConfigSnapshot()
        shutdownTracker?.crashNoteMinutes = config.getLong("enforcement.after_crash_pause_minutes", CRASH_NOTE_MINUTES).coerceIn(0L, 1440L)
        Messages.init(this, liveLanguage)
        applyLogLevel()
        val oldNotifier = notifier
        notifier = AlertNotifier(config.getConfigurationSection("notifications"), pluginScope, logger)
        oldNotifier?.close()
        reloadObservability()
        enforcement?.settings = enforcementSettings()
        chainOfCustody?.let { coc ->
            val (tmarLimits, alertThresholds, defaultAlertThreshold) = parseMaterialLimits(materialsConfig)
            val rawRadius = config.getDouble("ledger.witness.radius", 48.0)
            val witnessRadius = if (rawRadius > 0.0 && rawRadius.isFinite()) rawRadius else 48.0
            val rawSoloRatio = config.getDouble("ledger.witness.suspicious_solo_ratio", 0.8)
            val suspiciousSoloRatio = if (rawSoloRatio.isFinite()) rawSoloRatio.coerceIn(0.0, 1.0) else 0.8
            coc.reloadRuntimeSettings(
                sensitivity = config.getInt("detection.sensitivity", 50).coerceIn(1, 100),
                verdictTtlDays = config.getInt("detection.verdict_ttl_days", 0).coerceAtLeast(0),
                tmarLimits = tmarLimits,
                alertThresholds = alertThresholds,
                defaultAlertThreshold = defaultAlertThreshold,
                reconciliationCooldownMs = config.getLong("ledger.reconciliation.cooldown_ms", 5000L).coerceAtLeast(0L),
                witnessRadius = witnessRadius,
                verifiedThreshold = config.getInt("ledger.witness.verified_threshold", 3).coerceAtLeast(1),
                suspiciousSoloRatio = suspiciousSoloRatio,
                reconcileOnPickup = config.getBoolean("ledger.reconciliation.on_pickup", true),
                reconcileOnInventoryClose = config.getBoolean("ledger.reconciliation.on_inventory_close", true),
                flagSuspiciousPatterns = config.getBoolean("ledger.witness.flag_suspicious_patterns", true),
                hopperMode = parseHopperMode(),
                blockCollectToCursor = config.getBoolean("block_collect_to_cursor", false),
                hopperLogWindowMs = config.getLong("hopper_log_window_seconds", 60L).coerceIn(1L, 3600L) * 1000L,
                maxHopperTrailEntries = config.getInt("hopper_trail_max_entries", 10_000).coerceIn(100, 100_000)
            )
            coc.reconciliationEngine.healLogLevel = Level.FINE
            coc.reconciliationEngine.alertOnLeavingCreative = alertOnLeavingCreative()
        }
        preventionGuards?.apply(config, logAlways = false)

        val liveValidation = validateLiveConfig(config, materialsConfig)
        liveValidation.warnings.forEach { logger.warning(it) }
        logEnforcementMode()

        val currentTracked = materialsConfig.getStringList("tracked_materials").map { it.trim().uppercase() }
        val changed = bootConfigSnapshot?.diffTracked(config, currentTracked).orEmpty()
        if (changed.isNotEmpty()) {
            logger.warning(
                "Reloaded settings. Stop and restart the server for these changes to take effect: " +
                    changed.joinToString(", ")
            )
        } else {
            logger.info("Reloaded settings")
        }
        return changed
    }

    private fun recentlyCrashed(): Boolean = shutdownTracker?.recentlyCrashed() == true

    /** Covers droppers and the crafter too, not only hoppers. */
    private fun reloadObservability() {
        val logEnabled = config.getBoolean("observability.alert_log.enabled", false)
        alertAuditLog = if (logEnabled) {
            com.esmpfun.antidupe.notify.AlertAuditLog(
                dataFolder = dataFolder,
                relativePath = config.getString("observability.alert_log.file", "logs/alerts.jsonl") ?: "logs/alerts.jsonl",
                maxFileSizeMb = config.getInt("observability.alert_log.max_file_size_mb", 10),
                maxBackups = config.getInt("observability.alert_log.max_backups", 5),
                logger = logger
            )
        } else null

        val oldProm = prometheusExporter
        prometheusExporter = if (config.getBoolean("observability.prometheus.enabled", false)) {
            com.esmpfun.antidupe.metrics.PrometheusTextfileExporter(
                dataFolder = dataFolder,
                relativePath = config.getString("observability.prometheus.file", "metrics/betterantidupe.prom") ?: "metrics/betterantidupe.prom",
                intervalSeconds = config.getInt("observability.prometheus.interval_seconds", 60),
                logger = logger,
                trackingActive = { chainOfCustody != null },
                activeSuspects = { chainOfCustody?.getSuspects()?.size ?: 0 },
                tagStripperState = { liveTagStripperStatus }
            ).also { exporter ->
                if (::pluginScope.isInitialized && pluginScope.isActive) exporter.start(pluginScope)
            }
        } else null
        oldProm?.close()
    }

    private fun parseDeliveryConfig(): com.esmpfun.antidupe.ledger.PluginDeliveries.DeliveryConfig {
        val rawMode = (config.getString("ownership.plugin_deliveries.command_mode", "DENYLIST") ?: "DENYLIST").uppercase()
        val mode = runCatching {
            com.esmpfun.antidupe.ledger.PluginDeliveries.CommandMode.valueOf(rawMode)
        }.getOrElse {
            logger.warning("Unknown ownership.plugin_deliveries.command_mode '$rawMode', using DENYLIST. Valid: ALLOWLIST, DENYLIST, ALL")
            com.esmpfun.antidupe.ledger.PluginDeliveries.CommandMode.DENYLIST
        }
        return com.esmpfun.antidupe.ledger.PluginDeliveries.DeliveryConfig(
            commandMode = mode,
            commandList = config.getStringList("ownership.plugin_deliveries.commands").toSet(),
            trustedPlugins = config.getStringList("ownership.plugin_deliveries.trusted_plugins").toSet(),
            ignoredPlugins = config.getStringList("ownership.plugin_deliveries.ignored_plugins").toSet()
        )
    }

    private fun parseHopperMode(): com.esmpfun.antidupe.ledger.LedgerEventHandler.HopperMode {
        val raw = config.getString("hopper_tracking", "LOG") ?: "LOG"
        parseHopperMode(raw)?.let { return it }
        logger.warning("Unknown hopper_tracking '$raw', using LOG. Valid: OFF, LOG, LOG_ENDPOINTS, BLOCK, BLOCK_SHULKERS")
        return com.esmpfun.antidupe.ledger.LedgerEventHandler.HopperMode.LOG
    }

    private fun alertOnLeavingCreative(): Boolean =
        when (val raw = (config.getString("leaving_creative_mode", "RECORD") ?: "RECORD").uppercase()) {
            "RECORD" -> false
            "ALERT" -> true
            else -> {
                logger.warning("Unknown leaving_creative_mode '$raw', using RECORD. Valid: RECORD, ALERT")
                false
            }
        }

    private fun enforcementSettings(): com.esmpfun.antidupe.enforce.EnforcementService.Settings {
        val rawSeverity = config.getString("enforcement.min_severity", "HIGH") ?: "HIGH"
        val minSeverity = try {
            com.esmpfun.antidupe.ledger.Severity.valueOf(rawSeverity.uppercase())
        } catch (e: IllegalArgumentException) {
            logger.warning("Unknown enforcement.min_severity '$rawSeverity', using HIGH. Valid: LOW, MEDIUM, HIGH, CRITICAL")
            com.esmpfun.antidupe.ledger.Severity.HIGH
        }
        val allowedSignals = configuredSignals(config)
        fun parseEscAction(path: String, fallback: com.esmpfun.antidupe.enforce.EnforcementService.EscalationAction) =
            config.getString(path)?.trim()?.uppercase()
                ?.let { runCatching { com.esmpfun.antidupe.enforce.EnforcementService.EscalationAction.valueOf(it) }.getOrNull() }
                ?: fallback
        val escalation = com.esmpfun.antidupe.enforce.EnforcementService.EscalationConfig(
            enabled = config.getBoolean("enforcement.escalation.enabled", false),
            medium = parseEscAction("enforcement.escalation.medium", com.esmpfun.antidupe.enforce.EnforcementService.EscalationAction.ALERT),
            high = parseEscAction("enforcement.escalation.high", com.esmpfun.antidupe.enforce.EnforcementService.EscalationAction.QUARANTINE),
            critical = parseEscAction("enforcement.escalation.critical", com.esmpfun.antidupe.enforce.EnforcementService.EscalationAction.QUARANTINE),
            command = config.getString("enforcement.escalation.command", "") ?: "",
            commandCooldownSeconds = config.getLong("enforcement.escalation.command_cooldown_seconds", 300L).coerceAtLeast(0L)
        )
        return com.esmpfun.antidupe.enforce.EnforcementService.Settings(
            shadowMode = liveShadowMode,
            autoDelete = liveAutoDelete,
            minSeverity = minSeverity,
            maxItemsPerAction = config.getInt("enforcement.max_items_per_action", 0).coerceAtLeast(0),
            notifyPlayer = config.getBoolean("enforcement.notify_player", true),
            takeFromBoxes = config.getBoolean("enforcement.take_from_boxes", true),
            allowedSignals = allowedSignals,
            quarantineEnabled = config.getBoolean("enforcement.quarantine_enabled", true),
            quarantineRetentionDays = config.getInt("enforcement.quarantine_retention_days", 14).coerceIn(1, 365),
            escalation = escalation
        )
    }

    private fun registerDuperPrevention() {
        val check = NmsStackMatcher.probeRuntimeSymbols()
        nmsCheckResult = check
        if (!check.healthy) {
            logger.warning(
                "Some server internals expected by prevention guards were not found: " +
                    check.missingDescriptions.joinToString("; ") +
                    ". Affected guards may silently stay quiet on this server build."
            )
        }
        val serverRoot = ServerConfigAuditor.resolveServerRoot(dataFolder)
        val platform = ServerConfigAuditor.detectPlatform(
            isFolia = scheduler.isFolia,
            isPurpur = PaperCapabilities.isPurpur,
            isPaper = PaperCapabilities.isPaper,
            serverRoot = serverRoot
        )
        val manager = PreventionGuardManager(
            plugin = this,
            scheduler = scheduler,
            logger = logger,
            alert = ::dispatchAlert,
            serverRoot = serverRoot,
            platform = platform,
            onlineMode = server.onlineMode
        )
        manager.apply(config, logAlways = true)
        preventionGuards = manager
        adpCommand.serverWarningsProvider = { preventionGuards?.lastAudit?.statusWarnings.orEmpty() }
    }

    private fun emitStartupSummary() {
        val coc = chainOfCustody
        val marks = coc?.ownershipManager
        val serverRoot = ServerConfigAuditor.resolveServerRoot(dataFolder)
        val platform = ServerConfigAuditor.detectPlatform(
            isFolia = scheduler.isFolia,
            isPurpur = PaperCapabilities.isPurpur,
            isPaper = PaperCapabilities.isPaper,
            serverRoot = serverRoot
        )
        val degradedReasons = buildList {
            if (nmsCheckResult?.healthy == false) add("NMS guard symbols missing")
            if (serverAdapter?.sulfurCubeContents == null &&
                runCatching { Material.matchMaterial("SULFUR_CUBE_BUCKET") != null }.getOrDefault(false)
            ) {
                add("sulfur cube inspection unavailable")
            }
        }
        val notes = buildList {
            preventionGuards?.lastAudit?.statusWarnings?.let { addAll(it) }
            if (nmsCheckResult?.healthy == false) addAll(nmsCheckResult!!.missingDescriptions)
        }
        val snapshot = StartupSummary.StartupSnapshot(
            trackingActive = coc != null,
            platformName = platform.displayName,
            mcVersion = server.bukkitVersion.substringBefore('-'),
            javaVersion = Runtime.version().toString(),
            adapterVersions = serverAdapter?.versions ?: "unknown",
            storageBackend = coc?.storageBackendName,
            trackedMaterials = trackedMaterialCount,
            signedMarks = marks?.signing == true,
            signingKeyId = marks?.signingKeyId?.takeIf { it.isNotBlank() },
            shadowMode = liveShadowMode,
            autoDelete = liveAutoDelete,
            activeGuards = preventionGuards?.activeGuardLabels?.size ?: 0,
            totalGuards = 10,
            tagStripperStatus = liveTagStripperStatus,
            alertTargets = notifier?.targets.orEmpty(),
            notes = notes,
            degradedReasons = degradedReasons
        )
        StartupSummary.emit(snapshot, logger)
    }

    /**
     * Wrapped so a mapping mismatch on an unexpected server build disables the concealment
     * feature cleanly instead of breaking the plugin.
     */
    private fun initializeTagStripper() {
        if (!config.getBoolean("hide_tag_from_clients", true)) {
            liveTagStripperStatus = "disabled"
            return
        }
        val serverVersion = server.version
        try {
            // Resolved in initializeChainOfCustody, which must have run first. Legacy keys from
            // a rename are concealed too, so un-migrated items don't leak.
            val keys = ownershipKeys
            val namespace = keys?.primary?.namespace ?: name.lowercase()
            val qualified = keys?.allQualified ?: listOf("$namespace:adp_owner", "$namespace:adp_owner_sig")

            val stripAll = config.getBoolean("strip_all_custom_data", false)
            val whitelist = config.getStringList("strip_whitelist")
            if (stripAll) {
                logger.info("Strict strip mode: ALL custom item data is hidden from clients" +
                    if (whitelist.isNotEmpty()) " (except: ${whitelist.joinToString()})" else "")
            }

            val stripper = when (val result = com.esmpfun.antidupe.net.TagStripAdapters.load(
                logger, serverVersion, namespace, qualified, stripAll, whitelist
            )) {
                is com.esmpfun.antidupe.net.TagStripLoadResult.Active -> {
                    liveTagStripperStatus = "active"
                    result.adapter
                }
                is com.esmpfun.antidupe.net.TagStripLoadResult.Degraded -> {
                    liveTagStripperStatus = "degraded"
                    logger.warning(
                        "Client-side tag hiding started in DEGRADED mode on $serverVersion." +
                            " Dupe detection and item tracking still work normally."
                    )
                    result.reasons.forEach { logger.warning("  - $it") }
                    metrics?.report("tag-stripper-degraded", IllegalStateException(result.reasons.joinToString("; ")))
                    result.adapter
                }
                is com.esmpfun.antidupe.net.TagStripLoadResult.Unsupported -> {
                    liveTagStripperStatus = "unsupported"
                    logger.warning(
                        "Could not hide tracking tags from game clients on $serverVersion." +
                            " Dupe detection still works normally." +
                            " Details: ${com.esmpfun.antidupe.net.describeCause(result.cause)}"
                    )
                    logger.log(Level.FINE, "Tag stripper unavailable", result.cause)
                    metrics?.report("tag-stripper-init", result.cause)
                    return
                }
            }
            tagStripper = stripper
            adpCommand.tagStripStatusProvider = { stripper.status() }

            fun syncPlayerState(player: org.bukkit.entity.Player) {
                stripper.setExempt(player, player.hasPermission("antidupe.tag.view"))
                stripper.setCreative(player, player.gameMode == org.bukkit.GameMode.CREATIVE)
            }

            fun injectAndSync(player: org.bukkit.entity.Player) {
                syncPlayerState(player)
                stripper.inject(player)
            }

            server.pluginManager.registerEvents(object : org.bukkit.event.Listener {
                @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.LOWEST)
                fun onJoin(event: org.bukkit.event.player.PlayerJoinEvent) {
                    val player = event.player
                    injectAndSync(player)
                    // Refresh once on the next tick in case a permission plugin finishes loading late.
                    scheduler.runForEntityLater(player, 1L, Runnable {
                        if (player.isOnline) syncPlayerState(player)
                    })
                }

                @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR)
                fun onChangedWorld(event: org.bukkit.event.player.PlayerChangedWorldEvent) {
                    syncPlayerState(event.player)
                }

                @org.bukkit.event.EventHandler(priority = org.bukkit.event.EventPriority.MONITOR, ignoreCancelled = true)
                fun onGameMode(event: org.bukkit.event.player.PlayerGameModeChangeEvent) {
                    stripper.setCreative(event.player, event.newGameMode == org.bukkit.GameMode.CREATIVE)
                    stripper.setExempt(event.player, event.player.hasPermission("antidupe.tag.view"))
                    // The client still holds the stripped copies, and in creative it sends those back.
                    if (stripAll) scheduler.runForEntityLater(event.player, 1L, Runnable {
                        if (event.player.isOnline) event.player.updateInventory()
                    })
                }

                @org.bukkit.event.EventHandler
                fun onQuit(event: org.bukkit.event.player.PlayerQuitEvent) = stripper.eject(event.player)
            }, this)

            // Periodically refresh antidupe.tag.view without touching Bukkit from Netty.
            timerScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(10_000L)
                    if (!isEnabled || tagStripper !== stripper) break
                    scheduler.runMain(Runnable {
                        for (player in server.onlinePlayers.toList()) {
                            scheduler.runForEntity(player, Runnable {
                                if (player.isOnline) syncPlayerState(player)
                            })
                        }
                    })
                }
            }

            // Players already online across a /reload.
            server.onlinePlayers.forEach { injectAndSync(it) }
            if (liveTagStripperStatus == "active") {
                logger.info("✓ Client-side tag concealment enabled (hide_tag_from_clients)")
            }
        } catch (e: Throwable) {
            liveTagStripperStatus = "unsupported"
            logger.warning(
                "Could not hide tracking tags from game clients on $serverVersion." +
                    " Dupe detection still works normally." +
                    " Details: ${com.esmpfun.antidupe.net.describeCause(e)}"
            )
            logger.log(Level.FINE, "Tag stripper initialization failed", e)
            metrics?.report("tag-stripper-init", e)
            tagStripper = null
        }
    }

    /** CRITICAL and ERROR both land on SEVERE; java.util.logging has no separate tier. */
    private fun applyLogLevel() {
        val configured = configuredLogLevel()
        val level = when (configured) {
            "CRITICAL", "ERROR" -> Level.SEVERE
            "WARNING" -> Level.WARNING
            "INFO" -> Level.INFO
            "DEBUG" -> Level.FINE
            else -> { logger.warning("Unknown console_log_level '$configured', using INFO"); Level.INFO }
        }
        logger.level = level
        // Standard Paper and Spigot Log4j2 console appenders hide FINE records at INFO, so
        // promote them while DEBUG is selected so debug output actually appears.
        logger.filter = if (configured == "DEBUG") {
            Filter { record ->
                if (record.level.intValue() < Level.INFO.intValue()) {
                    record.level = Level.INFO
                    record.message = "[DEBUG] ${record.message}"
                }
                true
            }
        } else null
    }

    /**
     * A first join records what the player carries. Every later join is checked a few seconds
     * in, which catches inventories rolled back by a crash, a lag spike that stopped saving, or
     * a forced kick, while the items they put away before it are still in the world.
     */
    private fun registerJoinBaseline() {
        server.pluginManager.registerEvents(object : org.bukkit.event.Listener {
            @org.bukkit.event.EventHandler
            fun onJoin(event: org.bukkit.event.player.PlayerJoinEvent) {
                val coc = chainOfCustody ?: return
                val player = event.player
                enforcement?.onPlayerJoin(player)
                pluginScope.launch {
                    val baselined = try {
                        coc.baselineIfNew(player)
                    } catch (e: Exception) {
                        logger.warning("Baseline failed for ${player.name}: ${e.message}")
                        return@launch
                    }
                    if (baselined || !liveCheckOnJoin) return@launch
                    timerScope.launch {
                        kotlinx.coroutines.delay(JOIN_CHECK_DELAY_MS)
                        if (player.isOnline) coc.reconcileAsync(player)
                    }
                }
            }

            @org.bukkit.event.EventHandler
            fun onQuit(event: org.bukkit.event.player.PlayerQuitEvent) {
                val coc = chainOfCustody ?: return
                val id = event.player.uniqueId
                timerScope.launch {
                    kotlinx.coroutines.delay(FORGET_AFTER_QUIT_MS)
                    if (Bukkit.getPlayer(id) == null) coc.forgetCachedBalances(id)
                }
            }
        }, this)
    }
}
