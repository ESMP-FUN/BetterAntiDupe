package com.esmpfun.antidupe.net

import org.bukkit.entity.Player

/**
 * Pure Bukkit API seam for tag concealment, so the plugin core never links a version-specific class.
 */
interface TagStripAdapter {
    /** Safe to call twice. */
    fun inject(player: Player)

    /** Safe to call if never injected or already gone. */
    fun eject(player: Player)

    /** Updates whether [player] is allowed to view marks (`antidupe.tag.view`). Safe from any thread. */
    fun setExempt(player: Player, exempt: Boolean) {}

    /** Updates whether [player] is in Creative mode (pauses strict third-party stripping). */
    fun setCreative(player: Player, creative: Boolean) {}

    /** Marks every active handler inactive during plugin shutdown or reload. */
    fun close() {}
}
