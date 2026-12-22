package com.esmpfun.antidupe.api;

import com.esmpfun.antidupe.api.model.CheckResult;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * The record of what each player earned. Items that reach a player through normal play are
 * recorded automatically; only items your plugin hands out or takes away outside of that need
 * the record methods below.
 *
 * <p>Futures complete off the main thread and complete exceptionally if the underlying storage
 * backend fails. Hop back before touching the world.
 *
 * <p>When {@link BetterAntiDupeApi#isTracking()} is {@code false}, record methods complete
 * immediately as no-ops (after validating arguments), {@link #balance(UUID, Material)} returns
 * {@code 0}, {@link #balances(UUID)} returns an empty map, and {@link #check(Player)} and
 * {@link #inspect(Player)} return a skipped {@link CheckResult}.
 *
 * @since API level 1
 */
public interface ItemLedger {

    /**
     * True when this kind of item is watched. Untracked items need no recording at all.
     *
     * @since API level 1
     */
    boolean isTracked(Material material);

    /**
     * Every kind of item currently watched. Returns an unmodifiable snapshot.
     *
     * @since API level 1
     */
    Set<Material> trackedMaterials();

    /**
     * Declares items your plugin gave a player (a reward, a shop sale, a kit), so carrying them
     * is never treated as a dupe. Call it once per handout. Untracked materials and an
     * {@code amount} of {@code 0} are ignored. Control and formatting codes are stripped from
     * {@code source}, and it is trimmed and capped at 64 characters.
     *
     * @param source short label that shows in the player's history, for example {@code "MyShop"}
     * @throws IllegalArgumentException if {@code amount} is negative or {@code source} is blank
     *     after sanitization
     * @since API level 1
     */
    CompletableFuture<@Nullable Void> recordGrant(UUID player, Material material, int amount, String source);

    /**
     * Declares an item stack your plugin gave a player, signs/marks the tracked item (and any
     * tracked items nested inside shulker boxes, bundles, block containers, or sulfur cube
     * buckets) to {@code player} in place, and credits all tracked counts in the ledger.
     *
     * <p>Call this before the stack goes into an inventory: {@code Inventory.addItem} and
     * {@code setItem} store a copy, so marking your own stack afterwards leaves the player's item
     * unmarked. When only part of a stack may fit, use the amount overload with what was added.
     *
     * <p>Reads and modifies {@code stack} synchronously on the calling thread, so pass a live
     * inventory stack only from its owning thread (main thread on Paper/Spigot, or owning
     * entity/region thread on Folia). {@code null} and air stacks are ignored. Forged marks are
     * left untouched and reported rather than overwritten.
     *
     * @param source short label that shows in the player's history
     * @throws IllegalArgumentException if {@code source} is blank after sanitization
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordGrant(UUID player, @Nullable ItemStack stack, String source);

    /**
     * Declares multiple tracked material grants for a player in one call (for example a kit or
     * crate payout). Untracked materials and {@code 0} amounts are ignored.
     *
     * @param source short label that shows in the player's history
     * @throws IllegalArgumentException if any quantity is negative or {@code source} is blank
     *     after sanitization
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordGrants(UUID player, Map<Material, Integer> grants, String source);

    /**
     * Declares items your plugin took out of a player's inventory (a sell shop, a custom recipe,
     * a tax). Pass the stacks exactly as they were removed: only items marked as this player's
     * are counted, including ones nested inside other items. {@code null} and air entries
     * are safely ignored, so {@code Arrays.asList(inventory.getContents())} can be passed
     * directly. Reads the stacks synchronously on the calling thread, so live inventory stacks
     * must be passed from their owning thread (the main thread on Paper/Spigot, or the owning
     * entity/region thread on Folia) or cloned there first. Once this returns, the passed stacks
     * may be changed. Control and formatting codes are stripped from {@code source}, and it is
     * trimmed and capped at 64 characters.
     *
     * @param source short label that shows in the player's history
     * @throws IllegalArgumentException if {@code source} is blank after sanitization
     * @since API level 1
     */
    CompletableFuture<@Nullable Void> recordRemoval(UUID player, Collection<@Nullable ItemStack> removed, String source);

    /**
     * Declares a quantity-based removal of a tracked material from a player's record (for example
     * virtual or offline storage removals). Untracked materials and an {@code amount} of {@code 0}
     * are ignored.
     *
     * @param source short label that shows in the player's history
     * @throws IllegalArgumentException if {@code amount} is negative or {@code source} is blank
     *     after sanitization
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordRemoval(UUID player, Material material, int amount, String source);

    /**
     * Transfers tracked items from one player to another (trade, auction house, or mail).
     *
     * <p>Synchronously tallies stacks owned by {@code from} (to debit {@code from}) and all
     * non-forged tracked stacks (to credit {@code to}), re-marks non-forged tracked items and
     * nested contents to {@code to} in place, and skips forged marks without overwriting them,
     * reporting them against {@code from}. Stacks that still carry a third player's mark come off
     * that player's record as far as they are on it. Call on the stacks' owning thread for live
     * inventory stacks. When {@code from} equals {@code to}, this validates {@code source} and does nothing.
     *
     * @param source short label that shows in both players' histories
     * @throws IllegalArgumentException if {@code source} is blank after sanitization
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordTransfer(UUID from, UUID to, Collection<@Nullable ItemStack> stacks, String source);

    /**
     * What the record says the player should hold of one item.
     *
     * @since API level 1
     */
    CompletableFuture<Integer> balance(UUID player, Material material);

    /**
     * What the record says the player should hold, per tracked item. Returns an unmodifiable snapshot.
     *
     * @since API level 1
     */
    CompletableFuture<Map<Material, Integer>> balances(UUID player);

    /**
     * Runs a full balance check on an online player and reports what it found.
     *
     * <p>Unlike {@link #inspect(Player)}, this may heal negative records, sign older marks, raise
     * alerts, update suspicion, and trigger automatic removal when configured. It respects the
     * configured per-player cooldown. Safe to call from any thread.
     *
     * @since API level 1
     */
    CompletableFuture<CheckResult> check(Player player);

    /**
     * Runs a read-only balance check on an online player and reports what it found.
     *
     * <p>Ignores the per-player cooldown and writes nothing, signs nothing, alerts nobody, removes
     * nothing, and leaves suspicion unchanged. Safe to call from any thread.
     *
     * @since API level 3
     */
    CompletableFuture<CheckResult> inspect(Player player);
}
