package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import org.bukkit.entity.Player
import org.bukkit.event.EventHandler
import org.bukkit.event.EventPriority
import org.bukkit.event.Listener
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import java.util.UUID

/**
 * A gentle hint toward `/adp setup` when an admin joins: at most weekly and [MAX_REMINDERS]
 * times, never again once the tour is opened, plus one follow-up a week after Pause or a Stop
 * following the initial reminders. Switched off with `setup.reminder.enabled`.
 */
class SetupReminderService(
    private val scheduler: PlatformScheduler,
    private val controller: SetupController,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onPlayerQuit: ((UUID) -> Unit)? = null,
) : Listener {

    private val state: SetupState get() = controller.state

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerJoin(event: PlayerJoinEvent) {
        if (!controller.remindersEnabled) return
        val player = event.player
        if (!player.hasPermission(PERMISSION)) return
        val now = clock()

        if (state.touched) {
            if (state.canSendFollowUp(now)) {
                send(player) {
                    if (!controller.remindersEnabled || !player.hasPermission(PERMISSION)) return@send
                    if (state.tryClaimFollowUp(clock())) {
                        val hasPaused = state.pausedIndex(player.uniqueId) != null
                        val buttonKey = if (hasPaused) "setup.reminder-resume-button" else "setup.reminder-button"
                        val command = if (hasPaused) "/adp setup continue" else "/adp setup"
                        player.sendChat(hint(player, "setup.reminder-resume", buttonKey, command))
                    }
                }
            }
            return
        }

        if (!state.canSendWeeklyReminder(now, WEEK_MS, MAX_REMINDERS)) return
        send(player) {
            if (!controller.remindersEnabled || !player.hasPermission(PERMISSION)) return@send
            if (state.tryClaimWeeklyReminder(clock(), WEEK_MS, MAX_REMINDERS)) {
                player.sendChat(hint(player, "setup.reminder", "setup.reminder-button", "/adp setup"))
            }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    fun onPlayerQuit(event: PlayerQuitEvent) {
        val uuid = event.player.uniqueId
        controller.onPlayerQuit(uuid)
        onPlayerQuit?.invoke(uuid)
    }

    private fun hint(player: Player, textKey: String, buttonKey: String, command: String) =
        Chat.line()
            .text(Messages.msgFor(player, textKey) + " ")
            .clickRunCommand(Messages.msgFor(player, buttonKey), command, Messages.msgFor(player, "setup.ui.reminder-hover"))
            .text(" ")
            .clickRunCommand(
                Messages.msgFor(player, "setup.reminder-dismiss-button"),
                "/adp setup dismiss",
                Messages.msgFor(player, "setup.ui.dismiss-hover")
            )
            .build()

    /** A second later, once the join has settled, on the player's own region thread. */
    private fun send(player: Player, action: () -> Unit) {
        scheduler.runForEntityLater(player, 20L, Runnable {
            if (player.isOnline) action()
        })
    }

    companion object {
        const val PERMISSION = "antidupe.admin.setup"
        const val MAX_REMINDERS = 3
        const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    }
}
