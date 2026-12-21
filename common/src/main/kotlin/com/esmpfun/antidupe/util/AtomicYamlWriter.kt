package com.esmpfun.antidupe.util

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.util.logging.Logger

/**
 * Writes YAML files safely by flushing to a sibling temp file first and moving it into place,
 * so a crash or full disk mid-write cannot truncate the live file.
 */
internal object AtomicYamlWriter {

    fun writeAtomic(
        target: File,
        content: String,
        backup: Boolean = false,
        logger: Logger? = null
    ) {
        val parent = target.absoluteFile.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: File("."), "${target.name}.tmp.${System.nanoTime()}")
        val bytes = content.toByteArray(Charsets.UTF_8)
        try {
            FileChannel.open(
                tmp.toPath(),
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            if (backup && target.exists()) {
                val bak = File(parent ?: File("."), "${target.name}.bak")
                try {
                    Files.copy(
                        target.toPath(),
                        bak.toPath(),
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (e: Exception) {
                    logger?.warning("[Config] Could not write backup ${bak.name}: ${e.message}")
                }
            }
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
        } catch (e: Exception) {
            runCatching { Files.deleteIfExists(tmp.toPath()) }
            throw e
        }
    }
}
