package com.badbones69.crazycrates.paper.api.events

import com.esmpfun.antidupe.ledger.StubPlayerEvent
import org.bukkit.entity.Player

/** Stands in for the real plugin event, which is looked up by name. */
class PlayerPrizeEvent(player: Player) : StubPlayerEvent(player)
