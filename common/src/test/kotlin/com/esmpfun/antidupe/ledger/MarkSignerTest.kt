package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.runBlocking
import org.bukkit.Material
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MarkSignerTest {

    private val alice: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000a")
    private val bob: UUID = UUID.fromString("00000000-0000-0000-0000-00000000000b")
    private val logger = Logger.getAnonymousLogger()

    @Test
    fun `a signature verifies for its owner only`() {
        val signer = MarkSigner(listOf(MarkSigner.newSecret()))
        val sig = signer.sign(alice)
        assertEquals(MarkSigner.Verdict.VALID, signer.verify(alice, sig))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(bob, sig))
    }

    @Test
    fun `the same owner always gets the same signature, so stacks still merge`() {
        val secret = MarkSigner.newSecret()
        val signer = MarkSigner(listOf(secret))
        assertEquals(signer.sign(alice), signer.sign(alice))
        assertEquals(signer.sign(alice), MarkSigner(listOf(secret)).sign(alice))
    }

    @Test
    fun `made up and tampered signatures do not verify`() {
        val signer = MarkSigner(listOf(MarkSigner.newSecret()))
        val sig = signer.sign(alice)
        val tampered = sig.dropLast(1) + if (sig.last() == 'A') 'B' else 'A'
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, tampered))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, "nonsense"))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, ":"))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, "${signer.currentKeyId}:"))
    }

    @Test
    fun `another server's key is told apart from a fake`() {
        val ours = MarkSigner(listOf(MarkSigner.newSecret()))
        val theirs = MarkSigner(listOf(MarkSigner.newSecret()))
        assertEquals(MarkSigner.Verdict.OTHER_KEY, ours.verify(alice, theirs.sign(alice)))
    }

    @Test
    fun `a hand-written signature counts as fake, not as another server's`() {
        val ours = MarkSigner(listOf(MarkSigner.newSecret()))
        for (sig in listOf("zz:abc", "ffff:short", "FFFF:AAAAAAAAAAAAAAAA", "abcd:AAAAAAAAAAAAAAA!", "abcde:AAAAAAAAAAAAAAAA")) {
            assertEquals(MarkSigner.Verdict.FORGED, ours.verify(alice, sig), sig)
        }
    }

    @Test
    fun `an older key still verifies but counts as outdated`() {
        val old = MarkSigner.newSecret()
        val oldSig = MarkSigner(listOf(old)).sign(alice)
        val rotated = MarkSigner(listOf(MarkSigner.newSecret(), old))
        assertEquals(MarkSigner.Verdict.VALID, rotated.verify(alice, oldSig))
        assertTrue(rotated.isOutdated(oldSig))
        assertFalse(rotated.isOutdated(rotated.sign(alice)))
    }

    @Test
    fun `the key file keeps every key and the decision about old marks`() {
        val dir = Files.createTempDirectory("marks").toFile()
        val file = MarkKeyFile(File(dir, "mark-signing.key"))
        val keys = listOf(MarkSigner.newSecret(), MarkSigner.newSecret())
        file.save(MarkKeyFile.Contents(keys, MarkKeyFile.LegacyMarks.IGNORE, "2026-10-13T00:00:00Z"))
        val loaded = file.load()!!
        assertEquals(2, loaded.keys.size)
        assertTrue(loaded.keys[0].contentEquals(keys[0]))
        assertTrue(loaded.keys[1].contentEquals(keys[1]))
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, loaded.legacyMarks)
        assertFalse(File(dir, "mark-signing.key").readText().contains("legacy-marks=ACCEPT"))
    }

    @Test
    fun `a new server does not trust unsigned marks, an existing one does`() = runBlocking {
        val fresh = MarkKeyring.load(Files.createTempDirectory("fresh").toFile(), MemoryLedgerStorage(logger), logger)
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, fresh.legacyMarks)
        assertTrue(fresh.created)

        val storage = MemoryLedgerStorage(logger)
        storage.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val upgraded = MarkKeyring.load(Files.createTempDirectory("upgraded").toFile(), storage, logger)
        assertEquals(MarkKeyFile.LegacyMarks.ACCEPT, upgraded.legacyMarks)
    }

    @Test
    fun `a restart keeps the same key`() = runBlocking {
        val dir = Files.createTempDirectory("restart").toFile()
        val first = MarkKeyring.load(dir, MemoryLedgerStorage(logger), logger)
        val second = MarkKeyring.load(dir, MemoryLedgerStorage(logger), logger)
        assertEquals(first.signer.currentKeyId, second.signer.currentKeyId)
        assertFalse(second.created)
        assertEquals(MarkSigner.Verdict.VALID, second.signer.verify(alice, first.signer.sign(alice)))
    }

    @Test
    fun `an unreadable key file is kept aside, not overwritten`() = runBlocking {
        val dir = Files.createTempDirectory("broken").toFile()
        File(dir, "mark-signing.key").writeText("key=not base64 at all!\n")
        MarkKeyring.load(dir, MemoryLedgerStorage(logger), logger)
        assertTrue(dir.listFiles()!!.any { it.name.startsWith("mark-signing.key.unreadable-") })
        assertTrue(MarkKeyFile(File(dir, "mark-signing.key")).load() != null)
    }

    @Test
    fun `servers on one shared database end up with the same key`() = runBlocking {
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        val a = MarkKeyring.load(Files.createTempDirectory("a").toFile(), MemoryLedgerStorage(logger, shared), logger)
        val bDir = Files.createTempDirectory("b").toFile()
        val b = MarkKeyring.load(bDir, MemoryLedgerStorage(logger, shared), logger)
        assertEquals(a.signer.currentKeyId, b.signer.currentKeyId)
        assertTrue(b.adopted)
        assertEquals(MarkSigner.Verdict.VALID, b.signer.verify(alice, a.signer.sign(alice)))
        // B's own first key never signed anything, so it is not kept.
        assertEquals(1, MarkKeyFile(File(bDir, "mark-signing.key")).load()!!.keys.size)
    }

    @Test
    fun `material-bound signatures verify only for the matching owner and material`() {
        val signer = MarkSigner(listOf(MarkSigner.newSecret()))
        val sig = signer.sign(alice, Material.DIAMOND_BLOCK)
        assertEquals(MarkSigner.Verdict.VALID, signer.verify(alice, Material.DIAMOND_BLOCK, sig))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, Material.NETHERITE_INGOT, sig))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(bob, Material.DIAMOND_BLOCK, sig))
        assertFalse(signer.isOutdatedMaterialBound(sig))
    }

    @Test
    fun `legacy signatures verify during migration and are marked outdated for upgrade`() {
        val secret = MarkSigner.newSecret()
        val signer = MarkSigner(listOf(secret))
        val legacySig = signer.sign(alice)
        assertEquals(MarkSigner.Verdict.VALID, signer.verify(alice, Material.DIAMOND_BLOCK, legacySig))
        assertTrue(signer.isOutdatedMaterialBound(legacySig))

        val other = MarkSigner(listOf(MarkSigner.newSecret()))
        val otherV2 = other.sign(alice, Material.DIAMOND_BLOCK)
        assertEquals(MarkSigner.Verdict.OTHER_KEY, signer.verify(alice, Material.DIAMOND_BLOCK, otherV2))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, Material.DIAMOND_BLOCK, "abcd:3:AAAAAAAAAAAAAAAA"))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, Material.DIAMOND_BLOCK, "abcd:2:short"))
        assertEquals(MarkSigner.Verdict.FORGED, signer.verify(alice, Material.DIAMOND_BLOCK, "zz:2:AAAAAAAAAAAAAAAA"))
    }

    @Test
    fun `acceptV1 false rejects legacy v1 signatures and fresh servers default it off`() = runBlocking {
        val secret = MarkSigner.newSecret()
        val v1Sig = MarkSigner(listOf(secret)).sign(alice)
        val strict = MarkSigner(listOf(secret), acceptV1 = false)
        // Not trusted, but a mark this server really made is not a fake one.
        assertEquals(MarkSigner.Verdict.RETIRED_KEY, strict.verify(alice, Material.DIAMOND_BLOCK, v1Sig))
        assertEquals(MarkSigner.Verdict.FORGED, strict.verify(bob, Material.DIAMOND_BLOCK, v1Sig))
        val otherServer = MarkSigner(listOf(MarkSigner.newSecret())).sign(alice)
        assertEquals(MarkSigner.Verdict.OTHER_KEY, strict.verify(alice, Material.DIAMOND_BLOCK, otherServer))
        assertFalse(strict.hasMatchingKeyId(v1Sig))

        val fresh = MarkKeyring.load(Files.createTempDirectory("fresh-v1").toFile(), MemoryLedgerStorage(logger), logger)
        assertFalse(fresh.signer.acceptV1)

        val storage = MemoryLedgerStorage(logger)
        storage.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val upgraded = MarkKeyring.load(Files.createTempDirectory("upgraded-v1").toFile(), storage, logger)
        assertTrue(upgraded.signer.acceptV1)
    }

    @Test
    fun `colliding key IDs are all checked during verification`() {
        val first = MarkSigner.newSecret()
        val targetId = MarkSigner.idOf(first)
        var second: ByteArray
        var tries = 0
        do {
            second = ByteArray(32)
            second[0] = (tries and 0xFF).toByte()
            second[1] = ((tries ushr 8) and 0xFF).toByte()
            second[2] = ((tries ushr 16) and 0xFF).toByte()
            tries++
        } while (MarkSigner.idOf(second) != targetId || second.contentEquals(first))

        val sigFirstV1 = MarkSigner(listOf(first)).sign(alice)
        val sigFirstV2 = MarkSigner(listOf(first)).sign(alice, Material.DIAMOND_BLOCK)
        val sigSecondV2 = MarkSigner(listOf(second)).sign(alice, Material.DIAMOND_BLOCK)
        val combined = MarkSigner(listOf(second, first))

        assertEquals(MarkSigner.Verdict.VALID, combined.verify(alice, sigFirstV1))
        assertEquals(MarkSigner.Verdict.VALID, combined.verify(alice, Material.DIAMOND_BLOCK, sigFirstV2))
        assertEquals(MarkSigner.Verdict.VALID, combined.verify(alice, Material.DIAMOND_BLOCK, sigSecondV2))
    }

    @Test
    fun `unknown key IDs become forged when configured for standalone mode`() {
        val ours = MarkSigner(listOf(MarkSigner.newSecret()), flagUnknownKeysAsForged = true)
        val theirs = MarkSigner(listOf(MarkSigner.newSecret()))
        assertEquals(MarkSigner.Verdict.FORGED, ours.verify(alice, theirs.sign(alice, Material.DIAMOND_BLOCK)))
        assertEquals(MarkSigner.Verdict.FORGED, ours.verify(alice, Material.DIAMOND_BLOCK, theirs.sign(alice, Material.DIAMOND_BLOCK)))
        assertFalse(ours.hasMatchingKeyId(theirs.sign(alice, Material.DIAMOND_BLOCK)))
    }

    @Test
    fun `short secrets are rejected and input arrays are defensively copied`() {
        var failed = false
        try {
            MarkSigner(listOf(ByteArray(8)))
        } catch (_: IllegalArgumentException) {
            failed = true
        }
        assertTrue(failed)

        val secret = MarkSigner.newSecret()
        val signer = MarkSigner(listOf(secret))
        val before = signer.sign(alice, Material.DIAMOND_BLOCK)
        secret.fill(0)
        assertEquals(before, signer.sign(alice, Material.DIAMOND_BLOCK))
        assertEquals(MarkSigner.Verdict.VALID, signer.verify(alice, Material.DIAMOND_BLOCK, before))
    }

    @Test
    fun `key file keeps key active over previous, fails closed on typos, and leaves no temp files`() {
        val dir = Files.createTempDirectory("keyfile-order").toFile()
        val f = File(dir, "mark-signing.key")
        val primary = MarkSigner.newSecret()
        val previous = MarkSigner.newSecret()
        val enc = java.util.Base64.getEncoder()

        f.writeText(
            """
            previous=${enc.encodeToString(previous)}
            key=${enc.encodeToString(primary)}
            legacy-marks=IGNROE
            v1-marks=BOGUS
            """.trimIndent() + "\n"
        )
        val loaded = MarkKeyFile(f).load()!!
        assertTrue(loaded.keys[0].contentEquals(primary))
        assertTrue(loaded.keys[1].contentEquals(previous))
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, loaded.legacyMarks)
        assertFalse(loaded.acceptV1)

        // Corrupt primary must NOT promote previous.
        f.writeText(
            """
            key=not-valid-base64!
            previous=${enc.encodeToString(previous)}
            """.trimIndent() + "\n"
        )
        assertEquals(null, MarkKeyFile(f).load())

        // Save leaves no temp files and sets owner-only permissions on POSIX.
        val out = File(dir, "saved.key")
        val keyFile = MarkKeyFile(out)
        keyFile.save(MarkKeyFile.Contents(listOf(primary, previous), MarkKeyFile.LegacyMarks.IGNORE, "2026-12-21T00:00:00Z", acceptV1 = false))
        assertFalse(dir.listFiles()!!.any { it.name.endsWith(".tmp") })
        val reloaded = keyFile.load()!!
        assertFalse(reloaded.acceptV1)
        runCatching {
            val perms = Files.getPosixFilePermissions(out.toPath())
            assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(perms))
        }
    }

    @Test
    fun `v2 rotation, tampered MAC, extra colons and concurrent verification work cleanly`() {
        val old = MarkSigner.newSecret()
        val oldV2 = MarkSigner(listOf(old)).sign(alice, Material.DIAMOND_BLOCK)
        val rotated = MarkSigner(listOf(MarkSigner.newSecret(), old))
        assertEquals(MarkSigner.Verdict.VALID, rotated.verify(alice, Material.DIAMOND_BLOCK, oldV2))
        assertTrue(rotated.isOutdatedMaterialBound(oldV2))
        val freshV2 = rotated.sign(alice, Material.DIAMOND_BLOCK)
        assertFalse(rotated.isOutdatedMaterialBound(freshV2))

        val flipped = freshV2.dropLast(1) + if (freshV2.last() == 'A') 'B' else 'A'
        assertEquals(MarkSigner.Verdict.FORGED, rotated.verify(alice, Material.DIAMOND_BLOCK, flipped))
        assertEquals(MarkSigner.Verdict.FORGED, rotated.verify(alice, Material.DIAMOND_BLOCK, "$freshV2:extra"))

        val threads = (1..4).map { t ->
            Thread {
                for (i in 0 until 250) {
                    val u = UUID(0L, (t * 1000 + i).toLong())
                    val sig = rotated.sign(u, Material.DIAMOND_BLOCK)
                    assertEquals(MarkSigner.Verdict.VALID, rotated.verify(u, Material.DIAMOND_BLOCK, sig))
                    assertEquals(MarkSigner.Verdict.FORGED, rotated.verify(u, Material.DIAMOND_BLOCK, "${rotated.currentKeyId}:2:AAAAAAAAAAAAAAAA"))
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
    }

    @Test
    fun `key file and keyring emit line-numbered, permission and shared-key warnings`() = runBlocking {
        val messages = mutableListOf<String>()
        val capture = object : Logger("mark-warn-test", null) {
            init {
                useParentHandlers = false
                level = java.util.logging.Level.ALL
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) { messages += record.message }
                    override fun flush() {}
                    override fun close() {}
                })
            }
        }
        val dir = Files.createTempDirectory("keyfile-warn").toFile()
        val f = File(dir, "mark-signing.key")
        val shortEnc = java.util.Base64.getEncoder().encodeToString(ByteArray(8))
        f.writeText(
            """
            # comment
            key=not-base64!
            previous=$shortEnc
            legacy-marks=MAYBE
            v1-marks=NOPE
            """.trimIndent() + "\n"
        )
        runCatching {
            Files.setPosixFilePermissions(f.toPath(), java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"))
        }
        assertEquals(null, MarkKeyFile(f).load(capture))
        assertTrue(messages.any { it.contains("Line 2") && it.contains("not valid Base64") })
        assertTrue(messages.any { it.contains("Line 3") && it.contains("too short") })
        assertTrue(messages.any { it.contains("Line 4") && it.contains("legacy-marks='MAYBE'") })
        assertTrue(messages.any { it.contains("Line 5") && it.contains("v1-marks='NOPE'") })
        assertTrue(messages.any { it.contains("missing a valid active 'key=' entry") })
        val isPosix = runCatching { Files.getPosixFilePermissions(f.toPath()) }.isSuccess
        if (isPosix) {
            assertTrue(messages.any { it.contains("chmod 600") })
        }

        val sharedMessages = mutableListOf<String>()
        val sharedCapture = object : Logger("shared-warn-test", null) {
            init {
                useParentHandlers = false
                level = java.util.logging.Level.ALL
                addHandler(object : java.util.logging.Handler() {
                    override fun publish(record: java.util.logging.LogRecord) { sharedMessages += record.message }
                    override fun flush() {}
                    override fun close() {}
                })
            }
        }
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        shared["mark-signing-key"] = "bad!!!"
        MarkKeyring.load(Files.createTempDirectory("shared-bad").toFile(), MemoryLedgerStorage(sharedCapture, shared), sharedCapture)
        assertTrue(sharedMessages.any { it.contains("'mark-signing-key'") && it.contains("not valid Base64") })
    }

    @Test
    fun `rotate, retire, grace auto-retirement, RETIRED_KEY and multi-key sync work cleanly`() = runBlocking {
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        val dirA = Files.createTempDirectory("rotate-a").toFile()
        val dirB = Files.createTempDirectory("rotate-b").toFile()
        val storageA = MemoryLedgerStorage(logger, shared)
        val storageB = MemoryLedgerStorage(logger, shared)

        val initial = MarkKeyring.load(dirA, storageA, logger)
        val oldKeyId = initial.signer.currentKeyId
        val oldSig = initial.signer.sign(alice, Material.DIAMOND_BLOCK)

        val rotated = MarkKeyring.rotate(dirA, storageA, logger)
        assertTrue(rotated.newKeyId != oldKeyId)
        assertEquals(MarkSigner.Verdict.VALID, rotated.signer.verify(alice, Material.DIAMOND_BLOCK, oldSig))

        // Server B loads from shared JSON keyring and recognizes both new and previous keys.
        val serverB = MarkKeyring.load(dirB, storageB, logger)
        assertEquals(rotated.newKeyId, serverB.signer.currentKeyId)
        assertEquals(MarkSigner.Verdict.VALID, serverB.signer.verify(alice, Material.DIAMOND_BLOCK, oldSig))

        // Cannot retire active key; retiring previous marks it RETIRED_KEY.
        assertTrue(MarkKeyring.retire(dirA, storageA, logger, rotated.newKeyId) is MarkKeyring.RetireResult.Rejected)
        val retired = MarkKeyring.retire(dirA, storageA, logger, oldKeyId) as MarkKeyring.RetireResult.Retired
        assertEquals(MarkSigner.Verdict.RETIRED_KEY, retired.signer.verify(alice, Material.DIAMOND_BLOCK, oldSig))

        // Grace-period auto-retirement retires keys added before cutoff.
        val graceContents = MarkKeyFile.Contents(
            keys = listOf(MarkSigner.newSecret(), MarkSigner.newSecret()),
            legacyMarks = MarkKeyFile.LegacyMarks.IGNORE,
            created = "",
            previousAddedAt = emptyMap()
        )
        val prevId = MarkSigner.idOf(graceContents.keys[1])
        val aged = MarkKeyFile.Contents(
            keys = graceContents.keys,
            legacyMarks = graceContents.legacyMarks,
            created = graceContents.created,
            previousAddedAt = mapOf(prevId to "2020-01-01T00:00:00Z")
        )
        val (afterGrace, retiredNow) = MarkKeyring.applyGraceRetirement(aged, graceDays = 7)
        assertEquals(listOf(prevId), retiredNow)
        assertTrue(prevId in afterGrace.retiredKeyIds)

        // Readiness guidance highlights clean migration and unknown keys.
        val cleanDiag = OwnershipManager.MarkDiagnostics(0, 0, 0, 0, 0, 0, 0, 0, 0, emptyMap(), trustsUnsigned = true, acceptsV1 = true)
        assertTrue(OwnershipManager.evaluateReadinessGuidance(cleanDiag).any { it.contains("safe to tighten") })
        val unknownDiag = OwnershipManager.MarkDiagnostics(0, 0, 0, 0, 0, 0, 0, 2, 1, mapOf("abcd" to 2L), trustsUnsigned = false, acceptsV1 = false)
        val hints = OwnershipManager.evaluateReadinessGuidance(unknownDiag)
        assertTrue(hints.any { it.contains("abcd") })
        assertTrue(hints.any { it.contains("retired key") })
    }

    @Test
    fun `a server joining a network follows its rules for marks from before signing`() = runBlocking {
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        val dirA = Files.createTempDirectory("policy-a").toFile()
        MarkKeyring.load(dirA, MemoryLedgerStorage(logger, shared), logger)
        // By the time B joins, the shared history would make it look like an upgraded server.
        val storageB = MemoryLedgerStorage(logger, shared)
        storageB.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val dirB = Files.createTempDirectory("policy-b").toFile()
        val b = MarkKeyring.load(dirB, storageB, logger)
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, b.legacyMarks)
        assertFalse(b.signer.acceptV1)

        // Changing keys from a server with its own setting leaves the shared rules alone.
        val dirC = Files.createTempDirectory("policy-c").toFile()
        MarkKeyFile(File(dirC, "mark-signing.key")).save(
            MarkKeyFile.Contents(listOf(MarkSigner.newSecret()), MarkKeyFile.LegacyMarks.ACCEPT, "")
        )
        val c = MarkKeyring.load(dirC, MemoryLedgerStorage(logger, shared), logger)
        assertEquals(MarkKeyFile.LegacyMarks.ACCEPT, c.legacyMarks)
        MarkKeyring.rotate(dirC, MemoryLedgerStorage(logger, shared), logger)
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, MarkKeyring.readPolicy(shared[MarkKeyring.SHARED_KEYRING_NAME])!!.legacyMarks)
    }

    @Test
    fun `a keyring from an older version gets its rules from a server that knows them`() = runBlocking {
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        val dirA = Files.createTempDirectory("old-ring-a").toFile()
        MarkKeyring.load(dirA, MemoryLedgerStorage(logger, shared), logger)
        val name = MarkKeyring.SHARED_KEYRING_NAME
        shared[name] = MarkKeyring.serializeKeyring(MarkKeyFile(File(dirA, "mark-signing.key")).load()!!, policy = null)

        val storageB = MemoryLedgerStorage(logger, shared)
        storageB.appendBuilt(alice, LedgerAction.PICKUP, Material.DIAMOND_BLOCK, 1, LedgerMetadata())
        val b = MarkKeyring.load(Files.createTempDirectory("old-ring-b").toFile(), storageB, logger)
        assertEquals(MarkKeyFile.LegacyMarks.ACCEPT, b.legacyMarks)
        assertEquals(null, MarkKeyring.readPolicy(shared[name]), "a guess is not shared")

        MarkKeyring.load(dirA, MemoryLedgerStorage(logger, shared), logger)
        assertEquals(MarkKeyFile.LegacyMarks.IGNORE, MarkKeyring.readPolicy(shared[name])!!.legacyMarks)
    }

    @Test
    fun `changing keys on a server that missed an update keeps the keys other servers added`() = runBlocking {
        val shared = java.util.concurrent.ConcurrentHashMap<String, String>()
        val dirA = Files.createTempDirectory("stale-a").toFile()
        val dirB = Files.createTempDirectory("stale-b").toFile()
        val storageA = MemoryLedgerStorage(logger, shared)
        val storageB = MemoryLedgerStorage(logger, shared)
        val first = MarkKeyring.load(dirA, storageA, logger).signer.currentKeyId
        MarkKeyring.load(dirB, storageB, logger)

        val fromA = MarkKeyring.rotate(dirA, storageA, logger)
        // B still has only the first key on disk.
        val fromB = MarkKeyring.rotate(dirB, storageB, logger)
        val sigA = fromA.signer.sign(alice, Material.DIAMOND_BLOCK)
        assertEquals(MarkSigner.Verdict.VALID, fromB.signer.verify(alice, Material.DIAMOND_BLOCK, sigA))

        assertTrue(MarkKeyring.retire(dirA, storageA, logger, first) is MarkKeyring.RetireResult.Retired)
        val again = MarkKeyring.load(dirA, storageA, logger)
        assertEquals(fromB.newKeyId, again.signer.currentKeyId)
        assertTrue(first in again.signer.retiredIds)
    }
}
