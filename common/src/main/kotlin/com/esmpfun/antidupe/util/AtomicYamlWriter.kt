package com.esmpfun.antidupe.util

import java.io.File
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.util.logging.Logger

/**
 * Writes YAML files safely by flushing to a sibling temp file first and moving it into place,
 * so a crash or full disk mid-write cannot truncate the live file.
 */
internal object AtomicYamlWriter {

    /** An owner who made config.yml private keeps it private; null where there is nothing to keep. */
    private fun permissionsOf(file: File): Set<PosixFilePermission>? =
        if (!file.exists()) null else runCatching { Files.getPosixFilePermissions(file.toPath()) }.getOrNull()

    private fun creationAttributes(permissions: Set<PosixFilePermission>?): Array<FileAttribute<*>> =
        if (permissions == null) emptyArray() else arrayOf(PosixFilePermissions.asFileAttribute(permissions))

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
        val permissions = permissionsOf(target)
        try {
            FileChannel.open(
                tmp.toPath(),
                setOf(StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE),
                *creationAttributes(permissions)
            ).use { channel ->
                val buffer = ByteBuffer.wrap(bytes)
                while (buffer.hasRemaining()) {
                    channel.write(buffer)
                }
                channel.force(true)
            }
            if (permissions != null) Files.setPosixFilePermissions(tmp.toPath(), permissions)
            if (backup && target.exists()) {
                val bak = File(parent ?: File("."), "${target.name}.bak")
                try {
                    Files.copy(
                        target.toPath(),
                        bak.toPath(),
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.COPY_ATTRIBUTES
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
