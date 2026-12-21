package com.esmpfun.antidupe.ledger

import com.esmpfun.antidupe.platform.PlatformScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.Server
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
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
import kotlin.test.assertTrue

class ReconciliationEngineTest {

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

    private class CapturingLogger : Logger("reconcile-test", null) {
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
        val tags: MutableMap<NamespacedKey, String> = mutableMapOf()
    ) : ItemStack() {
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun hasItemMeta(): Boolean = tags.isNotEmpty()
        override fun clone(): FakeStack = FakeStack(mat, count, tags.toMutableMap())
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
            return proxy { m, _ ->
                if (m == "getPersistentDataContainer") pdc else null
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

    private class ImmediateBackend(var retired: Boolean = false) : PlatformScheduler.Backend {
        override val isFolia: Boolean = false
        override val platformName: String = "Paper"
        override fun ownsMainThread(): Boolean = true
        override fun ownsEntity(entity: Entity): Boolean = true
        override fun ownsLocation(location: Location): Boolean = true
        override fun scheduleMain(plugin: Plugin, task: Runnable) = task.run()
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            if (retired) return false
            task.run()
            return true
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            if (retired) return false
            task.run()
            return true
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) = task.run()
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) = task.run()
        override fun scheduleAsync(plugin: Plugin, task: Runnable) = task.run()
    }

