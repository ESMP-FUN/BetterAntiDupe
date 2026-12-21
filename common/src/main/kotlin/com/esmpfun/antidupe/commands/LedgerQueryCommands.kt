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
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

internal class LedgerQueryCommands(private val support: CommandSupport) {

    companion object {
        private const val MAX_WORLD_COORD = 30_000_000.0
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
                if (args.size < 2) support.usage(sender, "/adp ledger history <player>")
                else ledgerHistory(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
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
            execute = { sender, coc, _ -> ledgerSuspects(sender, coc) }
        ),
        LedgerSubcommand(
            name = "stash",
            permission = "antidupe.ledger.view",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger stash <player>")
                else ledgerStash(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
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
                        line.contains("/adp ledger accept") -> canManage
                    line.contains("/adp ledger remove") -> canRemove
                    line.contains("/adp ledger verify") -> canVerify
                    else -> canView
                }
                if (keep) add(line)
            }
        }
        sender.sendMessage(filtered.joinToString("\n"))
    }

    private fun modeLabel(sender: CommandSender): String {
        val settings = support.enforcement()?.settings
        val shadow = settings?.shadowMode ?: support.plugin.config.getBoolean("shadow_mode", true)
        val autoDelete = settings?.autoDelete ?: support.plugin.config.getBoolean("auto_delete_dupes", false)
        val key = when {
            shadow -> "commands.status.mode-watch-only"
            autoDelete -> "commands.status.mode-auto-delete"
            else -> "commands.status.mode-alert-only"
        }
        return Messages.msgFor(sender, key)
    }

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

    private fun ledgerHistory(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                val history = coc.getPlayerHistory(uuid, limit = 15)
                support.scheduler.runMain(Runnable {
                    if (history.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.history.none", "player" to resolvedName))
                        return@Runnable
                    }
                    sender.sendMessage(Messages.msgFor(sender, "commands.history.header", "player" to resolvedName))
                    history.forEach { entry ->
                        val time = CommandSupport.formatTimestamp(entry.timestamp)
                        val qty = if (entry.quantity >= 0)
                            Messages.msgFor(sender, "commands.history.qty-gain", "n" to entry.quantity)
                        else Messages.msgFor(sender, "commands.history.qty-loss", "n" to entry.quantity)
                        val witness = entry.metadata.witnessCount
                            ?.let { Messages.msgFor(sender, "commands.history.witness-suffix", "count" to it) } ?: ""
                        sender.sendMessage(Messages.msgFor(sender, "commands.history.line",
                            "time" to time, "action" to support.actionLabel(sender, entry.action), "qty" to qty,
                            "material" to entry.material.name, "witness" to witness))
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

    private fun ledgerSuspects(sender: CommandSender, coc: ChainOfCustody) {
        val suspects = coc.getSuspects()
        if (suspects.isEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.suspects.none"))
            return
        }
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
        if (!support.allowExpensiveAction(sender, "stash")) return
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                val stashes = coc.getPlayerStashes(uuid, limit = 20)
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
                })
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
            val loc = Location(world, x + 0.5, y, z + 0.5, player.location.yaw, player.location.pitch)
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
        })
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
        return Coords(w, x.toInt(), y.toInt(), z.toInt())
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
