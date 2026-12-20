package com.esmpfun.antidupe

import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.player.PlayerArmorStandManipulateEvent
import org.bukkit.event.player.PlayerBucketEmptyEvent
import org.bukkit.event.player.PlayerBucketEntityEvent
import org.bukkit.event.player.PlayerBucketFillEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerEditBookEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * The "bundle dupe": a client stalls its own connection, gets kicked, and keeps sending packets
 * while the server has already saved and removed it. Paper before 26.2 still ticks such a player,
 * so a bundle being emptied keeps dropping its contents, and packets still queued can be handled.
 * Whatever leaves the inventory after the save exists twice.
 *
 * Only the player object that quit is matched, so NPC plugins' fake players, which are never
 * online either, are left alone.
 */
class DisconnectGuard(private val logger: Logger) : Listener {

    private val lastLogAt = AtomicLong(0)
    private val left = ConcurrentHashMap<UUID, WeakReference<Player>>()

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        if (left.size > 256) left.values.removeIf { it.get() == null }
        left[event.player.uniqueId] = WeakReference(event.player)
        stopUsing(event.player)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onJoin(event: PlayerJoinEvent) {
        left.remove(event.player.uniqueId)
    }

    // Not ignoreCancelled: Bukkit reports every click into the air as already cancelled, and
    // emptying a bundle into the air is the very action this has to stop.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteract(event: PlayerInteractEvent) {
        if (gone(event.player, event)) stopUsing(event.player)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSwap(event: PlayerSwapHandItemsEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onClick(event: InventoryClickEvent) { (event.whoClicked as? Player)?.let { gone(it, event) } }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) { (event.whoClicked as? Player)?.let { gone(it, event) } }

    /** A queued /sell or /ah sell would hand a plugin items the save already wrote down. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onCommand(event: org.bukkit.event.player.PlayerCommandPreprocessEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onArmorStand(event: PlayerArmorStandManipulateEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onLecternTake(event: PlayerTakeLecternBookEvent) { gone(event.player, event) }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEditBook(event: PlayerEditBookEvent) { gone(event.player, event) }

    /** True, and the action cancelled, when the player was already saved and removed. */
    private fun gone(player: Player, event: Cancellable): Boolean {
        // isOnline is still true during the quit event itself, so only later actions count.
        if (left[player.uniqueId]?.get() !== player || player.isOnline) return false
        event.isCancelled = true
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("disconnect")
        val now = System.currentTimeMillis()
        val prev = lastLogAt.get()
        if (now - prev >= 10_000 && lastLogAt.compareAndSet(prev, now)) {
            logger.warning("[DuperPrevention] ${player.name} kept acting after leaving the server. Their game " +
                "held the connection open past the save, which is how the bundle dupe works. The action was stopped.")
        }
        return true
    }

    private fun stopUsing(player: Player) {
        try {
            if (player.activeItem.type.isAir) return
            player.clearActiveItem()
        } catch (_: NoSuchMethodError) {
            // Spigot has no way to stop an item in use.
        }
    }
}
