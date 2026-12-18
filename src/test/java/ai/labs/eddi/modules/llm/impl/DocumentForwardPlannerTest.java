/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.ingestion.extract.document.DocumentUnit;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Expansion;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Capabilities;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Form;
import ai.labs.eddi.modules.llm.impl.DocumentForwardPlanner.Sizes;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link DocumentForwardPlanner}: a whole file takes exactly today's path for
 * every capability and configuration; a part is the part, as a PDF or as text,
 * and never the whole file.
 */
class DocumentForwardPlannerTest {

    private static final String REF = "65a1b2c3d4e5f60718293a4b";
    private static final long MB = 1024L * 1024;

    private static final AttachmentSelector WHOLE = AttachmentSelector.wholeFile(REF);
    private static final AttachmentSelector PAGES = new AttachmentSelector(REF, "3-5", null, null);
    private static final AttachmentSelector UNIT = new AttachmentSelector(REF, "12-19", "u3", "abc123");

    /** Every documents configuration the planner can be handed today. */
    private static List<EffectiveDocumentsConfig> configs() {
        List<EffectiveDocumentsConfig> configs = new ArrayList<>();
        configs.add(null);
        configs.add(EffectiveDocumentsConfig.defaults());
        return configs;
    }

    private static Stream<Arguments> wholeFileCases() {
        List<Arguments> cases = new ArrayList<>();
        for (AttachmentSelector selector : Arrays.asList(null, WHOLE)) {
            for (boolean documents : new boolean[]{true, false}) {
                for (EffectiveDocumentsConfig config : configs()) {
                    for (Sizes sizes : Arrays.asList(null, Sizes.beforeSlice(10 * MB, 20 * MB),
                            Sizes.beforeSlice(10 * MB, 0).withSlice(50 * MB))) {
                        cases.add(Arguments.of(selector, documents, config, sizes));
                    }
                }
            }
        }
        return cases.stream();
    }

    @ParameterizedTest
    @MethodSource("wholeFileCases")
    void aWholeFileTakesTodaysPath(AttachmentSelector selector, boolean documents, EffectiveDocumentsConfig config,
                                   Sizes sizes) {
        Form form = DocumentForwardPlanner.plan(selector, new Capabilities(documents), sizes, config);

        assertEquals(documents ? Form.WHOLE_NATIVE : Form.FLAT_TEXT, form);
    }

