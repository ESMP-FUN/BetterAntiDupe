package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import org.bukkit.Bukkit
import org.bukkit.entity.Player

/**
 * The clickable-chat tour, used on Spigot and wherever Paper's Dialog API is missing. Each
 * button is an `/adp setup <action> <step>` command, so a step renders from its number alone.
 */
class SetupTourChat(private val controller: SetupController) : SetupTour {

    override fun render(player: Player, index: Int) {
        val step = controller.stepAt(index) ?: run { complete(player); return }
        val line = Chat.line()
        line.text(Messages.msgFor(player, "setup.ui.chat-header", "step" to "${index + 1}", "total" to "${controller.stepCount}")).newline()
        line.text("§e§l" + Messages.msgFor(player, step.titleKey)).newline()
        Messages.listFor(player, step.descKey).forEach { line.text("§7$it").newline() }
        step.cpuImpact?.let {
            line.text("§7" + Messages.msgFor(player, "setup.ui.cpu-use").trimEnd() + " " +
                Messages.colorize(it.color) + Messages.msgFor(player, it.labelKey)).newline()
        }
        line.newline().text(currentLine(player, step)).newline()
        buttons(player, line, step, index)
        player.sendChat(line.build())
    }

    override fun complete(player: Player) {
        controller.markComplete()
        Messages.listFor(player, "setup.complete").forEach { player.sendMessage(it) }
    }

    fun intro(player: Player) {
        Messages.listFor(player, "setup.intro").forEach { player.sendMessage(it) }
    }

    private fun currentLine(player: Player, step: SetupStep): String = when (step) {
        is SetupStep.Toggle -> "§7" + Messages.msgFor(player, "setup.ui.currently").trimEnd() + " " +
            if (controller.isEnabled(step.configPath, step.default)) "§a" + Messages.msgFor(player, "setup.ui.on")
            else "§c" + Messages.msgFor(player, "setup.ui.off")
        is SetupStep.Choice -> {
            val value = controller.currentValue(step.configPath)
            "§7" + Messages.msgFor(player, "setup.ui.currently").trimEnd() + " §f" +
                (step.formatCurrent?.invoke(player, value) ?: value?.toString() ?: Messages.msgFor(player, "setup.ui.not-set"))
        }
    }

    private fun buttons(player: Player, line: Chat.Builder, step: SetupStep, index: Int) {
        when (step) {
            is SetupStep.Toggle -> {
                val missingPlugin = step.requiresPlugin?.let { !Bukkit.getPluginManager().isPluginEnabled(it) } ?: false
                if (missingPlugin) {
                    line.text("§8[" + Messages.msgFor(player, "setup.ui.requires-plugin-button", "plugin" to step.requiresPlugin) + "]")
                } else {
                    line.clickRunCommand("§a[" + Messages.msgFor(player, "setup.ui.turn-on") + "]", "/adp setup enable $index", Messages.msgFor(player, "setup.ui.turn-on-hover"))
                }
                line.text(" ").clickRunCommand("§c[" + Messages.msgFor(player, "setup.ui.turn-off") + "]", "/adp setup disable $index", Messages.msgFor(player, "setup.ui.turn-off-hover"))
            }
            is SetupStep.Choice -> step.options.forEach { opt ->
                line.clickRunCommand("§b[" + Messages.msgFor(player, opt.labelKey) + "]", "/adp setup set $index ${opt.optionId}", Messages.msgFor(player, "setup.ui.use-hover")).text(" ")
            }
        }
        line.newline()
        if (index > 0) line.clickRunCommand("§7[" + Messages.msgFor(player, "setup.ui.back") + "]", "/adp setup prev $index", Messages.msgFor(player, "setup.ui.back-hover")).text("  ")
        line.clickRunCommand("§7[" + Messages.msgFor(player, "setup.ui.skip") + "]", "/adp setup skip $index", Messages.msgFor(player, "setup.ui.skip-hover")).newline()
        line.clickRunCommand("§e[" + Messages.msgFor(player, "setup.ui.pause") + "]", "/adp setup pause $index", Messages.msgFor(player, "setup.ui.pause-hover"))
        line.text("  ").clickRunCommand("§c[" + Messages.msgFor(player, "setup.ui.stop") + "]", "/adp setup stop", Messages.msgFor(player, "setup.ui.stop-hover"))
    }
}
