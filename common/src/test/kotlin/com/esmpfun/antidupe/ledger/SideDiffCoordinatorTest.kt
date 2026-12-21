package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SideDiffCoordinatorTest {

    @Test
    fun `PendingSideDiff respects material filter and stock or creative policies`() {
        val world = java.lang.reflect.Proxy.newProxyInstance(
            org.bukkit.World::class.java.classLoader,
            arrayOf(org.bukkit.World::class.java)
        ) { _, m, _ -> if (m.name == "getName") "world" else null } as org.bukkit.World
        val loc = org.bukkit.Location(world, 1.0, 64.0, 2.0)
        val pending = SideDiffCoordinator.PendingSideDiff(
            materials = mutableSetOf(Material.DIAMOND_BLOCK),
            label = "SHELF",
            location = loc,
            ceiling = mutableMapOf(Material.DIAMOND_BLOCK to 2),
            isEntity = false,
            pre = mutableMapOf(),
            ownersBefore = mutableMapOf(),
            stockPolicy = SideDiffCoordinator.StockPolicy.NONE,
            creativePolicy = SideDiffCoordinator.CreativePolicy.STOCK_ONLY_NO_LEDGER
        )
        assertTrue(pending.acceptsMaterial(Material.DIAMOND_BLOCK))
        assertFalse(pending.acceptsMaterial(Material.BEACON))
        assertEquals(SideDiffCoordinator.StockPolicy.NONE, pending.stockPolicy)
        assertEquals(SideDiffCoordinator.CreativePolicy.STOCK_ONLY_NO_LEDGER, pending.creativePolicy)

        // Coalescing helper rejects mismatched stock policy.
        assertFalse(
            WorldEntityPolicies.CoalescedSideWindow.canCoalesce(
                "SHELF", "world", 1, 64, 2, false, false,
                "SHELF", "world", 1, 64, 2, false, true
            )
        )
        assertEquals(
            mapOf((UUID(0L, 1L) to Material.DIAMOND_BLOCK) to 2),
            WorldEntityPolicies.computeStockOutDelta(
                mapOf((UUID(0L, 1L) to Material.DIAMOND_BLOCK) to 5),
                mapOf((UUID(0L, 1L) to Material.DIAMOND_BLOCK) to 3),
                emptyMap()
            )
        )
    }
}
