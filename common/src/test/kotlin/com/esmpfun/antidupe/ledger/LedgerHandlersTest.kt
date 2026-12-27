package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.World
import org.bukkit.block.Block
import org.bukkit.block.BlockFace
import org.bukkit.block.BlockState
import org.bukkit.block.Jukebox
import org.bukkit.block.data.Directional
import org.bukkit.block.data.Powerable
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Entity
import org.bukkit.entity.EntityType
import org.bukkit.entity.Item
import org.bukkit.entity.ItemFrame
import org.bukkit.entity.Player
import org.bukkit.event.entity.EntityPickupItemEvent
import org.bukkit.entity.Projectile
import org.bukkit.entity.TNTPrimed
import org.bukkit.event.block.Action
import org.bukkit.event.block.BlockDispenseArmorEvent
import org.bukkit.event.block.BlockDropItemEvent
import org.bukkit.event.entity.EntityDamageByEntityEvent
import org.bukkit.event.entity.EntityDamageEvent
import org.bukkit.event.entity.EntityPlaceEvent
import org.bukkit.event.entity.PlayerDeathEvent
import org.bukkit.event.hanging.HangingBreakEvent
import org.bukkit.event.inventory.CraftItemEvent
import org.bukkit.event.inventory.InventoryAction
import org.bukkit.event.inventory.InventoryClickEvent
import org.bukkit.event.inventory.InventoryMoveItemEvent
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerInteractEvent
import org.bukkit.event.player.PlayerItemConsumeEvent
import org.bukkit.event.player.PlayerQuitEvent
import org.bukkit.event.world.LootGenerateEvent
import org.bukkit.inventory.CraftingInventory
import org.bukkit.inventory.EquipmentSlot
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryHolder
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.Recipe
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.loot.LootContext
import org.bukkit.loot.LootTable
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerHandlersTest {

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

    private class FakeStack(
        private val mat: Material,
        private var count: Int = 1,
        private val maxStack: Int = 64,
        val tags: MutableMap<NamespacedKey, String> = mutableMapOf(),
        val enchants: MutableMap<Enchantment, Int> = mutableMapOf(),
    ) : ItemStack() {
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun getMaxStackSize(): Int = maxStack
        override fun hasItemMeta(): Boolean = tags.isNotEmpty() || enchants.isNotEmpty()
        override fun clone(): FakeStack = FakeStack(mat, count, maxStack, tags.toMutableMap(), enchants.toMutableMap())
        override fun isSimilar(stack: ItemStack?): Boolean = stack is FakeStack && stack.mat == mat && stack.tags == tags
        override fun getItemMeta(): ItemMeta {
            val data = tags.toMutableMap()
            val enc = enchants.toMutableMap()
            val pdc = proxy<PersistentDataContainer> { m, a ->
                when (m) {
                    "get" -> data[a[0] as NamespacedKey]
                    "set" -> { data[a[0] as NamespacedKey] = a[2] as String; null }
                    "remove" -> { data.remove(a[0] as NamespacedKey); null }
                    "getKeys" -> data.keys
                    "has" -> data.containsKey(a[0] as NamespacedKey)
                    else -> null
                }
            }
            return proxy { m, _ ->
                when (m) {
                    "getPersistentDataContainer" -> pdc
                    "getEnchants" -> enc
                    else -> null
                }
            }
        }
        override fun setItemMeta(meta: ItemMeta?): Boolean {
            tags.clear()
            meta?.persistentDataContainer?.let { pdc ->
                for (k in pdc.keys) pdc.get(k, PersistentDataType.STRING)?.let { tags[k] = it }
            }
            return true
        }
    }

    private class ManualBackend : PlatformScheduler.Backend {
        override val isFolia: Boolean = false
        override val platformName: String = "Paper"
        val pendingLater = mutableListOf<Runnable>()
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = true
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) { task.run() }
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            task.run()
            return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            pendingLater.add(task)
            return true
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) { task.run() }
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {
            pendingLater.add(task)
        }
        override fun scheduleAsync(plugin: Plugin, task: Runnable) { task.run() }
        fun runAllLater() {
            val copy = pendingLater.toList()
            pendingLater.clear()
            copy.forEach { it.run() }
        }
    }

    private class Harness(
        tracked: Set<Material> = setOf(Material.DIAMOND_BLOCK, Material.NETHERITE_INGOT, Material.ENCHANTED_GOLDEN_APPLE, Material.BOOK, Material.ENCHANTED_BOOK, Material.LAPIS_LAZULI, Material.ARMOR_STAND),
        hopperMode: LedgerEventHandler.HopperMode = LedgerEventHandler.HopperMode.LOG
    ) {
        val logger = Logger.getAnonymousLogger()
        val server = proxy<Server> { _, _ -> null }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "isEnabled" -> true
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        }
        val world = proxy<World> { m, _ ->
            when (m) {
                "getName" -> "world"
                "getFullTime" -> 100L
                else -> null
            }
        }
        val loc = Location(world, 10.0, 64.0, 10.0)
        val backend = ManualBackend()
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val storage = MemoryLedgerStorage(logger)
        val signer = MarkSigner(listOf(ByteArray(32) { (it + 3).toByte() }))
        val ownerKey = NamespacedKey("betterantidupe", "adp_owner")
        val ownership = OwnershipManager(plugin, primaryKey = ownerKey, signer = signer, acceptUnsigned = false)
        val witness = WitnessManager(plugin, onlinePlayerCount = { 1 })
        val settle = SettleTracker()
        val deficits = mutableListOf<Triple<UUID, Material, Int>>()
        val worldStock = WorldStock(storage, { 1 }, logger) { _, owner, mat, deficit, _ ->
            deficits.add(Triple(owner, mat, deficit))
        }.also { it.ready = true }
        val suspicion = SuspicionManager(50)
        val engine = ReconciliationEngine(plugin, storage, ownership, tracked, emptyMap(), logger, scope, scheduler, suspicion, 0L, emptyMap(), 1, settle)
        val forgedEvents = mutableListOf<UUID>()
        val core = LedgerFlowCore(
            plugin, storage, ownership, engine, witness, tracked, logger, scope, scheduler,
            reconcileOnPickup = false, reconcileOnInventoryClose = false, flagSuspiciousPatterns = false,
            hopperMode = hopperMode, blockCollectToCursor = true,
            settle = settle, worldStock = worldStock,
        )
        val containerStation = ContainerStationListener(core)
        val hopperAutomation = HopperAutomationListener(core)
        val dropsAndPickups = DropsAndPickupsListener(core)
        val worldAndEntity = WorldAndEntityListener(core)

        init {
            ownership.onForgedMark = { _, claimed, _ -> forgedEvents.add(claimed) }
        }

        fun close() = scope.cancel()

        fun fakePlayer(id: UUID, name: String, slots: Array<ItemStack?> = arrayOfNulls(41), mode: GameMode = GameMode.SURVIVAL): Pair<Player, PlayerInventory> {
            var cursor: ItemStack = FakeStack(Material.AIR, 0)
            val emptyTop = proxy<Inventory> { m, _ ->
                when (m) {
                    "getType" -> InventoryType.CRAFTING
                    "getSize" -> 5
                    "getItem" -> null
                    "getContents" -> arrayOfNulls<ItemStack>(5)
                    else -> null
                }
            }
            val view = proxy<InventoryView> { m, _ -> if (m == "getTopInventory") emptyTop else null }
            val inv = proxy<PlayerInventory> { m, a ->
                when (m) {
                    "getSize" -> slots.size
                    "getContents" -> slots
                    "getStorageContents" -> slots.copyOfRange(0, minOf(36, slots.size))
                    "getItem" -> {
                        val arg = a.firstOrNull()
                        when (arg) {
                            is Int -> slots.getOrNull(arg)
                            EquipmentSlot.HAND -> slots[0]
                            EquipmentSlot.OFF_HAND -> slots.getOrNull(40)
                            else -> null
                        }
                    }
                    "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
                    "firstEmpty" -> slots.indexOfFirst { it == null || it.type.isAir }
                    "getItemInMainHand" -> slots[0] ?: FakeStack(Material.AIR, 0)
                    "getItemInOffHand" -> slots.getOrNull(40) ?: FakeStack(Material.AIR, 0)
                    else -> null
                }
            }
            val player = proxy<Player> { m, a ->
                when (m) {
                    "getUniqueId" -> id
                    "getName" -> name
                    "getGameMode" -> mode
                    "isOnline" -> true
                    "isSneaking" -> false
                    "getWorld" -> world
                    "getLocation" -> loc
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> cursor
                    "setItemOnCursor" -> { cursor = (a[0] as? ItemStack) ?: FakeStack(Material.AIR, 0); null }
                    "hasPermission" -> false
                    else -> null
                }
            }
            return player to inv
        }
    }

    @Test
    fun `retagTaken preserves forged marks and splits oversized cursor`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val victim = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val sigKey = OwnershipKeys.signatureKeyFor(h.ownerKey)
            val forged = FakeStack(Material.DIAMOND_BLOCK, 2, tags = mutableMapOf(h.ownerKey to victim.toString(), sigKey to "bad:sig"))
            slots[0] = forged
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            player.setItemOnCursor(FakeStack(Material.DIAMOND_BLOCK, 5))

            val res = h.core.retagTaken(player, Material.DIAMOND_BLOCK, 3)
            assertEquals(3, res.retagged)
            assertEquals(2, player.itemOnCursor.amount)
            assertNull(h.ownership.getOwner(player.itemOnCursor))
            val split = slots[1]
            assertNotNull(split)
            assertEquals(3, split.amount)
            assertEquals(alice, h.ownership.getOwner(split))
            // Forged stack in slot 0 is visited next, reported, and left intact.
            player.setItemOnCursor(FakeStack(Material.AIR, 0))
            val res2 = h.core.retagTaken(player, Material.DIAMOND_BLOCK, 2)
            assertEquals(0, res2.retagged)
            assertEquals(OwnershipManager.MarkState.FORGED, h.ownership.readMark(forged).state)
            assertEquals(listOf(victim), h.forgedEvents)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onQuitSettle flushes pending side diff before disconnect`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            h.core.scheduleSideDiff(player, setOf(Material.DIAMOND_BLOCK), "SHELF", h.loc, mapOf(Material.DIAMOND_BLOCK to 4), isEntity = false)
            slots[0] = FakeStack(Material.DIAMOND_BLOCK, 2)

            h.dropsAndPickups.onQuitSettle(PlayerQuitEvent(player, null as String?))
            assertEquals(alice, h.ownership.getOwner(slots[0]!!))
            assertEquals(2, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertTrue(h.core.pendingSides.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `onLootGenerate skips container loot and authorizes ground loot with table key`() {
        val h = Harness()
        try {
            val table = proxy<LootTable> { m, _ -> if (m == "getKey") NamespacedKey.minecraft("chests/bastion_treasure") else null }
            val ctx = LootContext.Builder(h.loc).build()
            val holder = proxy<InventoryHolder> { _, _ -> null }
            val containerEvent = LootGenerateEvent(h.world, null, holder, table, ctx, mutableListOf<ItemStack>(FakeStack(Material.DIAMOND_BLOCK, 4)), false)
            h.dropsAndPickups.onLootGenerate(containerEvent)
            assertEquals(0, h.core.dropRegistry.chunkCount())

            val entity = proxy<Entity> { m, _ -> if (m == "getLocation") h.loc else null }
            val groundEvent = LootGenerateEvent(h.world, entity, null, table, ctx, mutableListOf<ItemStack>(FakeStack(Material.DIAMOND_BLOCK, 4)), false)
            h.dropsAndPickups.onLootGenerate(groundEvent)
            val match = h.core.dropRegistry.matchPickup(Material.DIAMOND_BLOCK, 4, h.loc)
            assertNotNull(match)
            assertEquals(0, match.excess)
            assertEquals(listOf("LOOT_TABLE:chests/bastion_treasure"), match.sourceContexts)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onConsume skips creative mode and records window loss in survival`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (creative, _) = h.fakePlayer(alice, "Alice", mode = GameMode.CREATIVE)
            val apple = FakeStack(Material.ENCHANTED_GOLDEN_APPLE, 1)
            h.ownership.setOwner(apple, alice)
            h.dropsAndPickups.onConsume(PlayerItemConsumeEvent(creative, apple, EquipmentSlot.HAND))
            assertEquals(0, h.storage.getBalance(alice, Material.ENCHANTED_GOLDEN_APPLE))

            val (survival, _) = h.fakePlayer(alice, "Alice", mode = GameMode.SURVIVAL)
            val window = LedgerFlowCore.SideWindow()
            h.core.openWindow(alice, window)
            h.dropsAndPickups.onConsume(PlayerItemConsumeEvent(survival, apple, EquipmentSlot.HAND))
            assertEquals(-1, h.storage.getBalance(alice, Material.ENCHANTED_GOLDEN_APPLE))
            assertEquals(-1, window.adjust[Material.ENCHANTED_GOLDEN_APPLE]?.own)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onCraft skips pre-tagging when cursor holds unmarked matching stack`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val unmarkedCursor = FakeStack(Material.DIAMOND_BLOCK, 2)
            val result = FakeStack(Material.DIAMOND_BLOCK, 1)
            var slotItem: ItemStack? = result
            val inv = proxy<CraftingInventory> { m, a ->
                when (m) {
                    "getType" -> InventoryType.WORKBENCH
                    "getSize" -> 10
                    "getMatrix" -> arrayOfNulls<ItemStack>(9)
                    "getResult" -> result
                    "getItem" -> slotItem
                    "setItem" -> { slotItem = a.getOrNull(1) as? ItemStack; null }
                    else -> null
                }
            }
            val view = proxy<InventoryView> { m, a ->
                when (m) {
                    "getTopInventory" -> inv
                    "getPlayer" -> player
                    "getType" -> InventoryType.WORKBENCH
                    "getCursor" -> unmarkedCursor
                    "getInventory" -> inv
                    "getItem" -> slotItem
                    "setItem" -> { slotItem = a.getOrNull(1) as? ItemStack; null }
                    "convertSlot" -> 0
                    else -> null
                }
            }
            val recipe = proxy<Recipe> { m, _ -> if (m == "getResult") result else null }
            val event = CraftItemEvent(recipe, view, InventoryType.SlotType.RESULT, 0, org.bukkit.event.inventory.ClickType.LEFT, InventoryAction.PICKUP_ALL)
            event.currentItem = result
            h.containerStation.onCraft(event)
            // Must stay unmarked so clicking onto the unmarked cursor stacks properly.
            assertNull(h.ownership.getOwner(slotItem!!))
        } finally {
            h.close()
        }
    }

    @Test
    fun `HopperLogListener does not touch SettleTracker and HopperBlockListener exempts jukebox`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val stack = FakeStack(Material.DIAMOND_BLOCK, 1)
            h.ownership.setOwner(stack, alice)
            val chest = proxy<Inventory> { m, _ ->
                when (m) {
                    "getType" -> InventoryType.CHEST
                    "getLocation" -> h.loc
                    "getHolder" -> null
                    else -> null
                }
            }
            val hopper = proxy<Inventory> { m, _ ->
                when (m) {
                    "getType" -> InventoryType.HOPPER
                    "getLocation" -> h.loc
                    "getHolder" -> null
                    else -> null
                }
            }
            val jukebox = proxy<Inventory> { m, _ ->
                when (m) {
                    "getType" -> InventoryType.JUKEBOX
                    "getLocation" -> h.loc
                    "getHolder" -> null
                    else -> null
                }
            }

            val beforeVersion = h.settle.version(alice)
            val logListener = h.hopperAutomation.createModeListener()!!
            val logMethod = logListener.javaClass.getMethod("onMove", InventoryMoveItemEvent::class.java)
            logMethod.invoke(logListener, InventoryMoveItemEvent(chest, stack, hopper, true))
            assertEquals(beforeVersion, h.settle.version(alice))
            assertFalse(h.settle.isSettling(alice))

            val blockCore = LedgerFlowCore(
                h.plugin, h.storage, h.ownership, h.engine, h.witness, setOf(Material.DIAMOND_BLOCK),
                h.logger, h.scope, h.scheduler, false, false, false,
                LedgerEventHandler.HopperMode.BLOCK, false, h.settle, h.worldStock,
            )
            val blockListener = HopperAutomationListener(blockCore).createModeListener()!!
            val blockMethod = blockListener.javaClass.getMethod("onMove", InventoryMoveItemEvent::class.java)
            val jukeboxEvent = InventoryMoveItemEvent(chest, stack, jukebox, true)
            blockMethod.invoke(blockListener, jukeboxEvent)
            assertFalse(jukeboxEvent.isCancelled)
            val hopperEvent = InventoryMoveItemEvent(chest, stack, hopper, true)
            blockMethod.invoke(blockListener, hopperEvent)
            assertTrue(hopperEvent.isCancelled)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onBlockDropItem skips forged mark without authorizing MINE`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val victim = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val sigKey = OwnershipKeys.signatureKeyFor(h.ownerKey)
            val forged = FakeStack(Material.DIAMOND_BLOCK, 1, tags = mutableMapOf(h.ownerKey to victim.toString(), sigKey to "bad:sig"))
            val itemEntity = proxy<Item> { m, _ ->
                when (m) {
                    "getItemStack" -> forged
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            val blockState = proxy<BlockState> { m, _ -> if (m == "getType") Material.DECORATED_POT else null }
            val block = proxy<Block> { m, _ ->
                when (m) {
                    "getLocation" -> h.loc
                    "getType" -> Material.DECORATED_POT
                    else -> null
                }
            }
            h.dropsAndPickups.onBlockDropItem(BlockDropItemEvent(block, blockState, player, mutableListOf(itemEntity)))
            assertEquals(OwnershipManager.MarkState.FORGED, h.ownership.readMark(forged).state)
            assertEquals(0, h.core.dropRegistry.chunkCount())
            assertEquals(listOf(victim), h.forgedEvents)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onEntityPlace checks event hand only and does not inflate WorldStock`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val stand = FakeStack(Material.ARMOR_STAND, 1)
            h.ownership.setOwner(stand, alice)
            slots[0] = stand
            slots[40] = FakeStack(Material.DIAMOND_BLOCK, 1)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            val entity = proxy<Entity> { m, _ ->
                when (m) {
                    "getType" -> EntityType.ARMOR_STAND
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            val block = proxy<Block> { m, _ -> if (m == "getLocation") h.loc else null }
            h.worldAndEntity.onEntityPlace(EntityPlaceEvent(entity, player, block, BlockFace.UP, EquipmentSlot.HAND))
            slots[0] = null
            h.backend.runAllLater()
            assertEquals(-1, h.storage.getBalance(alice, Material.ARMOR_STAND))
            assertEquals(0, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertEquals(0, h.storage.adjustWorldStock(alice, Material.ARMOR_STAND, 0))
        } finally {
            h.close()
        }
    }

    @Test
    fun `onFrameDamageByPlayer draws down in creative and resolves TNT source`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val item = FakeStack(Material.DIAMOND_BLOCK, 1)
            h.ownership.setOwner(item, alice)
            h.worldStock.out(mapOf((alice to Material.DIAMOND_BLOCK) to 1))
            val frame = proxy<ItemFrame> { m, _ ->
                when (m) {
                    "getUniqueId" -> UUID.randomUUID()
                    "isFixed" -> false
                    "getItem" -> item
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            val (creative, _) = h.fakePlayer(alice, "Alice", mode = GameMode.CREATIVE)
            val dmgSource = proxy<org.bukkit.damage.DamageSource> { _, _ -> null }
            val creativeHit = EntityDamageByEntityEvent(creative, frame, EntityDamageEvent.DamageCause.ENTITY_ATTACK, dmgSource, 1.0)
            h.worldAndEntity.onFrameDamageByPlayer(creativeHit)
            assertEquals(0, h.core.dropRegistry.chunkCount())
            assertEquals(0, h.storage.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0))

            val (shooter, _) = h.fakePlayer(alice, "Alice")
            val tnt = proxy<TNTPrimed> { m, _ -> if (m == "getSource") shooter else null }
            val proj = proxy<Projectile> { m, _ -> if (m == "getShooter") shooter else null }
            assertEquals(alice, InventoryFlowHelper.resolveSourcePlayer(tnt))
            assertEquals(alice, InventoryFlowHelper.resolveSourcePlayer(proj))
        } finally {
            h.close()
        }
    }

    @Test
    fun `onShelfInteract authorizes jukebox disc ejection and skips sneak-place`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val disc = FakeStack(Material.DIAMOND_BLOCK, 1)
            val jukeboxState = proxy<Jukebox> { m, _ ->
                when (m) {
                    "hasRecord" -> true
                    "getRecord" -> disc
                    else -> null
                }
            }
            val block = proxy<Block> { m, _ ->
                when (m) {
                    "getType" -> Material.JUKEBOX
                    "getState" -> jukeboxState
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            val event = PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, null, block, BlockFace.UP, EquipmentSlot.HAND)
            h.worldAndEntity.onShelfInteract(event)
            val match = h.core.dropRegistry.matchPickup(Material.DIAMOND_BLOCK, 1, h.loc)
            assertNotNull(match)
            assertEquals(listOf("JUKEBOX_EJECT"), match.sourceContexts)

            val sneaking = proxy<Player> { m, _ ->
                when (m) {
                    "getUniqueId" -> alice
                    "getGameMode" -> GameMode.SURVIVAL
                    "isSneaking" -> true
                    "getInventory" -> player.inventory
                    else -> null
                }
            }
            player.inventory.setItem(0, FakeStack(Material.DIAMOND_BLOCK, 1))
            val sneakEvent = PlayerInteractEvent(sneaking, Action.RIGHT_CLICK_BLOCK, null, block, BlockFace.UP, EquipmentSlot.HAND)
            h.worldAndEntity.onShelfInteract(sneakEvent)
            assertNull(h.core.dropRegistry.matchPickup(Material.DIAMOND_BLOCK, 1, h.loc))
        } finally {
            h.close()
        }
    }

    @Test
    fun `items a grave plugin takes on death stay on the record of the player who gets them back`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val box = FakeStack(Material.DIAMOND_BLOCK, 3)
            h.ownership.setOwner(box, alice)
            slots[0] = box
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            val drops = mutableListOf<ItemStack>(box)
            val event = PlayerDeathEvent(player, proxy { _, _ -> null }, drops, 0, "")
            h.dropsAndPickups.onPlayerDeathPre(event)
            // Grave plugin clears event.drops before MONITOR runs.
            drops.clear()
            h.dropsAndPickups.onPlayerDeath(event)
            assertEquals(0, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertEquals(3, h.storage.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0))
        } finally {
            h.close()
        }
    }

    @Test
    fun `onFrameBreak prefers live frame item over stale cache`() {
        val h = Harness()
        try {
            val frame = proxy<ItemFrame> { m, _ ->
                when (m) {
                    "getUniqueId" -> UUID.randomUUID()
                    "getItem" -> FakeStack(Material.NETHERITE_INGOT, 1)
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            h.worldAndEntity.onFrameBreak(HangingBreakEvent(frame, HangingBreakEvent.RemoveCause.PHYSICS))
            val match = h.core.dropRegistry.matchPickup(Material.NETHERITE_INGOT, 1, h.loc)
            assertNotNull(match)
            assertEquals(0, match.excess)
        } finally {
            h.close()
        }
    }

    @Test
    fun `an item a dispenser puts on a player goes on their record`() = runBlocking {
        val h = Harness(tracked = setOf(Material.ELYTRA))
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val elytra = FakeStack(Material.ELYTRA, 1).also { h.ownership.setOwner(it, alice) }
            h.storage.adjustWorldStock(alice, Material.ELYTRA, 1)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            val block = proxy<Block> { m, _ ->
                when (m) {
                    "getLocation" -> h.loc
                    "getType" -> Material.DISPENSER
                    else -> null
                }
            }
            h.worldAndEntity.onBlockDispense(BlockDispenseArmorEvent(block, elytra, player))
            slots[38] = elytra
            h.backend.runAllLater()
            assertEquals(1, h.storage.getBalance(alice, Material.ELYTRA))
            assertEquals(0, h.storage.adjustWorldStock(alice, Material.ELYTRA, 0))
            assertTrue(h.deficits.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `onShelfInteract ignores unpowered neighbor shelves`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val shelfInv = proxy<Inventory> { m, _ -> if (m == "getContents") arrayOf<ItemStack?>(FakeStack(Material.DIAMOND_BLOCK, 2)) else null }
            val shelfHolder = Proxy.newProxyInstance(
                InventoryHolder::class.java.classLoader,
                arrayOf(BlockState::class.java, InventoryHolder::class.java),
            ) { _, m, _ -> if (m.name == "getInventory") shelfInv else null } as BlockState
            val neighborData = proxy<Powerable> { m, _ -> if (m == "isPowered") false else null }
            val neighbor = proxy<Block> { m, _ ->
                when (m) {
                    "getType" -> Material.OAK_SHELF
                    "getBlockData" -> neighborData
                    "getState" -> shelfHolder
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            val mainData = proxy<Directional> { m, _ -> if (m == "getFacing") BlockFace.NORTH else null }
            val mainBlock = proxy<Block> { m, a ->
                when (m) {
                    "getType" -> Material.OAK_SHELF
                    "getBlockData" -> mainData
                    "getState" -> shelfHolder
                    "getLocation" -> h.loc
                    "getRelative" -> neighbor
                    else -> null
                }
            }
            h.worldAndEntity.onShelfInteract(PlayerInteractEvent(player, Action.RIGHT_CLICK_BLOCK, null, mainBlock, BlockFace.NORTH, EquipmentSlot.HAND))
            val pending = h.core.pendingSides[alice]
            assertNotNull(pending)
            // Only the clicked shelf's 2 items are counted, not the unpowered neighbor.
            assertEquals(2, pending.ceiling[Material.DIAMOND_BLOCK])
        } finally {
            h.close()
        }
    }

    @Test
    fun `onContainerBreak authorizes non-Container BlockInventoryHolder contents`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val potInv = proxy<Inventory> { m, _ ->
                if (m == "getContents") arrayOf<ItemStack?>(FakeStack(Material.DIAMOND_BLOCK, 3)) else null
            }
            val potState = Proxy.newProxyInstance(
                org.bukkit.inventory.BlockInventoryHolder::class.java.classLoader,
                arrayOf(BlockState::class.java, org.bukkit.inventory.BlockInventoryHolder::class.java)
            ) { _, m, _ -> if (m.name == "getInventory") potInv else null } as BlockState
            val block = proxy<Block> { m, _ ->
                when (m) {
                    "getType" -> Material.DECORATED_POT
                    "getState" -> potState
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            h.worldAndEntity.onContainerBreak(org.bukkit.event.block.BlockBreakEvent(block, player))
            val match = h.core.dropRegistry.matchPickup(Material.DIAMOND_BLOCK, 3, h.loc)
            assertNotNull(match)
            assertEquals(0, match.excess)
        } finally {
            h.close()
        }
    }

    @Test
    fun `onBlockCook draws down tracked source and authorizes result`() {
        val h = Harness(tracked = setOf(Material.DIAMOND_BLOCK, Material.BEACON))
        try {
            val alice = UUID.randomUUID()
            val source = FakeStack(Material.DIAMOND_BLOCK, 1).also { h.ownership.setOwner(it, alice) }
            val result = FakeStack(Material.BEACON, 1)
            runBlocking { h.storage.setWorldStock(alice, Material.DIAMOND_BLOCK, 2) }
            val block = proxy<Block> { m, _ ->
                when (m) {
                    "getType" -> Material.CAMPFIRE
                    "getLocation" -> h.loc
                    else -> null
                }
            }
            h.worldAndEntity.onBlockCook(org.bukkit.event.block.BlockCookEvent(block, source, result))
            val match = h.core.dropRegistry.matchPickup(Material.BEACON, 1, h.loc)
            assertNotNull(match)
            assertEquals(0, match.excess)
            assertEquals(1, runBlocking { h.storage.adjustWorldStock(alice, Material.DIAMOND_BLOCK, 0) })
        } finally {
            h.close()
        }
    }

    @Test
    fun `hopper diagnostics report counters and BLOCK_SHULKERS only cancels containers`() {
        val h = Harness(
            tracked = setOf(Material.DIAMOND_BLOCK, Material.SHULKER_BOX),
            hopperMode = LedgerEventHandler.HopperMode.BLOCK_SHULKERS
        )
        try {
            val inv = proxy<Inventory> { m, _ -> if (m == "getType") InventoryType.CHEST else null }
            val listener = h.hopperAutomation.createModeListener()!!
            val method = listener.javaClass.getDeclaredMethod("onMove", org.bukkit.event.inventory.InventoryMoveItemEvent::class.java)
            method.isAccessible = true

            val loose = org.bukkit.event.inventory.InventoryMoveItemEvent(inv, FakeStack(Material.DIAMOND_BLOCK, 1), inv, true)
            method.invoke(listener, loose)
            assertFalse(loose.isCancelled, "Loose items must pass under BLOCK_SHULKERS")

            val box = org.bukkit.event.inventory.InventoryMoveItemEvent(inv, FakeStack(Material.SHULKER_BOX, 1), inv, true)
            method.invoke(listener, box)
            assertTrue(box.isCancelled, "Shulker boxes must be blocked under BLOCK_SHULKERS")

            val diag = h.hopperAutomation.diagnostics()
            assertEquals(LedgerEventHandler.HopperMode.BLOCK_SHULKERS, diag.mode)
            assertEquals(1L, diag.eventsBlocked)
        } finally {
            h.close()
        }
    }

    private fun groundItem(h: Harness, id: UUID, stack: ItemStack, valid: () -> Boolean = { true }): Item = proxy { m, _ ->
        when (m) {
            "getUniqueId" -> id
            "getItemStack" -> stack
            "getLocation" -> h.loc
            "getWorld" -> h.world
            "isValid" -> valid()
            "isDead" -> !valid()
            "getTicksLived" -> 100
            else -> null
        }
    }

    @Test
    fun `a stack picked up in several parts is not mistaken for a copy`() = runBlocking {
        val h = Harness()
        try {
            val (player, _) = h.fakePlayer(UUID.randomUUID(), "Alice")
            val id = UUID.randomUUID()
            // 64 on the ground: 10 fit, then 20. The event stack holds only what fits.
            for ((fits, left) in listOf(10 to 54, 20 to 34)) {
                val stack = FakeStack(Material.DIAMOND_BLOCK, fits)
                h.dropsAndPickups.onPickup(EntityPickupItemEvent(player, groundItem(h, id, stack), left))
                stack.amount = left
                h.backend.runAllLater()
            }
            assertTrue(h.core.dropRegistry.hasPartialState(id))
            val state = h.core.dropRegistry.recordPartialPickup(id, 34, 34, Material.DIAMOND_BLOCK, player.uniqueId)
            assertEquals(64, state.state.consumed.get())
            assertFalse(state.exceededInitial)
        } finally {
            h.close()
        }
    }

    private fun Harness.hopperTakes(id: UUID, stack: ItemStack, room: Boolean = true) {
        val item = groundItem(this, id, stack)
        val listener = hopperAutomation.createPartialPickupHook()
        val inv = proxy<Inventory> { m, _ -> if (m == "getType") InventoryType.HOPPER else null }
        listener.javaClass.getDeclaredMethod("onPickup", org.bukkit.event.inventory.InventoryPickupItemEvent::class.java)
            .also { it.isAccessible = true }
            .invoke(listener, org.bukkit.event.inventory.InventoryPickupItemEvent(inv, item))
        if (room) remove(item, org.bukkit.event.entity.EntityRemoveEvent.Cause.PICKUP)
        Thread.sleep(3)
    }

    private fun Harness.remove(item: Item, cause: org.bukkit.event.entity.EntityRemoveEvent.Cause) =
        dropsAndPickups.onItemDestroyed(org.bukkit.event.entity.EntityRemoveEvent(item, cause))

    private fun Harness.playerTakes(player: Player, id: UUID, amount: Int) {
        var there = true
        val item = groundItem(this, id, FakeStack(Material.DIAMOND_BLOCK, amount)) { there }
        dropsAndPickups.onPickup(EntityPickupItemEvent(player, item, 0))
        remove(item, org.bukkit.event.entity.EntityRemoveEvent.Cause.PICKUP)
        there = false
        backend.runAllLater()
        Thread.sleep(3)
    }

    private fun Harness.merge(source: UUID, amount: Int, target: UUID, onto: Int) = dropsAndPickups.onItemMerge(
        org.bukkit.event.entity.ItemMergeEvent(
            groundItem(this, source, FakeStack(Material.DIAMOND_BLOCK, amount)),
            groundItem(this, target, FakeStack(Material.DIAMOND_BLOCK, onto)),
        )
    )

    private fun Harness.collectAlerts() = mutableListOf<DupeAlert>().also { list -> engine.addAlertListener { list.add(it) } }

    @Test
    fun `a copy of a ground item is noticed when a hopper took one of the two`() = runBlocking {
        val h = Harness()
        try {
            val alerts = h.collectAlerts()
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")

            val hopperFirst = UUID.randomUUID()
            h.hopperTakes(hopperFirst, FakeStack(Material.DIAMOND_BLOCK, 5))
            assertTrue(alerts.isEmpty())
            h.playerTakes(player, hopperFirst, 5)
            assertEquals(0, h.storage.getBalance(alice, Material.DIAMOND_BLOCK), "a copy is not credited")

            val playerFirst = UUID.randomUUID()
            h.playerTakes(player, playerFirst, 4)
            assertEquals(4, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertTrue(alerts.isEmpty(), "one pickup by a player is not a hopper pickup as well")
            h.hopperTakes(playerFirst, FakeStack(Material.DIAMOND_BLOCK, 4))
            assertEquals(listOf("alerts.entity-dupe-world" to 4), alerts.map { it.messageKey to it.excess })
            assertEquals(UUID(0L, 0L), alerts.single().player, "nobody is blamed")
        } finally {
            h.close()
        }
    }

    @Test
    fun `a full hopper that keeps trying takes nothing`() = runBlocking {
        val h = Harness()
        try {
            val alerts = h.collectAlerts()
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val id = UUID.randomUUID()
            repeat(3) { h.hopperTakes(id, FakeStack(Material.DIAMOND_BLOCK, 5), room = false) }
            h.playerTakes(player, id, 5)
            assertEquals(5, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            h.hopperTakes(UUID.randomUUID(), FakeStack(Material.DIAMOND_BLOCK, 5))
            assertTrue(alerts.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `a copy that merges into another stack is still a copy`() = runBlocking {
        val h = Harness()
        try {
            val alerts = h.collectAlerts()
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val copied = UUID.randomUUID()
            h.playerTakes(player, copied, 6)
            assertEquals(6, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))

            // Through two stacks, so it has to be followed from one to the next.
            val middle = UUID.randomUUID()
            val last = UUID.randomUUID()
            h.merge(copied, 6, middle, 3)
            h.merge(middle, 9, last, 10)
            h.playerTakes(player, last, 19)
            assertEquals(6 + 13, h.storage.getBalance(alice, Material.DIAMOND_BLOCK), "only the honest part of the stack counts")

            val fresh = UUID.randomUUID()
            h.merge(copied, 6, fresh, 1)
            h.hopperTakes(fresh, FakeStack(Material.DIAMOND_BLOCK, 7))
            assertEquals(listOf(6), alerts.map { it.excess })
        } finally {
            h.close()
        }
    }

    @Test
    fun `honest stacks that merge are credited in full, and copies of them are noticed later`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val source = UUID.randomUUID()
            val target = UUID.randomUUID()
            h.merge(source, 5, target, 5)
            h.playerTakes(player, target, 10)
            assertEquals(10, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            h.playerTakes(player, source, 5)
            assertEquals(10, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
        } finally {
            h.close()
        }
    }

    @Test
    fun `items merging into a stack while part of it is picked up are not copies`() = runBlocking {
        val h = Harness()
        try {
            val (player, _) = h.fakePlayer(UUID.randomUUID(), "Alice")
            val id = UUID.randomUUID()
            val stack = FakeStack(Material.DIAMOND_BLOCK, 10)
            h.dropsAndPickups.onPickup(EntityPickupItemEvent(player, groundItem(h, id, stack), 20))
            fun merge(amount: Int) = h.core.dropRegistry.onItemMerge(UUID.randomUUID(), amount, false, id, 20, false)
            merge(8)
            stack.amount = 28
            h.backend.runAllLater()
            merge(4)
            val rest = h.core.dropRegistry.recordPartialPickup(id, 32, 32, Material.DIAMOND_BLOCK, player.uniqueId)
            assertEquals(42, rest.state.initialAmount)
            assertFalse(rest.exceededInitial)
        } finally {
            h.close()
        }
    }

    @Test
    fun `picking up items with a mark that is not trusted credits nothing`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val otherKey = OwnershipManager(h.plugin, primaryKey = h.ownerKey, signer = MarkSigner(listOf(ByteArray(32) { 9 })))
            val signedElsewhere = FakeStack(Material.DIAMOND_BLOCK, 5).also { otherKey.setOwner(it, alice) }
            val unsigned = FakeStack(Material.DIAMOND_BLOCK, 5, tags = mutableMapOf(h.ownerKey to alice.toString()))
            val forged = FakeStack(
                Material.DIAMOND_BLOCK, 5,
                tags = mutableMapOf(h.ownerKey to alice.toString(), OwnershipKeys.signatureKeyFor(h.ownerKey) to "bad:sig"),
            )
            for (stack in listOf(signedElsewhere, unsigned, forged)) {
                var onGround = true
                h.dropsAndPickups.onPickup(EntityPickupItemEvent(player, groundItem(h, UUID.randomUUID(), stack) { onGround }, 0))
                onGround = false
                h.backend.runAllLater()
                assertEquals(0, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
                assertNull(h.ownership.getOwner(stack), "the mark is left as it was")
            }
            var onGround = true
            h.dropsAndPickups.onPickup(
                EntityPickupItemEvent(player, groundItem(h, UUID.randomUUID(), FakeStack(Material.DIAMOND_BLOCK, 5)) { onGround }, 0)
            )
            onGround = false
            h.backend.runAllLater()
            assertEquals(5, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
        } finally {
            h.close()
        }
    }

    @Test
    fun `washing a dyed shulker box moves it to the plain colour on the record`() = runBlocking {
        val h = Harness(tracked = setOf(Material.SHULKER_BOX, Material.BLUE_SHULKER_BOX))
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val blue = FakeStack(Material.BLUE_SHULKER_BOX, 1).also { h.ownership.setOwner(it, alice) }
            slots[0] = blue
            h.storage.appendBuilt(alice, LedgerAction.PICKUP, Material.BLUE_SHULKER_BOX, 1, LedgerMetadata())
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            val block = proxy<Block> { m, _ -> if (m == "getLocation") h.loc else null }
            h.worldAndEntity.onShulkerWash(
                org.bukkit.event.block.CauldronLevelChangeEvent(
                    block, player, org.bukkit.event.block.CauldronLevelChangeEvent.ChangeReason.SHULKER_WASH, proxy { _, _ -> null }
                )
            )
            slots[0] = FakeStack(Material.SHULKER_BOX, 1, tags = blue.tags.toMutableMap())
            h.backend.runAllLater()
            assertEquals(0, h.storage.getBalance(alice, Material.BLUE_SHULKER_BOX))
            assertEquals(1, h.storage.getBalance(alice, Material.SHULKER_BOX))
            assertTrue(h.deficits.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `a hopper or mob taking part of a stack leaves the rest open for pickup`() {
        val h = Harness()
        try {
            val id = UUID.randomUUID()
            var onGround = true
            val item = groundItem(h, id, FakeStack(Material.DIAMOND_BLOCK, 20)) { onGround }
            h.core.dropRegistry.recordPartialPickup(id, 64, 10, Material.DIAMOND_BLOCK, UUID.randomUUID())

            h.core.settlePartialRemnant(item)
            h.backend.runAllLater()
            assertTrue(h.core.dropRegistry.hasPartialState(id), "still lying there")

            onGround = false
            h.core.settlePartialRemnant(item)
            h.backend.runAllLater()
            assertFalse(h.core.dropRegistry.hasPartialState(id), "used up")
        } finally {
            h.close()
        }
    }

    @Test
    fun `quitting before a put is verified still settles it once`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            slots[0] = FakeStack(Material.DIAMOND_BLOCK, 1)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            var accepted = true
            var confirmed = 0
            fun put() = h.core.sideDiffCoordinator.scheduleVerifiedPut(
                player, setOf(Material.DIAMOND_BLOCK), targetLocation = h.loc,
                verify = { accepted }, onConfirmed = { _, _, _ -> confirmed++ }
            )
            put()
            assertTrue(h.settle.isSettling(alice))
            h.core.sideDiffCoordinator.flushAll(player, fromQuit = true)
            assertEquals(1, confirmed)
            assertFalse(h.settle.isSettling(alice))
            h.backend.runAllLater()
            assertEquals(1, confirmed)
            assertFalse(h.settle.isSettling(alice))

            accepted = false
            put()
            h.core.sideDiffCoordinator.flushAll(player, fromQuit = true)
            assertEquals(1, confirmed)
            assertFalse(h.settle.isSettling(alice))
        } finally {
            h.close()
        }
    }

    @Test
    fun `dying in the tick a block was placed ends only that placement`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val held = FakeStack(Material.DIAMOND_BLOCK, 2)
            h.ownership.setOwner(held, alice)
            slots[0] = held
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            val block = proxy<org.bukkit.block.Block> { m, _ -> if (m == "getLocation") h.loc else null }
            h.worldAndEntity.onBlockPlace(
                org.bukkit.event.block.BlockPlaceEvent(
                    block, proxy { _, _ -> null }, block, held, player, true, EquipmentSlot.HAND
                )
            )
            held.amount = 1
            h.core.flushAllPending(player, fromQuit = false)
            assertEquals(-1, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))

            h.settle.begin(alice)
            h.backend.runAllLater()
            assertTrue(h.settle.isSettling(alice), "another movement still being written must keep its place")
            h.settle.end(alice)
            assertFalse(h.settle.isSettling(alice))
        } finally {
            h.close()
        }
    }

    @Test
    fun `taking someone else's items marks those and not the unmarked ones already carried`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val bob = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            slots[0] = FakeStack(Material.DIAMOND_BLOCK, 3)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            h.core.scheduleSideDiff(player, setOf(Material.DIAMOND_BLOCK), "SHELF", h.loc, mapOf(Material.DIAMOND_BLOCK to 3), isEntity = false)
            slots[1] = FakeStack(Material.DIAMOND_BLOCK, 3).also { h.ownership.setOwner(it, bob) }
            h.backend.runAllLater()
            assertNull(h.ownership.getOwner(slots[0]!!))
            assertEquals(alice, h.ownership.getOwner(slots[1]!!))
            assertEquals(3, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertEquals(bob, h.storage.getPlayerEntries(alice).first().metadata.relatedPlayer)
        } finally {
            h.close()
        }
    }

    @Test
    fun `items with someone else's mark cost their holder nothing when they leave`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val (player, _) = h.fakePlayer(alice, "Alice")
            val apple = FakeStack(Material.ENCHANTED_GOLDEN_APPLE, 1).also { h.ownership.setOwner(it, UUID.randomUUID()) }
            h.dropsAndPickups.onConsume(PlayerItemConsumeEvent(player, apple, EquipmentSlot.HAND))
            val thrown = groundItem(h, UUID.randomUUID(), apple)
            h.dropsAndPickups.onDrop(org.bukkit.event.player.PlayerDropItemEvent(player, thrown))
            assertEquals(0, h.storage.getBalance(alice, Material.ENCHANTED_GOLDEN_APPLE))
        } finally {
            h.close()
        }
    }

    @Test
    fun `a full inventory still takes the mark onto a stack of the player's own`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = Array<ItemStack?>(41) { FakeStack(Material.STONE, 64) }
            slots[3] = FakeStack(Material.DIAMOND_BLOCK, 60).also { h.ownership.setOwner(it, alice) }
            slots[4] = FakeStack(Material.DIAMOND_BLOCK, 10)
            val (player, _) = h.fakePlayer(alice, "Alice", slots)
            assertEquals(4, h.core.retagTaken(player, Material.DIAMOND_BLOCK, 5).retagged)
            assertEquals(64, slots[3]!!.amount)
            assertEquals(6, slots[4]!!.amount)
        } finally {
            h.close()
        }
    }
}
