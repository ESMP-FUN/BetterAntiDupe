package com.esmpfun.antidupe.setup

import org.bukkit.entity.Player

/** A way of showing the tour: Paper's Dialog screens or clickable chat. */
interface SetupTour {
    fun render(player: Player, index: Int, intro: Boolean = false)
    fun complete(player: Player)
}

/** Optional callback hook so `SetupCommand` never needs to link `SetupTourDialog` directly. */
internal interface FallbackCapableSetupTour : SetupTour {
    var onDialogFailure: ((Player, Int?, Boolean, Throwable) -> Unit)?
}
