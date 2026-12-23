package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.UUID
import java.util.logging.Logger

/**
 * Facade coordinating the four ledger item-flow domain listeners:
 * [ContainerStationListener], [HopperAutomationListener], [DropsAndPickupsListener], and
 * [WorldAndEntityListener].
 */
class LedgerEventHandler(
    private val plugin: Plugin,
    ledgerStorage: LedgerStorage,
    ownershipManager: OwnershipManager,
    reconciliationEngine: ReconciliationEngine,
    witnessManager: WitnessManager,
    trackedMaterials: Set<Material>,
    private val logger: Logger,
    scope: CoroutineScope,
    private val scheduler: PlatformScheduler,
    reconcileOnPickup: Boolean = true,
    reconcileOnInventoryClose: Boolean = false,
    flagSuspiciousPatterns: Boolean = true,
    private val hopperMode: HopperMode = HopperMode.LOG,
    private val blockCollectToCursor: Boolean = false,
    settle: SettleTracker = SettleTracker(),
    worldStock: WorldStock? = null,
    hopperLogWindowMs: Long = 60_000L,
    maxHopperTrailEntries: Int = 10_000,
) : Listener {

    enum class HopperMode {
        OFF,
        LOG,
        LOG_ENDPOINTS,
        BLOCK,
        BLOCK_SHULKERS
    }

    internal val core = LedgerFlowCore(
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
        settle = settle,
        worldStock = worldStock,
        hopperLogWindowMs = hopperLogWindowMs,
        maxHopperTrailEntries = maxHopperTrailEntries,
    )

    internal val containerStation = ContainerStationListener(core)
    internal val hopperAutomation = HopperAutomationListener(core)
    internal val dropsAndPickups = DropsAndPickupsListener(core)
    internal val worldAndEntity = WorldAndEntityListener(core)
    internal val sulfurCubeListener = SulfurCubeLedgerListener(core)
    internal val paperListeners = PaperLedgerListeners(core)

    private val registeredListeners = mutableListOf<Listener>()
    private var hopperModeListener: Listener? = null
    private var collectBlockerListener: Listener? = null

    /** Set while the server stops: every menu is closed then, and nobody is left to check. */
    var shuttingDown: Boolean
        get() = core.shuttingDown
        set(value) { core.shuttingDown = value }

    val degradedHooks: List<String> get() = paperListeners.degradedHooks

    internal fun hopperDiagnostics(): HopperAutomationListener.HopperDiagnostics = hopperAutomation.diagnostics()

    private fun registerSub(listener: Listener) {
        registeredListeners.add(listener)
        plugin.server.pluginManager.registerEvents(listener, plugin)
    }

    fun registerCoreListeners() {
        registerSub(containerStation)
        registerSub(dropsAndPickups)
        registerSub(worldAndEntity)
        registerSub(hopperAutomation.createPartialPickupHook())
    }

    fun registerCollectBlocker() {
        collectBlockerListener?.let {
            HandlerList.unregisterAll(it)
            registeredListeners.remove(it)
            collectBlockerListener = null
        }
        if (!core.blockCollectToCursor) return
        val listener = containerStation.createCollectBlocker()
        collectBlockerListener = listener
        registerSub(listener)
        logger.info("[Ledger] Double-click gather is blocked for watched items in containers")
    }

    fun registerHopperListener() {
        hopperModeListener?.let {
            HandlerList.unregisterAll(it)
            registeredListeners.remove(it)
            hopperModeListener = null
        }
        val listener = hopperAutomation.createModeListener() ?: return
        hopperModeListener = listener
        registerSub(listener)
        logger.info("[Ledger] Automated-transfer tracking: ${core.hopperMode.name}")
    }

    fun reloadRuntimeSettings(
        reconcileOnPickup: Boolean,
        reconcileOnInventoryClose: Boolean,
        flagSuspiciousPatterns: Boolean,
        hopperMode: HopperMode,
        blockCollectToCursor: Boolean,
        hopperLogWindowMs: Long,
        maxHopperTrailEntries: Int
    ) {
        val hopperChanged = core.hopperMode != hopperMode
        val collectChanged = core.blockCollectToCursor != blockCollectToCursor
        core.reconcileOnPickup = reconcileOnPickup
        core.reconcileOnInventoryClose = reconcileOnInventoryClose
        core.flagSuspiciousPatterns = flagSuspiciousPatterns
        core.hopperMode = hopperMode
        core.blockCollectToCursor = blockCollectToCursor
        core.hopperLogWindowMs = hopperLogWindowMs
        core.maxHopperTrailEntries = maxHopperTrailEntries
        if (hopperChanged) registerHopperListener()
        if (collectChanged) registerCollectBlocker()
    }

    fun registerPaperOnlyListeners() {
        paperListeners.registerOptional(
            register = ::registerSub,
            createSpigotBeacon = containerStation::createSpigotBeaconListener,
            sulfurCubeListener = sulfurCubeListener,
        )
    }

    fun unregisterListeners() {
        HandlerList.unregisterAll(this)
        registeredListeners.forEach { HandlerList.unregisterAll(it) }
        registeredListeners.clear()
        hopperModeListener = null
        collectBlockerListener = null
    }

    fun pruneHopperTrail() {
        hopperAutomation.pruneHopperTrail()
    }

    fun pruneAuthorizedDrops() {
        core.dropRegistry.pruneAuthorizedDrops()
        worldAndEntity.pruneCaches()
    }

    internal fun claimCarried(player: Player) {
        dropsAndPickups.claimCarried(player)
    }

    /**
     * Gives [player] the mark on the unmarked tracked items they carry and credits them, so the
     * marked items are not read as a surplus. Player's thread only. Returns how many were marked.
     */
    fun fixStacks(player: Player): Int {
        val claimed = core.ownershipManager.claimUnmarked(player, core::isTracked)
        val meta = LedgerMetadata.fromLocation(player.location).copy(notes = "FIXSTACKS")
        for ((material, n) in claimed) core.appendAsync(player.uniqueId, LedgerAction.ADMIN_GIVE, material, n, meta)
        return claimed.values.sum()
    }

    /**
     * Another plugin declared a grant of items it hands out unmarked; they get the player's mark,
     * so they are counted as held and come off the record again when they leave.
     */
    fun claimGranted(playerId: UUID, material: Material, amount: Int) {
        val player = plugin.server.getPlayer(playerId) ?: return
        scheduler.runForEntity(player, Runnable { core.retagLater(player, material, amount) })
    }

    /** Settles like a normal drop, so whoever picks the items up is credited once. */
    fun recordOverflowDrop(player: Player, stack: ItemStack, source: String) {
        core.authorizeItemAndContents(stack, player.location, player.uniqueId, source)
        core.stockOut(core.tally(stack))
    }
}
