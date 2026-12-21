package com.esmpfun.antidupe.update

import io.github.darkstarworks.pluginpulse.UpdateInfo
import io.github.darkstarworks.pluginpulse.source.SourceContext
import io.github.darkstarworks.pluginpulse.source.UpdateSource
import org.json.JSONObject

/**
 * Read-only update source for the public `https://api.esmp.fun/v2/releases` feed.
 * Always produces an [UpdateInfo] without a download URL so paid editions are never
 * downloaded or staged automatically.
 */
class EsmpReleasesSource(
    private val releasesUrl: String,
    private val productId: String,
    private val fallbackPageUrl: String
) : UpdateSource {

    override fun fetchLatest(ctx: SourceContext): UpdateInfo {
        val json = ctx.http().get(releasesUrl)
        return parse(json, productId, fallbackPageUrl)
    }

    override fun cacheKey(): String = "esmp-releases:$releasesUrl:$productId"

    override fun name(): String = "esmp-releases"

    internal companion object {
        const val UNLISTED_VERSION = "0.0.0"

        fun parse(json: String?, productId: String, fallbackPageUrl: String): UpdateInfo {
            val body = json?.trim().orEmpty()
            if (!body.startsWith("{")) {
                val kind = if (body.startsWith("<")) "an HTML page" else "something that isn't JSON"
                throw IllegalStateException("ESMP releases answered with $kind instead of a JSON object.")
            }
            val root = JSONObject(body)
            val releases = root.optJSONArray("releases")
                ?: throw IllegalStateException("ESMP releases response is missing 'releases' array.")

            for (i in 0 until releases.length()) {
                val entry = releases.optJSONObject(i) ?: continue
                if (!entry.optString("product").equals(productId, ignoreCase = true)) continue
                val version = if (entry.isNull("version")) "" else entry.optString("version", "").trim()
                if (version.isEmpty()) return unlistedPlaceholder(fallbackPageUrl)
                val notes = if (entry.isNull("notes")) "" else entry.optString("notes", "")
                val page = if (entry.isNull("page")) "" else entry.optString("page", "").trim()
                val rawReleasedAt = if (entry.isNull("released_at")) -1L else entry.optLong("released_at", -1L)
                val publishedEpochMs = when {
                    rawReleasedAt <= 0L -> -1L
                    rawReleasedAt < 100_000_000_000L -> rawReleasedAt * 1000L
                    else -> rawReleasedAt
                }
                return UpdateInfo(
                    version,
                    notes,
                    null,
                    null,
                    emptyMap(),
                    -1L,
                    true,
                    page.ifEmpty { fallbackPageUrl },
                    publishedEpochMs
                )
            }
            return unlistedPlaceholder(fallbackPageUrl)
        }

        private fun unlistedPlaceholder(fallbackPageUrl: String): UpdateInfo = UpdateInfo(
            UNLISTED_VERSION,
            "",
            null,
            null,
            emptyMap(),
            -1L,
            true,
            fallbackPageUrl,
            -1L
        )
    }
}
