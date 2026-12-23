package com.esmpfun.antidupe.integration

import com.esmpfun.antidupe.api.BetterAntiDupeApi
import com.esmpfun.antidupe.api.event.DupeAlertEvent
import com.esmpfun.antidupe.api.event.DupeBlockedEvent
import com.esmpfun.antidupe.api.event.DupeRemovalEvent
import com.esmpfun.antidupe.api.model.AlertKind
import com.esmpfun.antidupe.api.model.MarkState
import com.esmpfun.antidupe.api.model.Protection
import com.esmpfun.antidupe.api.model.Severity as ApiSeverity
import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.LedgerAction
import com.esmpfun.antidupe.ledger.LedgerMetadata
import com.esmpfun.antidupe.ledger.MemoryLedgerStorage
import com.esmpfun.antidupe.ledger.OwnershipManager
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.EventPriority
import org.bukkit.event.HandlerList
import org.bukkit.event.Listener
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.EventExecutor
import org.bukkit.plugin.Plugin
import org.bukkit.plugin.PluginManager
import java.io.File
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Logger
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ApiContractTest {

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

    private class ImmediateBackend : PlatformScheduler.Backend {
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

    private fun fakePlayer(id: UUID, name: String, slots: Array<ItemStack?> = emptyArray()): Player {
        val emptyInv = proxy<PlayerInventory> { m, a ->
            when (m) {
                "getContents" -> slots
                "getStorageContents" -> slots
                "getArmorContents" -> emptyArray<ItemStack?>()
                "getExtraContents" -> emptyArray<ItemStack?>()
                "getSize" -> slots.size
                "getItem" -> slots.getOrNull(a[0] as Int)
                "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
                "firstEmpty" -> slots.indexOfFirst { it == null }
                "iterator" -> slots.iterator()
                else -> null
            }
        }
        val emptyTop = proxy<Inventory> { m, _ ->
            when (m) {
                "getContents" -> emptyArray<ItemStack?>()
                "getSize" -> 0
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
        return proxy { m, _ ->
            when (m) {
                "getUniqueId" -> id
                "getName" -> name
                "isOnline" -> true
                "isValid" -> true
                "getGameMode" -> GameMode.SURVIVAL
                "getInventory" -> emptyInv
                "getOpenInventory" -> view
                "getItemOnCursor" -> emptyCursor
                "getLocation" -> Location(null, 1.0, 64.0, 2.0)
                else -> null
            }
        }
    }

    private fun fakeMarkedStack(mat: Material, amount: Int): ItemStack {
        val tags = mutableMapOf<NamespacedKey, String>()
        return object : ItemStack() {
            override fun getType(): Material = mat
            override fun getAmount(): Int = amount
            override fun hasItemMeta(): Boolean = tags.isNotEmpty()
            override fun clone(): ItemStack = this
            override fun getItemMeta(): ItemMeta {
                val snap = tags.toMutableMap()
                val pdc = proxy<PersistentDataContainer> { m, a ->
                    when (m) {
                        "get" -> snap[a[0] as NamespacedKey]
                        "set" -> { snap[a[0] as NamespacedKey] = a[2] as String; null }
                        "remove" -> { snap.remove(a[0] as NamespacedKey); null }
                        "getKeys" -> snap.keys
                        "has" -> snap.containsKey(a[0] as NamespacedKey)
                        else -> null
                    }
                }
                return proxy { m, _ -> if (m == "getPersistentDataContainer") pdc else null }
            }
            override fun setItemMeta(meta: ItemMeta?): Boolean {
                tags.clear()
                meta?.persistentDataContainer?.let { pdc ->
                    for (k in pdc.keys) pdc.get(k, PersistentDataType.STRING)?.let { tags[k] = it }
                }
                return true
            }
        }
    }

    private val online = CopyOnWriteArrayList<Player>()
    private lateinit var storage: MemoryLedgerStorage

    private fun withCoc(cooldownMs: Long = 60_000L, clearCallerSet: Boolean = true, block: suspend (ApiImplementation, ChainOfCustody, Player, CopyOnWriteArrayList<DupeAlert>) -> Unit) = runBlocking {
        val dir: File = createTempDirectory("adp-api-test").toFile()
        val logger = Logger.getLogger("ApiContractTest")
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val server = proxy<Server> { m, a ->
            when (m) {
                "getOnlinePlayers" -> emptyList<Player>()
                "getPlayer" -> online.firstOrNull { it.uniqueId == a[0] }
                "getLogger" -> logger
                else -> null
            }
        }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getDataFolder" -> dir
                "getLogger" -> logger
                "getName" -> "BetterAntiDupe"
                "isEnabled" -> true
                "getServer" -> server
                else -> null
            }
        }
        val scheduler = PlatformScheduler(plugin, ImmediateBackend(), logger)
        storage = MemoryLedgerStorage(logger)
        val tracked = mutableSetOf(Material.DIAMOND_BLOCK, Material.BEACON)
        val coc = ChainOfCustody.initialize(
            plugin = plugin,
            scope = scope,
            scheduler = scheduler,
            ledgerStorage = storage,
            trackedMaterials = tracked,
            tmarLimits = emptyMap(),
            witnessRadius = 48.0,
            verifiedThreshold = 3,
            suspiciousSoloRatio = 0.8,
            reconciliationCooldownMs = cooldownMs,
            alertThresholds = mapOf(Material.DIAMOND_BLOCK to 1),
            defaultAlertThreshold = 1,
            sensitivity = 50,
            logger = logger,
            startImmediately = false
        )
        // Mutating caller's set after initialize must not affect ChainOfCustody.
        if (clearCallerSet) tracked.clear()
        val alerts = CopyOnWriteArrayList<DupeAlert>()
        coc.onDupeAlert { alerts.add(it) }
        val api = ApiImplementation({ coc }, { "5.0.0" }, scope)
        val player = fakePlayer(UUID.fromString("00000000-0000-0000-0000-000000000abc"), "Alice")
        storage.appendBuilt(player.uniqueId, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 5, LedgerMetadata())
        try {
            block(api, coc, player, alerts)
        } finally {
            scope.cancel()
            coc.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `trackedMaterials and balances return unmodifiable snapshots`() = withCoc { api, _, player, _ ->
        assertEquals(BetterAntiDupeApi.API_LEVEL, api.apiLevel())
        assertTrue(api.apiLevel() >= 4)
        assertTrue(api.supports(BetterAntiDupeApi.API_LEVEL_1))
        assertTrue(api.supports(BetterAntiDupeApi.API_LEVEL_4))
        assertFalse(api.supports(BetterAntiDupeApi.API_LEVEL_4 + 1))

        val materials = api.trackedMaterials()
        assertTrue(Material.DIAMOND_BLOCK in materials)
        assertFailsWith<UnsupportedOperationException> {
            (materials as MutableSet<Material>).clear()
        }

        val balances = api.balances(player.uniqueId).get()
        assertEquals(5, balances[Material.DIAMOND_BLOCK])
        assertFailsWith<UnsupportedOperationException> {
            (balances as MutableMap<Material, Int>).clear()
        }
    }

    @Test
    fun `check respects cooldown while inspect is read-only and ignores cooldown`() = withCoc(cooldownMs = 60_000L) { api, _, player, alerts ->
        val firstCheck = api.check(player).get()
        assertFalse(firstCheck.skipped())

        val secondCheck = api.check(player).get()
        assertTrue(secondCheck.skipped())

        val inspect = api.inspect(player).get()
        assertFalse(inspect.skipped())
        assertTrue(alerts.isEmpty())
    }

    @Test
    fun `close prevents further API work and returns offline defaults`() = withCoc { api, _, player, _ ->
        assertTrue(api.isTracking())
        api.close()
        assertFalse(api.isTracking())
        assertTrue(api.trackedMaterials().isEmpty())
        assertEquals(0, api.balance(player.uniqueId, Material.DIAMOND_BLOCK).get())
        assertTrue(api.balances(player.uniqueId).get().isEmpty())
        assertTrue(api.check(player).get().skipped())
        assertTrue(api.inspect(player).get().skipped())
    }

    @Test
    fun `events clone location and reject null required parameters`() {
        val loc = Location(null, 1.0, 64.0, 2.0)
        val blocked = DupeBlockedEvent(Protection.TNT_DUPER, null, loc)
        loc.x = 999.0
        assertEquals(1.0, blocked.location.x)

        assertFailsWith<NullPointerException> {
            DupeBlockedEvent(null!!, null, loc)
        }
        assertFailsWith<NullPointerException> {
            DupeAlertEvent(null!!, "Alice", Material.DIAMOND_BLOCK, AlertKind.CARRYING_EXTRA, ApiSeverity.HIGH, 1, "d", false)
        }
        val player = fakePlayer(UUID.randomUUID(), "Bob")
        assertFailsWith<NullPointerException> {
            DupeRemovalEvent(player, null!!, 1, ApiSeverity.HIGH)
        }
    }

    @Test
    fun `alertAllowed allows alerts when listener dispatch throws IllegalStateException or runs on primary thread`() {
        val alert = DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = UUID.randomUUID(),
            playerName = "Carol",
            material = Material.DIAMOND_BLOCK,
            details = "test",
            severity = Severity.HIGH,
            timestamp = System.currentTimeMillis()
        )
        // With no listeners registered, always returns true.
        assertTrue(ApiEvents.alertAllowed(alert))

        // Install a temporary Bukkit.server if none is set yet so we can register a dummy listener.
        val serverField = Bukkit::class.java.getDeclaredField("server").apply { isAccessible = true }
        val prevServer = serverField.get(null)
        val dummyListener = object : Listener {}
        val dummyPlugin = proxy<Plugin> { m, _ -> if (m == "getName") "Dummy" else null }
        val pm = proxy<PluginManager> { m, _ ->
            when (m) {
                "callEvent" -> throw IllegalStateException("may only be triggered asynchronously")
                else -> null
            }
        }
        val server = proxy<Server> { m, _ ->
            when (m) {
                "getPluginManager" -> pm
                "isPrimaryThread" -> false
                "getLogger" -> Logger.getLogger("ApiContractTest")
                "getVersion" -> "test"
                "getName" -> "test"
                "getBukkitVersion" -> "test"
                else -> null
            }
        }
        val registered = org.bukkit.plugin.RegisteredListener(
            dummyListener,
            EventExecutor { _, _: Event -> },
            EventPriority.NORMAL,
            dummyPlugin,
            false
        )
        try {
            serverField.set(null, server)
            DupeAlertEvent.getHandlerList().register(registered)
            assertTrue(ApiEvents.alertAllowed(alert))
        } finally {
            DupeAlertEvent.getHandlerList().unregister(dummyListener)
            serverField.set(null, prevServer)
        }
    }

    @Test
    fun `degraded mode strips configured owner and signature keys while reporting no mark`() {
        val primary = NamespacedKey("customns", "owner_tag")
        val primarySig = NamespacedKey("customns", "owner_tag_sig")
        val legacy = NamespacedKey("oldns", "adp_owner")
        val legacySig = NamespacedKey("oldns", "adp_owner_sig")
        val tags = mutableMapOf(
            primary to UUID.randomUUID().toString(),
            primarySig to "sig1",
            legacy to UUID.randomUUID().toString(),
            legacySig to "sig2"
        )
        val stack = object : ItemStack() {
            override fun getType(): Material = Material.DIAMOND_BLOCK
            override fun getAmount(): Int = 1
            override fun hasItemMeta(): Boolean = tags.isNotEmpty()
            override fun getItemMeta(): ItemMeta {
                val snapshot = tags.toMutableMap()
                val pdc = proxy<PersistentDataContainer> { m, a ->
                    when (m) {
                        "get" -> snapshot[a[0] as NamespacedKey]
                        "set" -> { snapshot[a[0] as NamespacedKey] = a[2] as String; null }
                        "remove" -> { snapshot.remove(a[0] as NamespacedKey); null }
                        "getKeys" -> snapshot.keys
                        "has" -> snapshot.containsKey(a[0] as NamespacedKey)
                        else -> null
                    }
                }
                return proxy { m, _ -> if (m == "getPersistentDataContainer") pdc else null }
            }
            override fun setItemMeta(meta: ItemMeta?): Boolean {
                tags.clear()
                meta?.persistentDataContainer?.let { pdc ->
                    for (k in pdc.keys) pdc.get(k, PersistentDataType.STRING)?.let { tags[k] = it }
                }
                return true
            }
        }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getLogger" -> Logger.getLogger("ApiContractTest")
                "getName" -> "BetterAntiDupe"
                else -> null
            }
        }
        val fallback = OwnershipManager(plugin, primaryKey = primary, legacyKeys = listOf(legacy), signer = null, acceptUnsigned = false)
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val api = ApiImplementation({ null }, { "5.0.0" }, scope, fallbackOwnershipProvider = { fallback })
        try {
            assertFalse(api.isTracking())
            assertTrue(api.owner(stack).isEmpty)
            assertEquals(MarkState.NONE, api.state(stack))

            api.strip(stack)
            assertTrue(tags.isEmpty(), "Expected all configured owner/sig keys to be removed, found $tags")

            tags[primary] = UUID.randomUUID().toString()
            api.close()
            api.strip(stack)
            assertEquals(1, tags.size, "Closed API should not mutate stacks")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `recordGrant and recordRemoval validate arguments, sanitize source, and accept nulls`() = withCoc { api, coc, player, _ ->
        assertFailsWith<IllegalArgumentException> {
            api.recordGrant(player.uniqueId, Material.DIAMOND_BLOCK, -1, "Shop")
        }
        assertFailsWith<IllegalArgumentException> {
            api.recordGrant(player.uniqueId, Material.DIAMOND_BLOCK, 1, "   ")
        }
        assertFailsWith<IllegalArgumentException> {
            api.recordGrant(player.uniqueId, Material.DIAMOND_BLOCK, 1, "§c§l\n\r")
        }
        assertFailsWith<IllegalArgumentException> {
            api.recordRemoval(player.uniqueId, emptyList(), "\t\u0007")
        }

        // Zero grant is a no-op.
        api.recordGrant(player.uniqueId, Material.DIAMOND_BLOCK, 0, "Shop").get()
        assertEquals(5, api.balance(player.uniqueId, Material.DIAMOND_BLOCK).get())

        val rawSource = "§x§f§f§0§0§0§0§lShop\nName_" + "A".repeat(80)
        api.recordGrant(player.uniqueId, Material.DIAMOND_BLOCK, 2, rawSource).get()
        val latest = coc.getPlayerHistory(player.uniqueId, limit = 1).single()
        val note = latest.metadata.notes.orEmpty()
        assertTrue(note.startsWith("SYSTEM_GRANT:"))
        val storedSource = note.removePrefix("SYSTEM_GRANT:")
        assertFalse(storedSource.contains('§'))
        assertFalse(storedSource.contains('\n'))
        assertTrue(storedSource.length <= ChainOfCustody.MAX_SOURCE_LABEL_LENGTH)
        assertTrue(storedSource.startsWith("Shop Name_"))

        val airStack = object : ItemStack() {
            override fun getType(): Material = Material.AIR
            override fun getAmount(): Int = 0
            override fun hasItemMeta(): Boolean = false
        }
        api.recordRemoval(player.uniqueId, listOf(null, airStack), "SellShop").get()
    }

    @Test
    fun `API level 4 supports stack grant, batch grants, quantity removal, transfer, and event context`() = withCoc { api, coc, alice, _ ->
        val bob = UUID.fromString("00000000-0000-0000-0000-000000000def")
        val stack = fakeMarkedStack(Material.DIAMOND_BLOCK, 3)
        api.recordGrant(alice.uniqueId, stack, "Crate").get()
        assertEquals(alice.uniqueId, api.owner(stack).orElse(null))
        assertEquals(8, api.balance(alice.uniqueId, Material.DIAMOND_BLOCK).get())

        api.recordGrants(alice.uniqueId, mapOf(Material.DIAMOND_BLOCK to 2, Material.BEACON to 1, Material.DIRT to 10), "Kit").get()
        assertEquals(10, api.balance(alice.uniqueId, Material.DIAMOND_BLOCK).get())
        assertEquals(1, api.balance(alice.uniqueId, Material.BEACON).get())

        api.recordRemoval(alice.uniqueId, Material.DIAMOND_BLOCK, 4, "VirtualTax").get()
        assertEquals(6, api.balance(alice.uniqueId, Material.DIAMOND_BLOCK).get())

        // Transfer marks stack for bob, debits alice, and credits bob.
        api.recordTransfer(alice.uniqueId, bob, listOf(stack), "Trade").get()
        assertEquals(bob, api.owner(stack).orElse(null))
        assertEquals(3, api.balance(alice.uniqueId, Material.DIAMOND_BLOCK).get())
        assertEquals(3, api.balance(bob, Material.DIAMOND_BLOCK).get())

        // A forged mark is reported against whoever handed the item over, not the receiver.
        val reported = mutableListOf<UUID>()
        coc.ownershipManager.onForgedMark = { holder, _, _ -> reported.add(holder) }
        val fake = fakeMarkedStack(Material.DIAMOND_BLOCK, 2)
        coc.ownershipManager.setOwner(fake, bob)
        val tampered = fake.itemMeta!!
        val sigKey = tampered.persistentDataContainer.keys.first { tampered.persistentDataContainer.get(it, PersistentDataType.STRING) != bob.toString() }
        tampered.persistentDataContainer.set(sigKey, PersistentDataType.STRING, "bad:sig")
        fake.itemMeta = tampered
        api.recordTransfer(alice.uniqueId, bob, listOf(fake), "Trade").get()
        assertEquals(listOf(alice.uniqueId), reported)
        assertEquals(3, api.balance(bob, Material.DIAMOND_BLOCK).get())

        // DupeRemovalEvent supports clamped setAmount and preserves originalAmount.
        val removalEvent = DupeRemovalEvent(alice, Material.DIAMOND_BLOCK, 10, ApiSeverity.HIGH)
        assertEquals(10, removalEvent.originalAmount)
        removalEvent.amount = 4
        assertEquals(4, removalEvent.amount)
        removalEvent.amount = 99
        assertEquals(10, removalEvent.amount)
        removalEvent.amount = -5
        assertEquals(0, removalEvent.amount)

        // DupeBlockedEvent exposes material and detail context.
        val loc = Location(null, 1.0, 64.0, 2.0)
        val blocked = DupeBlockedEvent(Protection.HIDDEN_MENU, alice, loc, Material.CHEST, "menu=CHEST,action=drop")
        assertEquals(Material.CHEST, blocked.material)
        assertEquals("menu=CHEST,action=drop", blocked.detail)
        val legacyBlocked = DupeBlockedEvent(Protection.TNT_DUPER, null, loc)
        assertEquals(null, legacyBlocked.material)
        assertEquals(null, legacyBlocked.detail)
        assertEquals(MarkState.SIGNED, api.state(stack))
        assertTrue(coc.trackedMaterials.contains(Material.BEACON))
    }

    @Test
    fun `granting marked stacks leaves other stacks the player holds alone`() = withCoc(clearCallerSet = false) { api, coc, _, _ ->
        val loose = fakeMarkedStack(Material.DIAMOND_BLOCK, 3)
        val bob = fakePlayer(UUID.randomUUID(), "Bob", arrayOf(loose, null))
        online.add(bob)

        api.recordGrant(bob.uniqueId, fakeMarkedStack(Material.DIAMOND_BLOCK, 3), "Crate").get()
        api.recordTransfer(UUID.randomUUID(), bob.uniqueId, listOf(fakeMarkedStack(Material.DIAMOND_BLOCK, 3)), "Trade").get()
        assertTrue(api.owner(loose).isEmpty)
        assertEquals(6, api.balance(bob.uniqueId, Material.DIAMOND_BLOCK).get())

        // Handed out unmarked, so here the stack in the inventory is the one meant.
        api.recordGrant(bob.uniqueId, Material.DIAMOND_BLOCK, 3, "Shop").get()
        assertEquals(bob.uniqueId, api.owner(loose).orElse(null))
        assertTrue(coc.trackedMaterials.contains(Material.DIAMOND_BLOCK))
    }

    @Test
    fun `accepting items covers a marked surplus before marking anything else`() = withCoc(clearCallerSet = false) { api, coc, _, _ ->
        val surplus = fakeMarkedStack(Material.DIAMOND_BLOCK, 3)
        val loose = fakeMarkedStack(Material.DIAMOND_BLOCK, 3)
        val bob = fakePlayer(UUID.randomUUID(), "Bob", arrayOf(surplus, loose, null))
        online.add(bob)
        coc.ownershipManager.setOwner(surplus, bob.uniqueId)

        coc.recordAcceptedItems(bob.uniqueId, Material.DIAMOND_BLOCK, 3, "accepted by Mod")
        assertTrue(api.owner(loose).isEmpty, "the credit was for the marked stack")
        coc.recordAcceptedItems(bob.uniqueId, Material.DIAMOND_BLOCK, 3, "accepted by Mod")
        assertEquals(bob.uniqueId, api.owner(loose).orElse(null))
        assertEquals(6, api.balance(bob.uniqueId, Material.DIAMOND_BLOCK).get())
    }

    @Test
    fun `restored items that did not fit count as lying on the ground`() = withCoc(clearCallerSet = false) { _, coc, alice, _ ->
        val drop = fakeMarkedStack(Material.DIAMOND_BLOCK, 4)
        coc.ownershipManager.setOwner(drop, alice.uniqueId)
        coc.recordOverflowDrop(alice, drop, "QUARANTINE_RESTORE")
        kotlinx.coroutines.withTimeout(5_000) {
            while (storage.adjustWorldStock(alice.uniqueId, Material.DIAMOND_BLOCK, 0) != 4) kotlinx.coroutines.delay(5)
        }
    }
}
