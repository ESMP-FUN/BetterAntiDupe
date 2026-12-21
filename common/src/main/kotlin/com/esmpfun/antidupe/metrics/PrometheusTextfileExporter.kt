package com.esmpfun.antidupe.metrics

import com.esmpfun.antidupe.notify.AlertAuditLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.logging.Logger

/**
 * Opt-in Prometheus textfile exporter (`S09-24`). Periodically writes an atomic `.prom` file
 * inside the plugin data folder for node_exporter / Alloy / Grafana Agent scraping.
 */
class PrometheusTextfileExporter(
    private val dataFolder: File,
    relativePath: String,
    intervalSeconds: Int = 60,
    private val logger: Logger,
    private val trackingActive: () -> Boolean = { true },
    private val activeSuspects: () -> Int = { 0 },
    private val tagStripperState: () -> String = { "disabled" }
) : AutoCloseable {

    private val intervalMs: Long = intervalSeconds.coerceIn(10, 3600).toLong() * 1000L
    private val targetFile: File? = AlertAuditLog.resolveInsideDataFolder(dataFolder, relativePath, logger)
    private var job: Job? = null

    fun start(scope: CoroutineScope) {
        if (targetFile == null) return
        writeOnce()
        job = scope.launch {
            while (isActive) {
                delay(intervalMs)
                writeOnce()
            }
        }
    }

    @Synchronized
    fun writeOnce() {
        val file = targetFile ?: return
        try {
            file.parentFile?.mkdirs()
            val text = formatMetrics(
                snapshot = DetectionCounters.sessionSnapshot(),
                trackingActive = trackingActive(),
                activeSuspects = activeSuspects(),
                tagStripperState = tagStripperState()
            )
            val tmp = File(file.parentFile, "${file.name}.tmp")
            Files.writeString(tmp.toPath(), text, Charsets.UTF_8)
            try {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Exception) {
            logger.warning("[Observability] Could not write Prometheus metrics to ${file.name}: ${e.message}")
        }
    }

    override fun close() {
        job?.cancel()
        job = null
        writeOnce()
    }

    companion object {
        private fun escapeLabel(raw: String): String =
            raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n")

        internal fun formatMetrics(
            snapshot: DetectionCounters.SessionStatsSnapshot,
            trackingActive: Boolean,
            activeSuspects: Int,
            tagStripperState: String
        ): String = buildString {
            appendLine("# HELP betterantidupe_tracking_active Whether Chain of Custody item tracking is active (1 or 0).")
            appendLine("# TYPE betterantidupe_tracking_active gauge")
            appendLine("betterantidupe_tracking_active ${if (trackingActive) 1 else 0}")

            appendLine("# HELP betterantidupe_active_suspects Current number of tracked suspects.")
            appendLine("# TYPE betterantidupe_active_suspects gauge")
            appendLine("betterantidupe_active_suspects $activeSuspects")

            appendLine("# HELP betterantidupe_tag_stripper_active Whether client-side tag concealment is active.")
            appendLine("# TYPE betterantidupe_tag_stripper_active gauge")
            appendLine("betterantidupe_tag_stripper_active{state=\"${escapeLabel(tagStripperState)}\"} 1")

            appendLine("# HELP betterantidupe_detections_total Total dupe detections since plugin start.")
            appendLine("# TYPE betterantidupe_detections_total counter")
            appendLine("betterantidupe_detections_total ${snapshot.detections}")

            if (snapshot.byType.isNotEmpty()) {
                appendLine("# HELP betterantidupe_detections_by_type_total Detections grouped by alert type.")
                appendLine("# TYPE betterantidupe_detections_by_type_total counter")
                snapshot.byType.toSortedMap().forEach { (type, count) ->
                    appendLine("betterantidupe_detections_by_type_total{type=\"${escapeLabel(type)}\"} $count")
                }
            }
            if (snapshot.bySeverity.isNotEmpty()) {
                appendLine("# HELP betterantidupe_detections_by_severity_total Detections grouped by severity.")
                appendLine("# TYPE betterantidupe_detections_by_severity_total counter")
                snapshot.bySeverity.toSortedMap().forEach { (sev, count) ->
                    appendLine("betterantidupe_detections_by_severity_total{severity=\"${escapeLabel(sev)}\"} $count")
                }
            }

            appendLine("# HELP betterantidupe_items_removed_total Total surplus items removed since plugin start.")
            appendLine("# TYPE betterantidupe_items_removed_total counter")
            appendLine("betterantidupe_items_removed_total ${snapshot.itemsRemoved}")

            if (snapshot.preventionBlocks.isNotEmpty()) {
                appendLine("# HELP betterantidupe_prevention_blocks_total Blocked dupe-machine attempts since plugin start.")
                appendLine("# TYPE betterantidupe_prevention_blocks_total counter")
                snapshot.preventionBlocks.toSortedMap().forEach { (kind, count) ->
                    appendLine("betterantidupe_prevention_blocks_total{kind=\"${escapeLabel(kind)}\"} $count")
                }
            }
        }
    }
}
