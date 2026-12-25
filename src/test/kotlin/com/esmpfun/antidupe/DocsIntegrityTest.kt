package com.esmpfun.antidupe

import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.io.InputStreamReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Keeps user docs aligned with config.yml, materials.yml, plugin.yml, commands, and internal links. */
class DocsIntegrityTest {

    private val docsDir = File("docs")

    private fun bundledYaml(name: String, pathSeparator: Char = '.'): YamlConfiguration {
        val stream = javaClass.classLoader.getResourceAsStream(name)
        assertNotNull(stream, "$name should be on the classpath")
        return YamlConfiguration().apply {
            options().pathSeparator(pathSeparator)
            load(InputStreamReader(stream, Charsets.UTF_8))
        }
    }

    private fun flattenLeafKeys(section: ConfigurationSection, prefix: String = ""): List<String> {
        val out = mutableListOf<String>()
        for (key in section.getKeys(false)) {
            val full = if (prefix.isEmpty()) key else "$prefix.$key"
            val sub = section.getConfigurationSection(key)
            if (sub != null) {
                out.addAll(flattenLeafKeys(sub, full))
            } else {
                out.add(full)
            }
        }
        return out
    }

    private fun yamlBlocks(markdown: String): List<String> =
        Regex("```yaml\\s*\\n(.*?)```", RegexOption.DOT_MATCHES_ALL)
            .findAll(markdown)
            .map { it.groupValues[1] }
            .toList()

    private fun slugify(heading: String): String {
        var s = heading.trim().lowercase()
        s = Regex("`([^`]*)`").replace(s) { it.groupValues[1] }
        s = Regex("[^a-z0-9\\s-]").replace(s, "")
        s = Regex("\\s+").replace(s.trim(), "-")
        return s
    }

    private fun canonicalDocForConfigKey(key: String): String = when {
        key == "language" -> "using-it/language-and-messages.md"
        key.startsWith("notifications.") -> "using-it/alerts-outside-the-game.md"
        key == "shadow_mode" || key == "auto_delete_dupes" || key == "on_confirm_command" ||
            key.startsWith("enforcement.") -> "getting-started/watch-or-remove.md"
        key.startsWith("storage.") || key.startsWith("redis.") -> "getting-started/storage.md"
        key.startsWith("prevent-") -> "using-it/what-it-blocks-and-catches.md"
        else -> "reference/settings.md"
    }

    @Test
    fun `install md matches current plugin version`() {
        val pluginYml = bundledYaml("plugin.yml", pathSeparator = '/')
        val version = pluginYml.getString("version")
        assertNotNull(version, "plugin.yml should declare version")
        val installText = File(docsDir, "getting-started/install.md").readText(Charsets.UTF_8)
        assertTrue(
            installText.contains("BetterAntiDupe-$version.jar"),
            "install.md should reference BetterAntiDupe-$version.jar"
        )
        assertTrue(
            installText.contains("=== BetterAntiDupe v$version ==="),
            "install.md should show startup banner for v$version"
        )
    }

    @Test
    fun `every config yml leaf key is documented on its canonical page`() {
        val config = bundledYaml("config.yml")
        val leafKeys = flattenLeafKeys(config)
        assertTrue(leafKeys.isNotEmpty())

        val docCache = mutableMapOf<String, Pair<String, Set<String>>>()
        fun docInfo(relPath: String): Pair<String, Set<String>> = docCache.getOrPut(relPath) {
            val text = File(docsDir, relPath).readText(Charsets.UTF_8)
            val yamlKeys = mutableSetOf<String>()
            yamlBlocks(text).forEach { block ->
                val parsed = YamlConfiguration()
                try {
                    parsed.loadFromString(block)
                    yamlKeys.addAll(flattenLeafKeys(parsed))
                } catch (_: Exception) {
                }
            }
            text to yamlKeys
        }

        val missing = mutableListOf<String>()
        for (key in leafKeys) {
            val relPath = canonicalDocForConfigKey(key)
            val (text, yamlKeys) = docInfo(relPath)
            val leaf = key.substringAfterLast('.')
            val parent = key.substringBeforeLast('.', "")
            val leafMentioned = text.contains("`$leaf`") || text.contains("<code>$leaf</code>")
            val documented = text.contains(key) ||
                key in yamlKeys ||
                (parent.isNotEmpty() && text.contains(parent) && leafMentioned) ||
                (relPath == "getting-started/watch-or-remove.md" && leafMentioned) ||
                (relPath == "getting-started/storage.md" && leafMentioned) ||
                (relPath == "reference/settings.md" && parent == "ledger.reconciliation" && leafMentioned) ||
                (relPath == "reference/settings.md" && parent == "ledger.witness" && leafMentioned)
            if (!documented) {
                missing += "$key (expected in docs/$relPath)"
            }
        }
        assertEquals(emptyList(), missing, "Undocumented config.yml keys: $missing")
    }

