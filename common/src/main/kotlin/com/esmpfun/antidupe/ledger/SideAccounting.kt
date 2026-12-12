package com.esmpfun.antidupe.ledger

/**
 * How many of one material a player holds, split by mark: their own, someone else's trusted mark,
 * and none (a faked mark counts as none). Only marked items were ever credited, so only marked
 * items are debited when they leave.
 */
data class MarkCounts(val own: Int = 0, val foreign: Int = 0, val unmarked: Int = 0) {
    operator fun plus(o: MarkCounts) = MarkCounts(own + o.own, foreign + o.foreign, unmarked + o.unmarked)
    operator fun minus(o: MarkCounts) = MarkCounts(own - o.own, foreign - o.foreign, unmarked - o.unmarked)
    val total: Int get() = own + foreign + unmarked
    val marked: Int get() = own + foreign

    companion object {
        val ZERO = MarkCounts()
    }
}

/** What one settled move of a player's side means for their record. */
data class SideMovement(val credit: Int, val debit: Int, val retag: Int)

internal object SideAccounting {

    /**
     * Books the change of a player's side between [pre] and [post], with [adjust] (pickups and
     * drops that moved the side on their own) taken back out. Whatever arrived is credited, up to
     * [ceiling] when the source holds no more than that, less [alreadyCredited] by another
     * handler. Only marked items are debited, and everything that arrived without the player's
     * own mark is retagged.
     */
    fun settle(
        pre: MarkCounts, post: MarkCounts, adjust: MarkCounts = MarkCounts.ZERO,
        ceiling: Int? = null, alreadyCredited: Int = 0
    ): SideMovement {
        val d = post - pre - adjust
        var credit = maxOf(0, d.own) + maxOf(0, d.foreign) + maxOf(0, d.unmarked)
        val debit = maxOf(0, -d.own) + maxOf(0, -d.foreign)
        var retag = maxOf(0, d.foreign) + maxOf(0, d.unmarked)
        if (ceiling != null) {
            credit = minOf(credit, ceiling)
            retag = minOf(retag, ceiling)
        }
        credit = maxOf(0, credit - alreadyCredited)
        return SideMovement(credit, debit, retag)
    }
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
