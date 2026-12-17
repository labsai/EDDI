/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.modules.llm.pricing.MeteredTokenUsage;
import ai.labs.eddi.modules.llm.pricing.ModelPriceResolver;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import ai.labs.eddi.modules.llm.pricing.PricedSpend;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The pre-flight cost estimate of a {@code documentSplit} (WP 3.2): what the
 * chapter turns will cost, made before any model call so a run over
 * {@code protocol.maxCostPerDiscussion} is refused with both numbers instead of
 * stopping halfway.
 * <p>
 * Per chapter task: input = the chapter's token estimate + the instruction
 * (characters / 4) + {@value #PROMPT_OVERHEAD_TOKENS} tokens of prompt around
 * it; output = {@value #EXPECTED_OUTPUT_TOKENS} tokens. Priced with the
 * assignee's model through {@link ModelPriceResolver} — the one price
 * resolution every model call uses — so the estimate prices tokens exactly as
 * the run will be charged. A member whose model is not priced makes the
 * estimate partial: it is "unknown" for that member, the run proceeds, and the
 * note says so.
 * <p>
 * Only the chapter turns are estimated, not a synthesis or verification turn
 * after them: those depend on the results.
 *
 * @since 6.7.0
 */
public final class DocumentSplitEstimator {

    /**
     * Tokens one chapter turn is expected to produce. There is no designer key for
     * it: the default instruction asks for at most 200 words.
     */
    public static final int EXPECTED_OUTPUT_TOKENS = 1_000;

    /**
     * Tokens of task prompt around a chapter: the task template and the question.
     */
    public static final int PROMPT_OVERHEAD_TOKENS = 500;

    /** The prices a member's model is charged at. */
    public record MemberPrice(PriceOverride override, String pricingModel) {
    }

    /**
     * Looks up the prices of a member's model; empty when they cannot be known (not
     * deployed, no LLM task, not readable).
     */
    @FunctionalInterface
    public interface MemberPriceLookup {
        Optional<MemberPrice> priceOf(String memberId);

        /** Knows no member's prices: every estimate is unknown. */
        MemberPriceLookup NONE = memberId -> Optional.empty();
    }

    /**
     * One chapter turn to estimate.
     *
     * @param assigneeId
     *            the member that takes it
     * @param chapterTokens
     *            the chapter's token estimate
     * @param instructionChars
     *            the length of the task's description
     */
    public record UnitCall(String assigneeId, long chapterTokens, int instructionChars) {
    }

    /**
     * @param usd
     *            the estimated dollars of the priced turns
     * @param unpricedMembers
     *            members whose turns could not be priced, in task order; empty when
     *            the estimate is complete
     * @param inputTokens
     *            all input tokens estimated
     * @param outputTokens
     *            all output tokens estimated
     */
    public record Estimate(double usd, Set<String> unpricedMembers, long inputTokens, long outputTokens) {

        public Estimate {
            unpricedMembers = Set.copyOf(new LinkedHashSet<>(unpricedMembers));
        }

        /** Whether every turn was priced. */
        public boolean complete() {
            return unpricedMembers.isEmpty();
        }

        /** {@code "$1.23"}. */
        public String formatted() {
            return formatUsd(usd);
        }
    }

    private DocumentSplitEstimator() {
    }

    public static Estimate estimate(List<UnitCall> calls, MemberPriceLookup prices) {
        MemberPriceLookup lookup = prices != null ? prices : MemberPriceLookup.NONE;
        Map<String, Optional<MemberPrice>> byMember = new HashMap<>();
        Function<String, Optional<MemberPrice>> priceOf = id -> byMember.computeIfAbsent(id, key -> safeLookup(lookup, key));
        double usd = 0.0;
        long in = 0;
        long out = 0;
        Set<String> unpriced = new LinkedHashSet<>();
        for (UnitCall call : calls) {
            long input = Math.max(0, call.chapterTokens()) + Math.max(0, call.instructionChars()) / 4 + PROMPT_OVERHEAD_TOKENS;
            in += input;
            out += EXPECTED_OUTPUT_TOKENS;
            Optional<MemberPrice> price = priceOf.apply(call.assigneeId());
            if (price.isEmpty()) {
                unpriced.add(call.assigneeId());
                continue;
            }
            Map<String, Object> usage = new HashMap<>();
            usage.put("inputTokens", input);
            usage.put("outputTokens", (long) EXPECTED_OUTPUT_TOKENS);
            if (price.get().pricingModel() != null && !price.get().pricingModel().isBlank()) {
                usage.put(MeteredTokenUsage.PRICING_MODEL, price.get().pricingModel());
            }
            PricedSpend spend = ModelPriceResolver.price(price.get().override(), usage);
            if (spend.source() == PricedSpend.Source.UNPRICED || !Double.isFinite(spend.usd())) {
                unpriced.add(call.assigneeId());
                continue;
            }
            usd += spend.usd();
        }
        return new Estimate(usd, unpriced, in, out);
    }

    private static Optional<MemberPrice> safeLookup(MemberPriceLookup lookup, String memberId) {
        try {
            Optional<MemberPrice> price = lookup.priceOf(memberId);
            return price != null ? price : Optional.empty();
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** {@code "$1.23"}; amounts under a cent keep four places. */
    static String formatUsd(double usd) {
        return usd > 0 && usd < 0.01 ? String.format(Locale.ROOT, "$%.4f", usd) : String.format(Locale.ROOT, "$%.2f", usd);
    }
}
