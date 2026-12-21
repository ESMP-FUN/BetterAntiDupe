package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.LedgerAction
import com.esmpfun.antidupe.ledger.Severity
import org.bukkit.configuration.file.YamlConfiguration
import java.io.InputStreamReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Every setting the setup tour offers must exist in config.yml and have its text in messages.yml. */
class SetupCatalogPathsTest {

    private val translations = listOf(
        "messages_de.yml",
        "messages_es.yml",
        "messages_pl.yml",
        "messages_pt_br.yml",
        "messages_ru.yml",
    )

    private val allMessageFiles = listOf("messages.yml") + translations

    private val placeholderRegex = Regex("\\{([a-zA-Z0-9_-]+)}")
    private val unquotedBoolKeyRegex = Regex("^\\s*(on|off|yes|no|true|false|y|n)\\s*:", RegexOption.IGNORE_CASE)

    private fun bundled(name: String): YamlConfiguration {
        val stream = javaClass.classLoader.getResourceAsStream(name)
        assertNotNull(stream, "$name should be on the classpath as a plugin resource")
        return YamlConfiguration.loadConfiguration(InputStreamReader(stream, Charsets.UTF_8))
    }

    private fun bundledText(name: String): String {
        val stream = javaClass.classLoader.getResourceAsStream(name)
        assertNotNull(stream, "$name should be on the classpath as a plugin resource")
        return stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun placeholdersOf(cfg: YamlConfiguration, key: String): Set<String> {
        val text = if (cfg.isList(key)) cfg.getStringList(key).joinToString("\n") else cfg.getString(key).orEmpty()
        return placeholderRegex.findAll(text).map { it.groupValues[1] }.toSet()
    }

    @Test
    fun `every setup step points at a setting in config yml`() {
        val config = bundled("config.yml")
        val paths = SetupCatalog.steps.map { it.configPath }
        assertTrue(paths.size in 8..18, "the tour should offer 8 to 18 settings, not ${paths.size}")
        paths.forEach { path ->
            assertTrue(config.contains(path), "setup offers '$path', which config.yml does not have")
        }
        assertTrue(config.contains("setup.reminder.enabled"), "config.yml should have setup.reminder.enabled")
    }

    @Test
    fun `every toggle default matches config yml`() {
        val config = bundled("config.yml")
        SetupCatalog.steps.filterIsInstance<SetupStep.Toggle>().forEach { step ->
            assertTrue(config.getBoolean(step.configPath) == step.default, "'${step.configPath}' ships as ${config.get(step.configPath)}, the tour says ${step.default}")
        }
    }

    @Test
    fun `every choice default matches config yml`() {
        val config = bundled("config.yml")
        SetupCatalog.steps.filterIsInstance<SetupStep.Choice>().forEach { step ->
            val actual = config.get(step.configPath)
            assertEquals(
                step.defaultValue.toString(),
                actual?.toString(),
                "'${step.configPath}' ships as $actual, the tour says ${step.defaultValue}"
            )
        }
    }

    @Test
    fun `language is the first setup step`() {
        assertEquals("language", SetupCatalog.steps.first().id)
    }

    @Test
    fun `every setup step has its text in messages yml`() {
        val messages = bundled("messages.yml")
        val uiKeys = listOf(
            "dialog-title", "chat-header", "complete-title", "currently", "on", "off",
            "turn-on", "turn-off", "turn-on-hover", "turn-off-hover", "use-hover",
            "back", "back-hover", "skip", "skip-hover", "pause", "pause-hover",
            "stop", "stop-hover", "done", "reminder-hover",
            "not-set", "default-suffix", "value-no-limit", "value-1-item", "value-one-stack",
            "value-four-stacks", "value-items", "value-1-minute", "value-minutes",
            "value-1-second", "value-seconds",
        ).map { "setup.ui.$it" }
        val strings = SetupCatalog.steps.flatMap { step ->
            listOf(step.titleKey) + ((step as? SetupStep.Choice)?.options?.map { it.labelKey } ?: emptyList())
        } + listOf(
            "setup.reminder", "setup.reminder-button", "setup.reminder-resume", "setup.reminder-resume-button",
            "setup.paused", "setup.stopped", "setup.usage", "setup.player-only", "setup.invalid-step",
            "setup.missing-option", "setup.invalid-action", "setup.invalid-option", "setup.not-active",
            "setup.save-failed", "commands.help.setup-line", "commands.cooldown", "commands.verify.busy",
            "commands.help.update-line", "commands.help.ledger-remove-line", "commands.help.ledger-verify-line",
            "commands.status.summary", "commands.remove.preview-confirm-console",
        ) + uiKeys
        strings.forEach { key -> assertTrue(messages.isString(key), "messages.yml has no text for '$key'") }
        val lists = SetupCatalog.steps.map { it.descKey } + listOf("setup.intro", "setup.complete")
        lists.forEach { key -> assertTrue(messages.getStringList(key).isNotEmpty(), "messages.yml has no lines for '$key'") }
    }

    @Test
    fun `every bundled translation matches all English keys, types, list lengths, and placeholders`() {
        val english = bundled("messages.yml")
        val enKeys = english.getKeys(true).filter { !english.isConfigurationSection(it) }.toSet()
        assertTrue(enKeys.isNotEmpty())
        for (file in translations) {
            val translated = bundled(file)
            val trKeys = translated.getKeys(true).filter { !translated.isConfigurationSection(it) }.toSet()
            assertEquals(emptySet(), enKeys - trKeys, "$file is missing keys")
            assertEquals(emptySet(), trKeys - enKeys, "$file has extra keys")
            for (key in enKeys) {
                if (english.isList(key)) {
                    assertTrue(translated.isList(key), "$file key '$key' should be a list")
                    val enList = english.getStringList(key)
                    val trList = translated.getStringList(key)
                    assertEquals(enList.size, trList.size, "$file list '$key' has ${trList.size} entries, expected ${enList.size}")
                } else {
                    assertTrue(translated.isString(key), "$file key '$key' should be a string")
                }
                assertEquals(
                    placeholdersOf(english, key),
                    placeholdersOf(translated, key),
                    "$file key '$key' placeholder mismatch"
                )
            }
        }
    }

    @Test
    fun `no unquoted YAML boolean keys or em-dashes exist in any messages file`() {
        for (file in allMessageFiles) {
            val text = bundledText(file)
            text.lines().forEachIndexed { index, line ->
                val trimmed = line.trimStart()
                if (!trimmed.startsWith("#")) {
                    assertFalse(
                        unquotedBoolKeyRegex.containsMatchIn(line),
                        "$file:${index + 1} has unquoted YAML 1.1 boolean key: $line"
                    )
                }
                assertFalse(line.contains('—'), "$file:${index + 1} contains an em-dash")
            }
            val cfg = bundled(file)
            assertTrue(cfg.isString("commands.marks.off"), "$file must resolve commands.marks.off as a String")
            assertFalse(cfg.contains("commands.marks.false"), "$file must not contain commands.marks.false")
        }
    }

    @Test
    fun `every enum used in messages has a key in messages yml`() {
        val english = bundled("messages.yml")
        for (type in AlertType.entries) {
            val key = "alerts.types.${type.name.lowercase().replace('_', '-')}"
            assertTrue(english.isString(key), "messages.yml missing '$key'")
        }
        for (severity in Severity.entries) {
            val key = "alerts.severities.${severity.name.lowercase()}"
            assertTrue(english.isString(key), "messages.yml missing '$key'")
        }
        for (action in LedgerAction.entries) {
            val key = "commands.history.actions.${action.name.lowercase().replace('_', '-')}"
            assertTrue(english.isString(key), "messages.yml missing '$key'")
        }
    }

    @Test
    fun `changing every setup setting keeps config yml's comments`() {
        val config = bundled("config.yml")
        val before = commentsOf(javaClass.classLoader.getResource("config.yml")!!.readText())
        SetupCatalog.steps.forEach { step ->
            when (step) {
                is SetupStep.Toggle -> config.set(step.configPath, !step.default)
                is SetupStep.Choice -> config.set(step.configPath, step.options.last().value)
            }
        }
        val after = commentsOf(config.saveToString())
        assertTrue(before.isNotEmpty())
        assertTrue(after.containsAll(before), "comments lost: ${before - after.toSet()}")
    }

    private fun commentsOf(yaml: String): List<String> =
        yaml.lines().mapNotNull { line -> line.indexOf('#').takeIf { it >= 0 }?.let { line.substring(it).trim() } }
}
