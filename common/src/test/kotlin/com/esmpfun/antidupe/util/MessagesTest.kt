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

    @Test
    fun `normalizeCode returns null for null or blank and formatForLocale uses non-English default`() {
        assertEquals(null, Messages.normalizeCode(null))
        assertEquals(null, Messages.normalizeCode(""))
        assertEquals(null, Messages.normalizeCode("   "))

        val defaults = yaml("""
            hello: "Hello"
            setup:
              ui:
                not-set: "not set"
        """.trimIndent())
        val de = yaml("hello: \"Hallo\"")
        Messages.loadForTest(YamlConfiguration(), defaults, mapOf("de" to de), language = "de")
        assertEquals("Hallo", Messages.formatForLocale(null, "hello"))
        assertEquals("not set", Messages.displayName(""))
    }

    @Test
    fun `unquoted numeric and boolean overrides work and null args render empty`() {
        val defaults = yaml("""
            count: "default"
            flag: "default"
            msg: "A=[{a}]"
        """.trimIndent())
        val custom = yaml("""
            count: 0
            flag: true
        """.trimIndent())
        Messages.loadForTest(custom, defaults, emptyMap(), language = "en")
        assertEquals("0", Messages.msg("count"))
        assertEquals("true", Messages.msg("flag"))
        assertEquals("A=[]", Messages.msg("msg", "a" to null))
    }

    @Test
    fun `chat builder has no leading empty component, parses colored hovers, handles style codes and console fallback`() {
        val built = Chat.line()
            .text("hi ")
            .clickRunCommand("[Go]", "/adp help", hover = "§cColored §x§f§f§5§5§0§0Hex")
            .build()
        assertFalse(built.first().toPlainText().isEmpty() && built.size > 1)
        val clickComp = built.first { it.clickEvent != null }
        val hoverContents = clickComp.hoverEvent.contents
        assertTrue(hoverContents.isNotEmpty())
        val hoverText = hoverContents.first() as net.md_5.bungee.api.chat.hover.content.Text
        assertTrue(hoverText.value is Array<*>)

        val emptyToken = Chat.withTranslatable("§cHello", "", "item.minecraft.elytra", "Elytra")
        assertEquals("Hello", emptyToken.joinToString("") { it.toPlainText() })

        val boldAfter = Chat.withTranslatable("§cRemoved {material}§l!", "{material}", "item.minecraft.elytra", "Elytra")
        val bang = boldAfter.last { it is TextComponent } as TextComponent
        assertEquals(ChatColor.RED, bang.color)
        assertTrue(bang.isBold)

        val hexBoldAfter = Chat.withTranslatable(
            Messages.colorize("&#ff5500Got {material}§o!"),
            "{material}",
            "item.minecraft.elytra",
            "Elytra"
        )
        val hexBang = hexBoldAfter.last { it is TextComponent } as TextComponent
        assertEquals(ChatColor.of("#ff5500"), hexBang.color)
        assertTrue(hexBang.isItalic)

        val resetAfter = Chat.withTranslatable("§cRemoved {material}§r ok", "{material}", "item.minecraft.elytra", "Elytra")
        val ok = resetAfter.last { it is TextComponent } as TextComponent
        assertEquals(ChatColor.WHITE, ok.color)

        val consoleText = Chat.toLegacyForConsole(boldAfter)
        assertTrue(consoleText.contains("Elytra"), "Expected fallback name in console text: $consoleText")
        assertFalse(consoleText.contains("item.minecraft.elytra"))
    }

    @Test
    fun `listForLocale handles null with non-English default and console sendChat expands translatables`() {
        val defaults = yaml("""
            lines:
              - "Hello"
        """.trimIndent())
        val de = yaml("""
            lines:
              - "Hallo"
        """.trimIndent())
        Messages.loadForTest(YamlConfiguration(), defaults, mapOf("de" to de), language = "de")
        assertEquals(listOf("Hallo"), Messages.listFor(null, "lines"))

        val received = mutableListOf<String>()
        val console = java.lang.reflect.Proxy.newProxyInstance(
            MessagesTest::class.java.classLoader,
            arrayOf(org.bukkit.command.ConsoleCommandSender::class.java)
        ) { _, method, args ->
            when (method.name) {
                "sendMessage" -> {
                    (args?.firstOrNull() as? String)?.let(received::add)
                    null
                }
                else -> null
            }
        } as org.bukkit.command.ConsoleCommandSender

        val parts = Chat.withTranslatable("§aGot {material}", "{material}", "item.minecraft.mace", "Mace")
        with(Chat) { console.sendChat(parts) }
        assertEquals(1, received.size)
        assertTrue(received.single().contains("Mace"))
        assertFalse(received.single().contains("item.minecraft.mace"))
    }

    @Test
    fun `init warns on malformed messages yml and missing bundled translation`() {
        val dir = kotlin.io.path.createTempDirectory("bad-messages-test").toFile()
        try {
            File(dir, "messages.yml").writeText("commands: [unclosed\n", Charsets.UTF_8)
            val warnings = mutableListOf<String>()
            val logger = java.util.logging.Logger.getAnonymousLogger().apply {
                useParentHandlers = false
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) { warnings.add(record.message) }
                    override fun flush() {}
                    override fun close() {}
                })
            }
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            val plugin = unsafe.allocateInstance(StubMessagesPlugin::class.java) as StubMessagesPlugin
            plugin.resources = mapOf(
                "messages.yml" to "hello: \"Hello\"\n"
            )
            org.bukkit.plugin.java.JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(plugin, dir)
            org.bukkit.plugin.java.JavaPlugin::class.java.getDeclaredField("logger").apply { isAccessible = true }.set(plugin, logger)

            Messages.init(plugin, language = "de")
            assertTrue(warnings.any { it.contains("Could not parse messages.yml") }, "Expected YAML warning, got: $warnings")
            assertTrue(warnings.any { it.contains("messages_de.yml") }, "Expected missing translation warning, got: $warnings")
            assertEquals("Hello", Messages.msg("hello"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private class StubMessagesPlugin : org.bukkit.plugin.java.JavaPlugin() {
        var resources: Map<String, String> = emptyMap()
        var requestedResources: MutableList<String>? = null
        override fun getResource(filename: String): java.io.InputStream? {
            requestedResources?.add(filename)
            return resources[filename]?.byteInputStream(Charsets.UTF_8)
        }
    }

    @Test
    fun `localeOf prefers Paper Player locale method over deprecated getLocale`() {
        val en = YamlConfiguration().apply {
            set("greet", "Hello {name}")
        }
        val de = YamlConfiguration().apply {
            set("greet", "Hallo {name}")
        }
        Messages.loadForTest(YamlConfiguration(), en, mapOf("de" to de), language = "auto")
        val paperPlayer = java.lang.reflect.Proxy.newProxyInstance(
            MessagesTest::class.java.classLoader,
            arrayOf(org.bukkit.entity.Player::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "locale" -> java.util.Locale.forLanguageTag("de-DE")
                "getLocale" -> "en_US"
                else -> null
            }
        } as org.bukkit.entity.Player
        assertEquals("de", Messages.localeOf(paperPlayer))
        assertEquals("Hallo Bob", Messages.msgFor(paperPlayer, "greet", "name" to "Bob"))

        val spigotFallbackPlayer = java.lang.reflect.Proxy.newProxyInstance(
            MessagesTest::class.java.classLoader,
            arrayOf(org.bukkit.entity.Player::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "locale" -> null
                "getLocale" -> "de_DE"
                else -> null
            }
        } as org.bukkit.entity.Player
        assertEquals("de", Messages.localeOf(spigotFallbackPlayer))
        assertEquals("Hallo Bob", Messages.msgFor(spigotFallbackPlayer, "greet", "name" to "Bob"))
    }

    @Test
    fun `init loads only active language unless auto and caches bundled jar resources on reload`() {
        val dir = kotlin.io.path.createTempDirectory("selective-messages-test").toFile()
        try {
            val logger = java.util.logging.Logger.getAnonymousLogger().apply { useParentHandlers = false }
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            val plugin = unsafe.allocateInstance(StubMessagesPlugin::class.java) as StubMessagesPlugin
            val requested = mutableListOf<String>()
            plugin.requestedResources = requested
            plugin.resources = mapOf(
                "messages.yml" to "hello: \"Hello\"\n",
                "messages_de.yml" to "hello: \"Hallo\"\n",
                "messages_es.yml" to "hello: \"Hola\"\n",
                "messages_pl.yml" to "hello: \"Czesc\"\n",
                "messages_pt_br.yml" to "hello: \"Ola\"\n",
                "messages_ru.yml" to "hello: \"Privet\"\n",
            )
            org.bukkit.plugin.java.JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(plugin, dir)
            org.bukkit.plugin.java.JavaPlugin::class.java.getDeclaredField("logger").apply { isAccessible = true }.set(plugin, logger)

            Messages.init(plugin, language = "de")
            assertEquals(listOf("messages.yml", "messages_de.yml", "former-messages.txt"), requested)
            assertEquals("Hallo", Messages.msg("hello"))

            requested.clear()
            Messages.init(plugin, language = "de")
            assertEquals(emptyList(), requested, "Expected cached bundled resources on reload")
            assertEquals("Hallo", Messages.msg("hello"))

            requested.clear()
            Messages.init(plugin, language = "auto")
            assertEquals(
                listOf("messages_pt_br.yml", "messages_es.yml", "messages_ru.yml", "messages_pl.yml"),
                requested
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `untouched lines of an old full messages file follow the new wording, edited ones win`() {
        val defaults = yaml((1..100).joinToString("\n") { "k$it: \"new $it\"" })
        val old = yaml((1..60).joinToString("\n") { "k$it: \"${if (it == 1) "mine" else "old $it"}\"" })
        val former = (1..60).mapTo(HashSet()) { Messages.lineFingerprint("k$it", "old $it") }
        val de = yaml("k2: \"neu 2\"")

        Messages.loadForTest(old, defaults, emptyMap(), language = "en", formerLines = former)
        assertEquals("mine", Messages.msg("k1"))
        assertEquals("new 2", Messages.msg("k2"))
        Messages.loadForTest(old, defaults, mapOf("de" to de), language = "de", formerLines = former)
        assertEquals("neu 2", Messages.msg("k2"))

        // A short file holds only lines somebody chose to put there.
        Messages.loadForTest(yaml("k2: \"old 2\""), defaults, emptyMap(), language = "en", formerLines = former)
        assertEquals("old 2", Messages.msg("k2"))
    }
}
