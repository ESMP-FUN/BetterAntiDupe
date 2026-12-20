package com.esmpfun.antidupe.ledger

import org.bukkit.Location
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WitnessManagerTest {

    private val player: UUID = UUID.fromString("00000000-0000-0000-0000-000000000021")

    @Test
    fun `solo play on a small server never triggers suspicious pattern alerts`() {
        val manager = WitnessManager(plugin = null, onlinePlayerCount = { 4 })
        repeat(25) { manager.recordForTest(player, TrustLevel.SOLO) }
        assertFalse(manager.hasSuspiciousPattern(player).suspicious)
    }

    @Test
    fun `high solo ratio triggers on a busy server`() {
        val manager = WitnessManager(plugin = null, onlinePlayerCount = { 10 })
        repeat(9) { manager.recordForTest(player, TrustLevel.SOLO) }
        manager.recordForTest(player, TrustLevel.CORROBORATED)
        assertTrue(manager.hasSuspiciousPattern(player).suspicious)
    }

    @Test
    fun `sustained solo burst triggers on a busy server`() {
        val manager = WitnessManager(plugin = null, onlinePlayerCount = { 5 })
        repeat(20) { manager.recordForTest(player, TrustLevel.SOLO) }
        assertTrue(manager.hasSuspiciousPattern(player).suspicious)
    }

    @Test
    fun `witnessed actions on a busy server stay clean`() {
        val manager = WitnessManager(plugin = null, onlinePlayerCount = { 10 })
        repeat(10) { manager.recordForTest(player, TrustLevel.VERIFIED) }
        assertFalse(manager.hasSuspiciousPattern(player).suspicious)
    }

    @Test
    fun `nearby player queries exclude box corners and include the radius boundary`() {
        val manager = WitnessManager(plugin = null, witnessRadius = 48.0)
        val origin = Location(null, 0.0, 64.0, 0.0)
        assertTrue(manager.withinRadius(origin, Location(null, 48.0, 64.0, 0.0)))
        assertFalse(manager.withinRadius(origin, Location(null, 40.0, 64.0, 40.0)))
        assertFalse(manager.withinRadius(origin, Location(null, 0.0, 113.0, 0.0)))
    }
}
