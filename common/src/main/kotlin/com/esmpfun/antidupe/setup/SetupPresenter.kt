package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.util.Messages
import org.bukkit.entity.Player

internal enum class ValueColor { GREEN, RED, WHITE }

internal data class SetupStepView(
    val index: Int,
    val displayStep: Int,
    val displayTotal: Int,
    val step: SetupStep,
    val introLines: List<String>,
    val title: String,
    val descLines: List<String>,
    val currentlyPrefix: String,
    val currentValueText: String,
    val currentValueColor: ValueColor,
    val hasBack: Boolean
)

/** Builds display data shared by the Dialog and clickable-chat setup tours. */
internal class SetupPresenter(private val controller: SetupController) {

    fun present(player: Player, index: Int, intro: Boolean): SetupStepView? {
        val step = controller.stepAt(index) ?: return null
        val (valueText, valueColor) = when (step) {
            is SetupStep.Toggle -> {
                if (controller.isEnabled(step.configPath, step.default)) {
                    Messages.msgFor(player, "setup.ui.on") to ValueColor.GREEN
                } else {
                    Messages.msgFor(player, "setup.ui.off") to ValueColor.RED
                }
            }
            is SetupStep.Choice -> {
                val value = controller.currentValue(step.configPath)
                val text = step.formatCurrent?.invoke(player, value)
                    ?: value?.toString()
                    ?: Messages.msgFor(player, "setup.ui.not-set")
                text to ValueColor.WHITE
            }
            is SetupStep.DiscordWebhook -> {
                val channels = controller.activeChannelNames()
                val enabled = controller.isEnabled(step.enabledPath, false)
                val hasUrl = !(controller.currentValue(step.configPath) as? String).isNullOrBlank()
                if (enabled && hasUrl) {
                    Messages.msgFor(player, "setup.ui.channels-active", "channels" to channels.joinToString(", ")) to ValueColor.GREEN
                } else if (channels.isNotEmpty()) {
                    Messages.msgFor(player, "setup.ui.channels-active", "channels" to channels.joinToString(", ")) to ValueColor.WHITE
                } else {
                    Messages.msgFor(player, "setup.ui.channels-none") to ValueColor.RED
                }
            }
            is SetupStep.Info -> {
                step.formatCurrent(player, controller) to ValueColor.WHITE
            }
        }
        val (displayStep, displayTotal) = controller.visiblePosition(index)
        return SetupStepView(
            index = index,
            displayStep = displayStep,
            displayTotal = displayTotal,
            step = step,
            introLines = if (intro) Messages.listFor(player, "setup.intro").filter { it.isNotBlank() } else emptyList(),
            title = Messages.msgFor(player, step.titleKey),
            descLines = Messages.listFor(player, step.descKey).filter { it.isNotBlank() },
            currentlyPrefix = Messages.msgFor(player, "setup.ui.currently").trimEnd() + " ",
            currentValueText = valueText,
            currentValueColor = valueColor,
            hasBack = index > 0
        )
    }
}
