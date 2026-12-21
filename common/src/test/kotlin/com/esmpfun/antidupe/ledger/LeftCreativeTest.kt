package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LeftCreativeTest {

    @Test
    fun `a record reset after creative moves the balance but is not a fast gain`() = runBlocking {
        val storage = MemoryLedgerStorage(Logger.getAnonymousLogger())
        val player = UUID.randomUUID()
        storage.appendBuilt(player, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 3, LedgerMetadata())
        storage.appendBuilt(player, LedgerAction.LEFT_CREATIVE, Material.DIAMOND_BLOCK, 61,
            LedgerMetadata(notes = "LEFT_CREATIVE: ledger 3 -> 64"))

        assertEquals(64, storage.getBalance(player, Material.DIAMOND_BLOCK))
        assertEquals(3, storage.getRecentAcquisitions(player, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `rapid creative toggling prevents an older token from clearing the active transition`() {
        val logger = Logger.getAnonymousLogger()
        val server = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.Server::class.java.classLoader,
            arrayOf(org.bukkit.Server::class.java)
        ) { _, m, _ -> if (m.name == "getLogger") logger else null } as org.bukkit.Server
        val plugin = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.plugin.Plugin::class.java.classLoader,
            arrayOf(org.bukkit.plugin.Plugin::class.java)
        ) { _, m, _ ->
            when (m.name) {
                "getLogger" -> logger
                "getServer" -> server
                else -> null
            }
        } as org.bukkit.plugin.Plugin
        val engine = ReconciliationEngine(
            plugin = plugin,
            ledgerStorage = MemoryLedgerStorage(logger),
            ownershipManager = OwnershipManager(plugin),
            trackedMaterials = setOf(Material.DIAMOND_BLOCK),
            tmarLimits = emptyMap(),
            logger = logger,
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            scheduler = com.esmpfun.antidupe.platform.PlatformScheduler(plugin),
            suspicion = SuspicionManager(50)
        )
        val player = UUID.randomUUID()
        val first = engine.beginLeavingCreative(player)
        val second = engine.beginLeavingCreative(player)
        assertTrue(first < second)
        engine.endLeavingCreative(player, first)
        assertTrue(engine.isLeavingCreative(player))
        engine.endLeavingCreative(player, second)
        assertFalse(engine.isLeavingCreative(player))
    }
}
