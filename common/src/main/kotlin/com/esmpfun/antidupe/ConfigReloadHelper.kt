package com.esmpfun.antidupe

import com.esmpfun.antidupe.ledger.LedgerEventHandler
import org.bukkit.Material
import org.bukkit.configuration.InvalidConfigurationException
import org.bukkit.configuration.ConfigurationSection
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import java.io.File

internal val DEFAULT_TRACKED_MATERIALS = listOf(
    "DIAMOND_BLOCK", "NETHERITE_SCRAP", "NETHERITE_INGOT", "NETHERITE_BLOCK",
    "NETHERITE_UPGRADE_SMITHING_TEMPLATE", "BEACON", "NETHER_STAR",
    "ENCHANTED_GOLDEN_APPLE", "SHULKER_BOX", "SHULKER_SHELL", "ELYTRA",
    "DRAGON_EGG", "HEAVY_CORE", "MACE", "TOTEM_OF_UNDYING", "TRIDENT"
)

/** Settings `/adp reload` applies on the spot; any other changed key needs a restart. */
val LIVE_KEYS = listOf(
    "language", "notifications", "shadow_mode", "auto_delete_dupes", "enforcement",
    "on_confirm_command", "detection", "console_log_level", "leaving_creative_mode",
    "prevent-rail-dupers", "prevent-carpet-dupers", "prevent-string-dupers",
    "prevent-gravity-dupers", "prevent-tnt-dupers", "prevent-container-desync-dupers",
    "prevent-hidden-menu-dupers", "prevent-reverted-placement-dupers", "prevent-disconnect-dupers",
    "prevent-shutdown-dupers", "hidden_menu", "observability", "setup",
    "hopper_tracking", "hopper_log_window_seconds", "hopper_trail_max_entries",
    "block_collect_to_cursor", "ledger.witness", "ledger.reconciliation.cooldown_ms",
    "ledger.reconciliation.on_pickup", "ledger.reconciliation.on_inventory_close",
    "ledger.reconciliation.on_join"
)

private val VALID_BACKENDS = setOf("SQLITE", "REDIS", "MEMORY")
private val VALID_UNSIGNED_POLICIES = setOf("AUTO", "ACCEPT", "IGNORE")
private val VALID_UPDATE_MODES = setOf("off", "check-only", "notify", "download", "auto-stage")
private val VALID_DELIVERY_COMMAND_MODES = setOf("ALLOWLIST", "DENYLIST", "ALL")
private val VALID_ESCALATION_ACTIONS = setOf("ALERT", "QUARANTINE", "QUARANTINE_AND_COMMAND")
internal val VALID_ENFORCEMENT_SIGNALS = setOf("entity-dupe", "balance-discrepancy", "drop-excess")

/** Null when unknown. YAML reads an unquoted OFF as false. */
internal fun parseHopperMode(raw: String): LedgerEventHandler.HopperMode? {
    val name = raw.trim().uppercase()
    if (name == "FALSE") return LedgerEventHandler.HopperMode.OFF
    return LedgerEventHandler.HopperMode.entries.firstOrNull { it.name == name }
}

internal data class MaterialParseResult(
    val material: Material?,
    val warningReason: String? = null
)

internal fun parseConfiguredMaterial(raw: String): MaterialParseResult {
    val trimmed = raw.trim()
    val material = try {
        Material.valueOf(trimmed.uppercase())
    } catch (_: IllegalArgumentException) {
        return MaterialParseResult(null, "unknown material '$raw'")
    }
    if (material.name.startsWith("LEGACY_")) {
        return MaterialParseResult(null, "legacy material '$raw' is not supported")
    }
    if (material.isAir || !material.isItem) {
        return MaterialParseResult(null, "'$raw' is not a carryable item")
    }
    return MaterialParseResult(material)
}

internal fun restartOnlySnapshot(config: ConfigurationSection): Map<String, String> =
    config.getValues(true)
        .filterValues { it !is ConfigurationSection }
        .filterKeys { key -> LIVE_KEYS.none { key == it || key.startsWith("$it.") } }
        .mapValues { it.value.toString() }

