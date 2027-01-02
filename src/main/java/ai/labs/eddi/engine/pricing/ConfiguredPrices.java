/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import org.jboss.logging.Logger;

import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The range of a price an author writes into a configuration document. Such a
 * price is charged to the tenant's budget, which every agent shares, so it is
 * bounded like a catalog price: a made-up one would spend everybody's month in
 * one turn, and one that overflows would make the calls free.
 * <p>
 * A new save is refused ({@code 400}). A document stored or imported before the
 * bound still loads and deploys: a token or per-minute price outside the range
 * counts as <em>not set</em> ({@link #isOutOfRange}), so the catalog prices the
 * call or it is unpriced and {@code unpricedPolicy} decides; a per-call price
 * that has no such fallback is lowered to the maximum ({@link #clampPerCall}),
 * never to free.
 */
public final class ConfiguredPrices {

    private static final Logger LOGGER = Logger.getLogger(ConfiguredPrices.class);

    /** The largest price per 1M tokens, the catalog's own bound. */
    public static final double MAX_PER_1M_TOKENS = ModelPriceCatalogValidator.MAX_PRICE;

    /**
     * The largest price of one unit that is not a token: a tool call, a minute of
     * audio, a media item. Real ones cost cents, rarely a few dollars.
     */
    public static final double MAX_PER_UNIT = 100;

    /** At most this many different ignored prices are logged per process. */
    private static final int MAX_LOGGED = 100;
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();

    private ConfiguredPrices() {
    }

    /** Whether a price per 1M tokens is set but not within the range. */
    public static boolean isOutOfRange(Double perMillionTokens) {
        // Negated so that NaN, which fails every comparison, is out of range.
        return perMillionTokens != null && !(perMillionTokens >= 0 && perMillionTokens <= MAX_PER_1M_TOKENS);
    }

    /**
     * Adds a violation for a price per 1M tokens that is above the range or not a
     * number. A negative one is left to the caller: some documents define it as
     * "not set".
     */
    public static void checkTokenPrice(Double price, String field, List<String> violations) {
        check(price, MAX_PER_1M_TOKENS, "USD per 1M tokens", field, violations);
    }

    /** As {@link #checkTokenPrice} for a price per call, minute or item. */
    public static void checkUnitPrice(Double price, String field, List<String> violations) {
        check(price, MAX_PER_UNIT, "USD", field, violations);
    }

    private static void check(Double price, double max, String unit, String field, List<String> violations) {
        if (price != null && (price.isNaN() || price > max)) {
            violations.add(field + " must be a number between 0 and " + (long) max + " (" + unit + "), got: " + price);
        }
    }

    /**
     * A stored per-call price as it is charged: one above the maximum is lowered to
     * it. Null, NaN and negative values are returned as they are; the caller has
     * rules for those.
     */
    public static Double clampPerCall(Double price) {
        if (price == null || !(price > MAX_PER_UNIT)) {
            return price;
        }
        warnOnce("A stored per-call price of " + price + " USD is above the maximum and is charged as " + (long) MAX_PER_UNIT + " USD");
        return MAX_PER_UNIT;
    }

    /** Logs that a stored token price is not used, once per distinct price. */
    public static void warnIgnored(Double input, Double output) {
        warnOnce("A stored price per 1M tokens is outside 0 to " + (long) MAX_PER_1M_TOKENS + " (input " + input + ", output " + output
                + ") and is ignored: the price catalog applies, else the call is unpriced. Correct it in the configuration");
    }

    private static void warnOnce(String message) {
        if (LOGGED.size() < MAX_LOGGED && LOGGED.add(message)) {
            LOGGER.warn(message);
        }
    }
}
