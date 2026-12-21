package com.esmpfun.antidupe.commands

import com.esmpfun.antidupe.enforce.EnforcementService
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.platform.PlatformScheduler
import com.esmpfun.antidupe.setup.SetupReminderService
import com.esmpfun.antidupe.util.Messages
import kotlinx.coroutines.CoroutineScope
import org.bukkit.command.Command
import org.bukkit.command.CommandExecutor
import org.bukkit.command.CommandSender
import org.bukkit.command.TabCompleter
import org.bukkit.plugin.java.JavaPlugin

class AdpCommand(
    plugin: JavaPlugin,
    scope: CoroutineScope,
    scheduler: PlatformScheduler,
    commandCooldownMs: Long = CommandSupport.DEFAULT_COOLDOWN_MS,
    clock: () -> Long = System::currentTimeMillis
) : CommandExecutor, TabCompleter {

    private var chainOfCustody: ChainOfCustody? = null
    private var enforcement: EnforcementService? = null
    var onReload: (() -> List<String>)? = null
    var onTestAlert: ((CommandSender) -> Unit)? = null
    var onUpdate: ((CommandSender, Array<String>) -> Unit)? = null
    var updateTabComplete: ((Array<String>) -> List<String>)? = null
    var serverWarningsProvider: (() -> List<String>)? = null
    var tagStripStatusProvider: (() -> com.esmpfun.antidupe.net.TagStripStatus?)? = null
    var setup: SetupCommand? = null

    private val support = CommandSupport(
        plugin = plugin,
        scope = scope,
        scheduler = scheduler,
        chainOfCustody = { chainOfCustody },
        enforcement = { enforcement },
        serverWarnings = { serverWarningsProvider?.invoke().orEmpty() },
        tagStripStatus = { tagStripStatusProvider?.invoke() },
        commandCooldownMs = commandCooldownMs,
        clock = clock
    )

    private val queryCommands = LedgerQueryCommands(support)
    private val actionCommands = LedgerActionCommands(support)
    private val adminCommands = AdminCommands(support, { onReload }, { onTestAlert }, { onUpdate })

    private val ledgerSubcommands: List<LedgerSubcommand> =
        queryCommands.subcommands() + actionCommands.subcommands()
    private val ledgerByName: Map<String, LedgerSubcommand> =
        ledgerSubcommands.associateBy { it.name }

    fun setChainOfCustody(coc: ChainOfCustody) { this.chainOfCustody = coc }
    fun setEnforcement(service: EnforcementService) { this.enforcement = service }

    override fun onCommand(sender: CommandSender, command: Command, label: String, args: Array<out String>): Boolean {
        if (!support.hasAnyAdpPermission(sender)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.no-permission-admin"))
            return true
        }
        if (args.isEmpty()) {
            adminCommands.showHelp(sender)
            return true
        }
        when (args[0].lowercase()) {
            "ledger", "coc", "chain" -> handleLedger(sender, args.drop(1).toTypedArray())
            "update" -> adminCommands.update(sender, args)
            // setup checks its own permission.
            "setup" -> setup?.execute(sender, args.drop(1))
                ?: sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            "reload" -> if (support.requireAdmin(sender)) adminCommands.reload(sender)
            "status" -> if (support.requireLedgerPerm(sender, "antidupe.ledger.view")) {
                val coc = chainOfCustody ?: run {
                    sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
                    return true
                }
                queryCommands.showStatus(sender, coc)
            }
            "stats" -> if (support.requireLedgerPerm(sender, "antidupe.ledger.view")) adminCommands.showStats(sender)
            "diag" -> if (support.requireLedgerPerm(sender, "antidupe.ledger.view")) adminCommands.showDiag(sender, args)
            "backup" -> if (support.requireAdmin(sender)) adminCommands.backup(sender, args.getOrNull(1))
            "inspect" -> if (support.requireLedgerPerm(sender, "antidupe.ledger.view")) adminCommands.inspectHeld(sender)
            "pause" -> if (support.requireAdmin(sender)) adminCommands.pauseEnforcement(sender, args.getOrNull(1))
            "resume" -> if (support.requireAdmin(sender)) adminCommands.resumeEnforcement(sender)
            "marks" -> if (support.requireAdmin(sender)) adminCommands.showMarks(sender, args)
            "fixstacks" -> if (support.requireAdmin(sender)) adminCommands.fixStacks(sender, args.getOrNull(1))
            "test" -> if (support.requireAdmin(sender)) adminCommands.test(sender, args)
            "help", "?" -> adminCommands.showHelp(sender)
            else -> sender.sendMessage(Messages.msgFor(sender, "commands.unknown-subcommand"))
        }
        return true
    }

    override fun onTabComplete(sender: CommandSender, command: Command, alias: String, args: Array<out String>): List<String> {
        if (!support.hasAnyAdpPermission(sender)) return emptyList()
        if (args.size == 1) {
            val subs = mutableListOf<String>()
            if (support.hasAnyLedgerPermission(sender) && chainOfCustody != null) subs.add("ledger")
            if (sender.hasPermission("antidupe.ledger.view")) subs.addAll(listOf("diag", "inspect", "stats", "status"))
            if (sender.hasPermission("antidupe.admin")) subs.addAll(listOf("backup", "fixstacks", "marks", "pause", "reload", "resume", "test"))
            if (sender.hasPermission("antidupe.admin.update")) subs.add("update")
            if (sender.hasPermission(SetupReminderService.PERMISSION)) subs.add("setup")
            subs.add("help")
            return subs.filter { it.startsWith(args[0].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "setup" &&
            sender.hasPermission(SetupReminderService.PERMISSION)
        ) {
            return SetupCommand.SUBCOMMANDS.filter { it.startsWith(args[1].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "test" && sender.hasPermission("antidupe.admin")) {
            return listOf("alert").filter { it.startsWith(args[1].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "diag" && sender.hasPermission("antidupe.ledger.view")) {
            return listOf("hoppers").filter { it.startsWith(args[1].lowercase()) }
        }
        if (args.size == 2 && args[0].lowercase() == "pause" && sender.hasPermission("antidupe.admin")) {
            return listOf("5", "15", "30", "60").filter { it.startsWith(args[1]) }
        }
        if (args[0].lowercase() == "marks" && sender.hasPermission("antidupe.admin")) {
            val coc = chainOfCustody
            return when (args.size) {
                2 -> listOf("rotate", "retire").filter { it.startsWith(args[1].lowercase()) }
                3 -> when (args[1].lowercase()) {
                    "rotate" -> listOf("confirm").filter { it.startsWith(args[2].lowercase()) }
                    "retire" -> coc?.ownershipManager?.previousSigningKeyIds.orEmpty()
                        .filter { it.startsWith(args[2].lowercase()) }
                    else -> emptyList()
                }
                4 -> if (args[1].lowercase() == "retire") {
                    listOf("confirm").filter { it.startsWith(args[3].lowercase()) }
                } else emptyList()
                else -> emptyList()
            }
        }
        if (args.size == 2 && args[0].lowercase() == "fixstacks" && sender.hasPermission("antidupe.admin")) {
            return support.onlineNames(sender, args[1])
        }
        if (args.size >= 2 && args[0].lowercase() == "update") {
            if (!sender.hasPermission("antidupe.admin.update")) return emptyList()
            val tail = args.copyOfRange(1, args.size).map { it }.toTypedArray()
            updateTabComplete?.let { return it(tail) }
            if (args.size == 2) return listOf("check", "download", "ignore", "unignore", "restore", "status", "plus")
                .filter { it.startsWith(args[1].lowercase()) }
            return emptyList()
        }
        if (args.size >= 2 && args[0].lowercase() in listOf("ledger", "coc", "chain")) {
            val coc = chainOfCustody ?: return emptyList()
            if (!support.hasAnyLedgerPermission(sender)) return emptyList()
            if (args.size == 2) {
                val lower = args[1].lowercase()
                return ledgerSubcommands
                    .filter { sub -> sub.permission == null || sender.hasPermission(sub.permission) }
                    .map { it.name }
                    .filter { it.startsWith(lower) }
            }
            val sub = ledgerByName[args[1].lowercase()] ?: return emptyList()
            if (sub.permission != null && !sender.hasPermission(sub.permission)) return emptyList()
            return sub.tabComplete(sender, coc, args)
        }
        return emptyList()
    }

    private fun handleLedger(sender: CommandSender, args: Array<out String>) {
        if (!support.hasAnyLedgerPermission(sender)) {
            sender.sendMessage(Messages.msgFor(sender, "commands.no-permission"))
            return
        }
        val coc = chainOfCustody ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        if (args.isEmpty()) {
            queryCommands.showLedgerHelp(sender)
            return
        }
        val sub = ledgerByName[args[0].lowercase()] ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.unknown-ledger-subcommand"))
            return
        }
        if (sub.permission != null && !support.requireLedgerPerm(sender, sub.permission)) return
        sub.execute(sender, coc, args)
    }
}