internal fun readTrackedMaterialsList(dataFolder: File): List<String>? {
    val file = File(dataFolder, "materials.yml")
    if (!file.exists()) return null
    val cfg = YamlConfiguration.loadConfiguration(file)
    return cfg.getStringList("tracked_materials").map { it.trim().uppercase() }
}

/**
 * Parses [file] strictly before calling `JavaPlugin.reloadConfig()`, which swallows syntax errors
 * and silently falls back to jar defaults.
 */
internal fun validateYamlFile(file: File) {
    if (!file.exists()) return
    try {
        YamlConfiguration().apply { load(file) }
    } catch (e: InvalidConfigurationException) {
        // The parser quotes the broken line, which can hold a password or webhook address.
        throw InvalidConfigurationException("${file.name} has a typing mistake ${describeYamlPosition(e.message)}")
    }
}

private val YAML_POSITION = Regex("line (\\d+), column (\\d+)")

private fun describeYamlPosition(message: String?): String {
    val (line, column) = YAML_POSITION.findAll(message.orEmpty()).lastOrNull()?.destructured
        ?: return "somewhere. Check the quotes, colons and spaces at the start of the lines you changed last"
    return "at or just above line $line, position $column"
}

/** An empty list allows every signal; anything unknown is kept so a typo allows less, never more. */
internal fun configuredSignals(config: ConfigurationSection): Set<String> {
    val path = "enforcement.signals"
    val raw = if (config.isString(path)) config.getString(path).orEmpty().split(",") else config.getStringList(path)
    return raw.mapTo(LinkedHashSet()) { it.trim().lowercase() }
}

internal class BootConfigSnapshot(
    private val bootConfig: Map<String, String>,
    private val bootTrackedMaterials: List<String>?
) {
    constructor(bootConfig: Map<String, String>, bootMaterialsText: String?) : this(
        bootConfig = bootConfig,
        bootTrackedMaterials = bootMaterialsText?.let { raw ->
            runCatching {
                YamlConfiguration().apply { loadFromString(raw) }
                    .getStringList("tracked_materials")
                    .map { it.trim().uppercase() }
            }.getOrNull()
        }
    )

    fun diff(currentConfig: ConfigurationSection, currentMaterialsText: String?): List<String> {
        val currentTracked = currentMaterialsText?.let { raw ->
            runCatching {
                YamlConfiguration().apply { loadFromString(raw) }
                    .getStringList("tracked_materials")
                    .map { it.trim().uppercase() }
            }.getOrNull()
        }
        return diffTracked(currentConfig, currentTracked)
    }

    fun diffTracked(currentConfig: ConfigurationSection, currentTrackedMaterials: List<String>?): List<String> {
        val current = restartOnlySnapshot(currentConfig)
        val changed = (bootConfig.keys + current.keys)
            .filter { bootConfig[it] != current[it] }
            .sorted()
            .toMutableList()
        if (currentTrackedMaterials != bootTrackedMaterials) changed += "materials.yml (tracked_materials)"
        return changed
    }
}

internal data class ValidationReport(
    val warnings: List<String>,
    val shadowOverridesDelete: Boolean
)

