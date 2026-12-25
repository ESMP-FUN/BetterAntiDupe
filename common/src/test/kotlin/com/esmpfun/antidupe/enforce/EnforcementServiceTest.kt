package com.esmpfun.antidupe.enforce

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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockState
import org.bukkit.block.Container
import org.bukkit.enchantments.Enchantment
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EnforcementServiceTest {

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

    private class CapturingLogger : Logger("enforce-test", null) {
        val records = CopyOnWriteArrayList<LogRecord>()
        init {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { records.add(record) }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    private class FakeStack(
        private val mat: Material,
        private var count: Int = 1,
        val tags: MutableMap<NamespacedKey, String> = mutableMapOf(),
        val enchanted: Boolean = false,
        val named: Boolean = false,
        val nested: List<ItemStack> = emptyList()
    ) : ItemStack() {
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun getMaxStackSize(): Int = 64
        override fun hasItemMeta(): Boolean = tags.isNotEmpty() || enchanted || named || nested.isNotEmpty()
        override fun clone(): FakeStack = FakeStack(mat, count, tags.toMutableMap(), enchanted, named, nested.toList())
        override fun getItemMeta(): ItemMeta {
            val data = tags.toMutableMap()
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
            if (nested.isNotEmpty()) {
                val inv = proxy<Inventory> { m, _ ->
                    when (m) {
                        "getContents" -> nested.toTypedArray()
                        "getSize" -> nested.size
                        else -> null
                    }
                }
                val state = Proxy.newProxyInstance(
                    Container::class.java.classLoader,
                    arrayOf(BlockState::class.java, Container::class.java)
                ) { _, m, _ -> if (m.name == "getInventory") inv else null } as Container
                return Proxy.newProxyInstance(
                    BlockStateMeta::class.java.classLoader,
                    arrayOf(ItemMeta::class.java, BlockStateMeta::class.java)
                ) { _, m, _ ->
                    when (m.name) {
                        "getPersistentDataContainer" -> pdc
                        "getBlockState" -> state
                        "hasBlockState" -> true
                        "hasEnchants" -> enchanted
                        "hasDisplayName" -> named
                        else -> null
                    }
                } as ItemMeta
            }
            return proxy { m, _ ->
                when (m) {
                    "getPersistentDataContainer" -> pdc
                    "hasEnchants" -> enchanted
                    "hasDisplayName" -> named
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

    private class ImmediateBackend(var retireEntity: Boolean = false) : PlatformScheduler.Backend {
        /** When set, entity tasks wait here instead of running. */
        @Volatile var heldTasks: CopyOnWriteArrayList<Runnable>? = null
        override val isFolia: Boolean = false
        override val platformName: String = "Paper"
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = true
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) = task.run()
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            if (retireEntity) return false
            heldTasks?.let { return it.add(task) }
            task.run()
            return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            if (retireEntity) return false
            task.run()
            return true
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) = task.run()
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) = task.run()
        override fun scheduleAsync(plugin: Plugin, task: Runnable) = task.run()
    }

    private class Harness(
        settings: EnforcementService.Settings = EnforcementService.Settings(
            shadowMode = false,
            autoDelete = true,
            minSeverity = Severity.HIGH,
            notifyPlayer = false
        ),
        var onlinePlayer: Player? = null,
        val backend: ImmediateBackend = ImmediateBackend(),
        backupDir: java.io.File? = null
    ) {
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getName" -> "BetterAntiDupe"
                "isEnabled" -> true
                "getLogger" -> logger
                else -> null
            }
        }
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val key = NamespacedKey("antidupepro", "adp_owner")
        val ownership = OwnershipManager(plugin, primaryKey = key, acceptUnsigned = true)
        val service = EnforcementService(
            settings = settings,
            ownershipManager = ownership,
            scheduler = scheduler,
            scope = scope,
            logger = logger,
            backupDir = backupDir,
            playerLookup = { onlinePlayer },
            removalAmountResolver = { _, _, wanted, _ -> wanted }
        )

        fun player(id: UUID, name: String, slots: Array<ItemStack?>, cursorInit: ItemStack = FakeStack(Material.AIR, 0)): Triple<Player, () -> Boolean, () -> ItemStack> {
            var cursor = cursorInit
            var updated = false
            val inv = proxy<PlayerInventory> { m, a ->
                when (m) {
                    "getContents" -> slots
                    "getSize" -> slots.size
                    "getItem" -> slots[a[0] as Int]
                    "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
                    "firstEmpty" -> slots.indexOfFirst { it == null || it.type.isAir }
                    "addItem" -> {
                        for (stack in a[0] as Array<*>) slots[slots.indexOfFirst { it == null || it.type.isAir }] = stack as ItemStack
                        HashMap<Int, ItemStack>()
                    }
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
            val view = proxy<InventoryView> { m, _ -> if (m == "getTopInventory") top else inv }
            val p = proxy<Player> { m, a ->
                when (m) {
                    "getUniqueId" -> id
                    "getName" -> name
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> cursor
                    "setItemOnCursor" -> { cursor = (a[0] as ItemStack?) ?: FakeStack(Material.AIR, 0); null }
                    "updateInventory" -> { updated = true; null }
                    "isOnline" -> true
                    else -> null
                }
            }
            return Triple(p, { updated }, { cursor })
        }

        fun close() = scope.cancel()
    }

    @Test
    fun `removes empty plain storage stacks before hotbar, enchanted gear, armor, and filled boxes`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val hotbarBox = FakeStack(Material.SHULKER_BOX, 1).also { h.ownership.setOwner(it, alice) }
            val storageEmpty = FakeStack(Material.SHULKER_BOX, 1).also { h.ownership.setOwner(it, alice) }
            val storageNamed = FakeStack(Material.SHULKER_BOX, 1, named = true).also { h.ownership.setOwner(it, alice) }
            val storageFilled = FakeStack(Material.SHULKER_BOX, 1, nested = listOf(FakeStack(Material.DIAMOND, 1))).also { h.ownership.setOwner(it, alice) }
            slots[0] = hotbarBox
            slots[10] = storageFilled
            slots[11] = storageNamed
            slots[12] = storageEmpty
            val (player, _, _) = h.player(alice, "Alice", slots)

            assertEquals(1, h.service.removeSurplusNow(player, Material.SHULKER_BOX, 1, "Admin"))
            assertNull(slots[12], "empty plain main-storage box should be removed first")
            assertNotNull(slots[0], "hotbar box should be preserved")
            assertNotNull(slots[11], "named box should be preserved")
            assertNotNull(slots[10], "filled box should be preserved")

            assertEquals(1, h.service.removeSurplusNow(player, Material.SHULKER_BOX, 1, "Admin"))
            assertNull(slots[0], "plain hotbar box should be removed before named/filled")

            assertEquals(1, h.service.removeSurplusNow(player, Material.SHULKER_BOX, 1, "Admin"))
            assertNull(slots[11], "named empty box should be removed before filled box")
            assertNotNull(slots[10], "filled box should be removed last")
        } finally {
            h.close()
        }
    }

    @Test
    fun `cursor removal calls updateInventory and removed zero logs unreachable warning`() {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            val cursor = FakeStack(Material.DIAMOND_BLOCK, 2).also { h.ownership.setOwner(it, alice) }
            val (player, updated, currentCursor) = h.player(alice, "Alice", slots, cursorInit = cursor)

            assertEquals(2, h.service.removeSurplusNow(player, Material.DIAMOND_BLOCK, 2, "Admin"))
            assertTrue(updated(), "updateInventory should run after modifying cursor")
            assertTrue(currentCursor().type.isAir)

            assertEquals(0, h.service.removeSurplusNow(player, Material.DIAMOND_BLOCK, 3, "Admin"))
            assertTrue(h.logger.records.any { it.message.contains("could not be reached") })
        } finally {
            h.close()
        }
    }

    @Test
    fun `allowedSignals and afterUncleanShutdown gate automatic removal with log message`() = runBlocking {
        val alice = UUID.randomUUID()
        val slots = arrayOfNulls<ItemStack>(41)
        val h = Harness(
            settings = EnforcementService.Settings(
                shadowMode = false,
                autoDelete = true,
                minSeverity = Severity.HIGH,
                notifyPlayer = false,
                allowedSignals = setOf("entity-dupe")
            )
        )
        try {
            slots[10] = FakeStack(Material.DIAMOND_BLOCK, 5).also { h.ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)
            h.onlinePlayer = player

            // Disallowed signal is ignored.
            h.service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.CRITICAL, 0L, excess = 5, messageKey = "alerts.balance-discrepancy"))
            delay(50)
            assertNotNull(slots[10])

            // Unclean-shutdown alert logs pause and removes nothing.
            h.service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.CRITICAL, 0L, excess = 5, messageKey = "alerts.entity-dupe", afterUncleanShutdown = true))
            delay(50)
            assertNotNull(slots[10])
            assertTrue(h.logger.records.any { it.message.contains("Auto-removal paused") })
        } finally {
            h.close()
        }
    }

    @Test
    fun `offline alert queues pending removal and applies on next join`() = runBlocking {
        val alice = UUID.randomUUID()
        val slots = arrayOfNulls<ItemStack>(41)
        val h = Harness(onlinePlayer = null)
        try {
            slots[10] = FakeStack(Material.DIAMOND_BLOCK, 4).also { h.ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)

            h.service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.CRITICAL, 0L, excess = 4, messageKey = "alerts.entity-dupe"))
            delay(80)
            assertEquals(1, h.service.pendingCount())
            assertNotNull(slots[10])

            h.onlinePlayer = player
            h.service.onPlayerJoin(player)
            delay(80)
            assertEquals(0, h.service.pendingCount())
            assertNull(slots[10])
        } finally {
            h.close()
        }
    }

    @Test
    fun `escalation ladder dispatches command only when items were actually removed and substitutes placeholders`() = runBlocking {
        val alice = UUID.randomUUID()
        val slots = arrayOfNulls<ItemStack>(41)
        val commands = CopyOnWriteArrayList<String>()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val logger = CapturingLogger()
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getName" -> "BetterAntiDupe"
                "isEnabled" -> true
                "getLogger" -> logger
                else -> null
            }
        }
        val ownership = OwnershipManager(plugin, primaryKey = NamespacedKey("antidupepro", "adp_owner"), acceptUnsigned = true)
        val scheduler = PlatformScheduler(
            plugin,
            object : PlatformScheduler.Backend {
                override val isFolia = false
                override val platformName = "Paper"
                override fun ownsMainThread() = true
                override fun ownsEntity(entity: Entity) = true
                override fun ownsLocation(location: Location) = true
                override fun scheduleMain(plugin: Plugin, task: Runnable) = task.run()
                override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?) = run { task.run(); true }
                override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?) = true
                override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) = task.run()
                override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) = task.run()
                override fun scheduleAsync(plugin: Plugin, task: Runnable) = task.run()
            },
            logger
        )
        var online: Player? = null
        var allowRemoval = false
        val service = EnforcementService(
            settings = EnforcementService.Settings(
                shadowMode = false,
                autoDelete = true,
                minSeverity = Severity.MEDIUM,
                notifyPlayer = false,
                escalation = EnforcementService.EscalationConfig(
                    enabled = true,
                    medium = EnforcementService.EscalationAction.ALERT,
                    high = EnforcementService.EscalationAction.QUARANTINE_AND_COMMAND,
                    critical = EnforcementService.EscalationAction.QUARANTINE_AND_COMMAND,
                    command = "/warn {player} {uuid} {material} {amount} {excess} {severity} {case_id}",
                    commandCooldownSeconds = 60L
                )
            ),
            ownershipManager = ownership,
            scheduler = scheduler,
            scope = scope,
            logger = logger,
            backupDir = null,
            playerLookup = { online },
            removalAmountResolver = { _, _, wanted, _ -> if (allowRemoval) wanted else 0 },
            commandDispatcher = { commands.add(it) }
        )
        try {
            val h = Harness()
            slots[10] = FakeStack(Material.DIAMOND_BLOCK, 3).also { ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)
            h.close()
            online = player

            // Denied removal must not dispatch the escalation command.
            service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.HIGH, 0L, excess = 3, messageKey = "alerts.entity-dupe"))
            delay(80)
            assertTrue(commands.isEmpty())

            // Allowed removal runs command with all placeholders substituted and leading '/' stripped.
            allowRemoval = true
            service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.HIGH, 0L, excess = 3, messageKey = "alerts.entity-dupe"))
            delay(80)
            assertEquals(listOf("warn Alice $alice DIAMOND_BLOCK 3 3 HIGH none"), commands.toList())
        } finally {
            scope.cancel()
        }
    }

    private suspend fun chainFor(h: Harness, dir: java.io.File, storage: MemoryLedgerStorage): ChainOfCustody {
        val server = proxy<org.bukkit.Server> { m, _ -> if (m == "getOnlinePlayers") emptyList<Player>() else null }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getName" -> "BetterAntiDupe"
                "isEnabled" -> true
                "getLogger" -> h.logger
                "getServer" -> server
                "getDataFolder" -> dir
                else -> null
            }
        }
        return ChainOfCustody.initialize(
            plugin = plugin, scope = h.scope, scheduler = h.scheduler, ledgerStorage = storage,
            trackedMaterials = setOf(Material.DIAMOND, Material.SHULKER_BOX), tmarLimits = emptyMap(),
            witnessRadius = 48.0, verifiedThreshold = 3, suspiciousSoloRatio = 0.8, reconciliationCooldownMs = 0L,
            alertThresholds = emptyMap(), defaultAlertThreshold = 1, sensitivity = 50, logger = h.logger,
            startImmediately = false
        )
    }

    @Test
    fun `removal by hand takes no more than is extra now and settles what a filled box took along`() = runBlocking {
        val h = Harness()
        val dir = kotlin.io.path.createTempDirectory("adp-remove").toFile()
        val storage = MemoryLedgerStorage(h.logger)
        val coc = chainFor(h, dir, storage)
        h.service.setChainOfCustody(coc)
        try {
            val alice = UUID.randomUUID()
            storage.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND, 8, LedgerMetadata())
            storage.appendBuilt(alice, LedgerAction.PICKUP, Material.SHULKER_BOX, 1, LedgerMetadata())
            fun mine(mat: Material, n: Int, nested: List<ItemStack> = emptyList()) =
                FakeStack(mat, n, nested = nested).also { h.ownership.setOwner(it, alice) }
            val slots = arrayOfNulls<ItemStack>(41)
            slots[9] = mine(Material.SHULKER_BOX, 1, listOf(mine(Material.DIAMOND, 5)))
            slots[10] = mine(Material.SHULKER_BOX, 1, listOf(mine(Material.DIAMOND, 1)))
            slots[11] = mine(Material.DIAMOND, 2)
            val (player, _, _) = h.player(alice, "Alice", slots)

            // The preview said 3 extra; by now only one is.
            val result = h.service.removeSurplusChecked(coc, player, mapOf(Material.SHULKER_BOX to 3), "Admin")
            assertEquals(1, result?.get(Material.SHULKER_BOX)?.removed)
            assertEquals(0, result?.get(Material.SHULKER_BOX)?.unreachable)
            assertNull(slots[9])
            assertNotNull(slots[10])

            withTimeout(5_000) { while (storage.getBalance(alice, Material.DIAMOND) == 8) delay(10) }
            assertEquals(3, storage.getBalance(alice, Material.DIAMOND), "the 5 inside left with the box")
            assertEquals(1, storage.getBalance(alice, Material.SHULKER_BOX))

            val nothing = h.service.removeSurplusChecked(coc, player, mapOf(Material.SHULKER_BOX to 1), "Admin")
            assertEquals(0, nothing?.get(Material.SHULKER_BOX)?.removed)
            assertNotNull(slots[10])
        } finally {
            h.close()
            coc.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `nothing is taken when the saved copy cannot be written`() = runBlocking {
        val notAFolder = kotlin.io.path.createTempFile("adp-quarantine").toFile()
        val h = Harness(backupDir = java.io.File(notAFolder, "cases"))
        try {
            val alice = UUID.randomUUID()
            val slots = arrayOfNulls<ItemStack>(41)
            slots[10] = FakeStack(Material.DIAMOND_BLOCK, 5).also { h.ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)
            val result = h.service.removeSurplusWithCase(player, Material.DIAMOND_BLOCK, 5, "Admin")
            assertEquals(0, result.removed)
            assertEquals(5, slots.filterNotNull().sumOf { it.amount })
            assertTrue(h.logger.records.any { it.message.contains("Gave Alice their items back") })
        } finally {
            h.close()
            notAFolder.delete()
        }
    }

    @Test
    fun `items still on their way to the record are not taken`() = runBlocking {
        val h = Harness()
        val dir = kotlin.io.path.createTempDirectory("adp-settle").toFile()
        val storage = MemoryLedgerStorage(h.logger)
        val coc = chainFor(h, dir, storage)
        h.service.setChainOfCustody(coc)
        try {
            val alice = UUID.randomUUID()
            storage.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND, 2, LedgerMetadata())
            val slots = arrayOfNulls<ItemStack>(41)
            slots[9] = FakeStack(Material.DIAMOND, 5).also { h.ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)
            h.onlinePlayer = player

            // 3 were just picked up and are not written yet.
            val settle = coc.reconciliationEngine.settleTracker
            settle.begin(alice)
            h.service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND, "x", Severity.CRITICAL, 0L, excess = 3, messageKey = "alerts.balance-discrepancy"))
            delay(200)
            assertEquals(5, slots[9]?.amount)
            storage.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND, 3, LedgerMetadata())
            settle.end(alice)
            delay(300)
            assertEquals(5, slots[9]?.amount)
        } finally {
            h.close()
            coc.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun `a removal that starts late is either done or queued, never both`() = runBlocking {
        val alice = UUID.randomUUID()
        val slots = arrayOfNulls<ItemStack>(41)
        val h = Harness()
        try {
            slots[10] = FakeStack(Material.DIAMOND_BLOCK, 4).also { h.ownership.setOwner(it, alice) }
            val (player, _, _) = h.player(alice, "Alice", slots)
            h.onlinePlayer = player
            h.backend.heldTasks = CopyOnWriteArrayList()
            h.service.handle(DupeAlert(AlertType.BALANCE_DISCREPANCY, alice, "Alice", Material.DIAMOND_BLOCK, "x", Severity.CRITICAL, 0L, excess = 4, messageKey = "alerts.entity-dupe"))
            withTimeout(EnforcementService.DISPATCH_TIMEOUT_MS + 3_000) { while (h.service.pendingCount() == 0) delay(20) }
            h.backend.heldTasks!!.forEach { it.run() }
            assertEquals(4, slots[10]?.amount, "the late run does nothing once the removal is queued")
        } finally {
            h.close()
        }
    }
}
