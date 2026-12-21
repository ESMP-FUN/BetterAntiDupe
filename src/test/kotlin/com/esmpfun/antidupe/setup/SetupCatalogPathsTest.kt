package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.LedgerAction
import com.esmpfun.antidupe.ledger.Severity
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.InputStreamReader
import java.nio.file.Path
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

    private val placeholderRegex = Regex("\\{([^}]+)}")
    private val validPlaceholderRegex = Regex("\\{[a-zA-Z0-9_-]+}")
    private val commandLiteralRegex = Regex(
        "/adp(?:\\s+(?:ledger|setup|fixstacks|marks|reload|test|update|help)" +
            "(?:\\s+(?:status|balance|history|witness|suspects|stash|trust|reconcile|confirm|clear|accept|remove|verify|alert|continue))?)?"
    )
    private val configLiterals = listOf(
        "ownership.signed_marks",
        "take_from_boxes",
        "tracked_materials",
        "auto_delete_dupes",
        "config.yml",
        "materials.yml",
        "messages.yml",
    )
    private val unquotedBoolKeyRegex = Regex("^\\s*(on|off|yes|no|true|false|y|n)\\s*:", RegexOption.IGNORE_CASE)
    private val yamlKeyLineRegex = Regex("""^(\s*)(?:"([^"]+)"|'([^']+)'|([A-Za-z0-9_.-]+))\s*:""")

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

    private fun textOf(cfg: YamlConfiguration, key: String): String =
        if (cfg.isList(key)) cfg.getStringList(key).joinToString("\n") else cfg.getString(key).orEmpty()

    private fun placeholdersOf(cfg: YamlConfiguration, key: String): List<String> =
        placeholderRegex.findAll(textOf(cfg, key)).map { it.groupValues[1] }.sorted().toList()

    private fun findDuplicateSiblingKeys(yamlText: String): List<String> {
        val duplicates = mutableListOf<String>()
        // Stack of (indent, seenKeysInThisMapping)
        val stack = ArrayDeque<Pair<Int, MutableSet<String>>>()
        stack.addLast(-1 to mutableSetOf())
        yamlText.lines().forEachIndexed { idx, line ->
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("-")) return@forEachIndexed
            val match = yamlKeyLineRegex.find(line) ?: return@forEachIndexed
            val indent = match.groupValues[1].length
            val key = match.groupValues[2].ifEmpty { match.groupValues[3].ifEmpty { match.groupValues[4] } }
            while (stack.isNotEmpty() && stack.last().first >= indent) {
                val top = stack.last()
                if (top.first == indent) break
                stack.removeLast()
            }
            if (stack.isEmpty() || stack.last().first < indent) {
                stack.addLast(indent to mutableSetOf())
            }
            val seen = stack.last().second
            if (!seen.add(key)) {
                duplicates.add("line ${idx + 1}: duplicate key '$key' at indent $indent")
            }
        }
        return duplicates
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
    fun `setup catalog step ids, config paths, option ids, and choice defaults are unique and valid`() {
        val ids = SetupCatalog.steps.map { it.id }
        assertEquals(ids.size, ids.toSet().size, "duplicate step ids: $ids")

        val paths = SetupCatalog.steps.map { it.configPath }
        assertEquals(paths.size, paths.toSet().size, "duplicate configPaths: $paths")

        SetupCatalog.steps.filterIsInstance<SetupStep.Choice>().forEach { step ->
            val lowerIds = step.options.map { it.optionId.lowercase() }
            assertEquals(lowerIds.size, lowerIds.toSet().size, "duplicate optionIds in '${step.id}': $lowerIds")
            val optionValues = step.options.map { it.value }
            assertTrue(
                step.defaultValue in optionValues,
                "step '${step.id}' defaultValue '${step.defaultValue}' not in options $optionValues"
            )
        }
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
            "stop", "stop-hover", "done", "reminder-hover", "dismiss-hover",
            "resume-button", "continue", "send-test-alert", "send-test-alert-hover",
            "channels-active", "channels-none", "webhook-input-label", "webhook-save",
            "webhook-save-hover", "webhook-disable", "webhook-invalid", "webhook-chat-hint",
            "storage-summary",
            "not-set", "default-suffix", "value-no-limit", "value-1-item", "value-one-stack",
            "value-four-stacks", "value-items", "value-1-minute", "value-minutes",
            "value-1-second", "value-seconds",
        ).map { "setup.ui.$it" }
        val strings = SetupCatalog.steps.flatMap { step ->
            listOf(step.titleKey) + ((step as? SetupStep.Choice)?.options?.map { it.labelKey } ?: emptyList())
        } + listOf(
            "setup.reminder", "setup.reminder-button", "setup.reminder-resume", "setup.reminder-resume-button",
            "setup.reminder-dismiss-button", "setup.dismissed",
            "setup.paused", "setup.stopped", "setup.usage", "setup.player-only", "setup.invalid-step",
            "setup.missing-option", "setup.invalid-action", "setup.invalid-option", "setup.not-active",
            "setup.save-failed", "commands.help.setup-line", "commands.cooldown", "commands.verify.busy",
            "commands.help.update-line", "commands.help.ledger-remove-line", "commands.help.ledger-verify-line",
            "commands.status.summary", "commands.remove.preview-confirm-console",
        ) + uiKeys
        strings.forEach { key -> assertTrue(messages.isString(key), "messages.yml has no text for '$key'") }
        val lists = SetupCatalog.steps.map { it.descKey } + listOf("setup.intro", "setup.complete", "setup.complete-restart-needed")
        lists.forEach { key -> assertTrue(messages.getStringList(key).isNotEmpty(), "messages.yml has no lines for '$key'") }
    }

    @Test
    fun `every bundled translation matches all English keys, types, list lengths, placeholders, and literals`() {
        val english = bundled("messages.yml")
        val enKeys = english.getKeys(true).filter { !english.isConfigurationSection(it) }.toSet()
        assertTrue(enKeys.isNotEmpty())
        for (key in enKeys) {
            if (english.isList(key)) {
                val enList = english.getStringList(key)
                assertTrue(enList.isNotEmpty(), "messages.yml list '$key' is empty")
                enList.forEach { entry ->
                    assertTrue(entry.isNotBlank(), "messages.yml list '$key' has a blank entry")
                    val stripped = entry.replace(validPlaceholderRegex, "")
                    assertFalse(stripped.contains('{') || stripped.contains('}'), "messages.yml '$key' has stray brace: $entry")
                }
            } else {
                val enVal = english.getString(key).orEmpty()
                assertTrue(enVal.isNotBlank(), "messages.yml key '$key' is blank")
                val stripped = enVal.replace(validPlaceholderRegex, "")
                assertFalse(stripped.contains('{') || stripped.contains('}'), "messages.yml '$key' has stray brace: $enVal")
            }
        }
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
                    trList.forEach { entry ->
                        assertTrue(entry.isNotBlank(), "$file list '$key' has a blank entry")
                        val stripped = entry.replace(validPlaceholderRegex, "")
                        assertFalse(stripped.contains('{') || stripped.contains('}'), "$file '$key' has stray brace: $entry")
                    }
                } else {
                    assertTrue(translated.isString(key), "$file key '$key' should be a string")
                    val trVal = translated.getString(key).orEmpty()
                    assertTrue(trVal.isNotBlank(), "$file key '$key' is blank")
                    val stripped = trVal.replace(validPlaceholderRegex, "")
                    assertFalse(stripped.contains('{') || stripped.contains('}'), "$file '$key' has stray brace: $trVal")
                }
                assertEquals(
                    placeholdersOf(english, key),
                    placeholdersOf(translated, key),
                    "$file key '$key' placeholder multiset mismatch"
                )
                val enText = textOf(english, key)
                val trText = textOf(translated, key)
                commandLiteralRegex.findAll(enText).map { it.value }.forEach { cmd ->
                    assertTrue(trText.contains(cmd), "$file key '$key' dropped or altered command literal '$cmd'")
                }
                configLiterals.forEach { literal ->
                    if (enText.contains(literal)) {
                        assertTrue(trText.contains(literal), "$file key '$key' dropped config literal '$literal'")
                    }
                }
            }
        }
    }

    @Test
    fun `no unquoted YAML boolean keys, duplicate sibling keys, or em-dashes exist in any messages file`() {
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
            val duplicates = findDuplicateSiblingKeys(text)
            assertEquals(emptyList(), duplicates, "$file has duplicate YAML keys: $duplicates")

            val cfg = bundled(file)
            assertTrue(cfg.isString("commands.marks.off"), "$file must resolve commands.marks.off as a String")
            assertFalse(cfg.contains("commands.marks.false"), "$file must not contain commands.marks.false")
            assertTrue(cfg.isString("setup.ui.on"), "$file must resolve setup.ui.on as a String")
            assertTrue(cfg.isString("setup.ui.off"), "$file must resolve setup.ui.off as a String")
            assertFalse(cfg.contains("setup.ui.true"), "$file must not contain setup.ui.true")
            assertFalse(cfg.contains("setup.ui.false"), "$file must not contain setup.ui.false")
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
    fun `file-backed round trip of every setup setting and option keeps config yml comments`(@TempDir tempDir: Path) {
        val originalText = bundledText("config.yml")
        val before = commentsOf(originalText)
        assertTrue(before.isNotEmpty())

        val configFile = File(tempDir.toFile(), "config.yml")
        configFile.writeText(originalText, Charsets.UTF_8)

        SetupCatalog.steps.forEach { step ->
            when (step) {
                is SetupStep.Toggle -> {
                    for (value in listOf(!step.default, step.default)) {
                        val cfg = YamlConfiguration.loadConfiguration(configFile)
                        cfg.set(step.configPath, value)
                        cfg.save(configFile)
                        val reloaded = YamlConfiguration.loadConfiguration(configFile)
                        assertEquals(value, reloaded.getBoolean(step.configPath), "toggle '${step.configPath}' round-trip mismatch")
                    }
                }
                is SetupStep.Choice -> {
                    for (opt in step.options) {
                        val cfg = YamlConfiguration.loadConfiguration(configFile)
                        cfg.set(step.configPath, opt.value)
                        cfg.save(configFile)
                        val reloaded = YamlConfiguration.loadConfiguration(configFile)
                        assertEquals(
                            opt.value.toString(),
                            reloaded.get(step.configPath)?.toString(),
                            "choice '${step.configPath}' option '${opt.optionId}' round-trip mismatch"
                        )
                    }
                }
                is SetupStep.DiscordWebhook, is SetupStep.Info -> { /* handled separately */ }
            }
        }

        val after = commentsOf(configFile.readText(Charsets.UTF_8))
        assertTrue(after.containsAll(before), "comments lost: ${before - after.toSet()}")
    }

    private fun commentsOf(yaml: String): List<String> =
        yaml.lines().mapNotNull { line -> line.indexOf('#').takeIf { it >= 0 }?.let { line.substring(it).trim() } }
}
