package com.esmpfun.antidupe.metrics

import com.esmpfun.antidupe.util.ErrorReporter
import dev.faststats.Attributes
import dev.faststats.ErrorTracker
import dev.faststats.FastStatsContext
import dev.faststats.bukkit.FastStatsBukkit
import dev.faststats.data.Metric
import org.bukkit.plugin.java.JavaPlugin
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Level
import java.util.logging.Logger

/** Nothing sent identifies a server or a player: no IPs, names, UUIDs or item data. */
class MetricsService private constructor(
    private val context: FastStatsContext,
    private val errorTracker: ErrorTracker?,
    private val logger: Logger
) {
    private val closed = AtomicBoolean(false)

    /** [where] must never contain a player name, a world name or any other per-server detail. */
    fun report(where: String, t: Throwable) {
        if (closed.get()) return
        val tracker = errorTracker ?: return
        try {
            val sanitized = ErrorReporter.sanitize(t)
            val originalType = (sanitized as? ErrorReporter.ReportedFailure)?.originalType ?: t.javaClass.name
            tracker.trackError(sanitized)
                .handled(true)
                .attributes(
                    Attributes.empty()
                        .put("where", where)
                        .put("exception_type", originalType)
                )
        } catch (e: Exception) {
            logger.log(Level.FINE, "FastStats error report failed", e)
        } catch (e: LinkageError) {
            logger.log(Level.FINE, "FastStats error report failed", e)
        }
    }

    fun shutdown() {
        if (!closed.compareAndSet(false, true)) return
        try {
            context.shutdown()
        } catch (e: Exception) {
            logger.log(Level.FINE, "FastStats shutdown failed", e)
        } catch (e: LinkageError) {
            logger.log(Level.FINE, "FastStats shutdown failed", e)
        }
    }

    companion object {
        private const val TOKEN = "a18c8ce61660086181da8310cdbc7955"

        /** [trackedMaterialCount] is a supplier because this starts before Chain of Custody loads. */
        fun start(
            plugin: JavaPlugin,
            trackedMaterialCount: () -> Int,
            language: () -> String = { plugin.config.getString("language", "en") ?: "en" },
            shadowMode: () -> Boolean = { plugin.config.getBoolean("shadow_mode", true) },
            autoDelete: () -> Boolean = { plugin.config.getBoolean("auto_delete_dupes", false) },
            tagStripperStatus: () -> String = { "disabled" },
            activePreventionGuards: (() -> Array<String>)? = null
        ): MetricsService? {
            val config = plugin.config
            if (!config.getBoolean("metrics.enabled", true)) {
                plugin.logger.info("[Metrics] Anonymous usage metrics disabled in config.yml (metrics.enabled: false).")
                return null
            }
            // A /reload keeps this object and its counts; start each run from zero.
            DetectionCounters.reset()

            return try {
                // Metric suppliers run on a background thread, so read boot-time config values up front.
                val backend = (config.getString("storage.backend", "SQLITE") ?: "SQLITE").uppercase()
                val hideTag = config.getBoolean("hide_tag_from_clients", true)
                val bootPrevention = listOf(
                    "rail" to "prevent-rail-dupers",
                    "carpet" to "prevent-carpet-dupers",
                    "gravity" to "prevent-gravity-dupers",
                    "tnt" to "prevent-tnt-dupers",
                    "string" to "prevent-string-dupers",
                    "container-desync" to "prevent-container-desync-dupers",
                    "hidden-menu" to "prevent-hidden-menu-dupers",
                    "reverted-placement" to "prevent-reverted-placement-dupers",
                    "disconnect" to "prevent-disconnect-dupers",
                    "shutdown" to "prevent-shutdown-dupers"
                ).filter { (_, key) -> config.getBoolean(key, true) }
                    .map { (label, _) -> label }
                    .toTypedArray()
                val preventionSupplier = activePreventionGuards ?: { bootPrevention }

                val factory = FastStatsBukkit.builder(plugin).token(TOKEN)
                    .metrics { metrics ->
                        metrics
                            .addMetric(Metric.string("storage_backend") { backend })
                            .addMetric(Metric.string("language") { language() })
                            .addMetric(Metric.bool("shadow_mode") { shadowMode() })
                            .addMetric(Metric.bool("auto_delete_dupes") { autoDelete() })
                            .addMetric(Metric.bool("hide_tag_from_clients") { hideTag })
                            .addMetric(Metric.string("tag_stripper_status") { tagStripperStatus() })
                            .addMetric(Metric.stringArray("duper_prevention") { preventionSupplier() })
                            .addMetric(Metric.number("tracked_materials") { trackedMaterialCount() })
                            // Aggregate counts only, nothing that identifies a server or a player.
                            .addMetric(Metric.number("detections") { DetectionCounters.captureForUpload().detections })
                            .addMetric(Metric.numberMap("detections_by_type") { DetectionCounters.captureForUpload().byType })
                            .addMetric(Metric.numberMap("detections_by_severity") { DetectionCounters.captureForUpload().bySeverity })
                            .addMetric(Metric.numberMap("detections_by_material") { DetectionCounters.captureForUpload().byMaterial })
                            .addMetric(Metric.number("items_removed") { DetectionCounters.captureForUpload().itemsRemoved })
                            .addMetric(Metric.numberMap("items_removed_by_material") { DetectionCounters.captureForUpload().itemsRemovedByMaterial })
                            .addMetric(Metric.numberMap("prevention_blocks") { DetectionCounters.captureForUpload().preventionBlocks })
                            .addMetric(Metric.numberMap("prevention_blocks_by_reason") { DetectionCounters.captureForUpload().preventionReasons })
                            // Only runs after an accepted upload, so a failed send keeps its counts.
                            .onFlush { DetectionCounters.commitFlush() }
                            .create()
                    }

                val errorReporting = config.getBoolean("metrics.error_reporting", true)
                val errorTracker = if (errorReporting) buildErrorTracker() else null
                if (errorTracker != null) factory.errorTrackerService(errorTracker)

                val context = factory.build()
                context.ready()

                val reportingState = if (errorReporting) {
                    "error reporting is ON (turn off via metrics.error_reporting: false)"
                } else {
                    "error reporting is OFF"
                }
                plugin.logger.info(
                    "[Metrics] Anonymous usage metrics enabled (turn off via metrics.enabled: false in config.yml); $reportingState."
                )
                MetricsService(context, errorTracker, plugin.logger)
            } catch (e: Exception) {
                plugin.logger.log(Level.FINE, "FastStats unavailable - metrics disabled", e)
                null
            } catch (e: LinkageError) {
                plugin.logger.log(Level.FINE, "FastStats unavailable - metrics disabled", e)
                null
            }
        }

        private fun buildErrorTracker(): ErrorTracker = ErrorTracker.contextAware()
            .anonymize("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}", "[uuid hidden]")
            .anonymize("(?i)[A-Z]:\\\\Users\\\\[^\\\\]+", "[path hidden]")
            .anonymize("(?i)/home/[^/]+", "[path hidden]")
            .anonymize("(?i)/Users/[^/\\s]+", "[path hidden]")
            .anonymize("(?i)((?:rediss?|https?|jdbc:[a-z0-9]+)://)[^\\s@]+@", "$1[redacted]@")
            .anonymize("(?i)https?://(?:(?:ptb|canary)\\.)?discord(?:app)?\\.com/api/webhooks/\\S+", "[webhook hidden]")
            .anonymize("(?i)https?://hooks\\.slack\\.com/services/\\S+", "[webhook hidden]")
            .anonymize("(?i)/bot\\d+:[^/\\s]+", "/bot[redacted]")
            .anonymize("(?i)(authorization\\s*[:=]\\s*bearer\\s+)\\S+", "$1[redacted]")
            .anonymize("(?i)([\"']?(?:password|pass|pwd|token|secret|api[_-]?key|signing[_-]?key|hmac|auth)[\"']?\\s*[:=]\\s*[\"']?)[^\\s\"',;}\\]]+", "$1[redacted]")
    }
}
