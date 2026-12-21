package com.esmpfun.antidupe

import org.bukkit.configuration.file.YamlConfiguration
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Inspects Paper, Purpur, Folia, and Spigot configuration files against BetterAntiDupe's active
 * blocking switches so server owners get clear plain-English guidance on unprotected settings.
 */
internal object ServerConfigAuditor {

    enum class ServerPlatform(val displayName: String) {
        FOLIA("Folia"),
        PURPUR("Purpur"),
        PAPER("Paper"),
        SPIGOT("Spigot")
    }

    data class GuardFlags(
        val rail: Boolean,
        val carpet: Boolean,
        val gravity: Boolean,
        val tnt: Boolean,
        val stringDuper: Boolean
    )

    data class AuditResult(
        val platform: ServerPlatform,
        val pistonDuping: Boolean,
        val infoLines: List<String>,
        val warnLines: List<String>,
        val statusWarnings: List<String>
    )

    fun resolveServerRoot(dataFolder: File): File {
        val pluginsDir = dataFolder.absoluteFile.parentFile
        if (pluginsDir != null && pluginsDir.name.equals("plugins", ignoreCase = true)) {
            pluginsDir.parentFile?.let { root ->
                if (root.isDirectory) return root
            }
        }
        return File(".")
    }

    fun detectPlatform(
        isFolia: Boolean,
        isPurpur: Boolean,
        isPaper: Boolean,
        serverRoot: File
    ): ServerPlatform = when {
        isFolia -> ServerPlatform.FOLIA
        isPurpur || File(serverRoot, "purpur.yml").isFile -> ServerPlatform.PURPUR
        isPaper -> ServerPlatform.PAPER
        else -> ServerPlatform.SPIGOT
    }

