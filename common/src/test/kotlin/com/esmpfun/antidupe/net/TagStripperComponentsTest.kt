package com.esmpfun.antidupe.net

import org.bukkit.NamespacedKey
import java.lang.reflect.InvocationTargetException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TagStripperComponentsTest {

    @Test
    fun `TagKeyPolicy normalizes keys, rejects own namespace from whitelist, and unwraps causes`() {
        val policy = TagKeyPolicy.create(
            namespace = "BetterAntiDupe",
            keys = listOf("adp_owner", "CustomNS:Mark_Sig"),
            stripAll = true,
            whitelistNamespaces = listOf("itemsadder", "betterantidupe", "CUSTOMNS", "  ")
        )
        assertEquals(setOf("betterantidupe", "customns"), policy.protectedNamespaces)
        assertEquals(setOf("betterantidupe", "customns"), policy.rejectedWhitelistEntries)
        assertEquals(setOf("itemsadder"), policy.whitelist)
        assertTrue(policy.matchesKeyName("betterantidupe:adp_owner", strict = false))
        assertFalse(policy.matchesKeyName("itemsadder:id", strict = false))
        assertFalse(policy.matchesKeyName("itemsadder:id", strict = true))
        assertTrue(policy.matchesKeyName("otherplugin:data", strict = true))
        assertTrue(policy.matchesKey(NamespacedKey("betterantidupe", "adp_owner"), strict = true))

        val wrapped = InvocationTargetException(IllegalStateException("inner boom"))
        assertEquals("IllegalStateException: inner boom", describeCause(wrapped))
        assertEquals("IllegalStateException", describeCause(InvocationTargetException(IllegalStateException())))
    }

    private class FakeCompound(val map: MutableMap<String, Any?> = LinkedHashMap()) {
        fun deepCopy(): FakeCompound = FakeCompound(map.entries.associateTo(LinkedHashMap()) { (k, v) ->
            k to when (v) {
                is FakeCompound -> v.deepCopy()
                is FakeList -> v.deepCopy()
                else -> v
            }
        })
    }

    private class FakeList(val items: MutableList<Any?> = ArrayList()) {
        fun deepCopy(): FakeList = FakeList(items.map { v ->
            when (v) {
                is FakeCompound -> v.deepCopy()
                is FakeList -> v.deepCopy()
                else -> v
            }
        }.toMutableList())
    }

    private fun nbtStripper() = NbtTreeStripper(
        isCompound = { it is FakeCompound },
        isList = { it is FakeList },
        compoundEntries = { (it as FakeCompound).map },
        listEntries = { (it as FakeList).items },
        deepCopy = { (it as FakeCompound).deepCopy() },
        maxDepth = 8
    )

    @Test
    fun `NbtTreeStripper guards non-compound PublicBukkitValues, cleans empty custom_data, and keeps original immutable`() {
        val stripper = nbtStripper()
        val nonCompound = FakeCompound(mutableMapOf("PublicBukkitValues" to "not-a-compound"))
        assertNull(stripper.strippedCopy(nonCompound) { it == "antidupepro:adp_owner" })

        val customData = FakeCompound(mutableMapOf(
            "PublicBukkitValues" to FakeCompound(mutableMapOf("antidupepro:adp_owner" to "uuid"))
        ))
        val root = FakeCompound(mutableMapOf("minecraft:custom_data" to customData))
        val stripped = assertNotNull(stripper.strippedCopy(root) { it == "antidupepro:adp_owner" }) as FakeCompound

        // Empty custom_data compound is removed from the copy.
        assertFalse(stripped.map.containsKey("minecraft:custom_data"))
        // Original tag is completely untouched.
        assertTrue(root.map.containsKey("minecraft:custom_data"))
        val origValues = (customData.map["PublicBukkitValues"] as FakeCompound).map
        assertEquals("uuid", origValues["antidupepro:adp_owner"])
    }

    private class FakeItem(val id: String, val marked: Boolean)
    private class FakeBundlePacket(val packets: Iterable<Any?>) {
        fun subPackets(): Iterable<Any?> = packets
    }
    private class NarrowCtorPacket(items: ArrayList<FakeItem>) {
        val items: List<FakeItem> = items
    }
    // Extends a JDK class like Minecraft's own list does, whose fields Java keeps closed.
    private class NonNullList(private val list: List<Any?>, private val defaultValue: Any?) : AbstractMutableList<Any?>() {
        fun fallback() = defaultValue
        override val size: Int get() = list.size
        override fun get(index: Int): Any? = list[index]
        override fun set(index: Int, element: Any?): Any? = throw UnsupportedOperationException()
        override fun add(index: Int, element: Any?) = throw UnsupportedOperationException()
        override fun removeAt(index: Int): Any? = throw UnsupportedOperationException()
    }
    private class NonNullListPacket(val items: NonNullList)
    private class FakeTagPacket(val tag: FakeCompound)

    private class FakeChunkPacket(val data: ClientboundLevelChunkPacketData)
    private class ClientboundLevelChunkPacketData(val infos: MutableList<BlockEntityInfo?>) {
        class BlockEntityInfo(val id: Int, val tag: FakeCompound)
    }

    @Test
    fun `PacketGraphRewriter handles nested bundles, narrow ctors, lazy copy and chunk final fields`() {
        val errors = mutableListOf<String>()
        val unknowns = mutableListOf<String>()
        val rewriter = PacketGraphRewriter(
            nmsItemClass = FakeItem::class.java,
            compoundTagClass = FakeCompound::class.java,
            targetPackets = setOf("NarrowCtorPacket", "NonNullListPacket"),
            tagPackets = setOf("FakeTagPacket", "FakeChunkPacket"),
            stripItem = { obj ->
                val item = obj as FakeItem
                if (item.marked) FakeItem(item.id, marked = false) else null
            },
            stripTag = { obj ->
                val c = obj as FakeCompound
                if (c.map.containsKey("mark")) FakeCompound(LinkedHashMap(c.map).apply { remove("mark") }) else null
            },
            looksItemBearing = { it.simpleName == "UnknownItemBearing" },
            onPacketError = { kind, name, cause -> errors += "$kind:$name:${cause.message}" },
            onUnknownItemPacket = { unknowns += it },
            onRebuildFailed = { errors += "rebuild:$it" }
        )

        // Unchanged list returns the exact original packet instance.
        val cleanListPacket = NarrowCtorPacket(arrayListOf(FakeItem("a", false)))
        assertSame(cleanListPacket, rewriter.rewriteOutgoing(cleanListPacket))

        // Narrow constructor parameter (ArrayList vs declared List) rebuilds cleanly.
        val dirtyListPacket = NarrowCtorPacket(arrayListOf(FakeItem("a", true)))
        val rebuiltList = rewriter.rewriteOutgoing(dirtyListPacket) as NarrowCtorPacket
        assertTrue(rebuiltList !== dirtyListPacket)
        assertFalse(rebuiltList.items[0].marked)
        assertTrue(dirtyListPacket.items[0].marked)

        val fallback = FakeItem("air", false)
        val rebuiltNonNull = rewriter.rewriteOutgoing(
            NonNullListPacket(NonNullList(listOf(FakeItem("a", true)), fallback))
        ) as NonNullListPacket
        assertFalse((rebuiltNonNull.items[0] as FakeItem).marked)
        assertSame(fallback, rebuiltNonNull.items.fallback())

        // Nested ClientboundBundlePacket parity (using exact route name).
        val tagPacket = FakeTagPacket(FakeCompound(mutableMapOf("mark" to true, "keep" to 1)))
        val innerBundle = FakeBundlePacket(listOf(tagPacket))
        val rebuiltBundle = rewriter.rewriteBundle(innerBundle, 0) as FakeBundlePacket
        val rebuiltTag = rebuiltBundle.subPackets().single() as FakeTagPacket
        assertFalse(rebuiltTag.tag.map.containsKey("mark"))
        assertEquals(1, rebuiltTag.tag.map["keep"])
        assertTrue(tagPacket.tag.map.containsKey("mark"))

        // Chunk BlockEntityInfo reconstruction replaces list element without mutating original final field.
        val originalInfo = ClientboundLevelChunkPacketData.BlockEntityInfo(1, FakeCompound(mutableMapOf("mark" to true)))
        val secondInfo = ClientboundLevelChunkPacketData.BlockEntityInfo(2, FakeCompound(mutableMapOf("mark" to true)))
        val chunkData = ClientboundLevelChunkPacketData(mutableListOf(originalInfo, secondInfo))
        rewriter.rewriteChunkData(chunkData, FakeCompound::class.java)
        val newFirst = chunkData.infos[0] as ClientboundLevelChunkPacketData.BlockEntityInfo
        val newSecond = chunkData.infos[1] as ClientboundLevelChunkPacketData.BlockEntityInfo
        assertTrue(newFirst !== originalInfo)
        assertTrue(originalInfo.tag.map.containsKey("mark"))
        assertFalse(newFirst.tag.map.containsKey("mark"))
        assertFalse(newSecond.tag.map.containsKey("mark"))
        assertTrue(errors.isEmpty())
    }

    @Test
    fun `NbtTreeStripper strict mode keeps top-level block-entity PublicBukkitValues and strips inside custom_data`() {
        val stripper = nbtStripper()
        val blockEntityTag = FakeCompound(mutableMapOf(
            "PublicBukkitValues" to FakeCompound(mutableMapOf("otherplugin:block_flag" to "keep-me")),
            "minecraft:custom_data" to FakeCompound(mutableMapOf(
                "PublicBukkitValues" to FakeCompound(mutableMapOf("otherplugin:item_data" to "strip-me"))
            ))
        ))
        val result = assertNotNull(
            stripper.strippedCopy(blockEntityTag, strict = true) { key, isStrict ->
                key == "antidupepro:adp_owner" || (isStrict && key.startsWith("otherplugin:"))
            }
        ) as FakeCompound
        assertTrue(result.map.containsKey("PublicBukkitValues"), "Top-level block-entity PublicBukkitValues must stay intact")
        assertFalse(result.map.containsKey("minecraft:custom_data"), "Nested custom_data should be stripped and removed when empty")
    }

    @Test
    fun `PacketGraphRewriter invokes inspection and strip callbacks`() {
        var inspected = 0
        var stripped = 0
        val rewriter = PacketGraphRewriter(
            nmsItemClass = FakeItem::class.java,
            compoundTagClass = FakeCompound::class.java,
            targetPackets = setOf("NarrowCtorPacket"),
            tagPackets = setOf("FakeTagPacket"),
            stripItem = { obj ->
                val item = obj as FakeItem
                if (item.marked) FakeItem(item.id, marked = false) else null
            },
            stripTag = { obj ->
                val c = obj as FakeCompound
                if (c.map.containsKey("mark")) FakeCompound(LinkedHashMap(c.map).apply { remove("mark") }) else null
            },
            looksItemBearing = { false },
            onPacketError = { _, _, _ -> },
            onUnknownItemPacket = {},
            onRebuildFailed = {},
            onPacketInspected = { inspected++ },
            onTagStripped = { stripped++ }
        )
        rewriter.rewriteOutgoing(NarrowCtorPacket(arrayListOf(FakeItem("a", false))))
        rewriter.rewriteOutgoing(NarrowCtorPacket(arrayListOf(FakeItem("b", true))))
        rewriter.rewriteOutgoing(FakeTagPacket(FakeCompound(mutableMapOf("mark" to true))))
        assertEquals(3, inspected)
        assertEquals(1, stripped)
    }

    private interface FakeText
    private interface HoverEvent
    @JvmRecord private data class ShowItem(val item: FakeItem) : HoverEvent
    private class TextStyle(@JvmField val hover: HoverEvent?) {
        fun with(hover: HoverEvent?): TextStyle = TextStyle(hover)
    }
    private open class Contents
    private class Translated(@JvmField val key: String, @JvmField val fallback: String?, @JvmField val args: Array<Any?>) : Contents()
    private class Text(
        @JvmField val contents: Contents, @JvmField val siblings: List<FakeText>, @JvmField val style: TextStyle
    ) : FakeText
    @JvmRecord private data class ChatPacket(val content: FakeText, val overlay: Boolean)
    private class OptionalChatPacket(@JvmField val content: java.util.Optional<FakeText>)

    private fun itemText(marked: Boolean) = Text(Contents(), emptyList(), TextStyle(ShowItem(FakeItem("x", marked))))

    @Test
    fun `an item shown in chat loses its mark wherever it sits, and other text is passed on as it is`() {
        val texts = ComponentRewriter(FakeText::class.java, FakeItem::class.java) {
            val item = it as FakeItem
            if (item.marked) FakeItem(item.id, marked = false) else null
        }
        val rewriter = PacketGraphRewriter(
            nmsItemClass = FakeItem::class.java, compoundTagClass = null, targetPackets = emptySet(), tagPackets = emptySet(),
            stripItem = { null }, stripTag = { null }, looksItemBearing = { false },
            onPacketError = { _, _, e -> throw e }, onUnknownItemPacket = {}, onRebuildFailed = { error(it) },
            componentClass = FakeText::class.java, stripText = { texts.rewrite(it, null) }
        )
        fun shown(t: FakeText) = ((t as Text).style.hover as ShowItem).item.marked

        val plain = ChatPacket(itemText(false), true)
        assertSame(plain, rewriter.rewriteOutgoing(plain))

        val death = Text(Translated("death", null, arrayOf("Steve", itemText(true))), listOf(itemText(true), itemText(false)), TextStyle(null))
        val out = rewriter.rewriteOutgoing(ChatPacket(death, true)) as ChatPacket
        assertTrue(out.overlay)
        val text = out.content as Text
        val args = (text.contents as Translated).args
        assertEquals("Steve", args[0])
        assertFalse(shown(args[1] as FakeText))
        assertFalse(shown(text.siblings[0]))
        assertSame(death.siblings[1], text.siblings[1])
        assertTrue(shown((death.contents as Translated).args[1] as FakeText), "the server's own text must not change")

        val optional = rewriter.rewriteOutgoing(OptionalChatPacket(java.util.Optional.of(itemText(true)))) as OptionalChatPacket
        assertFalse(shown(optional.content.get()))
    }
}
