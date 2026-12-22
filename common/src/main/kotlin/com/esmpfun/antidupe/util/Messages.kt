package com.esmpfun.antidupe.util

import org.bukkit.command.CommandSender
import org.bukkit.configuration.file.FileConfiguration
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.entity.Player
import org.bukkit.plugin.java.JavaPlugin
import java.io.File
import java.io.InputStreamReader
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Display strings from `plugins/BetterAntiDupe/messages.yml` and bundled translations.
 * Console log lines and ledger metadata notes stay out of here: logs stay English, and
 * notes are machine-parsed data.
 */
object Messages {

    val BUNDLED_LANGUAGES: List<String> = listOf("en", "pt_br", "es", "de", "ru", "pl")

    private val PLACEHOLDER = Regex("\\{([a-zA-Z0-9_-]+)}")
    private val HEX_COLOR = Regex("&#([0-9a-fA-F]{6})")

    private const val MIN_WRITTEN_OUT_LINES = 50

    private data class Bundle(
        val custom: FileConfiguration = YamlConfiguration(),
        val defaults: FileConfiguration = YamlConfiguration(),
        val bundled: Map<String, FileConfiguration> = emptyMap(),
        val defaultLang: String = "en",
        val perPlayer: Boolean = false,
        /** Lines of a fully written out messages.yml that nobody edited. */
        val untouchedKeys: Set<String> = emptySet(),
    )

    @Volatile private var bundle = Bundle()

    // Bundled jar resources are immutable for the lifetime of the plugin; cache parsed copies so
    // /adp reload never re-parses unchanged language files from the jar.
    @Volatile private var cachedPlugin: JavaPlugin? = null
    private val bundledResourceCache = ConcurrentHashMap<String, FileConfiguration>()
    @Volatile private var formerLinesCache: Set<String>? = null

    private val paperLocaleMethod by lazy {
        runCatching { Player::class.java.getMethod("locale") }.getOrNull()
    }

    val isPerPlayer: Boolean get() = bundle.perPlayer

    fun init(plugin: JavaPlugin, language: String = "en") {
        if (cachedPlugin !== plugin) {
            bundledResourceCache.clear()
            formerLinesCache = null
            cachedPlugin = plugin
        }
        val file = File(plugin.dataFolder, "messages.yml")
        val defaults = if (file.exists()) {
            bundledResourceCache["messages.yml"] ?: run {
                val defaultsText = plugin.getResource("messages.yml")
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: ""
                bundledResourceCache.computeIfAbsent("messages.yml") {
                    YamlConfiguration().apply {
                        if (defaultsText.isNotEmpty()) loadFromString(defaultsText)
                    }
                }
            }
        } else {
            val defaultsText = plugin.getResource("messages.yml")
                ?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() }
                ?: ""
            plugin.dataFolder.mkdirs()
            file.writeText(commentedOverrideTemplate(defaultsText), Charsets.UTF_8)
            bundledResourceCache.computeIfAbsent("messages.yml") {
                YamlConfiguration().apply {
                    if (defaultsText.isNotEmpty()) loadFromString(defaultsText)
                }
            }
        }
        val custom = YamlConfiguration().apply {
            try {
                load(file)
            } catch (e: Exception) {
                plugin.logger.warning(
                    "[Messages] Could not parse messages.yml (${e.message}); ignoring custom overrides and using bundled defaults."
                )
            }
        }
        val trimmed = language.trim().lowercase(Locale.ROOT)
        val codesToLoad = when {
            trimmed == "auto" -> BUNDLED_LANGUAGES.filter { it != "en" }
            trimmed.isEmpty() -> emptyList()
            else -> {
                val resolved = normalizeCode(trimmed)
                if (resolved != null && resolved != "en") listOf(resolved) else emptyList()
            }
        }
        val bundled = codesToLoad
            .mapNotNull { code -> loadResourceCached(plugin, "messages_$code.yml")?.let { code to it } }
            .toMap()

