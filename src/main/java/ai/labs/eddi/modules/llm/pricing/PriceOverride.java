/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.engine.pricing.model.LongContextTier;
import ai.labs.eddi.modules.llm.model.ModelPricing;

/**
 * The prices a configuration sets explicitly for the model it calls — a task's,
 * a cascade step's, a guardrail's, a summary's, Dream's. Whatever it leaves
 * null is resolved from the deployment price catalog by
 * {@link ModelPriceResolver}.
 * <p>
 * This is where every stored price enters the arithmetic, so the range is
 * enforced here: when the input or the output price is outside
 * {@link ConfiguredPrices}' range, both count as not set. Keeping the other one
 * would leave the call "priced" with one side at $0, and a refusing
 * {@code unpricedPolicy} would admit it. A {@code pricing} object with a price
 * outside the range is dropped as a whole for the same reason.
 *
 * @param inputPer1M
 *            USD per 1M input tokens, or null
 * @param outputPer1M
 *            USD per 1M output tokens, or null
 * @param pricing
 *            cache and long-context prices, or null
 */
public record PriceOverride(Double inputPer1M, Double outputPer1M, ModelPricing pricing) {

    public PriceOverride {
        if (ConfiguredPrices.isOutOfRange(inputPer1M) || ConfiguredPrices.isOutOfRange(outputPer1M)) {
            inputPer1M = null;
            outputPer1M = null;
        }
        if (outOfRange(pricing)) {
            pricing = null;
        }
    }

    /** Nothing set: the catalog decides. */
    public static final PriceOverride NONE = new PriceOverride(null, null, null);

    public static PriceOverride of(Double inputPer1M, Double outputPer1M) {
        return new PriceOverride(inputPer1M, outputPer1M, null);
    }

    /**
     * As {@link #of(Double, Double)}, logging once when the prices are not used.
     *
     * @param where
     *            the document they are in, such as
     *            {@code "the titleGeneration of agent
     *            x"}
     */
    public static PriceOverride of(Double inputPer1M, Double outputPer1M, String where) {
        if (ConfiguredPrices.isOutOfRange(inputPer1M) || ConfiguredPrices.isOutOfRange(outputPer1M)) {
            ConfiguredPrices.warnIgnored(where, inputPer1M, outputPer1M);
        }
        return of(inputPer1M, outputPer1M);
    }

    /**
     * As {@link #of(Double, Double)} for a document that defines a negative price
     * as "not set".
     */
    public static PriceOverride ofUnlessNegative(Double inputPer1M, Double outputPer1M) {
        return of(ConfiguredPrices.unlessNegative(inputPer1M), ConfiguredPrices.unlessNegative(outputPer1M));
    }

    /** As {@link #of(Double, Double, String)} for such a document. */
    public static PriceOverride ofUnlessNegative(Double inputPer1M, Double outputPer1M, String where) {
        return of(ConfiguredPrices.unlessNegative(inputPer1M), ConfiguredPrices.unlessNegative(outputPer1M), where);
    }

    private static boolean outOfRange(ModelPricing pricing) {
        if (pricing == null) {
            return false;
        }
        LongContextTier tier = pricing.longContext();
        return ConfiguredPrices.isOutOfRange(pricing.cacheReadPricePer1M()) || ConfiguredPrices.isOutOfRange(pricing.cacheWritePricePer1M())
                || tier != null && (ConfiguredPrices.isOutOfRange(tier.inputPricePer1M()) || ConfiguredPrices.isOutOfRange(tier.outputPricePer1M())
                        || ConfiguredPrices.isOutOfRange(tier.cacheReadPricePer1M())
                        || ConfiguredPrices.isOutOfRange(tier.cacheWritePricePer1M()));
    }

    /** True when the configuration sets any price of its own. */
    public boolean isExplicit() {
        return inputPer1M != null || outputPer1M != null || pricing != null;
    }
}
