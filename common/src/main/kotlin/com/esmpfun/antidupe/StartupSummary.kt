package com.esmpfun.antidupe

import java.util.logging.Logger

/** Formats a compact startup health summary so server owners can verify status at a glance. */
internal object StartupSummary {

    data class StartupSnapshot(
        val trackingActive: Boolean,
        val platformName: String,
        val mcVersion: String,
        val javaVersion: String,
        val adapterVersions: String,
        val storageBackend: String?,
        val trackedMaterials: Int,
        val signedMarks: Boolean,
        val signingKeyId: String?,
        val shadowMode: Boolean,
        val autoDelete: Boolean,
        val activeGuards: Int,
        val totalGuards: Int,
        val tagStripperStatus: String,
        val alertTargets: List<String>,
        val notes: List<String> = emptyList(),
        val degradedReasons: List<String> = emptyList()
    ) {
        val isDegraded: Boolean
            get() = !trackingActive ||
                degradedReasons.isNotEmpty() ||
                tagStripperStatus == "degraded" ||
                tagStripperStatus == "unsupported"
    }

    fun formatLines(snapshot: StartupSnapshot): List<String> {
        val reasons = buildList {
            if (!snapshot.trackingActive) add("item tracking off")
            if (snapshot.tagStripperStatus == "degraded") add("tag hiding degraded")
            if (snapshot.tagStripperStatus == "unsupported") add("tag hiding unavailable")
            addAll(snapshot.degradedReasons)
        }
        val statusLine = if (reasons.isEmpty()) {
            "Status: HEALTHY"
        } else {
            "Status: DEGRADED (${reasons.joinToString(", ")})"
        }
        val platformLine = "Platform: ${snapshot.platformName} ${snapshot.mcVersion} | Java ${snapshot.javaVersion} | Adapter: ${snapshot.adapterVersions}"

        val trackingLine = if (snapshot.trackingActive) {
            val storage = snapshot.storageBackend ?: "Unknown"
            val memoryWarning = if (storage.equals("MEMORY", ignoreCase = true)) " (WARNING: records lost on restart)" else ""
            val marks = when {
                !snapshot.signedMarks -> "OFF"
                !snapshot.signingKeyId.isNullOrBlank() -> "ON (${snapshot.signingKeyId})"
                else -> "ON"
            }
            "Tracking: $storage$memoryWarning | ${snapshot.trackedMaterials} items | Signed marks: $marks"
        } else {
            "Tracking: OFF (see error above)"
        }

        val mode = when {
            snapshot.shadowMode && snapshot.autoDelete -> "Watch-only (shadow_mode overrides auto_delete_dupes)"
            snapshot.shadowMode -> "Watch-only"
            snapshot.autoDelete -> "Auto-delete"
            else -> "Alert-only"
        }
        val protectionLine = "Protection: $mode | ${snapshot.activeGuards}/${snapshot.totalGuards} guards active | Tag hiding: ${snapshot.tagStripperStatus}"

        val alertsLine = if (snapshot.alertTargets.isEmpty()) {
            "Alerts: In-game only"
        } else {
            "Alerts: In-game + ${snapshot.alertTargets.joinToString(", ")}"
        }

        val lines = mutableListOf(statusLine, platformLine, trackingLine, protectionLine, alertsLine)
        if (snapshot.notes.isNotEmpty()) {
            lines += "Notes: ${snapshot.notes.joinToString("; ")}"
        }
        return lines
    }

    fun emit(snapshot: StartupSnapshot, logger: Logger) {
        val lines = formatLines(snapshot)
        if (snapshot.isDegraded) {
            lines.forEach { logger.warning(it) }
        } else {
            lines.forEach { logger.info(it) }
        }
    }
}
