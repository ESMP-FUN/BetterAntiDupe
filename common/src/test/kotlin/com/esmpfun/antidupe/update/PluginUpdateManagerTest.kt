package com.esmpfun.antidupe.update

import io.github.darkstarworks.pluginpulse.UpdateInfo
import io.github.darkstarworks.pluginpulse.UpdateMode
import io.github.darkstarworks.pluginpulse.UpdateSubcommand
import io.github.darkstarworks.pluginpulse.Updater
import io.github.darkstarworks.pluginpulse.engine.EngineSettings
import io.github.darkstarworks.pluginpulse.notify.NoticeTemplates
import io.github.darkstarworks.pluginpulse.notify.UpdateNotifier
import io.github.darkstarworks.pluginpulse.platform.SchedulerAdapter
import io.github.darkstarworks.pluginpulse.source.HttpSupport
import io.github.darkstarworks.pluginpulse.source.SourceContext
import io.github.darkstarworks.pluginpulse.source.UpdateSource
import net.kyori.adventure.text.Component
import net.kyori.adventure.text.event.ClickEvent
import net.kyori.adventure.text.minimessage.MiniMessage
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Bukkit
import org.bukkit.Server
import org.bukkit.command.CommandSender
import org.bukkit.command.ConsoleCommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.plugin.PluginDescriptionFile
import org.bukkit.plugin.PluginManager
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.lang.reflect.Proxy
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PluginUpdateManagerTest {

    private companion object {
        const val PLUS_PAGE = "https://esmp.fun/plugins/better-anti-dupe-plus"
        val PLAIN: PlainTextComponentSerializer = PlainTextComponentSerializer.plainText()
        val MINI: MiniMessage = MiniMessage.miniMessage()

        inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, m, args ->
                when (m.name) {
                    "equals" -> self === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "${T::class.java.simpleName}Proxy"
                    else -> call(m.name, args ?: emptyArray())
                }
            } as T

        fun collectClickEvents(component: Component, out: MutableList<Pair<String, ClickEvent>> = mutableListOf()): List<Pair<String, ClickEvent>> {
            val click = component.clickEvent()
            if (click != null) {
                out.add(PLAIN.serialize(component) to click)
            }
            for (child in component.children()) {
                collectClickEvents(child, out)
            }
            return out
        }

        fun updateInfo(version: String, downloadUrl: String? = null, pageUrl: String = PLUS_PAGE): UpdateInfo =
            UpdateInfo(
                version,
                "",
                downloadUrl,
                if (downloadUrl != null) "BetterAntiDupe-$version.jar" else null,
                emptyMap(),
                -1L,
                true,
                pageUrl,
                1_760_000_000_000L
            )
    }

    private class FakeSource(
        private val id: String,
        @Volatile var current: UpdateInfo
    ) : UpdateSource {
        override fun fetchLatest(ctx: SourceContext): UpdateInfo = current
        override fun cacheKey(): String = "fake:$id"
        override fun name(): String = id
    }

    private class TestScheduler : SchedulerAdapter {
        private val noOpHandle = SchedulerAdapter.TaskHandle { }
        override fun runAsync(task: Runnable) = task.run()
        override fun runAsyncRepeating(task: Runnable, delayTicks: Long, periodTicks: Long): SchedulerAdapter.TaskHandle = noOpHandle
        override fun runGlobal(task: Runnable) = task.run()
        override fun runAtEntity(entity: Entity, task: Runnable) = task.run()
    }

    private class StubPlugin : JavaPlugin() {
        lateinit var testConfig: YamlConfiguration
        override fun getConfig(): org.bukkit.configuration.file.FileConfiguration = testConfig
    }

    private data class CapturedMessages(
        val plain: CopyOnWriteArrayList<String> = CopyOnWriteArrayList(),
        val components: CopyOnWriteArrayList<Component> = CopyOnWriteArrayList()
    ) {
        fun allVisible(): List<String> =
            plain.toList() + components.map { PLAIN.serialize(it) }
    }

    private class Harness(
        val installedVersion: String = "5.0.0",
        val coreSource: FakeSource = FakeSource("core-fake", updateInfo("5.0.0", "https://example.com/core.jar", "https://modrinth.com/plugin/betterantidupe")),
        val plusSource: FakeSource = FakeSource("plus-fake", updateInfo("5.0.1", null, PLUS_PAGE))
    ) {
        val dir: File = createTempDirectory("bad-update-test").toFile()
        val logger: Logger = Logger.getLogger("PluginUpdateManagerTest")
        val online: MutableList<Player> = mutableListOf()
        val serverField = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
        val prevServer: Any? = serverField.get(null)
        val consoleMessages = CapturedMessages()
        val consoleSender: ConsoleCommandSender = proxy { m, args ->
            when (m) {
                "getName" -> "CONSOLE"
                "hasPermission" -> true
                "sendMessage" -> {
                    captureMessage(args, consoleMessages)
                    null
                }
                else -> null
            }
        }
        val pluginManager: PluginManager = proxy { _, _ -> null }
        val server: Server = proxy { m, args ->
            when (m) {
                "getOnlinePlayers" -> online
                "getConsoleSender" -> consoleSender
                "getPluginManager" -> pluginManager
                "getUpdateFolderFile" -> File(dir, "update")
                "isPrimaryThread" -> true
                "getLogger" -> logger
                "getName" -> "TestServer"
                "getVersion" -> "1.21.11"
                "getBukkitVersion" -> "1.21.11-R0.1-SNAPSHOT"
                else -> null
            }
        }
        val plugin: JavaPlugin = run {
            val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
            val unsafe = f.get(null) as sun.misc.Unsafe
            unsafe.allocateInstance(StubPlugin::class.java) as StubPlugin
        }.also { p ->
            p.testConfig = YamlConfiguration()
            fun setField(name: String, value: Any?) {
                JavaPlugin::class.java.getDeclaredField(name).apply { isAccessible = true }.set(p, value)
            }
            setField("dataFolder", dir)
            setField("logger", logger)
            setField("server", server)
            setField("isEnabled", true)
            val desc = PluginDescriptionFile("BetterAntiDupe", installedVersion, "com.esmpfun.antidupe.BetterAntiDupe")
            setField("description", desc)
            try { setField("pluginMeta", desc) } catch (_: NoSuchFieldException) {}
        }
        val scheduler = TestScheduler()
        val sharedHttp = HttpSupport.SharedClient()
        val coreUpdater: Updater
        val plusNotifier: UpdateNotifier
        val plusEngine: PluginUpdateManager.PlusUpdateEngine
        val manager: PluginUpdateManager

        init {
            serverField.set(null, server)
            coreUpdater = Updater.builder(plugin)
                .currentVersion(installedVersion)
                .mode(UpdateMode.NOTIFY)
                .checkInterval(Duration.ofHours(6))
                .source(coreSource)
                .permission("antidupe.admin.update")
                .commandRoot("/adp")
                .prefix("<gold>[AntiDupe]</gold>")
                .selfRegisterCommand(false)
                .scheduler(scheduler)
                .sharedHttpClient(sharedHttp)
                .build()
            plusNotifier = PluginUpdateManager.buildPlusNotifier(PluginUpdateManager.DEFAULT_PLUS_PREFIX, "/adp")
            val plusSettings = EngineSettings(
                PluginUpdateManager.PLUS_USER_AGENT_NAME,
                installedVersion,
                listOf(plusSource),
                UpdateMode.NOTIFY,
                Duration.ofHours(6),
                Duration.ZERO,
                "antidupe.admin.update",
                null,
                null,
                null,
                "https://github.com/ESMP-FUN/BetterAntiDupe",
                true,
                1,
                null,
                sharedHttp,
                null,
                null
            )
            plusEngine = PluginUpdateManager.PlusUpdateEngine(
                plugin = plugin,
                settings = plusSettings,
                stateRoot = dir.toPath().resolve("pluginpulse").resolve("plus"),
                scheduler = scheduler,
                plusNotifier = plusNotifier,
                coreLatestProvider = {
                    coreUpdater.pendingUpdate()?.version()
                        ?: coreUpdater.heldUpdate()?.version()
                        ?: coreUpdater.lastResult()?.info()?.version()
                }
            )
            manager = PluginUpdateManager(
                plugin = plugin,
                coreUpdater = coreUpdater,
                coreSubcommand = UpdateSubcommand(coreUpdater),
                plusEngine = plusEngine,
                plusNotifier = plusNotifier,
                plusMode = UpdateMode.NOTIFY,
                scheduler = scheduler,
                sharedHttp = sharedHttp,
                plusStartDelayTicks = 0L
            )
            manager.start()
        }

        fun fakePlayer(name: String, perms: Set<String>): Pair<Player, CapturedMessages> {
            val captured = CapturedMessages()
            val player = proxy<Player> { m, args ->
                when (m) {
                    "getName" -> name
                    "isOnline" -> true
                    "getLocale" -> "en_us"
                    "hasPermission" -> (args[0] as String) in perms
                    "sendMessage" -> {
                        captureMessage(args, captured)
                        null
                    }
                    else -> null
                }
            }
            return player to captured
        }

        fun close() {
            manager.shutdown()
            serverField.set(null, prevServer)
            dir.deleteRecursively()
        }

        private fun captureMessage(args: Array<out Any?>, captured: CapturedMessages) {
            when (val a = args.firstOrNull()) {
                is String -> captured.plain.add(a)
                is Component -> captured.components.add(a)
                is Array<*> -> captured.plain.add(a.joinToString(""))
            }
        }
    }

    @Test
    fun `EsmpReleasesSource parses adplus entry and converts unix seconds`() {
        val json = """
            {
              "releases": [
                { "product": "other", "name": "Other", "version": "9.9.9", "notes": "skip", "released_at": 1700000000, "page": "https://esmp.fun/plugins/other" },
                { "product": "adplus", "name": "Better Anti-Dupe Plus", "version": "5.0.1", "notes": "Early fixes", "released_at": 1766000000, "page": "https://esmp.fun/plugins/better-anti-dupe-plus" }
              ]
            }
        """.trimIndent()
        val info = EsmpReleasesSource.parse(json, "adplus", "https://fallback.example/plus")
        assertEquals("5.0.1", info.version())
        assertEquals("Early fixes", info.changelog())
        assertNull(info.downloadUrl())
        assertNull(info.fileName())
        assertTrue(info.hashes().isEmpty())
        assertEquals(PLUS_PAGE, info.releasePageUrl())
        assertEquals(1_766_000_000_000L, info.publishedEpochMs())
    }

    @Test
    fun `EsmpReleasesSource handles ms timestamp missing page missing released_at and unlisted product`() {
        val msJson = """
            { "releases": [ { "product": "adplus", "version": "5.0.2", "released_at": 1766000000123, "page": "  " } ] }
        """.trimIndent()
        val msInfo = EsmpReleasesSource.parse(msJson, "adplus", "https://fallback.example/plus")
        assertEquals("5.0.2", msInfo.version())
        assertEquals("https://fallback.example/plus", msInfo.releasePageUrl())
        assertEquals(1_766_000_000_123L, msInfo.publishedEpochMs())

        val noTimeJson = """{ "releases": [ { "product": "adplus", "version": "5.0.3" } ] }"""
        val noTimeInfo = EsmpReleasesSource.parse(noTimeJson, "adplus", "https://fallback.example/plus")
        assertEquals(-1L, noTimeInfo.publishedEpochMs())
        assertEquals("https://fallback.example/plus", noTimeInfo.releasePageUrl())

        val unlistedJson = """{ "releases": [ { "product": "tcpws", "version": "1.2.3" } ] }"""
        val unlistedInfo = EsmpReleasesSource.parse(unlistedJson, "adplus", "https://fallback.example/plus")
        assertEquals("0.0.0", unlistedInfo.version())
        assertNull(unlistedInfo.downloadUrl())
        assertEquals("https://fallback.example/plus", unlistedInfo.releasePageUrl())
    }

    @Test
    fun `EsmpReleasesSource rejects HTML error page and missing releases array`() {
        assertFailsWith<IllegalStateException> {
            EsmpReleasesSource.parse("<html>502 Bad Gateway</html>", "adplus", PLUS_PAGE)
        }
        assertFailsWith<IllegalStateException> {
            EsmpReleasesSource.parse("""{"error":"bad"}""", "adplus", PLUS_PAGE)
        }
    }

    @Test
    fun `shouldNotifyPlus only fires when Plus is ahead of installed and latest Core`() {
        assertTrue(shouldNotifyPlus("5.0.0", null, "5.0.1"))
        assertTrue(shouldNotifyPlus("5.0.0", "5.0.0", "5.0.1"))
        assertFalse(shouldNotifyPlus("5.0.0", "5.1.0", "5.1.0"))
        assertFalse(shouldNotifyPlus("5.0.0", "5.0.1", "5.0.1"))
        assertTrue(shouldNotifyPlus("5.0.0", "5.1.0", "5.1.1"))
        assertFalse(shouldNotifyPlus("5.1.0", "5.1.0", "5.1.0"))
        assertFalse(shouldNotifyPlus("5.0.0", "5.0.0", "0.0.0"))
    }

    @Test
    fun `Plus MiniMessage and plain notices match exact wording and buttons while Core keeps defaults`() {
        val plusInfo = updateInfo("5.0.1", null, PLUS_PAGE)
        val plusTemplates = NoticeTemplates(
            PluginUpdateManager.DEFAULT_PLUS_PREFIX,
            null,
            emptyMap(),
            PluginUpdateManager.plusMessageOverrides(),
            PluginUpdateManager.PlusPlainMessages,
            PluginUpdateManager.plusNoticeActions("/adp")
        )
        val rendered = plusTemplates.playerNotice("5.0.0", plusInfo, "en", false)
        val component = MINI.deserialize(rendered)
        assertEquals(
            "[Better Anti-Dupe Plus] You are using Core version 5.0.0, latest version is Plus 5.0.1. [Show] [Ignore]",
            PLAIN.serialize(component)
        )
        val clicks = collectClickEvents(component)
        assertEquals(2, clicks.size)
        assertEquals("[Show]", clicks[0].first)
        assertEquals(ClickEvent.Action.OPEN_URL, clicks[0].second.action())
        assertEquals(PLUS_PAGE, clicks[0].second.value())
        assertEquals("[Ignore]", clicks[1].first)
        assertEquals(ClickEvent.Action.RUN_COMMAND, clicks[1].second.action())
        assertEquals("/adp update plus ignore 5.0.1", clicks[1].second.value())
        assertFalse(rendered.contains("Download & Install"))
        assertFalse(rendered.contains("Download Latest Version"))

        val plain = plusTemplates.plainPlayer("5.0.0", plusInfo, "en", false)
        assertEquals(
            "[Better Anti-Dupe Plus] You are using Core version 5.0.0, latest version is Plus 5.0.1. Show: $PLUS_PAGE",
            plain
        )

        val coreInfo = updateInfo("5.1.0", "https://example.com/core.jar", "https://modrinth.com/plugin/betterantidupe")
        val coreTemplates = NoticeTemplates("<gold>[AntiDupe]</gold>", "/adp", emptyMap(), emptyMap(), null, null)
        val coreRendered = coreTemplates.playerNotice("5.0.0", coreInfo, "en", true)
        assertTrue(coreRendered.contains("[Download Latest Version]"))
        assertTrue(coreRendered.contains("[Download & Install]"))
        assertTrue(coreRendered.contains("/adp update download"))
        assertTrue(coreRendered.contains("[Ignore]"))
        assertTrue(coreRendered.contains("/adp update ignore 5.1.0"))
    }

    @Test
    fun `end to end check ignore status tab complete and state isolation`() {
        val h = Harness()
        try {
            val (admin, adminMsgs) = h.fakePlayer("Admin", setOf("antidupe.admin.update"))
            val (user, userMsgs) = h.fakePlayer("Player", emptySet())

            // Core 5.0.0, Plus 5.0.1 -> Plus notice fires, Core is up to date.
            h.manager.handleCommand(admin, arrayOf("check"))
            assertTrue(adminMsgs.allVisible().any {
                it == "[Better Anti-Dupe Plus] You are using Core version 5.0.0, latest version is Plus 5.0.1. [Show] [Ignore]"
            }, "Expected Plus notice, got: ${adminMsgs.allVisible()}")

            // Separate state.json files created for Core and Plus.
            val coreState = File(h.dir, "pluginpulse/state.json")
            val plusState = File(h.dir, "pluginpulse/plus/pluginpulse/state.json")
            assertTrue(coreState.isFile, "Expected Core state file at $coreState")
            assertTrue(plusState.isFile, "Expected Plus state file at $plusState")

            // Join listener notifies permitted player and skips unpermitted player.
            val joinListener = PluginUpdateManager.PlusJoinNotifyListener(
                h.plusEngine, h.plusNotifier, h.scheduler, h.manager::coreLatestVersion
            )
            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            joinListener.onPlayerJoin(PlayerJoinEvent(admin, Component.empty()))
            joinListener.onPlayerJoin(PlayerJoinEvent(user, Component.empty()))
            assertTrue(adminMsgs.allVisible().any { it.contains("latest version is Plus 5.0.1") })
            assertTrue(userMsgs.allVisible().isEmpty())

            // Tab completion includes plus and suggests 5.0.1 for ignore.
            assertTrue("plus" in h.manager.tabComplete(arrayOf("")))
            assertEquals(listOf("check", "status", "ignore", "unignore"), h.manager.tabComplete(arrayOf("plus", "")))
            assertEquals(listOf("5.0.1"), h.manager.tabComplete(arrayOf("plus", "ignore", "5.")))

            // /adp update plus download is rejected with usage.
            adminMsgs.plain.clear()
            h.manager.handleCommand(admin, arrayOf("plus", "download"))
            assertEquals(listOf(PluginUpdateManager.PLUS_USAGE), adminMsgs.plain.toList())

            // Ignoring Plus 5.0.1 persists without affecting Core 5.0.1.
            h.manager.handleCommand(admin, arrayOf("plus", "ignore", "5.0.1"))
            assertTrue(plusState.readText().contains("5.0.1"))
            assertFalse(coreState.readText().contains("5.0.1"))

            h.coreSource.current = updateInfo("5.0.1", "https://example.com/core-5.0.1.jar", "https://modrinth.com/plugin/betterantidupe")
            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            h.manager.handleCommand(admin, arrayOf("check"))
            assertTrue(adminMsgs.allVisible().any { it.contains("[AntiDupe]") && it.contains("5.0.1") },
                "Core 5.0.1 must not be ignored by Plus ignore: ${adminMsgs.allVisible()}")
            assertFalse(adminMsgs.allVisible().any { it.contains("Better Anti-Dupe Plus") },
                "Plus 5.0.1 should be suppressed while Core latest is 5.0.1: ${adminMsgs.allVisible()}")

            // Core 5.1.0 + Plus 5.1.0 -> Plus suppressed on both check and join listener.
            h.coreSource.current = updateInfo("5.1.0", "https://example.com/core-5.1.0.jar", "https://modrinth.com/plugin/betterantidupe")
            h.plusSource.current = updateInfo("5.1.0", null, PLUS_PAGE)
            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            h.manager.handleCommand(admin, arrayOf("check"))
            assertTrue(adminMsgs.allVisible().any { it.contains("[AntiDupe]") && it.contains("5.1.0") })
            assertFalse(adminMsgs.allVisible().any { it.contains("Better Anti-Dupe Plus") })

            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            joinListener.onPlayerJoin(PlayerJoinEvent(admin, Component.empty()))
            assertTrue(adminMsgs.allVisible().isEmpty())

            // Unlisted Plus (0.0.0) never leaks into status.
            h.plusSource.current = updateInfo(EsmpReleasesSource.UNLISTED_VERSION, null, PLUS_PAGE)
            h.manager.handleCommand(admin, arrayOf("plus", "check"))
            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            h.manager.handleCommand(admin, arrayOf("status"))
            val statusLines = adminMsgs.allVisible()
            assertTrue(statusLines.any { it.contains("Plus status: no newer Plus release beyond Core.") }, "Got: $statusLines")
            assertFalse(statusLines.any { it.contains("0.0.0") }, "Status must not leak 0.0.0: $statusLines")

            // After unignoring and checking a higher Plus 5.1.1, Plus status reports it.
            h.plusSource.current = updateInfo("5.1.1", null, PLUS_PAGE)
            adminMsgs.plain.clear()
            adminMsgs.components.clear()
            h.manager.handleCommand(admin, arrayOf("plus", "check"))
            assertTrue(adminMsgs.allVisible().any {
                it == "[Better Anti-Dupe Plus] You are using Core version 5.0.0, latest version is Plus 5.1.1. [Show] [Ignore]"
            }, "Got: ${adminMsgs.allVisible()}")
            adminMsgs.plain.clear()
            h.manager.handleCommand(admin, arrayOf("plus", "status"))
            assertEquals(
                listOf("Plus status: Better Anti-Dupe Plus 5.1.1 is available (you are using Core 5.0.0)."),
                adminMsgs.plain.toList()
            )
        } finally {
            h.close()
        }
    }
}
