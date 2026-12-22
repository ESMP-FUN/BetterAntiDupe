package com.esmpfun.antidupe.enforce

import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class QuarantineVaultTest {

    @Test
    fun `store, find, list, restore, and pruneExpired manage cases safely`(@TempDir tempDir: Path) {
        var now = 1_000_000L
        val logger = Logger.getAnonymousLogger()
        val vault = QuarantineVault(tempDir.toFile(), logger, clock = { now })
        val alice = UUID.randomUUID()
        val bob = UUID.randomUUID()

        val savedA = assertNotNull(
            vault.store(alice, "Alice", Material.DIAMOND_BLOCK, 8, "automatic, severity HIGH", emptyList<ItemStack>(), retentionDays = 2)
        )
        now += 1_000L
        val savedB = assertNotNull(
            vault.store(bob, "Bob", Material.BEACON, 1, "by hand, Admin", emptyList<ItemStack>(), retentionDays = 10)
        )

        assertEquals(2, vault.listRecent(limit = 10).size)
        assertEquals(listOf(savedA.caseId), vault.listForPlayer(alice).map { it.caseId })
        assertNotNull(vault.findCase("#${savedA.caseId.lowercase()}"))
        assertNull(vault.findCase("../etc/passwd"))

        assertTrue(vault.markRestored(savedA.caseId, "Admin"))
        assertFalse(vault.markRestored(savedA.caseId, "Someone"), "a case is restored once")
        val afterRestore = assertNotNull(vault.findCase(savedA.caseId))
        assertTrue(afterRestore.meta.isRestored)
        assertEquals("Admin", afterRestore.meta.restoredBy)
        assertFalse(vault.listRecent(includeRestored = false).any { it.caseId == savedA.caseId })

        now += 3L * 86_400_000L
        assertEquals(1, vault.pruneExpired(now))
        assertNull(vault.findCase(savedA.caseId))
        assertNotNull(vault.findCase(savedB.caseId))
    }
}
