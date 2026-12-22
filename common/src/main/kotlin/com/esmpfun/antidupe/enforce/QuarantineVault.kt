package com.esmpfun.antidupe.enforce

import com.esmpfun.antidupe.util.AtomicYamlWriter
import org.bukkit.Material
import org.bukkit.configuration.file.YamlConfiguration
import org.bukkit.inventory.ItemStack
import java.io.File
import java.security.SecureRandom
import java.util.UUID
import java.util.logging.Logger

/**
 * Persists confiscated item stacks as addressable quarantine cases with short case IDs and
 * configurable retention TTL so false positives can be restored with a single command (`S08-20`).
 */
class QuarantineVault(
    private val dir: File,
    private val logger: Logger,
    private val clock: () -> Long = System::currentTimeMillis
) {

    data class CaseMeta(
        val caseId: String,
        val playerUuid: UUID,
        val playerName: String,
        val material: Material,
        val amount: Int,
        val reason: String,
        val createdAt: Long,
        val expiresAt: Long,
        val restoredAt: Long? = null,
        val restoredBy: String? = null,
        val file: File
    ) {
        val isRestored: Boolean get() = restoredAt != null
    }

    data class CaseRecord(
        val meta: CaseMeta,
        val items: List<ItemStack>
    )

    private val random = SecureRandom()

    @Synchronized
    fun store(
        playerUuid: UUID,
        playerName: String,
        material: Material,
        amount: Int,
        reason: String,
        items: List<ItemStack>,
        retentionDays: Int = DEFAULT_RETENTION_DAYS
    ): CaseMeta? = try {
        dir.mkdirs()
        val caseId = allocateCaseId()
        val now = clock()
        val ttlDays = retentionDays.coerceIn(1, MAX_RETENTION_DAYS)
        val expiresAt = now + ttlDays.toLong() * 86_400_000L
        val file = fileFor(caseId)
        val yaml = YamlConfiguration()
        yaml.options().setHeader(
            listOf(
                "Items BetterAntiDupe quarantined from a player. Kept so they can be restored",
                "with /adp ledger restore $caseId if the removal was a mistake."
            )
        )
        yaml.set("case_id", caseId)
        yaml.set("player", playerName)
        yaml.set("uuid", playerUuid.toString())
        yaml.set("item", material.name)
        yaml.set("amount", amount)
        yaml.set("reason", reason)
        yaml.set("removed", reason)
        yaml.set("created_at", now)
        yaml.set("expires_at", expiresAt)
        yaml.set("items", items)
        AtomicYamlWriter.writeAtomic(file, yaml.saveToString())
        CaseMeta(caseId, playerUuid, playerName, material, amount, reason, now, expiresAt, null, null, file)
    } catch (e: Exception) {
        logger.warning("[Enforce] Could not save quarantine case for $playerName: ${e.message}")
        null
    }

    @Synchronized
    fun findCase(rawCaseId: String): CaseRecord? {
        val id = normalizeCaseId(rawCaseId) ?: return null
        val file = fileFor(id)
        if (!file.isFile) return null
        return loadRecord(file)
    }

    @Synchronized
    fun listForPlayer(playerUuid: UUID, includeRestored: Boolean = false, limit: Int = 20): List<CaseMeta> {
        if (!dir.isDirectory || limit <= 0) return emptyList()
        return listFiles()
            .mapNotNull { loadMeta(it) }
            .filter { it.playerUuid == playerUuid && (includeRestored || !it.isRestored) }
            .sortedByDescending { it.createdAt }
            .take(limit)
    }

    @Synchronized
    fun listRecent(limit: Int = 20, includeRestored: Boolean = false): List<CaseMeta> {
        if (!dir.isDirectory || limit <= 0) return emptyList()
        return listFiles()
            .mapNotNull { loadMeta(it) }
            .filter { includeRestored || !it.isRestored }
            .sortedByDescending { it.createdAt }
            .take(limit)
    }

    /** False when it could not be saved, or the case was restored already. */
    @Synchronized
    fun markRestored(rawCaseId: String, adminName: String): Boolean {
        val id = normalizeCaseId(rawCaseId) ?: return false
        val file = fileFor(id)
        if (!file.isFile) return false
        return try {
            val yaml = YamlConfiguration.loadConfiguration(file)
            if (yaml.contains("restored_at")) return false
            yaml.set("restored_at", clock())
            yaml.set("restored_by", adminName)
            AtomicYamlWriter.writeAtomic(file, yaml.saveToString())
            true
        } catch (e: Exception) {
            logger.warning("[Enforce] Could not mark quarantine case $id restored: ${e.message}")
            false
        }
    }

    @Synchronized
    fun pruneExpired(now: Long = clock()): Int {
        if (!dir.isDirectory) return 0
        var removed = 0
        for (file in listFiles()) {
            val meta = loadMeta(file) ?: continue
            if (now >= meta.expiresAt && file.delete()) removed++
        }
        return removed
    }

    private fun listFiles(): List<File> =
        dir.listFiles { f -> f.isFile && f.extension.equals("yml", ignoreCase = true) }?.toList().orEmpty()

    private fun fileFor(caseId: String): File {
        val target = File(dir, "case-$caseId.yml")
        val rootPath = dir.canonicalFile.toPath()
        val targetPath = target.canonicalFile.toPath()
        require(targetPath.startsWith(rootPath)) { "Invalid quarantine case path" }
        return target
    }

    private fun allocateCaseId(): String {
        repeat(64) {
            val candidate = buildString(CASE_ID_LENGTH) {
                repeat(CASE_ID_LENGTH) { append(ALPHABET[random.nextInt(ALPHABET.length)]) }
            }
            if (!fileFor(candidate).exists()) return candidate
        }
        return java.util.UUID.randomUUID().toString().replace("-", "").take(CASE_ID_LENGTH).uppercase()
    }

    private fun loadMeta(file: File): CaseMeta? = try {
        val yaml = YamlConfiguration.loadConfiguration(file)
        val caseId = normalizeCaseId(yaml.getString("case_id") ?: return null) ?: return null
        val uuid = runCatching { UUID.fromString(yaml.getString("uuid") ?: return null) }.getOrNull() ?: return null
        val mat = runCatching { Material.valueOf(yaml.getString("item") ?: return null) }.getOrNull() ?: Material.AIR
        val createdAt = yaml.getLong("created_at", file.lastModified())
        val expiresAt = yaml.getLong("expires_at", createdAt + DEFAULT_RETENTION_DAYS.toLong() * 86_400_000L)
        val restoredAt = if (yaml.contains("restored_at")) yaml.getLong("restored_at") else null
        CaseMeta(
            caseId = caseId,
            playerUuid = uuid,
            playerName = yaml.getString("player", uuid.toString()) ?: uuid.toString(),
            material = mat,
            amount = yaml.getInt("amount", 0),
            reason = yaml.getString("reason") ?: yaml.getString("removed") ?: "unknown",
            createdAt = createdAt,
            expiresAt = expiresAt,
            restoredAt = restoredAt,
            restoredBy = yaml.getString("restored_by"),
            file = file
        )
    } catch (_: Exception) {
        null
    }

    private fun loadRecord(file: File): CaseRecord? {
        val meta = loadMeta(file) ?: return null
        return try {
            val yaml = YamlConfiguration.loadConfiguration(file)
            @Suppress("UNCHECKED_CAST")
            val items = (yaml.getList("items") as? List<Any?>)?.filterIsInstance<ItemStack>().orEmpty()
            CaseRecord(meta, items)
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        const val DEFAULT_RETENTION_DAYS = 14
        const val MAX_RETENTION_DAYS = 365
        private const val CASE_ID_LENGTH = 6
        private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
        private val CASE_ID_REGEX = Regex("^[A-Z0-9]{4,12}$")

        fun normalizeCaseId(raw: String): String? {
            val clean = raw.trim().removePrefix("#").uppercase()
            return clean.takeIf { CASE_ID_REGEX.matches(it) }
        }
    }
}
