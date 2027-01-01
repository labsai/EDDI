/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Capabilities;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Facts;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Form;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Sizes;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The card rule of {@link DocumentForwardPlanner} (WP-4.4a, review B4): a row
 * for every combination of {structure OFF / on} × {under / over threshold} × {≤
 * / > memory guard} × {page count known / null}, plus the agent that configured
 * nothing.
 */
class DocumentForwardPlannerCardTest {

    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long MB = 1024L * 1024;
    /** eddi.attachments.max-size-bytes. */
    private static final long GUARD = 20 * MB;
    private static final AttachmentSelector WHOLE = AttachmentSelector.wholeFile(REF);

    private static EffectiveDocumentsConfig structure(String structure) {
        DocumentsConfig config = new DocumentsConfig();
        config.setStructure(structure);
        return EffectiveDocumentsConfig.resolve(config, DocumentSettings.none());
    }

    enum Threshold {
        /** 10 pages, 1 MB. */
        UNDER,
        /** Over by pages only: 81 pages, 3 MB. */
        OVER_BY_PAGES,
        /** Over by bytes only: 10 pages, 15 MB. */
        OVER_BY_BYTES
    }

    /**
     * {structure} × {threshold} × {guard} × {page count}, and the expected answer.
     */
    static Stream<Arguments> table() {
        List<Arguments> rows = new ArrayList<>();
        for (String structure : List.of("OFF", "ON_DEMAND", "AUTO_EXPAND")) {
            for (Threshold threshold : Threshold.values()) {
                for (boolean overGuard : List.of(false, true)) {
                    for (boolean pagesKnown : List.of(true, false)) {
                        int pages = threshold == Threshold.OVER_BY_PAGES ? 81 : 10;
                        long size = overGuard
                                ? 300 * MB
                                : threshold == Threshold.OVER_BY_BYTES ? 15 * MB : threshold == Threshold.OVER_BY_PAGES ? 3 * MB : MB;
                        boolean optedIn = !"OFF".equals(structure);
                        // Over the threshold as the planner can know it: an unknown page count
                        // is skipped, not guessed.
                        boolean over = size > 10_485_760L || pagesKnown && pages > 80;
                        boolean card = overGuard || optedIn && over;
                        rows.add(Arguments.of(structure, threshold, overGuard, pagesKnown, card));
                    }
                }
            }
        }
        return rows.stream();
    }

    @ParameterizedTest(name = "structure={0} {1} overGuard={2} pagesKnown={3} → card={4}")
    @MethodSource("table")
    void theCardRule(String structure, Threshold threshold, boolean overGuard, boolean pagesKnown, boolean card) {
        int pages = threshold == Threshold.OVER_BY_PAGES ? 81 : 10;
        long size = overGuard ? 300 * MB : threshold == Threshold.OVER_BY_BYTES ? 15 * MB : threshold == Threshold.OVER_BY_PAGES ? 3 * MB : MB;
        Facts facts = new Facts(size, pagesKnown ? pages : null, GUARD);

        Form form = DocumentForwardPlanner.plan(WHOLE, new Capabilities(true), Sizes.beforeSlice(10 * MB, 20 * MB), structure(structure),
                facts);

        assertEquals(card, form == Form.CARD, form.name());
    }

    @Test
    void anAgentThatConfiguredNothingSendsAn81Page3MbPdfNatively() {
        Facts facts = new Facts(3 * MB, 81, GUARD);

        assertEquals(Form.WHOLE_NATIVE,
                DocumentForwardPlanner.plan(WHOLE, new Capabilities(true), Sizes.beforeSlice(10 * MB, 20 * MB), null, facts));
        assertEquals(Form.WHOLE_NATIVE, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true), Sizes.beforeSlice(10 * MB, 20 * MB),
                EffectiveDocumentsConfig.defaults(), facts));
        assertEquals(Form.FLAT_TEXT,
                DocumentForwardPlanner.plan(WHOLE, new Capabilities(false), Sizes.beforeSlice(10 * MB, 20 * MB), null, facts));
    }

    @Test
    void aBlobAboveTheMemoryGuardIsACardWhateverTheConfiguration() {
        Facts facts = new Facts(GUARD + 1, null, GUARD);

        assertTrue(DocumentForwardPlanner.card(WHOLE, facts, null));
        assertTrue(DocumentForwardPlanner.card(WHOLE, facts, EffectiveDocumentsConfig.defaults()));
        assertFalse(DocumentForwardPlanner.card(WHOLE, new Facts(GUARD, null, GUARD), null), "at the guard it can still be loaded");
    }

    @Test
    void aPartOrAnInlineFileIsNeverACard() {
        Facts huge = new Facts(300 * MB, 5000, GUARD);

        assertFalse(DocumentForwardPlanner.card(new AttachmentSelector(REF, "3-5", null, null), huge, structure("ON_DEMAND")));
        assertFalse(DocumentForwardPlanner.card(null, huge, structure("ON_DEMAND")));
        assertFalse(DocumentForwardPlanner.card(WHOLE, null, structure("ON_DEMAND")));
    }

    @Test
    void theDesignersLowerThresholdDecides() {
        DocumentsConfig config = new DocumentsConfig();
        config.setStructure("ON_DEMAND");
        DocumentsConfig.Large large = new DocumentsConfig.Large();
        large.setThresholdPages(20);
        config.setLarge(large);
        EffectiveDocumentsConfig documents = EffectiveDocumentsConfig.resolve(config, DocumentSettings.none());

        assertTrue(DocumentForwardPlanner.card(WHOLE, new Facts(MB, 21, GUARD), documents));
        assertFalse(DocumentForwardPlanner.card(WHOLE, new Facts(MB, 20, GUARD), documents));
    }

    @Test
    void theDocumentToolsAreThereExactlyWhenStructureIsNotOff() {
        assertFalse(DocumentForwardPlanner.hasDocumentTools(null));
        assertFalse(DocumentForwardPlanner.hasDocumentTools(structure("OFF")));
        assertTrue(DocumentForwardPlanner.hasDocumentTools(structure("ON_DEMAND")));
        assertTrue(DocumentForwardPlanner.hasDocumentTools(structure("AUTO_EXPAND")));
    }
}
