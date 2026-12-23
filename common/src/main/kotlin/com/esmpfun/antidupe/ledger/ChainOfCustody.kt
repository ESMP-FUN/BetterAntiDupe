package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.HandlerList
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Level
import java.util.logging.Logger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ChainOfCustody private constructor(
    private val plugin: Plugin,
    private val ledgerStorage: LedgerStorage,
    val ownershipManager: OwnershipManager,
    val witnessManager: WitnessManager,
    val reconciliationEngine: ReconciliationEngine,
    private val suspicionManager: SuspicionManager,
    private val eventHandler: LedgerEventHandler,
    private val scope: CoroutineScope,
    private val trackedMaterialsView: Set<Material>,
    private val logger: Logger,
    private val scheduler: PlatformScheduler,
    private val sweepIntervalMinutes: Int,
    private val sweepStaggerMs: Long,
    private val worldStock: WorldStock,
    private val deliveries: PluginDeliveries?,
    private val settleTracker: SettleTracker,
    private val acceptV1Override: Boolean?,
    private val flagUnknownKeysAsForged: Boolean,
    private val keyRotationGraceDays: Int,
    private val retentionDays: Int,
    private val archivePruned: Boolean,
    private val onRemoteAlert: ((DupeAlert) -> Unit)?
) {
    private var maintenanceJob: Job? = null
    private var sweepJob: Job? = null
    private var seedJob: Job? = null
    private var verifyJob: Job? = null
    @Volatile private var started = false
    @Volatile private var lastCompactionAt: Long = 0L
    @Volatile private var lastKeyRetirementAt: Long = System.currentTimeMillis()
    @Volatile internal var onClearVerdictHook: ((UUID) -> Unit)? = null
    @Volatile internal var onMaintenanceHook: (() -> Unit)? = null

    companion object {
        internal const val MAX_SOURCE_LABEL_LENGTH = 64
        private const val KEY_RETIREMENT_INTERVAL_MS = 3_600_000L
        private val HEX_SECTION_CODE = Regex("§x(?:§[0-9a-fA-F]){6}")
        private val LEGACY_SECTION_CODE = Regex("§[0-9a-fA-Fk-oK-OrRxX]")

        internal fun sanitizeSourceLabel(source: String): String {
            val stripped = source
                .replace(HEX_SECTION_CODE, "")
                .replace(LEGACY_SECTION_CODE, "")
                .replace("§", "")
            val cleaned = buildString(stripped.length) {
                for (ch in stripped) {
                    if (ch == '\r' || ch == '\n' || ch == '\t') append(' ')
                    else if (!ch.isISOControl()) append(ch)
                }
            }
            return cleaned.trim().take(MAX_SOURCE_LABEL_LENGTH).trim()
        }

        suspend fun initialize(
            plugin: Plugin,
            scope: CoroutineScope,
            scheduler: PlatformScheduler,
            ledgerStorage: LedgerStorage,
            trackedMaterials: Set<Material>,
            tmarLimits: Map<Material, Int>,
            witnessRadius: Double,
            verifiedThreshold: Int,
            suspiciousSoloRatio: Double,
            reconciliationCooldownMs: Long,
            alertThresholds: Map<Material, Int>,
            defaultAlertThreshold: Int,
            sensitivity: Int,
            logger: Logger,
            ownershipKeys: OwnershipKeys? = null,
            reconcileOnPickup: Boolean = true,
            reconcileOnInventoryClose: Boolean = false,
            flagSuspiciousPatterns: Boolean = true,
            hopperMode: LedgerEventHandler.HopperMode = LedgerEventHandler.HopperMode.LOG,
            blockCollectToCursor: Boolean = false,
            sweepIntervalMinutes: Int = 15,
            sweepStaggerMs: Long = 250L,
            signedMarks: Boolean = true,
            unsignedMarks: String = "AUTO",
            acceptV1Marks: String = "AUTO",
            flagUnknownKeysAsForged: Boolean = false,
            markPluginDeliveries: Boolean = true,
            startImmediately: Boolean = true,
            keyRotationGraceDays: Int = 0,
            deliveryConfig: PluginDeliveries.DeliveryConfig = PluginDeliveries.DeliveryConfig(),
            hopperLogWindowMs: Long = 60_000L,
            maxHopperTrailEntries: Int = 10_000,
            verdictTtlDays: Int = 0,
            retentionDays: Int = 0,
            archivePruned: Boolean = true,
            onRemoteAlert: ((DupeAlert) -> Unit)? = null
        ): ChainOfCustody {
            val acceptV1Override: Boolean? = when (acceptV1Marks.uppercase()) {
                "ACCEPT" -> true
                "IGNORE" -> false
                else -> null
            }
            val keyring = if (signedMarks) {
                MarkKeyring.load(
                    plugin.dataFolder,
                    ledgerStorage,
                    logger,
                    acceptV1Override = acceptV1Override,
                    flagUnknownKeysAsForged = flagUnknownKeysAsForged,
                    graceDays = keyRotationGraceDays
                )
            } else null
            val acceptUnsigned = when (unsignedMarks.uppercase()) {
                "ACCEPT" -> true
                "IGNORE" -> false
                else -> keyring?.legacyMarks != MarkKeyFile.LegacyMarks.IGNORE
            }
            val ownershipManager = OwnershipManager(
                plugin,
                primaryKey = ownershipKeys?.primary,
                legacyKeys = ownershipKeys?.legacy ?: emptyList(),
                signer = keyring?.signer,
                acceptUnsigned = acceptUnsigned
            )
            if (keyring != null) {
                logger.info("[Marks] Owner marks are signed (key ${keyring.signer.currentKeyId})" +
                    (if (keyring.created) ", new key made in mark-signing.key" else "") +
                    (if (keyring.adopted) ", using the key shared through the database" else "") + ". " +
                    if (acceptUnsigned) "Marks from before signing are still trusted and get signed as players carry them."
                    else "Marks without a signature are not trusted.")
            }
            val witnessManager = WitnessManager(plugin, witnessRadius, verifiedThreshold, suspiciousSoloRatio)
            val suspicionManager = SuspicionManager(
                sensitivity = sensitivity,
                confirmedFile = java.io.File(plugin.dataFolder, "confirmed-dupers.txt"),
                verdictTtlDays = verdictTtlDays,
                onPersist = { record ->
                    scope.launch {
                        runCatching { ledgerStorage.saveSuspicionRecord(record) }.onFailure {
                            if (record.confirmed) logger.warning(
                                "[CoC] Could not save the confirmed duper ${record.playerId}: ${it.message}." +
                                    " Confirm them again once the database works."
                            )
                        }
                        runCatching { ledgerStorage.publishSuspicionEvent(record, record.playerId) }
                    }
                },
                onDelete = { playerId ->
                    scope.launch {
                        runCatching { ledgerStorage.deleteSuspicionRecord(playerId) }
                        runCatching { ledgerStorage.publishSuspicionEvent(null, playerId) }
                    }
                },
                // Not published: every server fades its own scores, and one may know a verdict this one missed.
                onFade = { playerId ->
                    scope.launch { runCatching { ledgerStorage.deleteFadedSuspicionRecord(playerId) } }
                }
            )
            val settleTracker = SettleTracker()

            lateinit var cocRef: ChainOfCustody
            val reconciliationEngine = ReconciliationEngine(
                plugin = plugin,
                ledgerStorage = ledgerStorage,
                ownershipManager = ownershipManager,
                trackedMaterials = trackedMaterials,
                tmarLimits = tmarLimits,
                logger = logger,
                scope = scope,
                scheduler = scheduler,
                suspicion = suspicionManager,
                reconciliationCooldown = reconciliationCooldownMs,
                alertThresholds = alertThresholds,
                defaultAlertThreshold = defaultAlertThreshold,
                settle = settleTracker,
                onContested = { witnessManager.recordContested(it) },
                onClearVerdict = {
                    witnessManager.resetTrustScore(it)
                    cocRef.onClearVerdictHook?.invoke(it)
                }
            )

            val worldStock = WorldStock(
                storage = ledgerStorage,
                threshold = { reconciliationEngine.alertThresholdFor(it) },
                logger = logger
            ) { actor, owner, material, deficit, where ->
                scheduler.runMain(Runnable {
                    val server = plugin.server
                    val actorName = server.getPlayer(actor)?.name ?: server.getOfflinePlayer(actor).name ?: actor.toString()
                    val ownerName = server.getOfflinePlayer(owner).name ?: owner.toString()
                    reconciliationEngine.flagWorldStockDeficit(actor, actorName, ownerName, material, deficit, where)
                })
            }

            val eventHandler = LedgerEventHandler(
                plugin = plugin,
                ledgerStorage = ledgerStorage,
                ownershipManager = ownershipManager,
                reconciliationEngine = reconciliationEngine,
                witnessManager = witnessManager,
                trackedMaterials = trackedMaterials,
                logger = logger,
                scope = scope,
                scheduler = scheduler,
                reconcileOnPickup = reconcileOnPickup,
                reconcileOnInventoryClose = reconcileOnInventoryClose,
                flagSuspiciousPatterns = flagSuspiciousPatterns,
                hopperMode = hopperMode,
                blockCollectToCursor = blockCollectToCursor,
                settle = settleTracker,
                worldStock = worldStock,
                hopperLogWindowMs = hopperLogWindowMs,
                maxHopperTrailEntries = maxHopperTrailEntries
            )

            ownershipManager.onForgedMark = { actor, claimed, item ->
                if (!reconciliationEngine.canAlertForged(actor, item.type)) {
                    ownershipManager.forgedReported.incrementAndGet()
                } else {
                    scheduler.runMain(Runnable {
                        val server = plugin.server
                        val actorName = server.getPlayer(actor)?.name ?: server.getOfflinePlayer(actor).name ?: actor.toString()
                        val ownerName = server.getOfflinePlayer(claimed).name ?: claimed.toString()
                        reconciliationEngine.flagForgedMarks(
                            actor,
                            actorName,
                            listOf(ForgedMark(item.type, item.amount, claimed)),
                            mapOf(claimed to ownerName)
                        )
                    })
                }
            }
            val otherKeyWarnedAt = java.util.concurrent.atomic.AtomicLong(0)
            val lastUnknownKeyId = java.util.concurrent.atomic.AtomicReference<String?>(null)
            ownershipManager.onOtherKeyDetail = { keyId, _ ->
                lastUnknownKeyId.set(keyId)
            }
            ownershipManager.onOtherKey = {
                val now = System.currentTimeMillis()
                val last = otherKeyWarnedAt.get()
                if (now - last > 6 * 3600_000L && otherKeyWarnedAt.compareAndSet(last, now)) {
                    val keyNote = lastUnknownKeyId.get()?.let { " (key '$it')" }.orEmpty()
                    logger.warning("[Marks] Some items carry owner marks signed with a key this server does not have$keyNote," +
                        " so they count as unmarked. This happens when items come from another server through an" +
                        " inventory sync plugin. Copy plugins/BetterAntiDupe/mark-signing.key from that server to this" +
                        " one and restart. Servers that share a Redis database share the key by themselves." +
                        " On a standalone single server, set ownership.flag_unknown_keys_as_forged: true to alert on these as fakes.")
                }
            }

            val deliveries = if (markPluginDeliveries) {
                PluginDeliveries(plugin, ledgerStorage, ownershipManager, trackedMaterials,
                    settleTracker, scope, scheduler, logger, worldStock, deliveryConfig)
            } else null

            val immutableTrackedMaterials = java.util.Collections.unmodifiableSet(LinkedHashSet(trackedMaterials))
            val coc = ChainOfCustody(plugin, ledgerStorage, ownershipManager, witnessManager,
                reconciliationEngine, suspicionManager, eventHandler, scope, immutableTrackedMaterials, logger,
                scheduler, sweepIntervalMinutes, sweepStaggerMs,
                worldStock, deliveries, settleTracker,
                acceptV1Override, flagUnknownKeysAsForged, keyRotationGraceDays,
                retentionDays, archivePruned, onRemoteAlert)
            cocRef = coc

            ledgerStorage.setEventBusListener(object : EventBusListener {
                override fun onRemoteAlert(alert: DupeAlert) {
                    coc.onRemoteAlert?.invoke(alert)
                }
                override fun onRemoteSuspicion(playerId: UUID, record: SuspicionRecord?) {
                    if (record == null) coc.suspicionManager.applyRemoteClear(playerId)
                    else coc.suspicionManager.applyRemoteUpdate(record)
                }
                override fun onRemoteKeyringUpdate() {
                    scope.launch { runCatching { coc.reloadSharedKeyring() } }
                }
            })

            if (startImmediately) coc.start()
            return coc
        }
    }

    suspend fun start() {
        if (started) return
        started = true
        // Capture the cutoff before listeners register so live puts are never counted twice.
        val seedCutoffMs = System.currentTimeMillis()
        eventHandler.registerCoreListeners()
        eventHandler.registerPaperOnlyListeners()
        eventHandler.registerHopperListener()
        eventHandler.registerCollectBlocker()
        deliveries?.let {
            plugin.server.pluginManager.registerEvents(it, plugin)
            it.hookRunningPlugins()
        }

        migrateLegacyChains()
        runCatching {
            val storedRecords = ledgerStorage.loadAllSuspicionRecords()
            val database = ledgerStorage.backendName.takeIf { ledgerStorage !is MemoryLedgerStorage }
            val migrated = suspicionManager.hydrate(storedRecords, database = database)
            for (rec in migrated) ledgerStorage.saveSuspicionRecord(rec)
            if (database != null && migrated.isNotEmpty()) suspicionManager.importFinished(database)
        }.onFailure {
            logger.warning("[CoC] Could not load saved suspicion records: ${it.message}")
        }
        seedJob = scope.launch {
            val backoffsMs = longArrayOf(5_000L, 15_000L, 30_000L, 60_000L, 120_000L)
            for (attempt in 0..backoffsMs.size) {
                try {
                    worldStock.seedIfNeeded(ledgerStorage.getTrackedPlayers(), cutoffMs = seedCutoffMs)
                    if (worldStock.ready) break
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (attempt == backoffsMs.size) {
                        logger.warning("[Ledger] Could not count stored items from history, so storage dupe alerts stay off until the next start: ${e.message}")
                        com.esmpfun.antidupe.util.ErrorReporter.report("world-stock-seed", e)
                        break
                    }
                    logger.warning("[Ledger] Stored-item history count failed (${e.message}); retrying in ${backoffsMs[attempt] / 1000}s")
                }
                if (attempt < backoffsMs.size) delay(backoffsMs[attempt])
            }
        }
        startMaintenance()
        startPeriodicSweep()
        verifyIntegrityAsync()

        logger.info("[CoC] Item tracking ready (${trackedMaterialsView.size} item types)")
    }

    suspend fun getChainTip(): ChainTip? = ledgerStorage.getTip()
    suspend fun getEntry(id: UUID): LedgerEntry? = ledgerStorage.getEntry(id)
    suspend fun getBalance(player: UUID, material: Material): Int = ledgerStorage.getBalance(player, material)
    suspend fun getAllBalances(player: UUID): Map<Material, Int> = ledgerStorage.getAllBalances(player)
    suspend fun hasLedgerData(player: UUID): Boolean =
        ledgerStorage.getPlayerEntries(player, limit = 1).isNotEmpty() ||
            ledgerStorage.getAllBalances(player).isNotEmpty()
    suspend fun getPlayerHistory(player: UUID, limit: Int = 50, offset: Int = 0): List<LedgerEntry> =
        ledgerStorage.getPlayerEntries(player, limit = limit.toLong(), offset = offset.toLong())

    suspend fun getPlayerStashes(player: UUID, limit: Int = 30): List<LedgerEntry> =
        getPlayerStashesPage(player, limit = limit, offset = 0).first

    suspend fun getPlayerStashesPage(player: UUID, limit: Int = 20, offset: Int = 0): Pair<List<LedgerEntry>, Boolean> {
        if (limit <= 0 || offset < 0) return emptyList<LedgerEntry>() to false
        val stashActions = setOf(
            LedgerAction.CONTAINER_PUT,
            LedgerAction.ENTITY_PUT,
            LedgerAction.FRAME_PUT
        )
        val matched = ArrayList<LedgerEntry>()
        val targetCount = offset + limit + 1
        var rawOffset = 0L
        val batchSize = 100L
        val maxScan = 2_000L
        while (matched.size < targetCount && rawOffset < maxScan) {
            val batch = ledgerStorage.getPlayerEntries(player, limit = batchSize, offset = rawOffset)
            if (batch.isEmpty()) break
            for (entry in batch) {
                if (entry.action in stashActions) matched.add(entry)
            }
            if (batch.size < batchSize) break
            rawOffset += batch.size
        }
        val page = matched.drop(offset).take(limit)
        val hasMore = matched.size > offset + limit
        return page to hasMore
    }

    fun reloadRuntimeSettings(
        sensitivity: Int,
        verdictTtlDays: Int,
        tmarLimits: Map<Material, Int>,
        alertThresholds: Map<Material, Int>,
        defaultAlertThreshold: Int,
        reconciliationCooldownMs: Long,
        witnessRadius: Double,
        verifiedThreshold: Int,
        suspiciousSoloRatio: Double,
        reconcileOnPickup: Boolean,
        reconcileOnInventoryClose: Boolean,
        flagSuspiciousPatterns: Boolean,
        hopperMode: LedgerEventHandler.HopperMode,
        blockCollectToCursor: Boolean,
        hopperLogWindowMs: Long,
        maxHopperTrailEntries: Int
    ) {
        suspicionManager.sensitivity = sensitivity.coerceIn(1, 100)
        suspicionManager.verdictTtlDays = verdictTtlDays.coerceAtLeast(0)
        witnessManager.updateConfig(witnessRadius, verifiedThreshold, suspiciousSoloRatio)
        reconciliationEngine.reloadTuning(tmarLimits, alertThresholds, defaultAlertThreshold, reconciliationCooldownMs)
        eventHandler.reloadRuntimeSettings(
            reconcileOnPickup = reconcileOnPickup,
            reconcileOnInventoryClose = reconcileOnInventoryClose,
            flagSuspiciousPatterns = flagSuspiciousPatterns,
            hopperMode = hopperMode,
            blockCollectToCursor = blockCollectToCursor,
            hopperLogWindowMs = hopperLogWindowMs,
            maxHopperTrailEntries = maxHopperTrailEntries
        )
    }

    suspend fun verifyIntegrity(player: UUID? = null): IntegrityResult =
        if (player != null) ledgerStorage.verifyChainIntegrity(player) else ledgerStorage.verifyAllChains()

    /**
     * One-time migration from the pre-3.3.0 global hash chain to per-player chains: stamp a
     * reset marker on any tracked player who lacks one, so verification starts there and
     * ignores the old global-chain prevHashes.
     */
    private suspend fun migrateLegacyChains() {
        val marker = java.io.File(plugin.dataFolder, "chain-migration-done")
        if (marker.exists() || ledgerStorage.isLegacyChainMigrationDone()) return

        val players = ledgerStorage.getTrackedPlayers()
        var stamped = 0
        for (player in players) {
            val first = ledgerStorage.getPlayerEntriesAscending(player, limit = 1).firstOrNull() ?: continue
            if (first.prevHash == null) continue
            val recent = ledgerStorage.getPlayerEntries(player, limit = 200)
            if (recent.any { it.isChainReset() }) continue
            ledgerStorage.appendBuilt(
                player = player,
                action = LedgerAction.CHAIN_RESET,
                material = Material.AIR,
                quantity = 0,
                metadata = LedgerMetadata(notes = "legacy-global-chain")
            )
            stamped++
        }
        ledgerStorage.markLegacyChainMigrationDone()
        try {
            plugin.dataFolder.mkdirs()
            marker.writeText(
                "Written once, after per-player chain verification was set up." +
                    " Delete this file only if you restore a database from before that change."
            )
        } catch (e: Exception) {
            logger.warning("[CoC] Could not write the chain-migration marker file: ${e.message}")
            com.esmpfun.antidupe.util.ErrorReporter.report("chain-migration-marker", e)
        }
        if (stamped > 0) {
            logger.info("[CoC] Migrated $stamped legacy chain(s) to per-player verification - old entries kept for history, new chain verifies clean")
        }
    }

    private fun verifyIntegrityAsync() {
        verifyJob = scope.launch {
            try {
                val result = verifyIntegrity()
                if (result.valid) {
                    val resetNote = if (result.resetCount > 0) " (${result.resetCount} chain reset marker(s) present)" else ""
                    logger.info("[CoC] Chain integrity verified: ${result.entriesVerified} entries OK$resetNote")
                } else {
                    logger.warning("[CoC] Chain integrity check found a break: ${result.error}")
                    logger.warning("[CoC] Broken at entry: ${result.brokenAt} - investigate with /adp ledger verify <player> or /adp ledger verify")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.log(Level.WARNING, "[CoC] integrity check failed", e)
                com.esmpfun.antidupe.util.ErrorReporter.report("integrity-check", e)
            }
        }
    }

    suspend fun reconcile(player: Player): ReconciliationResult = reconciliationEngine.reconcile(player)

    fun reconcileAsync(
        player: Player,
        ignoreCooldown: Boolean = false,
        quiet: Boolean = false,
        callback: ((ReconciliationResult) -> Unit)? = null
    ) {
        reconciliationEngine.reconcileAsync(player, ignoreCooldown, quiet, callback)
    }

    suspend fun quickCheck(player: Player, material: Material): QuickCheckResult =
        reconciliationEngine.quickCheck(player, material)

    suspend fun checkTmar(player: Player, material: Material, amount: Int): TmarCheckResult =
        reconciliationEngine.checkTmar(player, material, amount)

    fun getWitnessStats(player: UUID): WitnessStats = witnessManager.getPlayerStats(player)
    fun hasSuspiciousPattern(player: UUID): SuspicionAnalysis = witnessManager.hasSuspiciousPattern(player)
    fun getTrustScore(player: UUID): TrustScore = witnessManager.getTrustScore(player)

    /**
     * Declare a legitimate grant of items to a player. Other plugins must call this when they
     * add items outside normal Bukkit events, or reconciliation sees the surplus and may flag
     * the player as a duper. Pass false for [claimUnmarked] when the granted stacks already carry
     * the player's mark, otherwise other stacks they hold get marked in their place.
     */
    suspend fun recordSystemGrant(
        player: UUID, material: Material, amount: Int, source: String, claimUnmarked: Boolean = true
    ) {
        if (amount <= 0) return
        val cleanSource = sanitizeSourceLabel(source).ifEmpty { "api" }
        settleTracker.begin(player)
        try {
            ledgerStorage.appendBuilt(
                player = player,
                action = LedgerAction.ADMIN_GIVE,
                material = material,
                quantity = amount,
                metadata = LedgerMetadata(notes = "SYSTEM_GRANT:$cleanSource")
            )
        } finally {
            settleTracker.end(player)
        }
        if (claimUnmarked) eventHandler.claimGranted(player, material, amount)
    }

    /**
     * Records items staff vouch for. They usually carry the player's mark already, so unmarked
     * ones are only claimed as far as the new balance covers them.
     */
    suspend fun recordAcceptedItems(player: UUID, material: Material, amount: Int, source: String) {
        recordSystemGrant(player, material, amount, source, claimUnmarked = false)
        val online = plugin.server.getPlayer(player) ?: return
        val held = reconciliationEngine.snapshotOwned(online)?.get(material) ?: 0
        val uncovered = minOf(amount.toLong(), getBalance(player, material).toLong() - held)
        if (uncovered > 0) eventHandler.claimGranted(player, material, uncovered.toInt())
    }

    /** Counts [stack] as lying on the ground, for marked items that did not fit. Player's thread only. */
    fun recordOverflowDrop(player: Player, stack: ItemStack, source: String) =
        eventHandler.recordOverflowDrop(player, stack, source)

    /** Player's thread only. */
    fun fixStacks(player: Player): Int = eventHandler.fixStacks(player)

    /** Menus closed while the server stops need no balance check. */
    fun beginShutdown() {
        eventHandler.shuttingDown = true
    }

    /** Declare items another plugin took out of a player's inventory, so the record drops with them. */
    suspend fun recordSystemRemoval(player: UUID, material: Material, amount: Int, source: String) {
        if (amount <= 0) return
        val cleanSource = sanitizeSourceLabel(source).ifEmpty { "api" }
        settleTracker.begin(player)
        try {
            ledgerStorage.appendBuilt(
                player = player,
                action = LedgerAction.CONSUME,
                material = material,
                quantity = -amount,
                metadata = LedgerMetadata(notes = "SYSTEM_REMOVAL:$cleanSource")
            )
        } finally {
            settleTracker.end(player)
        }
    }

    /** Takes [amount] off [previous]'s record after another plugin handed their marked items to [receiver]. */
    fun settlePreviousOwner(previous: UUID, material: Material, amount: Int, receiver: UUID, source: String) {
        val meta = LedgerMetadata(notes = "SYSTEM_TRANSFER:$source").withRelatedPlayer(receiver)
        deliveries?.debitPreviousHolder(previous, material, amount, meta)
    }

    val trackedMaterials: Set<Material> get() = trackedMaterialsView
    val storageBackendName: String get() = ledgerStorage.backendName

    /** Without this, a long-running server keeps every player's balances it ever read. */
    suspend fun forgetCachedBalances(player: UUID) = ledgerStorage.forgetCachedBalances(player)

    fun onDupeAlert(listener: (DupeAlert) -> Unit) = reconciliationEngine.addAlertListener(listener)
    fun gateDupeAlerts(listener: (DupeAlert, accepted: () -> Unit) -> Unit) = reconciliationEngine.addAlertGate(listener)
    fun getSuspects(): List<SuspectProfile> = reconciliationEngine.getAllSuspects()
    fun getSuspect(player: UUID): SuspectProfile? = reconciliationEngine.getSuspect(player)
    fun clearSuspect(player: UUID) = reconciliationEngine.clearSuspect(player)

    fun confirmSuspect(player: UUID, confirmedBy: String? = null, reason: String? = null) =
        reconciliationEngine.confirmSuspect(player, confirmedBy, reason)
    fun suspicionRecord(player: UUID): SuspicionRecord? = reconciliationEngine.suspicionRecord(player)
    fun allSuspicionRecords(): List<SuspicionRecord> = reconciliationEngine.allSuspicionRecords()
    /** Clears suspicion and removes the player from the suspect list, unlike [clearSuspect]. */
    fun clearVerdict(player: UUID) = reconciliationEngine.clearVerdict(player)
    /** Current effective suspicion, 0 to 100. */
    fun suspicionOf(player: UUID): Double = reconciliationEngine.suspicionOf(player)

    suspend fun publishAlertEvent(alert: DupeAlert) = ledgerStorage.publishAlertEvent(alert)

    suspend fun savePendingEnforcement(record: PendingEnforcement) = ledgerStorage.savePendingEnforcement(record)
    suspend fun getPendingEnforcements(player: UUID): List<PendingEnforcement> = ledgerStorage.getPendingEnforcements(player)
    suspend fun deletePendingEnforcement(player: UUID, material: Material) = ledgerStorage.deletePendingEnforcement(player, material)
    suspend fun clearPendingEnforcements(player: UUID) = ledgerStorage.clearPendingEnforcements(player)

    /** Keeps a scheduled reload from reading the key file halfway through a rotation. */
    private val keyringMutex = Mutex()

    suspend fun rotateSigningKey(): MarkKeyring.RotateResult = keyringMutex.withLock {
        val result = MarkKeyring.rotate(
            plugin.dataFolder, ledgerStorage, logger,
            acceptV1Override = acceptV1Override,
            flagUnknownKeysAsForged = flagUnknownKeysAsForged
        )
        ownershipManager.updateSigner(result.signer)
        runCatching { ledgerStorage.publishKeyringEvent() }
        result
    }

    suspend fun retireSigningKey(keyId: String): MarkKeyring.RetireResult = keyringMutex.withLock {
        val result = MarkKeyring.retire(
            plugin.dataFolder, ledgerStorage, logger, keyId,
            acceptV1Override = acceptV1Override,
            flagUnknownKeysAsForged = flagUnknownKeysAsForged
        )
        if (result is MarkKeyring.RetireResult.Retired) {
            ownershipManager.updateSigner(result.signer)
            runCatching { ledgerStorage.publishKeyringEvent() }
        }
        result
    }

    suspend fun reloadSharedKeyring(): Boolean = keyringMutex.withLock {
        if (!ownershipManager.signing) return@withLock false
        val loaded = MarkKeyring.load(
            plugin.dataFolder, ledgerStorage, logger,
            acceptV1Override = acceptV1Override,
            flagUnknownKeysAsForged = flagUnknownKeysAsForged,
            graceDays = keyRotationGraceDays
        )
        ownershipManager.updateSigner(loaded.signer)
        loaded.adopted || loaded.retiredOnLoad.isNotEmpty()
    }

    internal fun hopperDiagnostics(): HopperAutomationListener.HopperDiagnostics =
        eventHandler.hopperDiagnostics()

    suspend fun backupTo(targetFile: java.io.File): BackupResult = ledgerStorage.backupTo(targetFile)

    suspend fun compactHistory(cutoffMs: Long, archiveDir: java.io.File?): CompactionResult =
        ledgerStorage.compactHistory(cutoffMs, archiveDir)

    private val joinBaseline = JoinBaseline(ledgerStorage, settleTracker)

    /** Snapshots on the player's thread; this coroutine runs on Dispatchers.IO. */
    /** Returns true when this join wrote the player's first baseline. */
    suspend fun baselineIfNew(player: Player): Boolean =
        joinBaseline.run(player.uniqueId) { reconciliationEngine.snapshotOwned(player) }

    /**
     * Record that the plugin took a surplus back out of a player's inventory. Quantity is zero
     * on purpose: the removal cancels a surplus the balance never counted, so only the history
     * entry is wanted.
     */
    suspend fun recordEnforcement(player: UUID, material: Material, amount: Int, severity: String) {
        ledgerStorage.appendBuilt(
            player = player,
            action = LedgerAction.RECONCILE,
            material = material,
            quantity = 0,
            metadata = LedgerMetadata(notes = "ENFORCED_REMOVAL:$amount:$severity")
        )
    }

    /**
     * Re-check every online player on a timer, catching dupes that never trigger a pickup.
     * Each check still respects the per-player cooldown, so a sweep never doubles up with a
     * pickup-triggered check.
     */
    private fun startPeriodicSweep() {
        if (sweepIntervalMinutes <= 0) {
            logger.info("[CoC] Periodic balance sweep disabled (interval set to 0)")
            return
        }
        val intervalMs = sweepIntervalMinutes * 60_000L
        sweepJob = scope.launch {
            // Offset the first pass so a restart does not scan everyone during the join rush.
            delay(intervalMs)
            while (isActive) {
                try {
                    sweepOnce()
                } catch (e: Exception) {
                    logger.warning("[CoC] Balance sweep error: ${e.message}")
                    com.esmpfun.antidupe.util.ErrorReporter.report("balance-sweep", e)
                }
                delay(intervalMs)
            }
        }
        logger.info("[CoC] Periodic balance sweep every $sweepIntervalMinutes min")
    }

    private suspend fun sweepOnce() {
        val players = onlinePlayersSnapshot()
        if (players.isEmpty()) return
        logger.fine("[CoC] Balance sweep starting for ${players.size} player(s)")
        for (player in players) {
            if (!player.isOnline) continue
            reconciliationEngine.reconcileAsync(player)
            if (sweepStaggerMs > 0) delay(sweepStaggerMs)
        }
    }

    /** On Folia the player list is not safe to walk off the global region thread. */
    internal suspend fun onlinePlayersSnapshot(): List<Player> =
        suspendCancellableCoroutine { cont ->
            scheduler.runMain(Runnable {
                if (!cont.isActive) return@Runnable
                try {
                    val players = plugin.server.onlinePlayers.toList()
                    if (cont.isActive) cont.resume(players)
                } catch (t: Throwable) {
                    if (cont.isActive) cont.resumeWithException(t)
                }
            })
        }

    private fun startMaintenance() {
        maintenanceJob = scope.launch {
            while (isActive) {
                delay(300_000)
                try {
                    witnessManager.pruneHistory()
                    ledgerStorage.pruneRecentWindows()
                    // 30 days: long enough to catch latent chunk-load dupes, short enough to
                    // bound disk use.
                    ledgerStorage.prunePickupHistory(30L * 86_400_000L)
                    ledgerStorage.prunePendingEnforcements(com.esmpfun.antidupe.enforce.EnforcementService.PENDING_TTL_MS)
                    onMaintenanceHook?.invoke()
                    eventHandler.pruneAuthorizedDrops()
                    eventHandler.pruneHopperTrail()
                    reconciliationEngine.pruneMaintenance()
                    deliveries?.pruneMaintenance()
                    // Decays transient heat and earned suspicion floor.
                    reconciliationEngine.decaySuspicion()
                    val now = System.currentTimeMillis()
                    if (keyRotationGraceDays > 0 && now - lastKeyRetirementAt >= KEY_RETIREMENT_INTERVAL_MS) {
                        lastKeyRetirementAt = now
                        reloadSharedKeyring()
                    }
                    if (retentionDays > 0 && now - lastCompactionAt >= 86_400_000L) {
                        lastCompactionAt = now
                        val cutoff = now - retentionDays.toLong() * 86_400_000L
                        val archiveDir = if (archivePruned) java.io.File(plugin.dataFolder, "archives") else null
                        val compacted = compactHistory(cutoff, archiveDir)
                        if (compacted.entriesPruned > 0) {
                            val archiveNote = compacted.archiveFile?.let { " (archived to ${it.name})" }.orEmpty()
                            logger.info("[CoC] Compacted ${compacted.entriesPruned} old ledger entry/entries across ${compacted.playersCompacted} player(s)$archiveNote")
                        }
                    }
                    logger.fine("[CoC] Maintenance completed")
                } catch (e: Exception) {
                    logger.warning("[CoC] Maintenance error: ${e.message}")
                    com.esmpfun.antidupe.util.ErrorReporter.report("maintenance", e)
                }
            }
        }
    }

    /**
     * Must run before the shutdown drain: these loops never finish on their own, so waiting on
     * in-flight ledger writes would block until it timed out.
     */
    fun stopBackgroundJobs() {
        maintenanceJob?.cancel()
        sweepJob?.cancel()
        seedJob?.cancel()
        verifyJob?.cancel()
    }

    fun shutdown() {
        stopBackgroundJobs()
        eventHandler.unregisterListeners()
        deliveries?.let { HandlerList.unregisterAll(it) }
        ledgerStorage.close()
        logger.info("[CoC] Item tracking shutdown complete")
    }

    suspend fun getSystemStats(): SystemStats {
        val tip = getChainTip()
        val suspects = getSuspects()
        return SystemStats(
            chainTipId = tip?.lastEntryId,
            chainTipHash = tip?.lastHash,
            activeSuspects = suspects.size,
            suspectNames = suspects.map { it.playerName },
            degradedHooks = eventHandler.degradedHooks
        )
    }
}

data class SystemStats(
    val chainTipId: UUID?,
    val chainTipHash: String?,
    val activeSuspects: Int,
    val suspectNames: List<String>,
    val degradedHooks: List<String> = emptyList()
)
