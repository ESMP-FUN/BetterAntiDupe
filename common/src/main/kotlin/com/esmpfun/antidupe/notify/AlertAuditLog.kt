package com.esmpfun.antidupe.notify

import com.esmpfun.antidupe.ledger.DupeAlert
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.logging.Logger

/**
 * Opt-in rotating JSONL alert audit logger (`S09-24`) for SIEM / Loki / external ingestion.
 * Path is validated to stay inside the plugin data folder.
 */
class AlertAuditLog(
    private val dataFolder: File,
    relativePath: String,
    maxFileSizeMb: Int = 10,
    maxBackups: Int = 5,
    private val logger: Logger
) {
    private val maxBytes: Long = maxFileSizeMb.coerceIn(1, 500).toLong() * 1024L * 1024L
    private val backups: Int = maxBackups.coerceIn(1, 20)
    private val targetFile: File? = resolveInsideDataFolder(dataFolder, relativePath, logger)

    @Synchronized
    fun record(alert: DupeAlert) {
        val file = targetFile ?: return
        try {
            file.parentFile?.mkdirs()
            if (file.isFile && file.length() >= maxBytes) rotate(file)
            val line = formatJsonLine(alert) + "\n"
            Files.writeString(
                file.toPath(),
                line,
                Charsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND
            )
        } catch (e: Exception) {
            logger.warning("[Observability] Could not write to alert log ${file.name}: ${e.message}")
        }
    }

    internal fun rotate(file: File) {
        val oldest = File(file.parentFile, "${file.name}.$backups")
        if (oldest.exists()) oldest.delete()
        for (i in backups - 1 downTo 1) {
            val src = File(file.parentFile, "${file.name}.$i")
            if (src.exists()) {
                val dst = File(file.parentFile, "${file.name}.${i + 1}")
                runCatching { Files.move(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            }
        }
        val firstBackup = File(file.parentFile, "${file.name}.1")
        runCatching { Files.move(file.toPath(), firstBackup.toPath(), StandardCopyOption.REPLACE_EXISTING) }
    }

    internal companion object {
        fun resolveInsideDataFolder(dataFolder: File, relativePath: String, logger: Logger): File? {
            val cleaned = relativePath.trim()
            if (cleaned.isEmpty()) return null
            return try {
                val root = dataFolder.canonicalFile.toPath()
                val candidate = File(dataFolder, cleaned).canonicalFile.toPath()
                if (!candidate.startsWith(root)) {
                    logger.warning("[Observability] Refusing path '$cleaned' outside plugin folder.")
                    null
                } else {
                    candidate.toFile()
                }
            } catch (_: Exception) {
                null
            }
        }

        fun formatJsonLine(alert: DupeAlert): String = JSONObject()
            .put("time", Instant.ofEpochMilli(alert.timestamp).toString())
            .put("timestamp", alert.timestamp)
            .put("type", alert.type.name)
            .put("severity", alert.severity.name)
            .put("player", alert.playerName)
            .put("playerUuid", alert.player.toString())
            .put("material", alert.material.name)
            .put("excess", alert.excess)
            .put("details", alert.details)
            .put("afterUncleanShutdown", alert.afterUncleanShutdown)
            .toString()
    }
}
