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
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockPlaceEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryCloseEvent
import org.bukkit.event.inventory.InventoryDragEvent
import org.bukkit.event.inventory.InventoryOpenEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerEditBookEvent
import org.bukkit.event.player.PlayerInteractEntityEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemHeldEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.event.player.PlayerToggleSprintEvent
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Catches a client that hid a menu without telling the server ("close without packet"), the
 * first step of most plugin menu dupes: the server keeps the menu open while the player acts in
 * the world. A vanilla client sends the close packet before it can do any of the actions below,
 * so the action is cancelled and the menu closed server-side, as if the client had closed it.
 *
 * Only actions that arrive straight from a client packet count. Plugins fire fake place, break
 * and interact events for protection checks, and menu plugins run commands through
 * `Player.chat`, both while a menu is legitimately open.
 */
class HiddenMenuGuard(
    private val logger: Logger,
    private val alert: (DupeAlert) -> Unit
) : Listener {

    private val openedAt = ConcurrentHashMap<UUID, Long>()
    /** Players who clicked inside the menu since it opened, so their game is showing it. */
    private val clickedIn = ConcurrentHashMap.newKeySet<UUID>()
    private val lastAlertAt = ConcurrentHashMap<UUID, Long>()

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        openedAt[event.player.uniqueId] = System.currentTimeMillis()
        clickedIn.remove(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        openedAt.remove(event.player.uniqueId)
        clickedIn.remove(event.player.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuClick(event: InventoryClickEvent) {
        if (openedAt.containsKey(event.whoClicked.uniqueId)) clickedIn.add(event.whoClicked.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onMenuDrag(event: InventoryDragEvent) {
        if (openedAt.containsKey(event.whoClicked.uniqueId)) clickedIn.add(event.whoClicked.uniqueId)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        openedAt.remove(event.player.uniqueId)
        clickedIn.remove(event.player.uniqueId)
        lastAlertAt.remove(event.player.uniqueId)
    }

    // Not ignoreCancelled: Bukkit reports every click into the air as already cancelled.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action == Action.PHYSICAL) return
        // Not Action.isLeftClick(): that one is Paper-only.
        val left = event.action == Action.LEFT_CLICK_AIR || event.action == Action.LEFT_CLICK_BLOCK
        check(event.player, event, if (left) "hit" else "use")
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) = check(event.player, event, "use")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onAttack(event: EntityDamageByEntityEvent) {
        val player = event.damager as? Player ?: return
        check(player, event, "hit")
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onBreak(event: BlockBreakEvent) = check(event.player, event, "break")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onPlace(event: BlockPlaceEvent) = check(event.player, event, "place")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onDrop(event: PlayerDropItemEvent) = check(event.player, event, "drop")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onHotbar(event: PlayerItemHeldEvent) = check(event.player, event, "hotbar")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSwapHands(event: PlayerSwapHandItemsEvent) = check(event.player, event, "swap")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onCommand(event: PlayerCommandPreprocessEvent) = check(event.player, event, "command")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSneak(event: PlayerToggleSneakEvent) {
        if (event.isSneaking) check(event.player, event, "sneak")
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSprint(event: PlayerToggleSprintEvent) {
        if (event.isSprinting) check(event.player, event, "sprint")
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onEditBook(event: PlayerEditBookEvent) = check(event.player, event, "edit")

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onSignChange(event: SignChangeEvent) = check(event.player, event, "edit")

    private fun check(player: Player, event: Cancellable, action: String) {
        val since = openedAt[player.uniqueId] ?: return
        val menu = player.openInventory.topInventory.type
        if (menu == InventoryType.CRAFTING || menu == InventoryType.CREATIVE) {
            openedAt.remove(player.uniqueId, since)
            return
        }
        val now = System.currentTimeMillis()
        val grace = inGrace(since, now, player.ping, player.uniqueId in clickedIn)
        if (!mayClose(action, grace, ::fromClientPacket) {
                ApiEvents.stepAside(Protection.HIDDEN_MENU, player, player.location)
            }) return
        if (grace) {
            player.closeInventory()
            openedAt.remove(player.uniqueId, since)
            return
        }

        event.isCancelled = true
        player.closeInventory()
        openedAt.remove(player.uniqueId)
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("hidden_menu")

        val last = lastAlertAt[player.uniqueId]
        if (last != null && now - last < ALERT_EVERY_MS) return
        lastAlertAt[player.uniqueId] = now
        val held = player.inventory.itemInMainHand.type
        val doing = CONSOLE_ACTIONS[action] ?: action
        logger.warning("[DuperPrevention] ${player.name} tried to $doing while a ${menu.name} menu was still " +
            "open on the server. Their game hid the menu without closing it, which is how most plugin menu " +
            "dupes start. The action was stopped and the menu closed.")
        alert(DupeAlert(
            type = AlertType.HIDDEN_MENU,
            player = player.uniqueId,
            playerName = player.name,
            material = held,
            details = "Tried to $doing while a ${menu.name} menu was hidden but still open on the server",
            severity = Severity.HIGH,
            timestamp = now,
            messageKey = "alerts.hidden-menu",
            placeholders = mapOf(
                "action" to action,
                "menu" to menu.name
            )
        ))
    }

    companion object {
        private val PACKET_LISTENERS = setOf("ServerGamePacketListenerImpl", "PlayerConnection")

        /** Client packet handlers a vanilla client cannot trigger while a menu screen is open. */
        private val WORLD_ACTION_HANDLERS = setOf(
            "handleUseItemOn", "handleUseItem", "handleInteract", "handleAttack", "handlePunch",
            "handleAnimate", "handlePlayerAction", "handleSetCarriedItem", "handlePickItemFromBlock",
            "handlePickItemFromEntity", "performUnsignedChatCommand", "performSignedChatCommand",
            "handleChatCommand", "handleSignedChatCommand", "handlePlayerInput", "handlePlayerCommand",
            "handleEditBook", "handleSignUpdate", "updateSignText"
        )

        /** The same handlers' packets, for Spigot before 26.1, where every handler is named a(). */
        private val WORLD_ACTION_PACKETS = setOf(
            "PacketPlayInUseItem", "PacketPlayInBlockPlace", "PacketPlayInUseEntity", "PacketPlayInBlockDig",
            "PacketPlayInHeldItemSlot", "PacketPlayInArmAnimation", "ServerboundPickItemFromBlockPacket",
            "ServerboundPickItemFromEntityPacket", "ServerboundChatCommandSignedPacket", "ServerboundChatCommandPacket",
            "ServerboundPlayerInputPacket", "ServerboundPlayerCommandPacket", "PacketPlayInEntityAction",
            "ServerboundEditBookPacket", "PacketPlayInBEdit", "ServerboundSignUpdatePacket", "PacketPlayInUpdateSign"
        )

        /** Console lines stay English whatever the server language. */
        private val CONSOLE_ACTIONS = mapOf(
            "use" to "use an item or block", "hit" to "hit something", "break" to "break a block",
            "place" to "place a block", "drop" to "drop an item", "hotbar" to "switch hotbar slot",
            "swap" to "swap hands", "command" to "run a command",
            "sneak" to "sneak", "sprint" to "sprint", "edit" to "edit a book or sign"
        )

        private val GRACE_CLOSE_ACTIONS = setOf("command", "drop", "swap", "edit")

        private const val BASE_GRACE_MS = 1_000L
        private const val MAX_GRACE_MS = 3_000L
        private const val ALERT_EVERY_MS = 30_000L

        /**
         * Packets the client sent before it saw the menu open are legitimate, so the window
         * covers a round trip on top of a fixed margin.
         */
        fun graceMs(pingMs: Int): Long = (BASE_GRACE_MS + 2L * pingMs.coerceAtLeast(0)).coerceAtMost(MAX_GRACE_MS)

        /**
         * High-impact actions arriving inside the grace window still silently close the menu so
         * fast macros cannot interact with both the world and a hidden menu.
         */
        fun shouldCloseInGrace(action: String): Boolean = action in GRACE_CLOSE_ACTIONS

        internal fun mayClose(action: String, grace: Boolean, fromClient: () -> Boolean, exempt: () -> Boolean): Boolean =
            (!grace || shouldCloseInGrace(action)) && fromClient() && !exempt()

        /**
         * A click inside the menu proves the game already shows it, and packets arrive in the
         * order they were sent, so any world action after that click was made with the menu open.
         */
        fun inGrace(openedAt: Long, now: Long, pingMs: Int, clickedInMenu: Boolean): Boolean =
            !clickedInMenu && now - openedAt < graceMs(pingMs)

        private val walker = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)

        /**
         * True when the event comes straight from one of those client packets. A plugin running
         * a command through Player.chat goes through the same handler, so that is ruled out.
         * On a server with other names nothing matches, and the guard stays silent.
         */
        private fun fromClientPacket(): Boolean = walker.walk { frames ->
            var client = false
            for (frame in frames) {
                val cls = frame.declaringClass
                if (cls.simpleName == "CraftPlayer" && cls.name.startsWith("org.bukkit.craftbukkit.")) {
                    if (frame.methodName == "chat" || frame.methodName == "performCommand") return@walk false
                    continue
                }
                if (client || cls.simpleName !in PACKET_LISTENERS) continue
                if (frame.methodName in WORLD_ACTION_HANDLERS) {
                    client = true
                    continue
                }
                val type = frame.methodType
                val params = type.parameterArray()
                client = (params.isNotEmpty() && params[0].simpleName in WORLD_ACTION_PACKETS) ||
                    // Older Spigot's unsigned command handler: private void b(String).
                    (cls.simpleName == "PlayerConnection" && params.size == 1 &&
                        params[0] == String::class.java && type.returnType() == Void.TYPE)
            }
            client
        }
    }
}
