package com.esmpfun.antidupe.net

import java.util.logging.Logger

sealed class TagStripLoadResult {
    class Active(val adapter: TagStripAdapter) : TagStripLoadResult()
    class Degraded(val adapter: TagStripAdapter, val reasons: List<String>) : TagStripLoadResult()
    class Unsupported(val cause: Throwable) : TagStripLoadResult()
}

object TagStripAdapters {
    fun load(
        logger: Logger,
        serverVersion: String,
        namespace: String,
        keys: Collection<String>,
        stripAll: Boolean = false,
        whitelistNamespaces: Collection<String> = emptyList(),
    ): TagStripLoadResult = try {
        val stripper = ReflectiveTagStripper(logger, serverVersion, namespace, keys, stripAll, whitelistNamespaces)
        if (stripper.degradedReasons.isEmpty()) {
            TagStripLoadResult.Active(stripper)
        } else {
            TagStripLoadResult.Degraded(stripper, stripper.degradedReasons)
        }
    } catch (e: Throwable) {
        TagStripLoadResult.Unsupported(e)
    }
}
