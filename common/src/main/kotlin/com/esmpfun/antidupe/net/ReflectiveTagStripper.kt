package com.esmpfun.antidupe.net

import com.esmpfun.antidupe.ledger.OwnershipManager
import com.esmpfun.antidupe.ledger.SulfurCubeAccess
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelOutboundHandlerAdapter
import io.netty.channel.ChannelPromise
import org.bukkit.Material
import org.bukkit.NamespacedKey
import org.bukkit.block.BrushableBlock
import org.bukkit.block.Campfire
import org.bukkit.entity.Player
import org.bukkit.inventory.BlockInventoryHolder
import org.bukkit.inventory.ItemStack
import org.bukkit.inventory.MerchantRecipe
import org.bukkit.inventory.meta.BlockStateMeta
import org.bukkit.inventory.meta.BundleMeta
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.LongAdder
import java.util.logging.Level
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
    private val logger: Logger,
    private val serverVersion: String,
    namespace: String,
    keys: Collection<String>,
    /**
     * Strip every plugin's PDC entries, not only ours. Can blank CIT resource packs and client
     * mods that read item data, hence [whitelistNamespaces].
     */
    stripAll: Boolean = false,
    /** Namespaces preserved in strict mode. Our own namespaces are never honored here. */
    whitelistNamespaces: Collection<String> = emptyList(),
) : TagStripAdapter {

    private val handlerName = "antidupe_tag_stripper"

    private val policy = TagKeyPolicy.create(namespace, keys, stripAll, whitelistNamespaces).also { p ->
        if (p.rejectedWhitelistEntries.isNotEmpty()) {
            logger.warning("[TagStripper] In config.yml, strip_whitelist includes ${p.rejectedWhitelistEntries}, which is this" +
                " plugin's own item data. That entry is ignored, because the hidden owner mark has to stay" +
                " hidden. The rest of your list still works.")
        }
    }

    private val nmsItemClass = Class.forName("net.minecraft.world.item.ItemStack")
    private val nmsItemInstanceClass: Class<*>? = runCatching {
        Class.forName("net.minecraft.world.item.ItemInstance")
    }.getOrNull()
    // Spigot before 26.1 keeps a version in CraftBukkit's package (org.bukkit.craftbukkit.v1_21_R6),
    // so the package is taken from the running server rather than written out.
    private val craftItemStackClass =
        Class.forName("${org.bukkit.Bukkit.getServer().javaClass.`package`.name}.inventory.CraftItemStack")
    // 26.3 dropped the ItemStack overload and kept the ItemInstance one, which ItemStack implements.
    private val asBukkitCopy = runCatching { craftItemStackClass.getMethod("asBukkitCopy", nmsItemClass) }
        .getOrElse { craftItemStackClass.getMethod("asBukkitCopy", Class.forName("net.minecraft.world.item.ItemInstance")) }
    private val asNMSCopy = craftItemStackClass.getMethod("asNMSCopy", ItemStack::class.java)

    // A plain item (no data at all beyond its type and count) has nothing to strip, and turning it
    // into a Bukkit copy on the network thread for every slot of every packet is costly.
    // Spigot before 26.1 scrambles both names, so there they are found by what they do.
    private val componentsPatch: Method? = runCatching { nmsItemClass.getMethod("getComponentsPatch") }.getOrNull()
        ?: nmsItemClass.methods.filter {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType.simpleName == "DataComponentPatch"
        }.singleOrNull()
    private val emptyPatchInstance: Any? = componentsPatch?.returnType?.let { patchClass ->
        runCatching {
            patchClass.declaredFields.firstOrNull {
                Modifier.isStatic(it.modifiers) && it.type == patchClass && it.name == "EMPTY"
            }?.apply { isAccessible = true }?.get(null)
        }.getOrNull()
    }
    private val patchIsEmpty: Method? = componentsPatch?.returnType?.let { patchClass ->
        runCatching { patchClass.getMethod("isEmpty") }.getOrNull() ?: probePatchIsEmpty(patchClass)
    }
    private val patchEntrySet: Method? = componentsPatch?.returnType?.let { patchClass ->
        val candidate = runCatching { patchClass.getMethod("entrySet") }.getOrNull() ?: return@let null
        if (probeRelevantComponentFilter(candidate)) candidate else null
    }

    /** The one no-argument boolean on the patch that is true for a plain item and false for a named one. */
    private fun probePatchIsEmpty(patchClass: Class<*>): Method? = try {
        val plain = componentsPatch!!.invoke(asNMSCopy.invoke(null, ItemStack(Material.STONE)))
        val named = componentsPatch.invoke(asNMSCopy.invoke(null, ItemStack(Material.STONE).apply {
            itemMeta = itemMeta?.apply { setDisplayName("x") }
        }))
        patchClass.methods.filter {
            it.parameterCount == 0 && !Modifier.isStatic(it.modifiers) && it.returnType == Boolean::class.javaPrimitiveType &&
                runCatching { it.invoke(plain) == true && it.invoke(named) == false }.getOrDefault(false)
        }.singleOrNull()
    } catch (_: Throwable) {
        null
    }

    /** Self-tests that DataComponentPatch.entrySet() exposes readable `namespace:key` names before enabling the filter. */
    private fun probeRelevantComponentFilter(entrySetMethod: Method): Boolean = try {
        val getter = componentsPatch ?: return false
        val plainStone = ItemStack(Material.STONE)
        val renamedStone = ItemStack(Material.STONE).apply {
            itemMeta = itemMeta?.apply { setDisplayName("renamed") }
        }
        val markedStone = ItemStack(Material.STONE).apply {
            val meta = itemMeta ?: return false
            val key = policy.targetKeys.firstOrNull() ?: NamespacedKey("betterantidupe", "adp_owner")
            meta.persistentDataContainer.set(key, org.bukkit.persistence.PersistentDataType.STRING, "test")
            itemMeta = meta
        }
        val plainPatch = getter.invoke(asNMSCopy.invoke(null, plainStone)) ?: return false
        val renamedPatch = getter.invoke(asNMSCopy.invoke(null, renamedStone)) ?: return false
        val markedPatch = getter.invoke(asNMSCopy.invoke(null, markedStone)) ?: return false

        val plainCanSkip = !patchMayHoldHiddenData(plainPatch, entrySetMethod)
        val renamedCanSkip = !patchMayHoldHiddenData(renamedPatch, entrySetMethod)
        val markedMustInspect = patchMayHoldHiddenData(markedPatch, entrySetMethod)
        plainCanSkip && renamedCanSkip && markedMustInspect
    } catch (_: Throwable) {
        false
    }

    private fun patchMayHoldHiddenData(patch: Any, entrySetMethod: Method): Boolean {
        val entries = entrySetMethod.invoke(patch) as? Set<*> ?: return true
        for (raw in entries) {
            val entry = raw as? Map.Entry<*, *> ?: return true
            val keyName = entry.key?.toString() ?: return true
            if (!keyName.contains(':')) return true
            val shortName = keyName.substringAfter(':')
            if (shortName in RELEVANT_COMPONENT_NAMES) return true
        }
        return false
    }

    private fun canSkipItem(nmsItem: Any): Boolean = try {
        val getter = componentsPatch ?: return false
        val patch = getter.invoke(nmsItem) ?: return false
        if (emptyPatchInstance != null && (patch === emptyPatchInstance || patch == emptyPatchInstance)) return true
        if (patchIsEmpty?.invoke(patch) == true) return true
        val entrySet = patchEntrySet
        if (entrySet != null && !patchMayHoldHiddenData(patch, entrySet)) return true
        false
    } catch (_: Throwable) {
        false
    }

    // Block entities a client draws items for (shelves, campfires, pots) send those items as raw NBT,
    // in their own update packet and inside chunk packets, with no ItemStack to strip.
    private val compoundTagClass: Class<*>? =
        listOf("net.minecraft.nbt.CompoundTag", "net.minecraft.nbt.NBTTagCompound")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    private val listTagClass: Class<*>? =
        listOf("net.minecraft.nbt.ListTag", "net.minecraft.nbt.NBTTagList")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    private val compoundEntriesField: Field? = compoundTagClass?.declaredFields
        ?.firstOrNull { !Modifier.isStatic(it.modifiers) && Map::class.java.isAssignableFrom(it.type) }
        ?.apply { isAccessible = true }
    private val listEntriesField: Field? = listTagClass?.declaredFields
        ?.firstOrNull { !Modifier.isStatic(it.modifiers) && List::class.java.isAssignableFrom(it.type) }
        ?.apply { isAccessible = true }
    private val compoundCopy: Method? = compoundTagClass?.let { cls ->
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
    private fun isDeepCopy(cls: Class<*>, method: Method): Boolean = try {
        val ctor = cls.getDeclaredConstructor().apply { isAccessible = true }
        val parent = ctor.newInstance()
        val child = ctor.newInstance()
        @Suppress("UNCHECKED_CAST")
        (compoundEntriesField?.get(parent) as? MutableMap<String, Any>)?.put("t", child)
        val copied = (compoundEntriesField?.get(method.invoke(parent)) as? Map<*, *>)?.get("t")
        copied != null && copied !== child && cls.isInstance(copied)
    } catch (_: Throwable) {
        false
    }

    private val nbtStripper = NbtTreeStripper(
        isCompound = { it != null && compoundTagClass?.isInstance(it) == true },
        isList = { it != null && listTagClass?.isInstance(it) == true },
        compoundEntries = { tag -> compoundEntriesField?.get(tag) as? Map<*, *> },
        listEntries = { tag -> listEntriesField?.get(tag) as? List<*> },
        deepCopy = { tag -> compoundCopy?.invoke(tag) }
    )

    private val packetsInspected = LongAdder()
    private val itemsStripped = LongAdder()
    private val blockEntityTagsStripped = LongAdder()
    private val fastPathSkips = LongAdder()
    private val failures = LongAdder()
    private val unknownPackets = ConcurrentHashMap.newKeySet<String>()

    /** Plain-English reasons why concealment is running in degraded mode (empty when fully active). */
    val degradedReasons: List<String> = buildList {
        if (compoundTagClass == null || compoundEntriesField == null || compoundCopy == null) {
            add("Block-entity NBT tag hiding (shelves, campfires, pots, and chunk packets) is unavailable on this server build.")
        }
    }

    init {
        if (componentsPatch == null || (patchIsEmpty == null && emptyPatchInstance == null)) {
            logger.log(Level.FINE, "[TagStripper] Plain-item fast path unavailable on $serverVersion; inspecting all outbound items.")
        }
    }

    // Spigot before 26.1 names some of these differently, so both names are listed.
    private val targetPackets = setOf(
        "ClientboundContainerSetSlotPacket", "PacketPlayOutSetSlot",
        "ClientboundContainerSetContentPacket", "PacketPlayOutWindowItems",
        "ClientboundSetEquipmentPacket", "PacketPlayOutEntityEquipment",
        "ClientboundSetEntityDataPacket", "PacketPlayOutEntityMetadata",   // dropped items AND item frames
        "ClientboundSetPlayerInventoryPacket",   // 1.21.2+ direct slot set
        "ClientboundSetCursorItemPacket",        // 1.21.2+ carried cursor item
        "ClientboundMerchantOffersPacket", "PacketPlayOutOpenWindowMerchant",
    )

    private val componentClass: Class<*>? =
        listOf("net.minecraft.network.chat.Component", "net.minecraft.network.chat.IChatBaseComponent")
            .firstNotNullOfOrNull { runCatching { Class.forName(it) }.getOrNull() }
    private val textRewriter = componentClass?.let { ComponentRewriter(it, nmsItemClass, ::stripItem) }

    // Rebuilding a trade goes through CraftMerchantRecipe, which copes with every version's MerchantOffer.
    private val craftRecipeClass: Class<*>? = runCatching {
        Class.forName(craftItemStackClass.name.replace("CraftItemStack", "CraftMerchantRecipe"))
    }.getOrNull()
    private val recipeFromOffer = craftRecipeClass?.declaredConstructors
        ?.firstOrNull { it.parameterCount == 1 }?.apply { isAccessible = true }
    private val recipeFromBukkit = runCatching { craftRecipeClass?.getMethod("fromBukkit", MerchantRecipe::class.java) }.getOrNull()
    private val recipeToOffer = runCatching { craftRecipeClass?.getMethod("toMinecraft") }.getOrNull()

    private val localeNow = ThreadLocal<Locale?>()

    /** Packet class names / keys already logged, so each warning fires once. */
    private val loggedKeys = ConcurrentHashMap.newKeySet<String>()

    /**
     * Strict mode for the packet being written. A creative player's client sends its items back as
     * they are, so stripping other plugins' data from them would erase it on the server for good.
     * Our own mark is still hidden; it is put back when they leave creative.
     */
    private val strictNow: ThreadLocal<Boolean> = ThreadLocal.withInitial { policy.stripAll }

    private val rewriter = PacketGraphRewriter(
        nmsItemClass = nmsItemClass,
        compoundTagClass = compoundTagClass,
        targetPackets = targetPackets,
        tagPackets = TAG_PACKETS,
        stripItem = ::stripItem,
        stripTag = { tag ->
            nbtStripper.strippedCopy(tag, strict = strictNow.get()) { name, effectiveStrict ->
                policy.matchesKeyName(name, effectiveStrict)
            }
        },
        looksItemBearing = ::looksItemBearing,
        onPacketError = { kind, packetName, cause ->
            failures.increment()
            val summary = when (kind) {
                "tag" -> "Could not remove hidden owner marks from block-entity data sent to players, so marks on blocks may be visible in game clients."
                "bundle" -> "Could not inspect part of a bundled packet sent to players, so hidden owner marks may be visible in game clients."
                "text" -> "Could not remove hidden owner marks from an item shown in chat, so they may be visible in game clients."
                "chunk-entry" -> "Could not remove hidden owner marks from one block-entity entry in a chunk packet, so it may be visible in game clients."
                else -> "Could not remove hidden owner marks from item data sent to players, so they may be visible in game clients."
            }
            logOnce("$kind:$packetName", "$summary (packet: $packetName)", cause)
        },
        onUnknownItemPacket = { packetName ->
            unknownPackets.add(packetName)
            logOnce(
                "unknown:$packetName",
                "This server sends some item data in a packet type this version of BetterAntiDupe does not recognize yet, so hidden owner marks may appear in game clients. (packet: $packetName)"
            )
        },
        onRebuildFailed = { packetName ->
            failures.increment()
            logOnce(
                "rebuild:$packetName",
                "Could not safely copy a packet before removing hidden owner marks, so that packet was sent unchanged and marks may appear in game clients. (packet: $packetName)"
            )
        },
        onPacketInspected = { packetsInspected.increment() },
        onTagStripped = { blockEntityTagsStripped.increment() },
        componentClass = componentClass,
        stripText = { textRewriter?.rewrite(it, localeNow.get()) },
        stripOffers = ::stripOffers
    )

    private fun logOnce(key: String, summary: String, cause: Throwable? = null) {
        if (!loggedKeys.add(key)) return
        val detail = if (cause != null) " Details: ${describeCause(cause)}." else ""
        logger.warning(
            "[TagStripper] $summary Dupe detection and item tracking still work normally." +
                " Server: $serverVersion.$detail"
        )
        if (cause != null) {
            logger.log(Level.FINE, "[TagStripper] Failure detail for $key", cause)
        }
    }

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
        if (nmsItemInstanceClass != null && cls == nmsItemInstanceClass) return true
        if (cls.simpleName == "ItemStackTemplate") return true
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
                } catch (_: Throwable) {
                    continue
                }
                if (reachesItemStack(referenced, seen, depth + 1)) return true
            }
        }
        return false
    }

    private val handlers = ConcurrentHashMap<UUID, StripHandler>()
    private val exemptStates = ConcurrentHashMap<UUID, Boolean>()
    private val creativeStates = ConcurrentHashMap<UUID, Boolean>()
    @Volatile private var closed = false

    private fun runOnEventLoop(channel: Channel, task: () -> Unit) {
        val guarded = Runnable {
            try {
                task()
            } catch (e: Throwable) {
                logger.log(Level.FINE, "[TagStripper] Netty pipeline task skipped: ${describeCause(e)}", e)
            }
        }
        val loop = channel.eventLoop()
        if (loop.inEventLoop()) guarded.run() else loop.execute(guarded)
    }

    override fun inject(player: Player) {
        if (closed) return
        val playerId = player.uniqueId
        val channel = try {
            channelOf(player)
        } catch (e: Throwable) {
            logger.log(Level.FINE, "[TagStripper] Skipping tag hiding for ${player.name} (no network channel: ${describeCause(e)})")
            return
        }
        if (channel == null || !channel.isOpen) return
        val handler = StripHandler(
            exempt = exemptStates[playerId] ?: false,
            creative = creativeStates[playerId] ?: false,
            locale = { runCatching { Locale.forLanguageTag(player.locale.replace('_', '-')) }.getOrNull() }
        )
        handlers.put(playerId, handler)?.active = false
        runOnEventLoop(channel) {
            if (closed || !handler.active || !channel.isOpen) return@runOnEventLoop
            val pipeline = channel.pipeline()
            if (pipeline.get("packet_handler") == null) return@runOnEventLoop
            if (pipeline.get(handlerName) != null) pipeline.remove(handlerName)
            pipeline.addBefore("packet_handler", handlerName, handler)
        }
    }

    override fun eject(player: Player) {
        val playerId = player.uniqueId
        handlers.remove(playerId)?.active = false
        exemptStates.remove(playerId)
        creativeStates.remove(playerId)
        val channel = try {
            channelOf(player)
        } catch (_: Throwable) {
            // channel already gone on quit, Netty drops the handler with it
            return
        } ?: return
        runOnEventLoop(channel) {
            if (!channel.isOpen) return@runOnEventLoop
            val pipeline = channel.pipeline()
            if (pipeline.get(handlerName) != null) pipeline.remove(handlerName)
        }
    }

    override fun setExempt(player: Player, exempt: Boolean) {
        val id = player.uniqueId
        exemptStates[id] = exempt
        handlers[id]?.exempt = exempt
    }

    override fun setCreative(player: Player, creative: Boolean) {
        val id = player.uniqueId
        creativeStates[id] = creative
        handlers[id]?.creative = creative
    }

    override fun status(): TagStripStatus {
        val injected = handlers.size
        val exempt = handlers.values.count { it.exempt }
        val creative = handlers.values.count { it.creative }
        return TagStripStatus(
            state = if (degradedReasons.isEmpty()) "active" else "degraded",
            strictMode = policy.stripAll,
            fastPathActive = componentsPatch != null && (patchIsEmpty != null || emptyPatchInstance != null),
            componentFilterActive = patchEntrySet != null,
            blockEntityStrippingActive = degradedReasons.isEmpty(),
            injectedPlayers = injected,
            exemptPlayers = exempt,
            creativePlayers = creative,
            packetsInspected = packetsInspected.sum(),
            itemsStripped = itemsStripped.sum(),
            blockEntityTagsStripped = blockEntityTagsStripped.sum(),
            fastPathSkips = fastPathSkips.sum(),
            failures = failures.sum(),
            unknownItemPackets = unknownPackets.toSet(),
            degradedReasons = degradedReasons
        )
    }

    override fun close() {
        closed = true
        handlers.values.forEach { it.active = false }
        handlers.clear()
        exemptStates.clear()
        creativeStates.clear()
    }

    /**
     * CraftPlayer.getHandle().connection.connection.channel. Spigot before 26.1 scrambles those
     * field names, so each step is found by the field's type instead. Returns null for fake players
     * or NPCs without a real network connection.
     */
    private fun channelOf(player: Player): Channel? {
        val getHandle = runCatching { player.javaClass.getMethod("getHandle") }.getOrNull() ?: return null
        val serverPlayer = getHandle.invoke(player) ?: return null
        val gameListener = readFieldOfType(serverPlayer, LISTENER_TYPES) ?: return null
        val connection = readFieldOfType(gameListener, CONNECTION_TYPES) ?: return null
        return readFieldOfType(connection) { Channel::class.java.isAssignableFrom(it) } as? Channel
    }

    private inner class StripHandler(
        @Volatile var exempt: Boolean,
        @Volatile var creative: Boolean,
        private val locale: () -> Locale?
    ) : ChannelOutboundHandlerAdapter() {
        @Volatile var active: Boolean = true

        override fun write(ctx: ChannelHandlerContext, msg: Any, promise: ChannelPromise) {
            if (closed || !active || exempt) {
                super.write(ctx, msg, promise)
                return
            }
            val out = try {
                strictNow.set(policy.stripAll && !creative)
                localeNow.set(locale())
                rewriter.rewriteOutgoing(msg, 0)
            } catch (e: Throwable) {
                failures.increment()
                logOnce("outer", "Could not inspect outgoing packet data sent to a player, so hidden owner marks may appear in game clients.", e)
                msg
            } finally {
                strictNow.remove()
                localeNow.remove()
            }
            super.write(ctx, out, promise)
        }
    }

    /** @return a fresh NMS item with the offending keys removed, or null if nothing to strip. */
    private fun stripItem(nmsItem: Any): Any? {
        if (canSkipItem(nmsItem)) {
            fastPathSkips.increment()
            return null
        }
        val bukkit = asBukkitCopy.invoke(null, nmsItem) as ItemStack
        if (!stripBukkitStack(bukkit, 0)) return null
        itemsStripped.increment()
        return asNMSCopy.invoke(null, bukkit)
    }

    /** @return a fresh trade list with the offending keys removed, or null if nothing to strip. */
    private fun stripOffers(offers: List<*>): Any? {
        val read = recipeFromOffer ?: return null
        val build = recipeFromBukkit ?: return null
        val toOffer = recipeToOffer ?: return null
        var changed = false
        val out = offers.map { offer ->
            val old = read.newInstance(offer ?: return@map null) as MerchantRecipe
            val result = old.result.clone()
            val ingredients = old.ingredients.map { it.clone() }
            val hit = (listOf(result) + ingredients).count { stripBukkitStack(it, 0) } > 0
            if (!hit) return@map offer
            changed = true
            val new = MerchantRecipe(
                result, old.uses, old.maxUses, old.hasExperienceReward(), old.villagerExperience,
                old.priceMultiplier, old.demand, old.specialPrice
            )
            new.ingredients = ingredients
            toOffer.invoke(build.invoke(null, new))
        }
        if (!changed) return null
        @Suppress("UNCHECKED_CAST")
        val list = offers.javaClass.getConstructor().newInstance() as MutableList<Any?>
        list.addAll(out)
        itemsStripped.increment()
        return list
    }

    private fun stripBukkitStack(
        stack: ItemStack,
        depth: Int,
        budget: OwnershipManager.ScanBudget = OwnershipManager.ScanBudget()
    ): Boolean {
        if (depth >= MAX_RECURSION_DEPTH || stack.type.isAir || !budget.tryConsume()) return false
        if (!stack.hasItemMeta() && stack.type != SulfurCubeAccess.bucketMaterial) return false
        val meta = stack.itemMeta ?: return false
        var metaChanged = false

        val pdc = meta.persistentDataContainer
        val strict = strictNow.get()
        val present: List<NamespacedKey> =
            if (strict) pdc.keys.filter { policy.matchesKey(it, strict = true) }
            else policy.targetKeys.filter { pdc.keys.contains(it) }
        if (present.isNotEmpty()) {
            for (key in present) pdc.remove(key)
            metaChanged = true
        }

        if (meta is BlockStateMeta && meta.hasBlockState()) {
            val state = runCatching { meta.blockState }.getOrNull()
            var stateChanged = false
            when (state) {
                is BlockInventoryHolder -> {
                    val inv = runCatching { state.inventory }.getOrNull()
                    if (inv != null) {
                        for (slot in 0 until inv.size) {
                            val inner = inv.getItem(slot) ?: continue
                            if (stripBukkitStack(inner, depth + 1, budget)) {
                                inv.setItem(slot, inner)
                                stateChanged = true
                            }
                        }
                    }
                }
                is Campfire -> {
                    for (slot in 0 until state.size) {
                        val inner = state.getItem(slot) ?: continue
                        if (stripBukkitStack(inner, depth + 1, budget)) {
                            state.setItem(slot, inner)
                            stateChanged = true
                        }
                    }
                }
                is BrushableBlock -> {
                    // Spigot allows getItem() to return null, while Paper marks it non-null.
                    val inner = runCatching { state.item }.getOrNull()
                    if (inner != null && !inner.type.isAir && stripBukkitStack(inner, depth + 1, budget)) {
                        state.setItem(inner)
                        stateChanged = true
                    }
                }
            }
            if (stateChanged && state != null) {
                meta.blockState = state
                metaChanged = true
            }
        }

        if (meta is BundleMeta) {
            val original = meta.items
            if (original.isNotEmpty()) {
                var copy: MutableList<ItemStack>? = null
                for (i in original.indices) {
                    val candidate = original[i].clone()
                    if (stripBukkitStack(candidate, depth + 1, budget)) {
                        val list = copy ?: original.map { it.clone() }.toMutableList().also { copy = it }
                        list[i] = candidate
                    }
                }
                if (copy != null) {
                    meta.setItems(copy)
                    metaChanged = true
                }
            }
        }

        if (metaChanged) stack.itemMeta = meta

        var changed = metaChanged
        // After stack.itemMeta = meta, which would otherwise put the old component value back.
        SulfurCubeAccess.absorbedItem(stack)?.let { inner ->
            if (stripBukkitStack(inner, depth + 1, budget) && SulfurCubeAccess.setAbsorbedItem(stack, inner)) {
                changed = true
            }
        }
        return changed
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
        const val MAX_RECURSION_DEPTH = OwnershipManager.MAX_RECURSION_DEPTH
        val RELEVANT_COMPONENT_NAMES = setOf(
            "custom_data",
            "container",
            "bundle_contents",
            "block_entity_data",
            "charged_projectiles",
            "entity_data",
            "bucket_entity_data",
            "sulfur_cube_content",
            "container_loot"
        )
        val TAG_PACKETS = setOf(
            "ClientboundBlockEntityDataPacket", "PacketPlayOutTileEntityData",
            "ClientboundLevelChunkWithLightPacket", "PacketPlayOutMapChunk"
        )
        val LISTENER_TYPES = setOf("ServerGamePacketListenerImpl", "PlayerConnection")
        val CONNECTION_TYPES = setOf("Connection", "NetworkManager")
    }
}
