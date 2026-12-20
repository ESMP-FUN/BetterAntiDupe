@file:Suppress("DEPRECATION")
// The BungeeCord chat API is deprecated on Paper in favour of Adventure, but Adventure is not
// on Spigot; this one path works on all three platforms and the deprecation is docs-only.
package com.esmpfun.antidupe.util

import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.ClickEvent
import net.md_5.bungee.api.chat.ComponentBuilder
import net.md_5.bungee.api.chat.HoverEvent
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.TranslatableComponent
import net.md_5.bungee.api.chat.hover.content.Text
import org.bukkit.command.CommandSender

object Chat {

    fun line(): Builder = Builder()

    /** The console receives these as plain text. */
    fun CommandSender.sendChat(components: Array<BaseComponent>) {
        @Suppress("DEPRECATION")
        spigot().sendMessage(*components)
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
                val parts = TextComponent.fromLegacyText(next)
                if (!next.startsWith('§') && lastStyle != null && parts.isNotEmpty()) {
                    parts[0].copyFormatting(lastStyle, ComponentBuilder.FormatRetention.FORMATTING, false)
                }
                out.addAll(parts)
                lastStyle = parts.lastOrNull() ?: lastStyle
            }
        }
        return out.toTypedArray()
    }

    class Builder {
        private val cb = ComponentBuilder("")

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
         */
        fun clickRunCommand(
            display: String,
            command: String,
            hover: String = ""
        ): Builder {
            val parts = TextComponent.fromLegacyText(display)
            for (part in parts) {
                part.clickEvent = ClickEvent(ClickEvent.Action.RUN_COMMAND, command)
                if (hover.isNotEmpty()) {
                    part.hoverEvent = HoverEvent(HoverEvent.Action.SHOW_TEXT, Text(hover))
                }
            }
            cb.append(parts, ComponentBuilder.FormatRetention.NONE)
            return this
        }

        fun build(): Array<BaseComponent> = cb.create()
    }
}
