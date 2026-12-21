package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.enforce.EnforcementService
import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.bukkit.Bukkit
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.plugin.java.JavaPlugin
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import kotlin.math.abs

class AdpCommand(
    private val plugin: JavaPlugin,
    private val scope: CoroutineScope,
    private val scheduler: PlatformScheduler
) : CommandExecutor, TabCompleter {

    companion object {
        private const val MAX_ACCEPT_AMOUNT = 100_000
        private const val MAX_WORLD_COORD = 30_000_000.0
        private val DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
        private val UUID_PATTERN = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

        private val cachedOfflinePlayerMethod by lazy {
            runCatching {
                Bukkit::class.java.getMethod("getOfflinePlayerIfCached", String::class.java)
            }.getOrNull()
        }

        private fun formatTimestamp(epochMs: Long): String =
            DATE_FORMATTER.format(Instant.ofEpochMilli(epochMs).atZone(ZoneId.systemDefault()))

        private fun parseUuidOrNull(raw: String): UUID? =
            if (UUID_PATTERN.matches(raw)) runCatching { UUID.fromString(raw) }.getOrNull() else null
    }

    private var chainOfCustody: ChainOfCustody? = null

    private var enforcement: EnforcementService? = null
    var onReload: (() -> List<String>)? = null
    var onTestAlert: ((CommandSender) -> Unit)? = null
    var setup: SetupCommand? = null

    fun setChainOfCustody(coc: ChainOfCustody) { this.chainOfCustody = coc }
    fun setEnforcement(service: EnforcementService) { this.enforcement = service }

    private fun requireAdmin(sender: CommandSender): Boolean {
        if (sender.hasPermission("antidupe.admin")) return true
        sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-admin"))
        return false
    }

    /**
     * Resolves a player by UUID, online exact name, suspect cache, Paper cached offline profile,
     * or async offline/Mojang lookup (falling back to ledger existence on multi-server Redis
     * networks where a player may never have joined this backend).
     */
    private fun resolvePlayer(name: String, sender: CommandSender, onResolved: (UUID, String) -> Unit) {
        val parsedUuid = parseUuidOrNull(name)
        if (parsedUuid != null) {
            Bukkit.getPlayer(parsedUuid)?.let { return onResolved(parsedUuid, it.name) }
            chainOfCustody?.getSuspect(parsedUuid)?.let { return onResolved(parsedUuid, it.playerName) }
            sender.sendMessage(Messages.msgFor(sender, "commands.player-lookup", "player" to name))
            launchReplying(sender) {
                val offline = Bukkit.getOfflinePlayer(parsedUuid)
                val knownLocally = offline.isOnline || offline.hasPlayedBefore()
                val canonicalName = offline.name ?: parsedUuid.toString()
                val hasRecords = knownLocally || (chainOfCustody?.hasLedgerData(parsedUuid) == true)
                scheduler.runMain(Runnable {
                    if (hasRecords) onResolved(parsedUuid, canonicalName)
                    else sender.sendMessage(Messages.msgFor(sender, "commands.unknown-player", "player" to name))
                })
            }
            return
        }

        Bukkit.getPlayerExact(name)?.let { return onResolved(it.uniqueId, it.name) }
        chainOfCustody?.getSuspects()
            ?.firstOrNull { it.playerName.equals(name, ignoreCase = true) }
            ?.let { return onResolved(it.playerId, it.playerName) }

        sender.sendMessage(Messages.msgFor(sender, "commands.player-lookup", "player" to name))
        launchReplying(sender) {
            val cached = cachedOfflinePlayerMethod?.let { method ->
                runCatching { method.invoke(null, name) as? org.bukkit.OfflinePlayer }.getOrNull()
            }
            @Suppress("DEPRECATION")
            val offline = cached ?: Bukkit.getOfflinePlayer(name)
            val knownLocally = offline.isOnline || offline.hasPlayedBefore()
            val canonicalName = offline.name ?: name
            val hasRecords = knownLocally || (chainOfCustody?.hasLedgerData(offline.uniqueId) == true)
            scheduler.runMain(Runnable {
                if (hasRecords) onResolved(offline.uniqueId, canonicalName)
                else sender.sendMessage(Messages.msgFor(sender, "commands.unknown-player", "player" to name))
            })
        }
    }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (args.isEmpty()) { showHelp(sender); return true }
        when (args[0].lowercase()) {
            "ledger", "coc", "chain" -> handleLedger(sender, args.drop(1).toTypedArray())
            "update" -> {
                // Checked here as well as in PluginPulse: if the library ever stops enforcing
                // its own declared permission, /adp update download becomes a public command.
                if (!sender.hasPermission("antidupe.admin.update")) {
                    sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-update"))
                } else {
                    io.github.darkstarworks.pluginpulse.PluginPulse.handleUpdateCommand(
                        plugin, sender, args.copyOfRange(1, args.size))
                }
            }
            // setup checks its own permission.
            "setup" -> setup?.execute(sender, args.drop(1)) ?: sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            "reload" -> if (requireAdmin(sender)) reload(sender)
            "marks" -> if (requireAdmin(sender)) showMarks(sender)
            "fixstacks" -> if (requireAdmin(sender)) fixStacks(sender, args.getOrNull(1))
            "test" -> if (requireAdmin(sender)) {
                if (args.size < 2 || args[1].equals("alert", ignoreCase = true)) {
                    onTestAlert?.invoke(sender) ?: sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
                } else usage(sender, "/adp test alert")
            }
            "help", "?" -> showHelp(sender)
            else -> sender.sendMessage(Messages.msgFor(sender, "commands.unknown-subcommand"))
        }
        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        if (args.size == 1) {
            val subs = mutableListOf<String>()
            if (hasAnyLedgerPermission(sender) && chainOfCustody != null) subs.add("ledger")
            if (sender.hasPermission("antidupe.admin")) subs.addAll(listOf("fixstacks", "marks", "reload", "test"))
            if (sender.hasPermission("antidupe.admin.update")) subs.add("update")
            if (sender.hasPermission(com.esmpfun.antidupe.setup.SetupReminderService.PERMISSION)) subs.add("setup")
            subs.add("help")
            return subs.filter { it.startsWith(args[0].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "setup" &&
            sender.hasPermission(com.esmpfun.antidupe.setup.SetupReminderService.PERMISSION)) {
            return SetupCommand.SUBCOMMANDS.filter { it.startsWith(args[1].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "test" && sender.hasPermission("antidupe.admin")) {
            return listOf("alert").filter { it.startsWith(args[1].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "fixstacks" && sender.hasPermission("antidupe.admin")) {
            return onlineNames(args[1])
        }
        if (args.size >= 2 && args[0].lowercase() == "update") {
            if (!sender.hasPermission("antidupe.admin.update")) return emptyList()
            if (args.size == 2) return listOf("check", "download", "restore", "status")
                .filter { it.startsWith(args[1].lowercase()) }
            return emptyList()
        }
        if (args.size >= 2 && args[0].lowercase() in listOf("ledger", "coc", "chain")) {
            if (!hasAnyLedgerPermission(sender) || chainOfCustody == null) return emptyList()
            val canView = sender.hasPermission("antidupe.ledger.view")
            val canManage = sender.hasPermission("antidupe.ledger.manage")
            return when (args.size) {
                2 -> buildList {
                    if (canView) addAll(listOf("status", "balance", "history", "witness", "suspects", "stash", "trust", "verify", "help"))
                    if (canManage) addAll(listOf("reconcile", "remove", "confirm", "clear", "accept"))
                }.filter { it.startsWith(args[1].lowercase()) }
                3 -> when (args[1].lowercase()) {
                    // reconcile and remove need the player online; the rest accept offline names too.
                    "reconcile", "remove" -> if (canManage) onlineNames(args[2]) else emptyList()
                    "confirm", "clear", "accept" -> if (canManage) suspectAndOnlineNames(args[2]) else emptyList()
                    "balance", "history", "witness", "trust", "stash", "verify" ->
                        if (canView) suspectAndOnlineNames(args[2]) else emptyList()
                    else -> emptyList()
                }
                4 -> if (canManage && args[1].equals("remove", ignoreCase = true))
                    listOf("confirm").filter { it.startsWith(args[3].lowercase()) } else emptyList()
                else -> emptyList()
            }
        }
        return emptyList()
    }

    private fun onlineNames(prefix: String): List<String> =
        Bukkit.getOnlinePlayers().map { it.name }
            .filter { it.lowercase().startsWith(prefix.lowercase()) }

    /** Suspects are listed first so the names an admin is actually after are at the top. */
    private fun suspectAndOnlineNames(prefix: String): List<String> {
        val lower = prefix.lowercase()
        val suspects = chainOfCustody?.getSuspects()?.map { it.playerName }.orEmpty()
        return (suspects + Bukkit.getOnlinePlayers().map { it.name })
            .distinct()
            .filter { it.lowercase().startsWith(lower) }
    }

    private fun showHelp(sender: CommandSender) {
        sender.sendMessage(Messages.msgFor(sender, "commands.help.header"))
        sender.sendMessage(Messages.msgFor(sender, "commands.help.title"))
        sender.sendMessage("")
        if (hasAnyLedgerPermission(sender) && chainOfCustody != null) {
            Messages.listFor(sender, "commands.help.admin-lines").forEach { sender.sendMessage(it) }
        }
        if (sender.hasPermission("antidupe.admin")) {
            Messages.listFor(sender, "commands.help.admin-only-lines").forEach { sender.sendMessage(it) }
        }
        if (sender.hasPermission(com.esmpfun.antidupe.setup.SetupReminderService.PERMISSION)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.help.setup-line"))
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.help.user-line"))
        sender.sendMessage(Messages.msgFor(sender, "commands.help.header"))
    }

    private fun showMarks(sender: CommandSender) {
        val marks = chainOfCustody?.ownershipManager ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized")); return
        }
        if (!marks.signing) { sender.sendMessage(Messages.msgFor(sender, "commands.marks.off")); return }
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.header"))
        if (marks.previousSigningKeys == 0) {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.key-single", "key" to marks.signingKeyId))
        } else {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.key", "key" to marks.signingKeyId, "previous" to marks.previousSigningKeys))
        }
        sender.sendMessage(Messages.msgFor(sender, if (marks.trustsUnsigned) "commands.marks.unsigned-trusted" else "commands.marks.unsigned-ignored"))
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.resigned", "count" to marks.resigned.get()))
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.forged", "count" to marks.forgedReported.get()))
    }

    private fun fixStacks(sender: CommandSender, name: String?) {
        val coc = chainOfCustody ?: run { sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized")); return }
        val target = when {
            name != null -> Bukkit.getPlayerExact(name) ?: run {
                sender.sendMessage(Messages.msgFor(sender, "commands.fixstacks.must-be-online", "player" to name))
                return
            }
            else -> sender as? org.bukkit.entity.Player ?: run {
                usage(sender, "/adp fixstacks <player>")
                return
            }
        }
        val senderLocale = Messages.localeOf(sender)
        val targetName = target.name
        scheduler.runForEntity(
            target,
            Runnable {
                val fixed = coc.fixStacks(target)
                scheduler.runMain(Runnable {
                    sender.sendMessage(
                        Messages.formatForLocale(senderLocale, "commands.fixstacks.done", "player" to targetName, "count" to fixed)
                    )
                })
            },
            Runnable {
                scheduler.runMain(Runnable {
                    sender.sendMessage(
                        Messages.formatForLocale(senderLocale, "commands.fixstacks.must-be-online", "player" to targetName)
                    )
                })
            }
        )
    }

    private fun usage(sender: CommandSender, usage: String) {
        val localized = usage
            .replace("<player>", "<${Messages.msgFor(sender, "commands.usage-args.player")}>")
            .replace("<item>", "<${Messages.msgFor(sender, "commands.usage-args.item")}>")
            .replace("[amount]", "[${Messages.msgFor(sender, "commands.usage-args.amount")}]")
            .replace("<world>", "<${Messages.msgFor(sender, "commands.usage-args.world")}>")
        sender.sendMessage(Messages.msgFor(sender, "commands.usage", "usage" to localized))
    }

    private fun actionLabel(sender: CommandSender, action: com.esmpfun.antidupe.ledger.LedgerAction): String {
        val key = "commands.history.actions.${action.name.lowercase().replace('_', '-')}"
        return Messages.msgOrNull(sender, key) ?: action.name
    }

    private fun hasAnyLedgerPermission(sender: CommandSender): Boolean =
        sender.hasPermission("antidupe.ledger.view") ||
            sender.hasPermission("antidupe.ledger.manage") ||
            sender.hasPermission("antidupe.ledger.tp")

    private fun requireLedgerPerm(sender: CommandSender, perm: String): Boolean {
        if (sender.hasPermission(perm)) return true
        sender.sendMessage(Messages.msgFor(sender, "commands.no-permission"))
        return false
    }

    private fun handleLedger(sender: CommandSender, args: Array<out String>) {
        if (!hasAnyLedgerPermission(sender)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.no-permission")); return
        }
        val coc = chainOfCustody ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized")); return
        }
        if (args.isEmpty()) { showLedgerHelp(sender); return }
        when (args[0].lowercase()) {
            "status" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) ledgerStatus(sender, coc)
            "balance" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) {
                if (args.size < 2) usage(sender, "/adp ledger balance <player>")
                else ledgerBalance(sender, coc, args[1])
            }
            "history" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) {
                if (args.size < 2) usage(sender, "/adp ledger history <player>")
                else ledgerHistory(sender, coc, args[1])
            }
            "witness" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) {
                if (args.size < 2) usage(sender, "/adp ledger witness <player>")
                else ledgerWitness(sender, coc, args[1])
            }
            "suspects" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) ledgerSuspects(sender, coc)
            "stash" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) {
                if (args.size < 2) usage(sender, "/adp ledger stash <player>")
                else ledgerStash(sender, coc, args[1])
            }
            "confirm" -> if (requireLedgerPerm(sender, "antidupe.ledger.manage")) {
                if (args.size < 2) usage(sender, "/adp ledger confirm <player>")
                else ledgerVerdict(sender, coc, args[1], confirm = true)
            }
            "clear" -> if (requireLedgerPerm(sender, "antidupe.ledger.manage")) {
                if (args.size < 2) usage(sender, "/adp ledger clear <player>")
                else ledgerVerdict(sender, coc, args[1], confirm = false)
            }
            "accept" -> if (requireLedgerPerm(sender, "antidupe.ledger.manage")) {
                if (args.size < 3) usage(sender, "/adp ledger accept <player> <item> [amount]")
                else ledgerAccept(sender, coc, args[1], args[2], args.getOrNull(3))
            }
            "reconcile" -> if (requireLedgerPerm(sender, "antidupe.ledger.manage")) {
                if (args.size < 2) usage(sender, "/adp ledger reconcile <player>")
                else ledgerReconcile(sender, coc, args[1])
            }
            "remove" -> if (requireLedgerPerm(sender, "antidupe.ledger.manage")) {
                when {
                    args.size < 2 -> usage(sender, "/adp ledger remove <player>")
                    args.size == 2 -> ledgerRemove(sender, coc, args[1], confirmed = false)
                    args.size == 3 && args[2].equals("confirm", ignoreCase = true) ->
                        ledgerRemove(sender, coc, args[1], confirmed = true)
                    else -> usage(sender, "/adp ledger remove <player> [confirm]")
                }
            }
            "trust" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) {
                if (args.size < 2) usage(sender, "/adp ledger trust <player>")
                else ledgerTrust(sender, coc, args[1])
            }
            "verify" -> if (requireLedgerPerm(sender, "antidupe.ledger.view")) ledgerVerify(sender, coc, args.getOrNull(1))
            // Internal target of the clickable stash coordinates; see Chat.clickRunCommand.
            "tp" -> if (requireLedgerPerm(sender, "antidupe.ledger.tp")) {
                if (args.size < 5) usage(sender, "/adp ledger tp <world> <x> <y> <z>")
                else {
                    val worldName = args.slice(1 until args.size - 3).joinToString(" ")
                    ledgerTp(sender, worldName, args[args.size - 3], args[args.size - 2], args[args.size - 1])
                }
            }
            "help" -> showLedgerHelp(sender)
            else -> sender.sendMessage(Messages.msgFor(sender, "commands.unknown-ledger-subcommand"))
        }
    }

    /**
     * Reads run off the main thread, so a storage failure would otherwise leave the sender with
     * no reply at all and the stack trace only in the console.
     */
    private fun launchReplying(sender: CommandSender, block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                com.esmpfun.antidupe.util.ErrorReporter.report("command", e)
                scheduler.runMain(Runnable { sender.sendMessage(Messages.msgFor(sender, "commands.storage-unavailable")) })
            }
        }
    }

    private fun showLedgerHelp(sender: CommandSender) {
        sender.sendMessage(Messages.listFor(sender, "commands.ledger-help").joinToString("\n"))
    }

    private fun ledgerStatus(sender: CommandSender, coc: ChainOfCustody) {
        launchReplying(sender) {
            val stats = coc.getSystemStats()
            val tip = coc.getChainTip()
            scheduler.runMain(Runnable {
                sender.sendMessage(buildString {
                    append(Messages.msgFor(sender, "commands.status.header")).append("\n")
                    append(Messages.msgFor(sender, "commands.status.tip",
                        "tip" to (tip?.lastEntryId?.toString()?.take(8) ?: Messages.msgFor(sender, "commands.status.empty")))).append("\n")
                    append(Messages.msgFor(sender, "commands.status.hash",
                        "hash" to (tip?.lastHash?.take(16) ?: Messages.msgFor(sender, "commands.status.na")))).append("\n")
                    append(Messages.msgFor(sender, "commands.status.suspects", "count" to stats.activeSuspects))
                    if (stats.suspectNames.isNotEmpty()) {
                        append("\n").append(Messages.msgFor(sender, "commands.status.suspect-names",
                            "names" to stats.suspectNames.joinToString(", ")))
                    }
                    if (stats.degradedHooks.isNotEmpty()) {
                        append("\n").append(Messages.msgFor(sender, "commands.status.degraded-hooks",
                            "hooks" to stats.degradedHooks.joinToString(", ")))
                    }
                })
            })
        }
    }

    private fun ledgerBalance(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            launchReplying(sender) {
                val balances = coc.getAllBalances(uuid).filterKeys { it != org.bukkit.Material.AIR }
                scheduler.runMain(Runnable {
                    if (balances.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.balance.none", "player" to resolvedName)); return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.balance.header", "player" to resolvedName))
                    balances.entries.sortedByDescending { it.value }.forEach { (mat, count) ->
                        val key = if (count > 0) "commands.balance.line-positive" else "commands.balance.line-negative"
                        sender.sendMessage(Messages.msgFor(sender, key, "material" to mat.name, "count" to count))
                    }
                })
            }
        }
    }

    private fun ledgerHistory(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            launchReplying(sender) {
                val history = coc.getPlayerHistory(uuid, limit = 15)
                scheduler.runMain(Runnable {
                    if (history.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.history.none", "player" to resolvedName)); return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.history.header", "player" to resolvedName))
                    history.forEach { entry ->
                        val time = formatTimestamp(entry.timestamp)
                        val qty = if (entry.quantity >= 0)
                            Messages.msgFor(sender, "commands.history.qty-gain", "n" to entry.quantity)
                        else Messages.msgFor(sender, "commands.history.qty-loss", "n" to entry.quantity)
                        val witness = entry.metadata.witnessCount
                            ?.let { Messages.msgFor(sender, "commands.history.witness-suffix", "count" to it) } ?: ""
                        sender.sendMessage(Messages.msgFor(sender, "commands.history.line",
                            "time" to time, "action" to actionLabel(sender, entry.action), "qty" to qty,
                            "material" to entry.material.name, "witness" to witness))
                    }
                })
            }
        }
    }

    private fun ledgerWitness(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            val stats = coc.getWitnessStats(uuid)
            val reason = stats.suspicionReasonKey
                ?.let { Messages.msgFor(sender, it, stats.suspicionReasonArgs) }
                ?: stats.suspicionReason
            sender.sendMessage(buildString {
                append(Messages.msgFor(sender, "commands.witness.header", "player" to resolvedName)).append("\n")
                append(Messages.msgFor(sender, "commands.witness.total", "count" to stats.totalActions)).append("\n")
                append(Messages.msgFor(sender, "commands.witness.witnessed",
                    "count" to stats.witnessedActions, "percent" to (stats.witnessRatio * 100).toInt())).append("\n")
                append(Messages.msgFor(sender, "commands.witness.verified", "count" to stats.verifiedActions)).append("\n")
                append(Messages.msgFor(sender, "commands.witness.solo", "count" to stats.soloActions)).append("\n")
                append(Messages.msgFor(sender, "commands.witness.trust",
                    "score" to String.format(Messages.javaLocaleFor(sender), "%.1f", stats.trustScore))).append("\n")
                if (stats.isSuspicious) append(Messages.msgFor(sender, "commands.witness.suspicious", "reason" to reason))
                else append(Messages.msgFor(sender, "commands.witness.ok"))
            })
        }
    }

    private fun ledgerSuspects(sender: CommandSender, coc: ChainOfCustody) {
        val suspects = coc.getSuspects()
        if (suspects.isEmpty()) { sender.sendMessage(Messages.msgFor(sender, "commands.suspects.none")); return }
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.header", "count" to suspects.size))
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.legend"))
        suspects.sortedByDescending { it.violationCount }.forEach { s ->
            val top = s.getTotalExcess().maxByOrNull { it.value }
            val topSuffix = top?.let {
                Messages.msgFor(sender, "commands.suspects.entry-top-material",
                    "material" to it.key.name, "excess" to it.value)
            } ?: ""
            sender.sendMessage(Messages.msgFor(sender, "commands.suspects.entry",
                "player" to s.playerName, "violations" to s.violationCount) + topSuffix)
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.hint"))
    }

    private fun ledgerStash(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            launchReplying(sender) {
                val stashes = coc.getPlayerStashes(uuid, limit = 20)
                scheduler.runMain(Runnable {
                    if (stashes.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.stash.none", "player" to resolvedName)); return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.stash.header", "player" to resolvedName))

                    for (entry in stashes) {
                        val time = formatTimestamp(entry.timestamp)
                        val container = entry.metadata.containerType ?: actionLabel(sender, entry.action)
                        val coords = parseContainerCoords(entry.metadata.containerLocation)
                            ?: parseEntryCoords(entry)
                        val absQty = kotlin.math.abs(entry.quantity)

                        val prefix = Messages.msgFor(sender, "commands.stash.line-prefix",
                            "time" to time, "qty" to absQty,
                            "material" to entry.material.name, "container" to container).trimEnd() + " "
                        if (coords != null) {
                            val (world, x, y, z) = coords
                            val display = Messages.msgFor(sender, "commands.stash.location",
                                "world" to world, "x" to x, "y" to y, "z" to z)
                            if (sender.hasPermission("antidupe.ledger.tp")) {
                                val msg = Chat.line()
                                    .text(prefix)
                                    .clickRunCommand(display, "/adp ledger tp $world $x $y $z",
                                        hover = Messages.msgFor(sender, "commands.stash.hover"))
                                    .build()
                                sender.sendChat(msg)
                            } else {
                                sender.sendMessage(prefix + display)
                            }
                        } else {
                            sender.sendMessage(prefix + Messages.msgFor(sender, "commands.stash.location-unknown"))
                        }
                    }
                })
            }
        }
    }

    private fun ledgerTp(sender: CommandSender, worldName: String, xs: String, ys: String, zs: String) {
        val player = sender as? org.bukkit.entity.Player ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.players-only")); return
        }
        val world = Bukkit.getWorld(worldName) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.world-not-found", "world" to worldName)); return
        }
        val x = xs.toDoubleOrNull(); val y = ys.toDoubleOrNull(); val z = zs.toDoubleOrNull()
        if (x == null || y == null || z == null) {
            usage(sender, "/adp ledger tp <world> <x> <y> <z>"); return
        }
        val minY = world.minHeight - 64.0
        val maxY = world.maxHeight + 256.0
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() ||
            abs(x) > MAX_WORLD_COORD || abs(z) > MAX_WORLD_COORD || y !in minY..maxY
        ) {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.invalid-coords")); return
        }
        val locale = Messages.localeOf(player)
        fun reportResult(ok: Boolean) {
            val message = if (ok) {
                Messages.formatForLocale(locale, "commands.tp.success", "world" to worldName, "x" to xs, "y" to ys, "z" to zs)
            } else {
                Messages.formatForLocale(locale, "commands.tp.failed")
            }
            scheduler.runForEntity(player, Runnable {
                if (player.isOnline) player.sendMessage(message)
            })
        }
        scheduler.runForEntity(player, Runnable {
            val loc = org.bukkit.Location(world, x + 0.5, y, z + 0.5, player.location.yaw, player.location.pitch)
            try {
                val future: java.util.concurrent.CompletableFuture<Boolean>? =
                    player.teleportAsync(loc)  // Paper only, and safe from any thread
                if (future != null) {
                    future.whenComplete { ok, err -> reportResult(err == null && ok == true) }
                } else {
                    reportResult(false)
                }
            } catch (_: NoSuchMethodError) {
                reportResult(runCatching { player.teleport(loc) }.getOrDefault(false))
            } catch (e: Exception) {
                plugin.logger.warning("[Ledger] Teleport failed for ${player.name}: ${e.message}")
                reportResult(false)
            }
        })
    }

    private fun parseContainerCoords(loc: String?): Coords? {
        if (loc.isNullOrBlank()) return null
        val parts = loc.split(",")
        if (parts.size != 4) return null
        return try {
            Coords(parts[0], parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
        } catch (e: NumberFormatException) { null }
    }

    private fun parseEntryCoords(entry: com.esmpfun.antidupe.ledger.LedgerEntry): Coords? {
        val w = entry.metadata.worldName ?: return null
        val x = entry.metadata.x ?: return null
        val y = entry.metadata.y ?: return null
        val z = entry.metadata.z ?: return null
        return Coords(w, x.toInt(), y.toInt(), z.toInt())
    }

    private data class Coords(val world: String, val x: Int, val y: Int, val z: Int)

    private fun ledgerVerdict(sender: CommandSender, coc: ChainOfCustody, playerName: String, confirm: Boolean) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            if (confirm) {
                coc.confirmSuspect(uuid)
                sender.sendMessage(Messages.msgFor(sender, "commands.verdict.confirmed", "player" to resolvedName))
                // The detection. prefix is where this key used to live; old configs still work.
                val cmd = (plugin.config.getString("on_confirm_command", null)
                    ?: plugin.config.getString("detection.on_confirm_command", ""))?.trim().orEmpty()
                if (cmd.isNotEmpty()) {
                    val resolved = cmd.replace("{player}", resolvedName)
                    scheduler.runMain(Runnable {
                        plugin.server.dispatchCommand(plugin.server.consoleSender, resolved)
                    })
                    sender.sendMessage(Messages.msgFor(sender, "commands.verdict.ran-command", "command" to resolved))
                }
            } else {
                coc.clearVerdict(uuid)
                sender.sendMessage(Messages.msgFor(sender, "commands.verdict.cleared", "player" to resolvedName))
            }
        }
    }

    /** Records items the player got legitimately (a reward, a shop) and clears the alert they caused. */
    private fun ledgerAccept(sender: CommandSender, coc: ChainOfCustody, playerName: String, itemName: String, amountText: String?) {
        val material = org.bukkit.Material.matchMaterial(itemName)
        if (material == null || !material.isItem) {
            sender.sendMessage(Messages.msgFor(sender, "commands.accept.unknown-item", "item" to itemName)); return
        }
        if (material !in coc.trackedMaterials) {
            sender.sendMessage(Messages.msgFor(sender, "commands.accept.not-tracked", "item" to material.key.key)); return
        }
        val amount = if (amountText == null) {
            1
        } else {
            val parsed = amountText.toIntOrNull()
            if (parsed == null || parsed <= 0 || parsed > MAX_ACCEPT_AMOUNT) {
                sender.sendMessage(Messages.msgFor(sender, "commands.accept.invalid-amount",
                    "amount" to amountText, "max" to MAX_ACCEPT_AMOUNT))
                return
            }
            parsed
        }
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            launchReplying(sender) {
                coc.recordSystemGrant(uuid, material, amount, "accepted by ${sender.name}")
                coc.clearVerdict(uuid)
                scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.accept.done",
                        "player" to resolvedName, "amount" to amount, "item" to material.key.key))
                })
            }
        }
    }

    private fun ledgerReconcile(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        val target = Bukkit.getPlayerExact(playerName) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.must-be-online")); return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.running", "player" to target.name))
        coc.reconcileAsync(target, ignoreCooldown = true) { result ->
            scheduler.runMain(Runnable {
                if (result.skipped) {
                    val reason = result.reasonKey?.let { Messages.msgFor(sender, it) } ?: result.reason ?: ""
                    sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.skipped", "reason" to reason))
                    return@Runnable
                }
                when {
                    result.dupeDetected -> {
                        sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.dupe-detected"))
                        result.discrepancies.forEach { d ->
                            sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.discrepancy",
                                "material" to humanizeEnumName(d.material.name), "actual" to d.actual,
                                "expected" to d.expected, "excess" to d.excess))
                        }
                        result.tmarViolations.forEach { t ->
                            sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.tmar",
                                "material" to humanizeEnumName(t.material.name), "acquired" to t.acquired,
                                "limit" to t.limit, "window" to t.windowMinutes))
                        }
                    }
                    result.discrepancies.isNotEmpty() || result.tmarViolations.isNotEmpty() -> {
                        val headerKey = if (result.discrepancies.isEmpty()) "commands.reconcile.tmar-only"
                            else "commands.reconcile.minor-surplus"
                        sender.sendMessage(Messages.msgFor(sender, headerKey))
                        result.discrepancies.forEach { d ->
                            sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.discrepancy",
                                "material" to humanizeEnumName(d.material.name), "actual" to d.actual,
                                "expected" to d.expected, "excess" to d.excess))
                        }
                        result.tmarViolations.forEach { t ->
                            sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.tmar",
                                "material" to humanizeEnumName(t.material.name), "acquired" to t.acquired,
                                "limit" to t.limit, "window" to t.windowMinutes))
                        }
                    }
                    else -> sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.clean"))
                }
            })
        }
    }

    private fun reload(sender: CommandSender) {
        val callback = onReload ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val changed = try {
            callback()
        } catch (e: Exception) {
            plugin.logger.warning("Reload failed: ${e.message}")
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.failed", "error" to (e.message ?: e.javaClass.simpleName)))
            return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.reload.done"))
        if (plugin.config.getBoolean("shadow_mode", true) && plugin.config.getBoolean("auto_delete_dupes", false)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.shadow-overrides-delete"))
        }
        if (changed.isNotEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.restart-needed", "settings" to changed.joinToString(", ")))
        }
    }

    /**
     * Without `confirm` this only lists the surplus, with a click to confirm. The confirmed run
     * counts again, so it removes what is extra at that moment, not what the preview showed.
     */
    /** Players whose confirmed removal is still running, so a second click cannot remove twice. */
    private val removing: MutableSet<UUID> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private fun ledgerRemove(sender: CommandSender, coc: ChainOfCustody, playerName: String, confirmed: Boolean) {
        val service = enforcement ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized")); return
        }
        val target = Bukkit.getPlayerExact(playerName) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.remove.must-be-online")); return
        }
        val targetId = target.uniqueId
        if (confirmed && !removing.add(targetId)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.remove.busy", "player" to target.name)); return
        }
        fun done() { if (confirmed) removing.remove(targetId) }
        // Only counts: a preview must not alert, and with automatic removal on, a confirmed run
        // would otherwise remove the surplus twice.
        coc.reconcileAsync(target, ignoreCooldown = true, quiet = true) { result ->
            if (result.skipped) {
                done()
                scheduler.runMain(Runnable {
                    val reason = result.reasonKey?.let { Messages.msgFor(sender, it) } ?: result.reason ?: ""
                    sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.skipped", "reason" to reason))
                })
                return@reconcileAsync
            }
            val surplus = result.discrepancies.filter { it.excess > 0 }
            if (surplus.isEmpty()) {
                done()
                scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.remove.nothing", "player" to target.name))
                })
                return@reconcileAsync
            }
            if (!confirmed) {
                scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.remove.preview-header", "player" to target.name))
                    surplus.forEach { d ->
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.preview-line",
                            "excess" to d.excess, "material" to d.material.name,
                            "actual" to d.actual, "expected" to d.expected))
                    }
                    sender.sendChat(Chat.line()
                        .text(Messages.msgFor(sender, "commands.remove.preview-confirm").trimEnd() + " ")
                        .clickRunCommand(Messages.msgFor(sender, "commands.remove.confirm-button"),
                            "/adp ledger remove ${target.name} confirm",
                            hover = Messages.msgFor(sender, "commands.remove.confirm-hover"))
                        .build())
                })
                return@reconcileAsync
            }
            scheduler.runForEntity(target, Runnable {
                val outcome = try {
                    if (!target.isOnline) emptyList() else surplus.map { d ->
                        val removed = try {
                            service.removeSurplusNow(target, d.material, d.excess, sender.name)
                        } catch (e: Exception) {
                            plugin.logger.warning("[Enforce] Manual removal failed for ${target.name}: ${e.message}")
                            0
                        }
                        d to removed
                    }
                } finally {
                    done()
                }
                if (outcome.isEmpty()) {
                    scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.must-be-online"))
                    })
                    return@Runnable
                }
                scheduler.runMain(Runnable {
                    for ((d, removed) in outcome) {
                        if (removed > 0) sender.sendMessage(Messages.msgFor(sender, "commands.remove.removed",
                            "removed" to removed, "material" to d.material.name))
                        if (removed < d.excess) sender.sendMessage(Messages.msgFor(sender, "commands.remove.unreachable",
                            "amount" to (d.excess - removed), "material" to d.material.name))
                    }
                })
            }, Runnable {
                done()
                scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.remove.must-be-online"))
                })
            })
        }
    }

    private fun ledgerTrust(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        resolvePlayer(playerName, sender) { uuid, resolvedName ->
            val trust = coc.getTrustScore(uuid)
            val scoreColor = when {
                trust.score >= 80 -> "§a"; trust.score >= 50 -> "§e"
                trust.score >= 20 -> "§6"; else -> "§c"
            }
            sender.sendMessage(buildString {
                append(Messages.msgFor(sender, "commands.trust.header", "player" to resolvedName)).append("\n")
                append(Messages.msgFor(sender, "commands.trust.score",
                    "color" to scoreColor, "score" to String.format(Messages.javaLocaleFor(sender), "%.1f", trust.score))).append("\n")
                append(Messages.msgFor(sender, "commands.trust.verified", "count" to trust.verifiedCount)).append("\n")
                append(Messages.msgFor(sender, "commands.trust.corroborated", "count" to trust.corroboratedCount)).append("\n")
                append(Messages.msgFor(sender, "commands.trust.solo", "count" to trust.soloCount)).append("\n")
                append(Messages.msgFor(sender, "commands.trust.contested", "count" to trust.contestedCount))
            })
        }
    }

    private fun ledgerVerify(sender: CommandSender, coc: ChainOfCustody, playerName: String? = null) {
        if (playerName == null) {
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.start"))
            launchReplying(sender) {
                val result = coc.verifyIntegrity(null)
                scheduler.runMain(Runnable { sendVerifyResult(sender, result) })
            }
        } else {
            resolvePlayer(playerName, sender) { uuid, resolvedName ->
                sender.sendMessage(Messages.msgFor(sender, "commands.verify.start-player", "player" to resolvedName))
                launchReplying(sender) {
                    val result = coc.verifyIntegrity(uuid)
                    scheduler.runMain(Runnable { sendVerifyResult(sender, result) })
                }
            }
        }
    }

    private fun sendVerifyResult(sender: CommandSender, result: com.esmpfun.antidupe.ledger.IntegrityResult) {
        if (result.valid) {
            if (result.resetCount > 0) {
                sender.sendMessage(Messages.msgFor(sender, "commands.verify.ok-with-resets",
                    "count" to result.entriesVerified, "resets" to result.resetCount))
            } else {
                sender.sendMessage(Messages.msgFor(sender, "commands.verify.ok", "count" to result.entriesVerified))
            }
        } else {
            val error = result.errorKey?.let { Messages.msgFor(sender, it, result.errorArgs) } ?: result.error ?: ""
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.fail-header"))
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.fail-error", "error" to error))
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.fail-broken", "entry" to (result.brokenAt ?: "")))
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.fail-last-valid", "entry" to (result.lastValidEntry ?: "")))
        }
    }
}
