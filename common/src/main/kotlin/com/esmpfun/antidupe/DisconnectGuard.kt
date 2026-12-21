package com.esmpfun.antidupe

import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import org.bukkit.entity.Player
import org.bukkit.event.Cancellable
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.enchantment.EnchantItemEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityShootBowEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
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
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.player.PlayerTakeLecternBookEvent
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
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
class DisconnectGuard(
    private val logger: Logger,
    private val alert: (DupeAlert) -> Unit = {}
) : Listener {

    private val logThrottle = KeyedThrottle(10_000L)
    private val alertThrottle = KeyedThrottle(30_000L)
    private val left = ConcurrentHashMap<UUID, WeakReference<Player>>()
    @Volatile private var clearActiveItemSupported = true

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
        if (gone(event.player, event, "use")) stopUsing(event.player)
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) { gone(event.player, event, "use") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) { gone(event.player, event, "drop") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSwap(event: PlayerSwapHandItemsEvent) { gone(event.player, event, "swap") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onClick(event: InventoryClickEvent) { (event.whoClicked as? Player)?.let { gone(it, event, "inventory") } }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDrag(event: InventoryDragEvent) { (event.whoClicked as? Player)?.let { gone(it, event, "inventory") } }

    /** A queued /sell or /ah sell would hand a plugin items the save already wrote down. */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onCommand(event: org.bukkit.event.player.PlayerCommandPreprocessEvent) { gone(event.player, event, "command") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockPlace(event: BlockPlaceEvent) { gone(event.player, event, "place") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBlockBreak(event: BlockBreakEvent) { gone(event.player, event, "break") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEmpty(event: PlayerBucketEmptyEvent) { gone(event.player, event, "bucket") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketFill(event: PlayerBucketFillEvent) { gone(event.player, event, "bucket") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBucketEntity(event: PlayerBucketEntityEvent) { gone(event.player, event, "bucket") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onArmorStand(event: PlayerArmorStandManipulateEvent) { gone(event.player, event, "armor-stand") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onLecternTake(event: PlayerTakeLecternBookEvent) { gone(event.player, event, "lectern") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEditBook(event: PlayerEditBookEvent) { gone(event.player, event, "edit") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSignChange(event: SignChangeEvent) { gone(event.player, event, "edit") }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onProjectileLaunch(event: ProjectileLaunchEvent) {
        (event.entity.shooter as? Player)?.let { gone(it, event, "projectile") }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onShootBow(event: EntityShootBowEvent) {
        (event.entity as? Player)?.let { gone(it, event, "projectile") }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onAttack(event: EntityDamageByEntityEvent) {
        (event.damager as? Player)?.let { gone(it, event, "attack") }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHangingBreak(event: HangingBreakByEntityEvent) {
        (event.remover as? Player)?.let { gone(it, event, "attack") }
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEnchant(event: EnchantItemEvent) {
        gone(event.enchanter, event, "enchant")
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onConsume(event: PlayerItemConsumeEvent) {
        gone(event.player, event, "consume")
    }

    /** True, and the action cancelled, when the player was already saved and removed. */
    private fun gone(player: Player, event: Cancellable, action: String): Boolean {
        // isOnline is still true during the quit event itself, so only later actions count.
        if (left[player.uniqueId]?.get() !== player || player.isOnline) return false
        if (ApiEvents.stepAside(Protection.DISCONNECT, player, player.location)) return false
        event.isCancelled = true
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("disconnect")
        val doing = CONSOLE_ACTIONS[action] ?: action
        if (logThrottle.allow("${player.uniqueId}|$action")) {
            logger.warning("[DuperPrevention] ${player.name} tried to $doing after leaving the server. Their game " +
                "held the connection open past the save, which is how the bundle dupe works. The action was stopped.")
        }
        if (alertThrottle.allow(player.uniqueId.toString())) {
            alert(DupeAlert(
                type = AlertType.DISCONNECT_ACTION,
                player = player.uniqueId,
                playerName = player.name,
                material = player.inventory.itemInMainHand.type,
                details = "Tried to $doing after leaving the server",
                severity = Severity.HIGH,
                timestamp = System.currentTimeMillis(),
                messageKey = "alerts.disconnect-action",
                placeholders = mapOf("action" to action)
            ))
        }
        return true
    }

    private fun stopUsing(player: Player) {
        if (!clearActiveItemSupported) return
        try {
            if (player.activeItem.type.isAir) return
            player.clearActiveItem()
        } catch (_: NoSuchMethodError) {
            // Spigot has no way to stop an item in use.
            clearActiveItemSupported = false
        }
    }

    private companion object {
        val CONSOLE_ACTIONS = mapOf(
            "use" to "use an item or block",
            "drop" to "drop an item",
            "swap" to "swap hands",
            "inventory" to "use an inventory menu",
            "command" to "run a command",
            "place" to "place a block",
            "break" to "break a block",
            "bucket" to "use a bucket",
            "armor-stand" to "interact with an armor stand",
            "lectern" to "take a lectern book",
            "edit" to "edit a book or sign",
            "projectile" to "release a projectile",
            "attack" to "hit an entity",
            "enchant" to "enchant an item",
            "consume" to "consume an item"
        )
    }
}
