package com.esmpfun.antidupe.ledger

import org.bukkit.entity.Player
import org.bukkit.event.Event
import org.bukkit.event.HandlerList

abstract class StubPlayerEvent(private val who: Player) : Event() {
    fun getPlayer(): Player = who
    override fun getHandlers(): HandlerList = HANDLERS
    companion object { private val HANDLERS = HandlerList() }
}
