package com.esmpfun.antidupe.net

import com.esmpfun.antidupe.ledger.SulfurCubeAccess
import io.netty.channel.Channel
import io.netty.channel.ChannelDuplexHandler
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelPromise
import org.bukkit.NamespacedKey
import org.bukkit.block.Container
import org.bukkit.entity.Player
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
import org.bukkit.plugin.Plugin
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * Removes our PersistentDataContainer keys from items in client-bound packets. The server-side
 * item keeps its tag; only the copy sent over the wire is rewritten.
 *
 * Every server-internal type is resolved by reflection at runtime, so one jar covers the whole
 * supported version span. Editing an item deliberately goes through the public Bukkit API
 * (CraftItemStack plus PersistentDataContainer), which is stable across that span, leaving only
 * the packet plumbing version-fragile. Any reflection failure forwards the original packet
 * untouched rather than dropping it.
 */
class ReflectiveTagStripper(
    private val plugin: Plugin,
    private val logger: Logger,
    namespace: String,
    keys: Collection<String>,
    /**
     * Strip every plugin's PDC entries, not only ours. Can blank CIT resource packs and client
     * mods that read item data, hence [whitelistNamespaces].
     */
    private val stripAll: Boolean = false,
    /** Namespaces preserved in strict mode. Our own namespaces are never honored here. */
    whitelistNamespaces: Collection<String> = emptyList(),
) : TagStripAdapter {

    private val handlerName = "antidupe_tag_stripper"

    /** The NamespacedKeys we own, e.g. antidupepro:adp_owner. Matches OwnershipManager. */
    private val targetKeys: Set<NamespacedKey> = keys.map { raw ->
        if (raw.contains(':')) {
            val ns = raw.substringBefore(':'); val k = raw.substringAfter(':')
            NamespacedKey(ns.lowercase(), k.lowercase())
        } else NamespacedKey(namespace.lowercase(), raw.lowercase())
    }.toSet()

    private val whitelist: Set<String> = run {
        val ours = targetKeys.map { it.namespace }.toSet()
        val cleaned = whitelistNamespaces.map { it.lowercase().trim() }.filter { it.isNotEmpty() }.toSet()
        val rejected = cleaned intersect ours
        if (rejected.isNotEmpty()) {
            logger.warning("[TagStripper] In config.yml, strip_whitelist includes $rejected, which is this" +
                " plugin's own item data. That entry is ignored, because the hidden owner mark has to stay" +
                " hidden. The rest of your list still works.")
        }
        cleaned - ours
    }

    private val nmsItemClass = Class.forName("net.minecraft.world.item.ItemStack")
    // Spigot before 26.1 keeps a version in CraftBukkit's package (org.bukkit.craftbukkit.v1_21_R6),
    // so the package is taken from the running server rather than written out.
    private val craftItemStackClass =
        Class.forName("${org.bukkit.Bukkit.getServer().javaClass.`package`.name}.inventory.CraftItemStack")
    // 26.3 dropped the ItemStack overload and kept the ItemInstance one, which ItemStack implements.
    private val asBukkitCopy = runCatching { craftItemStackClass.getMethod("asBukkitCopy", nmsItemClass) }
        .getOrElse { craftItemStackClass.getMethod("asBukkitCopy", Class.forName("net.minecraft.world.item.ItemInstance")) }
    private val asNMSCopy = craftItemStackClass.getMethod("asNMSCopy", org.bukkit.inventory.ItemStack::class.java)

    // A plain item (no data at all beyond its type and count) has nothing to strip, and turning it
    // into a Bukkit copy on the network thread for every slot of every packet is costly.
    // Spigot before 26.1 scrambles both names, so there they are found by what they do.
    private val componentsPatch = runCatching { nmsItemClass.getMethod("getComponentsPatch") }.getOrNull()
        ?: nmsItemClass.methods.filter {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType.simpleName == "DataComponentPatch"
        }.singleOrNull()
    private val patchIsEmpty = componentsPatch?.returnType?.let { patchClass ->
        runCatching { patchClass.getMethod("isEmpty") }.getOrNull() ?: probePatchIsEmpty(patchClass)
    }

    /** The one no-argument boolean on the patch that is true for a plain item and false for a named one. */
    private fun probePatchIsEmpty(patchClass: Class<*>): java.lang.reflect.Method? = try {
        val plain = componentsPatch!!.invoke(asNMSCopy.invoke(null, org.bukkit.inventory.ItemStack(org.bukkit.Material.STONE)))
        val named = componentsPatch.invoke(asNMSCopy.invoke(null, org.bukkit.inventory.ItemStack(org.bukkit.Material.STONE).apply {
            itemMeta = itemMeta?.apply { setDisplayName("x") }
        }))
        patchClass.methods.filter {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType &&
                runCatching { it.invoke(plain) == true && it.invoke(named) == false }.getOrDefault(false)
        }.singleOrNull()
    } catch (e: Throwable) {
        null
    }

    private fun isPlainItem(nmsItem: Any): Boolean = try {
        val patch = componentsPatch?.invoke(nmsItem)
        patch != null && patchIsEmpty?.invoke(patch) == true
    } catch (e: Throwable) {
        false
    }

    // Block entities a client draws items for (shelves, campfires) send those items as raw NBT, in
    // their own update packet and inside chunk packets, with no ItemStack to strip.
    private val compoundTagClass: Class<*>? =
        listOf("net.minecraft.nbt.CompoundTag", "net.minecraft.nbt.NBTTagCompound")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    private val listTagClass: Class<*>? =
        listOf("net.minecraft.nbt.ListTag", "net.minecraft.nbt.NBTTagList")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    private val compoundEntries: Field? = compoundTagClass?.declaredFields
        ?.firstOrNull { !Modifier.isStatic(it.modifiers) && Map::class.java.isAssignableFrom(it.type) }
        ?.apply { isAccessible = true }
    private val listEntries: Field? = listTagClass?.declaredFields
        ?.firstOrNull { !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type) }
        ?.apply { isAccessible = true }
    private val compoundCopy: java.lang.reflect.Method? = compoundTagClass?.let { cls ->
        val candidates = cls.methods.filter {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType == cls
        }
        candidates.firstOrNull { it.name == "copy" } ?: candidates.firstOrNull { isDeepCopy(cls, it) }
    }

    /**
     * Spigot before 26.1 scrambles the name, and a shallow copy sits beside the deep one there.
     * Stripping a shallow copy would change the server's own tags, so only one that copies a
     * nested tag too will do.
     */
    private fun isDeepCopy(cls: Class<*>, method: java.lang.reflect.Method): Boolean = try {
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val parent = ctor.newInstance()
        val child = ctor.newInstance()
        @Suppress("UNCHECKED_CAST")
        (compoundEntries?.get(parent) as? MutableMap<String, Any>)?.put("t", child)
        val copied = (compoundEntries?.get(method.invoke(parent)) as? Map<*, *>)?.get("t")
        copied != null && copied !== child && cls.isInstance(copied)
    } catch (e: Throwable) {
        false
    }
    private val targetKeyNames: Set<String> = targetKeys.map { it.toString() }.toSet()

    // Spigot before 26.1 names some of these differently, so both names are listed.
    private val targetPackets = setOf(
        "ClientboundContainerSetSlotPacket", "PacketPlayOutSetSlot",
        "ClientboundContainerSetContentPacket", "PacketPlayOutWindowItems",
        "ClientboundSetEquipmentPacket", "PacketPlayOutEntityEquipment",
        "ClientboundSetEntityDataPacket", "PacketPlayOutEntityMetadata",   // dropped items AND item frames
        "ClientboundSetPlayerInventoryPacket",   // 1.21.2+ direct slot set
        "ClientboundSetCursorItemPacket",        // 1.21.2+ carried cursor item
    )

    /**
     * Item-bearing packets deliberately left unstripped. Villager offers are built by the villager,
     * never tagged by us, so only strict mode has anything to hide in them.
     */
    private val unstrippedUnlessStrict = setOf("ClientboundMerchantOffersPacket", "PacketPlayOutOpenWindowMerchant")

    private val instanceFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val recordFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val recordConstructorCache = ConcurrentHashMap<Class<*>, Constructor<*>>()

    /** Packet class names already logged as a passthrough/failure, so the warning fires once each. */
    private val loggedPacketNames = ConcurrentHashMap.newKeySet<String>()

    /**
     * A version rename could move an item-bearing packet out of [targetPackets] and the tag
     * would start leaking to clients with no signal at all; this turns that into one warning.
     * The name only shortlists a packet; it counts as item-bearing when an ItemStack is actually
     * reachable from its fields, so TakeItemEntity or SetHeldSlot, which carry ids and slot
     * numbers, stay quiet.
     */
    private fun looksItemBearing(packet: Class<*>): Boolean {
        val name = packet.simpleName
        val shortlisted = (name.startsWith("Clientbound") || name.startsWith("PacketPlayOut")) && (
            name.contains("Item") || name.contains("Slot") ||
            name.contains("Inventory") || name.contains("Equipment") ||
            name.contains("ContainerSetContent") || name.contains("Merchant") ||
            name.contains("Window") || name.contains("Metadata")
        )
        return shortlisted && reachesItemStack(packet, HashSet(), 0)
    }

    private val minecraftTypeName = Regex("net\\.minecraft\\.[\\w.$]+")

    /**
     * Follows field types, their generic arguments and superclasses within net.minecraft, a few
     * levels deep. Only reads declared types and never makes a field accessible: MerchantOffers
     * extends ArrayList, and touching java.util internals throws on modern Java.
     */
    private fun reachesItemStack(cls: Class<*>, seen: MutableSet<Class<*>>, depth: Int): Boolean {
        if (cls == nmsItemClass) return true
        if (depth > 3 || !seen.add(cls)) return false
        val typeNames = ArrayList<String>()
        cls.genericSuperclass?.let { typeNames.add(it.typeName) }
        var c: Class<*>? = cls
        while (c != null && c.name.startsWith("net.minecraft.")) {
            for (field in c.declaredFields) {
                if (!Modifier.isStatic(field.modifiers)) typeNames.add(field.genericType.typeName)
            }
            c = c.superclass
        }
        for (typeName in typeNames) {
            for (match in minecraftTypeName.findAll(typeName)) {
                val referenced = try {
                    Class.forName(match.value, false, cls.classLoader)
                } catch (e: Throwable) {
                    continue
                }
                if (reachesItemStack(referenced, seen, depth + 1)) return true
            }
        }
        return false
    }

    override fun inject(player: Player) {
        try {
            val channel = channelOf(player)
            channel.eventLoop().execute {
                if (channel.pipeline().get(handlerName) == null) {
                    channel.pipeline().addBefore("packet_handler", handlerName, StripHandler(player))
                }
            }
        } catch (e: Exception) {
            logger.warning("[TagStripper] Could not start hiding the owner mark from ${player.name}'s game" +
                " client, so they may be able to see it. Tracking and dupe detection still work as normal." +
                " Details: ${e.message}")
        }
    }

    override fun eject(player: Player) {
        try {
            val channel = channelOf(player)
            channel.eventLoop().execute {
                if (channel.pipeline().get(handlerName) != null) channel.pipeline().remove(handlerName)
            }
        } catch (e: Exception) {
            // channel already gone on quit, Netty drops the handler with it
        }
    }

    /**
     * CraftPlayer.getHandle().connection.connection.channel. Spigot before 26.1 scrambles those
     * field names, so each step is found by the field's type instead.
     */
    private fun channelOf(player: Player): Channel {
        val serverPlayer = player.javaClass.getMethod("getHandle").invoke(player)
        val gameListener = readFieldOfType(serverPlayer, LISTENER_TYPES)
            ?: error("no connection on ${serverPlayer.javaClass.name}")
        val connection = readFieldOfType(gameListener, CONNECTION_TYPES)
            ?: error("no connection on ${gameListener.javaClass.name}")
        return readFieldOfType(connection) { Channel::class.java.isAssignableFrom(it) } as? Channel
            ?: error("no channel on ${connection.javaClass.name}")
    }

    /**
     * Strict mode for the packet being written. A creative player's client sends its items back as
     * they are, so stripping other plugins' data from them would erase it on the server for good.
     * Our own mark is still hidden; it is put back when they leave creative.
     */
    private val strictNow: ThreadLocal<Boolean> = ThreadLocal.withInitial { stripAll }

    private inner class StripHandler(private val player: Player) : ChannelDuplexHandler() {
        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            strictNow.set(stripAll && runCatching { player.gameMode != org.bukkit.GameMode.CREATIVE }.getOrDefault(true))
            val name = msg.javaClass.simpleName
            val out = if (name == "ClientboundBundlePacket") {
                // A bundle wraps several packets sent as one unit, commonly a spawn plus its
                // SetEntityData. Without descending into it, a bundled SetEntityData or
                // container packet ships the tag straight through.
                try { rewriteBundle(msg) ?: msg } catch (e: Throwable) {
                    if (loggedPacketNames.add(name)) {
                        logger.warning("[TagStripper] Could not check part of what the server sent to a player," +
                            " so the hidden owner mark may show up in their game client. Tracking and dupe" +
                            " detection still work as normal. Details: ${e.message}")
                    }
                    msg
                }
            } else if (name in TAG_PACKETS) {
                try { rewriteTagPacket(msg) ?: msg } catch (e: Throwable) {
                    if (loggedPacketNames.add(name)) {
                        logger.warning("[TagStripper] Could not take the owner mark out of a shelf or campfire the" +
                            " server sent to a player, so it may show up in their game client. Tracking and dupe" +
                            " detection still work as normal. Please report this with your server version and" +
                            " these details: $name, ${e.message}")
                    }
                    msg
                }
            } else if (name in targetPackets) {
                try { rewritePacket(msg) ?: msg } catch (e: Throwable) {
                    if (loggedPacketNames.add(name)) {
                        logger.warning("[TagStripper] Could not take the owner mark out of something the server" +
                            " sent to a player, so it may show up in their game client. Tracking and dupe" +
                            " detection still work as normal. Please report this with your server version and" +
                            " these details: $name, ${e.message}")
                    }
                    msg
                }
            } else {
                // Runs inside the player's network pipeline, where anything thrown disconnects them.
                val expected = !stripAll && name in unstrippedUnlessStrict
                if (!expected && name !in loggedPacketNames && loggedPacketNames.add(name) &&
                    runCatching { looksItemBearing(msg.javaClass) }.getOrDefault(false)) {
                    logger.warning("[TagStripper] This server sends some item information in a way this version" +
                        " of BetterAntiDupe does not know about, so the hidden owner mark may show up in" +
                        " players' game clients. Tracking and dupe detection still work as normal. Please" +
                        " report this with your server version and this detail: $name")
                }
                msg
            }
            super.write(ctx, out, promise)
        }
    }

    /**
     * A bundle's members arrive via `subPackets()` and never reach the outer `write`; a rebuilt
     * bundle goes back through the bundle class's `Iterable` constructor.
     *
     * @return a fresh bundle if a member was stripped, else null (caller forwards the original).
     */
    private fun rewriteBundle(msg: Any): Any? {
        // subPackets() on Mojang names, a one-letter name on older Spigot.
        val accessor = msg.javaClass.methods.firstOrNull {
            it.parameterCount == 0 && Iterable::class.java.isAssignableFrom(it.returnType)
        } ?: return null
        val subPackets = accessor.invoke(msg) as? Iterable<*> ?: return null
        var changed = false
        val out = ArrayList<Any?>()
        for (p in subPackets) {
            val replaced = if (p != null && p.javaClass.simpleName in TAG_PACKETS) {
                try { rewriteTagPacket(p) } catch (e: Throwable) { null }
            } else if (p != null && p.javaClass.simpleName in targetPackets) {
                try { rewritePacket(p) } catch (e: Throwable) {
                    if (loggedPacketNames.add(p.javaClass.simpleName)) {
                        logger.warning("[TagStripper] Could not take the owner mark out of something the server" +
                            " sent to a player, so it may show up in their game client. Tracking and dupe" +
                            " detection still work as normal. Please report this with your server version and" +
                            " these details: ${p.javaClass.simpleName}, ${e.message}")
                    }
                    null
                }
            } else null
            if (replaced != null) { changed = true; out.add(replaced) } else out.add(p)
        }
        if (!changed) return null
        return msg.javaClass.getConstructor(Iterable::class.java).newInstance(out)
    }

    /** @return a new/mutated packet if a tracked item was stripped, else null (caller forwards original). */
    private fun rewritePacket(msg: Any): Any? {
        val cls = msg.javaClass
        val fields = instanceFieldCache.computeIfAbsent(cls) { collectInstanceFields(cls) }

        val replacements = HashMap<String, Any?>()
        for (f in fields) {
            val value = f.get(msg) ?: continue
            val replaced = rewriteValue(value) ?: continue
            replacements[f.name] = replaced
        }
        if (replacements.isEmpty()) return null

        return if (cls.isRecord) reconstructRecord(msg, cls, replacements)
        else reconstructOrMutate(msg, cls, fields, replacements)
    }

    private fun rewriteValue(value: Any): Any? = when {
        nmsItemClass.isInstance(value) -> stripItem(value)
        value is List<*> -> rewriteList(value)
        else -> null
    }

    private fun rewriteList(list: List<*>): Any? {
        var changed = false
        val out = ArrayList<Any?>(list.size)
        for (el in list) {
            val replaced = el?.let { rewriteElement(it) }
            if (replaced != null) { changed = true; out.add(replaced) } else out.add(el)
        }
        if (!changed) return null
        return coerceListType(list, out)
    }

    /** A Pair here is an equipment slot plus its item; a record is one entity-data entry. */
    private fun rewriteElement(el: Any): Any? = when {
        nmsItemClass.isInstance(el) -> stripItem(el)
        el.javaClass.name == "com.mojang.datafixers.util.Pair" -> rewritePair(el)
        el.javaClass.isRecord -> rewriteRecordElement(el)
        else -> null
    }

    private fun rewritePair(pair: Any): Any? {
        val c = pair.javaClass
        val second = c.getMethod("getSecond").invoke(pair) ?: return null
        if (!nmsItemClass.isInstance(second)) return null
        val newSecond = stripItem(second) ?: return null
        val first = c.getMethod("getFirst").invoke(pair)
        return c.getMethod("of", Any::class.java, Any::class.java).invoke(null, first, newSecond)
    }

    /**
     * An entity-data entry (SynchedEntityData.DataValue, or DataWatcher.c on older Spigot) is a
     * record whose value may be an item. Rebuilt through its canonical constructor, so no
     * component name is needed.
     */
    private fun rewriteRecordElement(record: Any): Any? {
        val cls = record.javaClass
        val fields = recordFields(cls) ?: return null
        var changed = false
        val values = fields.map { f ->
            val v = f.get(record)
            if (v != null && nmsItemClass.isInstance(v)) stripItem(v)?.also { changed = true } ?: v else v
        }
        if (!changed) return null
        return recordConstructor(cls).newInstance(*values.toTypedArray())
    }

    /**
     * A record's fields in component order. Read directly because older Spigot renames the
     * accessor methods, which leaves RecordComponent.getAccessor() null.
     */
    private fun recordFields(cls: Class<*>): List<Field>? {
        recordFieldsCache[cls]?.let { return it.ifEmpty { null } }
        val components = cls.recordComponents ?: return null
        if (components.isEmpty()) return null
        val fields = cls.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        val valid = fields.size == components.size &&
            !fields.indices.any { fields[it].type != components[it].type }
        if (!valid) {
            recordFieldsCache.putIfAbsent(cls, emptyList())
            return null
        }
        fields.forEach { it.isAccessible = true }
        recordFieldsCache.putIfAbsent(cls, fields)
        return fields
    }

    private fun recordConstructor(cls: Class<*>): Constructor<*> =
        recordConstructorCache.computeIfAbsent(cls) {
            it.getDeclaredConstructor(*it.recordComponents.map { rc -> rc.type }.toTypedArray())
                .apply { isAccessible = true }
        }

    /**
     * A block entity update carries one tag and is rebuilt around a stripped copy. A chunk carries
     * a list of them; the stripped copies are swapped into that list, since the chunk packet is
     * built for this send and rebuilding it would lose Paper's own state on it.
     */
    private fun rewriteTagPacket(msg: Any): Any? {
        val tagType = compoundTagClass ?: return null
        val cls = msg.javaClass
        val fields = instanceFieldCache.computeIfAbsent(cls) { collectInstanceFields(cls) }
        val tagField = fields.firstOrNull { it.type == tagType }
        if (tagField != null) {
            val stripped = strippedCopy(tagField.get(msg) ?: return null) ?: return null
            return if (cls.isRecord) reconstructRecord(msg, cls, mapOf(tagField.name to stripped))
                else reconstructOrMutate(msg, cls, fields, mapOf(tagField.name to stripped))
        }
        val dataField = fields.firstOrNull { it.type.simpleName == "ClientboundLevelChunkPacketData" } ?: return null
        val data = dataField.get(msg) ?: return null
        val dataFields = instanceFieldCache.computeIfAbsent(data.javaClass) { collectInstanceFields(data.javaClass) }
        val infoPrefix = data.javaClass.name + "$"
        val listField = dataFields.firstOrNull {
            List::class.java.isAssignableFrom(it.type) && it.genericType.typeName.contains(infoPrefix)
        } ?: return null
        @Suppress("UNCHECKED_CAST")
        val infos = listField.get(data) as? MutableList<Any?> ?: return null
        for (i in infos.indices) {
            val info = infos[i] ?: continue
            val infoFields = instanceFieldCache.computeIfAbsent(info.javaClass) { collectInstanceFields(info.javaClass) }
            val field = infoFields.firstOrNull { it.type == tagType || it.type == java.util.Optional::class.java } ?: continue
            val raw = field.get(info)
            val tag = if (raw is java.util.Optional<*>) raw.orElse(null) else raw
            val stripped = strippedCopy(tag ?: continue) ?: continue
            val value = if (raw is java.util.Optional<*>) java.util.Optional.of(stripped) else stripped
            if (info.javaClass.isRecord) infos[i] = reconstructRecord(info, info.javaClass, mapOf(field.name to value))
            else field.set(info, value)
        }
        return null
    }

    /** A copy of [tag] without our item data, or null when it holds none. */
    private fun strippedCopy(tag: Any): Any? {
        if (!tagHasKeys(tag, 0)) return null
        val copy = compoundCopy?.invoke(tag) ?: return null
        stripTag(copy, 0)
        return copy
    }

    private fun keyMatches(key: String): Boolean =
        if (strictNow.get()) key.substringBefore(':') !in whitelist else key in targetKeyNames

    private fun tagHasKeys(tag: Any?, depth: Int): Boolean {
        if (tag == null || depth > MAX_TAG_DEPTH) return false
        if (compoundTagClass?.isInstance(tag) == true) {
            val entries = compoundEntries?.get(tag) as? Map<*, *> ?: return false
            (entries[BUKKIT_VALUES]?.let { compoundEntries.get(it) } as? Map<*, *>)?.let { values ->
                if (values.keys.any { it is String && keyMatches(it) }) return true
            }
            return entries.values.any { tagHasKeys(it, depth + 1) }
        }
        if (listTagClass?.isInstance(tag) == true) {
            return (listEntries?.get(tag) as? List<*>)?.any { tagHasKeys(it, depth + 1) } == true
        }
        return false
    }

    private fun stripTag(tag: Any?, depth: Int) {
        if (tag == null || depth > MAX_TAG_DEPTH) return
        if (compoundTagClass?.isInstance(tag) == true) {
            @Suppress("UNCHECKED_CAST")
            val entries = compoundEntries?.get(tag) as? MutableMap<String, Any?> ?: return
            entries[BUKKIT_VALUES]?.let { values ->
                @Suppress("UNCHECKED_CAST")
                val valueMap = compoundEntries.get(values) as? MutableMap<String, Any?>
                valueMap?.keys?.removeIf { keyMatches(it) }
                if (valueMap != null && valueMap.isEmpty()) entries.remove(BUKKIT_VALUES)
            }
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val child = entry.value
                stripTag(child, depth + 1)
                if ((entry.key == "minecraft:custom_data" || entry.key == "custom_data") &&
                    compoundTagClass.isInstance(child)) {
                    val childMap = compoundEntries.get(child) as? Map<*, *>
                    if (childMap != null && childMap.isEmpty()) iter.remove()
                }
            }
        } else if (listTagClass?.isInstance(tag) == true) {
            (listEntries?.get(tag) as? List<*>)?.forEach { stripTag(it, depth + 1) }
        }
    }

    /** @return a fresh NMS item with the offending keys removed, or null if nothing to strip. */
    private fun stripItem(nmsItem: Any): Any? {
        if (isPlainItem(nmsItem)) return null
        val bukkit = asBukkitCopy.invoke(null, nmsItem) as org.bukkit.inventory.ItemStack
        if (!stripBukkitStack(bukkit, 0)) return null
        return asNMSCopy.invoke(null, bukkit)
    }

    private fun stripBukkitStack(stack: org.bukkit.inventory.ItemStack, depth: Int): Boolean {
        if (depth >= MAX_RECURSION_DEPTH || stack.type.isAir) return false
        if (!stack.hasItemMeta() && stack.type != SulfurCubeAccess.bucketMaterial) return false
        val meta = stack.itemMeta ?: return false
        var metaChanged = false

        val pdc = meta.persistentDataContainer
        val present: List<NamespacedKey> =
            if (strictNow.get()) pdc.keys.filter { it.namespace !in whitelist }
            else targetKeys.filter { pdc.keys.contains(it) }
        if (present.isNotEmpty()) {
            for (key in present) pdc.remove(key)
            metaChanged = true
        }

        if (meta is BlockStateMeta && meta.hasBlockState()) {
            val state = meta.blockState
            if (state is Container) {
                val inv = state.inventory
                var stateChanged = false
                for (slot in 0 until inv.size) {
                    val inner = inv.getItem(slot) ?: continue
                    if (stripBukkitStack(inner, depth + 1)) {
                        inv.setItem(slot, inner)
                        stateChanged = true
                    }
                }
                if (stateChanged) {
                    meta.blockState = state
                    metaChanged = true
                }
            }
        }

        if (meta is BundleMeta) {
            val items = meta.items.map { it.clone() }
            var bundleChanged = false
            for (inner in items) {
                if (stripBukkitStack(inner, depth + 1)) bundleChanged = true
            }
            if (bundleChanged) {
                meta.setItems(items)
                metaChanged = true
            }
        }

        if (metaChanged) stack.itemMeta = meta

        var changed = metaChanged
        // After stack.itemMeta = meta, which would otherwise put the old component value back.
        SulfurCubeAccess.absorbedItem(stack)?.let { inner ->
            if (stripBukkitStack(inner, depth + 1) && SulfurCubeAccess.setAbsorbedItem(stack, inner)) {
                changed = true
            }
        }
        return changed
    }

    private fun reconstructRecord(msg: Any, cls: Class<*>, replacements: Map<String, Any?>): Any {
        val fields = recordFields(cls) ?: error("unexpected record layout in ${cls.simpleName}")
        val args = fields.map { f -> if (replacements.containsKey(f.name)) replacements[f.name] else f.get(msg) }
        return recordConstructor(cls).newInstance(*args.toTypedArray())
    }

    /** Rebuilds the packet through a matching constructor so a shared broadcast packet is never mutated in place. */
    private fun reconstructOrMutate(
        msg: Any, cls: Class<*>, fields: List<Field>, replacements: Map<String, Any?>,
    ): Any {
        val values = fields.map { if (replacements.containsKey(it.name)) replacements[it.name] else it.get(msg) }
        // A field can be declared wider than the constructor takes (List against NonNullList on
        // 1.21.0 and 1.21.1), so the value itself is checked too.
        val ctor = cls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == fields.size &&
                c.parameterTypes.zip(fields).withIndex().all { (i, pf) ->
                    val (p, f) = pf
                    p.isAssignableFrom(f.type) || (!p.isPrimitive && values[i] != null && p.isInstance(values[i]))
                }
        }
        if (ctor != null) {
            ctor.isAccessible = true
            return ctor.newInstance(*values.toTypedArray())
        }
        if (loggedPacketNames.add("ctor:${cls.simpleName}")) {
            logger.warning("[TagStripper] Could not rebuild ${cls.simpleName} without mutating the shared" +
                " packet; forwarding untouched so exempt players keep seeing marks.")
        }
        return msg
    }

    /**
     * The field's concrete list type must be preserved: a NonNullList has to stay a NonNullList.
     * Built through its (List, default) constructor, which older Spigot leaves unscrambled.
     */
    private fun coerceListType(original: List<*>, out: List<Any?>): Any {
        if (original.javaClass.simpleName == "NonNullList") {
            val ctor = original.javaClass.declaredConstructors.first {
                it.parameterCount == 2 && it.parameterTypes[0] == List::class.java
            }
            ctor.isAccessible = true
            val fallback = collectInstanceFields(original.javaClass)
                .firstOrNull { it.type == Any::class.java }?.get(original)
            return ctor.newInstance(ArrayList(out), fallback)
        }
        return out
    }

    private fun collectInstanceFields(cls: Class<*>): List<Field> {
        val result = ArrayList<Field>()
        var c: Class<*>? = cls
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (Modifier.isStatic(f.modifiers) || f.isSynthetic) continue
                f.isAccessible = true
                result.add(f)
            }
            c = c.superclass
        }
        return result
    }

    private fun readFieldOfType(target: Any, simpleNames: Set<String>): Any? =
        readFieldOfType(target) { it.simpleName in simpleNames }

    private fun readFieldOfType(target: Any, matches: (Class<*>) -> Boolean): Any? {
        var c: Class<*>? = target.javaClass
        while (c != null && c != Any::class.java) {
            val f = c.declaredFields.firstOrNull { !Modifier.isStatic(it.modifiers) && matches(it.type) }
            if (f != null) { f.isAccessible = true; return f.get(target) }
            c = c.superclass
        }
        return null
    }

    private companion object {
        const val MAX_RECURSION_DEPTH = 10
        const val MAX_TAG_DEPTH = 32
        /** Where Bukkit keeps plugin item data inside the item's custom data. */
        const val BUKKIT_VALUES = "PublicBukkitValues"
        val TAG_PACKETS = setOf(
            "ClientboundBlockEntityDataPacket", "PacketPlayOutTileEntityData",
            "ClientboundLevelChunkWithLightPacket", "PacketPlayOutMapChunk"
        )
        val LISTENER_TYPES = setOf("ServerGamePacketListenerImpl", "PlayerConnection")
        val CONNECTION_TYPES = setOf("Connection", "NetworkManager")
    }
}
