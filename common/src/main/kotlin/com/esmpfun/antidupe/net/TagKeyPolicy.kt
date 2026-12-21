package com.esmpfun.antidupe.net

import org.bukkit.NamespacedKey
import java.lang.reflect.InvocationTargetException

/**
 * Pure key-normalization and strict-mode whitelist policy for client-side tag concealment.
 * Our own namespaces are never allowed into [whitelist].
 */
internal class TagKeyPolicy(
    val targetKeys: Set<NamespacedKey>,
    val targetKeyNames: Set<String>,
    val stripAll: Boolean,
    val whitelist: Set<String>,
    val rejectedWhitelistEntries: Set<String>,
    val protectedNamespaces: Set<String>
) {
    fun matchesKeyName(key: String, strict: Boolean = stripAll): Boolean =
        if (strict) key.substringBefore(':').lowercase() !in whitelist else key.lowercase() in targetKeyNames

    fun matchesKey(key: NamespacedKey, strict: Boolean = stripAll): Boolean =
        if (strict) key.namespace.lowercase() !in whitelist else key in targetKeys

    companion object {
        fun create(
            namespace: String,
            keys: Collection<String>,
            stripAll: Boolean = false,
            whitelistNamespaces: Collection<String> = emptyList()
        ): TagKeyPolicy {
            val targetKeys = keys.map { raw ->
                val cleaned = raw.trim().lowercase()
                if (cleaned.contains(':')) {
                    NamespacedKey(cleaned.substringBefore(':'), cleaned.substringAfter(':'))
                } else {
                    NamespacedKey(namespace.trim().lowercase(), cleaned)
                }
            }.toSet()
            val protectedNamespaces = targetKeys.map { it.namespace.lowercase() }.toSet()
            val cleanedWhitelist = whitelistNamespaces.map { it.lowercase().trim() }.filter { it.isNotEmpty() }.toSet()
            val rejected = cleanedWhitelist intersect protectedNamespaces
            return TagKeyPolicy(
                targetKeys = targetKeys,
                targetKeyNames = targetKeys.map { it.toString() }.toSet(),
                stripAll = stripAll,
                whitelist = cleanedWhitelist - protectedNamespaces,
                rejectedWhitelistEntries = rejected,
                protectedNamespaces = protectedNamespaces
            )
        }
    }
}

/** Unwraps [InvocationTargetException] wrappers so log messages show the real cause. */
internal fun unwrapCause(t: Throwable): Throwable {
    var current = t
    var steps = 0
    while (current is InvocationTargetException && current.cause != null && steps < 8) {
        current = current.cause!!
        steps++
    }
    return current
}

/** Human-readable error summary that never prints bare `null`. */
internal fun describeCause(t: Throwable): String {
    val root = unwrapCause(t)
    val msg = root.message?.takeIf { it.isNotBlank() }
    return if (msg != null) "${root.javaClass.simpleName}: $msg" else root.javaClass.simpleName
}
