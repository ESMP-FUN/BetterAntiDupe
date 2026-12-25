package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.IntegrityResult
import com.esmpfun.antidupe.ledger.LedgerEntry
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import org.bukkit.Bukkit
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.World
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.floor

internal class LedgerQueryCommands(private val support: CommandSupport) {

    companion object {
        private const val MAX_WORLD_COORD = 30_000_000.0
        private const val MAX_PAGE = 100_000
        private val SHOWN_NOTE_PREFIXES = listOf(
            "PLUGIN_DELIVERY", "PLUGIN_RETURN", "PLUGIN_SALE", "SYSTEM_GRANT:", "SYSTEM_REMOVAL:",
            "ENFORCED_REMOVAL:", "WASHED_SURPLUS_ALERT:", "AUTOMATED_", "quarantine"
        )
    }

    private val fullVerifyRunning = AtomicBoolean(false)

    private data class Coords(val world: String, val x: Int, val y: Int, val z: Int)

    fun subcommands(): List<LedgerSubcommand> = listOf(
        LedgerSubcommand(
            name = "status",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, _ -> ledgerStatus(sender, coc) }
        ),
        LedgerSubcommand(
            name = "balance",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger balance <player>")
                else ledgerBalance(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "history",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger history <player> [filter] [page]")
                else {
                    val arg2 = args.getOrNull(2)
                    val arg2AsPage = arg2?.toIntOrNull()?.takeIf { it >= 1 }
                    if (arg2AsPage != null && args.size == 3) {
                        ledgerHistory(sender, coc, args[1], filterRaw = null, page = arg2AsPage)
                    } else {
                        val page = args.getOrNull(3)?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: 1
                        ledgerHistory(sender, coc, args[1], filterRaw = arg2, page = page)
                    }
                }
            },
            tabComplete = { sender, _, args ->
                when (args.size) {
                    3 -> support.suspectAndOnlineNames(sender, args[2])
                    4 -> listOf("plugin", "grant", "container", "hopper", "creative", "reconcile", "dupe")
                        .filter { it.startsWith(args[3].lowercase()) }
                    else -> emptyList()
                }
            }
        ),
        LedgerSubcommand(
            name = "witness",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger witness <player>")
                else ledgerWitness(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "suspects",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                val page = args.getOrNull(1)?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: 1
                ledgerSuspects(sender, coc, page)
            }
        ),
        LedgerSubcommand(
            name = "stash",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger stash <player> [page]")
                else {
                    val page = args.getOrNull(2)?.toIntOrNull()?.coerceIn(1, MAX_PAGE) ?: 1
                    ledgerStash(sender, coc, args[1], page)
                }
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "export",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger export <player> [csv|json]")
                else ledgerExport(sender, coc, args[1], args.getOrNull(2))
            },
            tabComplete = { sender, _, args ->
                when (args.size) {
                    3 -> support.suspectAndOnlineNames(sender, args[2])
                    4 -> listOf("csv", "json").filter { it.startsWith(args[3].lowercase()) }
                    else -> emptyList()
                }
            }
        ),
        LedgerSubcommand(
            name = "trust",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger trust <player>")
                else ledgerTrust(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "verify",
            permission = "antidupe.ledger.verify",
            execute = { sender, coc, args -> ledgerVerify(sender, coc, args.getOrNull(1)) },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        // Internal target of the clickable stash coordinates; see Chat.clickRunCommand.
        LedgerSubcommand(
            name = "tp",
            permission = "antidupe.ledger.tp",
            execute = { sender, _, args ->
                if (args.size < 5) support.usage(sender, "/adp ledger tp <world> <x> <y> <z>")
                else {
                    val worldName = args.slice(1 until args.size - 3).joinToString(" ")
                    ledgerTp(sender, worldName, args[args.size - 3], args[args.size - 2], args[args.size - 1])
                }
            }
        ),
        LedgerSubcommand(
            name = "quarantine",
            permission = "antidupe.ledger.view",
            execute = { sender, _, args -> ledgerQuarantine(sender, args.getOrNull(1)) },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "inspect",
            permission = "antidupe.ledger.view",
            execute = { sender, _, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger inspect <caseId>")
                else ledgerInspect(sender, args[1])
            }
        ),
        LedgerSubcommand(
            name = "help",
            permission = null,
            execute = { sender, _, _ -> showLedgerHelp(sender) }
        )
    )

    fun showLedgerHelp(sender: CommandSender) {
        val lines = Messages.listFor(sender, "commands.ledger-help")
        if (lines.isEmpty()) return
        val canView = sender.hasPermission("antidupe.ledger.view")
        val canManage = sender.hasPermission("antidupe.ledger.manage")
        val canRemove = sender.hasPermission("antidupe.ledger.remove")
        val canVerify = sender.hasPermission("antidupe.ledger.verify")
        val filtered = buildList {
            add(lines.first())
            for (line in lines.drop(1)) {
                val keep = when {
                    line.contains("/adp ledger reconcile") ||
                        line.contains("/adp ledger confirm") ||
                        line.contains("/adp ledger clear") ||
                        line.contains("/adp ledger accept") ||
                        line.contains("/adp ledger audit") -> canManage
                    line.contains("/adp ledger remove") ||
                        line.contains("/adp ledger restore") -> canRemove
                    line.contains("/adp ledger verify") -> canVerify
                    else -> canView
                }
                if (keep) add(line)
            }
        }
        sender.sendMessage(filtered.joinToString("\n"))
    }

    private fun modeLabel(sender: CommandSender): String {
        val service = support.enforcement()
        if (service != null && service.isPaused()) {
            val remainingMs = service.pauseRemainingMs()
            return if (remainingMs == null || remainingMs == Long.MAX_VALUE) {
                Messages.msgFor(sender, "commands.status.mode-paused")
            } else {
                val mins = ((remainingMs + 59_999L) / 60_000L).coerceAtLeast(1L)
                Messages.msgFor(sender, "commands.status.mode-paused-timed", "minutes" to mins)
            }
        }
        val settings = service?.settings
        val shadow = settings?.shadowMode ?: support.plugin.config.getBoolean("shadow_mode", true)
        val autoDelete = settings?.autoDelete ?: support.plugin.config.getBoolean("auto_delete_dupes", false)
        val key = when {
            shadow -> "commands.status.mode-watch-only"
            autoDelete -> "commands.status.mode-auto-delete"
            else -> "commands.status.mode-alert-only"
        }
        return Messages.msgFor(sender, key)
    }

    fun showStatus(sender: CommandSender, coc: ChainOfCustody) = ledgerStatus(sender, coc)

    private fun ledgerStatus(sender: CommandSender, coc: ChainOfCustody) {
        support.launchReplying(sender) {
            val stats = coc.getSystemStats()
            val tip = coc.getChainTip()
            support.scheduler.runMain(Runnable {
                sender.sendMessage(buildString {
                    append(Messages.msgFor(sender, "commands.status.header")).append("\n")
                    append(Messages.msgFor(sender, "commands.status.summary",
                        "mode" to modeLabel(sender),
                        "storage" to coc.storageBackendName,
                        "tracked" to coc.trackedMaterials.size)).append("\n")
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
                    val preventionSummary = com.esmpfun.antidupe.metrics.DetectionCounters.formatSessionPreventionSummary()
                    if (preventionSummary.isNotEmpty()) {
                        append("\n").append(Messages.msgFor(sender, "commands.status.prevention-blocks",
                            "summary" to preventionSummary))
                    }
                    val serverWarnings = support.serverWarnings()
                    if (serverWarnings.isNotEmpty()) {
                        append("\n").append(Messages.msgFor(sender, "commands.status.server-warnings",
                            "warnings" to serverWarnings.joinToString(", ")))
                    }
                    support.tagStripStatus()?.let { ts ->
                        append("\n").append(Messages.msgFor(sender, "commands.status.tag-stripper",
                            "state" to ts.state,
                            "inspected" to ts.packetsInspected,
                            "stripped" to ts.itemsStripped,
                            "blocks" to ts.blockEntityTagsStripped,
                            "failures" to ts.failures))
                    }
                })
            })
        }
    }

    private fun ledgerBalance(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                val balances = coc.getAllBalances(uuid).filterKeys { it != Material.AIR }
                support.scheduler.runMain(Runnable {
                    if (balances.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.balance.none", "player" to resolvedName))
                        return@Runnable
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

    private fun sendPaginationFooter(
        sender: CommandSender,
        page: Int,
        hasNext: Boolean,
        player: String? = null,
        commandForPage: (Int) -> String
    ) {
        if (page <= 1 && !hasNext) return
        if (sender is Player) {
            val line = Chat.line()
            if (page > 1) {
                line.clickRunCommand(
                    Messages.msgFor(sender, "commands.pagination.prev"),
                    commandForPage(page - 1),
                    Messages.msgFor(sender, "commands.pagination.prev-hover", "page" to (page - 1)),
                    player
                ).text(" ")
            }
            line.text(Messages.msgFor(sender, "commands.pagination.page", "page" to page))
            if (hasNext) {
                line.text(" ").clickRunCommand(
                    Messages.msgFor(sender, "commands.pagination.next"),
                    commandForPage(page + 1),
                    Messages.msgFor(sender, "commands.pagination.next-hover", "page" to (page + 1)),
                    player
                )
            }
            sender.sendChat(line.build())
        } else {
            val hint = if (hasNext) commandForPage(page + 1) else commandForPage(page - 1)
            sender.sendMessage(Messages.msgFor(sender, "commands.pagination.page-console", "page" to page, "command" to hint))
        }
    }

    private fun ledgerHistory(
        sender: CommandSender,
        coc: ChainOfCustody,
        playerName: String,
        filterRaw: String? = null,
        page: Int = 1
    ) {
        val filter = filterRaw?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val pageSize = 15
        val offset = (page - 1) * pageSize
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                val (history, hasNext) = if (filter == null) {
                    val rows = coc.getPlayerHistory(uuid, limit = pageSize + 1, offset = offset)
                    rows.take(pageSize) to (rows.size > pageSize)
                } else {
                    val rawHistory = coc.getPlayerHistory(uuid, limit = 500, offset = 0)
                    val matched = rawHistory.filter { entry ->
                        val note = entry.metadata.notes.orEmpty().lowercase()
                        val action = entry.action.name.lowercase()
                        when (filter) {
                            "plugin" -> note.contains("plugin") || note.contains("system_grant:") || note.contains("system_removal:")
                            "grant" -> note.contains("system_grant") || action == "admin_give"
                            "container" -> action.startsWith("container_") || action.startsWith("frame_") || action.startsWith("entity_")
                            "hopper" -> note.startsWith("automated_") || note.contains("hopper") ||
                                entry.metadata.containerType.equals("HOPPER", ignoreCase = true)
                            "creative" -> action == "left_creative"
                            "reconcile" -> action == "reconcile"
                            "dupe" -> note.contains("enforced_removal") || note.contains("washed_surplus") ||
                                (action == "reconcile" && entry.material != Material.AIR)
                            else -> action.contains(filter) || note.contains(filter) || entry.material.name.lowercase().contains(filter)
                        }
                    }
                    matched.drop(offset).take(pageSize) to (matched.size > offset + pageSize)
                }
                support.scheduler.runMain(Runnable {
                    if (history.isEmpty()) {
                        val key = if (filter != null) "commands.history.filter-none" else "commands.history.none"
                        sender.sendMessage(Messages.msgFor(sender, key, "player" to resolvedName, "filter" to (filter ?: "")))
                        return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.history.header", "player" to resolvedName))
                    history.forEach { entry ->
                        val time = CommandSupport.formatTimestamp(entry.timestamp)
                        // Bookkeeping entries such as the first-join check are not about an item.
                        val aboutItem = entry.material != Material.AIR
                        val qty = if (!aboutItem) "" else if (entry.quantity >= 0)
                            Messages.msgFor(sender, "commands.history.qty-gain", "n" to entry.quantity)
                        else Messages.msgFor(sender, "commands.history.qty-loss", "n" to entry.quantity)
                        val witness = entry.metadata.witnessCount
                            ?.let { Messages.msgFor(sender, "commands.history.witness-suffix", "count" to it) } ?: ""
                        val attribution = entry.metadata.notes?.takeIf { note -> SHOWN_NOTE_PREFIXES.any { note.startsWith(it) } }
                            ?.let { Messages.msgFor(sender, "commands.history.attribution", "note" to it.take(64)) } ?: ""
                        sender.sendMessage(Messages.msgFor(sender, "commands.history.line",
                            "time" to time, "action" to support.actionLabel(sender, entry.action), "qty" to qty,
                            "material" to if (aboutItem) entry.material.name else "", "witness" to witness).trimEnd() + attribution)
                    }
                    sendPaginationFooter(sender, page, hasNext, resolvedName) { targetPage ->
                        if (filter != null) "/adp ledger history $resolvedName $filter $targetPage"
                        else "/adp ledger history $resolvedName $targetPage"
                    }
                })
            }
        }
    }

    private fun ledgerWitness(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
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

    private fun ledgerSuspects(sender: CommandSender, coc: ChainOfCustody, page: Int = 1) {
        val suspects = coc.getSuspects()
        val suspectsById = suspects.associateBy { it.playerId }
        val verdicts = coc.allSuspicionRecords().associateBy { it.playerId }
        val allIds = LinkedHashSet<java.util.UUID>().apply {
            addAll(suspectsById.keys)
            addAll(verdicts.keys)
        }
        if (allIds.isEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.suspects.none"))
            return
        }
        val pageSize = 10
        val offset = (page - 1) * pageSize
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.header", "count" to allIds.size))
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.legend"))
        val orderedIds = allIds.sortedWith(
            compareByDescending<java.util.UUID> { verdicts[it]?.confirmed == true }
                .thenByDescending { suspectsById[it]?.violationCount ?: 0 }
                .thenByDescending { verdicts[it]?.floor ?: 0.0 }
        )
        val slice = orderedIds.drop(offset).take(pageSize)
        val hasNext = orderedIds.size > offset + pageSize
        val canManage = sender.hasPermission("antidupe.ledger.manage")
        for (id in slice) {
            val s = suspectsById[id]
            val rec = verdicts[id]
            val playerName = s?.playerName
                ?: Bukkit.getPlayer(id)?.name
                ?: runCatching { Bukkit.getOfflinePlayer(id).name }.getOrNull()
                ?: id.toString().take(8)
            val violations = s?.violationCount ?: 0
            val top = s?.getTotalExcess()?.maxByOrNull { it.value }
            val topSuffix = top?.let {
                Messages.msgFor(sender, "commands.suspects.entry-top-material",
                    "material" to it.key.name, "excess" to it.value)
            } ?: ""
            val verdictSuffix = if (rec?.confirmed == true) {
                Messages.msgFor(sender, "commands.suspects.verdict-confirmed",
                    "by" to (rec.confirmedBy ?: "staff"),
                    "reason" to (rec.reason ?: "-"))
            } else if (rec != null && rec.floor > 0.0) {
                Messages.msgFor(sender, "commands.suspects.verdict-floor", "floor" to rec.floor.toInt())
            } else ""
            val baseText = Messages.msgFor(sender, "commands.suspects.entry",
                "player" to playerName, "violations" to violations) + topSuffix + verdictSuffix
            if (sender is Player) {
                val row = Chat.line().text(baseText).text(" ")
                    .clickRunCommand(
                        Messages.msgFor(sender, "alerts.buttons.history"),
                        "/adp ledger history $playerName",
                        Messages.msgFor(sender, "alerts.buttons.history-hover", "player" to playerName),
                        player = playerName
                    )
                    .text(" ")
                    .clickRunCommand(
                        Messages.msgFor(sender, "alerts.buttons.stash"),
                        "/adp ledger stash $playerName",
                        Messages.msgFor(sender, "alerts.buttons.stash-hover", "player" to playerName),
                        player = playerName
                    )
                if (canManage) {
                    row.text(" ").clickRunCommand(
                        Messages.msgFor(sender, "commands.buttons.reconcile"),
                        "/adp ledger reconcile $playerName",
                        Messages.msgFor(sender, "commands.buttons.reconcile-hover", "player" to playerName),
                        player = playerName
                    )
                    row.text(" ").clickRunCommand(
                        Messages.msgFor(sender, "commands.buttons.clear"),
                        "/adp ledger clear $playerName",
                        Messages.msgFor(sender, "commands.buttons.clear-hover", "player" to playerName),
                        player = playerName
                    )
                    row.text(" ").clickRunCommand(
                        Messages.msgFor(sender, "commands.buttons.confirm"),
                        "/adp ledger confirm $playerName",
                        Messages.msgFor(sender, "commands.buttons.confirm-hover", "player" to playerName),
                        player = playerName
                    )
                }
                sender.sendChat(row.build())
            } else {
                sender.sendMessage(baseText)
            }
        }
        sendPaginationFooter(sender, page, hasNext) { targetPage -> "/adp ledger suspects $targetPage" }
        sender.sendMessage(Messages.msgFor(sender, "commands.suspects.hint"))
    }

    private fun ledgerQuarantine(sender: CommandSender, playerFilter: String?) {
        val vault = support.enforcement()?.quarantineVault ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        fun render(cases: List<com.esmpfun.antidupe.enforce.QuarantineVault.CaseMeta>) {
            if (cases.isEmpty()) {
                sender.sendMessage(Messages.msgFor(sender, "commands.quarantine.none"))
                return
            }
            sender.sendMessage(Messages.msgFor(sender, "commands.quarantine.header", "count" to cases.size))
            for (c in cases) {
                val time = CommandSupport.formatTimestamp(c.createdAt)
                sender.sendMessage(Messages.msgFor(sender, "commands.quarantine.entry",
                    "id" to c.caseId, "player" to c.playerName,
                    "amount" to c.amount, "material" to c.material.name,
                    "time" to time, "reason" to c.reason))
            }
        }
        if (playerFilter.isNullOrBlank()) {
            render(vault.listRecent(limit = 20))
        } else {
            support.resolvePlayer(playerFilter, sender) { uuid, _ ->
                render(vault.listForPlayer(uuid, limit = 20))
            }
        }
    }

    private fun ledgerInspect(sender: CommandSender, caseId: String) {
        val vault = support.enforcement()?.quarantineVault ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val record = vault.findCase(caseId) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.inspect.not-found", "id" to caseId))
            return
        }
        val m = record.meta
        val state = if (m.isRestored) Messages.msgFor(sender, "commands.inspect.state-restored",
            "by" to (m.restoredBy ?: "staff")) else Messages.msgFor(sender, "commands.inspect.state-open")
        sender.sendMessage(Messages.msgFor(sender, "commands.inspect.header", "id" to m.caseId))
        sender.sendMessage(Messages.msgFor(sender, "commands.inspect.summary",
            "player" to m.playerName, "amount" to m.amount, "material" to m.material.name, "state" to state))
        sender.sendMessage(Messages.msgFor(sender, "commands.inspect.meta",
            "time" to CommandSupport.formatTimestamp(m.createdAt),
            "expires" to CommandSupport.formatTimestamp(m.expiresAt),
            "reason" to m.reason, "stacks" to record.items.size))
    }

    private fun ledgerStash(sender: CommandSender, coc: ChainOfCustody, playerName: String, page: Int = 1) {
        if (!support.allowExpensiveAction(sender, "stash")) return
        val pageSize = 20
        val offset = (page - 1) * pageSize
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                val (stashes, hasNext) = coc.getPlayerStashesPage(uuid, limit = pageSize, offset = offset)
                support.scheduler.runMain(Runnable {
                    if (stashes.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.stash.none", "player" to resolvedName))
                        return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.stash.header", "player" to resolvedName))

                    for (entry in stashes) {
                        val time = CommandSupport.formatTimestamp(entry.timestamp)
                        val container = entry.metadata.containerType ?: support.actionLabel(sender, entry.action)
                        val coords = parseContainerCoords(entry.metadata.containerLocation)
                            ?: parseEntryCoords(entry)
                        val absQty = abs(entry.quantity)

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
                    sendPaginationFooter(sender, page, hasNext, resolvedName) { targetPage -> "/adp ledger stash $resolvedName $targetPage" }
                })
            }
        }
    }

    internal fun sanitizeCsvCell(raw: String): String {
        val guarded = if (raw.isNotEmpty() && raw[0] in charArrayOf('=', '+', '-', '@', '\t', '\r')) {
            "'$raw"
        } else raw
        val escaped = guarded.replace("\"", "\"\"")
        return "\"$escaped\""
    }

    private fun ledgerExport(sender: CommandSender, coc: ChainOfCustody, playerName: String, formatArg: String?) {
        if (!support.allowExpensiveAction(sender, "export")) return
        val format = (formatArg?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }) ?: "csv"
        if (format != "csv" && format != "json") {
            sender.sendMessage(Messages.msgFor(sender, "commands.export.invalid-format", "format" to format))
            return
        }
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            sender.sendMessage(Messages.msgFor(sender, "commands.export.start", "player" to resolvedName, "format" to format))
            support.launchReplying(sender) {
                val entries = coc.getPlayerHistory(uuid, limit = 10_000, offset = 0)
                val balances = coc.getAllBalances(uuid).filterKeys { it != Material.AIR }
                val exportsDir = java.io.File(support.plugin.dataFolder, "exports").apply { mkdirs() }
                val safeName = resolvedName.replace(Regex("[^A-Za-z0-9_-]"), "_").ifEmpty { uuid.toString().take(8) }
                val stamp = java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                val fileName = "ledger-$safeName-$stamp.$format"
                val target = java.io.File(exportsDir, fileName)
                if (!target.canonicalFile.toPath().startsWith(exportsDir.canonicalFile.toPath())) {
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.msgFor(sender, "commands.export.failed", "error" to "invalid export path"))
                    })
                    return@launchReplying
                }
                val content = if (format == "csv") {
                    buildString {
                        appendLine("id,timestamp,action,material,quantity,world,x,y,z,container_type,container_location,witness_count,notes,prev_hash,hash")
                        for (e in entries) {
                            val m = e.metadata
                            appendLine(
                                listOf(
                                    e.id.toString(),
                                    e.timestamp.toString(),
                                    e.action.name,
                                    e.material.name,
                                    e.quantity.toString(),
                                    m.worldName.orEmpty(),
                                    m.x?.toString().orEmpty(),
                                    m.y?.toString().orEmpty(),
                                    m.z?.toString().orEmpty(),
                                    m.containerType.orEmpty(),
                                    m.containerLocation.orEmpty(),
                                    m.witnessCount?.toString().orEmpty(),
                                    m.notes.orEmpty(),
                                    e.prevHash.orEmpty(),
                                    e.hash
                                ).joinToString(",") { sanitizeCsvCell(it) }
                            )
                        }
                    }
                } else {
                    val root = org.json.JSONObject()
                    root.put("playerUuid", uuid.toString())
                    root.put("playerName", resolvedName)
                    root.put("exportedAt", System.currentTimeMillis())
                    val balObj = org.json.JSONObject()
                    balances.forEach { (mat, qty) -> balObj.put(mat.name, qty) }
                    root.put("balances", balObj)
                    val arr = org.json.JSONArray()
                    for (e in entries) {
                        val m = e.metadata
                        arr.put(
                            org.json.JSONObject()
                                .put("id", e.id.toString())
                                .put("timestamp", e.timestamp)
                                .put("action", e.action.name)
                                .put("material", e.material.name)
                                .put("quantity", e.quantity)
                                .put("world", m.worldName)
                                .put("x", m.x)
                                .put("y", m.y)
                                .put("z", m.z)
                                .put("containerType", m.containerType)
                                .put("containerLocation", m.containerLocation)
                                .put("witnessCount", m.witnessCount)
                                .put("notes", m.notes)
                                .put("prevHash", e.prevHash)
                                .put("hash", e.hash)
                        )
                    }
                    root.put("entries", arr)
                    root.toString(2)
                }
                try {
                    target.writeText(content, Charsets.UTF_8)
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(
                            Messages.msgFor(
                                sender, "commands.export.done",
                                "count" to entries.size, "file" to "exports/$fileName"
                            )
                        )
                    })
                } catch (e: Exception) {
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.msgFor(sender, "commands.export.failed", "error" to (e.message ?: "io error")))
                    })
                }
            }
        }
    }

    private fun ledgerTp(sender: CommandSender, worldName: String, xs: String, ys: String, zs: String) {
        val player = sender as? Player ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.players-only"))
            return
        }
        val world = Bukkit.getWorld(worldName) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.world-not-found", "world" to worldName))
            return
        }
        val x = xs.toDoubleOrNull()
        val y = ys.toDoubleOrNull()
        val z = zs.toDoubleOrNull()
        if (x == null || y == null || z == null) {
            support.usage(sender, "/adp ledger tp <world> <x> <y> <z>")
            return
        }
        val minY = world.minHeight - 64.0
        val maxY = world.maxHeight + 256.0
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() ||
            abs(x) > MAX_WORLD_COORD || abs(z) > MAX_WORLD_COORD || y !in minY..maxY
        ) {
            sender.sendMessage(Messages.msgFor(sender, "commands.tp.invalid-coords"))
            return
        }
        val locale = Messages.localeOf(player)
        fun reportResult(ok: Boolean) {
            val message = if (ok) {
                Messages.formatForLocale(locale, "commands.tp.success", "world" to worldName, "x" to xs, "y" to ys, "z" to zs)
            } else {
                Messages.formatForLocale(locale, "commands.tp.failed")
            }
            support.scheduler.runForEntity(player, Runnable {
                if (player.isOnline) player.sendMessage(message)
            })
        }
        support.scheduler.runForEntity(player, Runnable {
            val view = player.location
            support.scheduler.runAtLocation(Location(world, x, y, z), Runnable {
                val spot = findStandingSpot(world, floor(x).toInt(), floor(y).toInt(), floor(z).toInt())
                spot.yaw = view.yaw
                spot.pitch = view.pitch
                support.scheduler.runForEntity(player, Runnable { teleportTo(player, spot, ::reportResult) })
            })
        })
    }

    /** Next to or on top of the target, because the coordinates are usually those of a solid chest. */
    private fun findStandingSpot(world: World, x: Int, y: Int, z: Int): Location {
        fun open(bx: Int, by: Int, bz: Int) = world.getBlockAt(bx, by, bz).let { it.isPassable && !it.isLiquid }
        fun fits(bx: Int, by: Int, bz: Int) = by >= world.minHeight && open(bx, by, bz) && open(bx, by + 1, bz)
        fun at(bx: Int, by: Int, bz: Int) = Location(world, bx + 0.5, by.toDouble(), bz + 0.5)
        if (fits(x, y, z)) return at(x, y, z)
        if (fits(x, y + 1, z)) return at(x, y + 1, z)
        for ((dx, dz) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
            // Stay inside the chunk, which on Folia is the part this thread may read.
            if ((x + dx) shr 4 != x shr 4 || (z + dz) shr 4 != z shr 4) continue
            if (fits(x + dx, y, z + dz) && !open(x + dx, y - 1, z + dz)) return at(x + dx, y, z + dz)
        }
        for (by in (y + 2)..world.maxHeight) if (fits(x, by, z)) return at(x, by, z)
        return at(x, world.maxHeight, z)
    }

    private fun teleportTo(player: Player, loc: Location, reportResult: (Boolean) -> Unit) {
        try {
            val future: CompletableFuture<Boolean>? =
                player.teleportAsync(loc)  // Paper only, and safe from any thread
            if (future != null) {
                future.whenComplete { ok, err -> reportResult(err == null && ok == true) }
            } else {
                reportResult(false)
            }
        } catch (_: NoSuchMethodError) {
            reportResult(runCatching { player.teleport(loc) }.getOrDefault(false))
        } catch (e: Exception) {
            support.plugin.logger.warning("[Ledger] Teleport failed for ${player.name}: ${e.message}")
            reportResult(false)
        }
    }

    private fun parseContainerCoords(loc: String?): Coords? {
        if (loc.isNullOrBlank()) return null
        val parts = loc.split(",")
        if (parts.size != 4) return null
        return try {
            Coords(parts[0], parts[1].toInt(), parts[2].toInt(), parts[3].toInt())
        } catch (_: NumberFormatException) { null }
    }

    private fun parseEntryCoords(entry: LedgerEntry): Coords? {
        val w = entry.metadata.worldName ?: return null
        val x = entry.metadata.x ?: return null
        val y = entry.metadata.y ?: return null
        val z = entry.metadata.z ?: return null
        return Coords(w, floor(x).toInt(), floor(y).toInt(), floor(z).toInt())
    }

    private fun ledgerTrust(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            val trust = coc.getTrustScore(uuid)
            val scoreColor = when {
                trust.score >= 80 -> "§a"
                trust.score >= 50 -> "§e"
                trust.score >= 20 -> "§6"
                else -> "§c"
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
            if (!fullVerifyRunning.compareAndSet(false, true)) {
                sender.sendMessage(Messages.msgFor(sender, "commands.verify.busy"))
                return
            }
            if (!support.allowExpensiveAction(sender, "verify")) {
                fullVerifyRunning.set(false)
                return
            }
            sender.sendMessage(Messages.msgFor(sender, "commands.verify.start"))
            support.launchReplying(sender) {
                try {
                    val result = coc.verifyIntegrity(null)
                    support.scheduler.runMain(Runnable { sendVerifyResult(sender, result) })
                } finally {
                    fullVerifyRunning.set(false)
                }
            }
        } else {
            if (!support.allowExpensiveAction(sender, "verify")) return
            support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
                sender.sendMessage(Messages.msgFor(sender, "commands.verify.start-player", "player" to resolvedName))
                support.launchReplying(sender) {
                    val result = coc.verifyIntegrity(uuid)
                    support.scheduler.runMain(Runnable { sendVerifyResult(sender, result) })
                }
            }
        }
    }

    private fun sendVerifyResult(sender: CommandSender, result: IntegrityResult) {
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
