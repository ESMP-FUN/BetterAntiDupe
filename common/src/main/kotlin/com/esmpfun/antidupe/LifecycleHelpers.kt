package com.esmpfun.antidupe

import java.io.File
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.logging.Logger

/** One-time migration from the pre-4.0 plugin name (plugins/AntiDupePro/). */
internal object LegacyFolderMigration {
    fun migrate(dataFolder: File, logger: Logger): Boolean {
        val target = dataFolder.absoluteFile.toPath().normalize()
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) return true
        val parent = target.parent ?: return true
        val legacy = parent.resolve("AntiDupePro")
        if (!Files.exists(legacy, LinkOption.NOFOLLOW_LINKS)) return true
        if (Files.isSymbolicLink(legacy)) {
            logger.severe(
                "Refusing to migrate legacy folder plugins/AntiDupePro because it is a symbolic link." +
                    " Move your files into plugins/${dataFolder.name}/ manually and restart."
            )
            return false
        }
        if (!Files.isDirectory(legacy, LinkOption.NOFOLLOW_LINKS)) return true

        logger.info("Migrating data from plugins/AntiDupePro/ to plugins/${dataFolder.name}/ ...")
        val staging = try {
            Files.createTempDirectory(parent, ".${dataFolder.name}-migrating-")
        } catch (e: Exception) {
            logger.severe(
                "Legacy data-folder migration failed (${e.message})." +
                    " The old folder was kept untouched. Move it manually and restart."
            )
            return false
        }

        return try {
            Files.walkFileTree(legacy, emptySet(), Int.MAX_VALUE, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (Files.isSymbolicLink(dir)) {
                        logger.warning("Skipping symbolic link directory during legacy migration: $dir")
                        return FileVisitResult.SKIP_SUBTREE
                    }
                    val rel = legacy.relativize(dir)
                    val dest = staging.resolve(rel).normalize()
                    if (!dest.startsWith(staging)) {
                        throw IOException("Refusing to migrate path outside target folder: $rel")
                    }
                    Files.createDirectories(dest)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        logger.warning("Skipping symbolic link file during legacy migration: $file")
                        return FileVisitResult.CONTINUE
                    }
                    val rel = legacy.relativize(file)
                    val dest = staging.resolve(rel).normalize()
                    if (!dest.startsWith(staging)) {
                        throw IOException("Refusing to migrate path outside target folder: $rel")
                    }
                    Files.copy(file, dest, LinkOption.NOFOLLOW_LINKS)
                    return FileVisitResult.CONTINUE
                }
            })

            try {
                Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(staging, target)
            }
            logger.info("Migration complete. The old folder was kept as a backup.")
            true
        } catch (e: Exception) {
            deleteRecursively(staging)
            logger.severe(
                "Legacy data-folder migration failed (${e.message})." +
                    " The old folder was kept untouched. Move it manually and restart."
            )
            false
        }
    }

    private fun deleteRecursively(root: Path) {
        try {
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return
            Files.walkFileTree(root, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    try { Files.deleteIfExists(file) } catch (_: Exception) {}
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    try { Files.deleteIfExists(dir) } catch (_: Exception) {}
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (_: Exception) {
        }
    }
}

/**
 * Config, messages, the markers and the database all live here, and an unwritable folder
 * otherwise surfaces as whichever of them happens to be touched first. Returns null when
 * usable, or a short reason describing the failure.
 */
internal fun checkDataFolderUsable(folder: File): String? = try {
    if (folder.exists() && !folder.isDirectory) {
        "Not a directory: ${folder.absolutePath}"
    } else {
        folder.mkdirs()
        if (!folder.isDirectory) {
            "Could not create directory: ${folder.absolutePath}"
        } else {
            val probe = File(folder, ".write-test")
            probe.writeText("")
            probe.delete()
            null
        }
    }
} catch (e: Exception) {
    "${e.javaClass.simpleName}: ${e.message ?: "unknown error"}"
}

/**
 * Tracks the server-running marker file. Checked early in onEnable, written only once startup
 * finishes cleanly, and deleted on shutdown only if this run actually finished starting up so
 * a failed boot never erases a crash marker left by an earlier crash.
 */
internal class UncleanShutdownTracker(
    private val dataFolder: File,
    private val logger: Logger,
    @Volatile var crashNoteMinutes: Long = 30L
) {
    @Volatile var uncleanStartAt: Long = 0L
        private set

    @Volatile var startupFinished: Boolean = false
        private set

    fun markerFile(): File = File(dataFolder, "server-running")

    fun checkOnStartup(nowMs: Long = System.currentTimeMillis()): Boolean {
        return try {
            val marker = markerFile()
            if (marker.exists()) {
                uncleanStartAt = nowMs
                true
            } else {
                false
            }
        } catch (e: Exception) {
            logger.warning("Could not check the running marker: ${e.message}")
            false
        }
    }

    /** Separate from [checkOnStartup], which runs before the config with [crashNoteMinutes] is read. */
    fun announceUncleanStart() {
        if (uncleanStartAt == 0L) return
        logger.warning(
            if (crashNoteMinutes > 0L) {
                "The server did not shut down cleanly last time. For the next " +
                    "$crashNoteMinutes minute(s), alerts a crash can cause by itself are marked as possibly " +
                    "caused by that, and nothing is taken away from players because of them."
            } else {
                "The server did not shut down cleanly last time. The pause after a crash is turned off " +
                    "(enforcement.after_crash_pause_minutes is 0), so alerts and automatic removal work as usual."
            }
        )
    }

    fun markStarted() {
        try {
            dataFolder.mkdirs()
            markerFile().writeText(
                "Present while the server runs. Still here at startup means the last stop was not clean."
            )
            startupFinished = true
        } catch (e: Exception) {
            logger.warning("Could not write the running marker: ${e.message}")
        }
    }

    fun cleanupOnShutdown() {
        if (!startupFinished) return
        try {
            val marker = markerFile()
            if (marker.exists() && !marker.delete()) {
                logger.warning(
                    "Could not remove the running marker (${marker.absolutePath})." +
                        " The next start may treat this stop as a crash."
                )
            }
        } catch (e: Exception) {
            logger.warning("Could not remove the running marker: ${e.message}")
        }
    }

    fun recentlyCrashed(nowMs: Long = System.currentTimeMillis()): Boolean =
        crashNoteMinutes > 0L && uncleanStartAt > 0L && nowMs - uncleanStartAt < crashNoteMinutes * 60_000L

    /**
     * Only marks alerts as possibly crash-induced when their original event happened before this
     * server restarted (or has no known origin timestamp). Post-restart entity dupes still enforce.
     */
    fun isCrashEligible(originTimestamp: Long?, nowMs: Long = System.currentTimeMillis()): Boolean =
        recentlyCrashed(nowMs) && (originTimestamp == null || originTimestamp < uncleanStartAt)
}
