package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.util.Messages
import org.bukkit.command.CommandSender

/**
 * The settings `/adp setup` walks through, in order: language first so the rest of the tour
 * shows in the admin's chosen language, then taking items back (watch-only first, as the
 * take-back switch depends on it) and its limits, then alerts, then the rest. Every one is
 * applied by the same reload as `/adp reload`, so a change works straight away. To add a step,
 * add it here and its `setup.steps.<id>` text in messages.yml; `SetupCatalogPathsTest` checks
 * the path exists.
 */
object SetupCatalog {

    private val severities = listOf("CRITICAL", "HIGH", "MEDIUM", "LOW")

    val steps: List<SetupStep> = listOf(
        SetupStep.Choice(
            "language", "language",
            options = listOf("en", "pt_BR", "es", "de", "ru", "pl", "auto").map {
                ChoiceOption(it.lowercase(), "setup.steps.language.options.${it.lowercase()}", it)
            },
            formatCurrent = { sender, value -> Messages.displayName(value, sender) },
        ),
        SetupStep.Toggle("watch-only", "shadow_mode", default = true),
        SetupStep.Toggle("take-back", "auto_delete_dupes", default = false),
        SetupStep.Choice(
            "take-back-sure", "enforcement.min_severity",
            options = severities.map { ChoiceOption(it.lowercase(), "setup.steps.take-back-sure.options.${it.lowercase()}", it) },
            formatCurrent = { sender, value -> severity(sender, value, "HIGH", "take-back-sure") },
        ),
        SetupStep.Choice(
            "take-back-limit", "enforcement.max_items_per_action",
            options = listOf(0, 16, 64, 256).map { ChoiceOption("$it", "setup.steps.take-back-limit.options.$it", it) },
            formatCurrent = { sender, value -> limit(sender, value) },
        ),
        SetupStep.Toggle("tell-player", "enforcement.notify_player", default = true),

        SetupStep.Choice(
            "alert-level", "notifications.min_severity",
            options = severities.reversed().map { ChoiceOption(it.lowercase(), "setup.steps.alert-level.options.${it.lowercase()}", it) },
            formatCurrent = { sender, value -> severity(sender, value, "HIGH", "alert-level") },
        ),
        SetupStep.Choice(
            "alert-gap", "notifications.rate_limit_seconds",
            options = listOf(10, 30, 60, 300).map { ChoiceOption("$it", "setup.steps.alert-gap.options.$it", it) },
            formatCurrent = { sender, value -> seconds(sender, value) },
        ),
        SetupStep.Choice(
            "creative", "leaving_creative_mode",
            options = listOf("RECORD", "ALERT").map { ChoiceOption(it.lowercase(), "setup.steps.creative.options.${it.lowercase()}", it) },
            formatCurrent = { sender, value -> creative(sender, value) },
        ),
        SetupStep.Toggle("shutdown", "prevent-shutdown-dupers", default = true),
    )

    fun stepAt(index: Int): SetupStep? = steps.getOrNull(index)
    val count: Int get() = steps.size

    /** Uses the step's own button label, so "Currently" names one of the buttons. */
    private fun severity(sender: CommandSender?, value: Any?, default: String, step: String): String {
        val v = (value as? String)?.uppercase() ?: return Messages.msgFor(sender, "setup.ui.not-set")
        val text = if (v in severities) Messages.msgFor(sender, "setup.steps.$step.options.${v.lowercase()}") else v
        return if (v == default) Messages.msgFor(sender, "setup.ui.default-suffix", "value" to text) else text
    }

    private fun limit(sender: CommandSender?, value: Any?): String {
        val n = (value as? Number)?.toInt() ?: return Messages.msgFor(sender, "setup.ui.not-set")
        return when {
            n <= 0 -> Messages.msgFor(sender, "setup.ui.default-suffix", "value" to Messages.msgFor(sender, "setup.ui.value-no-limit"))
            n == 64 -> Messages.msgFor(sender, "setup.ui.value-one-stack")
            else -> Messages.msgFor(sender, "setup.ui.value-items", "count" to n)
        }
    }

    private fun seconds(sender: CommandSender?, value: Any?): String {
        val s = (value as? Number)?.toInt() ?: return Messages.msgFor(sender, "setup.ui.not-set")
        val text = when {
            s >= 60 && s % 60 == 0 -> {
                val m = s / 60
                if (m == 1) Messages.msgFor(sender, "setup.ui.value-1-minute")
                else Messages.msgFor(sender, "setup.ui.value-minutes", "count" to m)
            }
            else -> Messages.msgFor(sender, "setup.ui.value-seconds", "count" to s)
        }
        return if (s == 30) Messages.msgFor(sender, "setup.ui.default-suffix", "value" to text) else text
    }

    private fun creative(sender: CommandSender?, value: Any?): String = when ((value as? String)?.uppercase()) {
        null -> Messages.msgFor(sender, "setup.ui.not-set")
        "RECORD" -> Messages.msgFor(
            sender, "setup.ui.default-suffix", "value" to Messages.msgFor(sender, "setup.steps.creative.options.record")
        )
        else -> Messages.msgFor(sender, "setup.steps.creative.options.alert")
    }
}
