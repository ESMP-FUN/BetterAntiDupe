package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import org.bukkit.entity.Player

/**
 * The clickable-chat tour, used on Spigot and wherever Paper's Dialog API is missing or forced off.
 * Each button is an `/adp setup <action> <step>` command, so a step renders from its number alone.
 */
class SetupTourChat(private val controller: SetupController) : SetupTour {

    companion object {
        internal const val MAX_CHOICE_ROW_WIDTH = 48
        private val COLOR_CODE_REGEX = Regex("§.")

        internal fun visibleWidth(text: String): Int = text.replace(COLOR_CODE_REGEX, "").length
    }

    private val presenter = SetupPresenter(controller)

    override fun render(player: Player, index: Int, intro: Boolean) {
        val view = presenter.present(player, index, intro) ?: run { complete(player); return }
        controller.jumpTo(player.uniqueId, index)
        if (view.introLines.isNotEmpty()) {
            view.introLines.forEach { player.sendMessage(it) }
        }
        val line = Chat.line()
        line.text(Messages.msgFor(player, "setup.ui.chat-header", "step" to "${view.index + 1}", "total" to "${view.total}")).newline()
        line.text("§e§l${view.title}").newline()
        view.descLines.forEach { line.text("§7$it").newline() }
        val colorCode = when (view.currentValueColor) {
            ValueColor.GREEN -> "§a"
            ValueColor.RED -> "§c"
            ValueColor.WHITE -> "§f"
        }
        line.newline().text("§7${view.currentlyPrefix}$colorCode${view.currentValueText}").newline()
        buttons(player, line, view)
        player.sendChat(line.build())
    }

    override fun complete(player: Player) {
        controller.complete(player.uniqueId)
        Messages.listFor(player, "setup.complete").forEach { player.sendMessage(it) }
    }

    private fun buttons(player: Player, line: Chat.Builder, view: SetupStepView) {
        val index = view.index
        when (val step = view.step) {
            is SetupStep.Toggle -> {
                line.clickRunCommand(
                    "§a[" + Messages.msgFor(player, "setup.ui.turn-on") + "]",
                    "/adp setup enable $index",
                    Messages.msgFor(player, "setup.ui.turn-on-hover")
                )
                line.text(" ").clickRunCommand(
                    "§c[" + Messages.msgFor(player, "setup.ui.turn-off") + "]",
                    "/adp setup disable $index",
                    Messages.msgFor(player, "setup.ui.turn-off-hover")
                )
            }
            is SetupStep.Choice -> {
                var rowWidth = 0
                step.options.forEach { opt ->
                    val label = "[" + Messages.msgFor(player, opt.labelKey) + "]"
                    val buttonWidth = visibleWidth(label)
                    if (rowWidth > 0 && rowWidth + 1 + buttonWidth > MAX_CHOICE_ROW_WIDTH) {
                        line.newline()
                        rowWidth = 0
                    } else if (rowWidth > 0) {
                        line.text(" ")
                        rowWidth += 1
                    }
                    line.clickRunCommand(
                        "§b$label",
                        "/adp setup set $index ${opt.optionId}",
                        Messages.msgFor(player, "setup.ui.use-hover")
                    )
                    rowWidth += buttonWidth
                }
            }
        }
        line.newline()
        if (view.hasBack) {
            line.clickRunCommand(
                "§7[" + Messages.msgFor(player, "setup.ui.back") + "]",
                "/adp setup prev $index",
                Messages.msgFor(player, "setup.ui.back-hover")
            ).text("  ")
        }
        line.clickRunCommand(
            "§7[" + Messages.msgFor(player, "setup.ui.skip") + "]",
            "/adp setup skip $index",
            Messages.msgFor(player, "setup.ui.skip-hover")
        ).newline()
        line.clickRunCommand(
            "§e[" + Messages.msgFor(player, "setup.ui.pause") + "]",
            "/adp setup pause $index",
            Messages.msgFor(player, "setup.ui.pause-hover")
        )
        line.text("  ").clickRunCommand(
            "§c[" + Messages.msgFor(player, "setup.ui.stop") + "]",
            "/adp setup stop",
            Messages.msgFor(player, "setup.ui.stop-hover")
        )
    }
}
