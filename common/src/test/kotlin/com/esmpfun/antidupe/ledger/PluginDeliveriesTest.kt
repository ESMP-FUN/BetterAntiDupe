package com.esmpfun.antidupe.ledger

import com.badbones69.crazycrates.paper.api.events.PlayerPrizeEvent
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
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.inventory.InventoryType
import org.bukkit.event.player.PlayerCommandPreprocessEvent
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Logger
import su.nightexpress.excellentcrates.api.event.CrateObtainRewardEvent
import su.nightexpress.excellentcrates.api.event.CrateOpenEvent
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PluginDeliveriesTest {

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
        var bundleItems: MutableList<ItemStack>? = null,
    ) : ItemStack() {
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun getMaxStackSize(): Int = maxStack
        override fun hasItemMeta(): Boolean = tags.isNotEmpty() || bundleItems != null
        override fun clone(): FakeStack = FakeStack(mat, count, maxStack, tags.toMutableMap(), bundleItems?.map { it.clone() }?.toMutableList())
        override fun isSimilar(stack: ItemStack?): Boolean = stack is FakeStack && stack.mat == mat && stack.tags == tags
        override fun equals(other: Any?): Boolean = other is FakeStack && other.mat == mat && other.count == count && other.tags == tags && other.bundleItems == bundleItems
        override fun hashCode(): Int = 31 * (31 * mat.hashCode() + count) + tags.hashCode()
        override fun getItemMeta(): ItemMeta {
            val data = tags.toMutableMap()
            var bundle = bundleItems?.map { it.clone() }?.toMutableList()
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
            return if (bundle != null) {
                proxy<BundleMeta> { m, a ->
                    when (m) {
                        "getPersistentDataContainer" -> pdc
                        "getItems" -> bundle!!.toList()
                        "setItems" -> {
                            @Suppress("UNCHECKED_CAST")
                            bundle = (a[0] as List<ItemStack>).map { it.clone() }.toMutableList()
                            null
                        }
                        else -> null
                    }
                }
            } else {
                proxy { m, _ -> if (m == "getPersistentDataContainer") pdc else null }
            }
        }
        override fun setItemMeta(meta: ItemMeta?): Boolean {
            tags.clear()
            meta?.persistentDataContainer?.let { pdc ->
                for (k in pdc.keys) pdc.get(k, PersistentDataType.STRING)?.let { tags[k] = it }
            }
            if (meta is BundleMeta) bundleItems = meta.items.map { it.clone() }.toMutableList()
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
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {}
        override fun scheduleAsync(plugin: Plugin, task: Runnable) { task.run() }
        fun runNext() {
            if (pendingLater.isNotEmpty()) pendingLater.removeAt(0).run()
        }
    }

    @Test
    fun `non-delivery commands are ignored and cannot start or extend a watch`() {
        val logger = Logger.getAnonymousLogger()
        val server = proxy<Server> { m, _ -> if (m == "getOnlinePlayers") emptyList<Player>() else null }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "isEnabled" -> true
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        }
        val world = proxy<World> { m, _ -> if (m == "getName") "world" else null }
        val loc = Location(world, 0.0, 64.0, 0.0)
        val backend = ManualBackend()
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = MemoryLedgerStorage(logger)
            val ownership = OwnershipManager(plugin, primaryKey = NamespacedKey("betterantidupe", "adp_owner"))
            val deliveries = PluginDeliveries(plugin, storage, ownership, setOf(Material.DIAMOND_BLOCK), SettleTracker(), scope, scheduler, logger, null)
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
            val inv = proxy<PlayerInventory> { m, _ ->
                when (m) {
                    "getSize" -> 41
                    "getContents" -> arrayOfNulls<ItemStack>(41)
                    "getStorageContents" -> arrayOfNulls<ItemStack>(36)
                    else -> null
                }
            }
            val player = proxy<Player> { m, _ ->
                when (m) {
                    "getUniqueId" -> UUID.randomUUID()
                    "getName" -> "Alice"
                    "getGameMode" -> GameMode.SURVIVAL
                    "isOnline" -> true
                    "getServer" -> server
                    "getLocation" -> loc
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> FakeStack(Material.AIR, 0)
                    else -> null
                }
            }

            deliveries.onCommand(PlayerCommandPreprocessEvent(player, "/help"))
            deliveries.onCommand(PlayerCommandPreprocessEvent(player, "/msg Bob hi"))
            deliveries.onCommand(PlayerCommandPreprocessEvent(player, "/adp status"))
            assertTrue(backend.pendingLater.isEmpty())

            deliveries.onCommand(PlayerCommandPreprocessEvent(player, "/ah"))
            assertEquals(1, backend.pendingLater.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `DeliveryWatchPolicy merges baselines upward and lowers them without ever raising one`() {
        val merged = DeliveryWatchPolicy.mergeBaselineUpward(
            mapOf("a" to 2, "b" to 5),
            mapOf("a" to 4, "b" to 3, "c" to 1),
        )
        assertEquals(mapOf("a" to 4, "b" to 5, "c" to 1), merged)
        val lowered = DeliveryWatchPolicy.lowerBaseline(
            mapOf("a" to 2, "b" to 5, "gone" to 3),
            mapOf("a" to 4, "b" to 3, "c" to 1),
        )
        assertEquals(mapOf("a" to 2, "b" to 3), lowered)
    }

    @Test
    fun `oversized split claim updates the split slot and accounts nested items`() {
        val logger = Logger.getAnonymousLogger()
        val server = proxy<Server> { m, _ -> if (m == "getOnlinePlayers") emptyList<Player>() else null }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "isEnabled" -> true
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        }
        val world = proxy<World> { m, _ -> if (m == "getName") "world" else null }
        val loc = Location(world, 0.0, 64.0, 0.0)
        val backend = ManualBackend()
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val storage = MemoryLedgerStorage(logger)
            val ownership = OwnershipManager(plugin, primaryKey = NamespacedKey("betterantidupe", "adp_owner"))
            val deliveries = PluginDeliveries(plugin, storage, ownership, setOf(Material.DIAMOND_BLOCK), SettleTracker(), scope, scheduler, logger, null)
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(36)
            val existingOwn = FakeStack(Material.DIAMOND_BLOCK, 10)
            ownership.setOwner(existingOwn, alice)
            slots[0] = existingOwn
            val unmarked = FakeStack(Material.DIAMOND_BLOCK, 5)
            slots[1] = unmarked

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
                    "getStorageContents" -> slots
                    "getItem" -> slots[a[0] as Int]
                    "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
                    "firstEmpty" -> slots.indexOfFirst { it == null || it.type.isAir }
                    else -> null
                }
            }
            val player = proxy<Player> { m, _ ->
                when (m) {
                    "getUniqueId" -> alice
                    "getName" -> "Alice"
                    "getGameMode" -> GameMode.SURVIVAL
                    "isOnline" -> true
                    "getServer" -> server
                    "getLocation" -> loc
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> FakeStack(Material.AIR, 0)
                    else -> null
                }
            }
            // Start /ah watch with 10 own + 5 unmarked -> then add 2 more unmarked so allowed = 2.
            deliveries.onCommand(PlayerCommandPreprocessEvent(player, "/ah"))
            slots[1] = FakeStack(Material.DIAMOND_BLOCK, 7)
            backend.runNext()

            // Remainder (5) stays unmarked in slot 1; split (2) was claimed and merged into slot 0 (10 -> 12).
            assertEquals(12, slots[0]?.amount)
            assertEquals(alice, ownership.getOwner(slots[0]!!))
            assertEquals(5, slots[1]?.amount)
            assertEquals(null, ownership.getOwner(slots[1]!!))
            assertEquals(null, slots[2])
        } finally {
            scope.cancel()
        }
    }

    /** A player with an inventory, and the listener for one hooked plugin's events. */
    private class HookedShop(pluginName: String) {
        val logger: Logger = Logger.getAnonymousLogger()
        val alice: UUID = UUID.randomUUID()
        val bob: UUID = UUID.randomUUID()
        val slots = arrayOfNulls<ItemStack>(36)
        val backend = ManualBackend()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val storage = MemoryLedgerStorage(logger)
        private val executors = HashMap<Class<*>, EventExecutor>()
        private val manager: PluginManager = proxy<PluginManager> { m, a ->
            when (m) {
                "registerEvent" -> { executors[a[0] as Class<*>] = a[3] as EventExecutor; null }
                "getPlugins" -> arrayOf(plugin(pluginName))
                else -> null
            }
        }
        private val server: Server = proxy<Server> { m, _ ->
            when (m) {
                "getOnlinePlayers" -> emptyList<Player>()
                "getPluginManager" -> manager
                else -> null
            }
        }
        private fun plugin(name: String): Plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "isEnabled" -> true
                "getName" -> name
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        }
        private val own = plugin("BetterAntiDupe")
        val ownership = OwnershipManager(own, primaryKey = NamespacedKey("betterantidupe", "adp_owner"))
        val deliveries = PluginDeliveries(
            own, storage, ownership, setOf(Material.DIAMOND_BLOCK), SettleTracker(), scope,
            PlatformScheduler(own, backend, logger), logger, null,
        )
        private val world = proxy<World> { m, _ -> if (m == "getName") "world" else null }
        private val top = proxy<Inventory> { m, _ ->
            when (m) {
                "getType" -> InventoryType.CRAFTING
                "getSize" -> 5
                "getContents" -> arrayOfNulls<ItemStack>(5)
                else -> null
            }
        }
        private val view = proxy<InventoryView> { m, _ -> if (m == "getTopInventory") top else null }
        private val inv = proxy<PlayerInventory> { m, a ->
            when (m) {
                "getSize" -> slots.size
                "getContents", "getStorageContents" -> slots.clone()
                "getItem" -> slots[a[0] as Int]
                "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
                "firstEmpty" -> slots.indexOfFirst { it == null || it.type.isAir }
                else -> null
            }
        }
        val player = proxy<Player> { m, _ ->
            when (m) {
                "getUniqueId" -> alice
                "getName" -> "Alice"
                "getGameMode" -> GameMode.SURVIVAL
                "isOnline" -> true
                "getServer" -> server
                "getLocation" -> Location(world, 0.0, 64.0, 0.0)
                "getInventory" -> inv
                "getOpenInventory" -> view
                "getItemOnCursor" -> FakeStack(Material.AIR, 0)
                else -> null
            }
        }

        init { deliveries.hookRunningPlugins() }

        fun fire(event: Event) = executors.getValue(event.javaClass).execute(deliveries, event)
        fun blocks(count: Int, owner: UUID? = null) = FakeStack(Material.DIAMOND_BLOCK, count).also { if (owner != null) ownership.setOwner(it, owner) }
        fun held(owner: UUID?): Int = slots.filterNotNull().filter { ownership.getOwner(it) == owner }.sumOf { it.amount }
        fun recorded(): Long = runBlocking { storage.getBalance(alice, Material.DIAMOND_BLOCK).toLong() }
        fun scan() = repeat(3) { backend.runNext() }
    }

    @Test
    fun `a prize announced before it is handed over does not credit copies already carried`() {
        val shop = HookedShop("CrazyCrates")
        try {
            shop.slots[0] = shop.blocks(30)
            shop.slots[1] = shop.blocks(20, shop.bob)
            shop.fire(PlayerPrizeEvent(shop.player))
            shop.slots[2] = shop.blocks(3)
            shop.scan()

            assertEquals(3L, shop.recorded())
            assertEquals(3, shop.held(shop.alice))
            assertEquals(30, shop.held(null))
            assertEquals(20, shop.held(shop.bob))
        } finally {
            shop.scope.cancel()
        }
    }

    @Test
    fun `a reward handed over before its event is credited from the count taken at the opening`() {
        val shop = HookedShop("ExcellentCrates")
        try {
            shop.slots[0] = shop.blocks(30)
            shop.fire(CrateOpenEvent(shop.player))
            shop.slots[2] = shop.blocks(3)
            shop.fire(CrateObtainRewardEvent(shop.player))
            shop.scan()

            assertEquals(3L, shop.recorded())
            assertEquals(30, shop.held(null))
        } finally {
            shop.scope.cancel()
        }
    }

    @Test
    fun `items sold during a watch make room for the same items coming back`() {
        val shop = HookedShop("CrazyCrates")
        try {
            shop.slots[0] = shop.blocks(10)
            shop.deliveries.onCommand(PlayerCommandPreprocessEvent(shop.player, "/ah"))
            shop.slots[0] = null
            shop.fire(PlayerPrizeEvent(shop.player))
            // A command typed before the next scan must not count what arrived as already held.
            shop.slots[0] = shop.blocks(10)
            shop.deliveries.onCommand(PlayerCommandPreprocessEvent(shop.player, "/ah"))
            shop.scan()

            assertEquals(10L, shop.recorded())
            assertEquals(10, shop.held(shop.alice))
        } finally {
            shop.scope.cancel()
        }
    }

    @Test
    fun `DeliveryConfig filters commands and plugins and formats structured attribution`() {
        val allowCfg = PluginDeliveries.DeliveryConfig(
            commandMode = PluginDeliveries.CommandMode.ALLOWLIST,
            commandList = setOf("/ah", "shop"),
            trustedPlugins = setOf("zAuctionHouse"),
            ignoredPlugins = setOf("IgnoredPlugin")
        )
        assertTrue(allowCfg.isCommandAllowed("/ah"))
        assertTrue(allowCfg.isCommandAllowed("shop"))
        assertTrue(allowCfg.isCommandAllowed("/shopplugin:shop"))
        assertFalse(PluginDeliveries.DeliveryConfig().isCommandAllowed("/minecraft:help"))
        assertFalse(allowCfg.isCommandAllowed("kit"))
        assertTrue(allowCfg.isPluginAllowed("zAuctionHouse"))
        assertFalse(allowCfg.isPluginAllowed("IgnoredPlugin"))
        assertFalse(allowCfg.isPluginAllowed("OtherShop"))

        val allCfg = PluginDeliveries.DeliveryConfig(commandMode = PluginDeliveries.CommandMode.ALL)
        assertTrue(allCfg.isCommandAllowed("help"))
        assertEquals("CLAIM:[command=/ah,trigger=command]", PluginDeliveries.formatAttribution("CLAIM:", "command /ah"))
        assertEquals("CLAIM:[plugin=ShopGUIPlus,trigger=menu]", PluginDeliveries.formatAttribution("CLAIM:", "menu of ShopGUIPlus"))
        assertEquals("CLAIM:[plugin=CrazyCrates,trigger=event]", PluginDeliveries.formatAttribution("CLAIM:", "CrazyCrates"))
    }

    @Test
    fun `items back from a grave are credited only when the death took them off the record`() = runBlocking {
        val logger = Logger.getAnonymousLogger()
        val plugin = proxy<Plugin> { m, _ -> if (m == "isEnabled") true else null }
        val block = Material.DIAMOND_BLOCK
        val storage = MemoryLedgerStorage(logger)
        val stock = WorldStock(storage, { 1 }, logger) { _, _, _, _, _ -> }.also { it.ready = true }
        val scope = CoroutineScope(Dispatchers.Unconfined + SupervisorJob())
        try {
            val deliveries = PluginDeliveries(
                plugin, storage, OwnershipManager(plugin), setOf(block), SettleTracker(), scope,
                PlatformScheduler(plugin, ManualBackend(), logger), logger, stock
            )
            // The grave plugin was first, so the 3 blocks never left the record.
            val kept = UUID.randomUUID()
            storage.appendBuilt(kept, LedgerAction.PICKUP, block, 3, LedgerMetadata())
            storage.adjustWorldStock(kept, block, 3)
            deliveries.creditReturn(stock, kept, block, back = 3, held = 3, meta = LedgerMetadata())
            assertEquals(3, storage.getBalance(kept, block))
            assertEquals(0, storage.adjustWorldStock(kept, block, 0))

            // Here the death was recorded first.
            val debited = UUID.randomUUID()
            storage.adjustWorldStock(debited, block, 3)
            deliveries.creditReturn(stock, debited, block, back = 2, held = 2, meta = LedgerMetadata())
            deliveries.creditReturn(stock, debited, block, back = 1, held = 3, meta = LedgerMetadata())
            assertEquals(3, storage.getBalance(debited, block))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `a sale by an offline seller only takes what they were not carrying and never their stored items`() = runBlocking {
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
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val block = Material.DIAMOND_BLOCK
            val storage = MemoryLedgerStorage(logger)
            val stock = WorldStock(storage, { 1 }, logger) { _, _, _, _, _ -> }.also { it.ready = true }
            val ownership = OwnershipManager(plugin, primaryKey = NamespacedKey("betterantidupe", "adp_owner"))
            val deliveries = PluginDeliveries(
                plugin, storage, ownership, setOf(block), SettleTracker(), scope,
                PlatformScheduler(plugin, ManualBackend(), logger), logger, stock
            )
            val seller = UUID.randomUUID()
            storage.appendBuilt(seller, LedgerAction.PICKUP, block, 10, LedgerMetadata())
            storage.adjustWorldStock(seller, block, 20)

            // Not seen since the server started: what they carry is unknown, so nothing changes.
            deliveries.debitPreviousHolder(seller, block, 5, LedgerMetadata())
            assertEquals(10, storage.getBalance(seller, block))

            val carried = FakeStack(block, 7).also { ownership.setOwner(it, seller) }
            val slots = arrayOf<ItemStack?>(carried)
            val inv = proxy<PlayerInventory> { m, a ->
                when (m) {
                    "getSize" -> slots.size
                    "getContents" -> slots
                    "getItem" -> slots[a[0] as Int]
                    else -> null
                }
            }
            val top = proxy<Inventory> { m, _ ->
                when (m) {
                    "getType" -> InventoryType.CRAFTING
                    "getSize" -> 0
                    "getContents" -> emptyArray<ItemStack?>()
                    else -> null
                }
            }
            val view = proxy<InventoryView> { m, _ -> if (m == "getTopInventory") top else null }
            val player = proxy<Player> { m, _ ->
                when (m) {
                    "getUniqueId" -> seller
                    "getName" -> "Seller"
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> FakeStack(Material.AIR, 0)
                    else -> null
                }
            }
            deliveries.onQuit(org.bukkit.event.player.PlayerQuitEvent(player, null as String?))
            deliveries.debitPreviousHolder(seller, block, 5, LedgerMetadata())
            assertEquals(7, storage.getBalance(seller, block), "10 on record, 7 carried: 3 of the 5 sold were on it")
            assertEquals(20, storage.adjustWorldStock(seller, block, 0))
        } finally {
            scope.cancel()
        }
    }
}
