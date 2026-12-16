/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.Estimate;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.MemberPrice;
import ai.labs.eddi.engine.internal.groups.DocumentSplitEstimator.UnitCall;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentSplitEstimator — the pre-flight estimate")
class DocumentSplitEstimatorTest {

    @Test
    @DisplayName("Σ (chapter + instruction + overhead) × input price + expected output × output price")
    void pricedMembers_sumTheirTurns() {
        // $1 per 1M input tokens, $2 per 1M output tokens.
        var lookup = (DocumentSplitEstimator.MemberPriceLookup) id -> Optional.of(new MemberPrice(PriceOverride.of(1.0, 2.0), null));
        var calls = List.of(new UnitCall("a", 10_000, 400), new UnitCall("b", 20_000, 400));

        Estimate estimate = DocumentSplitEstimator.estimate(calls, lookup);

        long input = 10_000 + 100 + DocumentSplitEstimator.PROMPT_OVERHEAD_TOKENS + 20_000 + 100 + DocumentSplitEstimator.PROMPT_OVERHEAD_TOKENS;
        long output = 2L * DocumentSplitEstimator.EXPECTED_OUTPUT_TOKENS;
        assertEquals(input, estimate.inputTokens());
        assertEquals(output, estimate.outputTokens());
        assertEquals(input / 1_000_000.0 * 1.0 + output / 1_000_000.0 * 2.0, estimate.usd(), 1e-9);
        assertTrue(estimate.complete());
    }

    @Test
    @DisplayName("an unpriced member makes the estimate unknown for it, and the rest is still priced")
    void unpricedMember_isUnknown() {
        var lookup = (DocumentSplitEstimator.MemberPriceLookup) id -> "a".equals(id)
                ? Optional.of(new MemberPrice(PriceOverride.of(1.0, 1.0), null))
                : Optional.of(new MemberPrice(PriceOverride.NONE, null));

        Estimate estimate = DocumentSplitEstimator.estimate(List.of(new UnitCall("a", 1_000, 0), new UnitCall("b", 1_000, 0)), lookup);

        assertFalse(estimate.complete());
        assertEquals(Set.of("b"), estimate.unpricedMembers());
        assertTrue(estimate.usd() > 0);
    }

    @Test
    @DisplayName("a lookup that knows nothing or throws leaves every turn unknown, never fails")
    void failingLookup_isUnknown() {
        Estimate none = DocumentSplitEstimator.estimate(List.of(new UnitCall("a", 1_000, 0)), DocumentSplitEstimator.MemberPriceLookup.NONE);
        Estimate thrown = DocumentSplitEstimator.estimate(List.of(new UnitCall("a", 1_000, 0)), id -> {
            throw new IllegalStateException("store down");
        });

        assertEquals(0.0, none.usd());
        assertEquals(Set.of("a"), none.unpricedMembers());
        assertEquals(Set.of("a"), thrown.unpricedMembers());
    }

    @Test
    void formatsDollars() {
        assertEquals("$1.50", DocumentSplitEstimator.formatUsd(1.5));
        assertEquals("$0.0042", DocumentSplitEstimator.formatUsd(0.0042));
        assertEquals("$0.00", DocumentSplitEstimator.formatUsd(0));
    }
}
