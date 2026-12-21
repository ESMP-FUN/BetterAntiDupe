package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.KeyedThrottle
import com.esmpfun.antidupe.enforce.EnforcementService
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.LedgerAction
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.setup.SetupReminderService
import com.esmpfun.antidupe.util.ErrorReporter
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.OfflinePlayer
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class LedgerSubcommand(
    val name: String,
    val permission: String?,
    val execute: (CommandSender, ChainOfCustody, Array<out String>) -> Unit,
    val tabComplete: (CommandSender, ChainOfCustody, Array<out String>) -> List<String> = { _, _, _ -> emptyList() }
)

internal class CommandSupport(
    val plugin: JavaPlugin,
    val scope: CoroutineScope,
    val scheduler: PlatformScheduler,
    val chainOfCustody: () -> ChainOfCustody?,
    val enforcement: () -> EnforcementService?,
    val serverWarnings: () -> List<String> = { emptyList() },
    val tagStripStatus: () -> com.esmpfun.antidupe.net.TagStripStatus? = { null },
    private val commandCooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val clock: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val DEFAULT_COOLDOWN_MS = 3_000L
        const val NEGATIVE_LOOKUP_TTL_MS = 60_000L
        private const val MAX_NEGATIVE_CACHE_ENTRIES = 512

        private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        private val cachedOfflinePlayerMethod by lazy {
            runCatching {
                Bukkit::class.java.getMethod("getOfflinePlayerIfCached", String::class.java)
            }.getOrNull()
        }

        fun formatTimestamp(epochMs: Long): String =
            DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

        fun parseUuidOrNull(raw: String): UUID? =
            if (UUID_PATTERN.matches(raw)) runCatching { UUID.fromString(raw) }.getOrNull() else null
    }

    private val commandThrottle = KeyedThrottle(
        windowMs = commandCooldownMs.coerceAtLeast(1L),
        clock = clock
    )

    // Negative cache for unknown offline players so repeated typos do not spam Mojang lookups.
    private val unknownPlayerCache = ConcurrentHashMap<String, Long>()
    private val inFlightLookups = ConcurrentHashMap<String, MutableList<Pair<CommandSender, (UUID, String) -> Unit>>>()

    fun hasAnyLedgerPermission(sender: CommandSender): Boolean =
        sender.hasPermission("antidupe.ledger.view") ||
            sender.hasPermission("antidupe.ledger.manage") ||
            sender.hasPermission("antidupe.ledger.remove") ||
            sender.hasPermission("antidupe.ledger.verify") ||
            sender.hasPermission("antidupe.ledger.tp")

    fun hasAnyAdpPermission(sender: CommandSender): Boolean =
        hasAnyLedgerPermission(sender) ||
            sender.hasPermission("antidupe.admin") ||
            sender.hasPermission("antidupe.admin.update") ||
            sender.hasPermission(SetupReminderService.PERMISSION)

    fun requireAdmin(sender: CommandSender): Boolean {
        if (sender.hasPermission("antidupe.admin")) return true
        sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-admin"))
        return false
    }

    fun requireLedgerPerm(sender: CommandSender, perm: String): Boolean {
        if (sender.hasPermission(perm)) return true
        sender.sendMessage(Messages.msgFor(sender, "commands.no-permission"))
        return false
    }

    fun allowExpensiveAction(sender: CommandSender, actionKey: String): Boolean {
        if (commandCooldownMs <= 0L) return true
        val senderKey = (sender as? Player)?.uniqueId?.toString() ?: "console:${sender.name}"
        if (commandThrottle.allow("$senderKey:$actionKey")) return true
        sender.sendMessage(Messages.msgFor(sender, "commands.cooldown"))
        return false
    }

    fun requireOnlineExact(sender: CommandSender, playerName: String, offlineKey: String): Player? =
        Bukkit.getPlayerExact(playerName) ?: run {
            sender.sendMessage(Messages.msgFor(sender, offlineKey, "player" to playerName))
            null
        }

    fun usage(sender: CommandSender, usage: String) {
        val localized = usage
            .replace("<player>", "<${Messages.msgFor(sender, "commands.usage-args.player")}>")
            .replace("<item>", "<${Messages.msgFor(sender, "commands.usage-args.item")}>")
            .replace("[amount]", "[${Messages.msgFor(sender, "commands.usage-args.amount")}]")
            .replace("<world>", "<${Messages.msgFor(sender, "commands.usage-args.world")}>")
        sender.sendMessage(Messages.msgFor(sender, "commands.usage", "usage" to localized))
    }

    fun actionLabel(sender: CommandSender, action: LedgerAction): String {
        val key = "commands.history.actions.${action.name.lowercase().replace('_', '-')}"
        return Messages.msgOrNull(sender, key) ?: action.name
    }

    /**
     * Reads run off the main thread, so a storage failure would otherwise leave the sender with
     * no reply at all and the stack trace only in the console.
     */
    fun launchReplying(sender: CommandSender, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ErrorReporter.report("command", e)
                scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.storage-unavailable"))
                })
            }
        }
    }

    /**
     * Resolves a player by UUID, online exact name, suspect cache, Paper cached offline profile,
     * or async offline/Mojang lookup (falling back to ledger existence on multi-server Redis
     * networks where a player may never have joined this backend). Unknown lookups are
     * negative-cached and concurrent lookups for the same key are coalesced.
     */
    fun resolvePlayer(name: String, sender: CommandSender, onResolved: (UUID, String) -> Unit) {
        val coc = chainOfCustody()
        val parsedUuid = parseUuidOrNull(name)
        val cacheKey = parsedUuid?.toString()?.lowercase() ?: name.lowercase()

        if (parsedUuid != null) {
            Bukkit.getPlayer(parsedUuid)?.let {
                unknownPlayerCache.remove(cacheKey)
                return onResolved(parsedUuid, it.name)
            }
            coc?.getSuspect(parsedUuid)?.let {
                unknownPlayerCache.remove(cacheKey)
                return onResolved(parsedUuid, it.playerName)
            }
        } else {
            Bukkit.getPlayerExact(name)?.let {
                unknownPlayerCache.remove(cacheKey)
                return onResolved(it.uniqueId, it.name)
            }
            coc?.getSuspects()
                ?.firstOrNull { it.playerName.equals(name, ignoreCase = true) }
                ?.let {
                    unknownPlayerCache.remove(cacheKey)
                    return onResolved(it.playerId, it.playerName)
                }
        }

        val now = clock()
        val cachedExpiry = unknownPlayerCache[cacheKey]
        if (cachedExpiry != null) {
            if (now < cachedExpiry) {
                sender.sendMessage(Messages.msgFor(sender, "commands.unknown-player", "player" to name))
                return
            }
            unknownPlayerCache.remove(cacheKey, cachedExpiry)
        }

        sender.sendMessage(Messages.msgFor(sender, "commands.player-lookup", "player" to name))
        var shouldStart = false
        inFlightLookups.compute(cacheKey) { _, existing ->
            if (existing == null) {
                shouldStart = true
                mutableListOf(sender to onResolved)
            } else {
                existing.add(sender to onResolved)
                existing
            }
        }
        if (!shouldStart) return

        scope.launch {
            try {
                val uuidAndKnown: Triple<UUID, String, Boolean> = if (parsedUuid != null) {
                    val offline = Bukkit.getOfflinePlayer(parsedUuid)
                    val knownLocally = offline.isOnline || offline.hasPlayedBefore()
                    val canonicalName = offline.name ?: parsedUuid.toString()
                    val hasRecords = knownLocally || (chainOfCustody()?.hasLedgerData(parsedUuid) == true)
                    Triple(parsedUuid, canonicalName, hasRecords)
                } else {
                    val cached = cachedOfflinePlayerMethod?.let { method ->
                        runCatching { method.invoke(null, name) as? OfflinePlayer }.getOrNull()
                    }
                    @Suppress("DEPRECATION")
                    val offline = cached ?: Bukkit.getOfflinePlayer(name)
                    val knownLocally = offline.isOnline || offline.hasPlayedBefore()
                    val canonicalName = offline.name ?: name
                    val hasRecords = knownLocally || (chainOfCustody()?.hasLedgerData(offline.uniqueId) == true)
                    Triple(offline.uniqueId, canonicalName, hasRecords)
                }
                val (resolvedUuid, canonicalName, hasRecords) = uuidAndKnown
                if (hasRecords) {
                    unknownPlayerCache.remove(cacheKey)
                } else {
                    val expiresAt = clock() + NEGATIVE_LOOKUP_TTL_MS
                    unknownPlayerCache[cacheKey] = expiresAt
                    if (unknownPlayerCache.size > MAX_NEGATIVE_CACHE_ENTRIES) {
                        val cutoff = clock()
                        unknownPlayerCache.entries.removeIf { cutoff >= it.value }
                        if (unknownPlayerCache.size > MAX_NEGATIVE_CACHE_ENTRIES) {
                            unknownPlayerCache.clear()
                        }
                    }
                }
                val waiters = inFlightLookups.remove(cacheKey).orEmpty()
                scheduler.runMain(Runnable {
                    for ((waiter, callback) in waiters) {
                        if (hasRecords) callback(resolvedUuid, canonicalName)
                        else waiter.sendMessage(Messages.msgFor(waiter, "commands.unknown-player", "player" to name))
                    }
                })
            } catch (e: CancellationException) {
                inFlightLookups.remove(cacheKey)
                throw e
            } catch (e: Exception) {
                val waiters = inFlightLookups.remove(cacheKey).orEmpty()
                ErrorReporter.report("command", e)
                scheduler.runMain(Runnable {
                    for ((waiter, _) in waiters) {
                        waiter.sendMessage(Messages.msgFor(waiter, "commands.storage-unavailable"))
                    }
                })
            }
        }
    }

    fun onlineNames(sender: CommandSender, prefix: String): List<String> {
        val viewer = sender as? Player
        val lower = prefix.lowercase()
        return Bukkit.getOnlinePlayers()
            .filter { viewer == null || viewer.canSee(it) }
            .map { it.name }
            .filter { it.lowercase().startsWith(lower) }
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    /** Suspects are listed first so the names an admin is actually after are at the top. */
    fun suspectAndOnlineNames(sender: CommandSender, prefix: String): List<String> {
        val lower = prefix.lowercase()
        val suspects = chainOfCustody()?.getSuspects()
            ?.map { it.playerName }
            .orEmpty()
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
        val online = onlineNames(sender, prefix)
        return (suspects.filter { it.lowercase().startsWith(lower) } + online)
            .distinct()
    }

    fun trackedItemNames(coc: ChainOfCustody, prefix: String): List<String> {
        val lower = prefix.lowercase()
        val all = coc.trackedMaterials.map { it.key.key }.sorted()
        if (lower.isEmpty()) return all
        val prefixMatches = all.filter { it.lowercase().startsWith(lower) }
        val substringMatches = all.filter { !it.lowercase().startsWith(lower) && it.lowercase().contains(lower) }
        return prefixMatches + substringMatches
    }
}
