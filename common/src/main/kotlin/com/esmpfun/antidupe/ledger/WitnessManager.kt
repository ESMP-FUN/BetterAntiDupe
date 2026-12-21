package com.esmpfun.antidupe.ledger

import org.bukkit.Bukkit
import org.bukkit.GameMode
import org.bukkit.Location
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.security.MessageDigest
import java.util.ArrayDeque
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Treats nearby players as witnesses to a tracked action. A single unwitnessed action means
 * nothing; a sustained run of them while others are around is what the signal is looking for.
 */
class WitnessManager(
    private val plugin: Plugin?,
    witnessRadius: Double = 48.0,
    verifiedThreshold: Int = 3,
    suspiciousSoloRatio: Double = 0.8,
    private val onlinePlayerCount: () -> Int = { Bukkit.getOnlinePlayers().size }
) {
    private data class Config(
        val witnessRadius: Double,
        val radiusSquared: Double,
        val verifiedThreshold: Int,
        val suspiciousSoloRatio: Double
    )

    @Volatile
    private var config = Config(
        witnessRadius = witnessRadius,
        radiusSquared = witnessRadius * witnessRadius,
        verifiedThreshold = verifiedThreshold,
        suspiciousSoloRatio = suspiciousSoloRatio
    )

    fun updateConfig(witnessRadius: Double, verifiedThreshold: Int, suspiciousSoloRatio: Double) {
        val safeRadius = if (witnessRadius > 0.0 && witnessRadius.isFinite()) witnessRadius else 48.0
        val safeVerified = verifiedThreshold.coerceAtLeast(1)
        val safeRatio = if (suspiciousSoloRatio.isFinite()) suspiciousSoloRatio.coerceIn(0.0, 1.0) else 0.8
        config = Config(safeRadius, safeRadius * safeRadius, safeVerified, safeRatio)
    }

    private val nearbyPlayersMethod: java.lang.reflect.Method? by lazy {
        runCatching { Location::class.java.getMethod("getNearbyPlayers", Double::class.javaPrimitiveType) }.getOrNull()
    }

    internal fun withinRadius(origin: Location, candidate: Location): Boolean {
        if (origin.world != candidate.world) return false
        val dx = origin.x - candidate.x
        val dy = origin.y - candidate.y
        val dz = origin.z - candidate.z
        return dx * dx + dy * dy + dz * dz <= config.radiusSquared
    }

    @Suppress("UNCHECKED_CAST")
    private fun playersNear(location: Location): Collection<Player> {
        val radius = config.witnessRadius
        nearbyPlayersMethod?.let { method ->
            try {
                // Paper supplies a bounding box. Keep the same spherical radius as Spigot.
                val candidates = method.invoke(location, radius) as Collection<Player>
                return candidates.filter { withinRadius(location, it.location) }
            } catch (_: Throwable) {
                // Fall back to world scan on Spigot or unexpected signature mismatch.
            }
        }
        return location.world?.players?.filter { withinRadius(location, it.location) } ?: emptyList()
    }

    private val trustScores = ConcurrentHashMap<UUID, TrustScore>()

    // Mutate and prune each deque strictly inside witnessHistory.compute* so prune cannot drop appends.
    private val witnessHistory = ConcurrentHashMap<UUID, ArrayDeque<WitnessRecord>>()

    fun getNearbyWitnesses(actor: Player, location: Location): List<Player> {
        return playersNear(location).filter { player ->
            player.uniqueId != actor.uniqueId &&
            !isExcludedWitness(player) &&
            player.canSee(actor)
        }
    }

    /**
     * Ignores line of sight on purpose: this only answers whether anyone could plausibly
     * have seen the action, so playing alone never accrues suspicion.
     */
    fun othersNearby(actor: Player): Boolean {
        val loc = actor.location
        return playersNear(loc).any {
            it.uniqueId != actor.uniqueId && !isExcludedWitness(it)
        }
    }

    /**
     * A vanished admin standing next to a duper would otherwise turn a solo action into a
     * corroborated one. "vanished" is the shared metadata flag EssentialsX, SuperVanish and
     * PremiumVanish all set, so reading it avoids a hard dependency on any of them.
     */
    private fun isExcludedWitness(player: Player): Boolean {
        if (player.gameMode == GameMode.SPECTATOR) return true
        if (player.hasPermission("antidupe.witness.exempt")) return true
        return try {
            player.getMetadata("vanished").any { it.asBoolean() }
        } catch (e: Exception) {
            false
        }
    }

    class PreparedAttestation(val attestation: WitnessAttestation, internal val record: WitnessRecord)

    fun attestAction(
        actor: Player,
        actionId: UUID,
        actionType: LedgerAction,
        location: Location,
        itemDetails: String
    ): WitnessAttestation {
        val prepared = prepareAttestation(actor, actionId, actionType, location, itemDetails)
        commitAttestation(actor.uniqueId, prepared)
        return prepared.attestation
    }

    /** Captures witness information on the actor's thread without recording it yet. */
    fun prepareAttestation(
        actor: Player,
        actionId: UUID,
        actionType: LedgerAction,
        location: Location,
        itemDetails: String
    ): PreparedAttestation {
        val witnesses = getNearbyWitnesses(actor, location)
        val witnessIds = witnesses.map { it.uniqueId }
        val now = System.currentTimeMillis()

        val trustLevel = when {
            witnesses.size >= config.verifiedThreshold -> TrustLevel.VERIFIED
            witnesses.isNotEmpty() -> TrustLevel.CORROBORATED
            else -> TrustLevel.SOLO
        }

        val signature = generateSignature(
            actionId = actionId,
            actor = actor.uniqueId,
            witnesses = witnessIds,
            timestamp = now,
            actionType = actionType,
            itemDetails = itemDetails
        )

        val record = WitnessRecord(
            actionId = actionId,
            timestamp = now,
            witnessCount = witnesses.size,
            trustLevel = trustLevel
        )
        val attestation = WitnessAttestation(
            actionId = actionId,
            actor = actor.uniqueId,
            witnesses = witnessIds,
            trustLevel = trustLevel,
            signature = signature,
            timestamp = now
        )
        return PreparedAttestation(attestation, record)
    }

    /** Records a previously prepared attestation once the underlying action is confirmed. */
    fun commitAttestation(actorId: UUID, prepared: PreparedAttestation) {
        appendRecord(actorId, prepared.record)
        updateTrustScore(actorId, prepared.record.trustLevel)
    }

    private fun appendRecord(actorId: UUID, record: WitnessRecord) {
        witnessHistory.compute(actorId) { _, existing ->
            val deque = existing ?: ArrayDeque()
            deque.addLast(record)
            while (deque.size > MAX_HISTORY_PER_PLAYER) deque.removeFirst()
            deque
        }
    }

    private fun generateSignature(
        actionId: UUID,
        actor: UUID,
        witnesses: List<UUID>,
        timestamp: Long,
        actionType: LedgerAction,
        itemDetails: String
    ): String {
        val payload = buildString {
            append(actionId)
            append("|")
            append(actor)
            append("|")
            append(witnesses.sorted().joinToString(","))
            append("|")
            append(timestamp)
            append("|")
            append(actionType.name)
            append("|")
            append(itemDetails)
        }

        val digest = sha256.get()
        digest.reset()
        return hexFormat.formatHex(digest.digest(payload.toByteArray(Charsets.UTF_8))).substring(0, 16)
    }

    fun getWitnessRatio(playerId: UUID): WitnessRatio {
        val cutoff = System.currentTimeMillis() - 3600_000
        var witnessed = 0
        var total = 0
        witnessHistory.computeIfPresent(playerId) { _, deque ->
            for (record in deque) {
                if (record.timestamp >= cutoff) {
                    total++
                    if (record.witnessCount > 0) witnessed++
                }
            }
            deque
        }
        if (total == 0) return WitnessRatio(0, 0, 0.0)
        return WitnessRatio(witnessed, total, witnessed.toDouble() / total)
    }

    fun hasSuspiciousPattern(playerId: UUID): SuspicionAnalysis {
        if (!witnessHistory.containsKey(playerId)) {
            return SuspicionAnalysis(suspicious = false, reason = "No history")
        }
        val now = System.currentTimeMillis()
        val hourCutoff = now - 3600_000
        val burstCutoff = now - 300_000
        var totalRecent = 0
        var soloCount = 0
        var burstSolo = 0
        witnessHistory.computeIfPresent(playerId) { _, deque ->
            for (record in deque) {
                if (record.timestamp >= hourCutoff) {
                    totalRecent++
                    if (record.trustLevel == TrustLevel.SOLO) {
                        soloCount++
                        if (record.timestamp >= burstCutoff) burstSolo++
                    }
                }
            }
            deque
        }

        if (totalRecent < 10) {
            return SuspicionAnalysis(
                suspicious = false,
                reason = "Insufficient data ($totalRecent actions)"
            )
        }

        val soloRatio = soloCount.toDouble() / totalRecent
        val onlinePlayers = onlinePlayerCount()
        if (soloRatio > config.suspiciousSoloRatio && onlinePlayers >= 5) {
            val percent = (soloRatio * 100).toInt()
            return SuspicionAnalysis(
                suspicious = true,
                reason = "High solo ratio ($percent%) with $onlinePlayers players online",
                soloRatio = soloRatio,
                soloCount = soloCount,
                totalActions = totalRecent,
                reasonKey = "commands.witness.reason-high-solo",
                reasonArgs = mapOf("percent" to "$percent", "online" to "$onlinePlayers")
            )
        }

        if (burstSolo >= 20 && onlinePlayers >= 5) {
            return SuspicionAnalysis(
                suspicious = true,
                reason = "$burstSolo unwitnessed actions in 5 minutes",
                soloRatio = soloRatio,
                soloCount = soloCount,
                totalActions = totalRecent,
                reasonKey = "commands.witness.reason-unwitnessed-burst",
                reasonArgs = mapOf("count" to "$burstSolo")
            )
        }

        return SuspicionAnalysis(
            suspicious = false,
            reason = "Pattern within normal bounds",
            soloRatio = soloRatio,
            soloCount = soloCount,
            totalActions = totalRecent
        )
    }

    internal fun recordForTest(playerId: UUID, trustLevel: TrustLevel, timestamp: Long = System.currentTimeMillis()) {
        val count = when (trustLevel) {
            TrustLevel.VERIFIED -> config.verifiedThreshold
            TrustLevel.CORROBORATED -> 1
            else -> 0
        }
        appendRecord(playerId, WitnessRecord(UUID.randomUUID(), timestamp, count, trustLevel))
    }

    fun getTrustScore(playerId: UUID): TrustScore {
        return trustScores.computeIfAbsent(playerId) { TrustScore(playerId) }
    }

    /** Marks a player's trust score as contested after a confirmed dupe signal. */
    fun recordContested(playerId: UUID) {
        updateTrustScore(playerId, TrustLevel.CONTESTED)
    }

    /** Resets a player's trust score when staff clear a false positive. */
    fun resetTrustScore(playerId: UUID) {
        trustScores.remove(playerId)
    }

    private fun updateTrustScore(playerId: UUID, trustLevel: TrustLevel) {
        val score = trustScores.computeIfAbsent(playerId) { TrustScore(playerId) }
        score.recordAction(trustLevel)
    }

    fun pruneHistory(now: Long = System.currentTimeMillis()) {
        val cutoff = now - 3600_000 * 24
        for (playerId in witnessHistory.keys.toList()) {
            witnessHistory.computeIfPresent(playerId) { _, deque ->
                deque.removeIf { it.timestamp < cutoff }
                if (deque.isEmpty()) null else deque
            }
        }
        if (trustScores.size > MAX_TRUST_SCORES) {
            trustScores.entries.removeIf { (id, score) ->
                !witnessHistory.containsKey(id) && score.lastUpdatedAt < cutoff
            }
        }
    }

    fun getPlayerStats(playerId: UUID): WitnessStats {
        var total = 0
        var witnessed = 0
        var verified = 0
        var solo = 0
        witnessHistory.computeIfPresent(playerId) { _, deque ->
            total = deque.size
            for (record in deque) {
                if (record.witnessCount > 0) witnessed++
                if (record.trustLevel == TrustLevel.VERIFIED) verified++
                if (record.trustLevel == TrustLevel.SOLO) solo++
            }
            deque
        }
        val trustScore = getTrustScore(playerId)
        val ratio = getWitnessRatio(playerId)
        val suspicion = hasSuspiciousPattern(playerId)

        return WitnessStats(
            playerId = playerId,
            totalActions = total,
            witnessedActions = witnessed,
            verifiedActions = verified,
            soloActions = solo,
            trustScore = trustScore.score,
            witnessRatio = ratio.ratio,
            isSuspicious = suspicion.suspicious,
            suspicionReason = suspicion.reason,
            suspicionReasonKey = suspicion.reasonKey,
            suspicionReasonArgs = suspicion.reasonArgs
        )
    }

    private companion object {
        const val MAX_HISTORY_PER_PLAYER = 2_000
        const val MAX_TRUST_SCORES = 10_000
        val sha256: ThreadLocal<MessageDigest> = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
        val hexFormat: HexFormat = HexFormat.of()
    }
}