    private class Harness(
        tracked: Set<Material> = setOf(Material.DIAMOND_BLOCK, Material.BEACON),
        tmar: Map<Material, Int> = emptyMap(),
        cooldownMs: Long = 0L,
        thresholds: Map<Material, Int> = emptyMap(),
        defaultThreshold: Int = 5,
        signer: MarkSigner? = null,
        val backend: ImmediateBackend = ImmediateBackend()
    ) {
        val logger = CapturingLogger()
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val storage = MemoryLedgerStorage(logger)
        val server = proxy<Server> { m, _ ->
            when (m) {
                "isPrimaryThread" -> true
                "getPlayer" -> null
                "getOfflinePlayer" -> null
                else -> null
            }
        }
        val plugin = proxy<Plugin> { m, _ ->
            when (m) {
                "getName" -> "BetterAntiDupe"
                "isEnabled" -> true
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        }
        val scheduler = PlatformScheduler(plugin, backend, logger)
        val key = NamespacedKey("antidupepro", "adp_owner")
        val ownership = OwnershipManager(plugin, primaryKey = key, signer = signer, acceptUnsigned = true)
        val suspicion = SuspicionManager(sensitivity = 50)
        val settle = SettleTracker()
        val alerts = CopyOnWriteArrayList<DupeAlert>()
        val contested = CopyOnWriteArrayList<UUID>()
        val cleared = CopyOnWriteArrayList<UUID>()
        val engine = ReconciliationEngine(
            plugin = plugin,
            ledgerStorage = storage,
            ownershipManager = ownership,
            trackedMaterials = tracked,
            tmarLimits = tmar,
            logger = logger,
            scope = scope,
            scheduler = scheduler,
            suspicion = suspicion,
            reconciliationCooldown = cooldownMs,
            alertThresholds = thresholds,
            defaultAlertThreshold = defaultThreshold,
            settle = settle,
            onContested = { contested.add(it) },
            onClearVerdict = { cleared.add(it) }
        ).also { it.addAlertListener { a -> alerts.add(a) } }

        fun player(id: UUID, name: String, slots: Array<ItemStack?>, gameMode: GameMode = GameMode.SURVIVAL): Player {
            val inv = proxy<PlayerInventory> { m, a ->
                when (m) {
                    "getContents" -> slots
                    "getSize" -> slots.size
                    "getItem" -> slots[a[0] as Int]
                    "setItem" -> { slots[a[0] as Int] = a[1] as ItemStack?; null }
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
            return proxy { m, _ ->
                when (m) {
                    "getUniqueId" -> id
                    "getName" -> name
                    "getInventory" -> inv
                    "getOpenInventory" -> view
                    "getItemOnCursor" -> FakeStack(Material.AIR, 0)
                    "getGameMode" -> gameMode
                    "isOnline" -> true
                    else -> null
                }
            }
        }

        fun close() = scope.cancel()
    }

    @Test
    fun `non-legacy negative balance heals only to zero and alerts on carried surplus`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            CountingRules.markCurrent(h.storage, alice)
            h.storage.appendBuilt(alice, LedgerAction.DROP, Material.DIAMOND_BLOCK, -4, LedgerMetadata())
            val carried = FakeStack(Material.DIAMOND_BLOCK, 6).also { h.ownership.setOwner(it, alice) }
            val p = h.player(alice, "Alice", arrayOf(carried))

            val result = h.engine.reconcile(p, ignoreCooldown = true)
            assertTrue(result.dupeDetected)
            // Heal brought -4 -> 0, so held 6 compared to 0 flags excess 6.
            assertEquals(6, result.discrepancies.single().excess)
            assertEquals(1, h.alerts.size)
            assertEquals(6, h.alerts.single().excess)
            assertEquals(0, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
        } finally {
            h.close()
        }
    }

    @Test
    fun `legacy one-shot heal migrates once and logs large adoption`() = runBlocking {
        val h = Harness(defaultThreshold = 5)
        try {
            val alice = UUID.randomUUID()
            h.storage.appendBuilt(alice, LedgerAction.DROP, Material.DIAMOND_BLOCK, -3, LedgerMetadata())
            val carried = FakeStack(Material.DIAMOND_BLOCK, 12).also { h.ownership.setOwner(it, alice) }
            val p = h.player(alice, "Alice", arrayOf(carried))

            val result = h.engine.reconcile(p, ignoreCooldown = true)
            assertFalse(result.dupeDetected)
            assertFalse(CountingRules.isLegacy(h.storage, alice))
            assertEquals(12, h.storage.getBalance(alice, Material.DIAMOND_BLOCK))
            assertTrue(h.logger.records.any { it.level == Level.WARNING && it.message.contains("Legacy record migration") })
        } finally {
            h.close()
        }
    }

    @Test
    fun `quiet mode performs zero mutations, zero signing, and zero alerts`() = runBlocking {
        val signer = MarkSigner(listOf(ByteArray(32) { 7 }))
        val h = Harness(signer = signer)
        try {
            val alice = UUID.randomUUID()
            CountingRules.markCurrent(h.storage, alice)
            val entriesBefore = h.storage.getPlayerEntries(alice).size
            // Unsigned own mark would be re-signed if quiet mutated items.
            val unsignedOwn = FakeStack(Material.DIAMOND_BLOCK, 10)
            unsignedOwn.tags[h.key] = alice.toString()
            val p = h.player(alice, "Alice", arrayOf(unsignedOwn))

            val result = h.engine.reconcile(p, ignoreCooldown = true, quiet = true)
            assertTrue(result.dupeDetected)
            assertEquals(entriesBefore, h.storage.getPlayerEntries(alice).size)
            assertEquals(0, h.alerts.size)
            assertEquals(0L, h.ownership.resigned.get())
            assertEquals(0.0, h.suspicion.suspicion(alice))
            assertTrue(h.contested.isEmpty())
        } finally {
            h.close()
        }
    }

    @Test
    fun `frozen per-pass threshold prevents silent dupeDetected without matching alert`() = runBlocking {
        val h = Harness(
            tracked = setOf(Material.BEACON, Material.DIAMOND_BLOCK),
            tmar = mapOf(Material.BEACON to 1),
            defaultThreshold = 5
        )
        try {
            val alice = UUID.randomUUID()
            CountingRules.markCurrent(h.storage, alice)
            h.storage.appendBuilt(alice, LedgerAction.PICKUP, Material.BEACON, 10, LedgerMetadata())
            // Seed repeat signal window so TMAR breach adds heat inside the pass.
            h.suspicion.addHeat(alice, 0.0)
            val beaconStack = FakeStack(Material.BEACON, 14).also { h.ownership.setOwner(it, alice) }
            val diamondStack = FakeStack(Material.DIAMOND_BLOCK, 4).also { h.ownership.setOwner(it, alice) }
            val p = h.player(alice, "Alice", arrayOf(beaconStack, diamondStack))

            val result = h.engine.reconcile(p, ignoreCooldown = true)
            // Beacon excess 4 < 5, Diamond excess 4 < 5 against frozen threshold 5.
            assertFalse(result.dupeDetected)
            assertEquals(0, h.alerts.size)
            assertEquals(2, result.discrepancies.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `concurrent reconciles serialize and emit only one alert`() = runBlocking {
        val h = Harness(cooldownMs = 5_000L)
        try {
            val alice = UUID.randomUUID()
            CountingRules.markCurrent(h.storage, alice)
            val stack = FakeStack(Material.DIAMOND_BLOCK, 10).also { h.ownership.setOwner(it, alice) }
            val p = h.player(alice, "Alice", arrayOf(stack))

            val results = (1..6).map {
                async(Dispatchers.Default) { h.engine.reconcile(p, ignoreCooldown = false) }
            }.awaitAll()

            assertEquals(1, results.count { !it.skipped })
            assertEquals(1, h.alerts.size)
            assertEquals(1, h.contested.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `washed surplus adds heat below threshold and hydrates after restart`() = runBlocking {
        val h = Harness(defaultThreshold = 5)
        try {
            val alice = UUID.randomUUID()
            CountingRules.markCurrent(h.storage, alice)
            val stack = FakeStack(Material.DIAMOND_BLOCK, 3).also { h.ownership.setOwner(it, alice) }
            val p = h.player(alice, "Alice", arrayOf(stack))
            // First heal of 3 (below threshold 5) stays quiet and seeds history.
            h.storage.appendBuilt(alice, LedgerAction.DROP, Material.DIAMOND_BLOCK, -3, LedgerMetadata())
            h.engine.reconcile(p, ignoreCooldown = true)
            assertEquals(0, h.alerts.size)

            // Simulate a restart with a fresh ReconciliationEngine sharing the same storage.
            val h2 = ReconciliationEngine(
                plugin = h.plugin,
                ledgerStorage = h.storage,
                ownershipManager = h.ownership,
                trackedMaterials = setOf(Material.DIAMOND_BLOCK),
                tmarLimits = emptyMap(),
                logger = h.logger,
                scope = h.scope,
                scheduler = h.scheduler,
                suspicion = SuspicionManager(50),
                reconciliationCooldown = 0L,
                defaultAlertThreshold = 5
            )
            val alerts2 = CopyOnWriteArrayList<DupeAlert>()
            h2.addAlertListener { alerts2.add(it) }
            h.storage.appendBuilt(alice, LedgerAction.DROP, Material.DIAMOND_BLOCK, -3, LedgerMetadata())
            h2.reconcile(p, ignoreCooldown = true)
            // 3 (hydrated) + 3 (new) = 6 >= 5 triggers washed-surplus alert!
            assertTrue(alerts2.any { it.messageKey == "alerts.washed-surplus" })
        } finally {
            h.close()
        }
    }

    @Test
    fun `retired player returns skip-offline reason key`() = runBlocking {
        val h = Harness(backend = ImmediateBackend(retired = true))
        try {
            val p = h.player(UUID.randomUUID(), "Alice", arrayOfNulls(36))
            val result = h.engine.reconcile(p, ignoreCooldown = true)
            assertTrue(result.skipped)
            assertEquals("commands.reconcile.skip-offline", result.reasonKey)
        } finally {
            h.close()
        }
    }

    @Test
    fun `flagForgedMarks counts all stacks before cooldown and cools down per material`() {
        val signer = MarkSigner(listOf(ByteArray(32) { 3 }))
        val h = Harness(signer = signer)
        try {
            val actor = UUID.randomUUID()
            val ownerA = UUID.randomUUID()
            val ownerB = UUID.randomUUID()
            val marks = listOf(
                ForgedMark(Material.DIAMOND_BLOCK, 2, ownerA),
                ForgedMark(Material.DIAMOND_BLOCK, 5, ownerB),
                ForgedMark(Material.DIAMOND_BLOCK, 1, ownerA),
                ForgedMark(Material.BEACON, 1, ownerA)
            )
            h.engine.flagForgedMarks(actor, "Mallory", marks, mapOf(ownerA to "Alice", ownerB to "Bob"))
            assertEquals(4L, h.ownership.forgedReported.get())
            assertEquals(2, h.alerts.size)
            val diamondAlert = h.alerts.first { it.material == Material.DIAMOND_BLOCK }
            assertEquals("5", diamondAlert.placeholders["amount"])
            assertEquals("Bob", diamondAlert.placeholders["owner"])
            assertEquals("2", diamondAlert.placeholders["extra_stacks"])

            // Second report for the same actor/material is counted in metrics but rate-limited for alerts.
            h.engine.flagForgedMarks(actor, "Mallory", listOf(ForgedMark(Material.DIAMOND_BLOCK, 1, ownerA)), emptyMap())
            assertEquals(5L, h.ownership.forgedReported.get())
            assertEquals(2, h.alerts.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun `flagEntityDupe records contested trust score and SuspectProfile stays thread-safe`() = runBlocking {
        val h = Harness()
        try {
            val alice = UUID.randomUUID()
            val p = h.player(alice, "Alice", arrayOfNulls(36))
            h.engine.flagEntityDupe(p, Material.DIAMOND_BLOCK, 4, PreviousPickup(alice, Material.DIAMOND_BLOCK, 4, 1_000L))
            assertEquals(1, h.contested.size)
            assertEquals(1_000L, h.alerts.single().originTimestamp)

            val profile = SuspectProfile(alice, "Alice")
            (1..8).map {
                async(Dispatchers.Default) {
                    repeat(50) {
                        profile.recordViolation(listOf(Discrepancy(Material.DIAMOND_BLOCK, 0, 1, 1)), emptyList())
                        profile.getRecentViolations(5)
                        profile.getTotalExcess()
                    }
                }
            }.awaitAll()
            assertEquals(400, profile.violationCount)
        } finally {
            h.close()
        }
    }

    @Test
    fun `SHULKER_BOX threshold and tmar limit apply to dyed variants with explicit override precedence`() = runBlocking {
        val h = Harness(
            tracked = setOf(Material.SHULKER_BOX, Material.RED_SHULKER_BOX, Material.BLUE_SHULKER_BOX),
            tmar = mapOf(Material.SHULKER_BOX to 2, Material.RED_SHULKER_BOX to 5),
            thresholds = mapOf(Material.SHULKER_BOX to 1, Material.RED_SHULKER_BOX to 3),
            defaultThreshold = 10
        )
        try {
            assertEquals(1, h.engine.alertThresholdFor(Material.BLUE_SHULKER_BOX))
            assertEquals(3, h.engine.alertThresholdFor(Material.RED_SHULKER_BOX))
            assertEquals(1, h.engine.alertThresholdFor(Material.SHULKER_BOX))

            val p = h.player(UUID.randomUUID(), "Builder", arrayOfNulls(36))
            h.storage.appendBuilt(p.uniqueId, LedgerAction.PICKUP, Material.BLUE_SHULKER_BOX, 2, LedgerMetadata())
            assertTrue(h.engine.checkTmar(p, Material.BLUE_SHULKER_BOX, 0).allowed)
            assertFalse(h.engine.checkTmar(p, Material.BLUE_SHULKER_BOX, 1).allowed)
            assertTrue(h.engine.checkTmar(p, Material.RED_SHULKER_BOX, 4).allowed)
            assertFalse(h.engine.checkTmar(p, Material.RED_SHULKER_BOX, 6).allowed)
        } finally {
            h.close()
        }
    }
}
