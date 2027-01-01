/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.KnowledgeBaseReference;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.RetrievalFilterCondition;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.store.embedding.filter.Filter;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static dev.langchain4j.store.embedding.filter.MetadataFilterBuilder.metadataKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KnowledgeBaseFiltersTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-03-10T12:00:00Z"), ZoneOffset.UTC);

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([^}]*)\\}");

    /** Replaces {@code {x}} with the data's value, empty when absent. */
    private static final ITemplatingEngine TEMPLATING = new ITemplatingEngine() {
        @Override
        public String processTemplate(String template, Map<String, Object> data) {
            // One pass, as Qute: what a value holds is never looked at again.
            return PLACEHOLDER.matcher(template)
                    .replaceAll(match -> Matcher.quoteReplacement(String.valueOf(data.getOrDefault(match.group(1), ""))));
        }

        @Override
        public String processTemplate(String template, Map<String, Object> data, TemplateMode mode) {
            return processTemplate(template, data);
        }

        @Override
        public String processExpressionsTemplate(String template, Map<String, Object> data) {
            return processTemplate(template, data);
        }
    };

    private static RetrievalFilterCondition condition(String key) {
        var condition = new RetrievalFilterCondition();
        condition.setKey(key);
        return condition;
    }

    private static RetrievalFilterCondition equalTo(String key, String value) {
        var condition = condition(key);
        condition.setEquals(value);
        return condition;
    }

    private static RetrievalFilterCondition since(String value) {
        var condition = condition("ingestedAt");
        condition.setSince(value);
        return condition;
    }

    private static RetrievalFilterCondition after(String value) {
        var condition = condition("ingestedAt");
        condition.setAfter(value);
        return condition;
    }

    private static RetrievalFilterCondition before(String value) {
        var condition = condition("ingestedAt");
        condition.setBefore(value);
        return condition;
    }

    private static KnowledgeBaseReference reference(RetrievalFilterCondition... conditions) {
        var reference = new KnowledgeBaseReference();
        reference.setName("news");
        reference.setFilters(new ArrayList<>(List.of(conditions)));
        return reference;
    }

    private static KnowledgeBaseFilters.Compiled compile(KnowledgeBaseReference reference, Map<String, Object> data) {
        return KnowledgeBaseFilters.compile(reference, TEMPLATING, () -> data, CLOCK);
    }

    private static Metadata at(String instant) {
        return new Metadata().put("ingestedAtMillis", Instant.parse(instant).toEpochMilli()).put("sourceName", "wire");
    }

    private static boolean matches(RetrievalFilterCondition condition, Metadata metadata) {
        var compiled = compile(reference(condition), Map.of());
        assertNull(compiled.refusal());
        return compiled.filter().test(metadata);
    }

    @Nested
    @DisplayName("validation")
    class Validation {

        private List<String> problems(RetrievalFilterCondition condition) {
            return KnowledgeBaseFilters.problems(reference(condition), "p");
        }

        @Test
        void acceptsTheOperatorsOfEachKind() {
            var oneOf = condition("title");
            oneOf.setOneOf(List.of("a"));
            var age = condition("ingestedAt");
            age.setMaxAgeDays(7);
            assertTrue(problems(equalTo("sourceName", "wire")).isEmpty());
            assertTrue(problems(oneOf).isEmpty());
            assertTrue(problems(age).isEmpty());
            assertTrue(problems(since("2026-01-31")).isEmpty());
            assertTrue(problems(before("2026-01-31T10:00:00+02:00")).isEmpty());
            assertTrue(problems(after("{context.since}")).isEmpty());
        }

        @ParameterizedTest
        @ValueSource(strings = {"language", "kbId", "sourceKey", "folderIds", "modifiedAt", "ingestedAtMillis", ""})
        void refusesAKeyThatCannotBeFiltered(String key) {
            assertEquals(1, problems(equalTo(key, "x")).size());
        }

        @Test
        void refusesNoOperatorTwoOperatorsAndTheWrongKind() {
            var two = equalTo("title", "a");
            two.setOneOf(List.of("b"));
            var age = condition("title");
            age.setMaxAgeDays(3);
            assertEquals(1, problems(condition("title")).size());
            assertEquals(1, problems(two).size());
            assertEquals(1, problems(age).size());
            assertEquals(1, problems(equalTo("ingestedAt", "2026-01-01")).size());
        }

        @Test
        void refusesBadValues() {
            var emptyList = condition("title");
            emptyList.setOneOf(List.of());
            var zeroDays = condition("ingestedAt");
            zeroDays.setMaxAgeDays(0);
            assertEquals(1, problems(emptyList).size());
            assertEquals(1, problems(zeroDays).size());
            assertEquals(1, problems(equalTo("title", "  ")).size());
            assertEquals(1, problems(since("yesterday")).size());
            // No offset: the moment meant cannot be told.
            assertEquals(1, problems(since("2026-01-31T10:00:00")).size());
        }

        @Test
        void refusesAnUnknownSettingAndIsPartOfSaveValidation() {
            var reference = reference(equalTo("language", "de"));
            reference.setOnEmptyFilterValue("ignore");
            var task = new LlmConfiguration.Task();
            task.setKnowledgeBases(List.of(reference));
            var problems = LlmConfigSaveValidator.findProblems(new LlmConfiguration(List.of(task)));
            assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].knowledgeBases[0].onEmptyFilterValue")), problems.toString());
            assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].knowledgeBases[0].filters[0].key")), problems.toString());
        }

        @Test
        void aStoredInvalidFilterRefusesTheKnowledgeBase() {
            var compiled = compile(reference(equalTo("sourceName", "wire"), equalTo("language", "de")), Map.of());
            assertEquals("invalidConfiguration", compiled.refusal());
            assertEquals(List.of("language"), compiled.refusedKeys());
            assertNull(compiled.filter());
        }

        @Test
        void aConditionWithoutAKeyRefusesItsOwnKnowledgeBaseOnly() {
            var keyless = new RetrievalFilterCondition();
            keyless.setEquals("wire");

            var compiled = compile(reference(keyless), Map.of());

            assertEquals("invalidConfiguration", compiled.refusal());
            assertEquals(List.of("?"), compiled.refusedKeys());
        }

        @Test
        void readsTheJsonShapeAndWritesNoNulls() throws Exception {
            var mapper = new ObjectMapper();
            var reference = mapper.readValue("{\"name\":\"news\",\"filters\":[{\"key\":\"ingestedAt\",\"maxAgeDays\":30}]}",
                    KnowledgeBaseReference.class);
            assertEquals(30, reference.getFilters().getFirst().getMaxAgeDays());
            var plain = new KnowledgeBaseReference();
            plain.setName("news");
            String json = mapper.writeValueAsString(plain);
            assertFalse(json.contains("filters"), json);
            assertFalse(json.contains("onEmptyFilterValue"), json);
        }
    }

    @Nested
    @DisplayName("values")
    class Values {

        @Test
        void noFiltersBuildsNothingAndAsksForNoData() {
            var reference = new KnowledgeBaseReference();
            assertSame(KnowledgeBaseFilters.Compiled.NONE, KnowledgeBaseFilters.compile(reference, null, () -> {
                throw new AssertionError("no data needed");
            }, CLOCK));
        }

        @Test
        void rendersAValueAndNeverRendersItAgain() {
            var compiled = compile(reference(equalTo("sourceName", "{src}")), Map.of("src", "{other}", "other", "leak"));
            assertTrue(compiled.filter().test(Metadata.from("sourceName", "{other}")));
            assertFalse(compiled.filter().test(Metadata.from("sourceName", "leak")));
        }

        @Test
        void theRealEngineRendersAContextValuePlainAndAMissingOneEmpty() {
            var engine = new TemplatingEngine(Engine.builder().addDefaults().build());
            var reference = reference(equalTo("sourceName", "{context.source}"));

            var present = KnowledgeBaseFilters.compile(reference, engine, () -> Map.of("context", Map.of("source", "o'hara & <co>")), CLOCK);
            assertNull(present.refusal());
            assertTrue(present.filter().test(Metadata.from("sourceName", "o'hara & <co>")));

            assertEquals("emptyValue", KnowledgeBaseFilters.compile(reference, engine, () -> Map.of("context", Map.of()), CLOCK).refusal());
            assertEquals("emptyValue", KnowledgeBaseFilters.compile(reference, engine, Map::of, CLOCK).refusal());
        }

        @Test
        void anEmptyValueRefusesByDefault() {
            var compiled = compile(reference(equalTo("sourceName", "wire"), equalTo("title", "{missing}")), Map.of());
            assertEquals("emptyValue", compiled.refusal());
            assertEquals(List.of("title"), compiled.refusedKeys());
            assertNull(compiled.filter());
        }

        @Test
        void skipConditionLeavesOnlyThatConditionOut() {
            var reference = reference(equalTo("sourceName", "wire"), equalTo("title", "{missing}"));
            reference.setOnEmptyFilterValue("skipCondition");
            var compiled = compile(reference, Map.of());
            assertNull(compiled.refusal());
            assertEquals(List.of("title"), compiled.skippedKeys());
            assertEquals(List.of("sourceName"), compiled.appliedKeys());
            assertFalse(compiled.filter().test(Metadata.from("sourceName", "other")));
        }

        @Test
        void anEmptyListElementIsDroppedAndAnEmptyListRefuses() {
            var oneOf = condition("sourceName");
            oneOf.setOneOf(List.of("{a}", "wire"));
            assertTrue(matches(oneOf, Metadata.from("sourceName", "wire")));
            oneOf.setOneOf(List.of("{a}"));
            assertEquals("emptyValue", compile(reference(oneOf), Map.of()).refusal());
        }

        @Test
        void aDateThatRendersToNonsenseRefusesEvenWhenSkipping() {
            var reference = reference(since("{when}"));
            reference.setOnEmptyFilterValue("skipCondition");
            assertEquals("invalidValue", compile(reference, Map.of("when", "last week")).refusal());
        }

        @Test
        void aDatePastTheLastMillisecondRefusesInsteadOfWrapping() {
            var reference = reference(since("+292278994-08-17T07:12:55.807000001Z"));
            assertEquals("renderFailed", compile(reference, Map.of()).refusal());
        }

        @Test
        void aRenderFailureRefuses() {
            var reference = reference(equalTo("title", "{x}"));
            reference.setOnEmptyFilterValue("skipCondition");
            var compiled = KnowledgeBaseFilters.compile(reference, TEMPLATING, () -> {
                throw new IllegalStateException("boom");
            }, CLOCK);
            assertEquals("renderFailed", compiled.refusal());
            assertEquals("renderFailed", KnowledgeBaseFilters.compile(reference, null, Map::of, CLOCK).refusal());
        }

        @Test
        void aChunkWithoutTheKeyNeverMatches() {
            assertFalse(matches(equalTo("title", "a"), Metadata.from("sourceName", "wire")));
            assertFalse(matches(since("2000-01-01"), Metadata.from("sourceName", "wire")));
            assertFalse(matches(before("2999-01-01"), Metadata.from("sourceName", "wire")));
        }
    }

    @Nested
    @DisplayName("dates")
    class Dates {

        @Test
        void aDayMeansTheWholeUtcDay() {
            assertTrue(matches(since("2026-03-01"), at("2026-03-01T00:00:00Z")));
            assertFalse(matches(since("2026-03-01"), at("2026-02-28T23:59:59.999Z")));
            assertFalse(matches(after("2026-03-01"), at("2026-03-01T23:59:59.999Z")));
            assertTrue(matches(after("2026-03-01"), at("2026-03-02T00:00:00Z")));
            assertTrue(matches(before("2026-03-01"), at("2026-02-28T23:59:59.999Z")));
            assertFalse(matches(before("2026-03-01"), at("2026-03-01T00:00:00Z")));
        }

        @Test
        void anOffsetIsHonoured() {
            // 01:00+02:00 is 23:00 UTC the day before.
            assertTrue(matches(since("2026-03-01T01:00:00+02:00"), at("2026-02-28T23:00:00Z")));
            assertFalse(matches(since("2026-03-01T01:00:00+02:00"), at("2026-02-28T22:59:59.999Z")));
            assertTrue(matches(after("2026-03-01T01:00:00+02:00"), at("2026-02-28T23:00:00.001Z")));
            assertFalse(matches(after("2026-03-01T01:00:00+02:00"), at("2026-02-28T23:00:00Z")));
        }

        @Test
        void aBoundFinerThanAMillisecondAdmitsNothingOutsideIt() {
            assertFalse(matches(since("2026-03-01T00:00:00.0005Z"), at("2026-03-01T00:00:00Z")));
            // The millisecond a fractional bound starts in is earlier than the bound.
            assertTrue(matches(before("2026-03-01T00:00:00.0005Z"), at("2026-03-01T00:00:00Z")));
            assertFalse(matches(before("2026-03-01T00:00:00.0005Z"), at("2026-03-01T00:00:00.001Z")));
            assertFalse(matches(before("2026-03-01T00:00:00Z"), at("2026-03-01T00:00:00Z")));
        }

        @Test
        void anAgeCutoffFinerThanAMillisecondAdmitsNothingOlder() {
            var age = condition("ingestedAt");
            age.setMaxAgeDays(1);
            var clock = Clock.fixed(Instant.parse("2026-12-29T12:00:00.000500Z"), ZoneOffset.UTC);

            var compiled = KnowledgeBaseFilters.compile(reference(age), null, Map::of, clock);

            assertFalse(compiled.filter().test(at("2026-12-28T12:00:00Z")));
            assertTrue(compiled.filter().test(at("2026-12-28T12:00:00.001Z")));
        }

        @Test
        void maxAgeDaysCountsBackFromNow() {
            var age = condition("ingestedAt");
            age.setMaxAgeDays(7);
            assertTrue(matches(age, at("2026-03-03T12:00:00Z")));
            assertFalse(matches(age, at("2026-03-03T11:59:59.999Z")));
            var otherZone = Clock.fixed(CLOCK.instant(), ZoneId.of("Pacific/Auckland"));
            var compiled = KnowledgeBaseFilters.compile(reference(age), null, Map::of, otherZone);
            assertTrue(compiled.filter().test(at("2026-03-03T12:00:00Z")));
        }

        @Test
        void conditionsCombineWithAndAlsoWithIsolation() {
            var compiled = compile(reference(since("2026-03-01"), before("2026-03-05"), equalTo("sourceName", "wire")), Map.of());
            Filter isolation = metadataKey("kbId").isEqualTo("mine");
            Filter both = KnowledgeBaseFilters.and(isolation, compiled.filter());
            assertTrue(both.test(at("2026-03-02T00:00:00Z").put("kbId", "mine")));
            assertFalse(both.test(at("2026-03-02T00:00:00Z").put("kbId", "other")));
            assertFalse(both.test(at("2026-03-06T00:00:00Z").put("kbId", "mine")));
            assertSame(isolation, KnowledgeBaseFilters.and(isolation, null));
        }
    }

    /**
     * Each store's library translates the filter itself; this pins that every
     * operator EDDI emits is one it accepts. It does not replace a search on a
     * server, which only pgvector and Chroma have here.
     */
    @Nested
    @DisplayName("store translation")
    class Translation {

        private Filter filter() {
            var oneOf = condition("url");
            oneOf.setOneOf(List.of("a", "b"));
            var age = condition("ingestedAt");
            age.setMaxAgeDays(1);
            var compiled = compile(reference(equalTo("sourceName", "wire"), oneOf, age, after("2026-01-01T00:00:00Z"),
                    before("2026-12-31")), Map.of());
            assertNotNull(compiled.filter());
            return compiled.filter();
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "dev.langchain4j.store.embedding.chroma.ChromaMetadataFilterMapper#map",
                "dev.langchain4j.store.embedding.elasticsearch.ElasticsearchMetadataFilterMapper#map",
                "dev.langchain4j.store.embedding.mongodb.MongoDbMetadataFilterMapper#map",
                "dev.langchain4j.store.embedding.qdrant.QdrantFilterConverter#convertExpression"})
        void theLibraryAcceptsEveryOperator(String mapper) throws Exception {
            String[] parts = mapper.split("#");
            Method method = Class.forName(parts[0]).getDeclaredMethod(parts[1], Filter.class);
            method.setAccessible(true);
            assertNotNull(method.invoke(null, filter()));
        }
    }
}
