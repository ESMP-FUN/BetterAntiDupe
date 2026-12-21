package com.esmpfun.antidupe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

class ShutdownInventoriesTest {
    @Test
    fun `both reading and closing wait for the player region`() {
        var task: Runnable? = null
        var accesses = 0
        ShutdownInventories.closeSafely({ false }, { true }, { task = it }, { accesses++ }, { throw it })
        assertEquals(0, accesses)
        assertNotNull(task).run()
        assertEquals(1, accesses)
    }

    @Test
    fun `disabled scheduler cannot fall back to an off-region close`() {
        var failures = 0
        ShutdownInventories.closeSafely({ false }, { false }, { error("scheduled") }, { error("inline") },
            { failures++ })
        assertEquals(1, failures)
    }

    @Test
    fun `one failed menu cannot stop remaining closes or cleanup`() {
        val results = mutableListOf<String>()
        for (i in 1..3) {
            ShutdownInventories.closeSafely({ i != 2 }, { true }, { it.run() }, {
                if (i < 3) error("read failed")
                results.add("closed")
            }, { results.add("failed") })
        }
        assertEquals(listOf("failed", "failed", "closed"), results)
    }

    @Test
    fun `beginShutdown runs before closing or scheduling player menus`() {
        val order = mutableListOf<String>()
        ShutdownInventories.closeSafely(
            ownsPlayer = { false },
            enabled = { true },
            schedule = { task ->
                order.add("schedule")
                task.run()
            },
            close = { order.add("close") },
            failed = { throw it },
            beforeClose = { order.add("beginShutdown") }
        )
        assertEquals(listOf("beginShutdown", "schedule", "close"), order)
    }
}
