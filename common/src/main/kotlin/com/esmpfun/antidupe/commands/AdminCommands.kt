package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.setup.SetupReminderService
import com.esmpfun.antidupe.util.Messages
import io.github.darkstarworks.pluginpulse.PluginPulse
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player

internal class AdminCommands(
    private val support: CommandSupport,
    private val onReloadProvider: () -> (() -> List<String>)?,
    private val onTestAlertProvider: () -> ((CommandSender) -> Unit)?,
    private val onUpdateProvider: () -> ((CommandSender, Array<String>) -> Unit)? = { null }
) {

    fun showHelp(sender: CommandSender) {
        val hasCoc = support.chainOfCustody() != null
        sender.sendMessage(Messages.msgFor(sender, "commands.help.header"))
        sender.sendMessage(Messages.msgFor(sender, "commands.help.title"))
        sender.sendMessage("")
        if (hasCoc && sender.hasPermission("antidupe.ledger.view")) {
            Messages.listFor(sender, "commands.help.admin-lines").forEach { sender.sendMessage(it) }
        }
        if (hasCoc && sender.hasPermission("antidupe.ledger.manage")) {
            Messages.listFor(sender, "commands.help.ledger-manage-lines").forEach { sender.sendMessage(it) }
        }
        if (hasCoc && sender.hasPermission("antidupe.ledger.remove")) {
            sender.sendMessage(Messages.msgFor(sender, "commands.help.ledger-remove-line"))
        }
        if (hasCoc && sender.hasPermission("antidupe.ledger.verify")) {
            sender.sendMessage(Messages.msgFor(sender, "commands.help.ledger-verify-line"))
        }
        if (sender.hasPermission("antidupe.admin")) {
            Messages.listFor(sender, "commands.help.admin-only-lines").forEach { sender.sendMessage(it) }
        }
        if (sender.hasPermission("antidupe.admin.update")) {
            sender.sendMessage(Messages.msgFor(sender, "commands.help.update-line"))
        }
        if (sender.hasPermission(SetupReminderService.PERMISSION)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.help.setup-line"))
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.help.user-line"))
        sender.sendMessage(Messages.msgFor(sender, "commands.help.header"))
    }

    fun update(sender: CommandSender, args: Array<out String>) {
        // Checked here as well as in PluginPulse: if the library ever stops enforcing
        // its own declared permission, /adp update download becomes a public command.
        if (!sender.hasPermission("antidupe.admin.update")) {
            sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-update"))
            return
        }
        val tail = args.copyOfRange(1, args.size).map { it }.toTypedArray()
        onUpdateProvider()?.invoke(sender, tail)
            ?: PluginPulse.handleUpdateCommand(support.plugin, sender, tail)
    }

    fun reload(sender: CommandSender) {
        val callback = onReloadProvider() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val changed = try {
            callback()
        } catch (e: Exception) {
            support.plugin.logger.warning("Reload failed: ${e.message}")
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.failed", "error" to (e.message ?: e.javaClass.simpleName)))
            return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.reload.done"))
        if (support.plugin.config.getBoolean("shadow_mode", true) && support.plugin.config.getBoolean("auto_delete_dupes", false)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.shadow-overrides-delete"))
        }
        if (changed.isNotEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.reload.restart-needed", "settings" to changed.joinToString(", ")))
        }
    }

    fun showMarks(sender: CommandSender, args: Array<out String> = emptyArray()) {
        val coc = support.chainOfCustody() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val marks = coc.ownershipManager
        if (args.size >= 2) {
            when (args[1].lowercase()) {
                "rotate" -> {
                    if (!marks.signing) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.marks.off"))
                        return
                    }
                    val confirmed = args.getOrNull(2).equals("confirm", ignoreCase = true)
                    if (!confirmed) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.marks.rotate-confirm", "key" to (marks.signingKeyId ?: "?")))
                        return
                    }
                    support.launchReplying(sender) {
                        val result = coc.rotateSigningKey()
                        support.scheduler.runMain(Runnable {
                            sender.sendMessage(Messages.msgFor(sender, "commands.marks.rotate-done",
                                "old" to result.previousKeyId, "new" to result.newKeyId))
                        })
                    }
                    return
                }
                "retire" -> {
                    if (!marks.signing) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.marks.off"))
                        return
                    }
                    val keyId = args.getOrNull(2) ?: run {
                        support.usage(sender, "/adp marks retire <keyId> confirm")
                        return
                    }
                    val confirmed = args.getOrNull(3).equals("confirm", ignoreCase = true)
                    if (!confirmed) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.marks.retire-confirm", "key" to keyId))
                        return
                    }
                    support.launchReplying(sender) {
                        val res = coc.retireSigningKey(keyId)
                        support.scheduler.runMain(Runnable {
                            when (res) {
                                is com.esmpfun.antidupe.ledger.MarkKeyring.RetireResult.Retired ->
                                    sender.sendMessage(Messages.msgFor(sender, "commands.marks.retire-done", "key" to res.retiredKeyId))
                                is com.esmpfun.antidupe.ledger.MarkKeyring.RetireResult.Rejected ->
                                    sender.sendMessage(Messages.msgFor(sender, "commands.marks.retire-rejected", "reason" to res.reason))
                            }
                        })
                    }
                    return
                }
                else -> {
                    support.usage(sender, "/adp marks [rotate confirm | retire <keyId> confirm]")
                    return
                }
            }
        }
        if (!marks.signing) {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.off"))
            return
        }
        val diag = marks.diagnostics()
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.header"))
        if (marks.previousSigningKeys == 0) {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.key-single", "key" to marks.signingKeyId))
        } else {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.key", "key" to marks.signingKeyId, "previous" to marks.previousSigningKeys))
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.previous-ids", "ids" to marks.previousSigningKeyIds.joinToString(", ")))
        }
        if (marks.retiredSigningKeyIds.isNotEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.retired-ids", "ids" to marks.retiredSigningKeyIds.sorted().joinToString(", ")))
        }
        sender.sendMessage(Messages.msgFor(sender, if (marks.trustsUnsigned) "commands.marks.unsigned-trusted" else "commands.marks.unsigned-ignored"))
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.resigned", "count" to diag.resigned))
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.forged", "count" to diag.forgedReported))
        sender.sendMessage(Messages.msgFor(sender, "commands.marks.diagnostics",
            "unsigned_ok" to diag.unsignedAccepted,
            "unsigned_no" to diag.unsignedRejected,
            "v1" to diag.v1Verified,
            "transmuted" to diag.transmutedVerified,
            "legacy_pdc" to diag.legacyPdcRead,
            "other_key" to diag.otherKeySeen,
            "retired" to diag.retiredKeySeen))
        if (diag.unknownKeyIds.isNotEmpty()) {
            val formatted = diag.unknownKeyIds.entries.sortedByDescending { it.value }
                .take(8).joinToString(", ") { "${it.key} (${it.value})" }
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.unknown-keys", "keys" to formatted))
        }
        com.esmpfun.antidupe.ledger.OwnershipManager.evaluateReadinessGuidance(diag).forEach { hint ->
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.guidance", "hint" to hint))
        }
    }

    fun showStats(sender: CommandSender) {
        val snap = com.esmpfun.antidupe.metrics.DetectionCounters.sessionSnapshot()
        val uptimeMin = ((System.currentTimeMillis() - snap.startedAtMs) / 60_000L).coerceAtLeast(0L)
        sender.sendMessage(Messages.msgFor(sender, "commands.stats.header", "minutes" to uptimeMin))
        sender.sendMessage(Messages.msgFor(sender, "commands.stats.totals",
            "detections" to snap.detections, "removed" to snap.itemsRemoved))
        if (snap.bySeverity.isNotEmpty()) {
            val sev = snap.bySeverity.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" }
            sender.sendMessage(Messages.msgFor(sender, "commands.stats.by-severity", "summary" to sev))
        }
        if (snap.byType.isNotEmpty()) {
            val types = snap.byType.entries.sortedByDescending { it.value }.joinToString(", ") { "${it.key}=${it.value}" }
            sender.sendMessage(Messages.msgFor(sender, "commands.stats.by-type", "summary" to types))
        }
        val prev = com.esmpfun.antidupe.metrics.DetectionCounters.formatSessionPreventionSummary()
        if (prev.isNotEmpty()) {
            sender.sendMessage(Messages.msgFor(sender, "commands.stats.prevention", "summary" to prev))
        }
    }

    fun showDiag(sender: CommandSender, args: Array<out String>) {
        val coc = support.chainOfCustody() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val topic = args.getOrNull(1)?.lowercase() ?: "hoppers"
        if (topic != "hoppers") {
            support.usage(sender, "/adp diag hoppers")
            return
        }
        val d = coc.hopperDiagnostics()
        sender.sendMessage(Messages.msgFor(sender, "commands.diag.hoppers-header",
            "mode" to d.mode.name, "window" to d.logWindowSeconds))
        sender.sendMessage(Messages.msgFor(sender, "commands.diag.hoppers-trail",
            "size" to d.trailSize, "max" to d.maxTrailEntries))
        sender.sendMessage(Messages.msgFor(sender, "commands.diag.hoppers-counts",
            "seen" to d.eventsSeen, "logged" to d.eventsLogged,
            "throttled" to d.eventsSuppressedThrottle,
            "endpoint" to d.eventsSuppressedEndpoint,
            "blocked" to d.eventsBlocked))
        if (d.topChunks.isNotEmpty()) {
            val chunks = d.topChunks.joinToString(", ") { "${it.first}=${it.second}" }
            sender.sendMessage(Messages.msgFor(sender, "commands.diag.hoppers-chunks", "chunks" to chunks))
        }
    }

    fun backup(sender: CommandSender, filenameArg: String?) {
        val coc = support.chainOfCustody() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        if (!support.allowExpensiveAction(sender, "backup")) return
        val backupsDir = java.io.File(support.plugin.dataFolder, "backups")
        val rawName = filenameArg?.trim().takeIf { !it.isNullOrEmpty() }
            ?: "ledger-backup-${java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.db"
        if (rawName.contains('/') || rawName.contains('\\') || rawName.contains("..")) {
            sender.sendMessage(Messages.msgFor(sender, "commands.backup.invalid-name"))
            return
        }
        val safeName = if (rawName.endsWith(".db", ignoreCase = true)) rawName else "$rawName.db"
        val target = java.io.File(backupsDir, safeName)
        val insideBackups = runCatching {
            target.canonicalFile.toPath().startsWith(backupsDir.canonicalFile.toPath())
        }.getOrDefault(false)
        if (!insideBackups) {
            sender.sendMessage(Messages.msgFor(sender, "commands.backup.invalid-name"))
            return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.backup.start", "file" to safeName))
        support.launchReplying(sender) {
            val result = coc.backupTo(target)
            support.scheduler.runMain(Runnable {
                if (result.success) {
                    val kb = (result.sizeBytes / 1024L).coerceAtLeast(1L)
                    sender.sendMessage(Messages.msgFor(sender, "commands.backup.done",
                        "file" to safeName, "kb" to kb, "ms" to result.durationMs))
                } else {
                    sender.sendMessage(Messages.msgFor(sender, "commands.backup.failed",
                        "error" to (result.error ?: "unknown")))
                }
            })
        }
    }

    fun fixStacks(sender: CommandSender, name: String?) {
        val coc = support.chainOfCustody() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val target = when {
            name != null -> Bukkit.getPlayerExact(name) ?: run {
                sender.sendMessage(Messages.msgFor(sender, "commands.fixstacks.must-be-online", "player" to name))
                return
            }
            else -> sender as? Player ?: run {
                support.usage(sender, "/adp fixstacks <player>")
                return
            }
        }
        val senderLocale = Messages.localeOf(sender)
        val targetName = target.name
        support.scheduler.runForEntity(
            target,
            Runnable {
                val fixed = coc.fixStacks(target)
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(
                        Messages.formatForLocale(senderLocale, "commands.fixstacks.done", "player" to targetName, "count" to fixed)
                    )
                })
            },
            Runnable {
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(
                        Messages.formatForLocale(senderLocale, "commands.fixstacks.must-be-online", "player" to targetName)
                    )
                })
            }
        )
    }

    fun test(sender: CommandSender, args: Array<out String>) {
        if (args.size < 2 || args[1].equals("alert", ignoreCase = true)) {
            val callback = onTestAlertProvider() ?: run {
                sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
                return
            }
            if (!support.allowExpensiveAction(sender, "test-alert")) return
            callback(sender)
        } else {
            support.usage(sender, "/adp test alert")
        }
    }

    fun inspectHeld(sender: CommandSender) {
        val coc = support.chainOfCustody() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val player = sender as? Player ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.inspect-item.players-only"))
            return
        }
        val senderLocale = Messages.localeOf(player)
        support.scheduler.runForEntity(player, Runnable {
            val stack = player.inventory.itemInMainHand
            if (stack.type.isAir || stack.amount <= 0) {
                player.sendMessage(Messages.formatForLocale(senderLocale, "commands.inspect-item.empty-hand"))
                return@Runnable
            }
            val tracked = stack.type in coc.trackedMaterials
            val info = coc.ownershipManager.inspectMark(stack)
            val nestedCounts = coc.ownershipManager.collectTrackedCountsDeep(stack, coc.trackedMaterials)
                .toMutableMap()
            if (tracked) {
                val outerLeft = (nestedCounts[stack.type] ?: 0) - stack.amount
                if (outerLeft > 0) nestedCounts[stack.type] = outerLeft else nestedCounts.remove(stack.type)
            }
            val ownerLabel = info.claimed?.let { id ->
                Bukkit.getPlayer(id)?.name
                    ?: runCatching { Bukkit.getOfflinePlayer(id).name }.getOrNull()
                    ?: id.toString()
            } ?: Messages.formatForLocale(senderLocale, "commands.inspect-item.none")
            val yesNo = Messages.formatForLocale(
                senderLocale,
                if (tracked) "commands.inspect-item.tracked-yes" else "commands.inspect-item.tracked-no"
            )
            player.sendMessage(Messages.formatForLocale(senderLocale, "commands.inspect-item.header"))
            player.sendMessage(
                Messages.formatForLocale(
                    senderLocale, "commands.inspect-item.item",
                    "material" to stack.type.name, "amount" to stack.amount, "tracked" to yesNo
                )
            )
            player.sendMessage(
                Messages.formatForLocale(
                    senderLocale, "commands.inspect-item.mark",
                    "state" to info.state.name, "owner" to ownerLabel
                )
            )
            val details = buildList {
                info.keyId?.let { add("key=$it") }
                if (info.outdated) add("outdated")
                if (info.isLegacyPdc) add("legacy-key")
            }
            if (details.isNotEmpty()) {
                player.sendMessage(
                    Messages.formatForLocale(
                        senderLocale, "commands.inspect-item.sig-details",
                        "details" to details.joinToString(", ")
                    )
                )
            }
            if (nestedCounts.isNotEmpty()) {
                val summary = nestedCounts.entries.joinToString(", ") { "${it.key.name}x${it.value}" }
                player.sendMessage(
                    Messages.formatForLocale(
                        senderLocale, "commands.inspect-item.nested",
                        "summary" to summary
                    )
                )
            }
        })
    }

    fun pauseEnforcement(sender: CommandSender, minutesArg: String?) {
        val service = support.enforcement() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        if (minutesArg == null) {
            service.pause(sender.name, null)
            sender.sendMessage(Messages.msgFor(sender, "commands.pause.indefinite"))
            return
        }
        val minutes = minutesArg.toIntOrNull()
        if (minutes == null || minutes !in 1..1440) {
            sender.sendMessage(Messages.msgFor(sender, "commands.pause.invalid-minutes"))
            return
        }
        service.pause(sender.name, minutes)
        sender.sendMessage(Messages.msgFor(sender, "commands.pause.timed", "minutes" to minutes))
    }

    fun resumeEnforcement(sender: CommandSender) {
        val service = support.enforcement() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        if (service.resume(sender.name)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.resume.done"))
        } else {
            sender.sendMessage(Messages.msgFor(sender, "commands.resume.not-paused"))
        }
    }
}
