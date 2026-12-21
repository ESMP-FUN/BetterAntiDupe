package com.esmpfun.antidupe.setup

import org.bukkit.command.CommandSender

/**
 * One setting in the `/adp setup` tour. Both renderers read the same catalog; the text lives
 * in messages.yml under `setup.steps.<id>.title` and `.desc`.
 */
sealed class SetupStep {
    abstract val id: String
    abstract val configPath: String

    val titleKey: String get() = "setup.steps.$id.title"
    val descKey: String get() = "setup.steps.$id.desc"

    /** A true/false setting: Enable, Disable, or skip. */
    class Toggle(
        override val id: String,
        override val configPath: String,
        val default: Boolean,
    ) : SetupStep()

    /** A pick-one setting. Skip keeps the current value. */
    class Choice(
        override val id: String,
        override val configPath: String,
        val defaultValue: Any,
        val options: List<ChoiceOption>,
        /** Turns the stored value into the "Currently: ..." text. */
        val formatCurrent: ((CommandSender?, Any?) -> String)? = null,
    ) : SetupStep()
}

/** One option of a [SetupStep.Choice]; [optionId] is what `/adp setup set <step> <optionId>` names. */
data class ChoiceOption(
    val optionId: String,
    val labelKey: String,
    val value: Any,
)
