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
 * Tracks what each player earned. Normal play is recorded on its own. Use the {@code record*}
 * methods only for items your plugin gives, takes, or moves.
 *
 * <p>Every {@code source} label has formatting and control codes stripped, is trimmed, and is
 * capped at 64 characters. Returned futures finish off the main thread and fail if storage fails,
 * so hop back before touching the world. Pass live inventory stacks only on their owning thread
 * (main thread on Paper/Spigot, entity or region thread on Folia), or clone them first.
 *
 * <p>When {@link BetterAntiDupeApi#isTracking()} is {@code false}, {@code record*} methods check
 * arguments and do nothing, {@link #balance(UUID, Material)} returns {@code 0},
 * {@link #balances(UUID)} returns an empty map, and {@link #check(Player)} and
 * {@link #inspect(Player)} return a skipped {@link CheckResult}.
 *
 * @since API level 1
 */
public interface ItemLedger {

    /**
     * True when this material is tracked. Untracked items need no recording.
     *
     * @since API level 1
     */
    boolean isTracked(Material material);

    /**
     * All currently tracked materials, as an unmodifiable set.
     *
     * @since API level 1
     */
    Set<Material> trackedMaterials();

    /**
     * Credits items your plugin gave a player, such as a reward, kit, or shop purchase. Call once
     * per handout with the amount actually given. Ignores untracked materials and {@code 0}.
     *
     * @param source short label shown in history, such as {@code "MyShop"}
     * @throws IllegalArgumentException if {@code amount} is negative or {@code source} is blank
     *     after cleaning
     * @since API level 1
     */
    CompletableFuture<@Nullable Void> recordGrant(UUID player, Material material, int amount, String source);

    /**
     * Marks {@code stack} and any nested tracked items (in shulker boxes, bundles, containers, or
     * sulfur cube buckets) for {@code player} in place, then credits their counts. Ignores
     * {@code null} and air stacks, and leaves faked marks alone while reporting them.
     *
     * <p>Call on the stack's owning thread before putting it in an inventory, since {@code addItem}
     * and {@code setItem} store a copy. If only part of a stack fits, use the amount overload.
     *
     * @param source short label shown in history
     * @throws IllegalArgumentException if {@code source} is blank after cleaning
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordGrant(UUID player, @Nullable ItemStack stack, String source);

    /**
     * Credits several materials for a player in one call, such as a kit or crate payout. Ignores
     * untracked materials and {@code 0} amounts.
     *
     * @param source short label shown in history
     * @throws IllegalArgumentException if any amount is negative or {@code source} is blank after
     *     cleaning
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordGrants(UUID player, Map<Material, Integer> grants, String source);

    /**
     * Takes items your plugin removed from a player off their record, such as in a sell shop,
     * recipe, or tax. Counts only items marked as theirs, including nested ones, and ignores
     * {@code null} and air entries.
     *
     * <p>Reads the stacks right away on the calling thread, so pass live stacks on their owning
     * thread. Once this returns, you can change the stacks freely.
     *
     * @param source short label shown in history
     * @throws IllegalArgumentException if {@code source} is blank after cleaning
     * @since API level 1
     */
    CompletableFuture<@Nullable Void> recordRemoval(UUID player, Collection<@Nullable ItemStack> removed, String source);

    /**
     * Takes a fixed amount of a material off a player's record, such as for virtual or offline
     * storage. Ignores untracked materials and {@code 0}.
     *
     * @param source short label shown in history
     * @throws IllegalArgumentException if {@code amount} is negative or {@code source} is blank
     *     after cleaning
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordRemoval(UUID player, Material material, int amount, String source);

    /**
     * Moves tracked items from {@code from} to {@code to}, such as in a trade, auction, or mail.
     * Takes {@code from}'s marked items off their record, re-marks valid tracked items and nested
     * contents to {@code to} in place, and credits {@code to}.
     *
     * <p>Ignores {@code null} and air entries, leaves faked marks alone while reporting them
     * against {@code from}, and settles any third player's mark off their record. Call on the
     * stacks' owning thread. Checks {@code source} and does nothing when {@code from} and
     * {@code to} are the same.
     *
     * @param source short label shown in both players' histories
     * @throws IllegalArgumentException if {@code source} is blank after cleaning
     * @since API level 4
     */
    CompletableFuture<@Nullable Void> recordTransfer(UUID from, UUID to, Collection<@Nullable ItemStack> stacks, String source);

    /**
     * How many of this material the player's record expects them to hold.
     *
     * @since API level 1
     */
    CompletableFuture<Integer> balance(UUID player, Material material);

    /**
     * Expected counts for every tracked material the player has, as an unmodifiable map.
     *
     * @since API level 1
     */
    CompletableFuture<Map<Material, Integer>> balances(UUID player);

    /**
     * Runs a full balance check on an online player from any thread. Respects the per-player
     * cooldown and may heal negative balances, sign old marks, raise alerts, update suspicion, and
     * remove extra items.
     *
     * @since API level 1
     */
    CompletableFuture<CheckResult> check(Player player);

    /**
     * Runs a read-only balance check on an online player from any thread. Ignores the cooldown and
     * leaves records, marks, alerts, items, and suspicion alone.
     *
     * @since API level 3
     */
    CompletableFuture<CheckResult> inspect(Player player);
}
