package com.esmpfun.antidupe.net

import org.bukkit.entity.Player

/** Runtime diagnostics for client-side tag concealment. */
data class TagStripStatus(
    val state: String,
    val strictMode: Boolean = false,
    val fastPathActive: Boolean = false,
    val componentFilterActive: Boolean = false,
    val blockEntityStrippingActive: Boolean = false,
    val injectedPlayers: Int = 0,
    val exemptPlayers: Int = 0,
    val creativePlayers: Int = 0,
    val packetsInspected: Long = 0L,
    val itemsStripped: Long = 0L,
    val blockEntityTagsStripped: Long = 0L,
    val fastPathSkips: Long = 0L,
    val failures: Long = 0L,
    val unknownItemPackets: Set<String> = emptySet(),
    val degradedReasons: List<String> = emptyList()
)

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

    /** Returns a lock-free snapshot of tag concealment health and counters. */
    fun status(): TagStripStatus = TagStripStatus(state = "active")

    /** Marks every active handler inactive during plugin shutdown or reload. */
    fun close() {}
}
