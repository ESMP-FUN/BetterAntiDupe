package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Logger

/** Testing only: everything is lost on restart. */
/** With [sharedSecrets], behaves like a backend several servers share. */
class MemoryLedgerStorage(
    logger: Logger,
    private val sharedSecrets: java.util.concurrent.ConcurrentHashMap<String, String>? = null
) : LedgerStorage(logger) {

    override suspend fun sharedSecret(name: String, candidate: String): String =
        sharedSecrets?.putIfAbsent(name, candidate) ?: candidate


    private val entries = ConcurrentHashMap<UUID, LedgerEntry>()
    private val byPlayer = ConcurrentHashMap<UUID, MutableList<LedgerEntry>>()
    private val balances = ConcurrentHashMap<Pair<UUID, Material>, Int>()
    private val recent = ConcurrentHashMap<Pair<UUID, Material>, MutableList<LedgerEntry>>()
    private val pickupHistory = ConcurrentHashMap<UUID, PreviousPickup>()
    private val playerTips = ConcurrentHashMap<UUID, ChainTip>()
    private val globalTip = AtomicReference<ChainTip?>(null)
    private val worldStockMap = ConcurrentHashMap<Pair<UUID, Material>, Int>()
    @Volatile private var legacyMigrationDone = false

    init { logger.info("[Ledger] Using MEMORY backend (non-persistent)") }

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

    override suspend fun writeEntry(entry: LedgerEntry) {
        entries[entry.id] = entry
        // computeIfAbsent, not getOrPut: that extension is get-then-put, so two concurrent
        // writes for one player each create a list and one entry is lost.
        byPlayer.computeIfAbsent(entry.player) { Collections.synchronizedList(mutableListOf()) }.add(entry)
        balances.merge(entry.player to entry.material, entry.quantity) { a, b -> a + b }
        if (countsTowardRate(entry)) {
            val list = recent.computeIfAbsent(entry.player to entry.material) { Collections.synchronizedList(mutableListOf()) }
            list.add(entry)
        }
        playerTips[entry.player] = ChainTip(entry.id, entry.hash, entry.timestamp)
        globalTip.set(ChainTip(entry.id, entry.hash, entry.timestamp))
    }

    override suspend fun getEntry(id: UUID): LedgerEntry? = entries[id]

    override suspend fun readBalanceFromStorage(player: UUID, material: Material): Int = balances[player to material] ?: 0

    override suspend fun getAllBalances(player: UUID): Map<Material, Int> =
        balances.entries.filter { it.key.first == player && it.value != 0 }
            .associate { it.key.second to it.value }

    override suspend fun getRecentAcquisitions(player: UUID, material: Material, windowMs: Long): Int {
        val list = recent[player to material] ?: return 0
        val cutoff = System.currentTimeMillis() - windowMs
        return synchronized(list) { list.filter { it.timestamp >= cutoff }.sumOf { it.quantity } }
    }

    override suspend fun getPlayerEntries(player: UUID, limit: Long, offset: Long): List<LedgerEntry> {
        if (limit <= 0 || offset < 0) return emptyList()
        val list = byPlayer[player] ?: return emptyList()
        return synchronized(list) {
            list.sortedByDescending { it.timestamp }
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
        val cutoff = System.currentTimeMillis() - 5 * 60 * 1000L
        recent.values.forEach { list -> synchronized(list) { list.removeIf { it.timestamp < cutoff } } }
    }

    override suspend fun markEntityPickup(
        entityUuid: UUID, playerUuid: UUID, material: Material, amount: Int
    ): PreviousPickup? {
        val newEntry = PreviousPickup(playerUuid, material, amount, System.currentTimeMillis())
        return pickupHistory.putIfAbsent(entityUuid, newEntry)
    }

    override suspend fun getEntityPickup(entityUuid: UUID): PreviousPickup? = pickupHistory[entityUuid]

    override suspend fun prunePickupHistory(olderThanMs: Long) {
        val cutoff = System.currentTimeMillis() - olderThanMs
        pickupHistory.entries.removeIf { it.value.pickedUpAt < cutoff }
    }

    override suspend fun getPlayerChainOrdered(player: UUID): List<LedgerEntry> {
        val list = byPlayer[player] ?: return emptyList()
        return synchronized(list) { list.toList() }  // already in insertion order
    }
}
