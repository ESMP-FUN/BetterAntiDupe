package com.esmpfun.antidupe.util

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.io.File
import java.util.logging.Logger

class ErrorReporterTest {

    private val dataFolder = File("/srv/mc/plugins/BetterAntiDupe")

    @BeforeEach
    fun setUp() = ErrorReporter.init(Logger.getLogger("test"), dataFolder) { null }

    @AfterEach
    fun tearDown() = ErrorReporter.shutdown()

    @Test
    fun `the plugin folder is replaced`() {
        val e = Exception("unable to open database file /srv/mc/plugins/BetterAntiDupe/ledger.db")
        assertTrue(withoutPaths(e).message!!.contains("plugins/BetterAntiDupe/ledger.db"))
        assertTrue(!withoutPaths(e).message!!.contains("/srv/mc/"))
    }

    @Test
    fun `the server folder is replaced`() {
        val e = Exception("cannot write /srv/mc/world/level.dat")
        assertEquals("java.lang.Exception: cannot write ./world/level.dat", withoutPaths(e).message)
    }

    @Test
    fun `a message with no path is passed through untouched`() {
        val e = Exception("connection reset")
        assertSame(e, withoutPaths(e))
    }

    @Test
    fun `causes are shortened too and the stack trace is kept`() {
        val cause = Exception("/srv/mc/plugins/BetterAntiDupe/native is full")
        val e = Exception("could not start", cause)
        val out = withoutPaths(e)
        assertTrue(out.cause!!.message!!.startsWith("java.lang.Exception: plugins/BetterAntiDupe/native"))
        assertTrue(out.stackTrace.contentEquals(e.stackTrace))
    }

    @Test
    fun `a self referencing cause does not loop`() {
        val e = object : Exception("/srv/mc/boom") {
            override val cause: Throwable get() = this
        }
        assertTrue(withoutPaths(e).message!!.contains("./boom"))
    }

    @Test
    fun `relative plugin folder redacts working directory server path`() {
        val relative = File("plugins/BetterAntiDupe")
        val absRoot = relative.absoluteFile.toPath().normalize().parent.parent.toString()
        ErrorReporter.init(Logger.getLogger("test"), relative) { null }
        val e = Exception("failed reading $absRoot/world/level.dat")
        val sanitized = ErrorReporter.sanitize(e)
        assertTrue(sanitized is ErrorReporter.ReportedFailure)
        assertEquals("java.lang.Exception", (sanitized as ErrorReporter.ReportedFailure).originalType)
        assertTrue(sanitized.message!!.contains("./world/level.dat"))
        assertTrue(!sanitized.message!!.contains(absRoot))
    }

    @Test
    fun `credentials, webhooks, bearer tokens, and suppressed exceptions are sanitized`() {
        val sup = Exception("redis://user:s3cr3t@10.0.0.1:6379/1")
        val e = Exception("https://discord.com/api/webhooks/123/abc {\"password\": \"hunter2\"} Bearer tok123 /Users/alice/file").also {
            it.addSuppressed(sup)
        }
        val clean = ErrorReporter.sanitize(e)
        val msg = clean.message!!
        assertTrue(!msg.contains("123/abc"), "webhook must be redacted: $msg")
        assertTrue(!msg.contains("hunter2"), "json password must be redacted: $msg")
        assertTrue(!msg.contains("tok123"), "bearer token must be redacted: $msg")
        assertTrue(!msg.contains("/Users/alice"), "macOS home must be redacted: $msg")
        val cleanSup = clean.suppressed.single().message!!
        assertTrue(!cleanSup.contains("s3cr3t"), "suppressed URI password must be redacted: $cleanSup")
    }

    @Test
    fun `two-node cause cycle terminates cleanly`() {
        lateinit var a: Throwable
        lateinit var b: Throwable
        a = object : Exception("first") { override val cause: Throwable get() = b }
        b = object : Exception("second") { override val cause: Throwable get() = a }
        val out = ErrorReporter.sanitize(a)
        assertTrue(out.cause?.cause?.message?.contains("cyclic cause") == true)
    }

    private fun withoutPaths(t: Throwable) = ErrorReporter.withoutPaths(t, 10)
}
