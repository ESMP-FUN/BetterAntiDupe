package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.KeyedThrottle
import com.esmpfun.antidupe.humanizeEnumName
import com.esmpfun.antidupe.isSafeCommandName
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.util.Chat
import com.esmpfun.antidupe.util.Chat.sendChat
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.delay
import org.bukkit.Material
import org.bukkit.command.CommandSender
import org.bukkit.entity.Player
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

internal class LedgerActionCommands(private val support: CommandSupport) {

    companion object {
        private const val MAX_ACCEPT_AMOUNT = 100_000
        private const val AUDIT_STAGGER_MS = 50L
        private val AMOUNT_PRESETS = listOf("1", "8", "16", "64")
    }

    /** Players whose confirmed removal is still running, so a second click cannot remove twice. */
    private val removing: MutableSet<UUID> = ConcurrentHashMap.newKeySet()

    /** Quarantine case IDs currently being restored, so a second click cannot restore twice. */
    private val restoring: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private val auditRunning = AtomicBoolean(false)

    /** A second click on the same confirm button must not punish twice. */
    private val confirmCommandThrottle = KeyedThrottle(10_000L)

    fun subcommands(): List<LedgerSubcommand> = listOf(
        LedgerSubcommand(
            name = "confirm",
            permission = "antidupe.ledger.manage",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger confirm <player> [reason]")
                else {
                    val rest = args.drop(2)
                    val flag = rest.firstOrNull()?.lowercase()
                    when (flag) {
                        "--cancel" -> sender.sendMessage(Messages.msgFor(sender, "commands.verdict.cancelled", "player" to args[1]))
                        "--confirm" -> {
                            val reason = rest.drop(1).joinToString(" ").trim().take(120).takeIf { it.isNotEmpty() }
                            ledgerVerdict(sender, coc, args[1], confirm = true, reason = reason, confirmedFlag = true)
                        }
                        else -> {
                            val reason = rest.joinToString(" ").trim().take(120).takeIf { it.isNotEmpty() }
                            ledgerVerdict(sender, coc, args[1], confirm = true, reason = reason, confirmedFlag = false)
                        }
                    }
                }
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "clear",
            permission = "antidupe.ledger.manage",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger clear <player>")
                else ledgerVerdict(sender, coc, args[1], confirm = false)
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.suspectAndOnlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "accept",
            permission = "antidupe.ledger.manage",
            execute = { sender, coc, args ->
                if (args.size < 3) support.usage(sender, "/adp ledger accept <player> <item> [amount]")
                else ledgerAccept(sender, coc, args[1], args[2], args.getOrNull(3))
            },
            tabComplete = { sender, coc, args ->
                when (args.size) {
                    3 -> support.suspectAndOnlineNames(sender, args[2])
                    4 -> support.trackedItemNames(coc, args[3])
                    5 -> AMOUNT_PRESETS.filter { it.startsWith(args[4]) }
                    else -> emptyList()
                }
            }
        ),
        LedgerSubcommand(
            name = "reconcile",
            permission = "antidupe.ledger.manage",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger reconcile <player>")
                else ledgerReconcile(sender, coc, args[1])
            },
            tabComplete = { sender, _, args ->
                if (args.size == 3) support.onlineNames(sender, args[2]) else emptyList()
            }
        ),
        LedgerSubcommand(
            name = "remove",
            permission = "antidupe.ledger.remove",
            execute = { sender, coc, args ->
                when {
                    args.size < 2 -> support.usage(sender, "/adp ledger remove <player>")
                    args.size == 2 -> ledgerRemove(sender, coc, args[1], confirmed = false)
                    args.size == 3 && args[2].equals("confirm", ignoreCase = true) ->
                        ledgerRemove(sender, coc, args[1], confirmed = true)
                    else -> support.usage(sender, "/adp ledger remove <player> [confirm]")
                }
            },
            tabComplete = { sender, _, args ->
                when (args.size) {
                    3 -> support.onlineNames(sender, args[2])
                    4 -> listOf("confirm").filter { it.startsWith(args[3].lowercase()) }
                    else -> emptyList()
                }
            }
        ),
        LedgerSubcommand(
            name = "audit",
            permission = "antidupe.ledger.manage",
            execute = { sender, coc, _ -> ledgerAudit(sender, coc) }
        ),
        LedgerSubcommand(
            name = "restore",
            permission = "antidupe.ledger.remove",
            execute = { sender, coc, args ->
                if (args.size < 2) support.usage(sender, "/adp ledger restore <caseId>")
                else ledgerRestore(sender, coc, args[1])
            },
            tabComplete = { _, _, args ->
                if (args.size == 3) {
                    val prefix = args[2].lowercase()
                    support.enforcement()?.quarantineVault?.listRecent(limit = 20)
                        ?.filter { !it.isRestored }
                        ?.map { it.caseId }
                        ?.filter { it.lowercase().startsWith(prefix) }
                        .orEmpty()
                } else emptyList()
            }
        )
    )

    private fun configuredConfirmCommand(): String =
        (support.plugin.config.getString("on_confirm_command", null)?.takeIf { it.isNotBlank() }
            ?: support.plugin.config.getString("detection.on_confirm_command", ""))
            ?.trim()
            ?.removePrefix("/")
            .orEmpty()

    private fun ledgerVerdict(
        sender: CommandSender,
        coc: ChainOfCustody,
        playerName: String,
        confirm: Boolean,
        reason: String? = null,
        confirmedFlag: Boolean = false
    ) {
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            if (confirm) {
                val cmd = configuredConfirmCommand()
                if (cmd.isNotEmpty() && !confirmedFlag) {
                    val resolved = cmd.replace("{player}", resolvedName)
                    val reasonSuffix = if (!reason.isNullOrEmpty()) " $reason" else ""
                    if (sender is Player) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.verdict.confirm-prompt", "player" to resolvedName, "command" to resolved))
                        sender.sendChat(
                            Chat.line()
                                .clickRunCommand(
                                    Messages.msgFor(sender, "commands.verdict.confirm-button"),
                                    "/adp ledger confirm $resolvedName --confirm$reasonSuffix",
                                    Messages.msgFor(sender, "commands.verdict.confirm-hover"),
                                    player = resolvedName
                                )
                                .text(" ")
                                .clickRunCommand(
                                    Messages.msgFor(sender, "commands.verdict.cancel-button"),
                                    "/adp ledger confirm $resolvedName --cancel",
                                    Messages.msgFor(sender, "commands.verdict.cancel-hover"),
                                    player = resolvedName
                                )
                                .build()
                        )
                    } else {
                        sender.sendMessage(Messages.msgFor(sender, "commands.verdict.confirm-prompt-console", "player" to resolvedName, "command" to resolved))
                    }
                    return@resolvePlayer
                }
                coc.confirmSuspect(uuid, confirmedBy = sender.name, reason = reason)
                sender.sendMessage(Messages.msgFor(sender, "commands.verdict.confirmed", "player" to resolvedName))
                if (cmd.isNotEmpty() && "{player}" in cmd && !isSafeCommandName(resolvedName)) {
                    sender.sendMessage(Messages.msgFor(sender, "commands.verdict.unsafe-name", "player" to resolvedName))
                } else if (cmd.isNotEmpty() && confirmCommandThrottle.allow(uuid.toString())) {
                    val resolved = cmd.replace("{player}", resolvedName)
                    support.scheduler.runMain(Runnable {
                        support.plugin.server.dispatchCommand(support.plugin.server.consoleSender, resolved)
                    })
                    sender.sendMessage(Messages.msgFor(sender, "commands.verdict.ran-command", "command" to resolved))
                }
            } else {
                coc.clearVerdict(uuid)
                sender.sendMessage(Messages.msgFor(sender, "commands.verdict.cleared", "player" to resolvedName))
            }
        }
    }

    private fun ledgerAudit(sender: CommandSender, coc: ChainOfCustody) {
        if (!auditRunning.compareAndSet(false, true)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.audit.busy"))
            return
        }
        if (!support.allowExpensiveAction(sender, "audit")) {
            auditRunning.set(false)
            return
        }
        sender.sendMessage(Messages.msgFor(sender, "commands.audit.start"))
        support.launchReplying(sender) {
            try {
                val players = coc.onlinePlayersSnapshot()
                var checked = 0
                var skipped = 0
                val flagged = ArrayList<Pair<String, List<com.esmpfun.antidupe.ledger.Discrepancy>>>()
                for (p in players) {
                    if (!p.isOnline) {
                        skipped++
                        continue
                    }
                    val res = coc.reconciliationEngine.reconcile(p, ignoreCooldown = true, quiet = true)
                    if (res.skipped) {
                        skipped++
                    } else {
                        checked++
                        val surplus = res.discrepancies.filter { it.excess > 0 }
                        if (surplus.isNotEmpty()) flagged.add(p.name to surplus)
                    }
                    delay(AUDIT_STAGGER_MS)
                }
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(
                        Messages.msgFor(
                            sender, "commands.audit.summary",
                            "checked" to checked, "skipped" to skipped, "flagged" to flagged.size
                        )
                    )
                    if (flagged.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.audit.clean"))
                        return@Runnable
                    }
                    val canRemove = sender.hasPermission("antidupe.ledger.remove")
                    for ((name, surplus) in flagged) {
                        val items = surplus.joinToString(", ") { "${humanizeEnumName(it.material.name)} +${it.excess}" }
                        val base = Messages.msgFor(sender, "commands.audit.entry", "player" to name, "items" to items)
                        if (sender is Player) {
                            val row = Chat.line().text(base).text(" ")
                                .clickRunCommand(
                                    Messages.msgFor(sender, "alerts.buttons.history"),
                                    "/adp ledger history $name",
                                    Messages.msgFor(sender, "alerts.buttons.history-hover", "player" to name),
                                    player = name
                                )
                                .text(" ")
                                .clickRunCommand(
                                    Messages.msgFor(sender, "alerts.buttons.stash"),
                                    "/adp ledger stash $name",
                                    Messages.msgFor(sender, "alerts.buttons.stash-hover", "player" to name),
                                    player = name
                                )
                            if (canRemove) {
                                row.text(" ").clickRunCommand(
                                    Messages.msgFor(sender, "commands.remove.confirm-button"),
                                    "/adp ledger remove $name",
                                    Messages.msgFor(sender, "commands.buttons.remove-preview-hover", "player" to name),
                                    player = name
                                )
                            }
                            sender.sendChat(row.build())
                        } else {
                            sender.sendMessage(base)
                        }
                    }
                })
            } finally {
                auditRunning.set(false)
            }
        }
    }

    /** Records items the player got legitimately (a reward, a shop) and clears the alert they caused. */
    private fun ledgerAccept(sender: CommandSender, coc: ChainOfCustody, playerName: String, itemName: String, amountText: String?) {
        val material = Material.matchMaterial(itemName)
        if (material == null || !material.isItem) {
            sender.sendMessage(Messages.msgFor(sender, "commands.accept.unknown-item", "item" to itemName))
            return
        }
        if (material !in coc.trackedMaterials) {
            sender.sendMessage(Messages.msgFor(sender, "commands.accept.not-tracked", "item" to material.key.key))
            return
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
        support.resolvePlayer(playerName, sender) { uuid, resolvedName ->
            support.launchReplying(sender) {
                coc.recordAcceptedItems(uuid, material, amount, "accepted by ${sender.name}")
                coc.clearVerdict(uuid)
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.accept.done",
                        "player" to resolvedName, "amount" to amount, "item" to material.key.key))
                })
            }
        }
    }

    private fun ledgerReconcile(sender: CommandSender, coc: ChainOfCustody, playerName: String) {
        val target = support.requireOnlineExact(sender, playerName, "commands.reconcile.must-be-online") ?: return
        if (!support.allowExpensiveAction(sender, "reconcile")) return
        sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.running", "player" to target.name))
        coc.reconcileAsync(target, ignoreCooldown = true) { result ->
            support.scheduler.runMain(Runnable {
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
                if (sender is Player && result.discrepancies.any { it.excess > 0 }) {
                    val row = Chat.line()
                    if (sender.hasPermission("antidupe.ledger.remove")) {
                        row.clickRunCommand(
                            Messages.msgFor(sender, "commands.remove.confirm-button"),
                            "/adp ledger remove ${target.name}",
                            Messages.msgFor(sender, "commands.buttons.remove-preview-hover", "player" to target.name),
                            player = target.name
                        ).text(" ")
                    }
                    if (sender.hasPermission("antidupe.ledger.manage")) {
                        row.clickRunCommand(
                            Messages.msgFor(sender, "commands.buttons.confirm"),
                            "/adp ledger confirm ${target.name}",
                            Messages.msgFor(sender, "commands.buttons.confirm-hover", "player" to target.name),
                            player = target.name
                        ).text(" ").clickRunCommand(
                            Messages.msgFor(sender, "commands.buttons.clear"),
                            "/adp ledger clear ${target.name}",
                            Messages.msgFor(sender, "commands.buttons.clear-hover", "player" to target.name),
                            player = target.name
                        ).text(" ")
                    }
                    if (sender.hasPermission("antidupe.ledger.view")) {
                        row.clickRunCommand(
                            Messages.msgFor(sender, "alerts.buttons.history"),
                            "/adp ledger history ${target.name}",
                            Messages.msgFor(sender, "alerts.buttons.history-hover", "player" to target.name),
                            player = target.name
                        ).text(" ").clickRunCommand(
                            Messages.msgFor(sender, "alerts.buttons.stash"),
                            "/adp ledger stash ${target.name}",
                            Messages.msgFor(sender, "alerts.buttons.stash-hover", "player" to target.name),
                            player = target.name
                        )
                    }
                    sender.sendChat(row.build())
                }
            })
        }
    }

    /**
     * Without `confirm` this only lists the surplus, with a click to confirm. The confirmed run
     * counts again, so it removes what is extra at that moment, not what the preview showed.
     */
    private fun ledgerRemove(sender: CommandSender, coc: ChainOfCustody, playerName: String, confirmed: Boolean) {
        val service = support.enforcement() ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val target = support.requireOnlineExact(sender, playerName, "commands.remove.must-be-online") ?: return
        val targetId = target.uniqueId
        if (confirmed && !removing.add(targetId)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.remove.busy", "player" to target.name))
            return
        }
        fun done() { if (confirmed) removing.remove(targetId) }
        // Only counts: a preview must not alert, and with automatic removal on, a confirmed run
        // would otherwise remove the surplus twice.
        coc.reconcileAsync(target, ignoreCooldown = true, quiet = true) { result ->
            if (result.skipped) {
                done()
                support.scheduler.runMain(Runnable {
                    val reason = result.reasonKey?.let { Messages.msgFor(sender, it) } ?: result.reason ?: ""
                    sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.skipped", "reason" to reason))
                })
                return@reconcileAsync
            }
            val surplus = result.discrepancies.filter { it.excess > 0 }
            if (surplus.isEmpty()) {
                done()
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.remove.nothing", "player" to target.name))
                })
                return@reconcileAsync
            }
            if (!confirmed) {
                support.scheduler.runMain(Runnable {
                    sender.sendMessage(Messages.msgFor(sender, "commands.remove.preview-header", "player" to target.name))
                    surplus.forEach { d ->
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.preview-line",
                            "excess" to d.excess, "material" to d.material.name,
                            "actual" to d.actual, "expected" to d.expected))
                    }
                    if (sender is Player) {
                        sender.sendChat(Chat.line()
                            .text(Messages.msgFor(sender, "commands.remove.preview-confirm").trimEnd() + " ")
                            .clickRunCommand(Messages.msgFor(sender, "commands.remove.confirm-button"),
                                "/adp ledger remove ${target.name} confirm",
                                hover = Messages.msgFor(sender, "commands.remove.confirm-hover"), player = target.name)
                            .build())
                    } else {
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.preview-confirm-console",
                            "player" to target.name))
                    }
                })
                return@reconcileAsync
            }
            support.launchReplying(sender) {
                val outcome = try {
                    service.removeSurplusChecked(coc, target, surplus.associate { it.material to it.excess }, sender.name)
                } finally {
                    done()
                }
                support.scheduler.runMain(Runnable {
                    if (outcome == null) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.must-be-online"))
                        return@Runnable
                    }
                    if (outcome.isEmpty()) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.reconcile.skipped",
                            "reason" to Messages.msgFor(sender, "commands.reconcile.skip-moving-items")))
                        return@Runnable
                    }
                    if (outcome.values.all { it.removed <= 0 && it.unreachable <= 0 }) {
                        sender.sendMessage(Messages.msgFor(sender, "commands.remove.nothing", "player" to target.name))
                        return@Runnable
                    }
                    for ((material, res) in outcome) {
                        val removed = res.removed
                        if (removed > 0) {
                            val base = Messages.msgFor(sender, "commands.remove.removed",
                                "removed" to removed, "material" to material.name)
                            val caseId = res.caseId
                            if (caseId != null && sender is Player) {
                                sender.sendChat(
                                    Chat.line()
                                        .text(base + " " + Messages.msgFor(sender, "commands.remove.case-saved", "id" to caseId) + " ")
                                        .clickRunCommand(
                                            Messages.msgFor(sender, "commands.buttons.restore"),
                                            "/adp ledger restore $caseId",
                                            Messages.msgFor(sender, "commands.buttons.restore-hover", "id" to caseId)
                                        )
                                        .build()
                                )
                            } else if (caseId != null) {
                                sender.sendMessage(base + " " + Messages.msgFor(sender, "commands.remove.case-saved", "id" to caseId))
                            } else {
                                sender.sendMessage(base)
                            }
                        }
                        if (res.unreachable > 0) sender.sendMessage(Messages.msgFor(sender, "commands.remove.unreachable",
                            "amount" to res.unreachable, "material" to material.name))
                    }
                })
            }
        }
    }

    private fun ledgerRestore(sender: CommandSender, coc: ChainOfCustody, rawCaseId: String) {
        val vault = support.enforcement()?.quarantineVault ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        val record = vault.findCase(rawCaseId) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.restore.not-found", "id" to rawCaseId))
            return
        }
        val meta = record.meta
        if (meta.isRestored) {
            sender.sendMessage(Messages.msgFor(sender, "commands.restore.already-restored",
                "id" to meta.caseId, "by" to (meta.restoredBy ?: "staff")))
            return
        }
        val target = org.bukkit.Bukkit.getPlayer(meta.playerUuid) ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.restore.must-be-online", "player" to meta.playerName))
            return
        }
        if (!restoring.add(meta.caseId)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.restore.busy", "id" to meta.caseId))
            return
        }
        val senderLocale = Messages.localeOf(sender)
        val restoredBy = sender.name
        support.scheduler.runForEntity(target, Runnable {
            var settling = false
            try {
                if (!target.isOnline) {
                    restoring.remove(meta.caseId)
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.formatForLocale(senderLocale, "commands.restore.must-be-online", "player" to meta.playerName))
                    })
                    return@Runnable
                }
                val fresh = vault.findCase(meta.caseId)
                if (fresh != null && fresh.meta.isRestored) {
                    restoring.remove(meta.caseId)
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.formatForLocale(senderLocale, "commands.restore.already-restored",
                            "id" to meta.caseId, "by" to (fresh.meta.restoredBy ?: "staff")))
                    })
                    return@Runnable
                }
                if (record.items.isEmpty()) {
                    support.plugin.logger.warning("[Enforce] No items could be read from ${meta.file.path}, so case #${meta.caseId} was not restored.")
                }
                // Marked before anything is given: if saving that fails, the case could be restored again.
                if (record.items.isEmpty() || !vault.markRestored(meta.caseId, restoredBy)) {
                    restoring.remove(meta.caseId)
                    support.scheduler.runMain(Runnable {
                        sender.sendMessage(Messages.formatForLocale(senderLocale, "commands.restore.failed", "id" to meta.caseId))
                    })
                    return@Runnable
                }
                val copies = record.items.map { stack ->
                    stack.clone().also { coc.ownershipManager.setOwnerDeep(it, target.uniqueId) }
                }
                val grantedCounts = LinkedHashMap<Material, Int>()
                for (copy in copies) {
                    for ((mat, qty) in coc.ownershipManager.collectTrackedCountsDeep(copy, coc.trackedMaterials)) {
                        grantedCounts[mat] = (grantedCounts[mat] ?: 0) + qty
                    }
                }
                if (grantedCounts.isEmpty() && meta.amount > 0 && !meta.material.isAir) {
                    grantedCounts[meta.material] = meta.amount
                }
                // Held until every credit is written, or a balance check in between sees extra items.
                coc.reconciliationEngine.settleTracker.begin(target.uniqueId)
                settling = true
                val overflow = target.inventory.addItem(*copies.toTypedArray()).values
                for (drop in overflow) {
                    // Credited when somebody picks it up, like any other dropped item.
                    for ((mat, qty) in coc.ownershipManager.collectTrackedCountsDeep(drop, coc.trackedMaterials)) {
                        grantedCounts[mat] = (grantedCounts[mat] ?: 0) - qty
                    }
                    coc.recordOverflowDrop(target, drop, "QUARANTINE_RESTORE")
                    target.world.dropItemNaturally(target.location, drop)
                }
                support.launchReplying(sender) {
                    try {
                        for ((mat, qty) in grantedCounts) {
                            if (qty > 0 && !mat.isAir) {
                                coc.recordSystemGrant(
                                    meta.playerUuid, mat, qty, "quarantine-restore #${meta.caseId}", claimUnmarked = false
                                )
                            }
                        }
                        support.scheduler.runMain(Runnable {
                            sender.sendMessage(Messages.formatForLocale(senderLocale, "commands.restore.done",
                                "id" to meta.caseId, "player" to target.name, "amount" to meta.amount, "material" to meta.material.name))
                        })
                    } finally {
                        coc.reconciliationEngine.settleTracker.end(meta.playerUuid)
                        restoring.remove(meta.caseId)
                    }
                }
            } catch (e: Exception) {
                if (settling) coc.reconciliationEngine.settleTracker.end(meta.playerUuid)
                restoring.remove(meta.caseId)
                throw e
            }
        }, Runnable {
            restoring.remove(meta.caseId)
            support.scheduler.runMain(Runnable {
                sender.sendMessage(Messages.formatForLocale(senderLocale, "commands.restore.must-be-online", "player" to meta.playerName))
            })
        })
    }
}
