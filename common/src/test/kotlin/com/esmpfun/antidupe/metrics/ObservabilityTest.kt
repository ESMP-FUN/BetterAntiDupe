package com.esmpfun.antidupe.metrics

import com.esmpfun.antidupe.ledger.AlertType
import com.esmpfun.antidupe.ledger.DupeAlert
import com.esmpfun.antidupe.ledger.Severity
import com.esmpfun.antidupe.notify.AlertAuditLog
import org.bukkit.Material
import org.json.JSONObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ObservabilityTest {

    @Test
    fun `AlertAuditLog writes JSONL, rotates backups, and rejects paths outside data folder`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val logger = Logger.getAnonymousLogger()
        assertNull(AlertAuditLog.resolveInsideDataFolder(root, "../escape.jsonl", logger))

        val log = AlertAuditLog(root, "logs/alerts.jsonl", maxFileSizeMb = 1, maxBackups = 2, logger = logger)
        val alert = DupeAlert(
            type = AlertType.BALANCE_DISCREPANCY,
            player = UUID.randomUUID(),
            playerName = "Steve",
            material = Material.DIAMOND_BLOCK,
            details = "extra 4",
            severity = Severity.HIGH,
            timestamp = 1_700_000_000_000L,
            excess = 4
        )
        log.record(alert)
        val file = File(root, "logs/alerts.jsonl")
        assertTrue(file.isFile)
        val json = JSONObject(file.readLines().single())
        assertEquals("Steve", json.getString("player"))
        assertEquals(4, json.getInt("excess"))

        log.rotate(file)
        assertTrue(File(root, "logs/alerts.jsonl.1").isFile)
        log.record(alert)
        assertTrue(file.isFile)
    }

    @Test
    fun `PrometheusTextfileExporter writes atomic prom file with escaped labels`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val logger = Logger.getAnonymousLogger()
        DetectionCounters.reset()
        DetectionCounters.recordDetection("BALANCE_DISCREPANCY", "HIGH", "DIAMOND_BLOCK")
        DetectionCounters.recordItemsRemoved("DIAMOND_BLOCK", 3)
        DetectionCounters.recordPreventionBlock("rail")

        val exporter = PrometheusTextfileExporter(
            dataFolder = root,
            relativePath = "metrics/adp.prom",
            intervalSeconds = 60,
            logger = logger,
            trackingActive = { true },
            activeSuspects = { 2 },
            tagStripperState = { "active" }
        )
        exporter.writeOnce()
        val prom = File(root, "metrics/adp.prom")
        assertTrue(prom.isFile)
        val text = prom.readText()
        assertTrue(text.contains("betterantidupe_tracking_active 1"))
        assertTrue(text.contains("betterantidupe_active_suspects 2"))
        assertTrue(text.contains("betterantidupe_tag_stripper_active{state=\"active\"} 1"))
        assertTrue(text.contains("betterantidupe_detections_total 1"))
        assertTrue(text.contains("betterantidupe_items_removed_total 3"))
        assertTrue(text.contains("betterantidupe_prevention_blocks_total{kind=\"rail\"} 1"))
        DetectionCounters.reset()
    }
}