    @Test
    fun `materials yml matches what-gets-tracked md`() {
        val materials = bundledYaml("materials.yml")
        val text = File(docsDir, "using-it/what-gets-tracked.md").readText(Charsets.UTF_8)

        val tracked = materials.getStringList("tracked_materials")
        assertTrue(tracked.isNotEmpty())
        tracked.forEach { mat ->
            assertTrue(text.contains(mat), "what-gets-tracked.md missing default tracked item '$mat'")
        }

        val blocks = yamlBlocks(text).mapNotNull { block ->
            val cfg = YamlConfiguration()
            if (runCatching { cfg.loadFromString(block) }.isSuccess) cfg else null
        }

        for (sectionName in listOf("alert_thresholds", "tmar_limits")) {
            val expected = materials.getConfigurationSection(sectionName)
            assertNotNull(expected, "materials.yml missing $sectionName")
            val docBlock = blocks.firstOrNull { it.isConfigurationSection(sectionName) }
            assertNotNull(docBlock, "what-gets-tracked.md missing yaml block for $sectionName")
            val actual = docBlock.getConfigurationSection(sectionName)!!
            val expectedMap = expected.getKeys(false).associateWith { expected.getInt(it) }
            val actualMap = actual.getKeys(false).associateWith { actual.getInt(it) }
            assertEquals(expectedMap, actualMap, "what-gets-tracked.md $sectionName drifted from materials.yml")
        }
    }

