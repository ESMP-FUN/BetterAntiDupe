package com.esmpfun.antidupe.adapter

import com.esmpfun.antidupe.ledger.SulfurCubeAccess
import org.bukkit.Material
import org.bukkit.inventory.ItemStack
import org.bukkit.plugin.Plugin
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ServerAdaptersTest {

    private class CapturingLogger : Logger("test", null) {
        val records = mutableListOf<LogRecord>()
        init {
            useParentHandlers = false
            level = Level.ALL
            addHandler(object : Handler() {
                override fun publish(record: LogRecord) { records.add(record) }
                override fun flush() {}
                override fun close() {}
            })
        }
    }

    private fun fakeAdapter(versions: String, withSulfur: Boolean = true): ServerAdapter = object : ServerAdapter {
        override val versions: String = versions
        override val sulfurCubeContents: SulfurCubeContents? = if (withSulfur) {
            object : SulfurCubeContents {
                override fun absorbedItem(bucket: ItemStack): ItemStack? = null
                override fun setAbsorbedItem(bucket: ItemStack, inner: ItemStack): Boolean = false
            }
        } else null
        override fun listenForSulfurCubeSwallow(plugin: Plugin, onSwallow: SulfurCubeSwallow) {}
    }

    @Test
    fun `picks newest fitting adapter`() {
        val log = CapturingLogger()
        val picked264 = ServerAdapters.pick(
            log,
            hasPaperSulfurCubes = { true },
            hasClass = { it == "org.bukkit.entity.Frostbite" },
            instantiate = { fakeAdapter(it.substringAfterLast('.')) },
            hasSulfurCubeBucket = { true }
        )
        assertEquals("Adapter26_4", picked264.versions)

        val picked262 = ServerAdapters.pick(
            log,
            hasPaperSulfurCubes = { true },
            hasClass = { false },
            instantiate = { fakeAdapter(it.substringAfterLast('.')) },
            hasSulfurCubeBucket = { true }
        )
        assertEquals("Adapter26_2", picked262.versions)

        val picked121 = ServerAdapters.pick(
            log,
            hasPaperSulfurCubes = { false },
            hasClass = { false },
            instantiate = { fakeAdapter(it.substringAfterLast('.'), withSulfur = false) },
            hasSulfurCubeBucket = { false }
        )
        assertEquals("Adapter1_21", picked121.versions)
        assertTrue(log.records.none { it.level == Level.WARNING })
    }

    @Test
    fun `falls back on reflective failure and linkage error`() {
        val log = CapturingLogger()
        val picked = ServerAdapters.pick(
            log,
            hasPaperSulfurCubes = { true },
            hasClass = { true },
            instantiate = { name ->
                when {
                    name.endsWith("Adapter26_4") -> throw NoSuchMethodException("changed ctor")
                    name.endsWith("Adapter26_2") -> throw NoClassDefFoundError("missing class")
                    else -> fakeAdapter("1.21", withSulfur = false)
                }
            },
            hasSulfurCubeBucket = { false }
        )
        assertEquals("1.21", picked.versions)
        val warnings = log.records.filter { it.level == Level.WARNING }.map { it.message }
        assertEquals(2, warnings.size)
        assertTrue(warnings.all { it.contains("falling back") })
    }

    @Test
    fun `warns when sulfur cube bucket exists without inspection api`() {
        val log = CapturingLogger()
        val picked = ServerAdapters.pick(
            log,
            hasPaperSulfurCubes = { false },
            hasClass = { false },
            instantiate = { fakeAdapter("1.21", withSulfur = false) },
            hasSulfurCubeBucket = { true }
        )
        assertNull(picked.sulfurCubeContents)
        assertTrue(log.records.any {
            it.level == Level.WARNING &&
                it.message.contains("Paper 26.2") &&
                it.message.contains("Bucket of Sulfur Cube")
        })
    }

    private class FakeBucketStack(private val mat: Material) : ItemStack() {
        override fun getType(): Material = mat
    }

    @Test
    fun `SulfurCubeAccess handles linkage error and null logger without muting warnings`() {
        val log = CapturingLogger()
        val defaultLog = CapturingLogger()
        var readCalls = 0
        try {
            SulfurCubeAccess.bucketMaterialForTest = Material.BUCKET
            val stack = FakeBucketStack(Material.BUCKET)

            // Exception with logger == null and no defaultLogger must not mute a later warning.
            SulfurCubeAccess.install(object : ServerAdapter {
                override val versions = "test-null"
                override val sulfurCubeContents = object : SulfurCubeContents {
                    override fun absorbedItem(bucket: ItemStack): ItemStack? {
                        throw IllegalStateException("transient read error")
                    }
                    override fun setAbsorbedItem(bucket: ItemStack, inner: ItemStack): Boolean = false
                }
                override fun listenForSulfurCubeSwallow(plugin: Plugin, onSwallow: SulfurCubeSwallow) {}
            })
            assertNull(SulfurCubeAccess.absorbedItem(stack, null))
            assertNull(SulfurCubeAccess.absorbedItem(stack, log))
            assertTrue(log.records.any { it.level == Level.WARNING && it.message.contains("transient read error") })

            // install(adapter, defaultLogger) logs warnings even when per-call logger is null, and LinkageError disables adapter.
            SulfurCubeAccess.install(object : ServerAdapter {
                override val versions = "test-linkage"
                override val sulfurCubeContents = object : SulfurCubeContents {
                    override fun absorbedItem(bucket: ItemStack): ItemStack? {
                        readCalls++
                        throw NoSuchMethodError("boom")
                    }
                    override fun setAbsorbedItem(bucket: ItemStack, inner: ItemStack): Boolean {
                        throw NoSuchMethodError("boom")
                    }
                }
                override fun listenForSulfurCubeSwallow(plugin: Plugin, onSwallow: SulfurCubeSwallow) {}
            }, defaultLog)
            assertNull(SulfurCubeAccess.absorbedItem(stack, null))
            // Second call should not hit the broken adapter again.
            assertNull(SulfurCubeAccess.absorbedItem(stack, null))
            assertFalse(SulfurCubeAccess.setAbsorbedItem(stack, stack, null))
            assertEquals(1, readCalls)
            assertTrue(defaultLog.records.any { it.level == Level.WARNING && it.message.contains("turned off") })
        } finally {
            SulfurCubeAccess.resetForTest()
        }
    }
}
