@file:Suppress("DEPRECATION")
// The BungeeCord chat API is deprecated on Paper in favour of Adventure, but Adventure is not
// on Spigot; this one path works on all three platforms and the deprecation is docs-only.
package com.esmpfun.antidupe.util

import com.esmpfun.antidupe.isSafeCommandName
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.ComponentBuilder
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.TranslatableComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender

object Chat {

    fun line(): Builder = Builder()

    /** The console receives these as plain text, with translatable fallbacks expanded. */
    fun CommandSender.sendChat(components: Array<BaseComponent>) {
        if (this is ConsoleCommandSender) {
            sendMessage(toLegacyForConsole(components))
            return
        }
        @Suppress("DEPRECATION")
        spigot().sendMessage(*components)
    }

    internal fun toLegacyForConsole(components: Array<BaseComponent>): String {
        val expanded = components.map { expandTranslatable(it) }.toTypedArray()
        return TextComponent.toLegacyText(*expanded)
    }

    private fun expandTranslatable(component: BaseComponent): BaseComponent {
        val copy: BaseComponent = if (component is TranslatableComponent) {
            TextComponent(component.fallback ?: component.translate).also {
                it.copyFormatting(component, ComponentBuilder.FormatRetention.ALL, true)
            }
        } else {
            component.duplicate()
        }
        val extra = copy.extra
        if (!extra.isNullOrEmpty()) {
            copy.extra = extra.map { expandTranslatable(it) }.toMutableList()
        }
        return copy
    }

    private fun startsWithColorOrReset(s: String): Boolean {
        if (s.length < 2 || s[0] != '§') return false
        val ch = s[1].lowercaseChar()
        return ch in '0'..'9' || ch in 'a'..'f' || ch == 'x' || ch == 'r'
    }

    private fun legacyFormattingOf(comp: BaseComponent): String = buildString {
        comp.colorRaw?.let { append(it.toString()) }
        if (comp.isBoldRaw == true) append("§l")
        if (comp.isItalicRaw == true) append("§o")
        if (comp.isUnderlinedRaw == true) append("§n")
        if (comp.isStrikethroughRaw == true) append("§m")
        if (comp.isObfuscatedRaw == true) append("§k")
    }

    /**
     * Replaces every occurrence of [token] inside a legacy-formatted string with a client-side
     * [TranslatableComponent] so Minecraft displays the official item or block name in each
     * player's own language.
     */
    fun withTranslatable(
        formattedMessage: String,
        token: String,
        translationKey: String,
        fallback: String
    ): Array<BaseComponent> {
        if (token.isEmpty()) return TextComponent.fromLegacyText(formattedMessage)
        val segments = formattedMessage.split(token)
        if (segments.size == 1) return TextComponent.fromLegacyText(formattedMessage)

        val out = mutableListOf<BaseComponent>()
        var lastStyle: BaseComponent? = null
        val first = segments[0]
        if (first.isNotEmpty()) {
            val parts = TextComponent.fromLegacyText(first)
            out.addAll(parts)
            lastStyle = parts.lastOrNull()
        }
        for (i in 1 until segments.size) {
            val tr = TranslatableComponent(translationKey)
            tr.fallback = fallback
            if (lastStyle != null) {
                tr.copyFormatting(lastStyle, ComponentBuilder.FormatRetention.FORMATTING, false)
            }
            out.add(tr)

            val next = segments[i]
            if (next.isNotEmpty()) {
                val input = if (lastStyle != null && !startsWithColorOrReset(next)) {
                    legacyFormattingOf(lastStyle) + next
                } else next
                val parts = TextComponent.fromLegacyText(input)
                out.addAll(parts)
                lastStyle = parts.lastOrNull() ?: lastStyle
            }
        }
        return out.toTypedArray()
    }

    class Builder {
        private val cb = ComponentBuilder()

        fun text(legacy: String): Builder {
            val parts = TextComponent.fromLegacyText(legacy)
            cb.append(parts, ComponentBuilder.FormatRetention.NONE)
            return this
        }

        fun newline(): Builder {
            cb.append("\n", ComponentBuilder.FormatRetention.NONE)
            return this
        }

        /**
         * [command] must be a plugin command: since MC 1.21.6 the client shows a permissions
         * confirmation dialog for click-events that run vanilla commands such as `/tp`.
         * Pass the [player] named in [command]: a name with a space in it would become extra
         * words of the command, so such a button is shown without a click.
         */
        fun clickRunCommand(
            display: String,
            command: String,
            hover: String = "",
            player: String? = null
        ): Builder {
            if (player != null && !isSafeCommandName(player)) return text(display)
            val parts = TextComponent.fromLegacyText(display)
            for (part in parts) {
                part.clickEvent = ClickEvent(ClickEvent.Action.RUN_COMMAND, command)
                if (hover.isNotEmpty()) {
                    part.hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(TextComponent.fromLegacyText(hover)))
                }
            }
            cb.append(parts, ComponentBuilder.FormatRetention.NONE)
            return this
        }

        fun clickSuggestCommand(
            display: String,
            command: String,
            hover: String = ""
        ): Builder {
            val parts = TextComponent.fromLegacyText(display)
            for (part in parts) {
                part.clickEvent = ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, command)
                if (hover.isNotEmpty()) {
                    part.hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(TextComponent.fromLegacyText(hover)))
                }
            }
            cb.append(parts, ComponentBuilder.FormatRetention.NONE)
            return this
        }

        fun build(): Array<BaseComponent> = cb.create()
    }
}
