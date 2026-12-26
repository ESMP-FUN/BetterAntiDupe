package com.esmpfun.antidupe.net

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

/**
 * Traverses and lazily rebuilds outbound packet graphs without mutating shared packets.
 * Reflection lookups (bundle accessors, Pair helpers, NonNullList constructors, record layouts,
 * and packet constructors) are cached per class to keep the Netty hot path cheap.
 */
internal class PacketGraphRewriter(
    private val nmsItemClass: Class<*>,
    private val compoundTagClass: Class<*>?,
    private val targetPackets: Set<String>,
    private val tagPackets: Set<String>,
    private val stripItem: (Any) -> Any?,
    private val stripTag: (Any) -> Any?,
    private val looksItemBearing: (Class<*>) -> Boolean,
    private val onPacketError: (kind: String, packetName: String, cause: Throwable) -> Unit,
    private val onUnknownItemPacket: (packetName: String) -> Unit,
    private val onRebuildFailed: (packetName: String) -> Unit,
    private val onPacketInspected: () -> Unit = {},
    private val onTagStripped: () -> Unit = {},
    /** The chat text type, or null where it could not be found. */
    private val componentClass: Class<*>? = null,
    private val stripText: (Any) -> Any? = { null },
    private val stripOffers: (List<*>) -> Any? = { null },
) {
    internal enum class PacketRoute { BUNDLE, TAG, ITEM, TEXT, IGNORE_UNKNOWN }

    private class BundleAccess(val subPacketsMethod: Method, val iterableCtor: Constructor<*>?)
    private class PairAccess(val getFirst: Method, val getSecond: Method, val ofMethod: Method)
    private class NonNullListAccess(val ctor: Constructor<*>, val defaultField: Field?)
    private class ChunkDataLayout(val listField: Field)
    private class BlockEntityInfoLayout(val tagField: Field, val optional: Boolean)
    private object NoEntry

    private val routeCache = ConcurrentHashMap<Class<*>, PacketRoute>()
    private val instanceFieldCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val recordFieldsCache = ConcurrentHashMap<Class<*>, List<Field>>()
    private val recordConstructorCache = ConcurrentHashMap<Class<*>, Constructor<*>>()
    private val packetConstructorCache = ConcurrentHashMap<Class<*>, Any>()
    private val bundleAccessCache = ConcurrentHashMap<Class<*>, Any>()
    private val pairAccessCache = ConcurrentHashMap<Class<*>, Any>()
    private val nonNullListCache = ConcurrentHashMap<Class<*>, NonNullListAccess>()
    private val chunkDataLayoutCache = ConcurrentHashMap<Class<*>, Any>()
    private val blockEntityInfoLayoutCache = ConcurrentHashMap<Class<*>, Any>()
    private val unknownLogged = ConcurrentHashMap.newKeySet<String>()

    fun classify(cls: Class<*>): PacketRoute = routeCache.computeIfAbsent(cls) { c ->
        val name = c.simpleName
        when {
            name == "ClientboundBundlePacket" -> PacketRoute.BUNDLE
            name in tagPackets -> PacketRoute.TAG
            name in targetPackets -> PacketRoute.ITEM
            componentClass != null && holdsText(c, componentClass) -> PacketRoute.TEXT
            else -> PacketRoute.IGNORE_UNKNOWN
        }
    }

    private fun holdsText(cls: Class<*>, componentClass: Class<*>): Boolean = runCatching {
        cls.declaredFields.any { !Modifier.isStatic(it.modifiers) && ComponentRewriter.holdsText(it, componentClass) }
    }.getOrDefault(false)

    /** Rewrites [msg] (and nested bundles up to [MAX_BUNDLE_DEPTH]), returning the original on error. */
    fun rewriteOutgoing(msg: Any, bundleDepth: Int = 0): Any {
        val cls = msg.javaClass
        return when (classify(cls)) {
            PacketRoute.BUNDLE -> {
                if (bundleDepth >= MAX_BUNDLE_DEPTH) return msg
                onPacketInspected()
                try {
                    rewriteBundle(msg, bundleDepth) ?: msg
                } catch (e: Throwable) {
                    onPacketError("bundle", cls.simpleName, e)
                    msg
                }
            }
            PacketRoute.TAG -> {
                onPacketInspected()
                try {
                    rewriteTagPacket(msg) ?: msg
                } catch (e: Throwable) {
                    onPacketError("tag", cls.simpleName, e)
                    msg
                }
            }
            PacketRoute.ITEM -> {
                onPacketInspected()
                try {
                    rewritePacket(msg) ?: msg
                } catch (e: Throwable) {
                    onPacketError("item", cls.simpleName, e)
                    msg
                }
            }
            PacketRoute.TEXT -> {
                onPacketInspected()
                try {
                    rewritePacket(msg) ?: msg
                } catch (e: Throwable) {
                    onPacketError("text", cls.simpleName, e)
                    msg
                }
            }
            PacketRoute.IGNORE_UNKNOWN -> {
                val name = cls.simpleName
                if (unknownLogged.add(name) && runCatching { looksItemBearing(cls) }.getOrDefault(false)) {
                    onUnknownItemPacket(name)
                }
                msg
            }
        }
    }

    internal fun rewriteBundle(msg: Any, bundleDepth: Int): Any? {
        val cls = msg.javaClass
        val access = bundleAccessCache.computeIfAbsent(cls) { c ->
            val getter = c.methods.firstOrNull {
                it.parameterCount == 0 && Iterable::class.java.isAssignableFrom(it.returnType)
            } ?: return@computeIfAbsent NoEntry
            val ctor = runCatching { c.getConstructor(Iterable::class.java) }.getOrNull()
            BundleAccess(getter, ctor)
        } as? BundleAccess ?: return null

        val subPackets = access.subPacketsMethod.invoke(msg) as? Iterable<*> ?: return null
        val ctor = access.iterableCtor ?: return null
        var copy: ArrayList<Any?>? = null
        var index = 0
        for (p in subPackets) {
            val replaced = if (p != null) {
                val after = rewriteOutgoing(p, bundleDepth + 1)
                if (after !== p) after else null
            } else null
            if (replaced != null) {
                if (copy == null) {
                    copy = ArrayList()
                    var j = 0
                    for (prev in subPackets) {
                        if (j >= index) break
                        copy.add(prev)
                        j++
                    }
                }
                copy.add(replaced)
            } else {
                copy?.add(p)
            }
            index++
        }
        val changed = copy ?: return null
        return ctor.newInstance(changed)
    }

    internal fun rewritePacket(msg: Any): Any? {
        val cls = msg.javaClass
        val fields = instanceFieldCache.computeIfAbsent(cls) { collectInstanceFields(cls) }

        var replacements: HashMap<String, Any?>? = null
        for (f in fields) {
            val value = f.get(msg) ?: continue
            val replaced = rewriteValue(value) ?: continue
            if (replacements == null) replacements = HashMap()
            replacements[f.name] = replaced
        }
        if (replacements == null) return null

        return if (cls.isRecord) reconstructRecord(msg, cls, replacements)
        else reconstructOrForward(msg, cls, fields, replacements)
    }

    private fun rewriteValue(value: Any): Any? = when {
        nmsItemClass.isInstance(value) -> stripItem(value)
        value.javaClass.simpleName in OFFER_LISTS -> stripOffers(value as List<*>)
        value is List<*> -> rewriteList(value)
        componentClass?.isInstance(value) == true -> stripText(value)
        value is Optional<*> && componentClass?.isInstance(value.orElse(null)) == true ->
            stripText(value.get())?.let { Optional.of(it) }
        else -> null
    }

    internal fun rewriteList(list: List<*>): Any? {
        var out: ArrayList<Any?>? = null
        for (i in list.indices) {
            val el = list[i]
            val replaced = el?.let { rewriteElement(it) }
            if (replaced != null) {
                if (out == null) {
                    out = ArrayList(list.size)
                    for (j in 0 until i) out.add(list[j])
                }
                out.add(replaced)
            } else {
                out?.add(el)
            }
        }
        if (out == null) return null
        return coerceListType(list, out)
    }

    private fun rewriteElement(el: Any): Any? = when {
        nmsItemClass.isInstance(el) -> stripItem(el)
        el.javaClass.name == "com.mojang.datafixers.util.Pair" -> rewritePair(el)
        el.javaClass.isRecord -> rewriteRecordElement(el)
        else -> null
    }

    private fun rewritePair(pair: Any): Any? {
        val c = pair.javaClass
        val access = pairAccessCache.computeIfAbsent(c) { cls ->
            try {
                PairAccess(
                    getFirst = cls.getMethod("getFirst"),
                    getSecond = cls.getMethod("getSecond"),
                    ofMethod = cls.getMethod("of", Any::class.java, Any::class.java)
                )
            } catch (_: NoSuchMethodException) {
                NoEntry
            }
        } as? PairAccess ?: return null
        val second = access.getSecond.invoke(pair) ?: return null
        if (!nmsItemClass.isInstance(second)) return null
        val newSecond = stripItem(second) ?: return null
        val first = access.getFirst.invoke(pair)
        return access.ofMethod.invoke(null, first, newSecond)
    }

    private fun rewriteRecordElement(record: Any): Any? {
        val cls = record.javaClass
        val fields = recordFields(cls) ?: return null
        var values: Array<Any?>? = null
        for (i in fields.indices) {
            val v = fields[i].get(record)
            if (v != null && nmsItemClass.isInstance(v)) {
                val stripped = stripItem(v)
                if (stripped != null) {
                    if (values == null) {
                        values = arrayOfNulls(fields.size)
                        for (j in 0 until i) values[j] = fields[j].get(record)
                    }
                    values[i] = stripped
                    continue
                }
            }
            if (values != null) values[i] = v
        }
        if (values == null) return null
        return recordConstructor(cls).newInstance(*values)
    }

    internal fun rewriteTagPacket(msg: Any): Any? {
        val tagType = compoundTagClass ?: return null
        val cls = msg.javaClass
        val fields = instanceFieldCache.computeIfAbsent(cls) { collectInstanceFields(cls) }
        val tagField = fields.firstOrNull { it.type == tagType }
        if (tagField != null) {
            val stripped = stripTag(tagField.get(msg) ?: return null) ?: return null
            onTagStripped()
            return if (cls.isRecord) reconstructRecord(msg, cls, mapOf(tagField.name to stripped))
            else reconstructOrForward(msg, cls, fields, mapOf(tagField.name to stripped))
        }
        val dataField = fields.firstOrNull { it.type.simpleName == "ClientboundLevelChunkPacketData" } ?: return null
        val data = dataField.get(msg) ?: return null
        rewriteChunkData(data, tagType)
        return null
    }

    internal fun rewriteChunkData(data: Any, tagType: Class<*>) {
        val layout = chunkDataLayoutCache.computeIfAbsent(data.javaClass) { dataCls ->
            val dataFields = instanceFieldCache.computeIfAbsent(dataCls) { collectInstanceFields(dataCls) }
            val infoPrefix = dataCls.name + "$"
            val listField = dataFields.firstOrNull {
                List::class.java.isAssignableFrom(it.type) && it.genericType.typeName.contains(infoPrefix)
            } ?: return@computeIfAbsent NoEntry
            ChunkDataLayout(listField)
        } as? ChunkDataLayout ?: return

        @Suppress("UNCHECKED_CAST")
        val infos = layout.listField.get(data) as? MutableList<Any?> ?: return
        for (i in infos.indices) {
            try {
                val info = infos[i] ?: continue
                val infoCls = info.javaClass
                val infoLayout = blockEntityInfoLayoutCache.computeIfAbsent(infoCls) { cls ->
                    val infoFields = instanceFieldCache.computeIfAbsent(cls) { collectInstanceFields(cls) }
                    // Prefer the direct CompoundTag field over an unrelated Optional field.
                    val direct = infoFields.firstOrNull { it.type == tagType }
                    if (direct != null) BlockEntityInfoLayout(direct, optional = false)
                    else infoFields.firstOrNull { it.type == Optional::class.java }
                        ?.let { BlockEntityInfoLayout(it, optional = true) }
                        ?: NoEntry
                } as? BlockEntityInfoLayout ?: continue
                val raw = infoLayout.tagField.get(info)
                val tag = if (infoLayout.optional) (raw as? Optional<*>)?.orElse(null) else raw
                val stripped = stripTag(tag ?: continue) ?: continue
                onTagStripped()
                val value = if (infoLayout.optional) Optional.of(stripped) else stripped
                val rebuilt = if (infoCls.isRecord) {
                    reconstructRecord(info, infoCls, mapOf(infoLayout.tagField.name to value))
                } else {
                    val infoFields = instanceFieldCache.computeIfAbsent(infoCls) { collectInstanceFields(infoCls) }
                    reconstructViaConstructor(info, infoCls, infoFields, mapOf(infoLayout.tagField.name to value))
                }
                if (rebuilt != null) {
                    try {
                        infos[i] = rebuilt
                    } catch (_: UnsupportedOperationException) {
                        // Unmodifiable list: leave untouched rather than aborting the chunk.
                    }
                } else {
                    try {
                        infoLayout.tagField.set(info, value)
                    } catch (e: Throwable) {
                        onPacketError("chunk-entry", infoCls.simpleName, e)
                    }
                }
            } catch (e: Throwable) {
                onPacketError("chunk-entry", data.javaClass.simpleName, e)
            }
        }
    }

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

    private fun reconstructRecord(msg: Any, cls: Class<*>, replacements: Map<String, Any?>): Any {
        val fields = recordFields(cls) ?: error("unexpected record layout in ${cls.simpleName}")
        val args = arrayOfNulls<Any?>(fields.size)
        for (i in fields.indices) {
            val f = fields[i]
            args[i] = if (replacements.containsKey(f.name)) replacements[f.name] else f.get(msg)
        }
        return recordConstructor(cls).newInstance(*args)
    }

    private fun reconstructViaConstructor(
        msg: Any, cls: Class<*>, fields: List<Field>, replacements: Map<String, Any?>
    ): Any? {
        val values = arrayOfNulls<Any?>(fields.size)
        for (i in fields.indices) {
            val f = fields[i]
            values[i] = if (replacements.containsKey(f.name)) replacements[f.name] else f.get(msg)
        }
        val cached = packetConstructorCache[cls]
        if (cached is Constructor<*>) {
            return cached.newInstance(*values)
        }
        if (cached === NoEntry) return null
        val ctor = cls.declaredConstructors.firstOrNull { c ->
            c.parameterCount == fields.size &&
                c.parameterTypes.zip(fields).withIndex().all { (i, pf) ->
                    val (p, f) = pf
                    p.isAssignableFrom(f.type) || (!p.isPrimitive && values[i] != null && p.isInstance(values[i]))
                }
        }
        if (ctor == null) {
            packetConstructorCache.putIfAbsent(cls, NoEntry)
            return null
        }
        ctor.isAccessible = true
        packetConstructorCache.putIfAbsent(cls, ctor)
        return ctor.newInstance(*values)
    }

    private fun reconstructOrForward(
        msg: Any, cls: Class<*>, fields: List<Field>, replacements: Map<String, Any?>
    ): Any {
        reconstructViaConstructor(msg, cls, fields, replacements)?.let { return it }
        onRebuildFailed(cls.simpleName)
        return msg
    }

    private fun coerceListType(original: List<*>, out: List<Any?>): Any {
        val cls = original.javaClass
        if (cls.simpleName == "NonNullList") {
            val access = nonNullListCache.computeIfAbsent(cls) { c ->
                val ctor = c.declaredConstructors.first {
                    it.parameterCount == 2 && it.parameterTypes[0] == List::class.java
                }.apply { isAccessible = true }
                // Its own fields only: Java refuses access to those of the JDK class it extends.
                val fallbackField = c.declaredFields
                    .firstOrNull { !Modifier.isStatic(it.modifiers) && it.type == Any::class.java }
                    ?.apply { isAccessible = true }
                NonNullListAccess(ctor, fallbackField)
            }
            val fallback = access.defaultField?.get(original)
            return access.ctor.newInstance(ArrayList(out), fallback)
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

    companion object {
        const val MAX_BUNDLE_DEPTH = 8
        private val OFFER_LISTS = setOf("MerchantOffers", "MerchantRecipeList")
    }
}
