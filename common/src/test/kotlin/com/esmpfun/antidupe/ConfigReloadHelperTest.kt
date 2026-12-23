package com.esmpfun.antidupe

import com.esmpfun.antidupe.ledger.LedgerEventHandler
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.file.YamlConfiguration
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConfigReloadHelperTest {

    @Test
    fun `restartOnlySnapshot excludes live keys and nested children`() {
        val cfg = YamlConfiguration()
        cfg.set("language", "de")
        cfg.set("notifications.discord.enabled", true)
        cfg.set("shadow_mode", false)
        cfg.set("setup.reminder.enabled", false)
        cfg.set("detection.on_confirm_command", "say {player}")
        cfg.set("detection.sensitivity", 75)
        cfg.set("prevent-tnt-dupers", true)
        cfg.set("prevent-shutdown-dupers", false)
        cfg.set("storage.backend", "REDIS")

        val snap = restartOnlySnapshot(cfg)
        assertEquals(
            mapOf(
                "storage.backend" to "REDIS"
            ),
            snap
        )
    }

    @Test
    fun `boot snapshot detects tracked_materials edits, ignores live threshold edits, and retains drift`() {
        val boot = YamlConfiguration().apply {
            set("hopper_tracking", "LOG")
            set("detection.sensitivity", 50)
            set("storage.backend", "SQLITE")
            set("prevent-tnt-dupers", true)
            set("shadow_mode", true)
        }
        val snapshot = BootConfigSnapshot(
            restartOnlySnapshot(boot),
            "tracked_materials:\n  - BEACON\ntmar_limits:\n  BEACON: 5\n"
        )

        val edited = YamlConfiguration().apply {
            set("hopper_tracking", "BLOCK")
            set("detection.sensitivity", 80)
            set("storage.backend", "REDIS")
            set("prevent-tnt-dupers", false)
            set("shadow_mode", false)
        }
        val firstDiff = snapshot.diff(edited, "tracked_materials:\n  - ELYTRA\ntmar_limits:\n  BEACON: 10\n")
        assertEquals(listOf("storage.backend", "materials.yml (tracked_materials)"), firstDiff)

        // Changing only tmar_limits or alert_thresholds does not require a restart.
        val limitsOnlyDiff = snapshot.diff(edited, "tracked_materials:\n  - BEACON\ntmar_limits:\n  BEACON: 99\nalert_thresholds:\n  BEACON: 2\n")
        assertEquals(listOf("storage.backend"), limitsOnlyDiff)

        val revertedDiff = snapshot.diff(boot, "tracked_materials:\n  - BEACON\ntmar_limits:\n  BEACON: 99\n")
        assertEquals(emptyList(), revertedDiff)
    }

    @Test
    fun `hopper_tracking OFF works with and without quotes`() {
        fun mode(line: String) =
            parseHopperMode(YamlConfiguration().apply { loadFromString(line) }.getString("hopper_tracking")!!)
        assertEquals(LedgerEventHandler.HopperMode.OFF, mode("hopper_tracking: OFF"))
        assertEquals(LedgerEventHandler.HopperMode.OFF, mode("hopper_tracking: 'off'"))
        assertEquals(LedgerEventHandler.HopperMode.LOG_ENDPOINTS, mode("hopper_tracking: log_endpoints"))
        assertEquals(null, mode("hopper_tracking: nonsense"))
    }

    @Test
    fun `validateYamlFile rejects malformed yaml`(@TempDir tempDir: Path) {
        val bad = File(tempDir.toFile(), "config.yml")
        bad.writeText("shadow_mode: [unclosed\n")
        assertFailsWith<InvalidConfigurationException> {
            validateYamlFile(bad)
        }

        val good = File(tempDir.toFile(), "good.yml")
        good.writeText("shadow_mode: true\n")
        validateYamlFile(good)

        val missing = File(tempDir.toFile(), "missing.yml")
        validateYamlFile(missing)
    }

    @Test
    fun `validateStartupConfig reports invalid settings and shadow conflict`() {
        val cfg = YamlConfiguration().apply {
            set("storage.backend", "REDISS")
            set("redis.port", 70000)
            set("detection.sensitivity", 0)
            set("ledger.witness.radius", -5.0)
            set("ledger.witness.verified_threshold", 0)
            set("ledger.witness.suspicious_solo_ratio", 1.5)
            set("ledger.reconciliation.cooldown_ms", -1L)
            set("ledger.reconciliation.interval_minutes", -2)
            set("ledger.reconciliation.stagger_ms", -10L)
            set("notifications.rate_limit_seconds", -3L)
            set("enforcement.max_items_per_action", -1)
            set("ownership.unsigned_marks", "MAYBE")
            set("shadow_mode", true)
            set("auto_delete_dupes", true)
        }
        val mats = YamlConfiguration().apply {
            set("tmar_limits.BEACON", 0)
            set("alert_thresholds.BEACON", 0)
            set("alert_thresholds.default", -1)
        }

        val report = validateStartupConfig(cfg, mats)
        assertTrue(report.shadowOverridesDelete)
        assertTrue(report.warnings.any { it.contains("storage.backend") })
        assertTrue(report.warnings.any { it.contains("redis.port") })
        assertTrue(report.warnings.any { it.contains("detection.sensitivity") })
        assertTrue(report.warnings.any { it.contains("ledger.witness.radius") })
        assertTrue(report.warnings.any { it.contains("verified_threshold") })
        assertTrue(report.warnings.any { it.contains("suspicious_solo_ratio") })
        assertTrue(report.warnings.any { it.contains("cooldown_ms") })
        assertTrue(report.warnings.any { it.contains("interval_minutes") })
        assertTrue(report.warnings.any { it.contains("stagger_ms") })
        assertTrue(report.warnings.any { it.contains("rate_limit_seconds") })
        assertTrue(report.warnings.any { it.contains("max_items_per_action") })
        assertTrue(report.warnings.any { it.contains("unsigned_marks") })
        assertTrue(report.warnings.any { it.contains("tracked_materials") })
        assertTrue(report.warnings.any { it.contains("tmar_limits.BEACON") })
        assertTrue(report.warnings.any { it.contains("alert_thresholds.BEACON") })
        assertTrue(report.warnings.any { it.contains("alert_thresholds.default") })

        val clean = YamlConfiguration().apply {
            set("storage.backend", "SQLITE")
            set("redis.port", 6379)
            set("shadow_mode", true)
            set("auto_delete_dupes", false)
        }
        val cleanMats = YamlConfiguration().apply {
            set("tracked_materials", listOf("BEACON"))
            set("tmar_limits.BEACON", 5)
            set("alert_thresholds.BEACON", 1)
            set("alert_thresholds.default", 5)
        }
        val cleanReport = validateStartupConfig(clean, cleanMats)
        assertFalse(cleanReport.shadowOverridesDelete)
        assertEquals(emptyList(), cleanReport.warnings)
    }

    @Test
    fun `validateLiveConfig rejects unknown enforcement signals and negative crash pause`() {
        val cfg = YamlConfiguration().apply {
            set("enforcement.after_crash_pause_minutes", -5L)
            set("enforcement.signals", listOf("entity-dupe", "not-a-signal"))
        }
        val report = validateLiveConfig(cfg)
        assertTrue(report.warnings.any { it.contains("after_crash_pause_minutes") })
        assertTrue(report.warnings.any { it.contains("not-a-signal") })
    }

    @Test
    fun `validateStartupConfig warns on whitespace or control chars in redis key prefix`() {
        val cfg = YamlConfiguration().apply {
            set("storage.backend", "REDIS")
            set("redis.key_prefix", "bad prefix\n")
        }
        val mats = YamlConfiguration().apply {
            set("tracked_materials", listOf("BEACON"))
        }
        val report = validateStartupConfig(cfg, mats)
        assertTrue(report.warnings.any { it.contains("redis.key_prefix") })
    }

    @Test
    fun `update settings are restart-only and validated along with non-item and legacy materials`() {
        val cfg = YamlConfiguration().apply {
            set("update.mode", "magic")
            set("update.check-interval-hours", 0)
            set("shadow_mode", true)
        }
        val snap = restartOnlySnapshot(cfg)
        assertEquals("magic", snap["update.mode"])
        assertEquals("0", snap["update.check-interval-hours"])

        val mats = YamlConfiguration().apply {
            set("tracked_materials", listOf("BEACON", "WATER", "AIR", "LEGACY_DIAMOND_BLOCK", "NOT_A_MATERIAL"))
            set("tmar_limits.WATER", 10)
            set("alert_thresholds.LEGACY_BEACON", 2)
            set("alert_thresholds.default", 5)
        }
        val report = validateStartupConfig(cfg, mats)
        assertTrue(report.warnings.any { it.contains("update.mode") })
        assertTrue(report.warnings.any { it.contains("update.check-interval-hours") })

        val offCfg = YamlConfiguration().apply {
            set("update.mode", "false")
            set("update.check-interval-hours", 6)
        }
        val offReport = validateStartupConfig(offCfg, YamlConfiguration().apply { set("tracked_materials", listOf("BEACON")) })
        assertFalse(offReport.warnings.any { it.contains("update.mode") }, "YAML 1.1 'false' (unquoted off) should be valid: ${offReport.warnings}")
        assertTrue(report.warnings.any { it.contains("tracked_materials") && it.contains("WATER") })
        assertTrue(report.warnings.any { it.contains("tracked_materials") && it.contains("AIR") })
        assertTrue(report.warnings.any { it.contains("tracked_materials") && it.contains("LEGACY_DIAMOND_BLOCK") })
        assertTrue(report.warnings.any { it.contains("tracked_materials") && it.contains("NOT_A_MATERIAL") })
        assertTrue(report.warnings.any { it.contains("tmar_limits") && it.contains("WATER") })
        assertTrue(report.warnings.any { it.contains("alert_thresholds") && it.contains("LEGACY_BEACON") })
    }

    @Test
    fun `bundled materials yml entries are valid and match DEFAULT_TRACKED_MATERIALS`() {
        val materialsFile = File("../src/main/resources/materials.yml")
        assertTrue(materialsFile.isFile, "Expected materials.yml at ${materialsFile.absolutePath}")
        val materials = YamlConfiguration.loadConfiguration(materialsFile)
        val tracked = materials.getStringList("tracked_materials")
        assertEquals(DEFAULT_TRACKED_MATERIALS, tracked)
        for (raw in tracked) {
            val parsed = parseConfiguredMaterial(raw)
            assertTrue(parsed.material != null, "tracked_materials entry '$raw' failed: ${parsed.warningReason}")
        }
        materials.getConfigurationSection("tmar_limits")?.let { section ->
            for (key in section.getKeys(false)) {
                val parsed = parseConfiguredMaterial(key)
                assertTrue(parsed.material != null, "tmar_limits entry '$key' failed: ${parsed.warningReason}")
                assertTrue(section.getInt(key) > 0, "tmar_limits.$key must be positive")
            }
        }
        materials.getConfigurationSection("alert_thresholds")?.let { section ->
            for (key in section.getKeys(false)) {
                if (!key.equals("default", ignoreCase = true)) {
                    val parsed = parseConfiguredMaterial(key)
                    assertTrue(parsed.material != null, "alert_thresholds entry '$key' failed: ${parsed.warningReason}")
                }
                assertTrue(section.getInt(key) > 0, "alert_thresholds.$key must be positive")
            }
        }
    }

    @Test
    fun `LIVE_KEYS includes hidden_menu and observability and validates new settings`() {
        assertTrue("hidden_menu" in LIVE_KEYS)
        assertTrue("observability" in LIVE_KEYS)

        val cfg = YamlConfiguration().apply {
            set("notifications.digest_window_seconds", 9999L)
            set("hidden_menu.base_grace_ms", 100L)
            set("hidden_menu.max_grace_ms", 50L)
            set("enforcement.quarantine_retention_days", 0)
            set("enforcement.escalation.high", "BAN_FOREVER")
            set("enforcement.escalation.command_cooldown_seconds", -5L)
            set("ownership.key_rotation_grace_days", -1)
            set("ownership.plugin_deliveries.command_mode", "INVALID")
            set("hopper_log_window_seconds", 0L)
            set("hopper_trail_max_entries", 5)
            set("detection.verdict_ttl_days", -2)
            set("storage.retention_days", -3)
            set("observability.alert_log.max_file_size_mb", 0)
            set("observability.alert_log.max_backups", 99)
            set("observability.prometheus.interval_seconds", 1)
        }
        val report = validateStartupConfig(cfg, YamlConfiguration())
        assertTrue(report.warnings.any { it.contains("digest_window_seconds") })
        assertTrue(report.warnings.any { it.contains("hidden_menu.base_grace_ms") })
        assertTrue(report.warnings.any { it.contains("hidden_menu.max_grace_ms") })
        assertTrue(report.warnings.any { it.contains("quarantine_retention_days") })
        assertTrue(report.warnings.any { it.contains("escalation.high") })
        assertTrue(report.warnings.any { it.contains("command_cooldown_seconds") })
        assertTrue(report.warnings.any { it.contains("key_rotation_grace_days") })
        assertTrue(report.warnings.any { it.contains("command_mode") })
        assertTrue(report.warnings.any { it.contains("hopper_log_window_seconds") })
        assertTrue(report.warnings.any { it.contains("hopper_trail_max_entries") })
        assertTrue(report.warnings.any { it.contains("verdict_ttl_days") })
        assertTrue(report.warnings.any { it.contains("storage.retention_days") })
        assertTrue(report.warnings.any { it.contains("max_file_size_mb") })
        assertTrue(report.warnings.any { it.contains("max_backups") })
        assertTrue(report.warnings.any { it.contains("interval_seconds") })
    }

    @Test
    fun `a broken file is described by position, never by its contents`(@TempDir tempDir: Path) {
        val bad = File(tempDir.toFile(), "config.yml")
        bad.writeText("redis:\n  password: \"hunter2\n  port: 1\n")
        val message = assertFailsWith<InvalidConfigurationException> { validateYamlFile(bad) }.message.orEmpty()
        assertFalse(message.contains("hunter2"), message)
        assertTrue(Regex("line \\d+").containsMatchIn(message), message)
    }

    @Test
    fun `a typo in the allowed signals never allows more`() {
        fun signals(value: Any?) = configuredSignals(YamlConfiguration().apply { set("enforcement.signals", value) })
        assertEquals(emptySet(), signals(emptyList<String>()))
        assertEquals(setOf("entity-dupe"), signals(listOf(" Entity-Dupe ")))
        assertEquals(setOf("entity-dupe", "drop-excess"), signals("entity-dupe, drop-excess"))
        assertFalse(com.esmpfun.antidupe.enforce.EnforcementService.signalAllowed("alerts.entity-dupe", signals(listOf("entity_dupe"))))
        assertFalse(com.esmpfun.antidupe.enforce.EnforcementService.signalAllowed("alerts.entity-dupe", signals(listOf(""))))
    }
}
