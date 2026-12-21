package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.dialog.DialogResponseView
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
import io.papermc.paper.registry.data.dialog.input.DialogInput
import io.papermc.paper.registry.data.dialog.type.DialogType
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickCallback
import net.kyori.adventure.text.format.NamedTextColor
import net.kyori.adventure.text.format.TextDecoration
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer
import org.bukkit.entity.Player
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The tour as Paper Dialog screens, one per step. Only created reflectively once `SetupCommand`
 * has found all required Dialog API classes, so Spigot and older servers never load it.
 */
class SetupTourDialog(
    private val scheduler: PlatformScheduler,
    private val controller: SetupController,
) : FallbackCapableSetupTour {

    private val presenter = SetupPresenter(controller)
    private val legacy = LegacyComponentSerializer.legacySection()

    override var onDialogFailure: ((Player, Int?, Boolean, Throwable) -> Unit)? = null

    private class Action(
        val label: Component,
        val tooltip: Component? = null,
        val handler: (DialogResponseView?) -> Unit
    )

    override fun render(player: Player, index: Int, intro: Boolean) {
        val view = presenter.present(player, index, intro) ?: run { complete(player); return }
        controller.jumpTo(player.uniqueId, index)

        val body = mutableListOf<Component>()
        if (view.introLines.isNotEmpty()) {
            body += view.introLines.map { legacy.deserialize(it) }
        }
        body += legacy.deserialize(view.title).colorIfAbsent(NamedTextColor.YELLOW).decorate(TextDecoration.BOLD)
        body += view.descLines.map { legacy.deserialize("§7$it") }
        val valueColor = when (view.currentValueColor) {
            ValueColor.GREEN -> NamedTextColor.GREEN
            ValueColor.RED -> NamedTextColor.RED
            ValueColor.WHITE -> NamedTextColor.WHITE
        }
        body += legacy.deserialize(view.currentlyPrefix)
            .colorIfAbsent(NamedTextColor.GRAY)
            .append(legacy.deserialize(view.currentValueText).colorIfAbsent(valueColor))

        val inputs: List<DialogInput> = when (view.step) {
            is SetupStep.DiscordWebhook -> listOf(
                DialogInput.text(
                    WEBHOOK_INPUT_KEY,
                    text(player, "setup.ui.webhook-input-label").colorIfAbsent(NamedTextColor.AQUA)
                )
                    .width(300)
                    .maxLength(512)
                    .build()
            )
            else -> emptyList()
        }

        try {
            show(
                player,
                legacy.deserialize(Messages.msgFor(player, "setup.ui.dialog-title", "step" to "${view.displayStep}", "total" to "${view.displayTotal}"))
                    .colorIfAbsent(NamedTextColor.AQUA),
                body,
                inputs,
                actions(player, view),
                pauseAction(player, index),
            )
        } catch (t: Throwable) {
            onDialogFailure?.invoke(player, index, intro, t) ?: throw t
        }
    }

    override fun complete(player: Player) {
        val restartNeeded = controller.needsRestart(player.uniqueId)
        controller.complete(player.uniqueId)
        try {
            val consumed = AtomicBoolean(false)
            val completeKey = if (restartNeeded) "setup.complete-restart-needed" else "setup.complete"
            val base = base(
                text(player, "setup.ui.complete-title").colorIfAbsent(NamedTextColor.GREEN),
                lines(player, completeKey),
                emptyList()
            )
            val done = button(player, consumed, text(player, "setup.ui.done").colorIfAbsent(NamedTextColor.GREEN)) {}
            val dialog = if (controller.canSendTestAlert(player)) {
                val testAlert = button(
                    player,
                    consumed,
                    text(player, "setup.ui.send-test-alert").colorIfAbsent(NamedTextColor.AQUA),
                    text(player, "setup.ui.send-test-alert-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.sendTestAlert(player)
                }
                Dialog.create {
                    it.empty().base(base).type(
                        DialogType.multiAction(listOf(testAlert))
                            .exitAction(done)
                            .columns(2)
                            .build()
                    )
                }
            } else {
                Dialog.create { it.empty().base(base).type(DialogType.notice(done)) }
            }
            player.showDialog(dialog)
        } catch (t: Throwable) {
            onDialogFailure?.invoke(player, null, false, t) ?: throw t
        }
    }

    private fun text(player: Player, key: String): Component = legacy.deserialize(Messages.msgFor(player, key))

    private fun lines(player: Player, key: String): List<Component> =
        Messages.listFor(player, key).filter { it.isNotBlank() }.map { legacy.deserialize("§7$it") }

    private fun actions(player: Player, view: SetupStepView): List<Action> {
        val index = view.index
        val list = mutableListOf<Action>()
        val onError: () -> Unit = {
            controller.runForPlayer(player) {
                player.sendMessage(Messages.msgFor(player, "setup.save-failed"))
            }
        }
        when (val step = view.step) {
            is SetupStep.Toggle -> {
                list += Action(
                    text(player, "setup.ui.turn-on").colorIfAbsent(NamedTextColor.GREEN),
                    text(player, "setup.ui.turn-on-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.applyToggle(player, step, true, onError = onError) {
                        controller.runForPlayer(player) { goNext(player, index) }
                    }
                }
                list += Action(
                    text(player, "setup.ui.turn-off").colorIfAbsent(NamedTextColor.RED),
                    text(player, "setup.ui.turn-off-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.applyToggle(player, step, false, onError = onError) {
                        controller.runForPlayer(player) { goNext(player, index) }
                    }
                }
            }
            is SetupStep.Choice -> step.options.forEach { opt ->
                list += Action(
                    text(player, opt.labelKey).colorIfAbsent(NamedTextColor.AQUA),
                    text(player, "setup.ui.use-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.applyChoice(player, step, opt, onError = onError) {
                        controller.runForPlayer(player) { goNext(player, index) }
                    }
                }
            }
            is SetupStep.DiscordWebhook -> {
                list += Action(
                    text(player, "setup.ui.webhook-save").colorIfAbsent(NamedTextColor.GREEN),
                    text(player, "setup.ui.webhook-save-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) { response ->
                    val raw = response?.getText(WEBHOOK_INPUT_KEY).orEmpty()
                    if (raw.isBlank()) {
                        goNext(player, index)
                        return@Action
                    }
                    controller.applyDiscordWebhook(
                        actor = player,
                        step = step,
                        rawUrl = raw,
                        onInvalidUrl = {
                            controller.runForPlayer(player) {
                                player.sendMessage(Messages.msgFor(player, "setup.ui.webhook-invalid"))
                                render(player, index, intro = false)
                            }
                        },
                        onError = onError
                    ) {
                        controller.runForPlayer(player) { goNext(player, index) }
                    }
                }
                if (controller.isEnabled(step.enabledPath, false)) {
                    list += Action(
                        text(player, "setup.ui.webhook-disable").colorIfAbsent(NamedTextColor.RED),
                        text(player, "setup.ui.turn-off-hover").colorIfAbsent(NamedTextColor.GRAY)
                    ) {
                        controller.disableDiscordWebhook(player, step, onError = onError) {
                            controller.runForPlayer(player) { goNext(player, index) }
                        }
                    }
                }
            }
            is SetupStep.Info -> {
                list += Action(
                    text(player, "setup.ui.continue").colorIfAbsent(NamedTextColor.GREEN),
                    text(player, "setup.ui.skip-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    goNext(player, index)
                }
            }
        }
        if (view.hasBack) {
            list += Action(
                text(player, "setup.ui.back").colorIfAbsent(NamedTextColor.GRAY),
                text(player, "setup.ui.back-hover").colorIfAbsent(NamedTextColor.GRAY)
            ) {
                render(player, controller.prevVisibleIndex(index), intro = false)
            }
        }
        if (view.step !is SetupStep.Info) {
            list += Action(
                text(player, "setup.ui.skip").colorIfAbsent(NamedTextColor.GRAY),
                text(player, "setup.ui.skip-hover").colorIfAbsent(NamedTextColor.GRAY)
            ) {
                goNext(player, index)
            }
        }
        list += stopAction(player)
        return list
    }

    private fun pauseAction(player: Player, index: Int): Action = Action(
        text(player, "setup.ui.pause").colorIfAbsent(NamedTextColor.YELLOW),
        text(player, "setup.ui.pause-hover").colorIfAbsent(NamedTextColor.GRAY)
    ) {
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

    private fun stopAction(player: Player): Action = Action(
        text(player, "setup.ui.stop").colorIfAbsent(NamedTextColor.RED),
        text(player, "setup.ui.stop-hover").colorIfAbsent(NamedTextColor.GRAY)
    ) {
        controller.stop(player.uniqueId)
        player.sendMessage(Messages.msgFor(player, "setup.stopped"))
    }

    private fun goNext(player: Player, index: Int) {
        val next = controller.nextVisibleIndex(index)
        if (next == null) complete(player) else render(player, next, intro = false)
    }

    private fun show(
        player: Player,
        title: Component,
        body: List<Component>,
        inputs: List<DialogInput>,
        actions: List<Action>,
        exitAction: Action
    ) {
        // One shared single-use token across the whole screen stops two buttons from both firing.
        val consumed = AtomicBoolean(false)
        val buttons = actions.map { a -> button(player, consumed, a.label, a.tooltip, a.handler) }
        val exitButton = button(player, consumed, exitAction.label, exitAction.tooltip, exitAction.handler)
        val base = base(title, body, inputs)
        player.showDialog(
            Dialog.create {
                it.empty().base(base).type(
                    DialogType.multiAction(buttons)
                        .exitAction(exitButton)
                        .columns(2)
                        .build()
                )
            }
        )
    }

    private fun base(title: Component, body: List<Component>, inputs: List<DialogInput>): DialogBase =
        DialogBase.builder(title)
            .canCloseWithEscape(true)
            .body(body.map { DialogBody.plainMessage(it) })
            .inputs(inputs)
            .build()

    // A click can arrive on another thread (Folia), so the answer runs on the player's own.
    private fun button(
        player: Player,
        consumed: AtomicBoolean,
        label: Component,
        tooltip: Component? = null,
        handler: (DialogResponseView?) -> Unit
    ): ActionButton {
        val builder = ActionButton.builder(label)
        if (tooltip != null) builder.tooltip(tooltip)
        return builder
            .action(
                DialogAction.customClick(
                    { response, _ ->
                        scheduler.runForEntity(player, Runnable {
                            if (!player.isOnline) return@Runnable
                            if (!player.hasPermission(SetupReminderService.PERMISSION)) {
                                player.sendMessage(Messages.msgFor(player, "commands.no-permission-admin"))
                                return@Runnable
                            }
                            if (!consumed.compareAndSet(false, true)) return@Runnable
                            handler(response)
                        })
                    },
                    ClickCallback.Options.builder()
                        .uses(1)
                        .lifetime(CALLBACK_LIFETIME)
                        .build()
                )
            )
            .build()
    }

    companion object {
        private const val WEBHOOK_INPUT_KEY = "webhook_url"
        private val CALLBACK_LIFETIME: Duration = Duration.ofMinutes(15)
    }
}
