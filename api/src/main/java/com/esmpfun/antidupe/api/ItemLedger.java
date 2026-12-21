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
 * the two record methods below.
 *
 * <p>Futures complete off the main thread and complete exceptionally if the underlying storage
 * backend fails. Hop back before touching the world.
 *
 * <p>When {@link BetterAntiDupeApi#isTracking()} is {@code false}, record methods complete
 * immediately as no-ops (after validating arguments), {@link #balance(UUID, Material)} returns
 * {@code 0}, {@link #balances(UUID)} returns an empty map, and {@link #check(Player)} and
 * {@link #inspect(Player)} return a skipped {@link CheckResult}.
 */
public interface ItemLedger {

    /** True when this kind of item is watched. Untracked items need no recording at all. */
    boolean isTracked(Material material);

    /** Every kind of item currently watched. Returns an unmodifiable snapshot. */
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
     */
    CompletableFuture<@Nullable Void> recordGrant(UUID player, Material material, int amount, String source);

    /**
     * Declares items your plugin took out of a player's inventory (a sell shop, a custom recipe,
     * a tax). Pass the stacks exactly as they were removed: only items marked as this player's
     * are counted, including ones inside shulker boxes and bundles. {@code null} and air entries
     * are safely ignored, so {@code Arrays.asList(inventory.getContents())} can be passed
     * directly. Reads the stacks synchronously on the calling thread, so live inventory stacks
     * must be passed from their owning thread (the main thread on Paper/Spigot, or the owning
     * entity/region thread on Folia) or cloned there first. Once this returns, the passed stacks
     * may be changed. Control and formatting codes are stripped from {@code source}, and it is
     * trimmed and capped at 64 characters.
     *
     * @param source short label that shows in the player's history
     * @throws IllegalArgumentException if {@code source} is blank after sanitization
     */
    CompletableFuture<@Nullable Void> recordRemoval(UUID player, Collection<@Nullable ItemStack> removed, String source);

    /** What the record says the player should hold of one item. */
    CompletableFuture<Integer> balance(UUID player, Material material);

    /** What the record says the player should hold, per tracked item. Returns an unmodifiable snapshot. */
    CompletableFuture<Map<Material, Integer>> balances(UUID player);

    /**
     * Runs a full balance check on an online player and reports what it found.
     *
     * <p>Unlike {@link #inspect(Player)}, this may heal negative records, sign older marks, raise
     * alerts, update suspicion, and trigger automatic removal when configured. It respects the
     * configured per-player cooldown. Safe to call from any thread.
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
