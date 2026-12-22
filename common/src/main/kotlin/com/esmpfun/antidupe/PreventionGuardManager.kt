package com.esmpfun.antidupe

import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.platform.PlatformScheduler
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.entity.Player
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.plugin.Plugin
import java.io.File
import java.util.logging.Logger

/**
 * Manages registration and live reloading of all blocking prevention guards so toggling any
 * `prevent-*` switch in `config.yml` applies on `/adp reload` without dropping state on
 * guards whose settings did not change.
 */
internal class PreventionGuardManager(
    private val plugin: Plugin,
    private val scheduler: PlatformScheduler,
    private val logger: Logger,
    private val alert: (DupeAlert) -> Unit,
    private val serverRoot: File,
    private val platform: ServerConfigAuditor.ServerPlatform,
    private val onlineMode: Boolean,
    private val registerListener: (Listener) -> Unit = { plugin.server.pluginManager.registerEvents(it, plugin) },
    private val unregisterListener: (Listener) -> Unit = { HandlerList.unregisterAll(it) },
    private val registerPaperHooks: (Listener) -> Unit = { listener ->
        when (listener) {
            is DuperPreventionListener -> listener.registerPaperListeners(plugin)
            is RevertedPlacementGuard -> listener.registerPaperListeners(plugin)
        }
    },
    private val onlinePlayers: () -> Collection<Player> = { plugin.server.onlinePlayers }
) {

    data class GuardConfig(
        val rail: Boolean,
        val carpet: Boolean,
        val gravity: Boolean,
        val tnt: Boolean,
        val stringDuper: Boolean,
        val desync: Boolean,
        val hiddenMenu: Boolean,
        val reverted: Boolean,
        val disconnect: Boolean,
        val shutdown: Boolean,
        val pistonDuping: Boolean
    ) {
        val coreEnabled: Boolean get() = rail || carpet || gravity || tnt || desync || stringDuper

        fun coreKey(): List<Boolean> = listOf(rail, carpet, gravity, tnt, stringDuper, desync, pistonDuping)

        fun activeLabels(): List<String> = listOfNotNull(
            "rail".takeIf { rail },
            "carpet".takeIf { carpet },
            "gravity".takeIf { gravity },
            "tnt".takeIf { tnt },
            "string".takeIf { stringDuper },
            "container-desync".takeIf { desync },
            "hidden-menu".takeIf { hiddenMenu },
            "reverted-placement".takeIf { reverted },
            "disconnect".takeIf { disconnect },
            "shutdown".takeIf { shutdown }
        )
    }

    @Volatile var lastAudit: ServerConfigAuditor.AuditResult? = null
        private set

    @Volatile var activeGuardLabels: List<String> = emptyList()
        private set

    private var appliedConfig: GuardConfig? = null
    private var coreListener: DuperPreventionListener? = null
    private var hiddenMenuGuard: HiddenMenuGuard? = null
    private var revertedGuard: RevertedPlacementGuard? = null
    private var disconnectGuard: DisconnectGuard? = null

    @Synchronized
    fun apply(config: FileConfiguration, logAlways: Boolean = true): ServerConfigAuditor.AuditResult {
        val rail = config.getBoolean("prevent-rail-dupers", true)
        val carpet = config.getBoolean("prevent-carpet-dupers", true)
        val gravity = config.getBoolean("prevent-gravity-dupers", true)
        val tnt = config.getBoolean("prevent-tnt-dupers", true)
        val stringDuper = config.getBoolean("prevent-string-dupers", true)
        val desync = config.getBoolean("prevent-container-desync-dupers", true)
        val hiddenMenu = config.getBoolean("prevent-hidden-menu-dupers", true)
        val reverted = config.getBoolean("prevent-reverted-placement-dupers", true)
        val disconnect = config.getBoolean("prevent-disconnect-dupers", true)
        val shutdown = config.getBoolean("prevent-shutdown-dupers", true)

        val audit = ServerConfigAuditor.audit(
            serverRoot = serverRoot,
            platform = platform,
            onlineMode = onlineMode,
            guards = ServerConfigAuditor.GuardFlags(rail, carpet, gravity, tnt, stringDuper)
        )
        lastAudit = audit

        val next = GuardConfig(
            rail = rail,
            carpet = carpet,
            gravity = gravity,
            tnt = tnt,
            stringDuper = stringDuper,
            desync = desync,
            hiddenMenu = hiddenMenu,
            reverted = reverted,
            disconnect = disconnect,
            shutdown = shutdown,
            pistonDuping = audit.pistonDuping
        )
        val prev = appliedConfig
        val configChanged = prev != next

        if (logAlways || configChanged) {
            ServerConfigAuditor.logResult(audit, logger)
        }

        // Core DuperPreventionListener: recreate only when any of its flags or pistonDuping changed.
        if (prev == null || prev.coreKey() != next.coreKey()) {
            coreListener?.let(unregisterListener)
            coreListener = null
            if (next.coreEnabled) {
                val listener = DuperPreventionListener(
                    preventRail = rail,
                    preventCarpet = carpet,
                    preventGravity = gravity,
                    preventTnt = tnt,
                    preventContainerDesync = desync,
                    scheduler = scheduler,
                    logger = logger,
                    pistonDuping = next.pistonDuping,
                    preventString = stringDuper
                )
                // Remembered first, so a failure below cannot leave a listener nobody can unregister.
                coreListener = listener
                registerListener(listener)
                registerPaperHooks(listener)
                if (desync) listener.seedOpenContainers(onlinePlayers())
            }
        }

        val hiddenMenuConfig = HiddenMenuGuard.Config(
            baseGraceMs = config.getLong("hidden_menu.base_grace_ms", HiddenMenuGuard.BASE_GRACE_MS),
            maxGraceMs = config.getLong("hidden_menu.max_grace_ms", HiddenMenuGuard.MAX_GRACE_MS),
            notifyPlayer = config.getBoolean("hidden_menu.notify_player", false)
        ).clamped()

        // Independent guards: keep existing instance untouched when its toggle did not flip.
        if (hiddenMenu) {
            val guard = hiddenMenuGuard ?: HiddenMenuGuard(logger, alert, scheduler).also {
                registerListener(it)
                hiddenMenuGuard = it
            }
            guard.config = hiddenMenuConfig
        } else if (hiddenMenuGuard != null) {
            unregisterListener(hiddenMenuGuard!!)
            hiddenMenuGuard = null
        }

        if (reverted && revertedGuard == null) {
            val guard = RevertedPlacementGuard(scheduler, logger, alert)
            registerListener(guard)
            registerPaperHooks(guard)
            revertedGuard = guard
        } else if (!reverted && revertedGuard != null) {
            unregisterListener(revertedGuard!!)
            revertedGuard = null
        }

        if (disconnect && disconnectGuard == null) {
            disconnectGuard = DisconnectGuard(logger, alert).also(registerListener)
        } else if (!disconnect && disconnectGuard != null) {
            unregisterListener(disconnectGuard!!)
            disconnectGuard = null
        }

        appliedConfig = next
        val active = next.activeLabels()
        activeGuardLabels = active

        if (logAlways || configChanged) {
            if (active.isEmpty()) logger.info("Duper prevention fully disabled in config")
            else logger.info("Duper prevention active: ${active.joinToString(", ")}")
        }
        return audit
    }

    @Synchronized
    fun shutdown() {
        coreListener?.let(unregisterListener)
        hiddenMenuGuard?.let(unregisterListener)
        revertedGuard?.let(unregisterListener)
        disconnectGuard?.let(unregisterListener)
        coreListener = null
        hiddenMenuGuard = null
        revertedGuard = null
        disconnectGuard = null
        appliedConfig = null
        activeGuardLabels = emptyList()
    }
}
