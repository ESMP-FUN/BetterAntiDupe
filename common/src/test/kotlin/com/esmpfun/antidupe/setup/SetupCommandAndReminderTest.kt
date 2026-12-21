package com.esmpfun.antidupe.setup

import com.esmpfun.antidupe.commands.SetupCommand
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import org.bukkit.Location
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SetupCommandAndReminderTest {

    private class DeferredBackend : PlatformScheduler.Backend {
        val delayed = mutableListOf<Runnable>()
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
            delayed.add(task); return true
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
            p.testConfig = YamlConfiguration().apply { set("setup.reminder.enabled", true) }
            JavaPlugin::class.java.getDeclaredField("dataFolder").apply { isAccessible = true }.set(p, dir)
            JavaPlugin::class.java.getDeclaredField("logger").apply { isAccessible = true }.set(p, logger)
            JavaPlugin::class.java.getDeclaredField("isEnabled").apply { isAccessible = true }.set(p, true)
        }
    }

    private fun fakePlayer(id: UUID, name: String, perms: Set<String> = setOf(SetupReminderService.PERMISSION)): Pair<Player, CopyOnWriteArrayList<String>> {
        val sent = CopyOnWriteArrayList<String>()
        @Suppress("DEPRECATION")
        val spigot = object : Player.Spigot() {
            override fun sendMessage(vararg components: net.md_5.bungee.api.chat.BaseComponent) {
                sent.add(net.md_5.bungee.api.chat.TextComponent.toLegacyText(*components))
            }
            override fun sendMessage(component: net.md_5.bungee.api.chat.BaseComponent) {
                sent.add(net.md_5.bungee.api.chat.TextComponent.toLegacyText(component))
            }
        }
        val player = Proxy.newProxyInstance(
            SetupCommandAndReminderTest::class.java.classLoader,
            arrayOf(Player::class.java)
        ) { self, m, args ->
            when (m.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "getUniqueId" -> id
                "getName" -> name
                "isOnline" -> true
                "getLocale" -> "en_US"
                "hasPermission" -> (args?.firstOrNull() as? String) in perms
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
    fun `SetupCommand falls back permanently on LinkageError, supports chat mode, pause without index, and rejects invalid args`(@TempDir tempDir: Path) {
        loadEnglishMessages()
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val backend = DeferredBackend()
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val state = SetupState(dir, logger)
        val controller = SetupController(plugin, scheduler, state, onChanged = {})

        val dialogCalls = AtomicInteger(0)
        val failingDialog = object : SetupTour {
            override fun render(player: Player, index: Int, intro: Boolean) {
                dialogCalls.incrementAndGet()
                throw NoSuchMethodError("broken dialog API")
            }
            override fun complete(player: Player) {}
        }
        val command = SetupCommand(scheduler, controller, logger, initialDialogTour = failingDialog)
        val (admin, sent) = fakePlayer(UUID.randomUUID(), "Admin")

        // First call tries dialog, hits LinkageError, disables it permanently, and falls back to chat with intro.
        command.execute(admin, listOf("start"))
        assertEquals(1, dialogCalls.get())
        assertTrue(sent.any { it.contains("Welcome to the BetterAntiDupe setup") })
        assertEquals(0, controller.activeIndex(admin.uniqueId))

        // Pause without index saves current step and includes clickable Resume button; pause with no active session reports not-active.
        sent.clear()
        command.execute(admin, listOf("pause"))
        assertEquals(0, state.pausedIndex(admin.uniqueId))
        assertTrue(sent.any { it.contains("Setup paused") && it.contains("[Resume tour]") })

        // Dismiss stops all future reminders permanently.
        val dir3 = File(dir, "case-dismiss").apply { mkdirs() }
        val stateDismiss = SetupState(dir3, logger)
        val ctrlDismiss = SetupController(plugin, scheduler, stateDismiss, onChanged = {})
        val cmdDismiss = SetupCommand(scheduler, ctrlDismiss, logger, initialDialogTour = null)
        cmdDismiss.execute(admin, listOf("dismiss"))
        assertTrue(stateDismiss.dismissed)
        assertTrue(!stateDismiss.canSendWeeklyReminder(SetupReminderService.WEEK_MS * 10, SetupReminderService.WEEK_MS, SetupReminderService.MAX_REMINDERS))

        sent.clear()
        command.execute(admin, listOf("pause"))
        assertTrue(sent.any { it.contains("don't have an active setup tour") })

        // Explicit chat mode works and does not touch dialog.
        sent.clear()
        command.execute(admin, listOf("chat"))
        assertEquals(1, dialogCalls.get())
        assertTrue(sent.any { it.contains("Which language") })

        // Invalid toggle action on a Choice step is rejected without advancing.
        sent.clear()
        command.execute(admin, listOf("enable", "0"))
        assertTrue(sent.any { it.contains("doesn't match this setup step") })
        assertEquals(0, controller.activeIndex(admin.uniqueId))

        // Invalid option id is rejected without advancing.
        sent.clear()
        command.execute(admin, listOf("set", "0", "klingon"))
        assertTrue(sent.any { it.contains("isn't a valid choice") })
        assertEquals(0, controller.activeIndex(admin.uniqueId))

        // Case-insensitive valid option applies and advances chat progress to step 1.
        sent.clear()
        command.execute(admin, listOf("set", "0", "PT_BR"))
        assertEquals(1, controller.activeIndex(admin.uniqueId))
    }

    @Test
    fun `SetupReminderService prevents duplicate reminders under concurrent joins and picks accurate follow-up command`(@TempDir tempDir: Path) {
        loadEnglishMessages()
        val dir = tempDir.toFile()
        val logger = Logger.getAnonymousLogger().apply { useParentHandlers = false }
        val plugin = stubPlugin(dir, logger)
        val backend = DeferredBackend()
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val state = SetupState(dir, logger)
        var now = SetupReminderService.WEEK_MS * 2
        val controller = SetupController(plugin, scheduler, state, clock = { now }, onChanged = {})
        val quitCallbacks = mutableListOf<UUID>()
        val service = SetupReminderService(scheduler, controller, clock = { now }) { quitCallbacks.add(it) }

        val (adminA, sentA) = fakePlayer(UUID.randomUUID(), "AdminA")
        val (adminB, sentB) = fakePlayer(UUID.randomUUID(), "AdminB")

        service.onPlayerJoin(PlayerJoinEvent(adminA, ""))
        service.onPlayerJoin(PlayerJoinEvent(adminB, ""))
        assertEquals(2, backend.delayed.size)
        backend.delayed.forEach { it.run() }
        backend.delayed.clear()

        // Atomic claim ensures only one reminder is sent and counter increments once.
        assertEquals(1, sentA.size + sentB.size)
        assertEquals(1, state.reminderCount)

        // AdminA pauses at step 2 -> follow-up points to /adp setup continue.
        sentA.clear()
        sentB.clear()
        controller.start(adminA.uniqueId)
        controller.jumpTo(adminA.uniqueId, 2)
        controller.pause(adminA.uniqueId)
        now += SetupReminderService.WEEK_MS + 1_000L

        service.onPlayerJoin(PlayerJoinEvent(adminA, ""))
        backend.delayed.single().run()
        backend.delayed.clear()
        assertTrue(sentA.any { it.contains("Carry on") && it.contains("Don't remind me") })

        // AdminB stops after hitting MAX_REMINDERS -> no paused step, so follow-up button runs /adp setup.
        val dir2 = File(dir, "case2").apply { mkdirs() }
        val stateStop = SetupState(dir2, logger)
        val ctrlStop = SetupController(plugin, scheduler, stateStop, clock = { now }, onChanged = {})
        val svcStop = SetupReminderService(scheduler, ctrlStop, clock = { now })
        stateStop.touched = true
        stateStop.reminderCount = SetupReminderService.MAX_REMINDERS
        ctrlStop.stop(adminB.uniqueId)
        now += SetupReminderService.WEEK_MS + 1_000L
        svcStop.onPlayerJoin(PlayerJoinEvent(adminB, ""))
        backend.delayed.single().run()
        backend.delayed.clear()
        assertTrue(sentB.any { it.contains("Start /adp setup") })

        // Quit event cleans up active progress and calls callback.
        controller.start(adminA.uniqueId)
        controller.jumpTo(adminA.uniqueId, 5)
        service.onPlayerQuit(PlayerQuitEvent(adminA, ""))
        assertNull(controller.activeIndex(adminA.uniqueId))
        assertEquals(5, state.pausedIndex(adminA.uniqueId))
        assertEquals(listOf(adminA.uniqueId), quitCallbacks)
    }
}