        val next = buildBundle(
            custom, defaults, bundled, language, loadFormerLines(plugin),
            onUnknown = {
                plugin.logger.warning(
                    "[Messages] No bundled translation for '$language' - falling back to English. " +
                        "Available: en, pt_BR, es, de, ru, pl, auto"
                )
            },
            onMissingBundled = { code ->
                plugin.logger.warning(
                    "[Messages] Bundled translation 'messages_$code.yml' could not be loaded - falling back to English."
                )
            }
        )
        bundle = next
        if (next.untouchedKeys.isNotEmpty() && (next.perPlayer || next.defaultLang != "en")) {
            plugin.logger.info(
                "[Messages] Using bundled language for untouched entries in messages.yml; edited lines still override it."
            )
        }
    }

    internal fun commentedOverrideTemplate(rawYaml: String): String {
        val normalized = rawYaml.replace("\r\n", "\n").replace("\r", "\n")
        return normalized.lines().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) line else "# $line"
        }
    }

    internal fun loadForTest(
        custom: FileConfiguration,
        defaults: FileConfiguration,
        bundled: Map<String, FileConfiguration>,
        language: String = "en",
        formerLines: Set<String> = emptySet(),
    ) {
        bundle = buildBundle(custom, defaults, bundled, language, formerLines)
    }

    private fun loadFormerLines(plugin: JavaPlugin): Set<String> =
        formerLinesCache ?: readFormerLines(plugin).also { formerLinesCache = it }

    private fun readFormerLines(plugin: JavaPlugin): Set<String> =
        plugin.getResource("former-messages.txt")?.bufferedReader(Charsets.UTF_8)?.useLines { lines ->
            lines.map { it.trim() }.filterTo(HashSet()) { it.isNotEmpty() && !it.startsWith("#") }
        } ?: emptySet()

    /** How former-messages.txt lists a line an older version shipped. */
    internal fun lineFingerprint(key: String, value: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest("$key\n$value".toByteArray(Charsets.UTF_8))
        return java.util.HexFormat.of().formatHex(digest, 0, 8)
    }

    private fun buildBundle(
        custom: FileConfiguration,
        defaults: FileConfiguration,
        bundled: Map<String, FileConfiguration>,
        language: String,
        formerLines: Set<String>,
        onUnknown: () -> Unit = {},
        onMissingBundled: (String) -> Unit = {},
    ): Bundle {
        val trimmed = language.trim().lowercase(Locale.ROOT)
        val perPlayer = trimmed == "auto"
        val defaultLang = when {
            perPlayer -> "en"
            trimmed.isEmpty() -> "en"
            else -> {
                val resolved = normalizeCode(trimmed)
                when {
                    resolved == null -> { onUnknown(); "en" }
                    resolved != "en" && resolved !in bundled -> { onMissingBundled(resolved); "en" }
                    else -> resolved
                }
            }
        }
        val enKeys = defaults.getKeys(true).filter { !defaults.isConfigurationSection(it) }
        val present = enKeys.filter { if (defaults.isList(it)) custom.isList(it) else hasScalarOverride(custom, it) }
        val untouched = present.filterTo(HashSet()) { k ->
            val value = if (defaults.isList(k)) custom.getStringList(k).joinToString("\n") else custom.getString(k).orEmpty()
            val current = if (defaults.isList(k)) defaults.getStringList(k).joinToString("\n") else defaults.getString(k)
            value == current || (formerLines.isNotEmpty() && lineFingerprint(k, value) in formerLines)
        }
        // Older versions wrote every line into the file. In a short file each line was put there on purpose.
        val writtenOut = untouched.size * 2 >= enKeys.size ||
            (untouched.size >= MIN_WRITTEN_OUT_LINES && untouched.size * 2 >= present.size)
        return Bundle(custom, defaults, bundled, defaultLang, perPlayer, if (writtenOut) untouched else emptySet())
    }

    private fun hasScalarOverride(cfg: FileConfiguration, key: String): Boolean =
        cfg.contains(key, true) && !cfg.isConfigurationSection(key) && !cfg.isList(key) && cfg.get(key) != null

    private fun loadResourceCached(plugin: JavaPlugin, name: String): FileConfiguration? {
        bundledResourceCache[name]?.let { return it }
        val loaded = loadResource(plugin, name) ?: return null
        bundledResourceCache.putIfAbsent(name, loaded)
        return bundledResourceCache[name] ?: loaded
    }

    private fun loadResource(plugin: JavaPlugin, name: String): FileConfiguration? =
        plugin.getResource(name)?.use { stream ->
            InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                try {
                    YamlConfiguration().apply { load(reader) }
                } catch (e: Exception) {
                    plugin.logger.warning("[Messages] Could not parse bundled resource '$name': ${e.message}")
                    null
                }
            }
        }

    fun normalizeCode(raw: String?): String? {
        val code = raw?.trim()?.lowercase(Locale.ROOT)?.replace('-', '_') ?: return null
        if (code.isEmpty()) return null
        if (code == "en" || code.startsWith("en_")) return "en"
        if (code in BUNDLED_LANGUAGES) return code
        if (code == "pt" || code.startsWith("pt_")) return "pt_br"
        val base = code.substringBefore('_')
        return if (base in BUNDLED_LANGUAGES) base else null
    }

    fun localeOf(sender: CommandSender?): String {
        val b = bundle
        if (!b.perPlayer || sender !is Player) return b.defaultLang
        val raw = runCatching {
            val locale = paperLocaleMethod?.invoke(sender) as? Locale
            locale?.toLanguageTag()
        }.getOrNull() ?: run {
            @Suppress("DEPRECATION")
            runCatching { sender.locale }.getOrNull()
        }
        return normalizeCode(raw) ?: b.defaultLang
    }

    fun javaLocaleFor(sender: CommandSender?): Locale = javaLocaleForCode(localeOf(sender))

    private fun javaLocaleForCode(code: String): Locale = when (code) {
        "pt_br" -> Locale.forLanguageTag("pt-BR")
        "es" -> Locale.forLanguageTag("es")
        "de" -> Locale.GERMAN
        "ru" -> Locale.forLanguageTag("ru")
        "pl" -> Locale.forLanguageTag("pl")
        else -> Locale.US
    }

    fun displayName(value: Any?, recipient: CommandSender? = null): String {
        val raw = (value as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return msgFor(recipient, "setup.ui.not-set")
        if (raw.trim().lowercase(Locale.ROOT) == "auto") {
            return msgFor(recipient, "setup.steps.language.options.auto")
        }
        return when (normalizeCode(raw)) {
            "en" -> "English"
            "pt_br" -> "Português"
            "es" -> "Español"
            "de" -> "Deutsch"
            "ru" -> "Русский"
            "pl" -> "Polski"
            else -> raw
        }
    }

    fun msg(key: String, vararg args: Pair<String, Any?>): String =
        formatForLocale(bundle.defaultLang, key, *args)

    fun msg(key: String, args: Map<String, String>): String =
        formatForLocale(bundle.defaultLang, key, args)

    fun msgFor(sender: CommandSender?, key: String, vararg args: Pair<String, Any?>): String =
        formatForLocale(localeOf(sender), key, *args)

    fun msgFor(sender: CommandSender?, key: String, args: Map<String, String>): String =
        formatForLocale(localeOf(sender), key, args)

    fun msgOrNull(sender: CommandSender?, key: String, vararg args: Pair<String, Any?>): String? {
        val b = bundle
        val raw = rawOrNull(b, key, localeOf(sender)) ?: return null
        return format(raw, args.asIterable())
    }

    fun list(key: String, vararg args: Pair<String, Any?>): List<String> =
        listForLocale(bundle.defaultLang, key, *args)

    fun listFor(sender: CommandSender?, key: String, vararg args: Pair<String, Any?>): List<String> =
        listForLocale(localeOf(sender), key, *args)

    fun formatForLocale(lang: String?, key: String, vararg args: Pair<String, Any?>): String {
        val b = bundle
        val code = normalizeCode(lang) ?: b.defaultLang
        val raw = rawOrNull(b, key, code) ?: key
        return format(raw, args.asIterable())
    }

    fun formatForLocale(lang: String?, key: String, args: Map<String, String>): String {
        val b = bundle
        val code = normalizeCode(lang) ?: b.defaultLang
        val raw = rawOrNull(b, key, code) ?: key
        return format(raw, args.entries.map { it.key to it.value })
    }

    private fun listForLocale(lang: String?, key: String, vararg args: Pair<String, Any?>): List<String> {
        val b = bundle
        val code = normalizeCode(lang) ?: b.defaultLang
        val lines = rawList(b, key, code)
        return lines.map { format(it, args.asIterable()) }
    }

    private fun rawOrNull(b: Bundle, key: String, lang: String): String? {
        val langConfig = if (lang == "en") null else b.bundled[lang]
        if (key !in b.untouchedKeys && hasScalarOverride(b.custom, key)) return b.custom.getString(key)
        return langConfig?.getString(key) ?: b.defaults.getString(key)
    }

    private fun rawList(b: Bundle, key: String, lang: String): List<String> {
        val langConfig = if (lang == "en") null else b.bundled[lang]
        if (key !in b.untouchedKeys && b.custom.isList(key)) return b.custom.getStringList(key)
        return when {
            langConfig?.isList(key) == true -> langConfig.getStringList(key)
            b.defaults.isList(key) -> b.defaults.getStringList(key)
            else -> emptyList()
        }
    }

    private fun format(template: String, args: Iterable<Pair<String, Any?>>): String {
        val colored = colorize(template)
        val map = LinkedHashMap<String, String>()
        for ((k, v) in args) map[k] = v?.toString() ?: ""
        if (map.isEmpty()) return colored
        return PLACEHOLDER.replace(colored) { m -> map[m.groupValues[1]] ?: m.value }
    }

    /** Supports legacy `&` codes and `&#RRGGBB` hex shorthand without deprecated ChatColor. */
    fun colorize(s: String): String {
        val withHex = if (s.contains("&#")) {
            HEX_COLOR.replace(s) { m ->
                buildString(14) {
                    append("§x")
                    for (ch in m.groupValues[1].lowercase(Locale.ROOT)) {
                        append('§').append(ch)
                    }
                }
            }
        } else s
        val chars = withHex.toCharArray()
        for (i in 0 until chars.size - 1) {
            if (chars[i] == '&' && chars[i + 1] in "0123456789AaBbCcDdEeFfKkLlMmNnOoRrXx") {
                chars[i] = '§'
                chars[i + 1] = chars[i + 1].lowercaseChar()
            }
        }
        return String(chars)
    }
}