    @Test
    void noCapabilitiesAreNoDocumentSupport() {
        assertEquals(Form.FLAT_TEXT, DocumentForwardPlanner.plan(WHOLE, null, null, null));
        assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, null, null, null));
    }

    @Nested
    class Parts {

        @Test
        void aDocumentModelGetsASliceWithoutAnyDocumentsBlock() {
            // The acceptance case: attachment_0 {storageRef, pages} with no documents
            // config.
            assertEquals(Form.SLICE_NATIVE,
                    DocumentForwardPlanner.plan(PAGES, new Capabilities(true), Sizes.beforeSlice(10 * MB, 20 * MB), null));
            assertEquals(Form.SLICE_NATIVE,
                    DocumentForwardPlanner.plan(UNIT, new Capabilities(true), null, EffectiveDocumentsConfig.defaults()));
        }

        @Test
        void aTextModelGetsTheRangesText() {
            for (EffectiveDocumentsConfig config : configs()) {
                assertEquals(Form.RANGE_TEXT,
                        DocumentForwardPlanner.plan(PAGES, new Capabilities(false), Sizes.beforeSlice(10 * MB, 20 * MB), config));
                assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(UNIT, new Capabilities(false), null, config));
            }
        }

        @Test
        void aSliceOverThePerFileLimitBecomesText() {
            Sizes sizes = Sizes.beforeSlice(10 * MB, 20 * MB).withSlice(10 * MB + 1);

            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, new Capabilities(true), sizes, null));
        }

        @Test
        void aSliceOverWhatIsLeftOfTheRequestBecomesText() {
            Sizes sizes = Sizes.beforeSlice(10 * MB, 2 * MB).withSlice(3 * MB);

            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, new Capabilities(true), sizes, null));
        }

        @Test
        void aSliceAtTheLimitIsSent() {
            Sizes sizes = Sizes.beforeSlice(10 * MB, 20 * MB).withSlice(10 * MB);

            assertEquals(Form.SLICE_NATIVE, DocumentForwardPlanner.plan(PAGES, new Capabilities(true), sizes, null));
        }

        @Test
        void aPartIsNeverTheWholeFile() {
            for (AttachmentSelector part : List.of(PAGES, UNIT, new AttachmentSelector(REF, null, "u2", null))) {
                for (boolean documents : new boolean[]{true, false}) {
                    for (Sizes sizes : Arrays.asList(null, Sizes.beforeSlice(1, 1).withSlice(100 * MB))) {
                        Form form = DocumentForwardPlanner.plan(part, new Capabilities(documents), sizes, null);
                        assertTrue(form == Form.SLICE_NATIVE || form == Form.RANGE_TEXT, part + " -> " + form);
                    }
                }
            }
        }
    }

    @Nested
    class SliceLimit {

        @Test
        void isThePerFileLimitOrWhatIsLeftWhicheverIsLess() {
            assertEquals(10 * MB, Sizes.beforeSlice(10 * MB, 20 * MB).sliceLimit());
            assertEquals(3 * MB, Sizes.beforeSlice(10 * MB, 3 * MB).sliceLimit());
            assertEquals(0, Sizes.beforeSlice(10 * MB, -5).sliceLimit());
        }
    }

    // --- WP-2b.3: BLOCKS and EXPAND

    private static EffectiveDocumentsConfig config(String json) {
        try {
            return EffectiveDocumentsConfig.resolve(new ObjectMapper().readValue(json, DocumentsConfig.class), DocumentSettings.none());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    class Blocks {

        private final EffectiveDocumentsConfig blocks = config("{\"unitForm\":\"BLOCKS\"}");
        private final EffectiveDocumentsConfig auto = config("{\"unitForm\":\"AUTO\"}");
        private final EffectiveDocumentsConfig images = config("{\"structure\":\"ON_DEMAND\",\"images\":{\"mode\":\"EMBEDDED\"}}");

        @Test
        void unitFormBlocksSendsAPartAsBlocksWhateverTheModelReads() {
            for (boolean documents : new boolean[]{true, false}) {
                for (Sizes sizes : Arrays.asList(null, Sizes.beforeSlice(10 * MB, 20 * MB), Sizes.beforeSlice(1, 1).withSlice(5))) {
                    assertEquals(Form.BLOCKS, DocumentForwardPlanner.plan(PAGES, new Capabilities(documents, true), sizes, blocks));
                }
            }
        }

        @Test
        void unitFormAutoKeepsTheSliceFirst() {
            assertEquals(Form.SLICE_NATIVE, DocumentForwardPlanner.plan(PAGES, new Capabilities(true, true), null, auto));
            assertEquals(Form.SLICE_NATIVE, DocumentForwardPlanner.plan(PAGES, new Capabilities(true, true), null, images));
        }

        @Test
        void aTextModelGetsBlocksOnlyWhenTheTaskTakesImages() {
            assertEquals(Form.BLOCKS, DocumentForwardPlanner.plan(UNIT, new Capabilities(false, true), null, images));
            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(UNIT, new Capabilities(false, true), null, auto));
            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(UNIT, new Capabilities(false, true), null, null));
        }

        @Test
        void aSliceTooLargeBecomesBlocksWithImagesElseText() {
            Sizes tooLarge = Sizes.beforeSlice(10 * MB, 20 * MB).withSlice(11 * MB);

            assertEquals(Form.BLOCKS, DocumentForwardPlanner.plan(PAGES, new Capabilities(true, true), tooLarge, images));
            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, new Capabilities(true, true), tooLarge, auto));
        }

        @Test
        void unitFormBlocksDoesNotTouchAWholeFile() {
            assertEquals(Form.WHOLE_NATIVE, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true), null, blocks));
            assertEquals(Form.FLAT_TEXT, DocumentForwardPlanner.plan(WHOLE, new Capabilities(false, true), null, blocks));
        }
    }

    @Nested
    class Expand {

        private final EffectiveDocumentsConfig expand = config("{\"structure\":\"AUTO_EXPAND\"}");
        private final Sizes fits = Sizes.beforeSlice(10 * MB, 20 * MB).withSlice(MB);
        private final Sizes tooLarge = Sizes.beforeSlice(10 * MB, 20 * MB).withSlice(11 * MB);

        @Test
        void aFileThatGoesNativelyStillGoesNatively() {
            assertEquals(Form.WHOLE_NATIVE, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true), fits, expand));
            assertEquals(Form.WHOLE_NATIVE, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true), null, expand));
        }

        @Test
        void aFileThatCannotGoNativelyExpands() {
            assertEquals(Form.EXPAND, DocumentForwardPlanner.plan(WHOLE, new Capabilities(false, false), null, expand));
            assertEquals(Form.EXPAND, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true), tooLarge, expand));
            assertEquals(Form.EXPAND, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true),
                    Sizes.beforeSlice(10 * MB, 0).withSlice(1), expand));
        }

        @Test
        void onlyAStoredFileExpands() {
            assertEquals(Form.FLAT_TEXT, DocumentForwardPlanner.plan(null, new Capabilities(false, false), null, expand));
        }

        @Test
        void withoutAutoExpandAWholeFileTakesTodaysPath() {
            EffectiveDocumentsConfig onDemand = config("{\"structure\":\"ON_DEMAND\",\"images\":{\"mode\":\"EMBEDDED\"}}");

            assertEquals(Form.FLAT_TEXT, DocumentForwardPlanner.plan(WHOLE, new Capabilities(false, true), null, onDemand));
            assertEquals(Form.WHOLE_NATIVE, DocumentForwardPlanner.plan(WHOLE, new Capabilities(true, true), tooLarge, onDemand));
        }

        @Test
        void aPartIsNeverExpanded() {
            assertEquals(Form.RANGE_TEXT, DocumentForwardPlanner.plan(PAGES, new Capabilities(false, false), null, expand));
            assertEquals(Form.SLICE_NATIVE, DocumentForwardPlanner.plan(PAGES, new Capabilities(true, false), null, expand));
        }
    }

    @Nested
    class Expansion_ {

        private static DocumentUnit unit(String id, String parent, int first, int last, int tokens, int images) {
            return new DocumentUnit(id, "t", parent == null ? 1 : 2, parent, first, last, tokens, images, 0, 0);
        }

        private static List<String> ids(List<DocumentUnit> units) {
            return units.stream().map(DocumentUnit::id).toList();
        }

        @Test
        void everyUnitWhenTheyFit() {
            List<DocumentUnit> units = List.of(unit("u1", null, 1, 2, 100, 0), unit("u2", null, 3, 4, 100, 0), unit("u3", null, 5, 6, 100, 0));

            Expansion e = DocumentForwardPlanner.expansion(units, 300, 1_600, 12_000);

            assertEquals(List.of("u1", "u2", "u3"), ids(e.included()));
            assertTrue(e.remaining().isEmpty());
        }

        @Test
        void theFirstUnitsThenTheRest() {
            List<DocumentUnit> units = List.of(unit("u1", null, 1, 2, 100, 0), unit("u2", null, 3, 4, 100, 0), unit("u3", null, 5, 6, 10, 0));

            Expansion e = DocumentForwardPlanner.expansion(units, 150, 1_600, 12_000);

            assertEquals(List.of("u1"), ids(e.included()));
            assertEquals(List.of("u2", "u3"), ids(e.remaining()), "a later unit that would fit is not skipped ahead to");
        }

        @Test
        void imagesCountAtTheirEstimate() {
            List<DocumentUnit> units = List.of(unit("u1", null, 1, 2, 100, 0), unit("u2", null, 3, 4, 100, 2));

            assertEquals(List.of("u1"), ids(DocumentForwardPlanner.expansion(units, 1_000, 1_600, 12_000).included()));
            assertEquals(List.of("u1", "u2"), ids(DocumentForwardPlanner.expansion(units, 1_000, 0, 12_000).included()));
        }

        @Test
        void theFirstUnitIsAlwaysTaken() {
            Expansion e = DocumentForwardPlanner.expansion(List.of(unit("u1", null, 1, 9, 50_000, 0)), 10, 0, 12_000);

            assertEquals(List.of("u1"), ids(e.included()));
        }

        @Test
        void aParentLargerThanAUnitIsReplacedByItsParts() {
            List<DocumentUnit> units = List.of(unit("u1", null, 1, 4, 20_000, 0), unit("u1.1", "u1", 1, 2, 10_000, 0),
                    unit("u1.2", "u1", 3, 4, 10_000, 0), unit("u2", null, 5, 6, 500, 0));

            Expansion e = DocumentForwardPlanner.expansion(units, 100_000, 0, 12_000);

            assertEquals(List.of("u1.1", "u1.2", "u2"), ids(e.included()));
        }

        @Test
        void aParentWithinAUnitIsSentWhole() {
            List<DocumentUnit> units = List.of(unit("u1", null, 1, 4, 2_000, 0), unit("u1.1", "u1", 1, 2, 1_000, 0),
                    unit("u1.2", "u1", 3, 4, 1_000, 0));

            assertEquals(List.of("u1"), ids(DocumentForwardPlanner.expansion(units, 100_000, 0, 12_000).included()));
        }

        @Test
        void noUnitsNothingToExpand() {
            assertTrue(DocumentForwardPlanner.expansion(List.of(), 100, 0, 100).included().isEmpty());
            assertTrue(DocumentForwardPlanner.expansion(null, 100, 0, 100).included().isEmpty());
        }
    }

    @Test
    void isPart() {
        assertFalse(DocumentForwardPlanner.isPart(null));
        assertFalse(DocumentForwardPlanner.isPart(WHOLE));
        assertTrue(DocumentForwardPlanner.isPart(PAGES));
        assertTrue(DocumentForwardPlanner.isPart(UNIT));
    }
}