enum class TrustLevel {
    VERIFIED,
    CORROBORATED,
    SOLO,
    CONTESTED,
    UNVERIFIED
}

data class WitnessAttestation(
    val actionId: UUID,
    val actor: UUID,
    val witnesses: List<UUID>,
    val trustLevel: TrustLevel,
    val signature: String,
    val timestamp: Long
) {
    fun toMetadataString(): String {
        return "${trustLevel.name}:${witnesses.size}:$signature"
    }

    companion object {
        fun fromMetadataString(actionId: UUID, actor: UUID, data: String, timestamp: Long = 0L): WitnessAttestation? {
            val parts = data.split(":")
            if (parts.size != 3) return null
            val trustLevel = runCatching { TrustLevel.valueOf(parts[0]) }.getOrNull() ?: return null
            if (parts[1].toIntOrNull() == null) return null

            return WitnessAttestation(
                actionId = actionId,
                actor = actor,
                witnesses = emptyList(),  // The compact form does not carry the witness list
                trustLevel = trustLevel,
                signature = parts[2],
                timestamp = timestamp
            )
        }
    }
}

data class WitnessRecord(
    val actionId: UUID,
    val timestamp: Long,
    val witnessCount: Int,
    val trustLevel: TrustLevel
)

data class WitnessRatio(
    val witnessed: Int,
    val total: Int,
    val ratio: Double
)

