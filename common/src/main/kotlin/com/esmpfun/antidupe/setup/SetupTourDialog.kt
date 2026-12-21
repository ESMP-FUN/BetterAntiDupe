package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import io.papermc.paper.dialog.Dialog
import io.papermc.paper.registry.data.dialog.ActionButton
import io.papermc.paper.registry.data.dialog.DialogBase
import io.papermc.paper.registry.data.dialog.action.DialogAction
import io.papermc.paper.registry.data.dialog.body.DialogBody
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

    private class Action(val label: Component, val tooltip: Component? = null, val handler: () -> Unit)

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

        try {
            show(
                player,
                legacy.deserialize(Messages.msgFor(player, "setup.ui.dialog-title", "step" to "${view.index + 1}", "total" to "${view.total}"))
                    .colorIfAbsent(NamedTextColor.AQUA),
                body,
                actions(player, view),
                stopAction(player),
            )
        } catch (t: Throwable) {
            onDialogFailure?.invoke(player, index, intro, t) ?: throw t
        }
    }

    override fun complete(player: Player) {
        controller.complete(player.uniqueId)
        try {
            val consumed = AtomicBoolean(false)
            val base = base(text(player, "setup.ui.complete-title").colorIfAbsent(NamedTextColor.GREEN), lines(player, "setup.complete"))
            val done = button(player, consumed, text(player, "setup.ui.done").colorIfAbsent(NamedTextColor.GREEN)) {}
            player.showDialog(Dialog.create { it.empty().base(base).type(DialogType.notice(done)) })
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
                    controller.applyToggle(step.configPath, true, onError = onError) {
                        controller.runForPlayer(player) { goToStep(player, index + 1) }
                    }
                }
                list += Action(
                    text(player, "setup.ui.turn-off").colorIfAbsent(NamedTextColor.RED),
                    text(player, "setup.ui.turn-off-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.applyToggle(step.configPath, false, onError = onError) {
                        controller.runForPlayer(player) { goToStep(player, index + 1) }
                    }
                }
            }
            is SetupStep.Choice -> step.options.forEach { opt ->
                list += Action(
                    text(player, opt.labelKey).colorIfAbsent(NamedTextColor.AQUA),
                    text(player, "setup.ui.use-hover").colorIfAbsent(NamedTextColor.GRAY)
                ) {
                    controller.applyChoice(step.configPath, opt.value, onError = onError) {
                        controller.runForPlayer(player) { goToStep(player, index + 1) }
                    }
                }
            }
        }
        if (view.hasBack) {
            list += Action(
                text(player, "setup.ui.back").colorIfAbsent(NamedTextColor.GRAY),
                text(player, "setup.ui.back-hover").colorIfAbsent(NamedTextColor.GRAY)
            ) {
                goToStep(player, (index - 1).coerceAtLeast(0))
            }
        }
        list += Action(
            text(player, "setup.ui.skip").colorIfAbsent(NamedTextColor.GRAY),
            text(player, "setup.ui.skip-hover").colorIfAbsent(NamedTextColor.GRAY)
        ) {
            goToStep(player, index + 1)
        }
        list += Action(
            text(player, "setup.ui.pause").colorIfAbsent(NamedTextColor.YELLOW),
            text(player, "setup.ui.pause-hover").colorIfAbsent(NamedTextColor.GRAY)
        ) {
            controller.jumpTo(player.uniqueId, index)
            controller.pause(player.uniqueId)
            player.sendMessage(Messages.msgFor(player, "setup.paused"))
        }
        return list
    }

    private fun stopAction(player: Player): Action = Action(
        text(player, "setup.ui.stop").colorIfAbsent(NamedTextColor.RED),
        text(player, "setup.ui.stop-hover").colorIfAbsent(NamedTextColor.GRAY)
    ) {
        controller.stop(player.uniqueId)
        player.sendMessage(Messages.msgFor(player, "setup.stopped"))
    }

    private fun goToStep(player: Player, targetIndex: Int) {
        if (targetIndex >= controller.stepCount) complete(player) else render(player, targetIndex, intro = false)
    }

    private fun show(player: Player, title: Component, body: List<Component>, actions: List<Action>, exitAction: Action) {
        // One shared single-use token across the whole screen stops two buttons from both firing.
        val consumed = AtomicBoolean(false)
        val buttons = actions.map { a -> button(player, consumed, a.label, a.tooltip, a.handler) }
        val exitButton = button(player, consumed, exitAction.label, exitAction.tooltip, exitAction.handler)
        val base = base(title, body)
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

    private fun base(title: Component, body: List<Component>): DialogBase =
        DialogBase.builder(title)
            .canCloseWithEscape(true)
            .body(body.map { DialogBody.plainMessage(it) })
            .build()

    // A click can arrive on another thread (Folia), so the answer runs on the player's own.
    private fun button(
        player: Player,
        consumed: AtomicBoolean,
        label: Component,
        tooltip: Component? = null,
        handler: () -> Unit
    ): ActionButton {
        val builder = ActionButton.builder(label)
        if (tooltip != null) builder.tooltip(tooltip)
        return builder
            .action(
                DialogAction.customClick(
                    { _, _ ->
                        scheduler.runForEntity(player, Runnable {
                            if (!player.isOnline) return@Runnable
                            if (!player.hasPermission(SetupReminderService.PERMISSION)) {
                                player.sendMessage(Messages.msgFor(player, "commands.no-permission-admin"))
                                return@Runnable
                            }
                            if (!consumed.compareAndSet(false, true)) return@Runnable
                            handler()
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
        private val CALLBACK_LIFETIME: Duration = Duration.ofMinutes(15)
    }
}
