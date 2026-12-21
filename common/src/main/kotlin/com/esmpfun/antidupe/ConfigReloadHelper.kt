package com.esmpfun.antidupe

import org.bukkit.Material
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
    "on_confirm_command", "detection.on_confirm_command", "console_log_level", "leaving_creative_mode",
    "prevent-rail-dupers", "prevent-carpet-dupers", "prevent-string-dupers",
    "prevent-gravity-dupers", "prevent-tnt-dupers", "prevent-container-desync-dupers",
    "prevent-hidden-menu-dupers", "prevent-reverted-placement-dupers", "prevent-disconnect-dupers",
    "prevent-shutdown-dupers", "setup"
)

private val VALID_BACKENDS = setOf("SQLITE", "REDIS", "MEMORY")
private val VALID_UNSIGNED_POLICIES = setOf("AUTO", "ACCEPT", "IGNORE")
private val VALID_UPDATE_MODES = setOf("off", "check-only", "notify", "download", "auto-stage")
internal val VALID_ENFORCEMENT_SIGNALS = setOf("entity-dupe", "balance-discrepancy", "drop-excess")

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

internal fun readMaterialsText(dataFolder: File): String? {
    val file = File(dataFolder, "materials.yml")
    return if (file.exists()) file.readText() else null
}

/**
 * Parses [file] strictly before calling `JavaPlugin.reloadConfig()`, which swallows syntax errors
 * and silently falls back to jar defaults.
 */
internal fun validateYamlFile(file: File) {
    if (!file.exists()) return
    YamlConfiguration().apply { load(file) }
}

internal class BootConfigSnapshot(
    private val bootConfig: Map<String, String>,
    private val bootMaterialsText: String?
) {
    fun diff(currentConfig: ConfigurationSection, currentMaterialsText: String?): List<String> {
        val current = restartOnlySnapshot(currentConfig)
        val changed = (bootConfig.keys + current.keys)
            .filter { bootConfig[it] != current[it] }
            .sorted()
            .toMutableList()
        if (currentMaterialsText != bootMaterialsText) changed += "materials.yml"
        return changed
    }
}

internal data class ValidationReport(
    val warnings: List<String>,
    val shadowOverridesDelete: Boolean
)

internal fun validateLiveConfig(config: FileConfiguration): ValidationReport {
    val warnings = mutableListOf<String>()

    val rateLimit = config.getLong("notifications.rate_limit_seconds", 30L)
    if (rateLimit < 0L) {
        warnings += "notifications.rate_limit_seconds ($rateLimit) cannot be negative; using 0."
    }

    val maxItems = config.getInt("enforcement.max_items_per_action", 0)
    if (maxItems < 0) {
        warnings += "enforcement.max_items_per_action ($maxItems) cannot be negative; treating as no limit (0)."
    }

    val crashPauseMinutes = config.getLong("enforcement.after_crash_pause_minutes", 30L)
    if (crashPauseMinutes < 0L || crashPauseMinutes > 1440L) {
        warnings += "enforcement.after_crash_pause_minutes ($crashPauseMinutes) must be between 0 and 1440; clamping."
    }

    val signals = config.getStringList("enforcement.signals")
    for (sig in signals) {
        val normalized = sig.trim().lowercase()
        if (normalized.isNotEmpty() && normalized !in VALID_ENFORCEMENT_SIGNALS) {
            warnings += "Unknown entry '$sig' in enforcement.signals. Valid values: ${VALID_ENFORCEMENT_SIGNALS.joinToString(", ")}."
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
    val live = validateLiveConfig(config)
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

    val updateMode = (config.getString("update.mode", "notify") ?: "notify").trim().lowercase()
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

    return ValidationReport(warnings, live.shadowOverridesDelete)
}
