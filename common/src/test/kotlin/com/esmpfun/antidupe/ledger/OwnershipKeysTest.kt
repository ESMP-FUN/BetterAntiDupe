package com.esmpfun.antidupe.ledger

import org.bukkit.NamespacedKey
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.nio.file.Files
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OwnershipKeysTest {

    private class CapturingLogger : Logger("keys-test", null) {
        val messages = mutableListOf<String>()
        init {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { messages += record.message }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    private fun makePlugin(dataFolder: File, config: YamlConfiguration): JavaPlugin {
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        val p = unsafe.allocateInstance(TestPlugin::class.java) as TestPlugin
        p.testConfig = config
        JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(p, dataFolder)
        val desc = org.bukkit.plugin.PluginDescriptionFile("BetterAntiDupe", "4.11.0", "com.esmpfun.antidupe.BetterAntiDupe")
        JavaPlugin::class.java.getDeclaredField("description").apply { isAccessible = true }.set(p, desc)
        runCatching { JavaPlugin::class.java.getDeclaredField("pluginMeta").apply { isAccessible = true }.set(p, desc) }
        return p
    }

    private class TestPlugin : JavaPlugin() {
        lateinit var testConfig: YamlConfiguration
        override fun getConfig(): FileConfiguration = testConfig
    }

    @Test
    fun `renaming keys twice keeps all earlier keys and creates missing data folder`() {
        val root = Files.createTempDirectory("ownership-keys").toFile()
        val dataFolder = File(root, "nested-plugin-dir")
        assertFalse(dataFolder.exists())
        val log = CapturingLogger()

        val cfg1 = YamlConfiguration().apply {
            set("ownership.namespace", "firstns")
            set("ownership.key", "k1")
        }
        val r1 = OwnershipKeys.resolve(makePlugin(dataFolder, cfg1), log)
        assertTrue(dataFolder.isDirectory)
        assertEquals("firstns:k1", r1.primary.toString())
        assertTrue(r1.legacy.isEmpty())

        val cfg2 = YamlConfiguration().apply {
            set("ownership.namespace", "secondns")
            set("ownership.key", "k2")
        }
        val r2 = OwnershipKeys.resolve(makePlugin(dataFolder, cfg2), log)
        assertEquals("secondns:k2", r2.primary.toString())
        assertEquals(listOf("firstns:k1"), r2.legacy.map { it.toString() })
        assertTrue(log.messages.any { it.contains("ownership-key") && !it.contains("->") })

        val cfg3 = YamlConfiguration().apply {
            set("ownership.namespace", "thirdns")
            set("ownership.key", "k3")
        }
        val r3 = OwnershipKeys.resolve(makePlugin(dataFolder, cfg3), log)
        assertEquals("thirdns:k3", r3.primary.toString())
        assertTrue(r3.legacy.map { it.toString() }.containsAll(listOf("firstns:k1", "secondns:k2")))
        assertTrue(r3.allQualified.containsAll(listOf(
            "thirdns:k3", "thirdns:k3_sig",
            "secondns:k2", "secondns:k2_sig",
            "firstns:k1", "firstns:k1_sig"
        )))
        assertEquals(setOf("thirdns", "secondns", "firstns"), r3.protectedNamespaces)
    }

    @Test
    fun `rejects minecraft namespace in both primary and legacy keys`() {
        val dataFolder = Files.createTempDirectory("ownership-mc").toFile()
        val log = CapturingLogger()
        val cfg = YamlConfiguration().apply {
            set("ownership.namespace", "minecraft")
            set("ownership.key", "bad_key")
            set("ownership.legacy_keys", listOf("minecraft:sneaky", "goodns:old_key"))
        }
        val resolved = OwnershipKeys.resolve(makePlugin(dataFolder, cfg), log)
        assertEquals(NamespacedKey("betterantidupe", "adp_owner"), resolved.primary)
        assertEquals(listOf("goodns:old_key"), resolved.legacy.map { it.toString() })
        assertTrue(log.messages.any { it.contains("ownership.legacy_keys") && it.contains("minecraft") })
    }
}