internal fun validateLiveConfig(
    config: FileConfiguration,
    materialsConfig: FileConfiguration? = null
): ValidationReport {
    val warnings = mutableListOf<String>()

    val rateLimit = config.getLong("notifications.rate_limit_seconds", 30L)
    if (rateLimit < 0L) {
        warnings += "notifications.rate_limit_seconds ($rateLimit) cannot be negative; using 0."
    }

    val digestWindow = config.getLong("notifications.digest_window_seconds", 0L)
    if (digestWindow < 0L || digestWindow > 3600L) {
        warnings += "notifications.digest_window_seconds ($digestWindow) must be between 0 and 3600; clamping."
    }

    val baseGraceMs = config.getLong("hidden_menu.base_grace_ms", HiddenMenuGuard.BASE_GRACE_MS)
    if (baseGraceMs < HiddenMenuGuard.MIN_BASE_GRACE_MS || baseGraceMs > HiddenMenuGuard.MAX_CONFIG_BASE_GRACE_MS) {
        warnings += "hidden_menu.base_grace_ms ($baseGraceMs) must be between ${HiddenMenuGuard.MIN_BASE_GRACE_MS} and ${HiddenMenuGuard.MAX_CONFIG_BASE_GRACE_MS}; clamping."
    }
    val maxGraceMs = config.getLong("hidden_menu.max_grace_ms", HiddenMenuGuard.MAX_GRACE_MS)
    if (maxGraceMs < baseGraceMs || maxGraceMs > HiddenMenuGuard.MAX_CONFIG_GRACE_MS) {
        warnings += "hidden_menu.max_grace_ms ($maxGraceMs) should be >= base_grace_ms and <= ${HiddenMenuGuard.MAX_CONFIG_GRACE_MS}; clamping."
    }

    val maxItems = config.getInt("enforcement.max_items_per_action", 0)
    if (maxItems < 0) {
        warnings += "enforcement.max_items_per_action ($maxItems) cannot be negative; treating as no limit (0)."
    }

    val quarantineRetention = config.getInt("enforcement.quarantine_retention_days", 14)
    if (quarantineRetention < 1 || quarantineRetention > 365) {
        warnings += "enforcement.quarantine_retention_days ($quarantineRetention) must be between 1 and 365; clamping."
    }

    for (tier in listOf("medium", "high", "critical")) {
        val raw = config.getString("enforcement.escalation.$tier")
        if (!raw.isNullOrBlank() && raw.trim().uppercase() !in VALID_ESCALATION_ACTIONS) {
            warnings += "Unknown enforcement.escalation.$tier '$raw'. Valid values: ${VALID_ESCALATION_ACTIONS.joinToString(", ")}."
        }
    }
    val escCooldown = config.getLong("enforcement.escalation.command_cooldown_seconds", 300L)
    if (escCooldown < 0L) {
        warnings += "enforcement.escalation.command_cooldown_seconds ($escCooldown) cannot be negative; using 0."
    }

    val alertLogMaxMb = config.getInt("observability.alert_log.max_file_size_mb", 10)
    if (alertLogMaxMb < 1 || alertLogMaxMb > 500) {
        warnings += "observability.alert_log.max_file_size_mb ($alertLogMaxMb) must be between 1 and 500; clamping."
    }
    val alertLogBackups = config.getInt("observability.alert_log.max_backups", 5)
    if (alertLogBackups < 1 || alertLogBackups > 20) {
        warnings += "observability.alert_log.max_backups ($alertLogBackups) must be between 1 and 20; clamping."
    }
    val promInterval = config.getInt("observability.prometheus.interval_seconds", 60)
    if (promInterval < 10 || promInterval > 3600) {
        warnings += "observability.prometheus.interval_seconds ($promInterval) must be between 10 and 3600; clamping."
    }

    val crashPauseMinutes = config.getLong("enforcement.after_crash_pause_minutes", 30L)
    if (crashPauseMinutes < 0L || crashPauseMinutes > 1440L) {
        warnings += "enforcement.after_crash_pause_minutes ($crashPauseMinutes) must be between 0 and 1440; clamping."
    }

    val signals = configuredSignals(config)
    if (signals.isNotEmpty() && signals.none { it in VALID_ENFORCEMENT_SIGNALS }) {
        warnings += "None of the entries in enforcement.signals are valid, so nothing will be removed automatically until you fix them."
    }
    for (sig in signals) {
        if (sig.isNotEmpty() && sig !in VALID_ENFORCEMENT_SIGNALS) {
            warnings += "Unknown entry '$sig' in enforcement.signals. Valid values: ${VALID_ENFORCEMENT_SIGNALS.joinToString(", ")}."
        }
    }

    val sensitivity = config.getInt("detection.sensitivity", 50)
    if (sensitivity !in 1..100) {
        warnings += "detection.sensitivity ($sensitivity) is outside 1..100; clamping to ${sensitivity.coerceIn(1, 100)}."
    }

    val witnessRadius = config.getDouble("ledger.witness.radius", 48.0)
    if (witnessRadius <= 0.0 || !witnessRadius.isFinite()) {
        warnings += "ledger.witness.radius ($witnessRadius) must be positive; using 48.0."
    }

    val verifiedThreshold = config.getInt("ledger.witness.verified_threshold", 3)
    if (verifiedThreshold < 1) {
        warnings += "ledger.witness.verified_threshold ($verifiedThreshold) must be at least 1; using 1."
    }

    val soloRatio = config.getDouble("ledger.witness.suspicious_solo_ratio", 0.8)
    if (soloRatio !in 0.0..1.0 || !soloRatio.isFinite()) {
        warnings += "ledger.witness.suspicious_solo_ratio ($soloRatio) must be between 0.0 and 1.0; clamping."
    }

    val cooldownMs = config.getLong("ledger.reconciliation.cooldown_ms", 5000L)
    if (cooldownMs < 0L) {
        warnings += "ledger.reconciliation.cooldown_ms ($cooldownMs) cannot be negative; using 0."
    }

    val hopperWindowSec = config.getLong("hopper_log_window_seconds", 60L)
    if (hopperWindowSec < 1L || hopperWindowSec > 3600L) {
        warnings += "hopper_log_window_seconds ($hopperWindowSec) must be between 1 and 3600; clamping."
    }

    val hopperTrailCap = config.getInt("hopper_trail_max_entries", 10_000)
    if (hopperTrailCap < 100 || hopperTrailCap > 100_000) {
        warnings += "hopper_trail_max_entries ($hopperTrailCap) must be between 100 and 100000; clamping."
    }

    val verdictTtlDays = config.getInt("detection.verdict_ttl_days", 0)
    if (verdictTtlDays < 0) {
        warnings += "detection.verdict_ttl_days ($verdictTtlDays) cannot be negative; using 0 (verdicts do not expire)."
    }

    if (materialsConfig != null) {
        materialsConfig.getConfigurationSection("tmar_limits")?.let { section ->
            section.getKeys(false).forEach { key ->
                val parsed = parseConfiguredMaterial(key)
                if (parsed.warningReason != null) {
                    warnings += "Invalid material in tmar_limits: ${parsed.warningReason}; skipping."
                }
                val value = section.getInt(key)
                if (value <= 0) {
                    warnings += "tmar_limits.$key ($value) must be positive; ignoring this limit."
                }
            }
        }

        materialsConfig.getConfigurationSection("alert_thresholds")?.let { section ->
            section.getKeys(false).forEach { key ->
                if (!key.equals("default", ignoreCase = true)) {
                    val parsed = parseConfiguredMaterial(key)
                    if (parsed.warningReason != null) {
                        warnings += "Invalid material in alert_thresholds: ${parsed.warningReason}; skipping."
                    }
                }
                val value = section.getInt(key, 5)
                if (value <= 0) {
                    warnings += "alert_thresholds.$key ($value) must be at least 1; using 1."
                }
            }
        }
    }

    val shadow = config.getBoolean("shadow_mode", true)
    val autoDelete = config.getBoolean("auto_delete_dupes", false)
    return ValidationReport(warnings, shadow && autoDelete)
}

