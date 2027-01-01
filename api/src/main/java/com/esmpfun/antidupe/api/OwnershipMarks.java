package com.esmpfun.antidupe.api;

import com.esmpfun.antidupe.api.model.MarkState;
import java.util.Optional;
import java.util.UUID;
import org.bukkit.inventory.ItemStack;

/**
 * Hidden, server-signed owner marks on tracked items. Marks made outside this server are not
 * trusted.
 *
 * <p>Call {@link #strip(ItemStack)} on clones used as templates (shop displays, saved kits, crate
 * previews) so copies do not carry the original player's mark. All methods touch {@code ItemMeta}
 * on the calling thread, so pass live inventory stacks only on their owning thread (main thread on
 * Paper/Spigot, entity or region thread on Folia), or clone them first.
 *
 * @since API level 1
 */
public interface OwnershipMarks {

    /**
     * Trusted owner of {@code stack}, or empty if unmarked, untrusted, or tracking is off. Call on
     * the stack's owning thread.
     */
    Optional<UUID> owner(ItemStack stack);

    /**
     * True when {@code stack} carries a trusted owner mark, or false when tracking is off. Call on
     * the stack's owning thread.
     */
    boolean isMarked(ItemStack stack);

    /**
     * State of {@code stack}'s mark, or {@link MarkState#NONE} when tracking is off. Call on the
     * stack's owning thread.
     *
     * @since API level 2
     */
    MarkState state(ItemStack stack);

    /**
     * Clears owner marks and signatures from {@code stack} in place, including older mark names
     * and nested containers. Still works when tracking is off. Call on the stack's owning thread.
     */
    void strip(ItemStack stack);
}
