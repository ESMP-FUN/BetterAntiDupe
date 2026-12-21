package com.esmpfun.antidupe

import java.util.concurrent.ConcurrentHashMap

/**
 * Per-key rate limiter so a burst from one player or chunk never silences warnings for another.
 */
internal class KeyedThrottle(
    private val windowMs: Long,
    private val maxEntries: Int = 512,
    private val clock: () -> Long = System::currentTimeMillis
) {
    private val lastAllowed = ConcurrentHashMap<String, Long>()

    fun allow(key: String, now: Long = clock(), windowMsOverride: Long = windowMs): Boolean {
        var allowed = false
        lastAllowed.compute(key) { _, prev ->
            if (prev == null || now - prev >= windowMsOverride) {
                allowed = true
                now
            } else {
                prev
            }
        }
        if (allowed && lastAllowed.size > maxEntries) {
            lastAllowed.entries.removeIf { now - it.value >= windowMsOverride }
            if (lastAllowed.size > maxEntries) lastAllowed.clear()
        }
        return allowed
    }

    fun remove(key: String) {
        lastAllowed.remove(key)
    }
}

/** Converts an enum constant such as `SHULKER_BOX` into plain English (`Shulker Box`). */
internal fun humanizeEnumName(name: String): String =
    name.split('_')
        .filter { it.isNotEmpty() }
        .joinToString(" ") { part -> part.lowercase().replaceFirstChar { it.uppercase() } }
