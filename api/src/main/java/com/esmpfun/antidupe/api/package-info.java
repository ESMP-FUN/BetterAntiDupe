/**
 * BetterAntiDupe public API. Get it with {@link com.esmpfun.antidupe.api.BetterAntiDupeProvider#get()}.
 * Events live in {@code com.esmpfun.antidupe.api.event}, and immutable value models live in
 * {@code com.esmpfun.antidupe.api.model}.
 *
 * <h2>Versioning and compatibility policy</h2>
 * <ul>
 *   <li>{@link com.esmpfun.antidupe.api.BetterAntiDupeApi#API_LEVEL} is raised whenever new types,
 *       methods, event getters, or enum constants are added. Call {@link
 *       com.esmpfun.antidupe.api.BetterAntiDupeApi#supports(int)} (or check {@code apiLevel() >= N})
 *       before calling methods added in a newer level.</li>
 *   <li>Binary and source compatibility are preserved for existing methods within a major release
 *       line.</li>
 *   <li>New enum constants may be added to {@code AlertKind}, {@code Protection}, {@code Severity},
 *       or {@code MarkState} in future API levels, so always keep a {@code default} branch in
 *       {@code switch} statements and expressions.</li>
 *   <li>Methods or types marked {@code @Deprecated} remain functional for at least one minor
 *       release cycle before removal.</li>
 * </ul>
 *
 * @since API level 1
 */
@NullMarked
package com.esmpfun.antidupe.api;

import org.jspecify.annotations.NullMarked;
