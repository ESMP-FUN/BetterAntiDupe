@file:Suppress("DEPRECATION")
package com.esmpfun.antidupe.util

import net.md_5.bungee.api.ChatColor
import net.md_5.bungee.api.chat.TextComponent
import net.md_5.bungee.api.chat.TranslatableComponent
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MessagesTest {

    private fun yaml(text: String): YamlConfiguration =
        YamlConfiguration().apply { loadFromString(text) }

    @Test
    fun `commentedOverrideTemplate yields zero active keys on real messages yml`() {
        val file = File("../src/main/resources/messages.yml")
        assertTrue(file.isFile, "Expected messages.yml at ${file.absolutePath}")
        val templated = Messages.commentedOverrideTemplate(file.readText(Charsets.UTF_8))
        val parsed = yaml(templated)
        assertTrue(parsed.getKeys(true).isEmpty(), "Template should have 0 active keys")

        val uncommented = templated
            .replace("# commands:", "commands:")
            .replaceFirst("#   unknown-player: ", "  unknown-player: ")
        val override = yaml(uncommented)
        assertEquals(setOf("commands", "commands.unknown-player"), override.getKeys(true))
    }

    @Test
    fun `commented messages yml does not shadow bundled translation`() {
        val defaults = yaml("""
            greeting: "Hello {name}"
            farewell: "Bye"
        """.trimIndent())
        val de = yaml("""
            greeting: "Hallo {name}"
            farewell: "Tschüss"
        """.trimIndent())
        val custom = yaml(Messages.commentedOverrideTemplate("""
            greeting: "Hello {name}"
            farewell: "Bye"
        """.trimIndent()))
        Messages.loadForTest(custom, defaults, mapOf("de" to de), language = "de")
        assertEquals("Hallo Steve", Messages.msg("greeting", "name" to "Steve"))
        assertEquals("Tschüss", Messages.msg("farewell"))
    }

    @Test
    fun `explicit single override matching English still wins over bundled translation`() {
        val defaults = yaml("""
            greeting: "Hello"
            farewell: "Bye"
            note: "Note"
        """.trimIndent())
        val de = yaml("""
            greeting: "Hallo"
            farewell: "Tschüss"
            note: "Hinweis"
        """.trimIndent())
        val custom = yaml("""
            greeting: "Hello"
        """.trimIndent())
        Messages.loadForTest(custom, defaults, mapOf("de" to de), language = "de")
        assertEquals("Hello", Messages.msg("greeting"))
        assertEquals("Tschüss", Messages.msg("farewell"))
    }

    @Test
    fun `legacy full English messages yml falls through to translation except edited lines`() {
        val defaults = yaml("""
            greeting: "Hello"
            farewell: "Bye"
            note: "Note"
            other: "Other"
        """.trimIndent())
        val de = yaml("""
            greeting: "Hallo"
            farewell: "Tschüss"
            note: "Hinweis"
            other: "Sonstiges"
        """.trimIndent())
        val custom = yaml("""
            greeting: "Custom Hello"
            farewell: "Bye"
            note: "Note"
            other: "Other"
        """.trimIndent())
        Messages.loadForTest(custom, defaults, mapOf("de" to de), language = "de")
        assertEquals("Custom Hello", Messages.msg("greeting"))
        assertEquals("Tschüss", Messages.msg("farewell"))
        assertEquals("Hinweis", Messages.msg("note"))
    }

    @Test
    fun `normalizeCode handles regional aliases and rejects unknown locales`() {
        assertEquals("en", Messages.normalizeCode("en_US"))
        assertEquals("en", Messages.normalizeCode("en-GB"))
        assertEquals("pt_br", Messages.normalizeCode("pt"))
        assertEquals("pt_br", Messages.normalizeCode("pt-BR"))
        assertEquals("de", Messages.normalizeCode("de_DE"))
        assertEquals("de", Messages.normalizeCode("de-AT"))
        assertEquals("es", Messages.normalizeCode("es_MX"))
        assertEquals("ru", Messages.normalizeCode("ru_RU"))
        assertEquals("pl", Messages.normalizeCode("pl_PL"))
        assertEquals(null, Messages.normalizeCode("ja_JP"))
    }

    @Test
    fun `formatForLocale picks each locale when language is auto`() {
        val defaults = yaml("hello: \"Hello\"")
        val de = yaml("hello: \"Hallo\"")
        val es = yaml("hello: \"Hola\"")
        Messages.loadForTest(YamlConfiguration(), defaults, mapOf("de" to de, "es" to es), language = "auto")
        assertTrue(Messages.isPerPlayer)
        assertEquals("Hallo", Messages.formatForLocale("de_AT", "hello"))
        assertEquals("Hola", Messages.formatForLocale("es_MX", "hello"))
        assertEquals("Hello", Messages.formatForLocale("ja_JP", "hello"))
    }

    @Test
    fun `colorize supports legacy and hex codes without coloring or chaining placeholders`() {
        val defaults = yaml("""
            hex: "&#ff5500Hi {a} and {b}"
        """.trimIndent())
        Messages.loadForTest(YamlConfiguration(), defaults, emptyMap(), language = "en")
        assertEquals(
            "§x§f§f§5§5§0§0Hi &k{b} and SAFE",
            Messages.msg("hex", "a" to "&k{b}", "b" to "SAFE")
        )
    }

    @Test
    fun `withTranslatable embeds client-side TranslatableComponent with color inheritance`() {
        val middle = Chat.withTranslatable(
            "§c[AntiDupe] §f3x {material} §7removed",
            "{material}",
            "block.minecraft.diamond_block",
            "Diamond Block"
        )
        val tr = middle.filterIsInstance<TranslatableComponent>().single()
        assertEquals("block.minecraft.diamond_block", tr.translate)
        assertEquals("Diamond Block", tr.fallback)
        assertEquals(ChatColor.WHITE, tr.color)

        val start = Chat.withTranslatable("{material} removed", "{material}", "item.minecraft.elytra", "Elytra")
        assertTrue(start.first() is TranslatableComponent)

        val end = Chat.withTranslatable("§eRemoved {material}", "{material}", "item.minecraft.elytra", "Elytra")
        val endTr = end.filterIsInstance<TranslatableComponent>().single()
        assertEquals(ChatColor.YELLOW, endTr.color)

        val absent = Chat.withTranslatable("§aNo item", "{material}", "item.minecraft.elytra", "Elytra")
        assertFalse(absent.any { it is TranslatableComponent })
        assertTrue(absent.any { it is TextComponent })
    }
}
