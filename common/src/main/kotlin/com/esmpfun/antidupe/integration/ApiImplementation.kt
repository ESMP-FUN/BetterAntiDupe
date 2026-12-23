package com.esmpfun.antidupe.integration

import com.esmpfun.antidupe.BetterAntiDupe
import com.esmpfun.antidupe.api.BetterAntiDupeApi
import com.esmpfun.antidupe.api.ItemLedger
import com.esmpfun.antidupe.api.OwnershipMarks
import com.esmpfun.antidupe.api.Suspects
import com.esmpfun.antidupe.api.model.CheckResult
import com.esmpfun.antidupe.api.model.Discrepancy
import com.esmpfun.antidupe.api.model.MarkState
import com.esmpfun.antidupe.ledger.ChainOfCustody
import com.esmpfun.antidupe.ledger.OwnershipManager
import com.esmpfun.antidupe.api.model.SuspectInfo
import com.esmpfun.antidupe.ledger.ReconciliationResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.future.future
import org.bukkit.Material
import org.bukkit.entity.Player
import org.bukkit.inventory.ItemStack
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** The plugin's side of the public API. Reads Chain of Custody fresh on every call, since it can be missing. */
class ApiImplementation internal constructor(
    private val cocProvider: () -> ChainOfCustody?,
    private val versionProvider: () -> String,
    private val scope: CoroutineScope,
    private val fallbackOwnershipProvider: () -> OwnershipManager? = { null }
) : BetterAntiDupeApi, ItemLedger, OwnershipMarks, Suspects {

    constructor(plugin: BetterAntiDupe, scope: CoroutineScope) : this(
        cocProvider = { plugin.getChainOfCustody() },
        versionProvider = {
            @Suppress("DEPRECATION")
            plugin.description.version
        },
        scope = scope,
        fallbackOwnershipProvider = { plugin.getFallbackOwnershipManager() }
    )

    @Volatile private var closed = false

    private val coc get() = if (closed) null else cocProvider()

    internal fun close() {
        closed = true
    }

    override fun apiLevel(): Int = BetterAntiDupeApi.API_LEVEL

    override fun pluginVersion(): String = versionProvider()

    override fun isTracking(): Boolean = coc != null

    override fun ledger(): ItemLedger = this

    override fun ownership(): OwnershipMarks = this

    override fun suspects(): Suspects = this

    override fun isTracked(material: Material): Boolean = coc?.trackedMaterials?.contains(material) == true

    override fun trackedMaterials(): Set<Material> =
        coc?.trackedMaterials ?: java.util.Collections.emptySet()

    override fun recordGrant(player: UUID, material: Material, amount: Int, source: String): CompletableFuture<Void?> {
        require(amount >= 0) { "amount must not be negative: $amount" }
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        if (amount == 0) return done()
        val c = coc ?: return done()
        if (material !in c.trackedMaterials) return done()
        return scope.future { c.recordSystemGrant(player, material, amount, cleanSource); null }
    }

    override fun recordGrant(player: UUID, stack: ItemStack?, source: String): CompletableFuture<Void?> {
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        if (stack == null || stack.type.isAir || stack.amount <= 0) return done()
        val c = coc ?: return done()
        val tracked = c.trackedMaterials
        val ownersBefore = HashMap<Pair<UUID, Material>, Int>()
        c.ownershipManager.tallyOwners(stack, { it in tracked }, ownersBefore)
        val marked = c.ownershipManager.markTrackedDeep(stack, player, tracked, skipForged = true)
        if (marked.isEmpty()) return done()
        settlePreviousOwners(c, ownersBefore, setOf(player), player, cleanSource)
        return scope.future {
            for ((material, amount) in marked) {
                if (amount > 0) c.recordSystemGrant(player, material, amount, cleanSource, claimUnmarked = false)
            }
            null
        }
    }

    override fun recordGrants(player: UUID, grants: Map<Material, Int>, source: String): CompletableFuture<Void?> {
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        val snapshot = LinkedHashMap<Material, Int>()
        for ((material, amount) in grants) {
            require(amount >= 0) { "amount must not be negative for $material: $amount" }
            if (amount > 0) snapshot[material] = amount
        }
        if (snapshot.isEmpty()) return done()
        val c = coc ?: return done()
        val tracked = c.trackedMaterials
        val filtered = snapshot.filterKeys { it in tracked }
        if (filtered.isEmpty()) return done()
        return scope.future {
            for ((material, amount) in filtered) c.recordSystemGrant(player, material, amount, cleanSource)
            null
        }
    }

    override fun recordRemoval(player: UUID, removed: Collection<ItemStack?>, source: String): CompletableFuture<Void?> {
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        val c = coc ?: return done()
        val tracked = c.trackedMaterials
        val owners = HashMap<Pair<UUID, Material>, Int>()
        for (stack in removed) c.ownershipManager.tallyOwners(stack, { it in tracked }, owners)
        val mine = owners.filterKeys { it.first == player }.mapKeys { it.key.second }
        if (mine.isEmpty()) return done()
        return scope.future {
            for ((material, amount) in mine) c.recordSystemRemoval(player, material, amount, cleanSource)
            null
        }
    }

    override fun recordRemoval(player: UUID, material: Material, amount: Int, source: String): CompletableFuture<Void?> {
        require(amount >= 0) { "amount must not be negative: $amount" }
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        if (amount == 0) return done()
        val c = coc ?: return done()
        if (material !in c.trackedMaterials) return done()
        return scope.future { c.recordSystemRemoval(player, material, amount, cleanSource); null }
    }

    override fun recordTransfer(from: UUID, to: UUID, stacks: Collection<ItemStack?>, source: String): CompletableFuture<Void?> {
        val cleanSource = ChainOfCustody.sanitizeSourceLabel(source)
        require(cleanSource.isNotEmpty()) { "source must not be blank" }
        if (from == to) return done()
        val c = coc ?: return done()
        val tracked = c.trackedMaterials
        val ownersBefore = HashMap<Pair<UUID, Material>, Int>()
        val creditedTo = LinkedHashMap<Material, Int>()
        for (stack in stacks) {
            if (stack == null || stack.type.isAir || stack.amount <= 0) continue
            c.ownershipManager.tallyOwners(stack, { it in tracked }, ownersBefore)
            val marked = c.ownershipManager.markTrackedDeep(stack, to, tracked, skipForged = true, holder = from)
            for ((material, qty) in marked) {
                if (qty > 0) creditedTo[material] = (creditedTo[material] ?: 0) + qty
            }
        }
        val debitedFrom = ownersBefore.filterKeys { it.first == from }.mapKeys { it.key.second }
        if (debitedFrom.isEmpty() && creditedTo.isEmpty()) return done()
        settlePreviousOwners(c, ownersBefore, setOf(from, to), to, cleanSource)
        return scope.future {
            for ((material, amount) in debitedFrom) {
                if (amount > 0) c.recordSystemRemoval(from, material, amount, cleanSource)
            }
            for ((material, amount) in creditedTo) {
                if (amount > 0) c.recordSystemGrant(to, material, amount, cleanSource, claimUnmarked = false)
            }
            null
        }
    }

    /** Items that still carried someone else's mark come off that player's record, as far as they are on it. */
    private fun settlePreviousOwners(
        c: ChainOfCustody, owners: Map<Pair<UUID, Material>, Int>, except: Set<UUID>, receiver: UUID, source: String
    ) {
        for ((key, amount) in owners) {
            if (key.first !in except && amount > 0) c.settlePreviousOwner(key.first, key.second, amount, receiver, source)
        }
    }

    override fun balance(player: UUID, material: Material): CompletableFuture<Int> {
        val c = coc ?: return CompletableFuture.completedFuture(0)
        return scope.future { c.getBalance(player, material) }
    }

    override fun balances(player: UUID): CompletableFuture<Map<Material, Int>> {
        val c = coc ?: return CompletableFuture.completedFuture(java.util.Collections.emptyMap())
        return scope.future {
            java.util.Map.copyOf(c.getAllBalances(player).filterKeys { it in c.trackedMaterials })
        }
    }

    override fun check(player: Player): CompletableFuture<CheckResult> {
        val c = coc ?: return CompletableFuture.completedFuture(
            CheckResult(player.uniqueId, System.currentTimeMillis(), true, "Item tracking is not running", emptyList())
        )
        return scope.future { c.reconciliationEngine.reconcile(player, ignoreCooldown = false).toApi() }
    }

    override fun inspect(player: Player): CompletableFuture<CheckResult> {
        val c = coc ?: return CompletableFuture.completedFuture(
            CheckResult(player.uniqueId, System.currentTimeMillis(), true, "Item tracking is not running", emptyList())
        )
        return scope.future { c.reconciliationEngine.reconcile(player, ignoreCooldown = true, quiet = true).toApi() }
    }

    override fun owner(stack: ItemStack): Optional<UUID> = Optional.ofNullable(coc?.ownershipManager?.getOwner(stack))

    override fun isMarked(stack: ItemStack): Boolean = owner(stack).isPresent

    override fun state(stack: ItemStack): MarkState {
        val mark = coc?.ownershipManager?.readMark(stack) ?: return MarkState.NONE
        return when (mark.state) {
            OwnershipManager.MarkState.NONE -> MarkState.NONE
            OwnershipManager.MarkState.SIGNED -> MarkState.SIGNED
            OwnershipManager.MarkState.UNSIGNED -> MarkState.UNSIGNED
            OwnershipManager.MarkState.FORGED -> MarkState.FORGED
            OwnershipManager.MarkState.OTHER_KEY -> MarkState.OTHER_KEY
            OwnershipManager.MarkState.RETIRED_KEY -> MarkState.RETIRED_KEY
        }
    }

    override fun strip(stack: ItemStack) {
        if (closed) return
        (cocProvider()?.ownershipManager ?: fallbackOwnershipProvider())?.clearOwnerDeep(stack)
    }

    override fun suspicion(player: UUID): Double = coc?.suspicionOf(player) ?: 0.0

    override fun isSuspect(player: UUID): Boolean = coc?.getSuspect(player) != null

    override fun info(player: UUID): Optional<SuspectInfo> {
        val profile = coc?.getSuspect(player) ?: return Optional.empty()
        return Optional.of(
            SuspectInfo(
                profile.playerId, profile.playerName, profile.violationCount,
                profile.firstViolation, profile.lastViolation, profile.getTotalExcess()
            )
        )
    }

    private fun ReconciliationResult.toApi() = CheckResult(
        player, timestamp, skipped, reason,
        discrepancies.filter { it.excess > 0 }.map { Discrepancy(it.material, it.expected, it.actual) }
    )

    private fun done(): CompletableFuture<Void?> = CompletableFuture.completedFuture(null)
}
