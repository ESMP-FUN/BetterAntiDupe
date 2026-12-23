package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import org.bukkit.Location
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetupControllerAndCatalogTest {

    private class InlineBackend : PlatformScheduler.Backend {
        override val isFolia: Boolean = false
        override val platformName: String = "Paper"
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = true
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) = task.run()
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            task.run(); return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            task.run(); return true
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) = task.run()
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) = task.run()
        override fun scheduleAsync(plugin: Plugin, task: Runnable) = task.run()
    }

    private class StubPlugin : JavaPlugin() {
        lateinit var testConfig: YamlConfiguration
        override fun getConfig(): org.bukkit.configuration.file.FileConfiguration = testConfig
    }

    private fun stubPlugin(dir: File, logger: Logger): StubPlugin {
        val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
        return (unsafe.allocateInstance(StubPlugin::class.java) as StubPlugin).also { p ->
            p.testConfig = YamlConfiguration()
            JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(p, dir)
            JavaPlugin::class.java.getDeclaredField("logger").apply { isAccessible = true }.set(p, logger)
            JavaPlugin::class.java.getDeclaredField("isEnabled").apply { isAccessible = true }.set(p, true)
        }
    }

    private fun loadEnglishMessages() {
        val defaults = YamlConfiguration.loadConfiguration(File("../src/main/resources/messages.yml"))
        Messages.loadForTest(YamlConfiguration(), defaults, emptyMap(), language = "en")
    }

    @Test
    fun `SetupCatalog formats creative unknown values, pluralization, and 4 stacks`() {
        loadEnglishMessages()
        val creative = SetupCatalog.steps.first { it.id == "creative" } as SetupStep.Choice
        assertEquals("Only note it down (default)", creative.formatCurrent!!.invoke(null, "RECORD"))
        assertEquals("Also alert staff", creative.formatCurrent!!.invoke(null, " alert "))
        assertEquals("IGNORE", creative.formatCurrent!!.invoke(null, " IGNORE "))
        assertEquals("not set", creative.formatCurrent!!.invoke(null, "   "))

        val limit = SetupCatalog.steps.first { it.id == "take-back-limit" } as SetupStep.Choice
        assertEquals("No limit (default)", limit.formatCurrent!!.invoke(null, 0))
        assertEquals("1 item", limit.formatCurrent!!.invoke(null, 1))
        assertEquals("One stack (64 items)", limit.formatCurrent!!.invoke(null, 64))
        assertEquals("4 stacks (256 items)", limit.formatCurrent!!.invoke(null, 256))
        assertEquals("100 items", limit.formatCurrent!!.invoke(null, 100))

        val gap = SetupCatalog.steps.first { it.id == "alert-gap" } as SetupStep.Choice
        assertEquals("1 second", gap.formatCurrent!!.invoke(null, 1))
        assertEquals("30 seconds (default)", gap.formatCurrent!!.invoke(null, 30))
        assertEquals("1 minute", gap.formatCurrent!!.invoke(null, 60))
        assertEquals("2 minutes", gap.formatCurrent!!.invoke(null, 120))
        assertEquals("45 seconds", gap.formatCurrent!!.invoke(null, 45))
    }

    private fun fakePlayer(id: UUID, name: String = "Admin"): org.bukkit.entity.Player =
        java.lang.reflect.Proxy.newProxyInstance(
            SetupControllerAndCatalogTest::class.java.classLoader,
            arrayOf(org.bukkit.entity.Player::class.java)
        ) { self, m, args ->
            when (m.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "getUniqueId" -> id
                "getName" -> name
                "isOnline" -> true
                else -> null
            }
        } as org.bukkit.entity.Player

    @Test
    fun `a failed reload after saving is not reported as a failed save`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val configFile = File(dir, "config.yml").apply { writeText("shadow_mode: true\n") }
        val controller = SetupController(
            plugin, PlatformScheduler(plugin, InlineBackend(), logger), SetupState(dir, logger),
            onChanged = { error("materials.yml is broken") }
        )
        val actor = fakePlayer(UUID.randomUUID())
        val watchOnly = SetupCatalog.steps.first { it.id == "watch-only" } as SetupStep.Toggle

        var done = false
        var failed = false
        controller.applyToggle(actor, watchOnly, false, onError = { failed = true }) { done = true }
        assertTrue(done)
        assertFalse(failed)
        assertTrue(controller.needsRestart(actor.uniqueId))
        assertFalse(YamlConfiguration.loadConfiguration(configFile).getBoolean("shadow_mode"))
    }

    @Test
    fun `apply preserves manual disk edits and comments, logs audit line, and refuses malformed config`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val auditLines = mutableListOf<String>()
        val logger = Logger.getAnonymousLogger().apply {
            useParentHandlers = false
            addHandler(object : java.util.logging.Handler() {
                override fun publish(record: java.util.logging.LogRecord) { auditLines += record.message }
                override fun flush() {}
                override fun close() {}
            })
        }
        val plugin = stubPlugin(dir, logger)
        val configFile = File(dir, "config.yml")
        configFile.writeText(
            """
            # Keep this comment
            shadow_mode: true
            custom_manual_key: "keep-me"
            setup:
              reminder:
                enabled: false
            """.trimIndent() + "\n",
            Charsets.UTF_8
        )
        plugin.testConfig.loadFromString("shadow_mode: true\n")

        var reloads = 0
        val state = SetupState(dir, logger)
        val scheduler = PlatformScheduler(plugin, InlineBackend(), logger)
        val controller = SetupController(plugin, scheduler, state, onChanged = {
            reloads++
            plugin.testConfig = YamlConfiguration.loadConfiguration(configFile)
        })
        val actor = fakePlayer(UUID.randomUUID(), "Owner")
        val watchOnly = SetupCatalog.steps.first { it.id == "watch-only" } as SetupStep.Toggle
        val webhookStep = SetupCatalog.steps.first { it.id == "discord-webhook" } as SetupStep.DiscordWebhook

        var doneCalled = false
        controller.applyToggle(actor, watchOnly, false) { doneCalled = true }
        assertTrue(doneCalled)
        assertEquals(1, reloads)
        assertTrue(auditLines.any { it.contains("Owner") && it.contains("shadow_mode") && it.contains("true -> false") })

        val savedText = configFile.readText(Charsets.UTF_8)
        assertTrue(savedText.contains("# Keep this comment"))
        assertTrue(savedText.contains("custom_manual_key: keep-me"))
        assertTrue(savedText.contains("shadow_mode: false"))
        assertTrue(File(dir, "config.yml.bak").exists())
        assertFalse(controller.isEnabled("shadow_mode", true))
        assertFalse(controller.remindersEnabled)

        // Webhook URL validation rejects non-Discord URLs and redacts valid URLs in logs.
        var invalidUrl = false
        controller.applyDiscordWebhook(actor, webhookStep, "http://evil.example/hook", onInvalidUrl = { invalidUrl = true })
        assertTrue(invalidUrl)
        val secretUrl = "https://discord.com/api/webhooks/123456789/super_secret_token_value"
        auditLines.clear()
        controller.applyDiscordWebhook(actor, webhookStep, secretUrl)
        assertTrue(auditLines.none { it.contains("super_secret_token_value") })
        assertTrue(auditLines.any { it.contains("<redacted>") })

        // Malformed file on disk must not be overwritten.
        configFile.writeText("shadow_mode: [broken\n", Charsets.UTF_8)
        var errored = false
        controller.applyToggle(actor, watchOnly, true, onError = { errored = true })
        assertTrue(errored)
        assertEquals("shadow_mode: [broken\n", configFile.readText(Charsets.UTF_8))
    }

    @Test
    fun `start and complete clear stale paused state and quit auto-pauses active session`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val state = SetupState(dir, logger)
        val scheduler = PlatformScheduler(plugin, InlineBackend(), logger)
        val controller = SetupController(plugin, scheduler, state, onChanged = {})
        val admin = UUID.randomUUID()

        controller.jumpTo(admin, 4)
        controller.pause(admin)
        assertEquals(4, state.pausedIndex(admin))

        controller.start(admin)
        assertNull(state.pausedIndex(admin))
        assertEquals(0, controller.activeIndex(admin))

        controller.jumpTo(admin, 6)
        controller.onPlayerQuit(admin)
        assertNull(controller.activeIndex(admin))
        assertEquals(6, state.pausedIndex(admin))

        controller.resume(admin)
        assertEquals(6, controller.activeIndex(admin))
        controller.complete(admin)
        assertNull(controller.activeIndex(admin))
        assertNull(state.pausedIndex(admin))
        assertTrue(state.completed)
    }

    @Test
    fun `AtomicYamlWriter round trips every setup option with backup and comments intact`(@TempDir tempDir: Path) {
        val source = File("../src/main/resources/config.yml").readText(Charsets.UTF_8)
        val before = source.lines().mapNotNull { line -> line.indexOf('#').takeIf { it >= 0 }?.let { line.substring(it).trim() } }
        val configFile = File(tempDir.toFile(), "config.yml")
        configFile.writeText(source, Charsets.UTF_8)

        SetupCatalog.steps.forEach { step ->
            when (step) {
                is SetupStep.Toggle -> {
                    for (value in listOf(!step.default, step.default)) {
                        val cfg = YamlConfiguration.loadConfiguration(configFile)
                        cfg.set(step.configPath, value)
                        com.esmpfun.antidupe.util.AtomicYamlWriter.writeAtomic(configFile, cfg.saveToString(), backup = true)
                        val reloaded = YamlConfiguration.loadConfiguration(configFile)
                        assertEquals(value, reloaded.getBoolean(step.configPath))
                    }
                }
                is SetupStep.Choice -> {
                    for (opt in step.options) {
                        val cfg = YamlConfiguration.loadConfiguration(configFile)
                        cfg.set(step.configPath, opt.value)
                        com.esmpfun.antidupe.util.AtomicYamlWriter.writeAtomic(configFile, cfg.saveToString(), backup = true)
                        val reloaded = YamlConfiguration.loadConfiguration(configFile)
                        assertEquals(opt.value.toString(), reloaded.get(step.configPath)?.toString())
                    }
                }
                is SetupStep.DiscordWebhook, is SetupStep.Info -> { /* handled separately */ }
            }
        }

        assertTrue(File(tempDir.toFile(), "config.yml.bak").isFile)
        val after = configFile.readText(Charsets.UTF_8).lines().mapNotNull { line ->
            line.indexOf('#').takeIf { it >= 0 }?.let { line.substring(it).trim() }
        }
        assertTrue(after.containsAll(before), "comments lost: ${before - after.toSet()}")
    }
}
