package com.esmpfun.antidupe

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PreventionGuardsTest {

    private data class Pile(val kind: String, val amount: Int)

    private fun remove(expected: List<Pile>, dropped: List<Pile>) =
        RevertedPlacementGuard.copiesToRemove(expected, dropped, { it.amount }, { a, b -> a.kind == b.kind })

    @Test
    fun `random piles of one stack are all removed`() {
        val out = remove(listOf(Pile("diamond", 64)), listOf(Pile("diamond", 21), Pile("diamond", 30), Pile("diamond", 13)))
        assertContentEquals(intArrayOf(21, 30, 13), out)
    }

    @Test
    fun `an unrelated drop in the same block is left alone`() {
        val out = remove(listOf(Pile("diamond", 10)), listOf(Pile("dirt", 5), Pile("diamond", 10)))
        assertContentEquals(intArrayOf(0, 10), out)
    }

    @Test
    fun `never removes more than the container held`() {
        val out = remove(listOf(Pile("diamond", 10)), listOf(Pile("diamond", 8), Pile("diamond", 8)))
        assertContentEquals(intArrayOf(8, 2), out)
    }

    @Test
    fun `one pile can be covered by two container slots`() {
        val out = remove(listOf(Pile("iron", 3), Pile("iron", 4)), listOf(Pile("iron", 7)))
        assertContentEquals(intArrayOf(7), out)
    }

    @Test
    fun `grace covers a round trip and is capped`() {
        assertEquals(1000L, HiddenMenuGuard.graceMs(0))
        assertEquals(1400L, HiddenMenuGuard.graceMs(200))
        assertEquals(3000L, HiddenMenuGuard.graceMs(10_000))
        assertEquals(1000L, HiddenMenuGuard.graceMs(-1))
    }

    @Test
    fun `a click inside the menu ends the grace at once`() {
        assertTrue(HiddenMenuGuard.inGrace(openedAt = 0, now = 100, pingMs = 50, clickedInMenu = false))
        assertFalse(HiddenMenuGuard.inGrace(openedAt = 0, now = 100, pingMs = 50, clickedInMenu = true))
        assertFalse(HiddenMenuGuard.inGrace(openedAt = 0, now = 5_000, pingMs = 9_999, clickedInMenu = false))
    }

    @Test
    fun `high-impact actions close hidden menus even during grace`() {
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("command"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("drop"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("swap"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("edit"))
        assertTrue(HiddenMenuGuard.shouldCloseInGrace("place"))
        assertFalse(HiddenMenuGuard.shouldCloseInGrace("hotbar"))
        assertFalse(HiddenMenuGuard.shouldCloseInGrace("sneak"))
    }

    @Test
    fun `a cancelled destruction with no attributable spill leaves nearby items alone`() {
        val spot = RevertedPlacementGuard.SpotKey("world", 10, 64, -5)
        val pile = Pile("diamond", 4)
        val spawns = mapOf(
            1 to RevertedPlacementGuard.Spawn(spot.copy(x = 11), 42, pile, false),
            2 to RevertedPlacementGuard.Spawn(spot, 41, pile, false),
            3 to RevertedPlacementGuard.Spawn(spot.copy(world = "end"), 42, pile, false)
        )
        val candidates = (1..4).filter { id -> spawns[id]?.matches(spot, 42, pile, false) == true }
        assertTrue(candidates.isEmpty())
    }

    @Test
    fun `only the same unchanged spill is eligible for restoration`() {
        val spot = RevertedPlacementGuard.SpotKey("world", 10, 64, -5)
        val pile = Pile("diamond", 4)
        val spawn = RevertedPlacementGuard.Spawn(spot, 42, pile, false)
        assertTrue(spawn.matches(spot, 42, pile, false))
        assertFalse(spawn.matches(spot, 42, pile.copy(amount = 5), false))
        assertFalse(spawn.matches(spot, 42, pile.copy(kind = "iron"), false))
        assertFalse(spawn.matches(spot.copy(z = -4), 42, pile, false))
        assertTrue(spawn.copy(roots = true).matches(spot.copy(z = -4), 42, pile, true))
    }

    @Test
    fun `a disc or book above its own block belongs to that block`() {
        val spot = RevertedPlacementGuard.SpotKey("world", 10, 64, -5)
        val disc = Pile("disc", 1)
        val spawn = RevertedPlacementGuard.Spawn(spot.copy(y = 65), 42, disc, false)
        assertFalse(spawn.matches(spot, 42, disc, false))
        assertTrue(spawn.matchesInsert(spot, 42, disc))
        assertFalse(spawn.matchesInsert(spot, 43, disc))
        assertFalse(spawn.matchesInsert(spot.copy(x = 11), 42, disc))
        assertFalse(spawn.matchesInsert(spot.copy(y = 66), 42, disc))
        assertTrue(RevertedPlacementGuard.isInsert(org.bukkit.Material.JUKEBOX, org.bukkit.Material.MUSIC_DISC_CAT))
        assertTrue(RevertedPlacementGuard.isInsert(org.bukkit.Material.LECTERN, org.bukkit.Material.WRITTEN_BOOK))
        assertFalse(RevertedPlacementGuard.isInsert(org.bukkit.Material.CHEST, org.bukkit.Material.WRITTEN_BOOK))
    }

    @Test
    fun `hidden menu exemptions apply inside and outside grace`() {
        for (grace in listOf(true, false)) {
            var calls = 0
            assertFalse(HiddenMenuGuard.mayClose("command", grace, { true }, { calls++; true }))
            assertEquals(1, calls)
            assertTrue(HiddenMenuGuard.mayClose("command", grace, { true }, { false }))
            assertFalse(HiddenMenuGuard.mayClose("command", grace, { false }, { error("plugin action") }))
        }
        assertFalse(HiddenMenuGuard.mayClose("hotbar", true, { true }, { error("no close") }))
    }

    @Test
    fun `a different payload never gets removed as a copy of a restored box`() {
        val restored = listOf(Pile("diamond", 4), null)
        assertTrue(RevertedPlacementGuard.compatibleContents(restored, restored))
        assertTrue(RevertedPlacementGuard.compatibleContents(listOf(null, null), restored))
        assertFalse(RevertedPlacementGuard.compatibleContents(restored, listOf(Pile("diamond", 5), null)))
        assertFalse(RevertedPlacementGuard.compatibleContents(restored, listOf(null, Pile("diamond", 4))))
        assertFalse(RevertedPlacementGuard.compatibleContents(listOf(null), restored))
    }

    @Test
    fun `double chest restore uses blockInventory instead of combined inventory`() {
        val blockInv = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.inventory.Inventory::class.java.classLoader,
            arrayOf(org.bukkit.inventory.Inventory::class.java)
        ) { _, _, _ -> null } as org.bukkit.inventory.Inventory
        val combinedInv = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.inventory.Inventory::class.java.classLoader,
            arrayOf(org.bukkit.inventory.Inventory::class.java)
        ) { _, _, _ -> null } as org.bukkit.inventory.Inventory
        val chest = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.block.Chest::class.java.classLoader,
            arrayOf(org.bukkit.block.Chest::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "getBlockInventory" -> blockInv
                "getInventory" -> combinedInv
                else -> null
            }
        } as org.bukkit.block.Chest
        assertTrue(RevertedPlacementGuard.blockInventoryOf(chest) === blockInv)

        val nonChest = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.inventory.BlockInventoryHolder::class.java.classLoader,
            arrayOf(org.bukkit.inventory.BlockInventoryHolder::class.java)
        ) { _, method, _ ->
            if (method.name == "getInventory") combinedInv else null
        } as org.bukkit.inventory.BlockInventoryHolder
        assertTrue(RevertedPlacementGuard.blockInventoryOf(nonChest) === combinedInv)
    }

    @Test
    fun `menu transition click on old menu preserves new menu grace window`() {
        val guard = HiddenMenuGuard(java.util.logging.Logger.getLogger("test"), {})
        val player = java.util.UUID.randomUUID()
        val menuA = Any()
        val menuB = Any()

        guard.recordOpen(player, menuA, now = 1_000L)
        assertTrue(guard.isSessionInGrace(player, now = 1_100L, pingMs = 50))

        // Transition: menu B opens, then outgoing menu A's click event finishes.
        guard.recordOpen(player, menuB, now = 1_200L)
        guard.recordClick(player, menuA)
        assertFalse(guard.hasClicked(player))
        assertTrue(guard.isSessionInGrace(player, now = 1_300L, pingMs = 50))

        // Stale close of menu A must not drop menu B's session.
        guard.recordClose(player, menuA)
        assertTrue(guard.isSessionInGrace(player, now = 1_300L, pingMs = 50))

        // Real click on menu B ends grace immediately.
        guard.recordClick(player, menuB)
        assertTrue(guard.hasClicked(player))
        assertFalse(guard.isSessionInGrace(player, now = 1_300L, pingMs = 50))
    }

    @Test
    fun `KeyedThrottle remove allows immediate reuse`() {
        var now = 1_000L
        val throttle = KeyedThrottle(windowMs = 10_000L, clock = { now })
        assertTrue(throttle.allow("alice"))
        assertFalse(throttle.allow("alice"))
        throttle.remove("alice")
        assertTrue(throttle.allow("alice"))
        now += 10_000L
        assertTrue(throttle.allow("alice"))
    }

    @Test
    fun `NmsStackMatcher distinguishes client packets, reverted drops, and missing symbols`() {
        val packetFrame = NmsStackMatcher.FrameInfo(
            className = "net.minecraft.server.network.ServerGamePacketListenerImpl",
            simpleName = "ServerGamePacketListenerImpl",
            methodName = "handleUseItem",
            returnType = Void.TYPE,
            parameterTypes = emptyList()
        )
        val craftChat = NmsStackMatcher.FrameInfo(
            className = "org.bukkit.craftbukkit.entity.CraftPlayer",
            simpleName = "CraftPlayer",
            methodName = "chat",
            returnType = Void.TYPE,
            parameterTypes = listOf(String::class.java)
        )
        assertTrue(NmsStackMatcher.matchesClientPacketFrames(sequenceOf(packetFrame)))
        assertFalse(NmsStackMatcher.matchesClientPacketFrames(sequenceOf(craftChat, packetFrame)))

        val hoeFrame = NmsStackMatcher.FrameInfo(
            className = "net.minecraft.world.item.HoeItem",
            simpleName = "HoeItem",
            methodName = "useOn",
            returnType = Void.TYPE,
            parameterTypes = emptyList()
        )
        val containersFrame = NmsStackMatcher.FrameInfo(
            className = "net.minecraft.world.Containers",
            simpleName = "Containers",
            methodName = "dropContents",
            returnType = Void.TYPE,
            parameterTypes = emptyList()
        )
        val eyeFrame = NmsStackMatcher.FrameInfo(
            className = "net.minecraft.world.item.EnderEyeItem",
            simpleName = "EnderEyeItem",
            methodName = "useOn",
            returnType = Void.TYPE,
            parameterTypes = emptyList()
        )
        val craftDrop = NmsStackMatcher.FrameInfo(
            className = "org.bukkit.craftbukkit.CraftWorld",
            simpleName = "CraftWorld",
            methodName = "dropItem",
            returnType = Void.TYPE,
            parameterTypes = emptyList()
        )
        assertEquals(NmsStackMatcher.RevertedDropSource.HOE, NmsStackMatcher.matchRevertedDropFrames(sequenceOf(hoeFrame)))
        assertEquals(NmsStackMatcher.RevertedDropSource.BLOCK, NmsStackMatcher.matchRevertedDropFrames(sequenceOf(eyeFrame)))
        assertEquals(NmsStackMatcher.RevertedDropSource.CONTENTS, NmsStackMatcher.matchRevertedDropFrames(sequenceOf(containersFrame, eyeFrame)))
        assertEquals(null, NmsStackMatcher.matchRevertedDropFrames(sequenceOf(craftDrop, eyeFrame)))

        val missing = NmsStackMatcher.probeRuntimeSymbols { it == "net.minecraft.server.MinecraftServer" }
        assertFalse(missing.healthy)
        assertEquals(2, missing.missingDescriptions.size)

        // Class names per Minecraft version, taken from the server jars.
        val item = "net.minecraft.world.item"
        val end = "net.minecraft.world.level.dimension.end"
        val listener = "net.minecraft.server.network.ServerGamePacketListenerImpl"
        val transformer = "net.minecraft.core.component.BlockTransformer"
        val perVersion = mapOf(
            "1.21.11" to setOf("$item.HoeItem", "$end.EndDragonFight"),
            "26.1 and 26.2" to setOf("$item.HoeItem", "$end.EnderDragonFight"),
            "26.3 and 26.4" to setOf(transformer, "$end.EnderDragonFight")
        )
        for ((version, names) in perVersion) {
            val present = names + listOf("net.minecraft.server.MinecraftServer", listener, "$item.EnderEyeItem")
            assertTrue(NmsStackMatcher.probeRuntimeSymbols { it in present }.healthy, version)
        }
        fun source(className: String) = NmsStackMatcher.matchRevertedDropFrames(
            sequenceOf(hoeFrame.copy(className = className, simpleName = className.substringAfterLast('.')))
        )
        assertEquals(NmsStackMatcher.RevertedDropSource.HOE, source(transformer))
        assertEquals(NmsStackMatcher.RevertedDropSource.BLOCK, source("$end.EnderDragonFight"))
        assertEquals(NmsStackMatcher.RevertedDropSource.BLOCK, source("$end.DragonRespawnStage\$3"))

        val outsideServer = NmsStackMatcher.probeRuntimeSymbols { false }
        assertTrue(outsideServer.healthy)
    }

    @Test
    fun `PreventionGuardManager live reloads changed guards while keeping unchanged ones`() {
        val registered = mutableListOf<org.bukkit.event.Listener>()
        val unregistered = mutableListOf<org.bukkit.event.Listener>()
        val tempRoot = java.nio.file.Files.createTempDirectory("adp-guards-test").toFile()
        try {
            val plugin = java.lang.reflect.Proxy.newProxyInstance(
                org.bukkit.plugin.Plugin::class.java.classLoader,
                arrayOf(org.bukkit.plugin.Plugin::class.java)
            ) { _, _, _ -> null } as org.bukkit.plugin.Plugin
            val scheduler = com.esmpfun.antidupe.platform.PlatformScheduler(
                plugin,
                object : com.esmpfun.antidupe.platform.PlatformScheduler.Backend {
                    override val isFolia = false
                    override val platformName = "Paper"
                    override fun ownsMainThread() = true
                    override fun ownsEntity(entity: org.bukkit.entity.Entity) = true
                    override fun ownsLocation(location: org.bukkit.Location) = true
                    override fun scheduleMain(plugin: org.bukkit.plugin.Plugin, task: Runnable) = task.run()
                    override fun scheduleEntity(plugin: org.bukkit.plugin.Plugin, entity: org.bukkit.entity.Entity, task: Runnable, onRetired: Runnable?) = true
                    override fun scheduleEntityLater(plugin: org.bukkit.plugin.Plugin, entity: org.bukkit.entity.Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?) = true
                    override fun scheduleLocation(plugin: org.bukkit.plugin.Plugin, location: org.bukkit.Location, task: Runnable) = task.run()
                    override fun scheduleLocationLater(plugin: org.bukkit.plugin.Plugin, location: org.bukkit.Location, delayTicks: Long, task: Runnable) = task.run()
                    override fun scheduleAsync(plugin: org.bukkit.plugin.Plugin, task: Runnable) = task.run()
                },
                java.util.logging.Logger.getLogger("test")
            )
            val manager = PreventionGuardManager(
                plugin = plugin,
                scheduler = scheduler,
                logger = java.util.logging.Logger.getLogger("test"),
                alert = {},
                serverRoot = tempRoot,
                platform = ServerConfigAuditor.ServerPlatform.PAPER,
                onlineMode = true,
                registerListener = { registered += it },
                unregisterListener = { unregistered += it },
                registerPaperHooks = {},
                onlinePlayers = { emptyList() }
            )

            val initial = org.bukkit.configuration.file.YamlConfiguration()
            manager.apply(initial)
            assertEquals(4, registered.size)
            assertEquals(10, manager.activeGuardLabels.size)
            val initialHidden = registered.first { it is HiddenMenuGuard }

            // Flipping only disconnect should leave HiddenMenuGuard untouched and unregister DisconnectGuard.
            val toggled = org.bukkit.configuration.file.YamlConfiguration().apply {
                set("prevent-disconnect-dupers", false)
            }
            manager.apply(toggled, logAlways = false)
            assertEquals(1, unregistered.size)
            assertTrue(unregistered.single() is DisconnectGuard)
            assertFalse(unregistered.any { it === initialHidden })
            assertEquals(9, manager.activeGuardLabels.size)
            assertFalse("disconnect" in manager.activeGuardLabels)

            manager.shutdown()
            assertEquals(4, unregistered.size)
            assertTrue(manager.activeGuardLabels.isEmpty())

            // A failure halfway through must not leave a listener that nobody can unregister.
            registered.clear()
            unregistered.clear()
            val failing = PreventionGuardManager(
                plugin = plugin,
                scheduler = scheduler,
                logger = java.util.logging.Logger.getLogger("test"),
                alert = {},
                serverRoot = tempRoot,
                platform = ServerConfigAuditor.ServerPlatform.PAPER,
                onlineMode = true,
                registerListener = { registered += it },
                unregisterListener = { unregistered += it },
                registerPaperHooks = {},
                onlinePlayers = { error("wrong region") }
            )
            assertTrue(runCatching { failing.apply(initial) }.isFailure)
            failing.shutdown()
            assertEquals<List<Any>>(registered, unregistered)
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `HiddenMenuGuard config clamps bounds and updates live without dropping sessions`() {
        val clampedLow = HiddenMenuGuard.Config(baseGraceMs = 10L, maxGraceMs = 50L, notifyPlayer = true).clamped()
        assertEquals(HiddenMenuGuard.MIN_BASE_GRACE_MS, clampedLow.baseGraceMs)
        assertEquals(HiddenMenuGuard.MIN_BASE_GRACE_MS, clampedLow.maxGraceMs)
        assertTrue(clampedLow.notifyPlayer)

        val clampedHigh = HiddenMenuGuard.Config(baseGraceMs = 99_999L, maxGraceMs = 99_999L).clamped()
        assertEquals(HiddenMenuGuard.MAX_CONFIG_BASE_GRACE_MS, clampedHigh.baseGraceMs)
        assertEquals(HiddenMenuGuard.MAX_CONFIG_GRACE_MS, clampedHigh.maxGraceMs)

        val guard = HiddenMenuGuard(java.util.logging.Logger.getLogger("test"), {})
        val player = java.util.UUID.randomUUID()
        guard.recordOpen(player, Any(), now = 1_000L)
        guard.config = HiddenMenuGuard.Config(baseGraceMs = 500L, maxGraceMs = 700L, notifyPlayer = true)
        assertTrue(guard.isSessionInGrace(player, now = 1_400L, pingMs = 50))
        assertFalse(guard.isSessionInGrace(player, now = 1_800L, pingMs = 500))
    }
}
