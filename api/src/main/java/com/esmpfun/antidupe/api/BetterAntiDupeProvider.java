package com.esmpfun.antidupe.api;

import java.util.Optional;
import org.bukkit.Bukkit;

/**
 * Finds the running API. BetterAntiDupe registers it with Bukkit's services manager while it
 * enables and removes it when it disables.
 *
 * <p>Do not keep a cached {@link BetterAntiDupeApi} reference across plugin reloads. Call
 * {@link #find()} when needed, or refresh your reference using Bukkit's
 * {@code ServiceRegisterEvent} and {@code ServiceUnregisterEvent}.
 *
 * <p>Before calling methods added in a newer API level, check {@link BetterAntiDupeApi#supports(int)}
 * (or compare {@link BetterAntiDupeApi#apiLevel()}):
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
     * The running API.
     *
     * @throws IllegalStateException when BetterAntiDupe is not installed or not enabled
     */
    public static BetterAntiDupeApi get() {
        return find().orElseThrow(() -> new IllegalStateException(
            "BetterAntiDupe is not enabled. Add it to depend or softdepend in your plugin.yml, "
                + "and check isAvailable() first if it is optional."));
    }

    /** The running API, or empty when BetterAntiDupe is not installed or not enabled. */
    public static Optional<BetterAntiDupeApi> find() {
        return Optional.ofNullable(Bukkit.getServicesManager().load(BetterAntiDupeApi.class));
    }

    /**
     * True when BetterAntiDupe is enabled. Without the plugin installed this class is missing too,
     * so an optional hook checks {@code isPluginEnabled("BetterAntiDupe")} before touching it.
     */
    public static boolean isAvailable() {
        return find().isPresent();
    }
}
