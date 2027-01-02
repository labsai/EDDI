/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import org.jboss.logging.Logger;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The range of a price an author writes into a configuration document. Such a
 * price is charged to the tenant's budget, which every agent shares, so it is
 * held to a realistic range the operator sets. That does not make a budget safe
 * from one agent: a high price inside the range is charged.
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

    /**
     * The most an operator can allow per 1M tokens: the catalog's own bound. Above
     * it a price would be writable in a configuration and not in the catalog.
     */
    public static final double CEILING_PER_1M_TOKENS = ModelPriceCatalogValidator.MAX_PRICE;
    /** The most an operator can allow per tool call, audio minute or media item. */
    public static final double CEILING_PER_UNIT = 100;

    public static final double DEFAULT_MAX_PER_1M_TOKENS = 1_000;
    public static final double DEFAULT_MAX_PER_UNIT = 10;

    private static volatile double maxPerMillionTokens = DEFAULT_MAX_PER_1M_TOKENS;
    private static volatile double maxPerUnit = DEFAULT_MAX_PER_UNIT;

    /** At most this many different messages are logged per process. */
    private static final int MAX_LOGGED = 100;
    private static final Set<String> LOGGED = ConcurrentHashMap.newKeySet();

    private ConfiguredPrices() {
    }

    /**
     * Sets the operator's maximums. One above its ceiling is lowered to it, one
     * that is not a positive number means the default; both are logged.
     */
    public static void setMaximums(double perMillionTokens, double perUnit) {
        maxPerMillionTokens = maximum("eddi.llm.pricing.max-configured-price-per-1m", perMillionTokens, CEILING_PER_1M_TOKENS,
                DEFAULT_MAX_PER_1M_TOKENS);
        maxPerUnit = maximum("eddi.llm.pricing.max-configured-price-per-unit", perUnit, CEILING_PER_UNIT, DEFAULT_MAX_PER_UNIT);
    }

    private static double maximum(String property, double value, double ceiling, double fallback) {
        if (value > 0 && value <= ceiling) {
            return value;
        }
        double used = value > ceiling ? ceiling : fallback;
        LOGGER.warnf("%s=%s is not between 0 and %s; %s is used", property, value, plain(ceiling), plain(used));
        return used;
    }

    public static double maxPerMillionTokens() {
        return maxPerMillionTokens;
    }

    public static double maxPerUnit() {
        return maxPerUnit;
    }

    /** Whether a price per 1M tokens is set but not within the range. */
    public static boolean isOutOfRange(Double perMillionTokens) {
        // Negated so that NaN, which fails every comparison, is out of range.
        return perMillionTokens != null && !(perMillionTokens >= 0 && perMillionTokens <= maxPerMillionTokens);
    }

    /**
     * The price in a document that defines a negative one as "not set" (Dream, a
     * group's settings): null for it, so that its partner stays usable.
     */
    public static Double unlessNegative(Double price) {
        return price != null && price < 0 ? null : price;
    }

    /**
     * Adds a violation for a price per 1M tokens that is above the range or not a
     * number. A negative one is left to the caller: some documents define it as
     * "not set".
     */
    public static void checkTokenPrice(Double price, String field, List<String> violations) {
        check(price, maxPerMillionTokens, "USD per 1M tokens", field, violations);
    }

    /** As {@link #checkTokenPrice} for a price per call, minute or item. */
    public static void checkUnitPrice(Double price, String field, List<String> violations) {
        check(price, maxPerUnit, "USD", field, violations);
    }

    private static void check(Double price, double max, String unit, String field, List<String> violations) {
        if (price != null && (price.isNaN() || price > max)) {
            violations.add(field + " must be a number between 0 and " + plain(max) + " (" + unit + "), got: " + price);
        }
    }

    /** A limit as a person writes it: 1000, not 1000.0. */
    public static String plain(double value) {
        return BigDecimal.valueOf(value).stripTrailingZeros().toPlainString();
    }

    /**
     * A stored per-call price as it is charged: one above the maximum is lowered to
     * it. Null, NaN and negative values are returned as they are; the caller has
     * rules for those.
     *
     * @param where
     *            what the price belongs to, for the log
     */
    public static Double clampPerCall(Double price, String where) {
        double max = maxPerUnit;
        if (price == null || !(price > max)) {
            return price;
        }
        warnOnce("The price of " + where + ", " + price + " USD, is above the maximum and is charged as " + plain(max) + " USD");
        return max;
    }

    /**
     * Logs that a stored token price is not used, once per place and price.
     *
     * @param where
     *            the document the price is in
     */
    public static void warnIgnored(String where, Double input, Double output) {
        warnOnce("The price per 1M tokens of " + where + " is outside 0 to " + plain(maxPerMillionTokens) + " (input " + input + ", output "
                + output + ") and is ignored: the price catalog applies, else the call is unpriced. Correct it in the configuration");
    }

    /** Logs {@code message} once per process, up to a bounded number of them. */
    public static void warnOnce(String message) {
        if (LOGGED.size() < MAX_LOGGED && LOGGED.add(message)) {
            LOGGER.warn(message);
        }
    }
}
