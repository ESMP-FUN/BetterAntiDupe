package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.setup.FallbackCapableSetupTour
import com.esmpfun.antidupe.setup.SetupController
import com.esmpfun.antidupe.setup.SetupReminderService
import com.esmpfun.antidupe.setup.SetupStep
import com.esmpfun.antidupe.setup.SetupTour
import com.esmpfun.antidupe.setup.SetupTourChat
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * `/adp setup`, the opt-in settings tour: `/adp setup` starts it, `/adp setup continue` resumes
 * a paused one, `/adp setup chat` uses clickable chat instead of Paper Dialogs. The chat buttons
 * call back with enable|disable|skip|prev|pause <step>, set <step> <option>, and stop.
 */
class SetupCommand(
    private val scheduler: PlatformScheduler,
    private val controller: SetupController,
    private val logger: Logger? = null,
    initialDialogTour: SetupTour? = createDialogTour(scheduler, controller, logger)
) {
    private val chatTour = SetupTourChat(controller)
    private val forcedChat: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var dialogTour: SetupTour? = initialDialogTour?.also { tour ->
        if (tour is FallbackCapableSetupTour) {
            tour.onDialogFailure = { player, index, intro, error ->
                handleDialogFailure(player, index, intro, error)
            }
        }
    }

    fun execute(sender: CommandSender, args: List<String>) {
        if (!sender.hasPermission(SetupReminderService.PERMISSION)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-admin"))
            return
        }
        val player = sender as? Player ?: run {
            sender.sendMessage(Messages.msgFor(sender, "setup.player-only"))
            return
        }

        when (args.getOrNull(0)?.lowercase()) {
            null, "start" -> startTour(player, forceChat = false)
            "chat" -> startTourInChat(player)
            "continue", "resume" -> continueTour(player)
            "enable" -> applyToggle(player, args, enabled = true)
            "disable" -> applyToggle(player, args, enabled = false)
            "skip" -> indexArg(player, args)?.let { renderNext(player, it) }
            "set" -> applyChoice(player, args)
            "prev" -> indexArg(player, args)?.let { chatTour.render(player, controller.prevVisibleIndex(it), intro = false) }
            "pause" -> pauseTour(player, args)
            "dismiss" -> {
                forcedChat.remove(player.uniqueId)
                controller.dismissReminders(player)
                player.sendMessage(Messages.msgFor(player, "setup.dismissed"))
            }
            "stop" -> {
                forcedChat.remove(player.uniqueId)
                controller.stop(player.uniqueId)
                player.sendMessage(Messages.msgFor(player, "setup.stopped"))
            }
            else -> player.sendMessage(Messages.msgFor(player, "setup.usage"))
        }
    }

    fun onPlayerQuit(uuid: UUID) {
        forcedChat.remove(uuid)
    }

    private fun startTour(player: Player, forceChat: Boolean) {
        if (forceChat) forcedChat.add(player.uniqueId) else forcedChat.remove(player.uniqueId)
        controller.start(player.uniqueId)
        render(player, 0, intro = true)
    }

    private fun startTourInChat(player: Player) {
        forcedChat.add(player.uniqueId)
        if (controller.hasResumable(player.uniqueId)) {
            chatTour.render(player, controller.resume(player.uniqueId), intro = false)
        } else {
            controller.start(player.uniqueId)
            chatTour.render(player, 0, intro = true)
        }
    }

    private fun continueTour(player: Player) {
        if (!controller.hasResumable(player.uniqueId)) {
            startTour(player, forceChat = player.uniqueId in forcedChat)
            return
        }
        render(player, controller.resume(player.uniqueId), intro = false)
    }

    private fun pauseTour(player: Player, args: List<String>) {
        val index = if (args.size >= 2) {
            indexArg(player, args) ?: return
        } else {
            controller.activeIndex(player.uniqueId) ?: run {
                player.sendMessage(Messages.msgFor(player, "setup.not-active"))
                return
            }
        }
        controller.jumpTo(player.uniqueId, index)
        controller.pause(player.uniqueId)
        player.sendChat(
            Chat.line()
                .text(Messages.msgFor(player, "setup.paused") + " ")
                .clickRunCommand(
                    "§a[" + Messages.msgFor(player, "setup.ui.resume-button") + "]",
                    "/adp setup continue",
                    Messages.msgFor(player, "setup.ui.reminder-hover")
                )
                .build()
        )
    }

    private fun applyToggle(player: Player, args: List<String>, enabled: Boolean) {
        val index = indexArg(player, args) ?: return
        val toggle = controller.stepAt(index) as? SetupStep.Toggle ?: run {
            player.sendMessage(Messages.msgFor(player, "setup.invalid-action"))
            return
        }
        controller.applyToggle(
            player,
            toggle,
            enabled,
            onError = { controller.runForPlayer(player) { player.sendMessage(Messages.msgFor(player, "setup.save-failed")) } }
        ) {
            controller.runForPlayer(player) { renderNext(player, index) }
        }
    }

    private fun applyChoice(player: Player, args: List<String>) {
        val index = indexArg(player, args) ?: return
        val optionId = args.getOrNull(2) ?: run {
            player.sendMessage(Messages.msgFor(player, "setup.missing-option"))
            return
        }
        val choice = controller.stepAt(index) as? SetupStep.Choice ?: run {
            player.sendMessage(Messages.msgFor(player, "setup.invalid-action"))
            return
        }
        val opt = choice.options.firstOrNull { it.optionId.equals(optionId, ignoreCase = true) } ?: run {
            player.sendMessage(Messages.msgFor(player, "setup.invalid-option", "option" to optionId))
            return
        }
        controller.applyChoice(
            player,
            choice,
            opt,
            onError = { controller.runForPlayer(player) { player.sendMessage(Messages.msgFor(player, "setup.save-failed")) } }
        ) {
            controller.runForPlayer(player) { renderNext(player, index) }
        }
    }

    private fun indexArg(player: Player, args: List<String>): Int? {
        val i = args.getOrNull(1)?.toIntOrNull()
        if (i == null || i < 0 || i >= controller.stepCount) {
            player.sendMessage(Messages.msgFor(player, "setup.invalid-step"))
            return null
        }
        return i
    }

    /** The chat buttons carry on in chat. */
    private fun renderNext(player: Player, index: Int) {
        val next = controller.nextVisibleIndex(index)
        if (next == null) chatTour.complete(player) else chatTour.render(player, next, intro = false)
    }

    private fun render(player: Player, index: Int, intro: Boolean) {
        val tour = if (player.uniqueId in forcedChat) null else dialogTour
        if (tour != null) {
            try {
                tour.render(player, index, intro)
                return
            } catch (t: Throwable) {
                handleDialogFailure(player, index, intro, t)
                return
            }
        }
        chatTour.render(player, index, intro)
    }

    private fun handleDialogFailure(player: Player, index: Int?, intro: Boolean, error: Throwable) {
        val linkage = error is LinkageError || error.cause is LinkageError
        if (linkage) {
            if (dialogTour != null) {
                logger?.warning("[Setup] Paper Dialog API failed (${error.javaClass.simpleName}: ${error.message}); switching /adp setup to chat mode.")
                dialogTour = null
            }
        } else {
            logger?.warning("[Setup] Could not open setup dialog for ${player.name} (${error.message}); falling back to chat mode.")
        }
        forcedChat.add(player.uniqueId)
        if (index != null) {
            chatTour.render(player, index, intro)
        } else {
            chatTour.complete(player)
        }
    }

    companion object {
        val SUBCOMMANDS = listOf("start", "continue", "chat", "pause", "stop", "dismiss")

        private val REQUIRED_DIALOG_CLASSES = listOf(
            "io.papermc.paper.dialog.Dialog",
            "io.papermc.paper.registry.data.dialog.ActionButton",
            "io.papermc.paper.registry.data.dialog.DialogBase",
            "io.papermc.paper.registry.data.dialog.action.DialogAction",
            "io.papermc.paper.registry.data.dialog.body.DialogBody",
            "io.papermc.paper.registry.data.dialog.input.DialogInput",
            "io.papermc.paper.registry.data.dialog.type.DialogType"
        )

        // Loaded by name so Spigot and older servers without Paper's Dialog API never link SetupTourDialog.
        internal fun createDialogTour(
            scheduler: PlatformScheduler,
            controller: SetupController,
            logger: Logger?
        ): SetupTour? = try {
            val dialogClass = Class.forName(REQUIRED_DIALOG_CLASSES.first())
            for (name in REQUIRED_DIALOG_CLASSES.drop(1)) {
                Class.forName(name)
            }
            // Declared for Adventure's DialogLike, which Paper's Dialog implements.
            if (Player::class.java.methods.none { m ->
                    m.name == "showDialog" && m.parameterCount == 1 && m.parameterTypes[0].isAssignableFrom(dialogClass)
                }) return null
            val tourClass = Class.forName("com.esmpfun.antidupe.setup.SetupTourDialog")
            val ctor = tourClass.getConstructor(PlatformScheduler::class.java, SetupController::class.java)
            ctor.newInstance(scheduler, controller) as SetupTour
        } catch (_: ClassNotFoundException) {
            null
        } catch (_: NoSuchMethodException) {
            null
        } catch (t: Throwable) {
            logger?.warning("[Setup] Paper Dialog API is unavailable (${t.javaClass.simpleName}: ${t.message}); using chat tour.")
            null
        }
    }
}
