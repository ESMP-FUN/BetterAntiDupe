package com.esmpfun.antidupe

import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.io.InputStreamReader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class PluginYmlContractTest {

    private fun bundledYaml(name: String, pathSeparator: Char = '.'): YamlConfiguration {
        val stream = javaClass.classLoader.getResourceAsStream(name)
        assertNotNull(stream, "$name should be on the classpath")
        return YamlConfiguration().apply {
            options().pathSeparator(pathSeparator)
            load(InputStreamReader(stream, Charsets.UTF_8))
        }
    }

    private fun childrenOf(pluginYml: YamlConfiguration, node: String, seen: MutableSet<String> = mutableSetOf()): Set<String> {
        if (!seen.add(node)) return emptySet()
        val section = pluginYml.getConfigurationSection("permissions/$node/children") ?: return emptySet()
        val out = mutableSetOf<String>()
        for (child in section.getKeys(false)) {
            if (section.getBoolean(child)) {
                out.add(child)
                out.addAll(childrenOf(pluginYml, child, seen))
            }
        }
        return out
    }

    @Test
    fun `every hasPermission literal in common sources is declared in plugin yml`() {
        val pluginYml = bundledYaml("plugin.yml", pathSeparator = '/')
        val declared = pluginYml.getConfigurationSection("permissions")?.getKeys(false).orEmpty()
        assertTrue(declared.isNotEmpty())

        val sourceRoot = File("common/src/main/kotlin")
        assertTrue(sourceRoot.isDirectory, "expected ${sourceRoot.absolutePath} to exist")
        val regex = Regex("""hasPermission\(\s*"([^"]+)"\s*\)""")
        val used = mutableSetOf<String>()
        sourceRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            regex.findAll(file.readText()).forEach { match ->
                used.add(match.groupValues[1])
            }
        }
        assertTrue(used.isNotEmpty())
        val undeclared = used - declared
        assertEquals(emptySet(), undeclared, "undeclared permissions used in code: $undeclared")

        val pulseYml = bundledYaml("pluginpulse.yml")
        val pulsePerm = pulseYml.getString("permission")
        assertNotNull(pulsePerm)
        assertTrue(pulsePerm in declared, "pluginpulse.yml permission '$pulsePerm' missing from plugin.yml")
    }

    @Test
    fun `opt-in bypass permissions stay default false and outside admin and ledger hierarchies`() {
        val pluginYml = bundledYaml("plugin.yml", pathSeparator = '/')
        for (optIn in listOf("antidupe.witness.exempt", "antidupe.tag.view")) {
            assertEquals(false, pluginYml.getBoolean("permissions/$optIn/default", true), "$optIn must default to false")
        }
        val adminChildren = childrenOf(pluginYml, "antidupe.admin")
        val ledgerChildren = childrenOf(pluginYml, "antidupe.ledger")
        assertFalse("antidupe.witness.exempt" in adminChildren)
        assertFalse("antidupe.tag.view" in adminChildren)
        assertFalse("antidupe.witness.exempt" in ledgerChildren)
        assertFalse("antidupe.tag.view" in ledgerChildren)

        assertTrue(
            setOf(
                "antidupe.ledger.view",
                "antidupe.ledger.manage",
                "antidupe.ledger.remove",
                "antidupe.ledger.verify",
                "antidupe.ledger.tp"
            ).all { it in ledgerChildren }
        )
        assertTrue(
            setOf(
                "antidupe.ledger",
                "antidupe.alerts",
                "antidupe.admin.setup",
                "antidupe.admin.update",
                "antidupe.ledger.remove",
                "antidupe.ledger.verify"
            ).all { it in adminChildren }
        )
    }

    @Test
    fun `every live key except legacy fallback exists in config yml`() {
        val config = bundledYaml("config.yml")
        val missing = LIVE_KEYS
            .filter { it != "detection.on_confirm_command" }
            .filterNot { config.contains(it) }
        assertEquals(emptyList(), missing, "LIVE_KEYS missing from config.yml: $missing")
    }
}
