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
}
