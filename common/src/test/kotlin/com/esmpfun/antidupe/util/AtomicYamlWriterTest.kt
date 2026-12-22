package com.esmpfun.antidupe.util

import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AtomicYamlWriterTest {

    @Test
    fun `writeAtomic writes content, creates backup when requested, and leaves no temp files`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "config.yml")
        AtomicYamlWriter.writeAtomic(target, "first: true\n", backup = true)
        assertEquals("first: true\n", target.readText(Charsets.UTF_8))
        assertFalse(File(tempDir.toFile(), "config.yml.bak").exists())

        AtomicYamlWriter.writeAtomic(target, "second: false\n", backup = true)
        assertEquals("second: false\n", target.readText(Charsets.UTF_8))
        assertEquals("first: true\n", File(tempDir.toFile(), "config.yml.bak").readText(Charsets.UTF_8))

        val leftovers = tempDir.toFile().list().orEmpty().filter { it.contains(".tmp.") }
        assertTrue(leftovers.isEmpty(), "Expected no leftover temp files, found: $leftovers")
    }

    @Test
    fun `a file made private stays private, and so does its backup`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "config.yml").apply { writeText("a: 1\n") }
        val private = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")
        try {
            java.nio.file.Files.setPosixFilePermissions(target.toPath(), private)
        } catch (_: UnsupportedOperationException) {
            return
        }
        AtomicYamlWriter.writeAtomic(target, "a: 2\n", backup = true)
        assertEquals(private, java.nio.file.Files.getPosixFilePermissions(target.toPath()))
        assertEquals(private, java.nio.file.Files.getPosixFilePermissions(File(tempDir.toFile(), "config.yml.bak").toPath()))
    }
}
