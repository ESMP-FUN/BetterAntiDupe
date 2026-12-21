package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Seeds a never-seen player's ledger from what they carry, so pre-existing or externally granted
 * items do not read as a surplus. Only one run per player at a time, and the storage has to grant
 * a claim first (servers sharing Redis race on a proxy switch). If the snapshot cannot be taken
 * (for example the player left mid-join), the claim is released without writing a marker so the
 * next join retries cleanly.
 */
class JoinBaseline(
    private val storage: LedgerStorage,
    private val settle: SettleTracker? = null
) {

    private val inFlight = ConcurrentHashMap.newKeySet<UUID>()

    /** Returns true when this call wrote the baseline. */
    suspend fun run(player: UUID, snapshot: suspend () -> Map<Material, Int>?): Boolean {
        if (!inFlight.add(player)) return false
        try {
            if (storage.getPlayerEntries(player, limit = 1).isNotEmpty()) return false
            if (!storage.claimBaseline(player)) return false
            val carried = try {
                snapshot()
            } catch (e: Throwable) {
                runCatching { storage.releaseBaselineClaim(player) }
                throw e
            }
            if (carried == null) {
                runCatching { storage.releaseBaselineClaim(player) }
                return false
            }
            settle?.begin(player)
            try {
                // The marker also stops an empty-inventory new player being re-baselined every join.
                storage.appendBuilt(
                    player = player,
                    action = LedgerAction.RECONCILE,
                    material = Material.AIR,
                    // A new record follows the current counting rule from the start.
                    quantity = 1,
                    metadata = LedgerMetadata(notes = "BASELINE_MARKER|${CountingRules.NOTE}")
                )
                for ((material, actual) in carried) {
                    if (actual <= 0) continue
                    storage.appendBuilt(
                        player = player,
                        action = LedgerAction.ADMIN_GIVE,
                        material = material,
                        quantity = actual,
                        metadata = LedgerMetadata(notes = "BASELINE_ON_JOIN")
                    )
                }
            } finally {
                settle?.end(player)
            }
            return true
        } finally {
            inFlight.remove(player)
        }
    }
}