internal fun validateStartupConfig(
    config: FileConfiguration,
    materialsConfig: FileConfiguration
): ValidationReport {
    val live = validateLiveConfig(config, materialsConfig)
    val warnings = live.warnings.toMutableList()

    val backend = (config.getString("storage.backend", "SQLITE") ?: "SQLITE").uppercase()
    if (backend !in VALID_BACKENDS) {
        warnings += "Unknown storage.backend '$backend' in config.yml. Valid values: SQLITE, REDIS, MEMORY."
    }

    val redisPort = config.getInt("redis.port", 6379)
    if (redisPort !in 1..65535) {
        warnings += if (backend == "REDIS") {
            "Invalid redis.port ($redisPort); must be between 1 and 65535. Redis storage will refuse to start."
        } else {
            "Invalid redis.port ($redisPort); must be between 1 and 65535."
        }
    }

    if (backend == "REDIS") {
        val db = if (config.contains("ledger.redis_database"))
            config.getInt("ledger.redis_database", 1)
        else config.getInt("redis.database", 1)
        if (db < 0) {
            warnings += "redis.database ($db) cannot be negative; using 0."
        }
        val timeout = config.getLong("redis.timeout", 10L)
        if (timeout <= 0L) {
            warnings += "redis.timeout ($timeout) must be positive; using 1 second."
        }
        val keyPrefix = config.getString("redis.key_prefix", "") ?: ""
        if (keyPrefix.any { it.isWhitespace() || it.isISOControl() }) {
            warnings += "redis.key_prefix ('$keyPrefix') should not contain spaces or control characters."
        }
    }

    val intervalMinutes = config.getInt("ledger.reconciliation.interval_minutes", 15)
    if (intervalMinutes < 0) {
        warnings += "ledger.reconciliation.interval_minutes ($intervalMinutes) cannot be negative; disabling sweep."
    }

    val staggerMs = config.getLong("ledger.reconciliation.stagger_ms", 250L)
    if (staggerMs < 0L) {
        warnings += "ledger.reconciliation.stagger_ms ($staggerMs) cannot be negative; using 0."
    }

    val unsignedMarks = (config.getString("ownership.unsigned_marks", "AUTO") ?: "AUTO").uppercase()
    if (unsignedMarks !in VALID_UNSIGNED_POLICIES) {
        warnings += "Unknown ownership.unsigned_marks '$unsignedMarks'; using AUTO. Valid values: AUTO, ACCEPT, IGNORE."
    }

    val acceptV1Marks = (config.getString("ownership.accept_v1_marks", "AUTO") ?: "AUTO").uppercase()
    if (acceptV1Marks !in VALID_UNSIGNED_POLICIES) {
        warnings += "Unknown ownership.accept_v1_marks '$acceptV1Marks'; using AUTO. Valid values: AUTO, ACCEPT, IGNORE."
    }

    val keyGraceDays = config.getInt("ownership.key_rotation_grace_days", 0)
    if (keyGraceDays < 0) {
        warnings += "ownership.key_rotation_grace_days ($keyGraceDays) cannot be negative; using 0 (never auto-retire)."
    }

    val deliveryCmdMode = (config.getString("ownership.plugin_deliveries.command_mode", "DENYLIST") ?: "DENYLIST").uppercase()
    if (deliveryCmdMode !in VALID_DELIVERY_COMMAND_MODES) {
        warnings += "Unknown ownership.plugin_deliveries.command_mode '$deliveryCmdMode'; using DENYLIST. Valid values: ALLOWLIST, DENYLIST, ALL."
    }

    val retentionDays = config.getInt("storage.retention_days", 0)
    if (retentionDays < 0) {
        warnings += "storage.retention_days ($retentionDays) cannot be negative; using 0 (keep forever)."
    }

    val rawUpdateMode = (config.getString("update.mode", "notify") ?: "notify").trim().lowercase()
    // SnakeYAML (YAML 1.1) parses unquoted `mode: off` as boolean false.
    val updateMode = if (rawUpdateMode == "false") "off" else rawUpdateMode
    if (updateMode !in VALID_UPDATE_MODES) {
        warnings += "Unknown update.mode '$updateMode'; valid values: ${VALID_UPDATE_MODES.joinToString(", ")}."
    }
    val updateIntervalHours = config.getInt("update.check-interval-hours", 6)
    if (updateIntervalHours < 1) {
        warnings += "update.check-interval-hours ($updateIntervalHours) must be at least 1."
    }

    val trackedList = materialsConfig.getStringList("tracked_materials")
    if (trackedList.isEmpty()) {
        warnings += "No tracked_materials configured in materials.yml; using defaults."
    } else {
        for (raw in trackedList) {
            parseConfiguredMaterial(raw).warningReason?.let { reason ->
                warnings += "Invalid material in tracked_materials: $reason; skipping."
            }
        }
    }

    return ValidationReport(warnings, live.shadowOverridesDelete)
}
