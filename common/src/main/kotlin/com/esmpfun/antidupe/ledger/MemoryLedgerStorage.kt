package com.esmpfun.antidupe.ledger

import kotlinx.coroutines.sync.withLock
import org.bukkit.Material
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

/** Testing only: everything is lost on restart. */
/** With [sharedSecrets], behaves like a backend several servers share. */
class MemoryLedgerStorage(
    logger: Logger,
    private val sharedSecrets: ConcurrentHashMap<String, String>? = null,
    maxEntriesPerPlayer: Int = DEFAULT_MAX_ENTRIES_PER_PLAYER
) : LedgerStorage(logger) {

    companion object {
        const val DEFAULT_MAX_ENTRIES_PER_PLAYER = 50_000
        private const val MAX_PICKUP_HISTORY = 100_000
        private const val PICKUP_EVICT_BATCH = 10_000
    }

    override val backendName: String = "Memory"
    private val entryCap = maxEntriesPerPlayer.coerceAtLeast(2)

    override suspend fun sharedSecret(name: String, candidate: String): String =
        sharedSecrets?.putIfAbsent(name, candidate) ?: candidate

    override suspend fun readSharedValue(name: String): String? =
        sharedSecrets?.get(name)

    override suspend fun writeSharedValue(name: String, value: String) {
        sharedSecrets?.set(name, value)
    }

    private val pendingEnforcements = ConcurrentHashMap<Pair<UUID, Material>, PendingEnforcement>()
    private val suspicionRecords = ConcurrentHashMap<UUID, SuspicionRecord>()

    override suspend fun savePendingEnforcement(record: PendingEnforcement) {
        pendingEnforcements.compute(record.playerId to record.material) { _, existing ->
            if (existing == null) record
            else record.copy(
                wanted = maxOf(existing.wanted, record.wanted),
                severity = if (existing.severity.ordinal > record.severity.ordinal) existing.severity else record.severity
            )
        }
    }

    override suspend fun getPendingEnforcements(player: UUID): List<PendingEnforcement> =
        pendingEnforcements.values.filter { it.playerId == player }

    override suspend fun deletePendingEnforcement(player: UUID, material: Material) {
        pendingEnforcements.remove(player to material)
    }

    override suspend fun clearPendingEnforcements(player: UUID) {
        pendingEnforcements.keys.removeIf { it.first == player }
    }

    override suspend fun prunePendingEnforcements(olderThanMs: Long) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        pendingEnforcements.entries.removeIf { it.value.createdAt < cutoff }
    }

    override suspend fun saveSuspicionRecord(record: SuspicionRecord) {
        suspicionRecords[record.playerId] = record
    }

    override suspend fun loadSuspicionRecord(player: UUID): SuspicionRecord? = suspicionRecords[player]

    override suspend fun loadAllSuspicionRecords(): List<SuspicionRecord> = suspicionRecords.values.toList()

    override suspend fun deleteSuspicionRecord(player: UUID) {
        suspicionRecords.remove(player)
    }

    override suspend fun compactHistory(cutoffMs: Long, archiveDir: java.io.File?): CompactionResult {
        var playersCompacted = 0
        var entriesPruned = 0
        val archivedLines = ArrayList<String>()
        for (player in byPlayer.keys.toList()) {
            lockFor(player).withLock {
                val list = byPlayer[player] ?: return@withLock
                val (oldEntries, kept) = synchronized(list) {
                    val prefix = list.takeWhile { it.timestamp < cutoffMs }
                    val prunable = prefix.filterNot { it.isChainReset() }
                    if (prunable.isEmpty()) return@withLock
                    val oldIds = prunable.mapTo(HashSet()) { it.id }
                    val remaining = list.filter { it.id !in oldIds }.toMutableList()
                    val firstRemainingIsReset = remaining.firstOrNull()?.isChainReset() == true
                    val lastPruned = prunable.last()
                    if (!firstRemainingIsReset) {
                        val checkpoint = LedgerEntry.create(
                            player = player,
                            action = LedgerAction.CHAIN_RESET,
                            material = Material.AIR,
                            quantity = 0,
                            metadata = LedgerMetadata(notes = "COMPACT:pruned=${prunable.size}|prefixTip=${lastPruned.hash}"),
                            prevHash = null
                        )
                        // Remove any earlier reset markers in the pruned prefix so checkpoint sits cleanly at index 0.
                        while (remaining.isNotEmpty() && remaining.first().isChainReset() && remaining.first().timestamp < cutoffMs) {
                            entries.remove(remaining.removeFirst().id)
                        }
                        remaining.add(0, checkpoint)
                        entries[checkpoint.id] = checkpoint
                        if (remaining.size == 1) {
                            playerTips[player] = ChainTip(checkpoint.id, checkpoint.hash, checkpoint.timestamp)
                            globalTip.set(ChainTip(checkpoint.id, checkpoint.hash, checkpoint.timestamp))
                        }
                    }
                    list.clear()
                    list.addAll(remaining)
                    prunable to remaining
                }
                for (old in oldEntries) entries.remove(old.id)
                if (archiveDir != null) {
                    oldEntries.forEach { archivedLines.add(it.toJson()) }
                }
                if (kept.isEmpty()) playerTips.remove(player)
                playersCompacted++
                entriesPruned += oldEntries.size
            }
        }
        val archiveFile = if (archiveDir != null && archivedLines.isNotEmpty()) {
            archiveDir.mkdirs()
            val file = java.io.File(archiveDir, "ledger-archive-${System.currentTimeMillis()}.jsonl.gz")
            java.util.zip.GZIPOutputStream(file.outputStream().buffered()).bufferedWriter(Charsets.UTF_8).use { writer ->
                archivedLines.forEach { line -> writer.write(line); writer.newLine() }
            }
            file
        } else null
        return CompactionResult(playersCompacted, entriesPruned, archiveFile)
    }

    private val entries = ConcurrentHashMap<UUID, LedgerEntry>()
    private val byPlayer = ConcurrentHashMap<UUID, MutableList<LedgerEntry>>()
    private val balances = ConcurrentHashMap<UUID, ConcurrentHashMap<Material, AtomicInteger>>()
    private val recent = ConcurrentHashMap<Pair<UUID, Material>, MutableList<LedgerEntry>>()
    private val pickupHistory = ConcurrentHashMap<UUID, PreviousPickup>()
    private val playerTips = ConcurrentHashMap<UUID, ChainTip>()
    private val globalTip = AtomicReference<ChainTip?>(null)
    private val worldStockMap = ConcurrentHashMap<Pair<UUID, Material>, Int>()
    private val warnedCapEviction = AtomicBoolean(false)
    @Volatile private var legacyMigrationDone = false

    init {
        logger.warning(
            "[Ledger] Using MEMORY storage backend. All item records are kept in RAM only and lost on restart;" +
                " use SQLITE or REDIS for any live server."
        )
    }

    override fun close() { /* nothing to release */ }

    override suspend fun adjustWorldStock(owner: UUID, material: Material, delta: Int): Int {
        var next = 0
        worldStockMap.compute(owner to material) { _, cur ->
            next = (cur ?: 0) + delta
            next
        }
        return next
    }

    override suspend fun setWorldStock(owner: UUID, material: Material, value: Int) {
        worldStockMap[owner to material] = value
    }

    override suspend fun drawDownWorldStock(owner: UUID, material: Material, amount: Int): Int {
        if (amount <= 0) return 0
        var drawn = 0
        worldStockMap.compute(owner to material) { _, cur ->
            val current = cur ?: 0
            if (current <= 0) {
                drawn = 0
                current
            } else {
                drawn = minOf(current, amount)
                current - drawn
            }
        }
        return drawn
    }

    override suspend fun consumeWorldStock(
        owner: UUID,
        material: Material,
        amount: Int,
        threshold: Int,
        ready: Boolean
    ): Int {
        if (amount <= 0) return 0
        val safeThreshold = threshold.coerceAtLeast(1)
        var reported = 0
        worldStockMap.compute(owner to material) { _, cur ->
            val left = (cur ?: 0) - amount
            when {
                left >= 0 -> left
                !ready -> 0
                -left < safeThreshold -> left
                else -> {
                    reported = -left
                    0
                }
            }
        }
        return reported
    }

    override suspend fun isLegacyChainMigrationDone(): Boolean = legacyMigrationDone

    override suspend fun markLegacyChainMigrationDone() {
        legacyMigrationDone = true
    }

    override suspend fun readPlayerTip(player: UUID): ChainTip? = playerTips[player]

    override suspend fun getTip(): ChainTip? = globalTip.get()

    override suspend fun getTrackedPlayers(): Set<UUID> = byPlayer.keys.toSet()

    override suspend fun appendLocked(
        player: UUID,
        build: (prevHash: String?) -> LedgerEntry
    ): LedgerEntry = lockFor(player).withLock {
        val list = byPlayer.computeIfAbsent(player) { Collections.synchronizedList(mutableListOf()) }
        var prevHash = playerTips[player]?.lastHash
        val needsRotation = synchronized(list) { list.size >= entryCap }
        if (needsRotation) {
            val dropped = synchronized(list) {
                val count = list.size
                for (old in list) entries.remove(old.id)
                list.clear()
                count
            }
            val reset = LedgerEntry.create(
                player = player,
                action = LedgerAction.CHAIN_RESET,
                material = Material.AIR,
                quantity = 0,
                metadata = LedgerMetadata(notes = "MEMORY_CAP_EVICTED:$dropped"),
                prevHash = null
            )
            entries[reset.id] = reset
            list.add(reset)
            val resetTip = ChainTip(reset.id, reset.hash, reset.timestamp)
            playerTips[player] = resetTip
            globalTip.set(resetTip)
            prevHash = reset.hash
            if (warnedCapEviction.compareAndSet(false, true)) {
                logger.warning(
                    "[Ledger] MEMORY backend reached its per-player cap ($entryCap entries); older history was rotated" +
                        " behind a CHAIN_RESET marker while balances were kept."
                )
            }
        }
        val entry = build(prevHash)
        writeEntry(entry)
        updateBalanceCache(player, entry)
        entry
    }

    override suspend fun writeEntry(entry: LedgerEntry) {
        entries[entry.id] = entry
        // computeIfAbsent, not getOrPut: that extension is get-then-put, so two concurrent
        // writes for one player each create a list and one entry is lost.
        byPlayer.computeIfAbsent(entry.player) { Collections.synchronizedList(mutableListOf()) }.add(entry)
        balances.computeIfAbsent(entry.player) { ConcurrentHashMap() }
            .computeIfAbsent(entry.material) { AtomicInteger(0) }
            .addAndGet(entry.quantity)
        if (countsTowardRate(entry)) {
            recent.compute(entry.player to entry.material) { _, existing ->
                val list = existing ?: Collections.synchronizedList(mutableListOf())
                list.add(entry)
                list
            }
        }
        playerTips[entry.player] = ChainTip(entry.id, entry.hash, entry.timestamp)
        globalTip.set(ChainTip(entry.id, entry.hash, entry.timestamp))
    }

    override suspend fun getEntry(id: UUID): LedgerEntry? = entries[id]

    override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int =
        balances[player]?.get(material)?.get() ?: 0

    override suspend fun getAllBalances(player: UUID): Map<Material, Int> {
        val playerBalances = balances[player] ?: return emptyMap()
        val out = mutableMapOf<Material, Int>()
        for ((mat, counter) in playerBalances) {
            val value = counter.get()
            if (value != 0) out[mat] = value
        }
        return out
    }

    override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int {
        val list = recent[player to material] ?: return 0
        val cutoff = System.currentTimeMillis() - windowMs
        return synchronized(list) { list.filter { it.timestamp >= cutoff }.sumOf { it.quantity } }
    }

    override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> {
        if (limit <= 0 || offset < 0) return emptyList()
        val list = byPlayer[player] ?: return emptyList()
        return synchronized(list) {
            list.asReversed()
                .sortedByDescending { it.timestamp }
                .drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                .take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    override suspend fun getPlayerEntriesAscending(player: UUID, limit: Long, offset: Long): List<LedgerEntry> {
        if (limit <= 0 || offset < 0) return emptyList()
        val list = byPlayer[player] ?: return emptyList()
        return synchronized(list) {
            list.drop(offset.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                .take(limit.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
    }

    override suspend fun pruneRecentWindows() {
        val cutoff = System.currentTimeMillis() - RECENT_RETENTION_MS
        for (key in recent.keys.toList()) {
            recent.computeIfPresent(key) { _, list ->
                synchronized(list) {
                    list.removeIf { it.timestamp < cutoff }
                    if (list.isEmpty()) null else list
                }
            }
        }
    }

    override suspend fun markEntityPickup(
        entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int
    ): PreviousPickup? {
        if (pickupHistory.size >= MAX_PICKUP_HISTORY) {
            val oldest = pickupHistory.entries
                .sortedBy { it.value.pickedUpAt }
                .take(PICKUP_EVICT_BATCH)
            for (entry in oldest) {
                pickupHistory.remove(entry.key, entry.value)
            }
        }
        val newEntry = PreviousPickup(playerUuid, material, amount, System.currentTimeMillis())
        return pickupHistory.putIfAbsent(entityUuid, newEntry)
    }

    override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? = pickupHistory[entityUuid]

    override suspend fun prunePickupHistory(olderThanMs: Long) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        pickupHistory.entries.removeIf { it.value.pickedUpAt < cutoff }
    }

    override suspend fun readChainForVerification(player: UUID): ChainReadResult = lockFor(player).withLock {
        val list = byPlayer[player] ?: return@withLock ChainReadResult(emptyList())
        ChainReadResult(synchronized(list) { list.toList() })
    }

    override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> {
        val list = byPlayer[player] ?: return emptyList()
        return synchronized(list) { list.toList() }  // already in insertion order
    }
}
