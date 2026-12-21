package com.esmpfun.antidupe.api;

import com.esmpfun.antidupe.api.model.MarkState;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.inventory.ItemStack;

/**
 * The owner mark BetterAntiDupe keeps on tracked items. The mark is hidden from players' games
 * and signed with a key only the server holds, so a mark made anywhere else is not trusted.
 *
 * <p>Plugins that copy items from a template (shop displays, kits saved from someone's
 * inventory, crate previews) should {@link #strip(ItemStack)} the copy, or every copy carries
 * the original holder's mark.
 *
 * <p>All methods read (and {@link #strip(ItemStack)} modifies) {@code ItemMeta} and nested
 * container {@code BlockStateMeta} synchronously on the calling thread. Pass live inventory
 * stacks only from their owning thread (the main thread on Paper/Spigot, or the owning
 * entity/region thread on Folia), or clone them on that thread first.
 *
 * @since API level 1
 */
public interface OwnershipMarks {

    /**
     * The player this item is marked as belonging to, if the mark is trusted.
     * Returns empty when {@link BetterAntiDupeApi#isTracking()} is {@code false}.
     * Must be called on the stack's owning thread for live inventory items.
     */
    Optional<UUID> owner(ItemStack stack);

    /**
     * True when the item carries a trusted owner mark.
     * Returns {@code false} when {@link BetterAntiDupeApi#isTracking()} is {@code false}.
     * Must be called on the stack's owning thread for live inventory items.
     */
    boolean isMarked(ItemStack stack);

    /**
     * What the item's mark looks like: signed, from before signing, faked, or signed elsewhere.
     * Returns {@link MarkState#NONE} when {@link BetterAntiDupeApi#isTracking()} is {@code false}
     * because the signing key is not loaded.
     * Must be called on the stack's owning thread for live inventory items.
     *
     * @since API level 2
     */
    MarkState state(ItemStack stack);

    /**
     * Removes the owner mark from this stack in place, including marks under older names and
     * nested containers. Still clears configured primary and legacy keys and their signatures
     * when {@link BetterAntiDupeApi#isTracking()} is {@code false}.
     * Must be called on the stack's owning thread for live inventory items.
     */
    void strip(ItemStack stack);
}