data class SuspicionAnalysis(
    val suspicious: Boolean,
    val reason: String,
    val soloRatio: Double = 0.0,
    val soloCount: Int = 0,
    val totalActions: Int = 0,
    val reasonKey: String? = null,
    val reasonArgs: Map<String, String> = emptyMap()
)

class TrustScore(val playerId: UUID) {
    @Volatile var score: Double = 100.0
        private set

    @Volatile var verifiedCount: Int = 0
        private set
    @Volatile var corroboratedCount: Int = 0
        private set
    @Volatile var soloCount: Int = 0
        private set
    @Volatile var contestedCount: Int = 0
        private set
    @Volatile var lastUpdatedAt: Long = System.currentTimeMillis()
        private set

    @Synchronized
    fun recordAction(trustLevel: TrustLevel, now: Long = System.currentTimeMillis()) {
        lastUpdatedAt = now
        when (trustLevel) {
            TrustLevel.VERIFIED -> {
                verifiedCount++
                score = minOf(100.0, score + 0.5)
            }
            TrustLevel.CORROBORATED -> {
                corroboratedCount++
                score = minOf(100.0, score + 0.1)
            }
            TrustLevel.SOLO -> {
                soloCount++
                // No penalty: a single unwitnessed action is normal, only the pattern counts.
            }
            TrustLevel.CONTESTED -> {
                contestedCount++
                score = maxOf(0.0, score - 10.0)
            }
            TrustLevel.UNVERIFIED -> {
            }
        }
    }
}

data class WitnessStats(
    val playerId: UUID,
    val totalActions: Int,
    val witnessedActions: Int,
    val verifiedActions: Int,
    val soloActions: Int,
    val trustScore: Double,
    val witnessRatio: Double,
    val isSuspicious: Boolean,
    val suspicionReason: String,
    val suspicionReasonKey: String? = null,
    val suspicionReasonArgs: Map<String, String> = emptyMap()
)