    fun audit(
        serverRoot: File,
        platform: ServerPlatform,
        onlineMode: Boolean,
        guards: GuardFlags,
        configDirOverride: File? = null
    ): AuditResult {
        val infoLines = mutableListOf<String>()
        val warnLines = mutableListOf<String>()
        val statusWarnings = mutableListOf<String>()

        val spigotYml = loadYamlIfPresent(File(serverRoot, "spigot.yml"))
        val spigotBungee = spigotYml?.getBoolean("settings.bungeecord", false) == true

        if (platform == ServerPlatform.SPIGOT) {
            val disabled = listOfNotNull(
                "rail".takeIf { !guards.rail },
                "carpet".takeIf { !guards.carpet },
                "TNT".takeIf { !guards.tnt },
                "gravity".takeIf { !guards.gravity }
            )
            if (disabled.isEmpty()) {
                infoLines += "Spigot does not include Paper's built-in piston and portal dupe patches; BetterAntiDupe's guards are blocking rail, carpet, TNT, and gravity dupers directly."
            } else {
                warnLines += "Spigot does not include Paper's built-in dupe patches, and BetterAntiDupe has these guards turned off: ${disabled.joinToString(", ")}."
                statusWarnings += "Spigot with disabled guards: ${disabled.joinToString(", ")}"
            }
            if (!onlineMode && !spigotBungee) {
                infoLines += "Server is running in offline mode without BungeeCord forwarding enabled; player UUIDs follow usernames instead of Mojang accounts."
            }
            return AuditResult(platform, pistonDuping = true, infoLines, warnLines, statusWarnings)
        }

        val configDir = configDirOverride ?: File(serverRoot, "config")
        val paperGlobalFile = File(configDir, "paper-global.yml")
        if (!paperGlobalFile.isFile) {
            infoLines += "Could not find ${paperGlobalFile.path} (if you use a custom Paper config directory, check unsupported-settings manually)."
            return AuditResult(platform, pistonDuping = false, infoLines, warnLines, statusWarnings)
        }

        val paper = loadYamlIfPresent(paperGlobalFile)
        if (paper == null) {
            infoLines += "Could not read ${paperGlobalFile.path}; skipping ${platform.displayName} dupe setting checks."
            return AuditResult(platform, pistonDuping = false, infoLines, warnLines, statusWarnings)
        }

        fun on(key: String) = paper.getBoolean("unsupported-settings.$key", false)

        if (on("allow-piston-duplication")) {
            val blocked = listOfNotNull("TNT".takeIf { guards.tnt }, "rail".takeIf { guards.rail }, "carpet".takeIf { guards.carpet })
            if (blocked.isEmpty()) {
                warnLines += "allow-piston-duplication is on in config/paper-global.yml and BetterAntiDupe is not blocking TNT, rail, or carpet dupers." +
                    " Set unsupported-settings.allow-piston-duplication: false in config/paper-global.yml (and restart), or turn prevent-tnt-dupers," +
                    " prevent-rail-dupers, and prevent-carpet-dupers back on in config.yml."
                statusWarnings += "allow-piston-duplication enabled with no piston guards"
            } else {
                val msg = "allow-piston-duplication is on in config/paper-global.yml. BetterAntiDupe still blocks the ${blocked.joinToString(", ")} ones;" +
                    " turn its prevent- settings off for any you want to allow."
                if (blocked.size == 3) {
                    infoLines += msg
                } else {
                    warnLines += msg
                    val off = listOfNotNull("TNT".takeIf { !guards.tnt }, "rail".takeIf { !guards.rail }, "carpet".takeIf { !guards.carpet })
                    statusWarnings += "allow-piston-duplication enabled (${off.joinToString(", ")} unblocked)"
                }
            }
        }
        if (on("allow-unsafe-end-portal-teleportation")) {
            if (guards.gravity) {
                infoLines += "allow-unsafe-end-portal-teleportation is on in config/paper-global.yml, which lets sand and gravel be duplicated through end portals." +
                    " BetterAntiDupe still blocks that (prevent-gravity-dupers)."
            } else {
                warnLines += "allow-unsafe-end-portal-teleportation is on in config/paper-global.yml and prevent-gravity-dupers is off." +
                    " Set unsupported-settings.allow-unsafe-end-portal-teleportation: false in config/paper-global.yml (and restart), or enable prevent-gravity-dupers."
                statusWarnings += "allow-unsafe-end-portal-teleportation enabled with gravity guard off"
            }
        }
        if (on("skip-tripwire-hook-placement-validation")) {
            warnLines += "skip-tripwire-hook-placement-validation is on in config/paper-global.yml, so tripwire hook duping machines work." +
                " BetterAntiDupe leaves them working. Set unsupported-settings.skip-tripwire-hook-placement-validation: false in config/paper-global.yml and restart to stop them."
            statusWarnings += "skip-tripwire-hook-placement-validation enabled"
        }
        if (on("allow-grindstone-overstacking")) {
            warnLines += "allow-grindstone-overstacking is on in config/paper-global.yml, allowing overstacked items from grindstones." +
                " Set unsupported-settings.allow-grindstone-overstacking: false and restart unless you want that behavior."
            statusWarnings += "allow-grindstone-overstacking enabled"
        }

        if (!onlineMode) {
            val velocityEnabled = paper.getBoolean("proxies.velocity.enabled", false)
            val bungeeOnline = paper.getBoolean("proxies.bungee-cord.online-mode", false)
            if (!velocityEnabled && !bungeeOnline && !spigotBungee) {
                infoLines += "Server is running in offline mode without Velocity or BungeeCord forwarding enabled; player UUIDs follow usernames instead of Mojang accounts."
            }
        }

        val worldDefaultsFile = File(configDir, "paper-world-defaults.yml")
        val worldDefaults = loadYamlIfPresent(worldDefaultsFile)
        if (worldDefaults != null) {
            if (worldDefaults.contains("fixes.split-overstacked-loot") &&
                !worldDefaults.getBoolean("fixes.split-overstacked-loot", true)
            ) {
                infoLines += "fixes.split-overstacked-loot is off in config/paper-world-defaults.yml; overstacked container loot will not be split automatically."
            }
            if (worldDefaults.contains("fixes.fix-items-merging-through-walls") &&
                !worldDefaults.getBoolean("fixes.fix-items-merging-through-walls", true)
            ) {
                infoLines += "fixes.fix-items-merging-through-walls is off in config/paper-world-defaults.yml; dropped items can merge through solid blocks."
            }
        }

        return AuditResult(
            platform = platform,
            pistonDuping = on("allow-piston-duplication"),
            infoLines = infoLines,
            warnLines = warnLines,
            statusWarnings = statusWarnings
        )
    }

    fun logResult(result: AuditResult, logger: Logger) {
        if (result.infoLines.isNotEmpty()) {
            val heading = if (result.platform == ServerPlatform.SPIGOT) {
                "Server dupe-protection notes (${result.platform.displayName}):"
            } else {
                "${result.platform.displayName} configuration notes:"
            }
            logger.info(heading)
            result.infoLines.forEach { logger.info("  - $it") }
        }
        if (result.warnLines.isNotEmpty()) {
            val heading = if (result.platform == ServerPlatform.SPIGOT) {
                "Unprotected duplication settings (${result.platform.displayName}):"
            } else {
                "Unprotected duplication settings found in ${result.platform.displayName} config:"
            }
            logger.warning(heading)
            result.warnLines.forEach { logger.warning("  - $it") }
        }
    }

    private fun loadYamlIfPresent(file: File): YamlConfiguration? {
        if (!file.isFile) return null
        return try {
            YamlConfiguration.loadConfiguration(file)
        } catch (e: Exception) {
            Logger.getLogger("BetterAntiDupe").log(Level.FINE, "Could not read ${file.path}: ${e.message}", e)
            null
        }
    }
}
