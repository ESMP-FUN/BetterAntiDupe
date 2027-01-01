package com.esmpfun.antidupe.api;

import java.util.Optional;
import org.bukkit.Bukkit;

/**
 * Looks up the running API through Bukkit's services manager.
 *
 * <p>Do not keep a cached {@link BetterAntiDupeApi} across reloads. Call {@link #find()} when
 * needed, or watch {@code ServiceRegisterEvent} and {@code ServiceUnregisterEvent}. Check
 * {@link BetterAntiDupeApi#apiLevel()} before calling methods from a newer level:
 * <pre>{@code
 * BetterAntiDupeProvider.find().ifPresent(api -> {
 *     if (api.apiLevel() >= 4) {
 *         api.ledger().recordGrant(player.getUniqueId(), stack, "MyShop");
 *     }
 * });
 * }</pre>
 *
 * @since API level 1
 */
public final class BetterAntiDupeProvider {

    private BetterAntiDupeProvider() {
    }

    /**
     * Returns the running API.
     *
     * @throws IllegalStateException if BetterAntiDupe is missing or disabled
     */
    public static BetterAntiDupeApi get() {
        return find().orElseThrow(() -> new IllegalStateException(
            "BetterAntiDupe is not enabled. Add it to depend or softdepend in your plugin.yml, "
                + "and check isAvailable() first if it is optional."));
    }

    /** Returns the running API, or empty if BetterAntiDupe is missing or disabled. */
    public static Optional<BetterAntiDupeApi> find() {
        return Optional.ofNullable(Bukkit.getServicesManager().load(BetterAntiDupeApi.class));
    }

    /**
     * True when BetterAntiDupe is enabled. Optional hooks should check
     * {@code isPluginEnabled("BetterAntiDupe")} first, since this class is missing without the
     * plugin.
     */
    public static boolean isAvailable() {
        return find().isPresent();
    }
}
