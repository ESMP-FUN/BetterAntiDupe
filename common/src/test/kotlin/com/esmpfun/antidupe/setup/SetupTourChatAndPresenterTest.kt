@file:Suppress("DEPRECATION")
package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import net.md_5.bungee.api.chat.BaseComponent
import net.md_5.bungee.api.chat.TextComponent
import org.bukkit.Location
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetupTourChatAndPresenterTest {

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
            p.testConfig = YamlConfiguration().apply {
                set("language", "en")
                set("shadow_mode", true)
                set("notifications.rate_limit_seconds", 30)
            }
            JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(p, dir)
            JavaPlugin::class.java.getDeclaredField("logger").apply { isAccessible = true }.set(p, logger)
            JavaPlugin::class.java.getDeclaredField("isEnabled").apply { isAccessible = true }.set(p, true)
        }
    }

    private fun fakePlayer(id: UUID): Pair<Player, CopyOnWriteArrayList<String>> {
        val sent = CopyOnWriteArrayList<String>()
        val spigot = object : Player.Spigot() {
            @Deprecated("Deprecated in Java")
            override fun sendMessage(vararg components: BaseComponent) {
                sent.add(TextComponent.toLegacyText(*components))
            }
            @Deprecated("Deprecated in Java")
            override fun sendMessage(component: BaseComponent) {
                sent.add(TextComponent.toLegacyText(component))
            }
        }
        val player = Proxy.newProxyInstance(
            SetupTourChatAndPresenterTest::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { self, m, args ->
            when (m.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "getUniqueId" -> id
                "getName" -> "Admin"
                "isOnline" -> true
                "getLocale" -> "en_US"
                "hasPermission" -> true
                "spigot" -> spigot
                "sendMessage" -> { (args?.firstOrNull() as? String)?.let(sent::add); null }
                else -> null
            }
        } as Player
        return player to sent
    }

    private fun loadEnglishMessages() {
        val defaults = YamlConfiguration.loadConfiguration(File("../src/main/resources/messages.yml"))
        Messages.loadForTest(YamlConfiguration(), defaults, emptyMap(), language = "en")
    }

    @Test
    fun `SetupPresenter formats toggle and choice views, intro lines, back flag, and bounds`(@TempDir tempDir: Path) {
        loadEnglishMessages()
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val state = SetupState(dir, logger)
        val controller = SetupController(plugin, PlatformScheduler(plugin, InlineBackend(), logger), state, onChanged = {})
        val presenter = SetupPresenter(controller)
        val (admin, _) = fakePlayer(UUID.randomUUID())

        val langView = presenter.present(admin, 0, intro = true)
        assertNotNull(langView)
        assertEquals(ValueColor.WHITE, langView.currentValueColor)
        assertEquals("English", langView.currentValueText)
        assertFalse(langView.hasBack)
        assertTrue(langView.introLines.isNotEmpty())

        val watchOn = presenter.present(admin, 1, intro = false)
        assertNotNull(watchOn)
        assertEquals(ValueColor.GREEN, watchOn.currentValueColor)
        assertEquals("On", watchOn.currentValueText)
        assertTrue(watchOn.hasBack)
        assertTrue(watchOn.introLines.isEmpty())

        val watchOffPlugin = stubPlugin(dir, logger).apply {
            testConfig.set("shadow_mode", false)
            testConfig.set("notifications.rate_limit_seconds", 30)
        }
        val offController = SetupController(watchOffPlugin, PlatformScheduler(watchOffPlugin, InlineBackend(), logger), state, onChanged = {})
        val offPresenter = SetupPresenter(offController)
        val watchOff = offPresenter.present(admin, 1, intro = false)
        assertNotNull(watchOff)
        assertEquals(ValueColor.RED, watchOff.currentValueColor)
        assertEquals("Off", watchOff.currentValueText)

        val gapIndex = SetupCatalog.steps.indexOfFirst { it.id == "alert-gap" }
        val gapView = offPresenter.present(admin, gapIndex, intro = false)
        assertNotNull(gapView)
        assertEquals(ValueColor.WHITE, gapView.currentValueColor)
        assertEquals("30 seconds (default)", gapView.currentValueText)

        assertNull(presenter.present(admin, SetupCatalog.count, intro = false))
        assertNull(presenter.present(admin, -1, intro = false))
    }

    @Test
    fun `SetupTourChat wraps long choice rows, tracks progress, renders toggle controls, and completes`(@TempDir tempDir: Path) {
        loadEnglishMessages()
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val state = SetupState(dir, logger)
        val controller = SetupController(plugin, PlatformScheduler(plugin, InlineBackend(), logger), state, onChanged = {})
        val chat = SetupTourChat(controller)
        val (admin, sent) = fakePlayer(UUID.randomUUID())

        // Step 0 (language) has 7 choices; buttons must wrap so no choice row exceeds MAX_CHOICE_ROW_WIDTH.
        chat.render(admin, 0, intro = true)
        assertEquals(0, controller.activeIndex(admin.uniqueId))
        val joined0 = sent.joinToString("\n")
        assertTrue(joined0.contains("Welcome to the BetterAntiDupe setup"))
        assertFalse(joined0.contains("[Back]"))
        assertTrue(joined0.contains("[English]"))
        assertTrue(joined0.contains("[Player's language]"))
        val choiceRows = joined0.lines().filter { it.contains("[English]") || it.contains("[Player's language]") }
        assertTrue(choiceRows.size >= 2, "Expected language choice buttons to wrap across lines, got: $choiceRows")
        choiceRows.forEach { row ->
            val width = SetupTourChat.visibleWidth(row.trimEnd())
            assertTrue(
                width <= SetupTourChat.MAX_CHOICE_ROW_WIDTH,
                "Choice row exceeded ${SetupTourChat.MAX_CHOICE_ROW_WIDTH} chars ($width): '$row'"
            )
        }

        // Step 1 (watch-only) shows toggle and nav buttons and advances activeIndex.
        // With shadow_mode=true, steps 2..5 (take-back settings) are skipped so total visible is 10.
        sent.clear()
        chat.render(admin, 1, intro = false)
        assertEquals(1, controller.activeIndex(admin.uniqueId))
        val joined1 = sent.joinToString("\n")
        assertTrue(joined1.contains("[Turn on]"))
        assertTrue(joined1.contains("[Turn off]"))
        assertTrue(joined1.contains("[Back]"))
        assertTrue(joined1.contains("[Skip]"))
        assertTrue(joined1.contains("[Pause]"))
        assertTrue(joined1.contains("[Stop]"))
        assertEquals(SetupCatalog.steps.indexOfFirst { it.id == "sensitivity" }, controller.nextVisibleIndex(1))
        assertEquals(1, controller.prevVisibleIndex(SetupCatalog.steps.indexOfFirst { it.id == "sensitivity" }))

        // Rendering past the end completes the tour and clears progress.
        sent.clear()
        chat.render(admin, SetupCatalog.count, intro = false)
        assertNull(controller.activeIndex(admin.uniqueId))
        assertTrue(state.completed)
        assertTrue(sent.any { it.contains("All done!") })
    }
}
