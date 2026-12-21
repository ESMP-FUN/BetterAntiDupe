package com.esmpfun.antidupe.platform

import org.bukkit.Location
import org.bukkit.entity.Entity
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.lang.reflect.Proxy
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlatformSchedulerTest {

    private fun fakePlugin(enabled: () -> Boolean): Plugin = Proxy.newProxyInstance(
        Plugin::class.java.classLoader,
        arrayOf(Plugin::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "isEnabled" -> enabled()
            "getLogger" -> Logger.getLogger("test-scheduler")
            else -> null
        }
    } as Plugin

    private fun fakePlayer(online: Boolean): Player = Proxy.newProxyInstance(
        Player::class.java.classLoader,
        arrayOf(Player::class.java)
    ) { _, method, _ ->
        when (method.name) {
            "isOnline" -> online
            "isValid" -> online
            else -> null
        }
    } as Player

    private class FakeBackend(
        override val isFolia: Boolean = true,
        override val platformName: String = if (isFolia) "Folia" else "Paper",
        var ownsMain: Boolean = false,
        var ownsEnt: Boolean = false,
        var ownsLoc: Boolean = false,
        var retiredImmediately: Boolean = false
    ) : PlatformScheduler.Backend {
        var lastEntityDelay: Long? = null
        var lastLocationDelay: Long? = null
        var scheduledMain = 0
        var scheduledAsync = 0
        var scheduledEntity = 0
        var scheduledLocation = 0
        var throwFromEntity: RuntimeException? = null

        override fun ownsMainThread(): Boolean = ownsMain
        override fun ownsEntity(entity: Entity): Boolean = ownsEnt
        override fun ownsLocation(location: Location): Boolean = ownsLoc
        override fun scheduleMain(plugin: Plugin, task: Runnable) { scheduledMain++ }
        override fun scheduleEntity(plugin: Plugin, entity: Entity, task: Runnable, onRetired: Runnable?): Boolean {
            throwFromEntity?.let { throw it }
            scheduledEntity++
            return !retiredImmediately
        }
        override fun scheduleEntityLater(plugin: Plugin, entity: Entity, delayTicks: Long, task: Runnable, onRetired: Runnable?): Boolean {
            lastEntityDelay = delayTicks
            return !retiredImmediately
        }
        override fun scheduleLocation(plugin: Plugin, location: Location, task: Runnable) { scheduledLocation++ }
        override fun scheduleLocationLater(plugin: Plugin, location: Location, delayTicks: Long, task: Runnable) {
            lastLocationDelay = delayTicks
        }
        override fun scheduleAsync(plugin: Plugin, task: Runnable) { scheduledAsync++ }
    }

    @Test
    fun `clamps non-positive delays to one tick`() {
        val backend = FakeBackend()
        val scheduler = PlatformScheduler(fakePlugin { true }, backend, Logger.getLogger("test"))
        val player = fakePlayer(true)
        val loc = Location(null, 0.0, 0.0, 0.0)

        scheduler.runForEntityLater(player, 0L, Runnable {})
        assertEquals(1L, backend.lastEntityDelay)
        scheduler.runForEntityLater(player, -5L, Runnable {})
        assertEquals(1L, backend.lastEntityDelay)

        scheduler.runAtLocationLater(loc, 0L, Runnable {})
        assertEquals(1L, backend.lastLocationDelay)
        scheduler.runAtLocationLater(loc, -3L, Runnable {})
        assertEquals(1L, backend.lastLocationDelay)
    }

    @Test
    fun `onRetired runs outside backend failure handling and propagates exceptions`() {
        val backend = FakeBackend(retiredImmediately = true)
        val scheduler = PlatformScheduler(fakePlugin { true }, backend, Logger.getLogger("test"))
        val player = fakePlayer(false)

        var retired = false
        scheduler.runForEntity(player, Runnable { error("should not run") }, Runnable { retired = true })
        assertTrue(retired)

        assertFailsWith<IllegalStateException> {
            scheduler.runForEntity(player, Runnable {}, Runnable { throw IllegalStateException("from retired") })
        }

        assertFailsWith<IllegalStateException> {
            scheduler.runForEntityLater(player, 2L, Runnable { throw IllegalStateException("from delayed retired") })
        }
    }

    @Test
    fun `disabled plugin only runs tasks inline on owning thread`() {
        val backend = FakeBackend(ownsMain = false, ownsEnt = false, ownsLoc = false)
        val scheduler = PlatformScheduler(fakePlugin { false }, backend, Logger.getLogger("test"))
        val player = fakePlayer(true)
        val loc = Location(null, 0.0, 0.0, 0.0)

        var ran = 0
        var retired = 0
        scheduler.runMain(Runnable { ran++ })
        scheduler.runAtLocation(loc, Runnable { ran++ })
        scheduler.runAtLocationLater(loc, 1L, Runnable { ran++ })
        scheduler.runAsync(Runnable { ran++ })
        scheduler.runForEntity(player, Runnable { ran++ }, Runnable { retired++ })
        scheduler.runForEntityLater(player, 1L, Runnable { ran++ })
        assertEquals(0, ran)
        assertEquals(1, retired)

        // Distinct onRetired callback still runs off-thread when plugin is disabled.
        var distinctRetired = 0
        scheduler.runForEntityLater(player, 1L, Runnable { ran++ }, Runnable { distinctRetired++ })
        assertEquals(0, ran)
        assertEquals(1, distinctRetired)

        // Now simulate owning thread.
        backend.ownsMain = true
        backend.ownsEnt = true
        backend.ownsLoc = true
        scheduler.runMain(Runnable { ran++ })
        scheduler.runAtLocation(loc, Runnable { ran++ })
        scheduler.runAtLocationLater(loc, 1L, Runnable { ran++ })
        scheduler.runForEntity(player, Runnable { ran++ }, Runnable { retired++ })
        scheduler.runForEntityLater(player, 1L, Runnable { ran++ })
        // runAsync still drops when disabled even on owning thread.
        scheduler.runAsync(Runnable { ran++ })
        assertEquals(5, ran)
        assertEquals(1, retired)
    }

    @Test
    fun `disabled plugin on owning thread runs onRetired for offline player`() {
        val backend = FakeBackend(ownsEnt = true)
        val scheduler = PlatformScheduler(fakePlugin { false }, backend, Logger.getLogger("test"))
        val offline = fakePlayer(false)

        var ran = false
        var retired = false
        scheduler.runForEntity(offline, Runnable { ran = true }, Runnable { retired = true })
        assertFalse(ran)
        assertTrue(retired)
    }
}
