package com.esmpfun.antidupe

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ServerConfigAuditorTest {

    private val allGuards = ServerConfigAuditor.GuardFlags(
        rail = true,
        carpet = true,
        gravity = true,
        tnt = true,
        stringDuper = true
    )

    @Test
    fun `audits paper global and world defaults settings`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val cfgDir = File(root, "config").apply { mkdirs() }
        File(cfgDir, "paper-global.yml").writeText(
            """
            unsupported-settings:
              allow-piston-duplication: true
              allow-unsafe-end-portal-teleportation: true
              skip-tripwire-hook-placement-validation: true
              allow-grindstone-overstacking: true
            proxies:
              velocity:
                enabled: false
              bungee-cord:
                online-mode: false
            """.trimIndent()
        )
        File(cfgDir, "paper-world-defaults.yml").writeText(
            """
            fixes:
              split-overstacked-loot: false
              fix-items-merging-through-walls: false
            """.trimIndent()
        )

        val result = ServerConfigAuditor.audit(
            serverRoot = root,
            platform = ServerConfigAuditor.ServerPlatform.PAPER,
            onlineMode = false,
            guards = allGuards.copy(tnt = false)
        )
        assertTrue(result.pistonDuping)
        assertTrue(result.warnLines.any { it.contains("allow-piston-duplication") })
        assertTrue(result.warnLines.any { it.contains("skip-tripwire-hook-placement-validation") })
        assertTrue(result.warnLines.any { it.contains("allow-grindstone-overstacking") })
        assertTrue(result.infoLines.any { it.contains("allow-unsafe-end-portal-teleportation") })
        assertTrue(result.infoLines.any { it.contains("offline mode") })
        assertTrue(result.infoLines.any { it.contains("split-overstacked-loot") })
        assertTrue(result.infoLines.any { it.contains("fix-items-merging-through-walls") })
        assertTrue(result.statusWarnings.any { it.contains("allow-grindstone-overstacking") })
    }

    @Test
    fun `detects purpur and folia and handles missing paper config`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        File(root, "purpur.yml").writeText("settings: {}\n")
        assertEquals(
            ServerConfigAuditor.ServerPlatform.FOLIA,
            ServerConfigAuditor.detectPlatform(isFolia = true, isPurpur = true, isPaper = true, serverRoot = root)
        )
        assertEquals(
            ServerConfigAuditor.ServerPlatform.PURPUR,
            ServerConfigAuditor.detectPlatform(isFolia = false, isPurpur = false, isPaper = true, serverRoot = root)
        )
        assertEquals(
            ServerConfigAuditor.ServerPlatform.SPIGOT,
            ServerConfigAuditor.detectPlatform(isFolia = false, isPurpur = false, isPaper = false, serverRoot = File(root, "empty"))
        )

        val missing = ServerConfigAuditor.audit(
            serverRoot = root,
            platform = ServerConfigAuditor.ServerPlatform.PAPER,
            onlineMode = true,
            guards = allGuards
        )
        assertFalse(missing.pistonDuping)
        assertTrue(missing.infoLines.any { it.contains("custom Paper config directory") })
    }

    @Test
    fun `spigot reports enabled and disabled guards clearly`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val ok = ServerConfigAuditor.audit(
            serverRoot = root,
            platform = ServerConfigAuditor.ServerPlatform.SPIGOT,
            onlineMode = true,
            guards = allGuards
        )
        assertTrue(ok.pistonDuping)
        assertTrue(ok.warnLines.isEmpty())
        assertTrue(ok.infoLines.any { it.contains("Spigot") })

        val weak = ServerConfigAuditor.audit(
            serverRoot = root,
            platform = ServerConfigAuditor.ServerPlatform.SPIGOT,
            onlineMode = true,
            guards = allGuards.copy(rail = false, tnt = false)
        )
        assertTrue(weak.warnLines.any { it.contains("rail") && it.contains("TNT") })
        assertTrue(weak.statusWarnings.isNotEmpty())
    }

    @Test
    fun `resolveServerRoot climbs out of plugins folder`(@TempDir tempDir: Path) {
        val root = tempDir.toFile()
        val dataFolder = File(root, "plugins/BetterAntiDupe").apply { mkdirs() }
        assertEquals(root.canonicalFile, ServerConfigAuditor.resolveServerRoot(dataFolder).canonicalFile)
    }
}
