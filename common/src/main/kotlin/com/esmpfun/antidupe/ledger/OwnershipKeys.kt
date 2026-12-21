package com.esmpfun.antidupe.ledger

import org.bukkit.NamespacedKey
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.util.logging.Logger

/**
 * Resolves the PersistentDataContainer keys the ownership tag is stored under. Both halves are
 * configurable so an admin can de-brand the tag in visible item NBT.
 *
 * Renaming is self-healing: a marker file remembers every key used so far, so a changed key is
 * carried as legacy, still read, and replaced on the next ownership write to each item.
 */
class OwnershipKeys(
    val primary: NamespacedKey,
    val legacy: List<NamespacedKey>,
) {
    /** Every key the stripper must hide: owner marks and their signatures. */
    val allQualified: List<String> get() = (listOf(primary) + legacy).flatMap { listOf(it, signatureKeyFor(it)) }.map { it.toString() }

    /** Never whitelist these in strict strip mode: the tag would reach the client. */
    val protectedNamespaces: Set<String> get() = (listOf(primary) + legacy).map { it.namespace }.toSet()

    companion object {
        private const val MARKER_FILE = "ownership-key"

        /** The signature of a mark stored under [key] sits beside it, under the same name plus "_sig". */
        fun signatureKeyFor(key: NamespacedKey): NamespacedKey =
            NamespacedKey.fromString("${key.namespace}:${key.key}_sig") ?: key

        fun resolve(plugin: JavaPlugin, logger: Logger): OwnershipKeys {
            val cfg = plugin.config
            val defaultNs = plugin.name.lowercase()

            val ns = (cfg.getString("ownership.namespace") ?: defaultNs).lowercase().trim()
            val key = (cfg.getString("ownership.key") ?: "adp_owner").lowercase().trim()

            var primary = NamespacedKey.fromString("$ns:$key")
            if (primary == null || ns == "minecraft") {
                logger.warning("[Ownership] In config.yml, ownership.namespace and ownership.key do not make a" +
                    " usable name ('$ns:$key'), so the standard one is being used instead ($defaultNs:adp_owner)." +
                    " Letters, numbers, dots, dashes and underscores only, and the first part cannot be 'minecraft'.")
                primary = NamespacedKey.fromString("$defaultNs:adp_owner")!!
            }

            val legacy = LinkedHashSet<NamespacedKey>()
            for (raw in cfg.getStringList("ownership.legacy_keys")) {
                val parsed = NamespacedKey.fromString(raw.lowercase().trim())
                when {
                    parsed == null -> logger.warning("[Ownership] In config.yml, ownership.legacy_keys includes" +
                        " '$raw', which is not a usable name, so it is being skipped. It should look like" +
                        " 'someplugin:some_name'.")
                    parsed.namespace == "minecraft" -> logger.warning("[Ownership] In config.yml, ownership.legacy_keys includes" +
                        " '$raw', which uses the reserved 'minecraft' namespace, so it is being skipped.")
                    else -> legacy.add(parsed)
                }
            }

            // Every key the marker records but the config no longer names still exists on items
            // out in the world, so keep reading it. The file keeps the whole history, current
            // key first, so a second rename does not forget the first.
            val marker = File(plugin.dataFolder, MARKER_FILE)
            try {
                plugin.dataFolder.mkdirs()
                val history = if (marker.exists()) marker.readLines().map { it.trim() }.filter { it.isNotEmpty() } else emptyList()
                for (previous in history) {
                    if (previous == primary.toString()) continue
                    NamespacedKey.fromString(previous)?.let {
                        if (it.namespace != "minecraft" && legacy.add(it) && previous == history.first()) {
                            logger.info("[Ownership] Ownership mark name changed from '$previous' to '$primary'." +
                                " The old name is saved in $MARKER_FILE, so existing items stay tracked and update automatically.")
                        }
                    }
                }
                val keep = (listOf(primary.toString()) + history + legacy.map { it.toString() }).distinct()
                marker.writeText(keep.joinToString("\n", postfix = "\n"))
            } catch (e: Exception) {
                logger.warning("[Ownership] Could not save $MARKER_FILE, which tracks old owner mark names." +
                    " If you rename the mark later, older items may stop being recognised." +
                    " Details: ${e.message}")
            }

            legacy.remove(primary)
            return OwnershipKeys(primary, legacy.toList())
        }
    }
}
