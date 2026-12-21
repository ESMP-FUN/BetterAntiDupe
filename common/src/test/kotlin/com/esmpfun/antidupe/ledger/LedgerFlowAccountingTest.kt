package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BlockFace
import org.bukkit.block.Container
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.meta.ItemMeta
import org.bukkit.persistence.PersistentDataContainer
import org.bukkit.persistence.PersistentDataType
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerFlowAccountingTest {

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
        val tags: MutableMap<NamespacedKey, String> = mutableMapOf(),
    ) : ItemStack() {
        var metaReads = 0
        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun hasItemMeta(): Boolean = tags.isNotEmpty()
        override fun clone(): FakeStack = FakeStack(mat, count, tags.toMutableMap())
        override fun getItemMeta(): ItemMeta {
            metaReads++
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

    @Test
    fun `WorldStockSettlement caps absent materials at zero and orders owners deterministically`() {
        val actor = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
        val other = UUID.fromString("00000000-0000-0000-0000-000000000001")
        val before = emptyMap<Pair<UUID, Material>, Int>()
        val after = mapOf(
            (actor to Material.DIAMOND_BLOCK) to 4,
            (other to Material.DIAMOND_BLOCK) to 4,
            (actor to Material.BEACON) to 3,
        )
        // BEACON is absent from ceiling (0 stored), DIAMOND_BLOCK capped at 5 (other absorbs first).
        val plan = WorldStockSettlement.plan(actor, before, after, emptyMap(), mapOf(Material.DIAMOND_BLOCK to 5))
        assertEquals(emptyMap(), plan.out)
        assertEquals(4, plan.back[other to Material.DIAMOND_BLOCK])
        assertEquals(1, plan.back[actor to Material.DIAMOND_BLOCK])
        assertNull(plan.back[actor to Material.BEACON])
    }

    @Test
    fun `CreativeDragAccounting separates top and bottom copies on hybrid middle drag`() {
        assertEquals(CreativeDragAccounting.Copies(4, 2), CreativeDragAccounting.compute(topAdded = 4, bottomAdded = 2, cursorUsed = 0))
        assertEquals(CreativeDragAccounting.Copies(0, 0), CreativeDragAccounting.compute(topAdded = 3, bottomAdded = 1, cursorUsed = 4))
        assertEquals(CreativeDragAccounting.Copies(2, 0), CreativeDragAccounting.compute(topAdded = 3, bottomAdded = 1, cursorUsed = 2))
    }

    @Test
    fun `ShelfLinkage returns sideways faces perpendicular to shelf facing`() {
        assertEquals(BlockFace.EAST to BlockFace.WEST, ShelfLinkage.sidewaysFaces(BlockFace.NORTH))
        assertEquals(BlockFace.EAST to BlockFace.WEST, ShelfLinkage.sidewaysFaces(BlockFace.SOUTH))
        assertEquals(BlockFace.NORTH to BlockFace.SOUTH, ShelfLinkage.sidewaysFaces(BlockFace.EAST))
        assertEquals(BlockFace.NORTH to BlockFace.SOUTH, ShelfLinkage.sidewaysFaces(BlockFace.WEST))
        assertNull(ShelfLinkage.sidewaysFaces(BlockFace.UP))
    }

    @Test
    fun `enchanting a signed BOOK into ENCHANTED_BOOK verifies as outdated signed not forged`() {
        val plugin = proxy<Plugin> { m, _ -> if (m == "getLogger") Logger.getAnonymousLogger() else null }
        val signer = MarkSigner(listOf(ByteArray(32) { (it + 7).toByte() }))
        val key = NamespacedKey("betterantidupe", "adp_owner")
        val sigKey = OwnershipKeys.signatureKeyFor(key)
        val mgr = OwnershipManager(plugin, primaryKey = key, signer = signer, acceptUnsigned = false)
        val alice = UUID.randomUUID()

        val book = FakeStack(Material.BOOK)
        mgr.setOwner(book, alice)
        val enchanted = FakeStack(Material.ENCHANTED_BOOK, tags = book.tags.toMutableMap())
        val mark = mgr.readMark(enchanted)
        assertEquals(OwnershipManager.MarkState.SIGNED, mark.state)
        assertEquals(alice, mark.trusted)
        assertTrue(mark.outdated)

        val forged = FakeStack(Material.ENCHANTED_BOOK, tags = mutableMapOf(key to alice.toString(), sigKey to "bad:sig"))
        assertFalse(mgr.isClaimable(forged, UUID.randomUUID()))
        assertTrue(mgr.isClaimable(FakeStack(Material.ENCHANTED_BOOK), UUID.randomUUID()))
        assertTrue(mgr.isClaimable(enchanted, UUID.randomUUID()))
        assertFalse(mgr.isClaimable(enchanted, alice))
    }

    @Test
    fun `InventoryFlowHelper recognizes player-held and virtual barrel GUIs and skips non-block meta reads`() {
        val player = proxy<Player> { _, _ -> null }
        val playerGui = proxy<Inventory> { m, _ ->
            when (m) {
                "getType" -> InventoryType.CHEST
                "getLocation" -> null
                "getHolder" -> player
                else -> null
            }
        }
        val virtualBarrel = proxy<Inventory> { m, _ ->
            when (m) {
                "getType" -> InventoryType.BARREL
                "getLocation" -> null
                "getHolder" -> null
                else -> null
            }
        }
        val realContainer = proxy<Container> { _, _ -> null }
        val realChest = proxy<Inventory> { m, _ ->
            when (m) {
                "getType" -> InventoryType.CHEST
                "getLocation" -> null
                "getHolder" -> realContainer
                else -> null
            }
        }
        assertTrue(InventoryFlowHelper.isPluginMenu(playerGui))
        assertTrue(InventoryFlowHelper.isPluginMenu(virtualBarrel))
        assertFalse(InventoryFlowHelper.isPluginMenu(realChest))

        val renamedPaper = FakeStack(Material.PAPER, tags = mutableMapOf(NamespacedKey("test", "k") to "v"))
        assertFalse(InventoryFlowHelper.mightHoldItems(renamedPaper))
        if (!Material.PAPER.isBlock) assertEquals(0, renamedPaper.metaReads)
        val plainChest = FakeStack(Material.CHEST)
        assertFalse(InventoryFlowHelper.mightHoldItems(plainChest))
        assertEquals(0, plainChest.metaReads)
    }
}
