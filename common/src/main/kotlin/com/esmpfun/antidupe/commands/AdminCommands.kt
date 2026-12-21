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
    private val onTestAlertProvider: () -> ((CommandSender) -> Unit)?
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
        PluginPulse.handleUpdateCommand(support.plugin, sender, args.copyOfRange(1, args.size))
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

    fun showMarks(sender: CommandSender) {
        val marks = support.chainOfCustody()?.ownershipManager ?: run {
            sender.sendMessage(Messages.msgFor(sender, "commands.not-initialized"))
            return
        }
        if (!marks.signing) {
            sender.sendMessage(Messages.msgFor(sender, "commands.marks.off"))
            return
        }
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
}
