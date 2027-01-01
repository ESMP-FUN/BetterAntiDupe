/**
 * Public API for BetterAntiDupe. Get it from
 * {@link com.esmpfun.antidupe.api.BetterAntiDupeProvider#get()}. Events live in
 * {@code com.esmpfun.antidupe.api.event} and values in {@code com.esmpfun.antidupe.api.model}.
 *
 * <h2>Compatibility</h2>
 * <ul>
 *   <li>{@link com.esmpfun.antidupe.api.BetterAntiDupeApi#API_LEVEL} goes up whenever the API
 *       adds types, methods, or enum values. Check {@code apiLevel() >= N} before using newer
 *       additions.</li>
 *   <li>Existing methods keep working without breaking changes within a major release.</li>
 *   <li>Enums may gain new values in later levels, so keep a {@code default} branch when switching
 *       on them.</li>
 *   <li>Anything marked {@code @Deprecated} keeps working for at least one minor release before it
 *       is removed.</li>
 * </ul>
 *
 * @since API level 1
 */
@NullMarked
package com.esmpfun.antidupe.api;

import org.jspecify.annotations.NullMarked;
