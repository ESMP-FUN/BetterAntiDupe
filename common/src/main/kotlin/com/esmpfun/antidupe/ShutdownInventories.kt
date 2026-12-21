package com.esmpfun.antidupe

import org.bukkit.Bukkit
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.server.PluginDisableEvent

/**
 * Folia can stop ticking regions before the final disable. Close on the owning thread at
 * disconnect when possible. PluginDisableEvent is the last opportunity to enqueue work
 * before JavaPlugin clears its enabled flag. Never wait for a region from the shutdown thread.
 */
internal class ShutdownInventories(private val plugin: BetterAntiDupe) : Listener {
    @EventHandler(priority = EventPriority.LOWEST)
    fun onQuit(event: PlayerQuitEvent) {
        if (Bukkit.isStopping()) {
            plugin.getChainOfCustody()?.beginShutdown()
            close(listOf(event.player))
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onDisable(event: PluginDisableEvent) {
        if (event.plugin === plugin) {
            plugin.getChainOfCustody()?.beginShutdown()
            close(plugin.server.onlinePlayers.toList())
        }
    }

    fun close(players: Collection<Player>) {
        plugin.getChainOfCustody()?.beginShutdown()
        if (!plugin.config.getBoolean("prevent-shutdown-dupers", true)) return
        for (player in players) {
            closeSafely(
                ownsPlayer = { !plugin.scheduler.isFolia || Bukkit.isOwnedByCurrentRegion(player) },
                enabled = { plugin.isEnabled },
                schedule = { task -> plugin.scheduler.runForEntity(player, task) },
                close = {
                    val wasOpen = player.openInventory.type != InventoryType.CRAFTING
                    player.closeInventory()
                    if (wasOpen) plugin.logger.fine("Closed ${player.name}'s open menu for shutdown")
                },
                failed = { plugin.logger.warning("Could not close ${player.name}'s menu for shutdown: ${it.message}") }
            )
        }
    }

    companion object {
        internal fun closeSafely(
            ownsPlayer: () -> Boolean, enabled: () -> Boolean, schedule: (Runnable) -> Unit,
            close: () -> Unit, failed: (Exception) -> Unit,
            beforeClose: () -> Unit = {}
        ) {
            beforeClose()
            val task = Runnable {
                try { close() } catch (e: Exception) { failed(e) }
            }
            try {
                when {
                    ownsPlayer() -> task.run()
                    enabled() -> schedule(task)
                    else -> failed(IllegalStateException("player region is no longer schedulable"))
                }
            } catch (e: Exception) {
                failed(e)
            }
        }
    }
}
