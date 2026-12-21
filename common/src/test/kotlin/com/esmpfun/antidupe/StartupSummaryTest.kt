package com.esmpfun.antidupe

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StartupSummaryTest {

    @Test
    fun `healthy startup summary shows compact overview`() {
        val snapshot = StartupSummary.StartupSnapshot(
            trackingActive = true,
            platformName = "Paper",
            mcVersion = "26.3",
            javaVersion = "25",
            adapterVersions = "26.2 to 26.3",
            storageBackend = "SQLite",
            trackedMaterials = 32,
            signedMarks = true,
            signingKeyId = "a1b2",
            shadowMode = true,
            autoDelete = false,
            activeGuards = 10,
            totalGuards = 10,
            tagStripperStatus = "active",
            alertTargets = listOf("Discord")
        )
        assertFalse(snapshot.isDegraded)
        val lines = StartupSummary.formatLines(snapshot)
        assertTrue(lines[0] == "Status: HEALTHY")
        assertTrue(lines.any { it.contains("Paper 26.3") && it.contains("Java 25") })
        assertTrue(lines.any { it.contains("SQLite") && it.contains("32 items") && it.contains("a1b2") })
        assertTrue(lines.any { it.contains("Watch-only") && it.contains("10/10 guards active") })
        assertTrue(lines.any { it.contains("In-game + Discord") })
    }

    @Test
    fun `degraded summary highlights memory warning, shadow conflict, and reasons`() {
        val snapshot = StartupSummary.StartupSnapshot(
            trackingActive = true,
            platformName = "Spigot",
            mcVersion = "1.21.11",
            javaVersion = "21",
            adapterVersions = "1.21 to 26.1",
            storageBackend = "Memory",
            trackedMaterials = 16,
            signedMarks = false,
            signingKeyId = null,
            shadowMode = true,
            autoDelete = true,
            activeGuards = 8,
            totalGuards = 10,
            tagStripperStatus = "degraded",
            alertTargets = emptyList(),
            notes = listOf("allow-grindstone-overstacking enabled"),
            degradedReasons = listOf("sulfur cube inspection unavailable")
        )
        assertTrue(snapshot.isDegraded)
        val text = StartupSummary.formatLines(snapshot).joinToString("\n")
        assertTrue(text.contains("DEGRADED"))
        assertTrue(text.contains("tag hiding degraded"))
        assertTrue(text.contains("sulfur cube inspection unavailable"))
        assertTrue(text.contains("WARNING: records lost on restart"))
        assertTrue(text.contains("shadow_mode overrides auto_delete_dupes"))
        assertTrue(text.contains("In-game only"))
        assertTrue(text.contains("Notes: allow-grindstone-overstacking enabled"))
    }
}
