package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Campfire
import org.bukkit.block.DecoratedPot
import org.bukkit.entity.Player
import org.bukkit.event.inventory.InventoryType
import org.bukkit.inventory.Inventory
import org.bukkit.inventory.InventoryView
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.PlayerInventory
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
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

class OwnershipManagerTest {

    private class FakeStack(
        private var mat: Material,
        private var count: Int = 1,
        private val maxStack: Int = 64,
        val tags: MutableMap<NamespacedKey, String> = mutableMapOf(),
        private var heldState: Any? = null,
        private var bundleItems: MutableList<ItemStack>? = null
    ) : ItemStack() {
        var metaReads: Int = 0
        var metaWrites: Int = 0

        override fun getType(): Material = mat
        override fun getAmount(): Int = count
        override fun setAmount(amount: Int) { count = amount }
        override fun getMaxStackSize(): Int = maxStack
        override fun hasItemMeta(): Boolean = tags.isNotEmpty() || heldState != null || bundleItems != null

        override fun clone(): FakeStack = FakeStack(
            mat, count, maxStack, tags.toMutableMap(), heldState,
            bundleItems?.map { it.clone() }?.toMutableList()
        )

        override fun getItemMeta(): ItemMeta {
            metaReads++
            val data = tags.toMutableMap()
            var state = heldState
            var bundle = bundleItems?.map { it.clone() }?.toMutableList()
            val pdc = proxy<PersistentDataContainer> { method, args ->
                when (method) {
                    "get" -> data[args[0] as NamespacedKey]
                    "set" -> { data[args[0] as NamespacedKey] = args[2] as String; null }
                    "remove" -> { data.remove(args[0] as NamespacedKey); null }
                    "getKeys" -> data.keys
                    "has" -> data.containsKey(args[0] as NamespacedKey)
                    else -> null
                }
            }
            return when {
                state != null -> proxy<BlockStateMeta> { method, args ->
                    when (method) {
                        "getPersistentDataContainer" -> pdc
                        "hasBlockState" -> true
                        "getBlockState" -> state
                        "setBlockState" -> { state = args[0]; null }
                        else -> null
                    }
                }
                bundle != null -> proxy<BundleMeta> { method, args ->
                    when (method) {
                        "getPersistentDataContainer" -> pdc
                        "getItems" -> bundle!!.toList()
                        "setItems" -> {
                            @Suppress("UNCHECKED_CAST")
                            bundle = (args[0] as List<ItemStack>).map { it.clone() }.toMutableList()
                            null
                        }
                        else -> null
                    }
                }
                else -> proxy<ItemMeta> { method, _ ->
                    when (method) {
                        "getPersistentDataContainer" -> pdc
                        else -> null
                    }
                }
            }
        }

        override fun setItemMeta(meta: ItemMeta?): Boolean {
            metaWrites++
            if (meta == null) return false
            val pdc = meta.persistentDataContainer
            tags.clear()
            for (k in pdc.keys) {
                pdc.get(k, PersistentDataType.STRING)?.let { tags[k] = it }
            }
            if (meta is BlockStateMeta && meta.hasBlockState()) {
                heldState = meta.blockState
            }
            if (meta is BundleMeta) {
                bundleItems = meta.items.map { it.clone() }.toMutableList()
            }
            return true
        }
    }

    private companion object {
        val OWNER_KEY = NamespacedKey("betterantidupe", "adp_owner")
        val SIG_KEY = OwnershipKeys.signatureKeyFor(OWNER_KEY)

        inline fun <reified T> proxy(crossinline call: (String, Array<out Any?>) -> Any?): T =
            Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args ->
                call(m.name, args ?: emptyArray())
            } as T

        fun fakeInventory(slots: Array<ItemStack?>, type: InventoryType = InventoryType.CHEST): Inventory =
            proxy { method, args ->
                when (method) {
                    "getSize" -> slots.size
                    "getType" -> type
                    "getContents" -> slots
                    "getItem" -> slots[args[0] as Int]
                    "setItem" -> { slots[args[0] as Int] = args[1] as ItemStack?; null }
                    else -> null
                }
            }

