package com.esmpfun.antidupe

/**
 * Whether [name] can go into a console command as one plain word. Offline-mode servers and some
 * login plugins allow names with spaces or selectors, which would change what the command does.
 */
internal fun isSafeCommandName(name: String): Boolean =
    name.isNotEmpty() && name.none { it.isWhitespace() || it.isISOControl() || it in "@\"'\\/;[]{}" }
