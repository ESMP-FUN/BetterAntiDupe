package com.esmpfun.antidupe

import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.platform.PlatformScheduler
import org.bukkit.Chunk
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.Chest
import org.bukkit.block.DoubleChest
import org.bukkit.block.data.type.Tripwire
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.FallingBlock
import org.bukkit.entity.HumanEntity
import org.bukkit.entity.Item
import org.bukkit.entity.Player
import org.bukkit.entity.Projectile
import org.bukkit.inventory.Merchant
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockBreakEvent
import org.bukkit.event.block.BlockFromToEvent
import org.bukkit.event.block.BlockPistonExtendEvent
import org.bukkit.event.block.SignChangeEvent
import org.bukkit.event.enchantment.EnchantItemEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityPortalEvent
import org.bukkit.event.entity.EntityRemoveEvent
import org.bukkit.event.entity.EntityShootBowEvent
import org.bukkit.event.entity.EntityTeleportEvent
import org.bukkit.event.entity.EntityTransformEvent
import org.bukkit.event.entity.ProjectileLaunchEvent
import org.bukkit.event.hanging.HangingBreakByEntityEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerChangedWorldEvent
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.event.player.PlayerDropItemEvent
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerJoinEvent
import org.bukkit.event.player.PlayerMoveEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.player.PlayerTeleportEvent
import org.bukkit.event.world.ChunkUnloadEvent
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.EntityEquipment
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.plugin.Plugin
import org.bukkit.util.BoundingBox
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GuardListenersTest {

    private class CapturingLogger : Logger("guard-test", null) {
        val messages = mutableListOf<String>()
        init {
            useParentHandlers = false
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { messages.add(record.message) }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    private class TestStack(private var mat: Material, private var count: Int = 1) : ItemStack() {
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun clone(): TestStack = TestStack(mat, count)
        override fun equals(other: Any?): Boolean = other is TestStack && other.mat == mat && other.count == count
        override fun hashCode(): Int = 31 * mat.hashCode() + count
    }

    private class FakeBackend(
        override val isFolia: Boolean = false,
        override val platformName: String = if (isFolia) "Folia" else "Paper",
        var ownsEntityFlag: Boolean = true
    ) : PlatformScheduler.Backend {
        var entitySchedules = 0
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = ownsEntityFlag
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) { task.run() }
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            entitySchedules++
            return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean = true
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) { task.run() }
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {}
        override fun scheduleAsync(plugin: Plugin, task: Runnable) { task.run() }
    }

    private inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { self, m, args ->
            when (m.name) {
                "equals" -> self === args?.firstOrNull()
                "hashCode" -> System.identityHashCode(self)
                "toString" -> "${T::class.java.simpleName}Proxy"
                else -> call(m.name, args ?: emptyArray())
            }
        } as T

    private fun fakeWorld(
        name: String = "world",
        uid: UUID = UUID.randomUUID(),
        nearby: List<Entity> = emptyList()
    ): World = proxy { method, _ ->
        when (method) {
            "getName" -> name
            "getUID" -> uid
            "getNearbyEntities" -> nearby
            else -> null
        }
    }

    private fun fakePlugin(): Plugin = proxy { method, _ ->
        when (method) {
            "isEnabled" -> true
            "getLogger" -> Logger.getAnonymousLogger()
            else -> null
        }
    }

    private fun fakePlayer(
        id: UUID = UUID.randomUUID(),
        name: String = "Alice",
        online: () -> Boolean = { true },
        topType: InventoryType = InventoryType.CHEST,
        topHolder: InventoryHolder? = null,
        topLocation: Location? = null,
        world: World = fakeWorld(),
        insideVehicle: Boolean = false,
        ping: Int = 50,
        onClose: () -> Unit = {}
    ): Player {
        val topInv = proxy<Inventory> { method, _ ->
            when (method) {
                "getType" -> topType
                "getHolder" -> topHolder
                "getLocation" -> topLocation
                "getViewers" -> emptyList<HumanEntity>()
                else -> null
            }
        }
        val view = proxy<InventoryView> { method, _ ->
            when (method) {
                "getTopInventory" -> topInv
                "getType" -> topType
                else -> null
            }
        }
        val inv = proxy<PlayerInventory> { method, _ ->
            when (method) {
                "getItemInMainHand" -> TestStack(Material.DIAMOND_BLOCK)
                else -> null
            }
        }
        val server = proxy<org.bukkit.Server> { method, _ ->
            if (method == "getOnlinePlayers") emptyList<Player>() else null
        }
        return proxy { method, _ ->
            when (method) {
                "getUniqueId" -> id
                "getName" -> name
                "getServer" -> server
                "isOnline" -> online()
                "isValid" -> online()
                "getWorld" -> world
                "getLocation" -> Location(world, 0.0, 64.0, 0.0)
                "getOpenInventory" -> view
                "getInventory" -> inv
                "isInsideVehicle" -> insideVehicle
                "getPing" -> ping
                "getActiveItem" -> throw NoSuchMethodError("spigot")
                "closeInventory" -> { onClose(); null }
                else -> null
            }
        }
    }

    private fun fakeBlock(
        type: Material,
        world: World,
        x: Int = 0,
        y: Int = 64,
        z: Int = 0,
        blockData: Any? = null,
        state: BlockState? = null,
        neighbors: Map<BlockFace, Block> = emptyMap()
    ): Block = proxy { method, args ->
        when (method) {
            "getType" -> type
            "getWorld" -> world
            "getX" -> x
            "getY" -> y
            "getZ" -> z
            "getLocation" -> Location(world, x.toDouble(), y.toDouble(), z.toDouble())
            "getBlockData" -> blockData
            "getState" -> state
            "getRelative" -> neighbors[args[0] as BlockFace] ?: fakeBlock(Material.AIR, world)
            else -> null
        }
    }

    private fun fakeTripwire(disarmed: Boolean, attached: Boolean): Tripwire = proxy { method, _ ->
        when (method) {
            "isDisarmed" -> disarmed
            "isAttached" -> attached
            else -> null
        }
    }

    @Test
    fun `KeyedThrottle keeps keys independent and resets after window`() {
        var now = 1_000L
        val throttle = KeyedThrottle(windowMs = 10_000L, maxEntries = 2) { now }
        assertTrue(throttle.allow("a"))
        assertFalse(throttle.allow("a"))
        assertTrue(throttle.allow("b"))
        now += 10_000L
        assertTrue(throttle.allow("a"))
    }

    @Test
    fun `humanizeEnumName formats enum constants plainly`() {
        assertEquals("Shulker Box", humanizeEnumName("SHULKER_BOX"))
        assertEquals("Workbench", humanizeEnumName("WORKBENCH"))
    }

    @Test
    fun `HiddenMenuGuard frame matcher covers deferred book edits and rejects plugin calls`() {
        assertTrue(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("net.minecraft.server.network.ServerGamePacketListenerImpl", "ServerGamePacketListenerImpl", "updateBookContents", Void.TYPE, listOf(List::class.java, Int::class.javaPrimitiveType!!))
        )))
        assertTrue(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("net.minecraft.server.network.ServerGamePacketListenerImpl", "ServerGamePacketListenerImpl", "signBook", Void.TYPE, listOf(String::class.java))
        )))
        assertTrue(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("net.minecraft.server.network.PlayerConnection", "PlayerConnection", "a", Void.TYPE, listOf(List::class.java, Int::class.javaPrimitiveType!!))
        )))
        assertTrue(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("net.minecraft.server.network.PlayerConnection", "PlayerConnection", "b", Void.TYPE, listOf(String::class.java))
        )))
        // CraftPlayer.chat always rejects even if a packet listener sits deeper on the stack.
        assertFalse(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("org.bukkit.craftbukkit.entity.CraftPlayer", "CraftPlayer", "chat", Void.TYPE, listOf(String::class.java)),
            HiddenMenuGuard.Companion.FrameInfo("net.minecraft.server.network.ServerGamePacketListenerImpl", "ServerGamePacketListenerImpl", "handleChatCommand", Void.TYPE, listOf(String::class.java))
        )))
        assertFalse(HiddenMenuGuard.matchesClientPacketFrames(sequenceOf(
            HiddenMenuGuard.Companion.FrameInfo("com.example.Plugin", "Plugin", "doThing", Void.TYPE, emptyList())
        )))
    }

    @Test
    fun `HiddenMenuGuard closes menu on significant post-grace rotation only`() {
        var closed = 0
        val world = fakeWorld()
        val player = fakePlayer(world = world, onClose = { closed++ })
        val guard = HiddenMenuGuard(CapturingLogger(), {})
        guard.recordOpen(player.uniqueId, player.openInventory.topInventory, now = System.currentTimeMillis() - 10_000L)

        // Small jitter ignored.
        guard.onMove(PlayerMoveEvent(player, Location(world, 0.0, 64.0, 0.0, 0f, 0f), Location(world, 0.0, 64.0, 0.0, 5f, 3f)))
        assertEquals(0, closed)

        // Large rotation closes silently.
        guard.onMove(PlayerMoveEvent(player, Location(world, 0.0, 64.0, 0.0, 0f, 0f), Location(world, 0.0, 64.0, 0.0, 30f, 0f)))
        assertEquals(1, closed)
    }

    @Test
    fun `DuperPreventionListener blocks string duper liquid flow into disarmed tripwire`() {
        val world = fakeWorld()
        val disarmedWire = fakeBlock(Material.TRIPWIRE, world, blockData = fakeTripwire(disarmed = true, attached = false))
        val attachedNextToDisarmed = fakeBlock(
            Material.TRIPWIRE,
            world,
            blockData = fakeTripwire(disarmed = false, attached = true),
            neighbors = mapOf(BlockFace.EAST to disarmedWire)
        )
        val armedWire = fakeBlock(Material.TRIPWIRE, world, blockData = fakeTripwire(disarmed = false, attached = true))
        val source = fakeBlock(Material.WATER, world)

        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger(), true, preventString = true)

        val e1 = BlockFromToEvent(source, disarmedWire)
        listener.onBlockFromTo(e1)
        assertTrue(e1.isCancelled)

        val e2 = BlockFromToEvent(source, attachedNextToDisarmed)
        listener.onBlockFromTo(e2)
        assertTrue(e2.isCancelled)

        val e3 = BlockFromToEvent(source, armedWire)
        listener.onBlockFromTo(e3)
        assertFalse(e3.isCancelled)

        val disabled = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger(), true, preventString = false)
        val e4 = BlockFromToEvent(source, disarmedWire)
        disabled.onBlockFromTo(e4)
        assertFalse(e4.isCancelled)
    }

    @Test
    fun `DuperPreventionListener skips chunk tileEntities when empty and closes tracked DoubleChest viewers`() {
        val world = fakeWorld()
        var tileReads = 0
        val emptyChunk = proxy<Chunk> { method, _ ->
            when (method) {
                "getWorld" -> world
                "getX" -> 0
                "getZ" -> 0
                "getEntities" -> emptyArray<Entity>()
                "getTileEntities" -> { tileReads++; emptyArray<BlockState>() }
                else -> null
            }
        }
        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger())
        listener.onChunkUnload(ChunkUnloadEvent(emptyChunk, true))
        assertEquals(0, tileReads)

        // Track a viewer with a DoubleChest spanning chunks (0,0) and (1,0).
        var closed = 0
        val viewer = fakePlayer(world = world, onClose = { closed++ })
        val leftBlock = fakeBlock(Material.CHEST, world, x = 15, z = 0)
        val rightBlock = fakeBlock(Material.CHEST, world, x = 16, z = 0)
        val leftChest = proxy<Chest> { method, _ -> if (method == "getBlock") leftBlock else null }
        val rightChest = proxy<Chest> { method, _ -> if (method == "getBlock") rightBlock else null }
        val leftInv = proxy<Inventory> { method, _ -> if (method == "getHolder") leftChest else null }
        val rightInv = proxy<Inventory> { method, _ -> if (method == "getHolder") rightChest else null }
        val doubleChestInv = proxy<org.bukkit.inventory.DoubleChestInventory> { method, _ ->
            when (method) {
                "getLeftSide" -> leftInv
                "getRightSide" -> rightInv
                "getViewers" -> listOf<HumanEntity>(viewer)
                "getLocation" -> Location(world, 15.5, 64.0, 0.5)
                else -> null
            }
        }
        val doubleChest = DoubleChest(doubleChestInv)
        val doubleInv = proxy<Inventory> { method, _ ->
            when (method) {
                "getHolder" -> doubleChest
                "getViewers" -> listOf<HumanEntity>(viewer)
                else -> null
            }
        }
        listener.trackOpenInventory(viewer, doubleInv)

        val chestBlock = fakeBlock(Material.CHEST, world, x = 16, z = 0)
        val holderState = proxy<Chest> { method, _ ->
            when (method) {
                "getBlock" -> chestBlock
                "getInventory" -> doubleInv
                else -> null
            }
        }
        val rightChunk = proxy<Chunk> { method, _ ->
            when (method) {
                "getWorld" -> world
                "getX" -> 1
                "getZ" -> 0
                "getEntities" -> emptyArray<Entity>()
                "getTileEntities" -> { tileReads++; arrayOf<BlockState>(holderState) }
                else -> null
            }
        }
        listener.onChunkUnload(ChunkUnloadEvent(rightChunk, true))
        assertEquals(1, tileReads)
        assertEquals(1, closed)
    }

    @Test
    fun `DuperPreventionListener closes Folia viewers sync when owned and async otherwise`() {
        val world = fakeWorld()
        val backend = FakeBackend(isFolia = true, ownsEntityFlag = true)
        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), backend), CapturingLogger())
        var closed = 0
        val viewer = fakePlayer(world = world, onClose = { closed++ })
        val inv = proxy<Inventory> { method, _ ->
            if (method == "getViewers") listOf<HumanEntity>(viewer) else null
        }
        val replacedState = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(BlockState::class.java, BlockInventoryHolder::class.java)
        ) { _, m, _ ->
            if (m.name == "getInventory") inv else null
        } as BlockState
        val block = fakeBlock(Material.CHEST, world, state = replacedState)

        // Same-region closes immediately.
        listener.onBlockPlaceDesync(org.bukkit.event.block.BlockPlaceEvent(block, replacedState, block, TestStack(Material.STONE), viewer, true, EquipmentSlot.HAND))
        assertEquals(1, closed)
        assertEquals(0, backend.entitySchedules)

        // Cross-region schedules via runForEntity.
        backend.ownsEntityFlag = false
        listener.onBlockPlaceDesync(org.bukkit.event.block.BlockPlaceEvent(block, replacedState, block, TestStack(Material.STONE), viewer, true, EquipmentSlot.HAND))
        assertEquals(1, closed)
        assertEquals(1, backend.entitySchedules)
    }

    @Test
    fun `DuperPreventionListener handles entity remove, teleport, transform, world change and portal throttling`() {
        val worldA = fakeWorld("world")
        val worldB = fakeWorld("world_nether")
        var closed = 0
        val viewer = fakePlayer(world = worldA, topLocation = Location(worldA, 0.0, 64.0, 0.0), onClose = { closed++ })
        val inv = proxy<Inventory> { method, _ -> if (method == "getViewers") listOf<HumanEntity>(viewer) else null }
        val holderEntity = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Entity::class.java, InventoryHolder::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getInventory" -> inv
                "getType" -> EntityType.DONKEY
                "getLocation" -> Location(worldA, 0.0, 64.0, 0.0)
                else -> null
            }
        } as Entity
        val merchantEntity = Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Entity::class.java, Merchant::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getTrader" -> viewer
                "getType" -> EntityType.VILLAGER
                "getLocation" -> Location(worldA, 0.0, 64.0, 0.0)
                else -> null
            }
        } as Entity
        val logger = CapturingLogger()
        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), logger)

        listener.onEntityRemove(EntityRemoveEvent(holderEntity, EntityRemoveEvent.Cause.DISCARD))
        listener.onEntityTeleport(EntityTeleportEvent(holderEntity, Location(worldA, 0.0, 64.0, 0.0), Location(worldB, 0.0, 64.0, 0.0)))
        listener.onEntityTransform(EntityTransformEvent(merchantEntity, listOf(merchantEntity), EntityTransformEvent.TransformReason.LIGHTNING))
        assertEquals(3, closed)

        val worldChangePlayer = fakePlayer(world = worldB, topLocation = Location(worldA, 0.0, 64.0, 0.0), onClose = { closed++ })
        listener.onPlayerChangedWorld(PlayerChangedWorldEvent(worldChangePlayer, worldA))
        assertEquals(4, closed)

        val sandData = proxy<org.bukkit.block.data.BlockData> { m, _ ->
            if (m == "getMaterial") Material.SAND else null
        }
        val falling = proxy<FallingBlock> { m, _ ->
            when (m) {
                "getLocation" -> Location(worldA, 0.0, 64.0, 0.0)
                "getBlockData" -> sandData
                else -> null
            }
        }
        val p1 = EntityPortalEvent(falling, Location(worldA, 0.0, 64.0, 0.0), Location(worldB, 0.0, 64.0, 0.0))
        val p2 = EntityPortalEvent(falling, Location(worldA, 1.0, 64.0, 0.0), Location(worldB, 0.0, 64.0, 0.0))
        listener.onEntityPortal(p1)
        listener.onEntityPortal(p2)
        assertTrue(p1.isCancelled && p2.isCancelled)
        assertEquals(1, logger.messages.count { it.contains("falling-block portal travel") })
    }

    @Test
    fun `a player leaving the world is not a closed container view, but someone looking inside them is`() {
        val world = fakeWorld("world")
        var ownClosed = 0
        var staffClosed = 0
        val viewers = mutableListOf<HumanEntity>()
        val inv = proxy<org.bukkit.inventory.PlayerInventory> { method, _ -> if (method == "getViewers") viewers else null }
        val id = UUID.randomUUID()
        val owner = proxy<Player> { method, _ ->
            when (method) {
                "getUniqueId" -> id
                "getInventory" -> inv
                "getType" -> EntityType.PLAYER
                "getLocation" -> Location(world, 0.0, 64.0, 0.0)
                "closeInventory" -> { ownClosed++; null }
                else -> null
            }
        }
        val staff = fakePlayer(world = world, topLocation = Location(world, 0.0, 64.0, 0.0), onClose = { staffClosed++ })
        val logger = CapturingLogger()
        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), logger)

        viewers.add(owner)
        listener.onEntityRemove(EntityRemoveEvent(owner, EntityRemoveEvent.Cause.DEATH))
        assertEquals(0, ownClosed)
        assertTrue(logger.messages.isEmpty())

        viewers.add(staff)
        listener.onEntityRemove(EntityRemoveEvent(owner, EntityRemoveEvent.Cause.DEATH))
        assertEquals(0, ownClosed)
        assertEquals(1, staffClosed)
    }

    @Test
    fun `DisconnectGuard blocks post-quit projectiles and actions with per-player alerts`() {
        val alerts = mutableListOf<DupeAlert>()
        val logger = CapturingLogger()
        val guard = DisconnectGuard(logger) { alerts.add(it) }

        var aliceOnline = true
        val alice = fakePlayer(name = "Alice", online = { aliceOnline })
        var bobOnline = true
        val bob = fakePlayer(name = "Bob", online = { bobOnline })
        val npc = fakePlayer(name = "Npc", online = { false })

        guard.onQuit(PlayerQuitEvent(alice, null as String?))
        guard.onQuit(PlayerQuitEvent(bob, null as String?))
        aliceOnline = false
        bobOnline = false

        val proj = proxy<Projectile> { m, _ -> if (m == "getShooter") alice else null }
        val projEvent = ProjectileLaunchEvent(proj)
        guard.onProjectileLaunch(projEvent)
        assertTrue(projEvent.isCancelled)

        val bowEvent = EntityShootBowEvent(alice, TestStack(Material.BOW), null, proj, EquipmentSlot.HAND, 1f, false)
        guard.onShootBow(bowEvent)
        assertTrue(bowEvent.isCancelled)

        val cmdEvent = PlayerCommandPreprocessEvent(alice, "/sell all")
        guard.onCommand(cmdEvent)
        assertTrue(cmdEvent.isCancelled)

        val consumeEvent = PlayerItemConsumeEvent(alice, TestStack(Material.APPLE), EquipmentSlot.HAND)
        guard.onConsume(consumeEvent)
        assertTrue(consumeEvent.isCancelled)

        val interactEvent = PlayerInteractEvent(alice, Action.RIGHT_CLICK_AIR, TestStack(Material.BUNDLE), null, BlockFace.SELF)
        guard.onInteract(interactEvent)
        assertTrue(interactEvent.isCancelled)

        val npcCmd = PlayerCommandPreprocessEvent(npc, "/hi")
        guard.onCommand(npcCmd)
        assertFalse(npcCmd.isCancelled)

        // Bob's alert is not suppressed by Alice's throttle.
        val bobDrop = PlayerDropItemEvent(bob, proxy { _, _ -> null })
        guard.onDrop(bobDrop)
        assertTrue(bobDrop.isCancelled)

        assertEquals(2, alerts.size)
        assertTrue(alerts.all { it.type == AlertType.DISCONNECT_ACTION && it.messageKey == "alerts.disconnect-action" })
        assertEquals("projectile", alerts.first { it.playerName == "Alice" }.placeholders["action"])
        assertEquals("drop", alerts.first { it.playerName == "Bob" }.placeholders["action"])

        // Reconnecting with a new player instance clears the old entry.
        val aliceReconnected = fakePlayer(id = alice.uniqueId, name = "Alice", online = { true })
        guard.onJoin(PlayerJoinEvent(aliceReconnected, null as String?))
        val afterReconnect = PlayerCommandPreprocessEvent(alice, "/sell")
        guard.onCommand(afterReconnect)
        assertFalse(afterReconnect.isCancelled)
    }

    @Test
    fun `RevertedPlacementGuard finds displaced tracked items and formats world alerts cleanly`() {
        val alerts = mutableListOf<DupeAlert>()
        val logger = CapturingLogger()
        val world = fakeWorld("world_the_end")
        val guard = RevertedPlacementGuard(PlatformScheduler(fakePlugin(), FakeBackend()), logger) { alerts.add(it) }

        val itemId = UUID.randomUUID()
        val displacedItem = proxy<Item> { m, _ ->
            when (m) {
                "getUniqueId" -> itemId
                "isValid" -> true
                "getWorld" -> world
                "getItemStack" -> TestStack(Material.DIAMOND_BLOCK, 3)
                else -> null
            }
        }
        val spot = RevertedPlacementGuard.SpotKey("world_the_end", 0, 64, 0)
        guard.trackSpawnForTest(displacedItem, spot, 100L, roots = false)
        // Nearby query returns empty (simulating wind-charge push beyond 3 blocks).
        val found = guard.collectSpilledCandidates(world, BoundingBox(0.0, 64.0, 0.0, 1.0, 65.0, 1.0), setOf(itemId))
        assertEquals(1, found.size)
        assertEquals(itemId, found[0].uniqueId)

        guard.report(null, Material.SHULKER_BOX, Location(world, 0.0, 64.0, 0.0), removed = 2, returned = 27)
        // Repeated alert in same chunk is throttled.
        guard.report(null, Material.SHULKER_BOX, Location(world, 1.0, 64.0, 0.0), removed = 1, returned = 10)
        assertEquals(1, alerts.size)
        assertEquals("alerts.reverted-placement-world", alerts[0].messageKey)
        assertEquals("Shulker Box", alerts[0].placeholders["material"])
        assertEquals("2", alerts[0].placeholders["count"])
        assertEquals("27", alerts[0].placeholders["returned"])
        assertFalse(alerts[0].details.contains("placement by world", ignoreCase = true))
    }

    @Test
    fun `blocks waiting to be put back cannot be broken, used or emptied`() {
        val world = fakeWorld("world")
        val guard = RevertedPlacementGuard(PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger()) { }
        guard.freezeForTest(RevertedPlacementGuard.SpotKey("world", 11, 64, 0))
        fun blockAt(x: Int): Block = proxy { m, _ ->
            when (m) {
                "getLocation" -> Location(world, x.toDouble(), 64.0, 0.0)
                "getType" -> Material.CHEST
                "getWorld" -> world
                else -> null
            }
        }
        val player = fakePlayer(world = world)
        for ((x, stopped) in listOf(11 to true, 10 to false)) {
            assertEquals(stopped, BlockBreakEvent(blockAt(x), player).also(guard::onFrozenBreak).isCancelled)
            val use = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, null, blockAt(x), BlockFace.UP)
            guard.onFrozenUse(use)
            assertEquals(stopped, use.useInteractedBlock() == org.bukkit.event.Event.Result.DENY)
        }

        // The location of a double chest is the middle, here block 10; only its right half is waiting.
        fun half(x: Int): Chest = proxy { m, _ -> if (m == "getBlock") blockAt(x) else null }
        fun chestInventory(left: Int, right: Int): Inventory {
            val holder = object : DoubleChest(proxy { _, _ -> null }) {
                override fun getLeftSide(): InventoryHolder = half(left)
                override fun getRightSide(): InventoryHolder = half(right)
            }
            return proxy { m, _ ->
                when (m) {
                    "getHolder" -> holder
                    "getLocation" -> Location(world, (left + right) / 2.0, 64.0, 0.0)
                    else -> null
                }
            }
        }
        val other: Inventory = proxy { m, _ -> if (m == "getLocation") Location(world, 50.0, 64.0, 0.0) else null }
        fun moved(from: Inventory) = org.bukkit.event.inventory.InventoryMoveItemEvent(from, TestStack(Material.DIAMOND, 1), other, true)
            .also(guard::onHopperMove).isCancelled
        assertTrue(moved(chestInventory(10, 11)))
        assertFalse(moved(chestInventory(9, 10)))
    }

    @Test
    fun `a block that came back leaves no copy of itself on the ground`() {
        val alerts = mutableListOf<DupeAlert>()
        val guard = RevertedPlacementGuard(PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger()) { alerts.add(it) }
        val world = fakeWorld("world")
        val block: Block = proxy { m, _ ->
            when (m) {
                "getType" -> Material.NETHERITE_BLOCK
                "getState" -> proxy<BlockState> { _, _ -> null }
                else -> null
            }
        }
        val spot = object : Location(world, 5.0, 64.0, 5.0) { override fun getBlock() = block }
        fun drop(gone: () -> Unit): Item {
            val id = UUID.randomUUID()
            return proxy { m, _ ->
                when (m) {
                    "getUniqueId" -> id
                    "getItemStack" -> TestStack(Material.NETHERITE_BLOCK, 1)
                    "remove" -> { gone(); null }
                    else -> null
                }
            }
        }
        var removed = 0
        val copy = drop { removed++ }
        guard.restore(null, spot, mutableListOf(copy), setOf(copy.uniqueId))
        assertEquals(1, removed)
        assertEquals("1", alerts.single().placeholders["count"])
    }

    @Test
    fun `only item frames close a menu that has just opened`() {
        fun <T> fake(type: Class<T>): T =
            type.cast(java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, _, _ -> null })
        assertTrue(HiddenMenuGuard.closesFreshMenu(fake(org.bukkit.entity.ItemFrame::class.java)))
        assertFalse(HiddenMenuGuard.closesFreshMenu(fake(org.bukkit.entity.Villager::class.java)))
        assertFalse(HiddenMenuGuard.closesFreshMenu(fake(org.bukkit.entity.Player::class.java)))
    }

    @Test
    fun `teleporting with no container open is not treated as leaving one`() {
        val world = fakeWorld()
        val listener = DuperPreventionListener(true, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger())
        fun teleport(player: Player) = listener.onPlayerTeleport(
            org.bukkit.event.player.PlayerTeleportEvent(player, Location(world, 0.0, 64.0, 0.0), Location(world, 500.0, 64.0, 0.0))
        )
        var closed = 0
        val here = Location(world, 0.0, 64.0, 0.0)
        teleport(fakePlayer(world = world, topType = InventoryType.CRAFTING, topLocation = here, onClose = { closed++ }))
        assertEquals(0, closed)
        teleport(fakePlayer(world = world, topType = InventoryType.CHEST, topLocation = here, onClose = { closed++ }))
        assertEquals(1, closed)
    }

    @Test
    fun `only the copy of a rail or carpet a piston carries off is removed`() {
        // Rails need the server's block tags, so carpets stand in for both.
        val listener = DuperPreventionListener(false, true, true, true, true, PlatformScheduler(fakePlugin(), FakeBackend()), CapturingLogger())
        var tick = 100L
        val world = proxy<World> { m, _ -> when (m) { "getName" -> "world"; "getGameTime" -> tick; else -> null } }
        fun block(type: Material, x: Int, y: Int, z: Int): Block = proxy { m, _ ->
            when (m) {
                "getType" -> type
                "getWorld" -> world
                "getX" -> x
                "getY" -> y
                "getZ" -> z
                "getLocation" -> Location(world, x.toDouble(), y.toDouble(), z.toDouble())
                else -> null
            }
        }
        val located = proxy<World> { m, a ->
            when (m) {
                "getBlockAt" -> { val at = a[0] as Location; block(Material.AIR, at.blockX, at.blockY, at.blockZ) }
                "getName" -> "world"
                else -> null
            }
        }
        fun dropped(type: Material, x: Double, y: Double, z: Double): Boolean {
            val at = Location(located, x, y, z)
            val item = proxy<org.bukkit.entity.Item> { m, _ ->
                when (m) { "getItemStack" -> TestStack(type); "getLocation" -> at; else -> null }
            }
            return !org.bukkit.event.entity.ItemSpawnEvent(item).also { listener.onItemSpawn(it) }.isCancelled
        }
        val piston = block(Material.STICKY_PISTON, 0, 64, 0)
        val moved = listOf(block(Material.SLIME_BLOCK, 1, 64, 0), block(Material.WHITE_CARPET, 1, 64, 1), block(Material.STONE, 2, 64, 0))
        listener.onPistonExtendDone(BlockPistonExtendEvent(piston, moved, BlockFace.EAST))

        assertFalse(dropped(Material.WHITE_CARPET, 1.4, 64.3, 1.6))
        // Stood on the moved stone without being moved itself, and landed at the far end.
        assertTrue(dropped(Material.WHITE_CARPET, 2.5, 65.3, 0.5))
        assertTrue(dropped(Material.WHITE_CARPET, 2.5, 64.3, 1.5))
        tick++
        assertTrue(dropped(Material.WHITE_CARPET, 1.4, 64.3, 1.6))
    }
}