        fun fakePlayer(
            id: UUID,
            slots: Array<ItemStack?>,
            cursorHolder: Array<ItemStack> = arrayOf(FakeStack(Material.AIR, 0)),
            topSlots: Array<ItemStack?> = arrayOfNulls(5),
            enderSlots: Array<ItemStack?> = arrayOfNulls(27)
        ): Player {
            val inv = proxy<PlayerInventory> { method, args ->
                when (method) {
                    "getSize" -> slots.size
                    "getContents" -> slots
                    "getItem" -> slots[args[0] as Int]
                    "setItem" -> { slots[args[0] as Int] = args[1] as ItemStack?; null }
                    else -> null
                }
            }
            val top = fakeInventory(topSlots, InventoryType.CRAFTING)
            val ender = fakeInventory(enderSlots, InventoryType.ENDER_CHEST)
            val view = proxy<InventoryView> { method, _ ->
                if (method == "getTopInventory") top else null
            }
            return proxy { method, args ->
                when (method) {
                    "getUniqueId" -> id
                    "getName" -> "Player"
                    "getInventory" -> inv
                    "getEnderChest" -> ender
                    "getItemOnCursor" -> cursorHolder[0]
                    "setItemOnCursor" -> { cursorHolder[0] = args[0] as ItemStack; null }
                    "getOpenInventory" -> view
                    else -> null
                }
            }
        }
    }

    private val plugin = proxy<Plugin> { method, _ ->
        if (method == "getLogger") Logger.getAnonymousLogger() else null
    }
    private val signer = MarkSigner(listOf(MarkSigner.newSecret()))
    private val otherSigner = MarkSigner(listOf(MarkSigner.newSecret()))
    private val manager = OwnershipManager(plugin, primaryKey = OWNER_KEY, signer = signer, acceptUnsigned = false)
    private val alice = UUID.randomUUID()
    private val bob = UUID.randomUUID()

    @Test
    fun `retagNested leaves forged, other-key and rejected unsigned marks untouched while reporting forged`() {
        val forged = FakeStack(Material.DIAMOND_BLOCK, 1, tags = mutableMapOf(
            OWNER_KEY to bob.toString(),
            SIG_KEY to "${signer.currentKeyId}:2:AAAAAAAAAAAAAAAA"
        ))
        val otherKey = FakeStack(Material.BEACON, 1, tags = mutableMapOf(
            OWNER_KEY to bob.toString(),
            SIG_KEY to otherSigner.sign(bob, Material.BEACON)
        ))
        val unsigned = FakeStack(Material.NETHERITE_INGOT, 1, tags = mutableMapOf(
            OWNER_KEY to bob.toString()
        ))
        val bobLegit = FakeStack(Material.EMERALD_BLOCK, 1).also { manager.setOwner(it, bob) }
        val unmarked = FakeStack(Material.GOLD_BLOCK, 1)

        val slots = arrayOf<ItemStack?>(forged, otherKey, unsigned, bobLegit, unmarked)
        val pot = proxy<DecoratedPot> { method, _ ->
            if (method == "getInventory") fakeInventory(slots) else null
        }
        val holder = FakeStack(Material.DECORATED_POT, 1, heldState = pot)

        var forgedAlerts = 0
        manager.onForgedMark = { _, _, _ -> forgedAlerts++ }

        // Read-only lookup must not mutate or trigger forged callbacks.
        assertEquals(bob, manager.firstNestedOwner(holder, alice) { true })
        assertEquals(0, forgedAlerts)
        assertEquals(bob, manager.getOwner(bobLegit))

        val res = manager.retagNested(holder, alice, { true })
        assertTrue(res.changed)
        assertEquals(bob, res.previousOwner)
        assertEquals(1, forgedAlerts)

        assertEquals(OwnershipManager.MarkState.FORGED, manager.readMark(slots[0]!!).state)
        assertEquals(OwnershipManager.MarkState.OTHER_KEY, manager.readMark(slots[1]!!).state)
        assertEquals(OwnershipManager.MarkState.UNSIGNED, manager.readMark(slots[2]!!).state)
        assertEquals(alice, manager.getOwner(slots[3]!!))
        assertEquals(alice, manager.getOwner(slots[4]!!))
    }

    @Test
    fun `scans cover non-Container BlockInventoryHolder, Campfire and BrushableBlock`() {
        val potItem = FakeStack(Material.DIAMOND_BLOCK, 2).also { manager.setOwner(it, alice) }
        val pot = proxy<DecoratedPot> { method, _ ->
            if (method == "getInventory") fakeInventory(arrayOf<ItemStack?>(potItem)) else null
        }
        val campfireSlots = arrayOf<ItemStack?>(FakeStack(Material.BEACON, 3).also { manager.setOwner(it, alice) })
        val campfire = proxy<Campfire> { method, args ->
            when (method) {
                "getSize" -> campfireSlots.size
                "getItem" -> campfireSlots[args[0] as Int]
                "setItem" -> { campfireSlots[args[0] as Int] = args[1] as ItemStack?; null }
                else -> null
            }
        }
        var brushItem: ItemStack? = FakeStack(Material.NETHER_STAR, 1).also { manager.setOwner(it, alice) }
        val brushable = proxy<BrushableBlock> { method, args ->
            when (method) {
                "getItem" -> brushItem
                "setItem" -> { brushItem = args[0] as ItemStack?; null }
                else -> null
            }
        }

        val emptyBrushable = proxy<BrushableBlock> { method, _ ->
            if (method == "getItem") null else null
        }
        val emptyBrushStack = FakeStack(Material.SUSPICIOUS_SAND, 1, heldState = emptyBrushable)

        val player = fakePlayer(alice, arrayOf(
            FakeStack(Material.DECORATED_POT, 1, heldState = pot),
            FakeStack(Material.CAMPFIRE, 1, heldState = campfire),
            FakeStack(Material.SUSPICIOUS_SAND, 1, heldState = brushable),
            emptyBrushStack
        ))
        val counts = manager.snapshotOwnedDeep(player, setOf(Material.DIAMOND_BLOCK, Material.BEACON, Material.NETHER_STAR))
        assertEquals(2, counts[Material.DIAMOND_BLOCK])
        assertEquals(3, counts[Material.BEACON])
        assertEquals(1, counts[Material.NETHER_STAR])
        assertFalse(manager.retagNested(emptyBrushStack, alice, { true }).changed)
    }

    @Test
    fun `stacked container multiplies read counts and avoids over-confiscating`() {
        val inner = FakeStack(Material.DIAMOND_BLOCK, 4).also { manager.setOwner(it, alice) }
        val slots = arrayOf<ItemStack?>(inner)
        val pot = proxy<DecoratedPot> { method, _ ->
            if (method == "getInventory") fakeInventory(slots) else null
        }
        val stacked = FakeStack(Material.DECORATED_POT, count = 3, heldState = pot)

        val tally = HashMap<Pair<UUID, Material>, Int>()
        manager.tallyOwners(stacked, { true }, tally)
        assertEquals(12, tally[alice to Material.DIAMOND_BLOCK])

        val player = fakePlayer(alice, arrayOf(stacked))
        assertEquals(12, manager.snapshotOwnedDeep(player, setOf(Material.DIAMOND_BLOCK))[Material.DIAMOND_BLOCK])

        // Wanting fewer than 3 copies refuses to mutate the stacked container in place.
        val tooSmall = mutableListOf<ItemStack>()
        assertEquals(0, manager.takeOwnedNested(stacked, alice, Material.DIAMOND_BLOCK, 2, tooSmall))
        assertEquals(4, slots[0]!!.amount)

        // Wanting 7 takes 2 from each of the 3 copies = 6 total, leaving 2 per copy.
        val taken = mutableListOf<ItemStack>()
        assertEquals(6, manager.takeOwnedNested(stacked, alice, Material.DIAMOND_BLOCK, 7, taken))
        assertEquals(6, taken.sumOf { it.amount })
        assertEquals(2, slots[0]!!.amount)
    }

    @Test
    fun `ForeignItem keeps immutable material and amount snapshots`() {
        val bobStack = FakeStack(Material.DIAMOND_BLOCK, count = 10).also { manager.setOwner(it, bob) }
        val player = fakePlayer(alice, arrayOf(bobStack))
        val foreign = manager.findForeignItemsDeep(player)
        assertEquals(1, foreign.size)
        bobStack.amount = 1
        assertEquals(Material.DIAMOND_BLOCK, foreign[0].material)
        assertEquals(10, foreign[0].amount)
    }

    @Test
    fun `ScanBudget stops runaway scans cleanly`() {
        val budget = OwnershipManager.ScanBudget(limit = 5)
        var consumed = 0
        repeat(20) { if (budget.tryConsume()) consumed++ }
        assertEquals(5, consumed)
        assertTrue(budget.truncated)
        assertFalse(budget.tryConsume())
    }

    @Test
    fun `boxes full of junk in the first slots do not hide the slots behind them`() {
        fun junkBox() = FakeStack(Material.BUNDLE, bundleItems = MutableList(27) {
            FakeStack(Material.BUNDLE, bundleItems = MutableList(64) { FakeStack(Material.STICK) })
        })
        val block = Material.DIAMOND_BLOCK
        val mine = FakeStack(block, 5).also { manager.setOwner(it, alice) }
        val foreign = FakeStack(Material.BEACON, 2).also { manager.setOwner(it, bob) }
        val forged = FakeStack(Material.NETHERITE_INGOT, tags = mutableMapOf(
            OWNER_KEY to bob.toString(),
            SIG_KEY to "${signer.currentKeyId}:2:AAAAAAAAAAAAAAAA"
        ))
        val slots = Array<ItemStack?>(41) { if (it < 36) junkBox() else null }
        slots[36] = mine
        slots[37] = foreign
        slots[38] = forged
        slots[39] = FakeStack(Material.GOLD_BLOCK, 3)
        val cursor = arrayOf<ItemStack>(FakeStack(block, 7).also { manager.setOwner(it, alice) })
        val grid = arrayOfNulls<ItemStack>(5)
        grid[1] = FakeStack(block, 1).also { manager.setOwner(it, alice) }
        val player = fakePlayer(alice, slots, cursorHolder = cursor, topSlots = grid)

        assertEquals(13, manager.countOwnedInInventoryDeep(player, block))
        assertEquals(13, manager.countAllInInventoryDeep(player, block))
        assertEquals(13, manager.snapshotOwnedDeep(player, setOf(block))[block])
        assertEquals(listOf(Material.BEACON), manager.findForeignItemsDeep(player).map { it.material })
        assertEquals(1, manager.findForgedDeep(player).size)

        val snap = manager.snapshotPlayerDeep(player, setOf(block))
        assertEquals(13, snap.ownedCounts[block])
        assertEquals(1, snap.foreignItems.size)
        assertEquals(1, snap.forged.size)

        val side = InventoryFlowHelper.snapshotSide(
            player, setOf(block, Material.BEACON), manager, { true }, includePersonalInputs = true
        )
        assertEquals(13, side.owners[alice to block])
        assertEquals(2, side.owners[bob to Material.BEACON])

        manager.claimUnmarked(player) { it == Material.GOLD_BLOCK }
        assertEquals(3, manager.countOwnedInInventoryDeep(player, Material.GOLD_BLOCK))
    }

    @Test
    fun `signing own marks reaches slots behind boxes full of junk`() {
        val lenient = OwnershipManager(plugin, primaryKey = OWNER_KEY, signer = signer, acceptUnsigned = true)
        val slots = Array<ItemStack?>(36) {
            FakeStack(Material.BUNDLE, bundleItems = MutableList(27) {
                FakeStack(Material.BUNDLE, bundleItems = MutableList(64) { FakeStack(Material.STICK) })
            })
        }
        slots[35] = FakeStack(Material.DIAMOND_BLOCK, tags = mutableMapOf(OWNER_KEY to alice.toString()))
        assertEquals(1, lenient.signOwnMarks(fakePlayer(alice, slots)))
        assertEquals(OwnershipManager.MarkState.SIGNED, lenient.readMark(slots[35]!!).state)
    }

    @Test
    fun `transmute source names include netherite horse, nautilus armor and spear but exclude blocks`() {
        assertEquals(listOf("DIAMOND_HORSE_ARMOR"), OwnershipManager.transmuteSourceNames("NETHERITE_HORSE_ARMOR"))
        assertEquals(listOf("DIAMOND_NAUTILUS_ARMOR"), OwnershipManager.transmuteSourceNames("NETHERITE_NAUTILUS_ARMOR"))
        assertEquals(listOf("DIAMOND_SPEAR"), OwnershipManager.transmuteSourceNames("NETHERITE_SPEAR"))
        assertTrue(OwnershipManager.transmuteSourceNames("NETHERITE_BLOCK").isEmpty())

        val horse = Material.getMaterial("NETHERITE_HORSE_ARMOR")
        val diamondHorse = Material.getMaterial("DIAMOND_HORSE_ARMOR")
        if (horse != null && diamondHorse != null) {
            val before = FakeStack(diamondHorse).also { manager.setOwner(it, alice) }
            val after = FakeStack(horse, tags = before.tags.toMutableMap())
            val mark = manager.readMark(after)
            assertEquals(OwnershipManager.MarkState.SIGNED, mark.state)
            assertEquals(alice, mark.trusted)
            assertTrue(mark.outdated)
        }
    }

    @Test
    fun `depth limit is consistent at the deepest level and excludes the next one across scans`() {
        fun wrapBundles(leaf: ItemStack, levels: Int): FakeStack {
            var cur = leaf
            repeat(levels) {
                cur = FakeStack(Material.BUNDLE, 1, bundleItems = mutableListOf(cur))
            }
            return cur as FakeStack
        }

        val deepest = OwnershipManager.MAX_RECURSION_DEPTH - 1
        val leafDeepest = FakeStack(Material.DIAMOND_BLOCK, 2).also { manager.setOwner(it, alice) }
        val wrappedDeepest = wrapBundles(leafDeepest, deepest)
        val leafTooDeep = FakeStack(Material.DIAMOND_BLOCK, 3).also { manager.setOwner(it, alice) }
        val wrappedTooDeep = wrapBundles(leafTooDeep, deepest + 1)

        val playerDeepest = fakePlayer(alice, arrayOf(wrappedDeepest))
        val playerTooDeep = fakePlayer(alice, arrayOf(wrappedTooDeep))

        assertEquals(2, manager.snapshotOwnedDeep(playerDeepest, setOf(Material.DIAMOND_BLOCK))[Material.DIAMOND_BLOCK])
        assertEquals(null, manager.snapshotOwnedDeep(playerTooDeep, setOf(Material.DIAMOND_BLOCK))[Material.DIAMOND_BLOCK])

        val tallyDeepest = HashMap<Pair<UUID, Material>, Int>()
        val tallyTooDeep = HashMap<Pair<UUID, Material>, Int>()
        manager.tallyOwners(wrappedDeepest, { true }, tallyDeepest)
        manager.tallyOwners(wrappedTooDeep, { true }, tallyTooDeep)
        assertEquals(2, tallyDeepest[alice to Material.DIAMOND_BLOCK])
        assertEquals(null, tallyTooDeep[alice to Material.DIAMOND_BLOCK])

        val forgedDeepest = FakeStack(Material.DIAMOND_BLOCK, 1, tags = mutableMapOf(
            OWNER_KEY to bob.toString(),
            SIG_KEY to "${signer.currentKeyId}:2:AAAAAAAAAAAAAAAA"
        ))
        val forgedTooDeep = forgedDeepest.clone()
        assertEquals(1, manager.findForgedDeep(fakePlayer(alice, arrayOf(wrapBundles(forgedDeepest, deepest)))).size)
        assertEquals(0, manager.findForgedDeep(fakePlayer(alice, arrayOf(wrapBundles(forgedTooDeep, deepest + 1)))).size)

        val foreignDeepest = FakeStack(Material.BEACON, 1).also { manager.setOwner(it, bob) }
        val foreignTooDeep = foreignDeepest.clone()
        assertEquals(1, manager.findForeignItemsDeep(fakePlayer(alice, arrayOf(wrapBundles(foreignDeepest, deepest)))).size)
        assertEquals(0, manager.findForeignItemsDeep(fakePlayer(alice, arrayOf(wrapBundles(foreignTooDeep, deepest + 1)))).size)

        val takeFromDeepest = wrapBundles(FakeStack(Material.DIAMOND_BLOCK, 2).also { manager.setOwner(it, alice) }, deepest)
        val takeFromTooDeep = wrapBundles(FakeStack(Material.DIAMOND_BLOCK, 2).also { manager.setOwner(it, alice) }, deepest + 1)
        assertEquals(2, manager.takeOwnedNested(takeFromDeepest, alice, Material.DIAMOND_BLOCK, 5))
        assertEquals(0, manager.takeOwnedNested(takeFromTooDeep, alice, Material.DIAMOND_BLOCK, 5))
    }

    @Test
    fun `claimUnmarked and deep count helpers cover cursor, crafting grid and nested items`() {
        val cursorHolder = arrayOf<ItemStack>(FakeStack(Material.DIAMOND_BLOCK, 2))
        val gridSlots = arrayOfNulls<ItemStack>(5)
        gridSlots[1] = FakeStack(Material.DIAMOND_BLOCK, 3)
        val nested = FakeStack(Material.BUNDLE, 1, bundleItems = mutableListOf(FakeStack(Material.DIAMOND_BLOCK, 4)))
        val invSlots = arrayOf<ItemStack?>(nested)
        val player = fakePlayer(alice, invSlots, cursorHolder = cursorHolder, topSlots = gridSlots)

        assertEquals(9, manager.countAllInInventoryDeep(player, Material.DIAMOND_BLOCK))
        assertEquals(0, manager.countOwnedInInventoryDeep(player, Material.DIAMOND_BLOCK))

        val claimed = manager.claimUnmarked(player) { it == Material.DIAMOND_BLOCK }
        assertEquals(9, claimed[Material.DIAMOND_BLOCK])
        assertEquals(9, manager.countOwnedInInventoryDeep(player, Material.DIAMOND_BLOCK))
    }

    @Test
    fun `retagging with a budget counts the contents of every box in a stack`() {
        val alice = UUID.randomUUID()
        fun boxes() = FakeStack(Material.BUNDLE, 3, bundleItems = mutableListOf(FakeStack(Material.BEACON, 2)))
        val enough = hashMapOf(Material.BEACON to 7)
        assertTrue(manager.retagNested(boxes(), alice, { true }, enough).changed)
        assertEquals(1, enough[Material.BEACON])
        assertFalse(manager.retagNested(boxes(), alice, { it == Material.BEACON }, hashMapOf(Material.BEACON to 5)).changed)
    }

    @Test
    fun `snapshotPlayerDeep handles signing, owned, foreign and forged in one pass and skips plain meta`() {
        val oldSecret = MarkSigner.newSecret()
        val rotatedSigner = MarkSigner(listOf(MarkSigner.newSecret(), oldSecret))
        val rotatingManager = OwnershipManager(plugin, primaryKey = OWNER_KEY, signer = rotatedSigner, acceptUnsigned = true)

        val plain = FakeStack(Material.STONE, 64)
        val outdatedOwn = FakeStack(Material.DIAMOND_BLOCK, 2, tags = mutableMapOf(
            OWNER_KEY to alice.toString(),
            SIG_KEY to MarkSigner(listOf(oldSecret)).sign(alice, Material.DIAMOND_BLOCK)
        ))
        val foreign = FakeStack(Material.BEACON, 1).also { rotatingManager.setOwner(it, bob) }
        val forged = FakeStack(Material.NETHERITE_INGOT, 1, tags = mutableMapOf(
            OWNER_KEY to bob.toString(),
            SIG_KEY to "${rotatedSigner.currentKeyId}:2:AAAAAAAAAAAAAAAA"
        ))
        val bundle = FakeStack(Material.BUNDLE, 1, bundleItems = mutableListOf(outdatedOwn, foreign, forged))
        val player = fakePlayer(alice, arrayOf(plain, bundle))

        val snap = rotatingManager.snapshotPlayerDeep(player, setOf(Material.DIAMOND_BLOCK, Material.BEACON), signOwn = true)
        assertEquals(0, plain.metaReads)
        assertEquals(2, snap.ownedCounts[Material.DIAMOND_BLOCK])
        assertEquals(1, snap.foreignItems.size)
        assertEquals(Material.BEACON, snap.foreignItems[0].material)
        assertEquals(1, snap.forged.size)
        assertEquals(Material.NETHERITE_INGOT, snap.forged[0].material)
        assertEquals(1L, rotatingManager.resigned.get())

        val bundleAfter = bundle.itemMeta as BundleMeta
        assertFalse(rotatingManager.readMark(bundleAfter.items[0]).outdated)
    }

    @Test
    fun `clearOwner skips meta write on unmarked items and preserves unrelated keys`() {
        val plain = FakeStack(Material.DIAMOND_BLOCK, 1)
        manager.clearOwner(plain)
        assertEquals(0, plain.metaReads)
        assertEquals(0, plain.metaWrites)

        val otherKey = NamespacedKey("otherplugin", "custom")
        val tagged = FakeStack(Material.DIAMOND_BLOCK, 1, tags = mutableMapOf(otherKey to "keep"))
        manager.clearOwner(tagged)
        assertEquals(0, tagged.metaWrites)
        assertEquals("keep", tagged.tags[otherKey])

        manager.setOwner(tagged, alice)
        val writesBefore = tagged.metaWrites
        manager.clearOwner(tagged)
        assertEquals(writesBefore + 1, tagged.metaWrites)
        assertEquals("keep", tagged.tags[otherKey])
        assertNull(manager.getOwner(tagged))
    }
}
