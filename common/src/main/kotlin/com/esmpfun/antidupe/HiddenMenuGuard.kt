package com.esmpfun.antidupe

import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.integration.ApiEvents
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import org.bukkit.Material
import org.bukkit.entity.Entity
import org.bukkit.entity.ItemFrame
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
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerSwapHandItemsEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.player.PlayerToggleSneakEvent
import org.bukkit.event.player.PlayerToggleSprintEvent
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger
import kotlin.math.abs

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
    private val alert: (DupeAlert) -> Unit,
    private val scheduler: PlatformScheduler? = null
) : Listener {

    data class Config(
        val baseGraceMs: Long = BASE_GRACE_MS,
        val maxGraceMs: Long = MAX_GRACE_MS,
        val notifyPlayer: Boolean = false
    ) {
        fun clamped(): Config {
            val safeBase = baseGraceMs.coerceIn(MIN_BASE_GRACE_MS, MAX_CONFIG_BASE_GRACE_MS)
            val safeMax = maxGraceMs.coerceIn(maxOf(safeBase, MIN_BASE_GRACE_MS), MAX_CONFIG_GRACE_MS)
            return copy(baseGraceMs = safeBase, maxGraceMs = safeMax)
        }
    }

    @Volatile var config: Config = Config()
        set(value) { field = value.clamped() }

    internal class OpenSession(
        val openedAt: Long,
        private val menu: WeakReference<Any>,
        @Volatile var clicked: Boolean = false
    ) {
        fun matches(top: Any): Boolean = menu.get() === top
        fun isCleared(): Boolean = menu.get() == null
    }

    private val sessions = ConcurrentHashMap<UUID, OpenSession>()
    private val alertThrottle = KeyedThrottle(ALERT_EVERY_MS)
    private val playerNotifyThrottle = KeyedThrottle(PLAYER_NOTIFY_EVERY_MS)

    internal fun recordOpen(playerId: UUID, menu: Any, now: Long = System.currentTimeMillis()) {
        sessions[playerId] = OpenSession(now, WeakReference(menu))
    }

    internal fun recordClick(playerId: UUID, menu: Any) {
        val session = sessions[playerId] ?: return
        if (session.matches(menu)) session.clicked = true
    }

    internal fun recordClose(playerId: UUID, menu: Any) {
        val session = sessions[playerId] ?: return
        if (session.isCleared() || session.matches(menu)) sessions.remove(playerId, session)
    }

    internal fun hasClicked(playerId: UUID): Boolean = sessions[playerId]?.clicked == true

    internal fun isSessionInGrace(playerId: UUID, now: Long, pingMs: Int): Boolean {
        val session = sessions[playerId] ?: return false
        val cfg = config
        return inGrace(session.openedAt, now, pingMs, session.clicked, cfg.baseGraceMs, cfg.maxGraceMs)
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onOpen(event: InventoryOpenEvent) {
        recordOpen(event.player.uniqueId, event.view.topInventory)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onClose(event: InventoryCloseEvent) {
        recordClose(event.player.uniqueId, event.view.topInventory)
    }

    // LOWEST so a click handler that opens a replacement menu runs after this records the click
    // on the outgoing menu, keeping the new menu's grace window intact.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onMenuClick(event: InventoryClickEvent) {
        recordClick(event.whoClicked.uniqueId, event.view.topInventory)
    }

    @EventHandler(priority = EventPriority.LOWEST)
    fun onMenuDrag(event: InventoryDragEvent) {
        recordClick(event.whoClicked.uniqueId, event.view.topInventory)
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onQuit(event: PlayerQuitEvent) {
        sessions.remove(event.player.uniqueId)
        alertThrottle.remove(event.player.uniqueId.toString())
        playerNotifyThrottle.remove(event.player.uniqueId.toString())
    }

    // Not ignoreCancelled: Bukkit reports every click into the air as already cancelled.
    @EventHandler(priority = EventPriority.LOWEST)
    fun onInteract(event: PlayerInteractEvent) {
        if (event.action == Action.PHYSICAL) return
        // Not Action.isLeftClick(): that one is Paper-only.
        val left = event.action == Action.LEFT_CLICK_AIR || event.action == Action.LEFT_CLICK_BLOCK
        val storageRightClick = event.action == Action.RIGHT_CLICK_BLOCK &&
            isInteractiveStorageBlock(event.clickedBlock?.type)
        check(
            event.player,
            event,
            if (left) "hit" else "use",
            closeInGrace = if (left) shouldCloseInGrace("hit") else storageRightClick
        )
    }

    /**
     * One click on an entity can arrive as two packets, one per hand, and a shop NPC opens its menu
     * on the first. Only item frames, which store an item, may close a menu that just opened.
     */
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    fun onInteractEntity(event: PlayerInteractEntityEvent) =
        check(event.player, event, "use", closeInGrace = closesFreshMenu(event.rightClicked))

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

    @Suppress("DEPRECATION")
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onChat(event: org.bukkit.event.player.AsyncPlayerChatEvent) {
        if (!event.isAsynchronous) return
        val player = event.player
        val id = player.uniqueId
        val session = sessions[id] ?: return
        val chatAt = System.currentTimeMillis()
        if (session.openedAt > chatAt) return
        if (isSessionInGrace(id, chatAt, player.ping)) return
        val sched = scheduler ?: return
        sched.runForEntity(player, Runnable {
            if (sessions[id] !== session) return@Runnable
            val menu = player.openInventory.topInventory.type
            if (menu == InventoryType.CRAFTING || menu == InventoryType.CREATIVE) {
                sessions.remove(id, session)
                return@Runnable
            }
            if (ApiEvents.stepAside(Protection.HIDDEN_MENU, player, player.location, null, "menu=${menu.name},action=chat")) return@Runnable
            sessions.remove(id, session)
            player.closeInventory()
        })
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    fun onMove(event: PlayerMoveEvent) {
        if (sessions.isEmpty() || event is PlayerTeleportEvent) return
        val player = event.player
        val id = player.uniqueId
        val session = sessions[id] ?: return
        if (player.isInsideVehicle) return
        val to = event.to ?: return
        val from = event.from
        if (from.world != to.world) return
        val yawDelta = abs(((to.yaw - from.yaw + 540f) % 360f) - 180f)
        val pitchDelta = abs(to.pitch - from.pitch)
        if (yawDelta < ROTATION_CLOSE_DEGREES && pitchDelta < ROTATION_CLOSE_DEGREES) return
        val cfg = config
        if (inGrace(session.openedAt, System.currentTimeMillis(), player.ping, session.clicked, cfg.baseGraceMs, cfg.maxGraceMs)) return
        val menu = player.openInventory.topInventory.type
        if (menu == InventoryType.CRAFTING || menu == InventoryType.CREATIVE) {
            sessions.remove(id, session)
            return
        }
        if (ApiEvents.stepAside(Protection.HIDDEN_MENU, player, player.location, null, "menu=${menu.name},action=move")) return
        sessions.remove(id, session)
        player.closeInventory()
    }

    private fun check(
        player: Player,
        event: Cancellable,
        action: String,
        closeInGrace: Boolean = shouldCloseInGrace(action)
    ) {
        val session = sessions[player.uniqueId] ?: return
        val menu = player.openInventory.topInventory.type
        if (menu == InventoryType.CRAFTING || menu == InventoryType.CREATIVE) {
            sessions.remove(player.uniqueId, session)
            return
        }
        val now = System.currentTimeMillis()
        val cfg = config
        val grace = inGrace(session.openedAt, now, player.ping, session.clicked, cfg.baseGraceMs, cfg.maxGraceMs)
        if (!mayClose(action, grace, ::fromClientPacket, {
                ApiEvents.stepAside(Protection.HIDDEN_MENU, player, player.location, null, "menu=${menu.name},action=$action")
            }, closeInGrace)) return
        // Forgotten before closing: closing can drop the cursor item, which would land here again.
        sessions.remove(player.uniqueId, session)
        if (grace) {
            player.closeInventory()
            return
        }

        event.isCancelled = true
        player.closeInventory()
        com.esmpfun.antidupe.metrics.DetectionCounters.recordPreventionBlock("hidden_menu", action)
        if (cfg.notifyPlayer && playerNotifyThrottle.allow(player.uniqueId.toString(), now)) {
            player.sendMessage(Messages.msgFor(player, "guards.hidden-menu-closed"))
        }

        if (!alertThrottle.allow(player.uniqueId.toString())) return
        val held = player.inventory.itemInMainHand.type
        val doing = CONSOLE_ACTIONS[action] ?: action
        val menuName = humanizeEnumName(menu.name)
        logger.warning("[DuperPrevention] ${player.name} tried to $doing while a $menuName menu was still " +
            "open on the server [reason=hidden_menu:$action]. Their game hid the menu without closing it, which is how most plugin menu " +
            "dupes start. The action was stopped and the menu closed.")
        alert(DupeAlert(
            type = AlertType.HIDDEN_MENU,
            player = player.uniqueId,
            playerName = player.name,
            material = held,
            details = "Tried to $doing while a $menuName menu was hidden but still open on the server",
            severity = Severity.HIGH,
            timestamp = now,
            messageKey = "alerts.hidden-menu",
            placeholders = mapOf(
                "action" to action,
                "menu" to menuName
            )
        ))
    }

    companion object {
        /** Console lines stay English whatever the server language. */
        private val CONSOLE_ACTIONS = mapOf(
            "use" to "use an item or block", "hit" to "hit something", "break" to "break a block",
            "place" to "place a block", "drop" to "drop an item", "hotbar" to "switch hotbar slot",
            "swap" to "swap hands", "command" to "run a command",
            "sneak" to "sneak", "sprint" to "sprint", "edit" to "edit a book or sign"
        )

        private val GRACE_CLOSE_ACTIONS = setOf("command", "drop", "swap", "edit", "place")

        internal const val BASE_GRACE_MS = 1_000L
        internal const val MAX_GRACE_MS = 3_000L
        internal const val MIN_BASE_GRACE_MS = 500L
        internal const val MAX_CONFIG_BASE_GRACE_MS = 5_000L
        internal const val MAX_CONFIG_GRACE_MS = 10_000L
        private const val ALERT_EVERY_MS = 30_000L
        private const val PLAYER_NOTIFY_EVERY_MS = 10_000L
        private const val ROTATION_CLOSE_DEGREES = 15f

        internal fun closesFreshMenu(clicked: Entity): Boolean = clicked is ItemFrame

        internal fun isInteractiveStorageBlock(type: Material?): Boolean {
            if (type == null) return false
            return type.name.endsWith("_SHELF") ||
                type == Material.DECORATED_POT ||
                type == Material.CHISELED_BOOKSHELF ||
                type == Material.JUKEBOX ||
                type == Material.LECTERN ||
                type == Material.CAMPFIRE ||
                type == Material.SOUL_CAMPFIRE
        }

        internal data class FrameInfo(
            val className: String,
            val simpleName: String,
            val methodName: String,
            val returnType: Class<*>,
            val parameterTypes: List<Class<*>>
        )

        /**
         * Packets the client sent before it saw the menu open are legitimate, so the window
         * covers a round trip on top of a fixed margin.
         */
        fun graceMs(pingMs: Int): Long = graceMs(pingMs, BASE_GRACE_MS, MAX_GRACE_MS)

        fun graceMs(pingMs: Int, baseGraceMs: Long, maxGraceMs: Long): Long {
            val safeBase = baseGraceMs.coerceIn(MIN_BASE_GRACE_MS, MAX_CONFIG_BASE_GRACE_MS)
            val safeMax = maxGraceMs.coerceIn(safeBase, MAX_CONFIG_GRACE_MS)
            return (safeBase + 2L * pingMs.coerceAtLeast(0)).coerceAtMost(safeMax)
        }

        /**
         * High-impact actions arriving inside the grace window still silently close the menu so
         * fast macros cannot interact with both the world and a hidden menu.
         */
        fun shouldCloseInGrace(action: String): Boolean = action in GRACE_CLOSE_ACTIONS

        internal fun mayClose(
            action: String,
            grace: Boolean,
            fromClient: () -> Boolean,
            exempt: () -> Boolean,
            closeInGrace: Boolean = shouldCloseInGrace(action)
        ): Boolean = (!grace || closeInGrace) && fromClient() && !exempt()

        /**
         * A click inside the menu proves the game already shows it, and packets arrive in the
         * order they were sent, so any world action after that click was made with the menu open.
         */
        fun inGrace(openedAt: Long, now: Long, pingMs: Int, clickedInMenu: Boolean): Boolean =
            inGrace(openedAt, now, pingMs, clickedInMenu, BASE_GRACE_MS, MAX_GRACE_MS)

        fun inGrace(
            openedAt: Long,
            now: Long,
            pingMs: Int,
            clickedInMenu: Boolean,
            baseGraceMs: Long,
            maxGraceMs: Long
        ): Boolean = !clickedInMenu && now - openedAt < graceMs(pingMs, baseGraceMs, maxGraceMs)

        internal fun matchesClientPacketFrames(frames: Sequence<FrameInfo>): Boolean =
            NmsStackMatcher.matchesClientPacketFrames(frames.map {
                NmsStackMatcher.FrameInfo(it.className, it.simpleName, it.methodName, it.returnType, it.parameterTypes)
            })

        private fun fromClientPacket(): Boolean = NmsStackMatcher.fromClientPacket()
    }
}
