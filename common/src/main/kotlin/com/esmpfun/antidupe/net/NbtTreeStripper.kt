package com.esmpfun.antidupe.net

/**
 * Pure copy-on-write NBT compound/list stripper, decoupled from NMS reflection handles so it can
 * be unit-tested on plain JVM maps and lists.
 */
internal class NbtTreeStripper(
    private val isCompound: (Any?) -> Boolean,
    private val isList: (Any?) -> Boolean,
    private val compoundEntries: (Any) -> Map<*, *>?,
    private val listEntries: (Any) -> List<*>?,
    private val deepCopy: (Any) -> Any?,
    private val maxDepth: Int = DEFAULT_MAX_DEPTH
) {
    /** Returns a deep copy of [tag] with matching keys removed, or null when nothing needs stripping. */
    fun strippedCopy(tag: Any, keyMatches: (String) -> Boolean): Any? =
        strippedCopy(tag, strict = false) { name, _ -> keyMatches(name) }

    /**
     * Returns a deep copy of [tag] with matching keys removed, or null when nothing needs stripping.
     * In [strict] mode, broad stripping applies only inside `minecraft:custom_data` / `custom_data`
     * compounds so block-entity top-level `PublicBukkitValues` stay intact.
     */
    fun strippedCopy(tag: Any, strict: Boolean, keyMatches: (name: String, strict: Boolean) -> Boolean): Any? {
        if (!tagHasKeys(tag, keyMatches, 0, strict, insideCustomData = false)) return null
        val copy = deepCopy(tag) ?: return null
        stripTag(copy, keyMatches, 0, strict, insideCustomData = false)
        return copy
    }

    internal fun tagHasKeys(
        tag: Any?,
        keyMatches: (String) -> Boolean,
        depth: Int
    ): Boolean = tagHasKeys(tag, { name, _ -> keyMatches(name) }, depth, strict = false, insideCustomData = false)

    internal fun tagHasKeys(
        tag: Any?,
        keyMatches: (name: String, strict: Boolean) -> Boolean,
        depth: Int,
        strict: Boolean,
        insideCustomData: Boolean
    ): Boolean {
        if (tag == null || depth > maxDepth) return false
        if (isCompound(tag)) {
            val entries = compoundEntries(tag) ?: return false
            val effectiveStrict = strict && insideCustomData
            val valuesTag = entries[BUKKIT_VALUES]?.takeIf { isCompound(it) }
            if (valuesTag != null) {
                val values = compoundEntries(valuesTag)
                if (values != null && values.keys.any { it is String && keyMatches(it, effectiveStrict) }) return true
            }
            return entries.entries.any { (k, v) ->
                val childCustomData = insideCustomData || k == "minecraft:custom_data" || k == "custom_data"
                tagHasKeys(v, keyMatches, depth + 1, strict, childCustomData)
            }
        }
        if (isList(tag)) {
            return listEntries(tag)?.any { tagHasKeys(it, keyMatches, depth + 1, strict, insideCustomData) } == true
        }
        return false
    }

    internal fun stripTag(
        tag: Any?,
        keyMatches: (String) -> Boolean,
        depth: Int
    ) = stripTag(tag, { name, _ -> keyMatches(name) }, depth, strict = false, insideCustomData = false)

    internal fun stripTag(
        tag: Any?,
        keyMatches: (name: String, strict: Boolean) -> Boolean,
        depth: Int,
        strict: Boolean,
        insideCustomData: Boolean
    ) {
        if (tag == null || depth > maxDepth) return
        if (isCompound(tag)) {
            @Suppress("UNCHECKED_CAST")
            val entries = compoundEntries(tag) as? MutableMap<String, Any?> ?: return
            val effectiveStrict = strict && insideCustomData
            val valuesTag = entries[BUKKIT_VALUES]?.takeIf { isCompound(it) }
            if (valuesTag != null) {
                @Suppress("UNCHECKED_CAST")
                val valueMap = compoundEntries(valuesTag) as? MutableMap<String, Any?>
                valueMap?.keys?.removeIf { keyMatches(it, effectiveStrict) }
                if (valueMap != null && valueMap.isEmpty()) entries.remove(BUKKIT_VALUES)
            }
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                val child = entry.value
                val isCustomDataKey = entry.key == "minecraft:custom_data" || entry.key == "custom_data"
                stripTag(child, keyMatches, depth + 1, strict, insideCustomData || isCustomDataKey)
                if (child != null && isCustomDataKey && isCompound(child)) {
                    val childMap = compoundEntries(child)
                    if (childMap != null && childMap.isEmpty()) iter.remove()
                }
            }
        } else if (isList(tag)) {
            listEntries(tag)?.forEach { stripTag(it, keyMatches, depth + 1, strict, insideCustomData) }
        }
    }

    companion object {
        const val DEFAULT_MAX_DEPTH = 160
        /** Where Bukkit keeps plugin item data inside the item's custom data. */
        const val BUKKIT_VALUES = "PublicBukkitValues"
    }
}
