package com.esmpfun.antidupe.ledger

import org.bukkit.Material
import java.util.UUID

/**
 * How many of one material a player holds, split by mark: their own, someone else's trusted mark,
 * and none (a faked mark counts as none). Items are credited when they get the holder's own mark,
 * so only those are debited when they leave.
 */
data class MarkCounts(val own: Int = 0, val foreign: Int = 0, val unmarked: Int = 0) {
    operator fun plus(o: MarkCounts) = MarkCounts(own + o.own, foreign + o.foreign, unmarked + o.unmarked)
    operator fun minus(o: MarkCounts) = MarkCounts(own - o.own, foreign - o.foreign, unmarked - o.unmarked)
    val total: Int get() = own + foreign + unmarked

    companion object {
        val ZERO = MarkCounts()
    }
}

/** What one settled move of a player's side means for their record. */
data class SideMovement(val credit: Int, val debit: Int, val retagForeign: Int = 0, val retagUnmarked: Int = 0) {
    val retag: Int get() = retagForeign + retagUnmarked
}

internal object SideAccounting {

    /**
     * Books the change of a player's side between [pre] and [post], with [adjust] (pickups and
     * drops that moved the side on their own) taken back out. Whatever arrived is credited, up to
     * [ceiling] when the source holds no more than that, the player's own items first, less
     * [alreadyCredited] by another handler. Only their own items are debited, and what arrived
     * without their mark and is still there is retagged.
     */
    fun settle(
        pre: MarkCounts, post: MarkCounts, adjust: MarkCounts = MarkCounts.ZERO,
        ceiling: Int? = null, alreadyCredited: Int = 0
    ): SideMovement {
        val d = post - pre - adjust
        var room = ceiling?.coerceAtLeast(0) ?: Int.MAX_VALUE
        fun take(arrived: Int): Int = arrived.coerceIn(0, room).also { room -= it }
        val own = take(d.own)
        // Capped by the visible increase too: an item thrown straight out of a chest is gone
        // again, and asking for it would mark unrelated items.
        val foreign = take(minOf(d.foreign, post.foreign - pre.foreign))
        val unmarked = take(minOf(d.unmarked, post.unmarked - pre.unmarked))
        val credit = maxOf(0, own + foreign + unmarked - alreadyCredited)
        return SideMovement(credit, maxOf(0, -d.own), foreign, unmarked)
    }

    /** Items that arrived but could not be retagged keep no credit, or putting them back would cost nothing. */
    fun creditAfterRetag(move: SideMovement, retagged: Int): Int =
        maxOf(0, move.credit - maxOf(0, move.retag - retagged))
}

/** The correction a negative balance gets, and the balance the inventory is then checked against. */
data class BaselineHeal(val correction: Int, val checkAgainst: Int)

internal object BaselineHeals {

    /**
     * Only marked items are debited, so a balance below zero means marked items left that were
     * never credited. That is evened out to zero and nothing more, and what the player still holds
     * is then checked as usual: adopting the held count would forgive a surplus the moment one of
     * the copies is put away. Players still on the old counting ([legacy]), where unmarked items
     * were debited too, get the old rule once.
     */
    fun plan(balance: Int, held: Int, legacy: Boolean): BaselineHeal? {
        if (balance >= 0) return null
        return if (legacy) BaselineHeal(held - balance, held) else BaselineHeal(-balance, 0)
    }

    /**
     * How much of a negative-ledger write-off counts as washed surplus. Under the current rule
     * only marked items are debited, so any negative balance means marked items left without ever
     * being credited. Legacy records only count what overlaps a recently observed surplus.
     */
    fun washedAmount(writtenOff: Int, recentSurplus: Int, legacy: Boolean): Int {
        if (writtenOff <= 0) return 0
        return if (legacy) minOf(writtenOff, maxOf(0, recentSurplus)) else writtenOff
    }
}

/** Server event stacks have already been reduced to the amount that fits. */
internal class PickupReceipt(val offered: Int, val remaining: Int) {
    private val mergedIn = java.util.concurrent.atomic.AtomicInteger(0)

    /** Everything the item on the ground has held, including stacks that joined it since. */
    val initialAmount: Int get() = offered + remaining + mergedIn.get()

    fun recordMerge(amount: Int) {
        if (amount > 0) mergedIn.addAndGet(amount)
    }

    fun confirmed(after: Int, cancelled: Boolean): Int =
        if (cancelled) 0 else (offered + remaining + mergedIn.get() - after).coerceIn(0, offered)

    // A later collector can finish the same entity before this pickup settles.
    fun finalPickup(survived: Boolean): Boolean = remaining == 0 && !survived
}

/** Deterministic ceiling planning for WorldStock settlement updates. */
internal object WorldStockSettlement {
    data class Plan(
        val out: Map<Pair<UUID, Material>, Int>,
        val back: Map<Pair<UUID, Material>, Int>
    )

    fun plan(
        actor: UUID,
        before: Map<Pair<UUID, Material>, Int>,
        after: Map<Pair<UUID, Material>, Int>,
        adjust: Map<Pair<UUID, Material>, Int>,
        ceiling: Map<Material, Int>?
    ): Plan {
        val out = HashMap<Pair<UUID, Material>, Int>()
        val back = HashMap<Pair<UUID, Material>, Int>()
        for (key in before.keys + after.keys + adjust.keys) {
            val d = (after[key] ?: 0) - (before[key] ?: 0) - (adjust[key] ?: 0)
            if (d < 0) out[key] = -d else if (d > 0) back[key] = d
        }
        if (ceiling != null) {
            val byMaterial = back.keys.groupBy { it.second }
            for ((material, keys) in byMaterial) {
                var room = (ceiling[material] ?: 0).coerceAtLeast(0)
                val ordered = keys.sortedWith(
                    compareBy<Pair<UUID, Material>> { it.first == actor }.thenBy { it.first.toString() }
                )
                for (key in ordered) {
                    val taken = minOf(back.getValue(key), room)
                    if (taken <= 0) back.remove(key) else back[key] = taken
                    room -= taken
                }
            }
        }
        return Plan(out, back)
    }
}