    @Test
    fun `permissions and commands match commands-and-permissions md`() {
        val pluginYml = bundledYaml("plugin.yml", pathSeparator = '/')
        val commandsDoc = File(docsDir, "reference/commands-and-permissions.md").readText(Charsets.UTF_8)

        val permissions = pluginYml.getConfigurationSection("permissions")?.getKeys(false).orEmpty()
        assertTrue(permissions.isNotEmpty())
        permissions.forEach { perm ->
            assertTrue(commandsDoc.contains("`$perm`"), "commands-and-permissions.md missing permission '$perm'")
        }

        listOf("ledger", "status", "stats", "diag", "backup", "inspect", "pause", "resume", "setup", "reload", "marks", "fixstacks", "test", "update", "help").forEach { top ->
            assertTrue(commandsDoc.contains("/adp $top"), "commands-and-permissions.md missing '/adp $top'")
        }

        val subRegex = Regex("""LedgerSubcommand\(\s*name\s*=\s*"([^"]+)"""")
        val subcommands = listOf(
            File("common/src/main/kotlin/com/esmpfun/antidupe/commands/LedgerQueryCommands.kt"),
            File("common/src/main/kotlin/com/esmpfun/antidupe/commands/LedgerActionCommands.kt")
        ).flatMap { file ->
            subRegex.findAll(file.readText(Charsets.UTF_8)).map { it.groupValues[1] }.toList()
        }.filter { it != "help" }.distinct()

        assertTrue(subcommands.isNotEmpty())
        subcommands.forEach { sub ->
            assertTrue(
                commandsDoc.contains("/adp ledger $sub"),
                "commands-and-permissions.md missing '/adp ledger $sub'"
            )
        }
        assertTrue(commandsDoc.contains("remove <player> [confirm]"), "commands-and-permissions.md should document remove confirm syntax")
    }

    @Test
    fun `all doc links, anchors, SUMMARY entries, assets, and plain-dash rules pass`() {
        val mdFiles = docsDir.walkTopDown().filter { it.isFile && it.extension == "md" }.toList().sortedBy { it.path }
        assertTrue(mdFiles.isNotEmpty())

        val headingSlugs = mdFiles.associate { file ->
            val slugs = Regex("^#{1,6}\\s+(.+)$", RegexOption.MULTILINE)
                .findAll(file.readText(Charsets.UTF_8))
                .map { slugify(it.groupValues[1]) }
                .toSet()
            file.canonicalFile to slugs
        }

        val linkRegex = Regex("""\[[^\]]*]\(([^)]+)\)""")
        val imgRegex = Regex("""src=["']([^"']+)["']""")
        val referencedAssets = mutableSetOf<String>()
        val summaryLinks = mutableSetOf<File>()

        for (file in mdFiles) {
            val text = file.readText(Charsets.UTF_8)
            assertFalse(text.contains('—'), "${file.path} contains an em-dash")

            val targets = linkRegex.findAll(text).map { it.groupValues[1] }.toList() +
                imgRegex.findAll(text).map { it.groupValues[1] }.toList()
            for (rawTarget in targets) {
                if (rawTarget.startsWith("http://") || rawTarget.startsWith("https://") || rawTarget.startsWith("mailto:")) {
                    continue
                }
                val pathPart = rawTarget.substringBefore('#')
                val anchor = rawTarget.substringAfter('#', "").takeIf { rawTarget.contains('#') }
                val resolved = if (pathPart.isEmpty()) file.canonicalFile else File(file.parentFile, pathPart).canonicalFile
                assertTrue(resolved.exists(), "Broken link in ${file.path}: '$rawTarget' -> ${resolved.path}")
                if (anchor != null) {
                    val anchors = headingSlugs[resolved].orEmpty()
                    assertTrue(anchor in anchors, "Broken anchor in ${file.path}: '$rawTarget' (found: $anchors)")
                }
                if (resolved.path.contains(".gitbook/assets/")) {
                    referencedAssets.add(resolved.name)
                }
                if (file.name == "SUMMARY.md" && resolved.extension == "md") {
                    summaryLinks.add(resolved)
                }
            }
        }

        val expectedPages = mdFiles.filter { it.name != "SUMMARY.md" }.map { it.canonicalFile }.toSet()
        assertEquals(emptySet(), expectedPages - summaryLinks, "Pages missing from docs/SUMMARY.md")

        val allAssets = File(docsDir, ".gitbook/assets").listFiles()?.filter { it.isFile }?.map { it.name }?.toSet().orEmpty()
        assertEquals(emptySet(), allAssets - referencedAssets, "Unused assets in docs/.gitbook/assets")
    }

    @Test
    fun `api md matches current plugin version and top-level docs stay clean`() {
        val pluginYml = bundledYaml("plugin.yml", pathSeparator = '/')
        val version = pluginYml.getString("version")
        assertNotNull(version, "plugin.yml should declare version")

        val apiDoc = File(docsDir, "developers/api.md").readText(Charsets.UTF_8)
        assertTrue(
            apiDoc.contains("com.github.ESMP-FUN:BetterAntiDupe:v$version"),
            "docs/developers/api.md Gradle snippet should match v$version"
        )
        assertTrue(
            apiDoc.contains("<version>v$version</version>"),
            "docs/developers/api.md Maven snippet should match v$version"
        )

        listOf("README.md", "MODRINTH.md", "SPIGOT.md", "CONTRIBUTING.md", "RELEASING.md").forEach { name ->
            val text = File(name).readText(Charsets.UTF_8)
            assertFalse(text.contains('—'), "$name contains an em-dash")
        }
        assertFalse(File("MODRINTH.md").readText(Charsets.UTF_8).contains("<center>"), "MODRINTH.md should not use <center>")
        assertFalse(File("SPIGOT.md").readText(Charsets.UTF_8).contains("[COLOR=#0000ff]"), "SPIGOT.md should not use #0000ff")

        val sharedUrls = listOf(
            "https://esmp-fun.gitbook.io/plugins/better-anti-dupe",
            "https://esmp-fun.gitbook.io/plugins/better-anti-dupe/developers/api",
            "https://esmp.fun/plugins/privacy.php",
            "https://github.com/ESMP-FUN/BetterAntiDupe/security/advisories/new",
        )
        listOf("README.md", "MODRINTH.md", "SPIGOT.md").forEach { name ->
            val text = File(name).readText(Charsets.UTF_8)
            sharedUrls.forEach { url ->
                assertTrue(text.contains(url), "$name missing shared URL $url")
            }
        }
    }

    @Test
    fun `settings md quick reference covers every config yml leaf key`() {
        val config = bundledYaml("config.yml")
        val settingsDoc = File(docsDir, "reference/settings.md").readText(Charsets.UTF_8)
        assertTrue(settingsDoc.contains("## Quick reference"), "settings.md missing Quick reference heading")
        val missing = flattenLeafKeys(config).filterNot { key -> settingsDoc.contains("`$key`") }
        assertEquals(emptyList(), missing, "settings.md Quick reference missing config.yml keys: $missing")
    }

    @Test
    fun `github issue templates are valid yaml forms without legacy markdown files`() {
        val templateDir = File(".github/ISSUE_TEMPLATE")
        assertFalse(File(templateDir, "bug_report.md").exists(), "legacy bug_report.md should be removed")
        assertFalse(File(templateDir, "feature_request.md").exists(), "legacy feature_request.md should be removed")
        listOf("bug_report.yml", "feature_request.yml", "config.yml").forEach { name ->
            val file = File(templateDir, name)
            assertTrue(file.exists(), "missing ${file.path}")
            val text = file.readText(Charsets.UTF_8)
            assertFalse(text.contains('—'), "${file.path} contains an em-dash")
            val parsed = YamlConfiguration()
            parsed.loadFromString(text)
        }
    }

    @Test
    fun `changelog follows Common Changelog format and hygiene rules`() {
        val text = File("CHANGELOG.md").readText(Charsets.UTF_8)
        assertTrue(text.startsWith("# Changelog"), "CHANGELOG.md should start with '# Changelog'")
        assertFalse(text.contains('—'), "CHANGELOG.md contains an em-dash")
        assertFalse(text.contains('→'), "CHANGELOG.md contains a Unicode arrow")

        val allowedGroups = listOf("Changed", "Added", "Removed", "Fixed")
        val releaseHeadingRegex = Regex("""^## \[\d+\.\d+\.\d+(?:[-+][0-9A-Za-z.-]+)?] - \d{4}-\d{2}-\d{2}$""")

        var currentSection: String? = null
        var lastGroupIndex = -1
        var sectionHasBody = false
        var publishedCount = 0

        fun finishSection() {
            val section = currentSection ?: return
            if (section != "## [Unreleased]") {
                assertTrue(sectionHasBody, "Published changelog section '$section' must not be empty")
            }
        }

        for (line in text.lineSequence()) {
            when {
                line.startsWith("## ") -> {
                    finishSection()
                    val isUnreleased = line == "## [Unreleased]"
                    assertTrue(
                        isUnreleased || releaseHeadingRegex.matches(line),
                        "Invalid changelog section heading: '$line'"
                    )
                    if (!isUnreleased) publishedCount++
                    currentSection = line
                    lastGroupIndex = -1
                    sectionHasBody = false
                }
                line.startsWith("### ") -> {
                    val section = currentSection
                    assertNotNull(section, "Change group '$line' appeared before any '## ' release heading")
                    val groupName = line.removePrefix("### ").trim()
                    val groupIndex = allowedGroups.indexOf(groupName)
                    assertTrue(
                        groupIndex >= 0,
                        "Disallowed changelog group '$line' in '$section' (allowed: $allowedGroups)"
                    )
                    assertTrue(
                        groupIndex > lastGroupIndex,
                        "Changelog group '$line' in '$section' is duplicated or out of order (expected order: $allowedGroups)"
                    )
                    lastGroupIndex = groupIndex
                }
                currentSection != null && line.isNotBlank() && !line.startsWith("[") -> {
                    sectionHasBody = true
                }
            }
        }
        finishSection()

        assertTrue(publishedCount > 0, "CHANGELOG.md should contain at least one published release section")
    }
}
