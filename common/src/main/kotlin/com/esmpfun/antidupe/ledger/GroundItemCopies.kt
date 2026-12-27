package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID

/**
 * Ground items that hoppers and mobs took, and what was merged into the ones still lying there.
 * Kept in memory on purpose: a crash rolls the world back to before these pickups, and a record
 * that outlived it would accuse whoever takes the restored item.
 */
internal class GroundItemCopies(private val maxEntries: Int = 32_768) {

    /** [player] is null when a hopper or mob took the item. */
    data class Taken(val at: Long, val player: UUID?, val material: Material, val amount: Int)

    data class Expected(val material: Material, val amount: Int, val owner: UUID?)

    private class Bounded<V>(private val max: Int) : LinkedHashMap<UUID, V>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<UUID, V>): Boolean = size > max
    }

    private val lock = Any()
    private val taken = Bounded<Taken>(maxEntries)
    private val expected = Bounded<Expected>(maxEntries)
    private val merged = Bounded<MutableMap<UUID, Int>>(maxEntries)

    /** A hopper or mob is about to take [entity]; it may still fail when there is no room. */
    fun expect(entity: UUID, item: Expected) = synchronized(lock) { expected[entity] = item }

    fun isExpected(entity: UUID): Boolean = synchronized(lock) { entity in expected }

    fun clearExpected(entity: UUID): Expected? = synchronized(lock) { expected.remove(entity) }

    fun recordMerge(source: UUID, amount: Int, target: UUID): Unit = synchronized(lock) {
        val into = merged.getOrPut(target) { LinkedHashMap() }
        merged.remove(source)?.let { earlier ->
            into.putAll(earlier)
            val own = amount - earlier.values.sum()
            if (own > 0) into[source] = own
        } ?: run { if (amount > 0) into[source] = amount }
    }

    /** The items merged into [entity] with their amounts; each is handed out once. */
    fun takeMerged(entity: UUID): Map<UUID, Int> = synchronized(lock) { merged.remove(entity) } ?: emptyMap()

    /** Remembers that [entity] was taken, and returns the earlier time it was, if any. */
    fun markTaken(entity: UUID, by: Taken): Taken? = synchronized(lock) { taken.putIfAbsent(entity, by) }

    fun takenBefore(entity: UUID, now: Long): Taken? = synchronized(lock) { taken[entity] }?.takeIf { it.at < now }
}
