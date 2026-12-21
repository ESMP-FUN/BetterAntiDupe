package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.enforce.EnforcementService
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.LedgerAction
import com.esmpfun.antidupe.ledger.LedgerMetadata
import com.esmpfun.antidupe.ledger.MemoryLedgerStorage
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.OfflinePlayer
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.command.Command
import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Logger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AdpCommandTest {

    private companion object {
        inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, m, args ->
                when (m.name) {
                    "equals" -> self === args?.firstOrNull()
                    "hashCode" -> System.identityHashCode(self)
                    "toString" -> "${T::class.java.simpleName}Proxy"
                    else -> call(m.name, args ?: emptyArray())
                }
            } as T
    }

    private class ImmediateBackend(var retired: Boolean = false) : PlatformScheduler.Backend {
        override val isFolia: Boolean = false
        override val platformName: String = "Paper"
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = true
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) = task.run()
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            if (retired) {
                onRetired?.run()
                return false
            }
            task.run()
            return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            if (retired) {
                onRetired?.run()
                return false
            }
            task.run()
            return true
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) = task.run()
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) = task.run()
        override fun scheduleAsync(plugin: Plugin, task: Runnable) = task.run()
    }

    private class Harness(
        val online: MutableList<Player> = mutableListOf(),
        val worlds: MutableMap<String, World> = mutableMapOf(),
        val offlineLookup: (Any?) -> OfflinePlayer? = { null },
        val tmarLimits: Map<Material, Int> = emptyMap(),
        val alertThresholds: Map<Material, Int> = mapOf(Material.DIAMOND_BLOCK to 5),
        val defaultThreshold: Int = 5,
        val backend: ImmediateBackend = ImmediateBackend()
    ) {
        val dir: File = createTempDirectory("adp-cmd-test").toFile()
        val logger: Logger = Logger.getLogger("AdpCommandTest")
        val scope: CoroutineScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val storage: MemoryLedgerStorage = MemoryLedgerStorage(logger)
        val serverField = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
        val prevServer: Any? = serverField.get(null)
        val server: Server = proxy { m, args ->
            when (m) {
                "getOnlinePlayers" -> online
                "getPlayer" -> {
                    val arg = args[0]
                    if (arg is UUID) online.firstOrNull { it.uniqueId == arg }
                    else online.firstOrNull { it.name.equals(arg as String, ignoreCase = true) }
                }
                "getPlayerExact" -> online.firstOrNull { it.name.equals(args[0] as String, ignoreCase = true) }
                "getOfflinePlayer" -> offlineLookup(args[0])
                "getOfflinePlayerIfCached" -> offlineLookup(args[0])
                "getWorld" -> worlds[args[0] as String]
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
            val desc = org.bukkit.plugin.PluginDescriptionFile("BetterAntiDupe", "4.11.0", "com.esmpfun.antidupe.BetterAntiDupe")
            setField("description", desc)
            try { setField("pluginMeta", desc) } catch (_: NoSuchFieldException) {}
        }
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val coc: ChainOfCustody = runBlocking {
            ChainOfCustody.initialize(
                plugin = plugin,
                scope = scope,
                scheduler = scheduler,
                ledgerStorage = storage,
                trackedMaterials = setOf(Material.DIAMOND_BLOCK, Material.ELYTRA),
                tmarLimits = tmarLimits,
                witnessRadius = 48.0,
                verifiedThreshold = 3,
                suspiciousSoloRatio = 0.8,
                reconciliationCooldownMs = 0L,
                alertThresholds = alertThresholds,
                defaultAlertThreshold = defaultThreshold,
                sensitivity = 50,
                logger = logger,
                startImmediately = false
            )
        }
        val enforcement = EnforcementService(
            settings = EnforcementService.Settings(shadowMode = true, autoDelete = false),
            ownershipManager = coc.ownershipManager,
            scheduler = scheduler,
            scope = scope,
            logger = logger
        ).also { it.setChainOfCustody(coc) }
        val command = AdpCommand(plugin, scope, scheduler).also {
            it.setChainOfCustody(coc)
            it.setEnforcement(enforcement)
        }
        val dummyCmd: Command = object : Command("antidupe") {
            override fun execute(sender: CommandSender, commandLabel: String, args: Array<out String>): Boolean = true
        }

        init {
            serverField.set(null, server)
            val messagesFile = File("../src/main/resources/messages.yml")
            val defaults = YamlConfiguration.loadConfiguration(messagesFile)
            Messages.loadForTest(YamlConfiguration(), defaults, emptyMap(), language = "en")
        }

        fun close() {
            serverField.set(null, prevServer)
            scope.cancel()
            coc.shutdown()
            dir.deleteRecursively()
        }
    }

    private class StubPlugin : JavaPlugin() {
        lateinit var testConfig: YamlConfiguration
        override fun getConfig(): org.bukkit.configuration.file.FileConfiguration = testConfig
    }

    private fun fakeSender(
        name: String = "Console",
        perms: Set<String> = setOf("antidupe.admin", "antidupe.ledger.view", "antidupe.ledger.manage", "antidupe.ledger.tp")
    ): Pair<CommandSender, CopyOnWriteArrayList<String>> {
        val sent = CopyOnWriteArrayList<String>()
        val sender = proxy<CommandSender> { m, args ->
            when (m) {
                "getName" -> name
                "hasPermission" -> (args[0] as String) in perms
                "sendMessage" -> {
                    when (val a = args.firstOrNull()) {
                        is String -> sent.add(a)
                        is Array<*> -> sent.add(a.joinToString(""))
                    }
                    null
                }
                else -> null
            }
        }
        return sender to sent
    }

    private fun fakePlayer(
        id: UUID,
        name: String,
        perms: Set<String> = setOf("antidupe.admin", "antidupe.ledger.view", "antidupe.ledger.manage", "antidupe.ledger.tp"),
        onTeleportAsync: ((Location) -> CompletableFuture<Boolean>)? = null,
        onTeleportSync: ((Location) -> Boolean)? = null
    ): Pair<Player, CopyOnWriteArrayList<String>> {
        val sent = CopyOnWriteArrayList<String>()
        val emptyInv = proxy<PlayerInventory> { m, _ ->
            when (m) {
                "getContents" -> emptyArray<ItemStack?>()
                "getSize" -> 36
                "getItem" -> null
                "iterator" -> emptyList<ItemStack?>().iterator()
                else -> null
            }
        }
        val emptyTop = proxy<Inventory> { m, _ ->
            when (m) {
                "getContents" -> emptyArray<ItemStack?>()
                "getSize" -> 0
                "getItem" -> null
                "iterator" -> emptyList<ItemStack?>().iterator()
                else -> null
            }
        }
        val view = proxy<InventoryView> { m, _ ->
            when (m) {
                "getTopInventory" -> emptyTop
                "getBottomInventory" -> emptyInv
                "getCursor" -> null
                else -> null
            }
        }
        val emptyCursor = object : ItemStack() {
            override fun getType(): Material = Material.AIR
            override fun getAmount(): Int = 0
            override fun hasItemMeta(): Boolean = false
        }
        val loc = Location(null, 0.0, 64.0, 0.0, 0f, 0f)
        val player = proxy<Player> { m, args ->
            when (m) {
                "getUniqueId" -> id
                "getName" -> name
                "isOnline" -> true
                "isValid" -> true
                "getGameMode" -> GameMode.SURVIVAL
                "getLocation" -> loc
                "getLocale" -> "en_US"
                "getInventory" -> emptyInv
                "getOpenInventory" -> view
                "getItemOnCursor" -> emptyCursor
                "hasPermission" -> (args[0] as String) in perms
                "sendMessage" -> { (args.firstOrNull() as? String)?.let(sent::add); null }
                "teleportAsync" -> onTeleportAsync?.invoke(args[0] as Location) ?: CompletableFuture.completedFuture(true)
                "teleport" -> onTeleportSync?.invoke(args[0] as Location) ?: true
                else -> null
            }
        }
        return player to sent
    }

    private fun awaitMessage(sent: CopyOnWriteArrayList<String>, predicate: (String) -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000L
        while (System.currentTimeMillis() < deadline) {
            if (sent.any(predicate)) return
            Thread.sleep(15)
        }
        assertTrue(sent.any(predicate), "Timed out waiting for matching message. Got: $sent")
    }

    @Test
    fun `accept rejects invalid, negative, overflowing, and untracked items and accepts valid amounts`() = runBlocking {
        val aliceId = UUID.randomUUID()
        val (alice, _) = fakePlayer(aliceId, "Alice")
        val h = Harness(online = mutableListOf(alice))
        try {
            val (sender, sent) = fakeSender()
            h.coc.confirmSuspect(aliceId)

            for (badAmount in listOf("-5", "0", "stack", "9999999999", "100001")) {
                sent.clear()
                h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "accept", "Alice", "diamond_block", badAmount))
                awaitMessage(sent) { it.contains("not a valid amount") }
                assertEquals(0, h.coc.getBalance(aliceId, Material.DIAMOND_BLOCK))
            }

            sent.clear()
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "accept", "Alice", "dirt", "5"))
            awaitMessage(sent) { it.contains("not in tracked_materials") }
            assertEquals(0, h.coc.getBalance(aliceId, Material.DIRT))
            assertTrue(h.coc.suspicionOf(aliceId) > 0.0)

            // Valid call with omitted amount defaults to 1.
            sent.clear()
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "accept", "Alice", "diamond_block"))
            awaitMessage(sent) { it.contains("Recorded") && it.contains("1 diamond_block") && it.contains("Alice") }
            assertEquals(1, h.coc.getBalance(aliceId, Material.DIAMOND_BLOCK))
            assertEquals(0.0, h.coc.suspicionOf(aliceId))
        } finally {
            h.close()
        }
    }

    @Test
    fun `resolvePlayer supports UUID, canonical casing, suspect cache, and Redis-only offline records`() = runBlocking {
        val onlineId = UUID.randomUUID()
        val (online, _) = fakePlayer(onlineId, "CasePlayer")
        val redisOnlyId = UUID.randomUUID()
        val checkedOffMain = AtomicBoolean(false)

        lateinit var h: Harness
        val offlineRedis = proxy<OfflinePlayer> { m, _ ->
            when (m) {
                "getUniqueId" -> redisOnlyId
                "getName" -> "RemotePlayer"
                "isOnline" -> false
                "hasPlayedBefore" -> {
                    checkedOffMain.set(true)
                    false
                }
                else -> null
            }
        }
        h = Harness(online = mutableListOf(online), offlineLookup = { offlineRedis })
        try {
            h.storage.appendBuilt(onlineId, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
            h.storage.appendBuilt(redisOnlyId, LedgerAction.PICKUP, Material.ELYTRA, 2, LedgerMetadata())

            val (sender, sent) = fakeSender()
            // Exact online name with different casing prints canonical name.
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "balance", "caseplayer"))
            awaitMessage(sent) { it.contains("Balances for CasePlayer") }

            // Raw UUID lookup finds online player.
            sent.clear()
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "balance", onlineId.toString()))
            awaitMessage(sent) { it.contains("Balances for CasePlayer") }

            // Offline player with no local playerdata is resolved because Redis/ledger has data.
            sent.clear()
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "balance", "remoteplayer"))
            awaitMessage(sent) { it.contains("Balances for RemotePlayer") }
            assertTrue(checkedOffMain.get())
        } finally {
            h.close()
        }
    }

    @Test
    fun `reconcile reports TMAR-only breaches separately and verify supports single player and tab completion`() = runBlocking {
        val aliceId = UUID.randomUUID()
        val (alice, _) = fakePlayer(aliceId, "Alice")
        val h = Harness(
            online = mutableListOf(alice),
            tmarLimits = mapOf(Material.DIAMOND_BLOCK to 1),
            alertThresholds = mapOf(Material.DIAMOND_BLOCK to 5)
        )
        try {
            h.storage.appendBuilt(aliceId, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
            val (sender, sent) = fakeSender()

            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "reconcile", "Alice"))
            awaitMessage(sent) { it.contains("Earn-rate limit exceeded") }

            val completions = h.command.onTabComplete(sender, h.dummyCmd, "adp", arrayOf("ledger", "verify", "A"))
            assertEquals(listOf("Alice"), completions)

            sent.clear()
            h.command.onCommand(sender, h.dummyCmd, "adp", arrayOf("ledger", "verify", "Alice"))
            awaitMessage(sent) { it.contains("Verifying chain integrity for") && it.contains("Alice") }
            // The preceding reconcile also appended a BASELINE_HEAL entry (0 held vs 3 ledger -> heal),
            // so Alice's chain has 2 verified entries.
            awaitMessage(sent) { it.contains("Chain integrity verified: 2 entries OK") }
        } finally {
            h.close()
        }
    }

    @Test
    fun `tp parses spaced worlds, rejects invalid coords, awaits async result, and avoids unsafe fallback`() {
        val eventWorld = proxy<World> { m, _ ->
            when (m) {
                "getName" -> "Event World"
                "getMinHeight" -> -64
                "getMaxHeight" -> 320
                else -> null
            }
        }
        val h = Harness(worlds = mutableMapOf("Event World" to eventWorld))
        try {
            val syncCalls = AtomicInteger(0)
            var nextFuture = CompletableFuture.completedFuture(true)
            var throwError: Throwable? = null
            val (player, sent) = fakePlayer(
                UUID.randomUUID(),
                "Admin",
                onTeleportAsync = {
                    throwError?.let { throw it }
                    nextFuture
                },
                onTeleportSync = { syncCalls.incrementAndGet(); true }
            )

            // Non-finite and out-of-bounds rejected.
            for (bad in arrayOf(arrayOf("NaN", "64", "0"), arrayOf("Infinity", "64", "0"), arrayOf("40000000", "64", "0"), arrayOf("0", "999", "0"))) {
                sent.clear()
                h.command.onCommand(player, h.dummyCmd, "adp", arrayOf("ledger", "tp", "Event", "World", bad[0], bad[1], bad[2]))
                assertTrue(sent.any { it.contains("valid numbers inside the world bounds") }, "Expected bounds rejection for ${bad.toList()}, got $sent")
            }

            // Future failure reports failed, not success.
            sent.clear()
            nextFuture = CompletableFuture.completedFuture(false)
            h.command.onCommand(player, h.dummyCmd, "adp", arrayOf("ledger", "tp", "Event", "World", "10", "64", "20"))
            assertTrue(sent.any { it.contains("Could not teleport") })
            assertFalse(sent.any { it.contains("Teleported to") })

            // Non-NoSuchMethodError exception does not fall back to player.teleport().
            sent.clear()
            throwError = IllegalStateException("region error")
            h.command.onCommand(player, h.dummyCmd, "adp", arrayOf("ledger", "tp", "Event", "World", "10", "64", "20"))
            assertEquals(0, syncCalls.get())
            assertTrue(sent.any { it.contains("Could not teleport") })

            // NoSuchMethodError falls back to synchronous teleport.
            sent.clear()
            throwError = NoSuchMethodError("teleportAsync")
            h.command.onCommand(player, h.dummyCmd, "adp", arrayOf("ledger", "tp", "Event", "World", "10", "64", "20"))
            assertEquals(1, syncCalls.get())
            assertTrue(sent.any { it.contains("Teleported to Event World 10, 64, 20") })
        } finally {
            h.close()
        }
    }

    @Test
    fun `fixstacks, remove typos, and unset callbacks report clear messages`() {
        val h = Harness()
        try {
            val (console, sent) = fakeSender()

            // Missing player from console shows usage; offline named player shows must-be-online.
            h.command.onCommand(console, h.dummyCmd, "adp", arrayOf("fixstacks"))
            assertTrue(sent.any { it.contains("Usage:") })

            sent.clear()
            h.command.onCommand(console, h.dummyCmd, "adp", arrayOf("fixstacks", "Ghost"))
            assertTrue(sent.any { it.contains("Ghost is not online") })

            // Invalid third arg on remove shows usage instead of running preview.
            sent.clear()
            h.command.onCommand(console, h.dummyCmd, "adp", arrayOf("ledger", "remove", "Alice", "comfirm"))
            assertTrue(sent.any { it.contains("Usage:") && it.contains("[confirm]") })

            // Unset reload/test callbacks reply with not-initialized.
            sent.clear()
            h.command.onCommand(console, h.dummyCmd, "adp", arrayOf("reload"))
            assertTrue(sent.any { it.contains("not initialized") })

            sent.clear()
            h.command.onCommand(console, h.dummyCmd, "adp", arrayOf("test", "alert"))
            assertTrue(sent.any { it.contains("not initialized") })
        } finally {
            h.close()
        }
    }
}