/** Splits creative middle-drag copies between container slots and player inventory slots. */
internal object CreativeDragAccounting {
    data class Copies(val topCopies: Int, val bottomCopies: Int)

    fun compute(topAdded: Int, bottomAdded: Int, cursorUsed: Int): Copies {
        val safeTop = maxOf(0, topAdded)
        val safeBottom = maxOf(0, bottomAdded)
        val total = maxOf(0, safeTop + safeBottom - cursorUsed)
        val top = minOf(safeTop, total)
        val bottom = maxOf(0, total - top)
        return Copies(top, bottom)
    }
}

/** Pure policy helpers for PluginDeliveries watch lifetime and baseline handling. */
internal object DeliveryWatchPolicy {
    const val WATCH_MS = 10_000L
    const val COMMAND_WATCH_MS = 4_000L
    const val HOOKED_WATCH_MS = 3_000L
    const val IDLE_BACKOFF_AFTER_MS = 2_000L

    val NON_DELIVERY_COMMANDS = setOf(
        "help", "?", "msg", "tell", "w", "whisper", "r", "reply", "me", "say",
        "list", "who", "tps", "mspt", "ping", "version", "ver", "plugins", "pl",
        "seed", "spawn", "home", "sethome", "tpa", "tpaccept", "tpdeny", "back",
        "warp", "bal", "balance", "money", "pay", "adp", "antidupe", "betterantidupe"
    )

    fun <K> mergeBaselineUpward(existing: Map<K, Int>, current: Map<K, Int>): Map<K, Int> {
        val out = HashMap<K, Int>(existing.size + current.size)
        for (key in existing.keys + current.keys) {
            out[key] = maxOf(existing[key] ?: 0, current[key] ?: 0)
        }
        return out
    }

    fun <K> lowerBaseline(existing: Map<K, Int>, current: Map<K, Int>): Map<K, Int> {
        val out = HashMap<K, Int>()
        for ((key, held) in existing) {
            val low = minOf(held, current[key] ?: 0)
            if (low > 0) out[key] = low
        }
        return out
    }
}

/** Sideways faces perpendicular to a shelf's facing direction. */
internal object ShelfLinkage {
    fun sidewaysFaces(facing: org.bukkit.block.BlockFace): Pair<org.bukkit.block.BlockFace, org.bukkit.block.BlockFace>? =
        when (facing) {
            org.bukkit.block.BlockFace.NORTH, org.bukkit.block.BlockFace.SOUTH ->
                org.bukkit.block.BlockFace.EAST to org.bukkit.block.BlockFace.WEST
            org.bukkit.block.BlockFace.EAST, org.bukkit.block.BlockFace.WEST ->
                org.bukkit.block.BlockFace.NORTH to org.bukkit.block.BlockFace.SOUTH
            else -> null
        }
}

/** The identity key includes the original owner and metadata. Keep the material cap too,
 * so changing a name or moving an item between slots does not create a delivery. */
internal class DeliveryBudget<K>(
    baseline: Map<K, Int>, current: Map<K, Int>, material: (K) -> Material
) {
    private fun totals(items: Map<K, Int>, material: (K) -> Material): Map<Material, Int> {
        val counts = HashMap<Material, Int>()
        for ((key, n) in items) counts.merge(material(key), n, Int::plus)
        return counts
    }

    private val materials = DeliveryBaseline.claimBudget(totals(baseline, material), totals(current, material)).toMutableMap()
    private val identities = DeliveryBaseline.claimBudget(baseline, current).toMutableMap()

    fun exhausted(): Boolean = materials.values.none { it > 0 }

    fun available(key: K, type: Material): Int = minOf(identities[key] ?: 0, materials[type] ?: 0)

    fun reserve(key: K, type: Material, amount: Int): Boolean {
        if (amount <= 0 || amount > available(key, type)) return false
        materials.merge(type, -amount, Int::plus)
        identities.merge(key, -amount, Int::plus)
        return true
    }
}

internal object DeliveryBaseline {
    // Allow one final eligible pass after a blocked scan, with a hard limit on deferred work.
    fun keepWatching(now: Long, until: Long, inMenu: Boolean, blocked: Boolean): Boolean =
        inMenu || now < until || (blocked && now - until < 5_000L)

    /** Positive increases of claimable tracked items above what was held when a watch started. */
    fun <K> claimBudget(baseline: Map<K, Int>, current: Map<K, Int>): Map<K, Int> {
        val out = HashMap<K, Int>()
        for ((mat, now) in current) {
            val delta = now - (baseline[mat] ?: 0)
            if (delta > 0) out[mat] = delta
        }
        return out
    }
}

/**
 * Which counting rule a player's record follows. Records written before only marked items were
 * debited carry no marker, and their negative balances may come from unmarked items put away.
 * The marker is a balance of one on AIR, which no item can have, so every backend can read it.
 */
object CountingRules {
    const val NOTE = "MARKED_DEBITS"

    suspend fun isLegacy(storage: LedgerStorage, player: java.util.UUID): Boolean =
        storage.getBalance(player, org.bukkit.Material.AIR) < 1

    suspend fun markCurrent(storage: LedgerStorage, player: java.util.UUID) {
        storage.appendBuilt(player, LedgerAction.RECONCILE, org.bukkit.Material.AIR, 1, LedgerMetadata(notes = NOTE))
    }
}
