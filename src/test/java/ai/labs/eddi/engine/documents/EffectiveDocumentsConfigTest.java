/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.EmbeddedExtract;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.ImageMode;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.OnReady;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.PageRender;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.Promote;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.Split;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.Structure;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.SummaryImages;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableFormat;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.TableImage;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.UnitForm;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import ai.labs.eddi.modules.llm.model.DocumentsDesignJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

@DisplayName("EffectiveDocumentsConfig")
class EffectiveDocumentsConfigTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static DocumentsConfig parse(String json) throws Exception {
        return MAPPER.readValue(json, DocumentsConfig.class);
    }

    /**
     * Every default of the design's agent JSON (§14), as the plan's §3.5 lists them
     * — written out, not read from the code under test.
     */
    private static void assertDesignDefaults(EffectiveDocumentsConfig e) {
        assertDesignDefaults(e, null);
    }

    /**
     * @param imageMode
     *            {@code images.mode}: absent by default (WP-2b.2b) — the design
     *            JSON writes {@code EMBEDDED}, which turns image extraction on
     */
    private static void assertDesignDefaults(EffectiveDocumentsConfig e, ImageMode imageMode) {
        assertAll(() -> assertEquals(Structure.OFF, e.structure()),
                () -> assertEquals(new Split(Split.Strategy.AUTO, 10, 12000, 500, 60), e.split()),
                () -> assertEquals(UnitForm.AUTO, e.unitForm()),
                // images.mode has no "off" value: its default is absent (null), which takes no
                // image
                () -> assertEquals(new EffectiveDocumentsConfig.Images(imageMode, PageRender.NEVER, 20, 1568, 48, 110), e.images()),
                () -> assertEquals(new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.MARKDOWN, 60), e.tables()),
                () -> assertEquals(new EffectiveDocumentsConfig.Audio(false, 10, 2, 600), e.audio()),
                () -> assertEquals(new EffectiveDocumentsConfig.EmbeddedFiles(EmbeddedExtract.NONE, List.of()), e.embeddedFiles()),
                () -> assertEquals(new EffectiveDocumentsConfig.Derived(200, 52_428_800L), e.derived()),
                () -> assertEquals(new EffectiveDocumentsConfig.Sharing(false, false, 5, 10, 3), e.sharing()),
                () -> assertEquals(new EffectiveDocumentsConfig.Library(false, Promote.TOOL, List.of("self"), List.of(), true, 5, null),
                        e.library()),
                () -> assertNull(e.index().rag()),
                () -> assertEquals(80, e.large().thresholdPages()), () -> assertEquals(10_485_760L, e.large().thresholdBytes()),
                () -> assertFalse(e.large().processOnUpload()), () -> assertEquals(OnReady.NOTE, e.large().onReady()),
                () -> assertEquals(new EffectiveDocumentsConfig.Large.Summary(null, 300, 12, 4, 4, 5.00, SummaryImages.CAPTIONS),
                        e.large().summary()),
                () -> assertNull(e.bridge()));
    }

    private static Set<String> allKeysLive() {
        Set<String> live = new HashSet<>(DocumentsDesignJson.LEAF_KEYS);
        DocumentsDesignJson.NULL_IN_DESIGN.forEach(k -> live.add(k.get(0)));
        live.addAll(DocumentsDesignJson.BRIDGE_KEYS);
        return live;
    }

    @Nested
    @DisplayName("defaults")
    class Defaults {

        @Test
        @DisplayName("an absent block resolves to every design default, without warnings")
        void absentBlock() {
            var e = EffectiveDocumentsConfig.resolve(null, DocumentSettings.none());
            assertDesignDefaults(e);
            assertTrue(e.clampWarnings().isEmpty(), e.clampWarnings().toString());
            assertEquals(e, EffectiveDocumentsConfig.defaults());
        }

        @Test
        @DisplayName("the design JSON itself resolves to the same values when every key is live")
        void designJsonWhenLive() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse(DocumentsDesignJson.FULL), DocumentSettings.none(), allKeysLive());
            assertDesignDefaults(e, ImageMode.EMBEDDED);
            assertTrue(e.clampWarnings().isEmpty(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("WP-2b.2b: images.mode resolves from the designer or the operator default; absent, it is null")
        void imageMode() throws Exception {
            assertNull(EffectiveDocumentsConfig.resolve(parse("{\"images\":{\"maxPerUnit\":5}}"), DocumentSettings.none()).images().mode());
            var designer = EffectiveDocumentsConfig.resolve(parse("{\"images\":{\"mode\":\"EMBEDDED\",\"maxPerUnit\":5,\"minEdgePx\":0}}"),
                    DocumentSettings.none());
            assertEquals(ImageMode.EMBEDDED, designer.images().mode());
            assertEquals(5, designer.images().maxPerUnit());
            assertEquals(0, designer.images().minEdgePx());
            assertTrue(designer.clampWarnings().isEmpty(), designer.clampWarnings().toString());
            var operator = EffectiveDocumentsConfig.resolve(null,
                    DocumentSettings.of(Map.of("images.mode", "EMBEDDED", "images.maxEdgePx", "1024"), DocumentBounds.none()));
            assertEquals(ImageMode.EMBEDDED, operator.images().mode());
            assertEquals(1024, operator.images().maxEdgePx());
        }

        @Test
        @DisplayName("an empty block and empty nested blocks resolve to the defaults")
        void emptyBlocks() throws Exception {
            assertDesignDefaults(EffectiveDocumentsConfig.resolve(parse("{}"), DocumentSettings.none()));
            assertDesignDefaults(
                    EffectiveDocumentsConfig.resolve(parse("{\"split\":{},\"large\":{\"summary\":{}}}"), DocumentSettings.none()));
        }

        @Test
        @DisplayName("the validator's known names are exactly the Java enums' constants")
        void enumNamesAgree() {
            Map<String, Class<? extends Enum<?>>> enums = Map.ofEntries(Map.entry("structure", Structure.class),
                    Map.entry("split.strategy", Split.Strategy.class), Map.entry("unitForm", UnitForm.class),
                    Map.entry("images.mode", ImageMode.class), Map.entry("images.pageRender", PageRender.class),
                    Map.entry("tables.image", TableImage.class), Map.entry("tables.format", TableFormat.class),
                    Map.entry("embeddedFiles.extract", EmbeddedExtract.class), Map.entry("library.promote", Promote.class),
                    Map.entry("large.onReady", OnReady.class), Map.entry("large.summary.images", SummaryImages.class));
            enums.forEach((path, type) -> assertEquals(
                    Arrays.stream(type.getEnumConstants()).map(Enum::name).collect(Collectors.toSet()),
                    DocumentsConfigValidator.knownValues(path), path));
        }
    }

    @Nested
    @DisplayName("not available in this version")
    class NotLive {

        @Test
        @DisplayName("a stored key that is not live resolves to off, with one warning naming it")
        void storedNonLiveKeyIsIgnored() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"embeddedFiles\":{\"mimeTypes\":[\"application/xml\"]}}"), DocumentSettings.none());
            assertTrue(e.embeddedFiles().mimeTypes().isEmpty());
            assertEquals(List.of("documents.embeddedFiles.mimeTypes is not available in this version and is ignored"), e.clampWarnings());
        }

        @Test
        @DisplayName("every design key set to a non-default value is ignored while not live")
        void everythingIgnored() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("""
                    {"embeddedFiles":{"mimeTypes":["application/xml"]},"bridge":{}}
                    """), DocumentSettings.none());
            assertDesignDefaults(e);
            // structure=AUTO_EXPAND and unitForm are live since WP-2b.3, library.memoryCard
            // since WP-5a.3, tables.format and tables.maxInlineRows since WP-8.3,
            // library.scopes=team since WP-5b.2, library.retentionDays since WP-5a.4; an
            // empty bridge block sets nothing
            // since WP-8.2. index.rag is live since WP-6.2 (indexRagLive).
            assertEquals(1, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("index.rag is live since WP-6.2: it resolves without a warning, beside keys that are still ignored")
        void indexRagLive() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"index\":{\"rag\":\"x\"}}"), DocumentSettings.none());
            assertEquals("x", e.index().rag());
            assertEquals(List.of(), e.clampWarnings());

            var mixed = EffectiveDocumentsConfig.resolve(parse("""
                    {"index":{"rag":"x"},"embeddedFiles":{"mimeTypes":["application/xml"]}}
                    """), DocumentSettings.none());
            assertEquals("x", mixed.index().rag());
            assertEquals(1, mixed.clampWarnings().size(), mixed.clampWarnings().toString());
        }

        @Test
        @DisplayName("tables.format and tables.maxInlineRows are live since WP-8.3")
        void tableKeysLive() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"tables\":{\"format\":\"JSON\",\"maxInlineRows\":5}}"), DocumentSettings.none());
            assertEquals(new EffectiveDocumentsConfig.Tables(TableImage.NEVER, TableFormat.JSON, 5), e.tables());
            assertTrue(e.clampWarnings().isEmpty(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("an operator default for a key that is not live is ignored too")
        void operatorDefaultForNonLiveKey() {
            var settings = DocumentSettings.of(Map.of("embeddedFiles.mimeTypes", "application/xml"), DocumentBounds.none());
            var e = EffectiveDocumentsConfig.resolve(null, settings);
            assertTrue(e.embeddedFiles().mimeTypes().isEmpty());
            assertEquals(List.of("eddi.documents.defaults.embeddedFiles.mimeTypes configures a key that is not available in this version"
                    + " and is ignored"), e.clampWarnings());
        }

        @Test
        @DisplayName("WP-5a.2/5a.3/5b.2: library.enabled, promote, the scopes self, global and team, teams and the card keys resolve")
        void libraryKeys() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("""
                    {"library":{"enabled":true,"promote":"NEVER","scopes":["self","global"]}}
                    """), DocumentSettings.none());
            assertEquals(new EffectiveDocumentsConfig.Library(true, Promote.NEVER, List.of("self", "global"), List.of(), true, 5, null),
                    e.library());
            assertEquals(List.of(), e.clampWarnings());

            var withTeam = EffectiveDocumentsConfig.resolve(parse("""
                    {"library":{"enabled":true,"scopes":["self","team"],"memoryCard":false,"maxCardsRecalled":2,"retentionDays":30}}
                    """), DocumentSettings.none());
            // The team scope is live since WP-5b.2, retentionDays since WP-5a.4.
            assertEquals(new EffectiveDocumentsConfig.Library(true, Promote.TOOL, List.of("self", "team"), List.of(), false, 2, 30),
                    withTeam.library());
            assertEquals(0, withTeam.clampWarnings().size(), withTeam.clampWarnings().toString());
        }

        @Test
        @DisplayName("a value-level live entry admits only that value")
        void valueLevel() throws Exception {
            Set<String> live = Set.of("structure=ON_DEMAND");
            assertEquals(Structure.ON_DEMAND,
                    EffectiveDocumentsConfig.resolve(parse("{\"structure\":\"ON_DEMAND\"}"), DocumentSettings.none(), live).structure());
            var e = EffectiveDocumentsConfig.resolve(parse("{\"structure\":\"AUTO_EXPAND\"}"), DocumentSettings.none(), live);
            assertEquals(Structure.OFF, e.structure());
            assertEquals(1, e.clampWarnings().size());
        }
    }

    @Nested
    @DisplayName("withContextLimit (WP-2b.3): maxUnitTokens never above the task's maxContextTokens")
    class ContextLimit {

        @Test
        @DisplayName("no cap, -1 or 0 leaves the split as configured")
        void noCap() {
            var e = EffectiveDocumentsConfig.defaults();
            assertSame(e, e.withContextLimit(null));
            assertSame(e, e.withContextLimit(-1));
            assertSame(e, e.withContextLimit(0));
        }

        @Test
        @DisplayName("a cap below maxUnitTokens clamps it, and minUnitTokens with it")
        void clamps() {
            var e = EffectiveDocumentsConfig.defaults().withContextLimit(4_000);
            assertEquals(new Split(Split.Strategy.AUTO, 10, 4_000, 500, 60), e.split());
            assertEquals(Structure.OFF, e.structure());
            assertEquals(new Split(Split.Strategy.AUTO, 10, 300, 300, 60), EffectiveDocumentsConfig.defaults().withContextLimit(300).split());
        }

        @Test
        @DisplayName("a cap at or above maxUnitTokens changes nothing")
        void capAbove() {
            var e = EffectiveDocumentsConfig.defaults();
            assertSame(e, e.withContextLimit(12_000));
            assertSame(e, e.withContextLimit(100_000));
        }
    }

    @Nested
    @DisplayName("designer → operator default → built-in, then the bound")
    class Precedence {

        private static final Set<String> LIVE = Set.of("split.maxUnitTokens", "large.summary.maxCostPerDocument", "large.onReady",
                "library.scopes", "library.retentionDays");

        @Test
        @DisplayName("an operator default wins over the built-in default")
        void operatorDefaultWins() {
            var settings = DocumentSettings.of(Map.of("split.maxUnitTokens", "8000"), DocumentBounds.none());
            var e = EffectiveDocumentsConfig.resolve(null, settings, LIVE);
            assertEquals(8000, e.split().maxUnitTokens());
            assertTrue(e.clampWarnings().isEmpty());
        }

        @Test
        @DisplayName("a designer value wins over the operator default")
        void designerWins() throws Exception {
            var settings = DocumentSettings.of(Map.of("split.maxUnitTokens", "8000"), DocumentBounds.none());
            var e = EffectiveDocumentsConfig.resolve(parse("{\"split\":{\"maxUnitTokens\":4000}}"), settings, LIVE);
            assertEquals(4000, e.split().maxUnitTokens());
        }

        @Test
        @DisplayName("a bound clamps the operator default and the designer value, with a warning each")
        void boundClampsBoth() throws Exception {
            var bounds = DocumentBounds.of(Map.of("split.maxUnitTokens", 6000));
            var fromDefault = EffectiveDocumentsConfig.resolve(null, DocumentSettings.of(Map.of("split.maxUnitTokens", "8000"), bounds), LIVE);
            assertEquals(6000, fromDefault.split().maxUnitTokens());
            assertEquals(1, fromDefault.clampWarnings().size());
            assertTrue(fromDefault.clampWarnings().get(0).contains("above the operator bound of 6000"), fromDefault.clampWarnings().toString());

            var fromDesigner = EffectiveDocumentsConfig.resolve(parse("{\"split\":{\"maxUnitTokens\":9000}}"),
                    DocumentSettings.of(Map.of(), bounds), LIVE);
            assertEquals(6000, fromDesigner.split().maxUnitTokens());
            assertEquals(1, fromDesigner.clampWarnings().size());
        }

        @Test
        @DisplayName("a bound also clamps the built-in default (an operator who sets the bound below it)")
        void boundClampsBuiltIn() {
            var e = EffectiveDocumentsConfig.resolve(null, DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("split.maxUnitTokens", 6000))),
                    LIVE);
            assertEquals(6000, e.split().maxUnitTokens());
        }

        @Test
        @DisplayName("WP-4b.2: the summary's operator bounds are its defaults, raised or lowered, without a clamp warning")
        void summaryBoundsAreDefaults() {
            var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", 2.5,
                    "large.summary.reduceFanIn", 20, "large.summary.leafOutputTokens", 150, "large.summary.maxLevels", 3,
                    "large.summary.maxParallelUnits", 8)));
            var e = EffectiveDocumentsConfig.resolve(null, settings);
            assertEquals(2.5, e.large().summary().maxCostPerDocument());
            assertEquals(20, e.large().summary().reduceFanIn());
            assertEquals(150, e.large().summary().leafOutputTokens());
            assertEquals(3, e.large().summary().maxLevels());
            assertEquals(8, e.large().summary().maxParallelUnits());
            assertTrue(e.clampWarnings().isEmpty(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("a dollar value is clamped as a dollar value")
        void dollarClamp() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":12.5}}}"),
                    DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", 5.0))), LIVE);
            assertEquals(5.0, e.large().summary().maxCostPerDocument());
        }

        @Test
        @DisplayName("an operator list default is comma-separated")
        void listDefault() {
            var e = EffectiveDocumentsConfig.resolve(null, DocumentSettings.of(Map.of("library.scopes", "self, global"), DocumentBounds.none()),
                    LIVE);
            assertEquals(List.of("self", "global"), e.library().scopes());
        }
    }

    @Nested
    @DisplayName("never throws")
    class NeverThrows {

        private static final Set<String> LIVE = Set.of("split.maxUnitTokens", "large.onReady", "library.scopes", "library.retentionDays",
                "audio.extract");

        @Test
        @DisplayName("an unknown stored enum name resolves to the built-in, with a warning")
        void unknownEnum() throws Exception {
            var e = assertDoesNotThrow(
                    () -> EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"onReady\":\"CONTINUE\"}}"), DocumentSettings.none(), LIVE));
            assertEquals(OnReady.NOTE, e.large().onReady());
            assertEquals(List.of("documents.large.onReady has an unknown value and is ignored"), e.clampWarnings());
        }

        @Test
        @DisplayName("unknown list elements are dropped, with a warning")
        void unknownListElements() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"library\":{\"scopes\":[\"self\",\"world\"]}}"), DocumentSettings.none(), LIVE);
            assertEquals(List.of("self"), e.library().scopes());
            assertEquals(1, e.clampWarnings().size());
        }

        @Test
        @DisplayName("negative stored numbers fall back to the default, with a warning")
        void negativeNumbers() throws Exception {
            var e = EffectiveDocumentsConfig.resolve(parse("{\"split\":{\"maxUnitTokens\":-5},\"library\":{\"retentionDays\":-1}}"),
                    DocumentSettings.none(), LIVE);
            assertEquals(12000, e.split().maxUnitTokens());
            assertNull(e.library().retentionDays());
            assertEquals(2, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("unparsable operator defaults are ignored, with a warning each")
        void badOperatorDefaults() {
            var settings = DocumentSettings.of(Map.of("split.maxUnitTokens", "lots", "large.onReady", "LATER", "audio.extract", "yes"),
                    DocumentBounds.none());
            var e = assertDoesNotThrow(() -> EffectiveDocumentsConfig.resolve(null, settings, LIVE));
            assertEquals(12000, e.split().maxUnitTokens());
            assertEquals(OnReady.NOTE, e.large().onReady());
            assertFalse(e.audio().extract());
            assertEquals(3, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("a null element in a stored closed-name list is dropped, not thrown on")
        void nullListElement() throws Exception {
            var e = assertDoesNotThrow(
                    () -> EffectiveDocumentsConfig.resolve(parse("{\"library\":{\"scopes\":[\"self\",null]}}"), DocumentSettings.none(), LIVE));
            assertEquals(List.of("self"), e.library().scopes());
            assertEquals(1, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("an operator default or bound lookup that throws counts as unset, with a warning")
        void failingOperatorLookups() {
            var settings = spy(DocumentSettings.none());
            doThrow(new IllegalStateException("config")).when(settings).defaultFor("split.maxUnitTokens");
            doThrow(new IllegalStateException("config")).when(settings).bounds();

            var e = assertDoesNotThrow(() -> EffectiveDocumentsConfig.resolve(null, settings, LIVE));

            assertEquals(12000, e.split().maxUnitTokens());
            assertTrue(e.clampWarnings().contains("eddi.documents.defaults.split.maxUnitTokens cannot be read and is ignored"),
                    e.clampWarnings().toString());
            assertTrue(e.clampWarnings().contains("the operator bounds cannot be read and are ignored"), e.clampWarnings().toString());
            assertEquals(2, e.clampWarnings().size(), e.clampWarnings().toString());
        }
    }

    @Nested
    @DisplayName("save and deploy agree")
    class SaveAndDeployAgree {

        @Test
        @DisplayName("a byte count above 2^53 stays exact, and is clamped exactly to its bound")
        void exactLongs() throws Exception {
            Set<String> live = Set.of("derived.maxBytesPerSource");
            var exact = EffectiveDocumentsConfig.resolve(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740995}}"), DocumentSettings.none(),
                    live);
            assertEquals(9_007_199_254_740_995L, exact.derived().maxBytesPerSource());
            assertTrue(exact.clampWarnings().isEmpty(), exact.clampWarnings().toString());

            var bounded = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("derived.maxBytesPerSource", 9_007_199_254_740_992L)));
            var clamped = EffectiveDocumentsConfig.resolve(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740993}}"), bounded, live);
            assertEquals(9_007_199_254_740_992L, clamped.derived().maxBytesPerSource());
            assertEquals(1, clamped.clampWarnings().size(), clamped.clampWarnings().toString());

            // A bound that a double cannot represent (2^53 + 1) is kept exactly: a value
            // equal to it passes, one above it is clamped to it, not to 2^53.
            var odd = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("derived.maxBytesPerSource", 9_007_199_254_740_993L)));
            var atBound = EffectiveDocumentsConfig.resolve(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740993}}"), odd, live);
            assertEquals(9_007_199_254_740_993L, atBound.derived().maxBytesPerSource());
            assertTrue(atBound.clampWarnings().isEmpty(), atBound.clampWarnings().toString());
            var aboveBound = EffectiveDocumentsConfig.resolve(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740995}}"), odd, live);
            assertEquals(9_007_199_254_740_993L, aboveBound.derived().maxBytesPerSource());
        }

        @Test
        @DisplayName("a fractional bound clamps a count down, never up: 0.99999999999999999 allows 0")
        void countBoundIsFloored() {
            var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("split.maxUnitTokens", new BigDecimal("0.99999999999999999"))));
            var e = EffectiveDocumentsConfig.resolve(null, settings, Set.of("split.maxUnitTokens"));
            assertEquals(0, e.split().maxUnitTokens());
            assertEquals(1, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("a bound above the range of double does not break resolution")
        void boundAboveDoubleRange() throws Exception {
            var settings = DocumentSettings.of(Map.of(),
                    DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", new BigDecimal("1E309"))));
            var e = EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":12.5}}}"), settings,
                    Set.of("large.summary.maxCostPerDocument"));

            assertEquals(12.5, e.large().summary().maxCostPerDocument());
        }

        @Test
        @DisplayName("a dollar value clamped to a bound a double cannot hold does not exceed that bound")
        void doubleClampStaysAtOrBelowBound() throws Exception {
            BigDecimal bound = new BigDecimal("4.99999999999999999"); // the nearest double is 5.0
            var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", bound)));
            var e = EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":12.5}}}"), settings,
                    Set.of("large.summary.maxCostPerDocument"));
            double clamped = e.large().summary().maxCostPerDocument();
            assertTrue(new BigDecimal(clamped).compareTo(bound) <= 0, () -> "clamped to " + clamped);
            assertEquals(Math.nextDown(5.0), clamped);
        }

        @Test
        @DisplayName("a value written at the bound is accepted silently, and its double never lies above the bound")
        void valueAtBoundStaysAtOrBelowExactly() throws Exception {
            BigDecimal bound = new BigDecimal("0.1"); // the double 0.1 is slightly above 0.1
            var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", bound)));
            var e = EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":0.1}}}"), settings,
                    Set.of("large.summary.maxCostPerDocument"));
            double clamped = e.large().summary().maxCostPerDocument();
            assertTrue(new BigDecimal(clamped).compareTo(bound) <= 0, () -> "resolved to " + new BigDecimal(clamped));
            assertTrue(e.clampWarnings().isEmpty(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("a stored blank reference to a key that is not available is reported; a live blank is unset, silently")
        void blankReference() throws Exception {
            var notLive = EffectiveDocumentsConfig.resolve(parse("{\"index\":{\"rag\":\" \"}}"), DocumentSettings.none(), Set.of());
            assertNull(notLive.index().rag());
            assertEquals(List.of("documents.index.rag is not available in this version and is ignored"), notLive.clampWarnings());

            var live = EffectiveDocumentsConfig.resolve(parse("{\"index\":{\"rag\":\" \"}}"), DocumentSettings.none(), Set.of("index.rag"));
            assertNull(live.index().rag());
            assertTrue(live.clampWarnings().isEmpty(), live.clampWarnings().toString());
        }

        @Test
        @DisplayName("a negative stored value falls back to the default, which is still bounded")
        void negativeFallbackIsBounded() throws Exception {
            var bounded = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("split.maxUnitTokens", 6000, "derived.maxBytesPerSource", 1000L)));
            var e = EffectiveDocumentsConfig.resolve(parse("{\"split\":{\"maxUnitTokens\":-5},\"derived\":{\"maxBytesPerSource\":-1}}"), bounded,
                    Set.of("split.maxUnitTokens", "derived.maxBytesPerSource"));
            assertEquals(6000, e.split().maxUnitTokens());
            assertEquals(1000L, e.derived().maxBytesPerSource());
            assertEquals(4, e.clampWarnings().size(), e.clampWarnings().toString());
        }

        @Test
        @DisplayName("an operator default for the bridge block is reported, and never turns it on")
        void bridgeDefault() {
            var settings = DocumentSettings.of(Map.of("bridge", "{}"), DocumentBounds.none());
            var e = EffectiveDocumentsConfig.resolve(null, settings, Set.of("bridge"));
            assertNull(e.bridge());
            assertEquals(1, e.clampWarnings().size(), e.clampWarnings().toString());
            assertTrue(e.clampWarnings().get(0).startsWith("eddi.documents.defaults.bridge "), e.clampWarnings().get(0));
        }

        @Test
        @DisplayName("a stored enum name must match exactly, as at save; an operator default is trimmed")
        void exactEnumNames() throws Exception {
            Set<String> live = Set.of("large.onReady");
            var padded = EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"onReady\":\" NONE \"}}"), DocumentSettings.none(), live);
            assertEquals(OnReady.NOTE, padded.large().onReady());
            assertEquals(List.of("documents.large.onReady has an unknown value and is ignored"), padded.clampWarnings());

            assertEquals(OnReady.NONE, EffectiveDocumentsConfig.resolve(parse("{\"large\":{\"onReady\":\"NONE\"}}"), DocumentSettings.none(), live)
                    .large().onReady());
            var fromDefault = EffectiveDocumentsConfig.resolve(null, DocumentSettings.of(Map.of("large.onReady", " NONE "), DocumentBounds.none()),
                    live);
            assertEquals(OnReady.NONE, fromDefault.large().onReady());
        }

        @Test
        @DisplayName("explicit bounds skip a negative or non-finite value, as configured ones do; zero is a bound")
        void explicitBoundsValidated() {
            var bounds = DocumentBounds.of(Map.of("a", -1, "b", Double.NaN, "c", Double.POSITIVE_INFINITY, "d", 0));
            assertTrue(bounds.boundFor("a").isEmpty());
            assertTrue(bounds.boundFor("b").isEmpty());
            assertTrue(bounds.boundFor("c").isEmpty());
            assertEquals(0, BigDecimal.ZERO.compareTo(bounds.boundFor("d").orElseThrow()));
        }
    }
}
