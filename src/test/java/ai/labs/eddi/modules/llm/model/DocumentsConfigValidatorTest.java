/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.engine.documents.DocumentBounds;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("DocumentsConfigValidator")
class DocumentsConfigValidatorTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATH = "langchain.task[0].documents";

    private static DocumentsConfig parse(String json) throws Exception {
        return MAPPER.readValue(json, DocumentsConfig.class);
    }

    private static Set<String> allKeysLive() {
        Set<String> live = new HashSet<>(DocumentsDesignJson.LEAF_KEYS);
        DocumentsDesignJson.NULL_IN_DESIGN.forEach(k -> live.add(k.get(0)));
        live.addAll(DocumentsDesignJson.BRIDGE_KEYS);
        return live;
    }

    /** Each leaf key of the design JSON with its design value, as raw JSON. */
    static Stream<List<String>> designLeaves() throws Exception {
        var tree = MAPPER.readTree(DocumentsDesignJson.FULL);
        Stream<List<String>> withValues = DocumentsDesignJson.LEAF_KEYS.stream().map(path -> {
            var node = tree;
            for (String part : path.split("\\.")) {
                node = node.get(part);
            }
            return List.of(path, node.toString());
        });
        return Stream.concat(withValues, DocumentsDesignJson.NULL_IN_DESIGN.stream());
    }

    /** The design leaves whose key is not available in this version. */
    static Stream<List<String>> nonLiveDesignLeaves() throws Exception {
        // Live as a key, or with this value: structure=OFF is live, AUTO_EXPAND is not.
        return designLeaves().filter(leaf -> !liveWithDesignValue(leaf));
    }

    @Test
    @DisplayName("a bridge price above the range is refused, naming the field")
    void bridgePriceAboveTheRange() throws Exception {
        var config = parse("{\"bridge\":{\"images\":{\"type\":\"openai\",\"inputPricePer1M\":1e12},"
                + "\"audio\":{\"type\":\"openai\",\"pricePerMinute\":1e12}}}");
        var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH));
        assertTrue(e.getMessage().contains(PATH + ".bridge.images.inputPricePer1M must be a number between 0 and 10000"), e.getMessage());
        assertTrue(e.getMessage().contains(PATH + ".bridge.audio.pricePerMinute must be a number between 0 and 100 "), e.getMessage());
    }

    /** The design leaves whose key is available in this version. */
    static Stream<List<String>> liveDesignLeaves() throws Exception {
        return designLeaves().filter(DocumentsConfigValidatorTest::liveWithDesignValue);
    }

    private static boolean liveWithDesignValue(List<String> leaf) {
        try {
            return DocumentsConfigValidator.isLive(leaf.get(0), MAPPER.readTree(leaf.get(1)), DocumentsConfigValidator.LIVE_KEYS);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Every property Jackson would accept on the class, as dotted leaf paths:
     * nested {@code DocumentsConfig} types are walked; a map is a leaf.
     */
    private static void declaredLeaves(Class<?> type, String prefix, Set<String> out) {
        var bean = MAPPER.getDeserializationConfig().introspect(MAPPER.constructType(type));
        for (var property : bean.findProperties()) {
            String path = prefix + property.getName();
            Class<?> raw = property.getRawPrimaryType();
            if (raw.getName().startsWith(DocumentsConfig.class.getName() + "$")) {
                declaredLeaves(raw, path + ".", out);
            } else {
                out.add(path);
            }
        }
    }

    @Test
    @DisplayName("the declared properties are exactly the design's keys, set or not")
    void declaredPropertiesMatchTheDesign() {
        Set<String> expected = new HashSet<>(DocumentsDesignJson.LEAF_KEYS);
        DocumentsDesignJson.NULL_IN_DESIGN.forEach(k -> expected.add(k.get(0)));
        expected.addAll(DocumentsDesignJson.BRIDGE_KEYS);
        Set<String> declared = new HashSet<>();
        declaredLeaves(DocumentsConfig.class, "", declared);
        assertEquals(expected, declared);
    }

    @Test
    @DisplayName("the class carries every key of the design JSON — and no more")
    void classCoversTheDesignShape() throws Exception {
        var keys = DocumentsConfigValidator.setKeys(parse(DocumentsDesignJson.FULL)).keySet();
        assertEquals(Set.copyOf(DocumentsDesignJson.LEAF_KEYS), keys);

        var bridge = DocumentsConfigValidator.setKeys(parse(DocumentsDesignJson.BRIDGE_SET)).keySet();
        assertEquals(Set.copyOf(DocumentsDesignJson.BRIDGE_KEYS), bridge);
        for (var nullKey : DocumentsDesignJson.NULL_IN_DESIGN) {
            var one = DocumentsConfigValidator.setKeys(parse(DocumentsDesignJson.withOnly(nullKey.get(0), nullKey.get(1)))).keySet();
            assertEquals(Set.of(nullKey.get(0)), one, nullKey.get(0));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("ai.labs.eddi.modules.llm.model.DocumentsConfigValidatorTest#liveDesignLeaves")
    @DisplayName("every live key saves at its design default, within the deployment's built-in bounds")
    void liveLeafSavesAtItsDefault(List<String> leaf) throws Exception {
        var config = parse(DocumentsDesignJson.withOnly(leaf.get(0), leaf.get(1)));
        // index.rag (live since WP-6.2) must also name an eligible document index; the
        // lookup stands in for the RAG store, which this test has no container for.
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH, DocumentsConfigValidator.LIVE_KEYS,
                DocumentBounds.current(), () -> reference -> eligibleIndex()));
    }

    @Test
    @DisplayName("WP-1.2: a sharing count above its built-in bound is refused at save, naming the property")
    void sharingAboveTheBuiltInBoundIsRefused() throws Exception {
        var config = parse("{\"sharing\":{\"maxDepth\":4}}");
        var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH));
        assertEquals(PATH + ".sharing.maxDepth is 4, above the operator bound of 3 (eddi.documents.sharing.max-depth)", e.getMessage());
    }

    @Test
    @DisplayName("WP-1.2 makes the four delegation-sharing keys live; WP-7.4 adds sharing.handoff")
    void delegationSharingKeysAreLive() {
        // containsAll, not equals: LIVE_KEYS is append-only, and later packages add to
        // it.
        assertTrue(DocumentsConfigValidator.LIVE_KEYS
                .containsAll(Set.of("sharing.delegation", "sharing.maxFilesPerShare", "sharing.maxSharesPerTurn", "sharing.maxDepth")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.contains("sharing.handoff"), DocumentsConfigValidator.LIVE_KEYS.toString());
    }

    @Test
    @DisplayName("WP-2b.2b makes images.mode, maxPerUnit, maxEdgePx and minEdgePx live")
    void embeddedImageKeysAreLive() {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS
                .containsAll(Set.of("images.mode", "images.maxPerUnit", "images.maxEdgePx", "images.minEdgePx")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
    }

    @Test
    @DisplayName("WP-2b.4 makes images.pageRender, images.renderDpi and tables.image live; renderDpi is bounded by render.max-dpi")
    void renderKeysAreLive() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.containsAll(Set.of("images.pageRender", "images.renderDpi", "tables.image")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        DocumentsConfigValidator.validate(parse("{\"images\":{\"pageRender\":\"SCANNED\",\"renderDpi\":200},\"tables\":{\"image\":\"ALWAYS\"}}"),
                PATH);
        var tooSharp = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"images\":{\"renderDpi\":201}}"), PATH));
        assertTrue(tooSharp.getMessage().contains("eddi.documents.render.max-dpi"), tooSharp.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"images\":{\"pageRender\":\"SOMETIMES\"}}"), PATH));
    }

    @Test
    @DisplayName("WP-8.3 makes tables.format and tables.maxInlineRows live; an unknown format and a negative row count are refused")
    void tableKeysAreLive() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.containsAll(Set.of("tables.format", "tables.maxInlineRows")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        DocumentsConfigValidator.validate(parse("{\"tables\":{\"format\":\"CSV\",\"maxInlineRows\":40,\"image\":\"LOW_CONFIDENCE\"}}"), PATH);
        assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"tables\":{\"format\":\"XLSX\"}}"), PATH));
        assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"tables\":{\"maxInlineRows\":-1}}"), PATH));
    }

    @Test
    @DisplayName("WP-8.1 makes the four audio keys live; embedded-file extraction stays unavailable")
    void audioKeysAreLive() {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS
                .containsAll(Set.of("audio.extract", "audio.maxFiles", "audio.maxPerUnit", "audio.maxDurationSeconds")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        assertTrue(!DocumentsConfigValidator.LIVE_KEYS.contains("embeddedFiles.extract"), DocumentsConfigValidator.LIVE_KEYS.toString());
        assertTrue(!DocumentsConfigValidator.LIVE_KEYS.contains("embeddedFiles.mimeTypes"), DocumentsConfigValidator.LIVE_KEYS.toString());
    }

    @Test
    @DisplayName("WP-2b.3 makes structure=AUTO_EXPAND and unitForm live; both save")
    void autoExpandAndUnitFormAreLive() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.containsAll(Set.of("structure=AUTO_EXPAND", "unitForm")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        DocumentsConfigValidator.validate(parse("{\"structure\":\"AUTO_EXPAND\",\"unitForm\":\"BLOCKS\"}"), PATH);
        DocumentsConfigValidator.validate(parse("{\"unitForm\":\"AUTO\"}"), PATH);
        assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(parse("{\"unitForm\":\"NATIVE\"}"), PATH));
    }

    @Test
    @DisplayName("WP-5a.2 makes library.enabled, library.promote and the scopes self and global live, WP-5b.2 team and library.teams; "
            + "WP-5a.4 retentionDays")
    void libraryKeysAreLive() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS
                .containsAll(Set.of("library.enabled", "library.promote", "library.scopes=self", "library.scopes=global",
                        "library.scopes=team", "library.teams")),
                DocumentsConfigValidator.LIVE_KEYS.toString());
        for (String notYet : List.of("library.scopes")) {
            assertTrue(!DocumentsConfigValidator.LIVE_KEYS.contains(notYet), notYet);
        }
        assertDoesNotThrow(() -> DocumentsConfigValidator
                .validate(parse("{\"library\":{\"enabled\":true,\"promote\":\"NEVER\",\"scopes\":[\"self\",\"global\"]}}"), PATH));
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"library\":{\"promote\":\"TOOL\"}}"), PATH));
        assertDoesNotThrow(() -> DocumentsConfigValidator
                .validate(parse("{\"library\":{\"scopes\":[\"self\",\"team\"],\"teams\":[\"team:engineering\"]}}"), PATH));
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":30}}"), PATH));
        var promote = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"library\":{\"promote\":\"ALWAYS\"}}"), PATH));
        assertTrue(promote.getMessage().contains("unknown value 'ALWAYS' (known: NEVER, TOOL)"), promote.getMessage());
    }

    @Test
    @DisplayName("WP-5a.3 makes library.memoryCard and library.maxCardsRecalled live; maxCardsRecalled is bounded (built-in 5)")
    void memoryCardKeysAreLive() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.containsAll(Set.of("library.memoryCard", "library.maxCardsRecalled")));
        assertDoesNotThrow(() -> DocumentsConfigValidator
                .validate(parse("{\"library\":{\"enabled\":true,\"memoryCard\":false,\"maxCardsRecalled\":3}}"), PATH));
        var tooMany = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"library\":{\"maxCardsRecalled\":6}}"), PATH));
        assertTrue(tooMany.getMessage().contains("library.maxCardsRecalled"), tooMany.getMessage());
    }

    @Test
    @DisplayName("WP-5a.4 makes library.retentionDays live, bounded by retention-days.max (built-in 730)")
    void retentionDaysIsLiveAndBounded() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.contains("library.retentionDays"));
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":30}}"), PATH));
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":730}}"), PATH));
        var tooLong = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":731}}"), PATH));
        assertTrue(tooLong.getMessage().contains("library.retentionDays is 731, above the operator bound of 730"
                + " (eddi.documents.library.retention-days.max)"), tooLong.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":-1}}"), PATH));
    }

    @Test
    @DisplayName("WP-5a.4: retentionDays 0 (keep until removed) is refused unless the operator allows unlimited retention")
    void unlimitedRetentionNeedsTheOperator() throws Exception {
        var unlimited = parse("{\"library\":{\"retentionDays\":0}}");
        var refused = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(unlimited, PATH, DocumentsConfigValidator.LIVE_KEYS, DocumentBounds.current(),
                        () -> ref -> null, () -> false));
        assertEquals(PATH + ".library.retentionDays is 0 (keep until removed), which this deployment does not allow "
                + "(eddi.documents.library.retention.allow-unlimited is not true); set a number of days", refused.getMessage());
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(unlimited, PATH, DocumentsConfigValidator.LIVE_KEYS,
                DocumentBounds.current(), () -> ref -> null, () -> true));
        assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(unlimited, PATH),
                "the shipped default does not allow it");
        assertDoesNotThrow(
                () -> DocumentsConfigValidator.validate(parse("{\"library\":{\"retentionDays\":1}}"), PATH, DocumentsConfigValidator.LIVE_KEYS,
                        DocumentBounds.current(), () -> ref -> null, () -> {
                            throw new AssertionError("read only for 0");
                        }));
    }

    @Nested
    @DisplayName("not available in this version")
    class NotLive {

        @ParameterizedTest(name = "{0}")
        @MethodSource("ai.labs.eddi.modules.llm.model.DocumentsConfigValidatorTest#nonLiveDesignLeaves")
        @DisplayName("every leaf key that is not live is refused when set, even to its default")
        void everyLeafIsRefused(List<String> leaf) throws Exception {
            var config = parse(DocumentsDesignJson.withOnly(leaf.get(0), leaf.get(1)));
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH));
            assertEquals(PATH + "." + leaf.get(0) + " is not available in this version", e.getMessage());
        }

        @ParameterizedTest(name = "{0}")
        @MethodSource("ai.labs.eddi.modules.llm.model.DocumentsConfigValidatorTest#designLeaves")
        @DisplayName("every leaf key is accepted once live")
        void everyLeafIsAcceptedOnceLive(List<String> leaf) throws Exception {
            var config = parse(DocumentsDesignJson.withOnly(leaf.get(0), leaf.get(1)));
            // index.rag, once live, must also name an eligible document index.
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH, Set.of(leaf.get(0)), DocumentBounds.none(),
                    () -> reference -> eligibleIndex()));
        }

        @ParameterizedTest
        @ValueSource(strings = {"{}", "{\"split\":{}}", "{\"large\":{\"summary\":{}}}", "{\"index\":{\"rag\":null}}",
                "{\"bridge\":null}"})
        @DisplayName("an absent block, an empty block and explicit nulls set nothing and are accepted")
        void emptyIsAccepted(String json) throws Exception {
            var config = parse(json);
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH));
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(null, PATH));
        }

        @Test
        @DisplayName("the whole design JSON is accepted when every key is live — its defaults are known names")
        void wholeDesignAcceptedWhenLive() throws Exception {
            var config = parse(DocumentsDesignJson.FULL);
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH, allKeysLive(), DocumentBounds.none()));
        }

        @Test
        @DisplayName("a value-level entry makes only that value available")
        void valueLevelLiveness() throws Exception {
            Set<String> live = Set.of("structure=ON_DEMAND");
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"structure\":\"ON_DEMAND\"}"), PATH, live,
                    DocumentBounds.none()));
            var e = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(parse("{\"structure\":\"AUTO_EXPAND\"}"), PATH, live, DocumentBounds.none()));
            assertTrue(e.getMessage().endsWith("structure is not available in this version"), e.getMessage());
        }

        @Test
        @DisplayName("a list is available only if each element is")
        void listValueLevelLiveness() throws Exception {
            Set<String> live = Set.of("library.scopes=self", "library.scopes=global");
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"library\":{\"scopes\":[\"self\",\"global\"]}}"), PATH,
                    live, DocumentBounds.none()));
            assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"library\":{\"scopes\":[\"self\",\"team\"]}}"), PATH, live, DocumentBounds.none()));
        }
    }

    @Nested
    @DisplayName("values")
    class Values {

        @Test
        @DisplayName("an unknown enum name is refused, naming the known ones")
        void unknownEnum() throws Exception {
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"split\":{\"strategy\":\"CHAPTERS\"}}"), PATH, Set.of("split.strategy"), DocumentBounds.none()));
            assertEquals(PATH + ".split.strategy has unknown value 'CHAPTERS' (known: AUTO, HEADINGS, OUTLINE, PAGES)", e.getMessage());
        }

        @Test
        @DisplayName("an unknown list element is refused")
        void unknownListElement() throws Exception {
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"library\":{\"scopes\":[\"self\",\"world\"]}}"), PATH, Set.of("library.scopes"), DocumentBounds.none()));
            assertTrue(e.getMessage().contains("unknown value 'world'"), e.getMessage());
        }

        @Test
        @DisplayName("onReady CONTINUE is not a value in this design revision")
        void continueIsNotAValue() throws Exception {
            assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"large\":{\"onReady\":\"CONTINUE\"}}"), PATH, Set.of("large.onReady"), DocumentBounds.none()));
        }

        @Test
        @DisplayName("a value above its operator bound is refused naming field, value and bound; at the bound it is accepted")
        void aboveBound() throws Exception {
            var bounds = DocumentBounds.of(Map.of("sharing.maxDepth", 3));
            Set<String> live = Set.of("sharing.maxDepth");
            var e = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(parse("{\"sharing\":{\"maxDepth\":4}}"), PATH, live, bounds));
            assertTrue(e.getMessage().startsWith(PATH + ".sharing.maxDepth is 4, above the operator bound of 3"), e.getMessage());
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"sharing\":{\"maxDepth\":3}}"), PATH, live, bounds));
        }

        @Test
        @DisplayName("a dollar bound is compared as a number")
        void dollarBound() throws Exception {
            var bounds = DocumentBounds.of(Map.of("large.summary.maxCostPerDocument", 5.0));
            Set<String> live = Set.of("large.summary.maxCostPerDocument");
            assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":5.01}}}"), PATH, live, bounds));
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":5.0}}}"),
                    PATH, live, bounds));
        }

        @Test
        @DisplayName("a byte count is compared exactly: one above a bound of 2^53 is refused")
        void exactLongBound() throws Exception {
            var bounds = DocumentBounds.of(Map.of("derived.maxBytesPerSource", 9_007_199_254_740_992L));
            Set<String> live = Set.of("derived.maxBytesPerSource");
            assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740993}}"), PATH, live, bounds));
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740992}}"), PATH,
                    live, bounds));

            // 2^53 + 1 is not a double: the bound must keep it exactly, or a value equal
            // to the bound the operator set would be refused.
            var odd = DocumentBounds.of(Map.of("derived.maxBytesPerSource", 9_007_199_254_740_993L));
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740993}}"), PATH,
                    live, odd));
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"derived\":{\"maxBytesPerSource\":9007199254740994}}"), PATH, live, odd));
            assertTrue(e.getMessage().contains("above the operator bound of 9007199254740993"), e.getMessage());
        }

        @Test
        @DisplayName("a negative number is refused")
        void negative() throws Exception {
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator
                    .validate(parse("{\"split\":{\"maxUnits\":-1}}"), PATH, Set.of("split.maxUnits"), DocumentBounds.none()));
            assertTrue(e.getMessage().contains("must not be negative"), e.getMessage());
        }

        @Test
        @DisplayName("the operator bound does not apply to a key that is not live — 'not available' wins")
        void notLiveBeforeBound() throws Exception {
            var bounds = DocumentBounds.of(Map.of("sharing.maxDepth", 3));
            var e = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(parse("{\"sharing\":{\"maxDepth\":99}}"), PATH, Set.of(), bounds));
            assertTrue(e.getMessage().endsWith("is not available in this version"), e.getMessage());
        }
    }

    // --- WP-6.1 ---

    static RagConfiguration eligibleIndex() {
        var config = new RagConfiguration();
        config.setName("documents");
        config.setStoreType("pgvector");
        config.setStoreNamespace("id");
        config.setDocumentIndex(true);
        return config;
    }

    @Nested
    @DisplayName("index.rag (WP-6.1): names an eligible document index")
    class IndexReference {

        private static final String INDEX_ID = "65f0aa11bb22cc33dd44ee77";
        private static final String INDEX_URI = "eddi://ai.labs.rag/ragstore/rags/" + INDEX_ID + "?version=2";
        private final Set<String> live = Set.of("index.rag");

        private DocumentsConfig withIndex(String reference) throws Exception {
            return parse("{\"index\":{\"rag\":\"" + reference + "\"}}");
        }

        @Test
        @DisplayName("not live in this version: refused before any lookup")
        void notLiveYet() throws Exception {
            var config = withIndex(INDEX_URI);
            var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH, Set.of(),
                    DocumentBounds.none(), () -> {
                        throw new AssertionError("no lookup for a key that is not available");
                    }));
            assertEquals(PATH + ".index.rag is not available in this version", e.getMessage());
        }

        @Test
        void eligibleIndexIsAccepted() throws Exception {
            var config = withIndex(INDEX_URI);
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH, live, DocumentBounds.none(),
                    () -> reference -> INDEX_ID.equals(reference.id()) && Integer.valueOf(2).equals(reference.version())
                            ? eligibleIndex()
                            : null));
        }

        @Test
        @DisplayName("an ordinary knowledge base is refused — users' documents never go into an agent's knowledge base")
        void ordinaryKnowledgeBaseIsRefused() throws Exception {
            var config = withIndex(INDEX_URI);
            var ordinary = eligibleIndex();
            ordinary.setDocumentIndex(null);
            var e = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(config, PATH, live, DocumentBounds.none(), () -> reference -> ordinary));
            assertTrue(e.getMessage().startsWith(PATH + ".index.rag must name a document index"), e.getMessage());
        }

        @Test
        void ineligibleIndexIsRefused() throws Exception {
            var config = withIndex(INDEX_URI);
            var nameLayout = eligibleIndex();
            nameLayout.setStoreNamespace("name");
            assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(config, PATH, live, DocumentBounds.none(), () -> reference -> nameLayout));
        }

        @Test
        void missingOrMalformedReferenceIsRefused() throws Exception {
            assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(withIndex(INDEX_URI), PATH, live, DocumentBounds.none(), () -> reference -> null));
            assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(withIndex("not a reference"), PATH, live,
                    DocumentBounds.none(), () -> reference -> eligibleIndex()));
        }

        @Test
        @DisplayName("without a container the reference cannot be checked, so the save is refused")
        void noContainerRefuses() throws Exception {
            var config = withIndex(INDEX_URI);
            assertThrows(IllegalStateException.class, () -> DocumentsConfigValidator.validate(config, PATH, live, DocumentBounds.none()));
        }
    }

    @Nested
    @DisplayName("large.summary (WP-4b.2): live keys, CAPTIONS only, a model reference, the cost bound")
    class Summary {

        @Test
        @DisplayName("the summary keys save with their design values; images CAPTIONS is live, KEY and ALL are not")
        void liveKeys() throws Exception {
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"llm\":\"65f0aa11bb22cc33dd44ee01\","
                    + "\"leafOutputTokens\":200,\"reduceFanIn\":8,\"maxLevels\":3,\"maxParallelUnits\":2,\"maxCostPerDocument\":1.5,"
                    + "\"images\":\"CAPTIONS\"}}}"), PATH));
            for (String value : List.of("KEY", "ALL")) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"images\":\"" + value + "\"}}}"), PATH));
                assertEquals(PATH + ".large.summary.images is not available in this version", e.getMessage());
            }
        }

        @Test
        @DisplayName("llm must name an LLM configuration: a URI of another resource, or a model name, is refused")
        void modelReference() throws Exception {
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(
                    parse("{\"large\":{\"summary\":{\"llm\":\"eddi://ai.labs.llm/llmstore/llms/65f0aa11bb22cc33dd44ee01?version=2\"}}}"), PATH));
            for (String bad : List.of("gpt-4o-mini", "eddi://ai.labs.rag/ragstore/rags/65f0aa11bb22cc33dd44ee01")) {
                var e = assertThrows(IllegalArgumentException.class,
                        () -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"llm\":\"" + bad + "\"}}}"), PATH));
                assertTrue(e.getMessage().startsWith(PATH + ".large.summary.llm must name an LLM configuration"), e.getMessage());
            }
        }

        @Test
        @DisplayName("maxCostPerDocument above eddi.documents.summary.max-cost-per-document.max (5.00 built in) is refused, naming the bound")
        void costBound() throws Exception {
            var e = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":5.01}}}"), PATH));
            assertTrue(e.getMessage().contains("eddi.documents.summary.max-cost-per-document.max"), e.getMessage());
            assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"maxCostPerDocument\":5.00}}}"), PATH));
            var fanIn = assertThrows(IllegalArgumentException.class,
                    () -> DocumentsConfigValidator.validate(parse("{\"large\":{\"summary\":{\"reduceFanIn\":13}}}"), PATH));
            assertTrue(fanIn.getMessage().contains("eddi.documents.summary.reduce-fan-in"), fanIn.getMessage());
        }
    }
}
