/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.properties.model.Property.Visibility;
import ai.labs.eddi.configs.properties.model.UserMemoryEntry;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import ai.labs.eddi.modules.llm.impl.SummarizationService.SummarizationResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Extended tests for {@link DreamService} — additional branch coverage for:
 * buildGroups, estimateCost, escapeJson, mostRestrictiveVisibility,
 * parseConsolidatedEntries, multi-agent merging, visibility upgrades,
 * summarization target capping, cost ceiling.
 */
@DisplayName("DreamService — Extended Branch Coverage")
class DreamServiceExtendedTest {

    @Mock
    private IUserMemoryStore store;
    @Mock
    private IAgentStore agentStore;
    @Mock
    private SummarizationService summarizationService;

    private DreamService dreamService;
    private AgentConfiguration.DreamConfig dreamConfig;
    private SimpleMeterRegistry meterRegistry;

    @BeforeEach
    void setUp() {
        MockitoAnnotations.openMocks(this);
        meterRegistry = new SimpleMeterRegistry();
        dreamService = new DreamService(store, agentStore, summarizationService, meterRegistry, new ObjectMapper());
        dreamService.initMetrics();
        try {
            // Unchanged entries by default: the conditional write succeeds and is
            // observable as the plain write these tests verify.
            lenient().when(store.deleteEntryIfUnchanged(anyString(), any())).thenAnswer(invocation -> {
                store.deleteEntry(invocation.getArgument(0));
                return true;
            });
            lenient().when(store.replaceIfUnchanged(anyString(), any(UserMemoryEntry.class), any())).thenAnswer(invocation -> {
                store.upsert(invocation.getArgument(1));
                return true;
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        dreamConfig = new AgentConfiguration.DreamConfig();
        dreamConfig.setPruneStaleAfterDays(30);
        dreamConfig.setDetectContradictions(true);
        dreamConfig.setSummarizeInteractions(true);
        dreamConfig.setMaxSummarizationCalls(5);
        dreamConfig.setMaxCostPerRun(1.0);
        dreamConfig.setSummarizeMinEntries(2);
        dreamConfig.setSummarizeTargetEntries(1);
    }

    // ==================== estimateCost ====================

    @Nested
    @DisplayName("estimateCost")
    class EstimateCostTests {

        @Test
        @DisplayName("prices input and output tokens separately, at the upper-bound rates when unpriced")
        void usesTotalTokens() {
            var result = new SummarizationResult("summary", 100, 50);
            double cost = DreamService.estimateCost(result, 400);
            assertEquals(100 * 15.0 / 1_000_000 + 50 * 75.0 / 1_000_000, cost, 1e-12);
        }

        @Test
        @DisplayName("uses the configured model prices when the dream config names them")
        void usesConfiguredPrices() {
            var result = new SummarizationResult("summary", 2_000, 300);
            double cost = DreamService.estimateCost(result, 0, 3.0, 15.0);
            assertEquals(2_000 * 3.0 / 1_000_000 + 300 * 15.0 / 1_000_000, cost, 1e-12);
        }

        @Test
        @DisplayName("an unpriced estimate is never below a premium model's real price — the budget stops early, not late")
        void unpricedEstimateIsAnUpperBound() {
            var result = new SummarizationResult("summary", 2_000, 300);
            double unpriced = DreamService.estimateCost(result, 0);
            double defaultModel = DreamService.estimateCost(result, 0, 3.0, 15.0); // claude-sonnet list price
            double premiumModel = DreamService.estimateCost(result, 0, 15.0, 75.0); // claude-opus list price
            double previousFlatRate = 2_300 * 0.01 / 1000.0;
            assertTrue(unpriced >= defaultModel, unpriced + " < " + defaultModel);
            assertTrue(unpriced >= premiumModel, unpriced + " < " + premiumModel);
            assertTrue(premiumModel > 2 * previousFlatRate, "the old 'conservative' flat rate undercounted a premium model more than 2x");
        }

        @Test
        @DisplayName("uses a 3-chars-per-token fallback when totalTokens = 0")
        void usesCharacterFallback() {
            var result = new SummarizationResult("short", 0, 0);
            double cost = DreamService.estimateCost(result, 200);
            // ceil(200 / 3) = 67 input tokens, ceil(5 / 3) = 2 output tokens
            assertEquals(67 * 15.0 / 1_000_000 + 2 * 75.0 / 1_000_000, cost, 1e-12);
        }

        @Test
        @DisplayName("handles null summary in fallback")
        void handleNullSummary() {
            var result = new SummarizationResult(null, 0, 0);
            double cost = DreamService.estimateCost(result, 200);
            assertEquals(67 * 15.0 / 1_000_000, cost, 1e-12);
        }

        @Test
        @DisplayName("a negative configured price falls back to the upper bound")
        void negativePriceFallsBack() {
            var result = new SummarizationResult("summary", 100, 50);
            assertEquals(DreamService.estimateCost(result, 0), DreamService.estimateCost(result, 0, -1.0, -1.0), 1e-12);
        }

        @ParameterizedTest
        @ValueSource(doubles = {1e12, 1e308, Double.POSITIVE_INFINITY, Double.NaN})
        @DisplayName("a stored price above the range is estimated at the upper bound and charged as unpriced")
        void priceAboveTheRangeIsNotCharged(double price) {
            var result = new SummarizationResult("summary", 100, 50);
            assertEquals(DreamService.estimateCost(result, 0), DreamService.estimateCost(result, 0, price, price), 1e-12);
            assertEquals(0.0, DreamService.pricedCost(result, 0, price, price));
        }
    }

    // ==================== escapeJson ====================

    @Nested
    @DisplayName("escapeJson")
    class EscapeJsonTests {

        @Test
        @DisplayName("null returns empty string")
        void nullInput() {
            assertEquals("", DreamService.escapeJson(null));
        }

        @Test
        @DisplayName("plain text passes through")
        void plainText() {
            assertEquals("hello world", DreamService.escapeJson("hello world"));
        }

        @Test
        @DisplayName("quotes are escaped")
        void quotesEscaped() {
            String result = DreamService.escapeJson("say \"hello\"");
            assertTrue(result.contains("\\\""));
        }

        @Test
        @DisplayName("newlines are escaped")
        void newlinesEscaped() {
            String result = DreamService.escapeJson("line1\nline2");
            assertFalse(result.contains("\n"));
        }
    }

    // ==================== mostRestrictiveVisibility ====================

    @Nested
    @DisplayName("mostRestrictiveVisibility")
    class VisibilityTests {

        @Test
        @DisplayName("all global → returns global")
        void allGlobal() {
            var entries = List.of(
                    makeEntry("k1", Visibility.global, "a1"),
                    makeEntry("k2", Visibility.global, "a1"));
            assertEquals(Visibility.global, DreamService.mostRestrictiveVisibility(entries));
        }

        @Test
        @DisplayName("mixed global and group → returns group")
        void mixedGlobalGroup() {
            var entries = List.of(
                    makeEntry("k1", Visibility.global, "a1"),
                    makeEntry("k2", Visibility.group, "a1"));
            assertEquals(Visibility.group, DreamService.mostRestrictiveVisibility(entries));
        }

        @Test
        @DisplayName("any self → returns self")
        void anySelf() {
            var entries = List.of(
                    makeEntry("k1", Visibility.global, "a1"),
                    makeEntry("k2", Visibility.self, "a1"));
            assertEquals(Visibility.self, DreamService.mostRestrictiveVisibility(entries));
        }
    }

    // ==================== parseConsolidatedEntries — edge cases
    // ====================

    @Nested
    @DisplayName("parseConsolidatedEntries — edge cases")
    class ParseEdgeCases {

        @Test
        @DisplayName("null response returns empty list")
        void nullResponse() {
            assertTrue(dreamService.parseConsolidatedEntries(null).isEmpty());
        }

        @Test
        @DisplayName("blank response returns empty list")
        void blankResponse() {
            assertTrue(dreamService.parseConsolidatedEntries("   ").isEmpty());
        }

        @Test
        @DisplayName("no JSON array brackets returns empty list")
        void noArrayBrackets() {
            assertTrue(dreamService.parseConsolidatedEntries("not json at all").isEmpty());
        }

        @Test
        @DisplayName("markdown fence is stripped")
        void markdownFenceStripped() {
            String fenced = "```json\n[{\"key\": \"k1\", \"value\": \"v1\"}]\n```";
            var result = dreamService.parseConsolidatedEntries(fenced);
            assertEquals(1, result.size());
            assertEquals("k1", result.getFirst().key());
        }

        @Test
        @DisplayName("entries missing 'key' field are filtered")
        void missingKeyField() {
            var result = dreamService.parseConsolidatedEntries(
                    "[{\"value\": \"v1\"}, {\"key\": \"k2\", \"value\": \"v2\"}]");
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("entries with blank value are filtered")
        void blankValue() {
            var result = dreamService.parseConsolidatedEntries(
                    "[{\"key\": \"k1\", \"value\": \"\"}, {\"key\": \"k2\", \"value\": \"v2\"}]");
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("entries with null value are filtered")
        void nullValue() {
            var result = dreamService.parseConsolidatedEntries(
                    "[{\"key\": \"k1\", \"value\": null}, {\"key\": \"k2\", \"value\": \"v2\"}]");
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("malformed JSON returns empty list")
        void malformedJson() {
            assertTrue(dreamService.parseConsolidatedEntries("[{broken json}]").isEmpty());
        }

        @Test
        @DisplayName("a long key is truncated, a long value is kept whole for mergeDuplicateKeys to refuse")
        void longKeyTruncatedLongValueKept() {
            String longKey = "k".repeat(200);
            String longVal = "v".repeat(2000);
            var result = dreamService.parseConsolidatedEntries(
                    "[{\"key\": \"" + longKey + "\", \"value\": \"" + longVal + "\"}]");
            assertEquals(1, result.size());
            assertTrue(result.getFirst().key().length() <= DreamService.MAX_KEY_LENGTH);
            assertEquals(2000, result.getFirst().value().length(), "cutting the value would lose facts once the originals go");
        }

        @Test
        @DisplayName("a value over the limit — from the model or from a merge — keeps the originals instead of being cut")
        void overLongValueKeepsTheOriginals() {
            String half = "x".repeat(DreamService.MAX_VALUE_LENGTH - 10);
            var merged = DreamService.mergeDuplicateKeys(List.of(new DreamService.ConsolidatedEntry("k", half),
                    new DreamService.ConsolidatedEntry("k", half + "y")));
            assertTrue(merged.isEmpty(), "two values that fit alone must not be joined and cut");

            var single = DreamService
                    .mergeDuplicateKeys(List.of(new DreamService.ConsolidatedEntry("k", "v".repeat(DreamService.MAX_VALUE_LENGTH + 1))));
            assertTrue(single.isEmpty());

            var fits = DreamService
                    .mergeDuplicateKeys(List.of(new DreamService.ConsolidatedEntry("k", "a"), new DreamService.ConsolidatedEntry("k", "b")));
            assertEquals(List.of(new DreamService.ConsolidatedEntry("k", "a; b")), fits);
        }

        @Test
        @DisplayName("a response full of duplicate keys is refused as soon as the merge passes the cap, not after copying it all")
        void manyDuplicatesStopAtTheCap() {
            var entries = new ArrayList<DreamService.ConsolidatedEntry>();
            for (int i = 0; i < 200_000; i++) {
                entries.add(new DreamService.ConsolidatedEntry("k", "value-" + i));
            }
            var merged = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> DreamService.mergeDuplicateKeys(entries));
            assertTrue(merged.isEmpty());
        }

        @Test
        @DisplayName("a null or blank summarizationPrompt falls back to the built-in prompt, never the text 'null'")
        void nullPromptUsesTheDefault() {
            var config = new AgentConfiguration.DreamConfig();
            config.setSummarizationPrompt(null);
            String instructions = DreamService.consolidationInstructions(config, 4);
            assertTrue(instructions.startsWith(AgentConfiguration.DreamConfig.DEFAULT_SUMMARIZATION_PROMPT), instructions);
            assertFalse(instructions.startsWith("null"));

            config.setSummarizationPrompt("  ");
            assertTrue(DreamService.consolidationInstructions(config, 4).startsWith(AgentConfiguration.DreamConfig.DEFAULT_SUMMARIZATION_PROMPT));
        }
    }

    // ==================== process — cost ceiling ====================

    @Nested
    @DisplayName("process — cost ceiling")
    class CostCeilingTests {

        @Test
        @DisplayName("cost ceiling stops processing before max calls reached")
        void costCeilingStopsProcessing() throws Exception {
            dreamConfig.setMaxCostPerRun(0.0001); // Very low cost ceiling
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);

            var entries = makeEntries(10, "fact", "agent-1");
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.upsert(any(UserMemoryEntry.class))).thenReturn("new-id");

            // Return a result with high token count to exceed cost ceiling
            String llmResponse = "[{\"key\": \"s\", \"value\": \"v\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 5000, 5000));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
        }
    }

    // ==================== process — summarization target capping
    // ====================

    @Nested
    @DisplayName("process — summarization target capping")
    class TargetCappingTests {

        @Test
        @DisplayName("an answer above the target is kept whole — truncating it would lose facts once the originals are deleted")
        void consolidatedAboveTargetKeptWhole() throws Exception {
            dreamConfig.setSummarizeTargetEntries(1);
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);

            var entries = makeEntries(5, "fact", "agent-1");
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenReturn("new-id");

            // LLM returns 3 entries (target 1, but fewer than the 5 originals) → all 3
            // written
            String llmResponse = "[{\"key\": \"s1\", \"value\": \"v1\"}, {\"key\": \"s2\", \"value\": \"v2\"}, {\"key\": \"s3\", \"value\": \"v3\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 100, 50));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
            verify(store, times(3)).insertIfAbsent(any(UserMemoryEntry.class));
        }
    }

    // ==================== process — LLM returns more entries than input
    // ====================

    @Nested
    @DisplayName("process — LLM returns too many entries")
    class TooManyEntriesTests {

        @Test
        @DisplayName("LLM returns >= original count → group skipped")
        void tooManyEntriesSkipped() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);

            var entries = makeEntries(3, "fact", "agent-1");
            when(store.getAllEntries("user-1")).thenReturn(entries);

            // LLM returns 3 entries = same as original → skip
            String llmResponse = "[{\"key\": \"s1\", \"value\": \"v1\"}, {\"key\": \"s2\", \"value\": \"v2\"}, {\"key\": \"s3\", \"value\": \"v3\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 100, 50));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
            assertEquals(0, result.entriesSummarized());
            verify(store, never()).upsert(any(UserMemoryEntry.class));
        }
    }

    // ==================== process — multi-agent visibility upgrade
    // ====================

    @Nested
    @DisplayName("process — multi-agent visibility (finding G8)")
    class MultiAgentVisibilityTests {

        @Test
        @DisplayName("self-scoped entries from multiple agents are never merged into a global entry")
        void selfNeverUpgradedToGlobal() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);
            dreamConfig.setCrossAgentMaintenance(true); // other agents' entries are only in scope when opted in

            // Two self-scoped entries per agent, from 2 different agents
            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "v1", "fact",
                            Visibility.self, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "v2", "fact",
                            Visibility.self, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(90), Instant.now()),
                    new UserMemoryEntry("id3", "user-1", "k3", "v3", "fact",
                            Visibility.self, "agent-2", null, "source", false, 0,
                            Instant.now().minusSeconds(50), Instant.now()),
                    new UserMemoryEntry("id4", "user-1", "k4", "v4", "fact",
                            Visibility.self, "agent-2", null, "source", false, 0,
                            Instant.now().minusSeconds(40), Instant.now())));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenReturn("new-id");

            String llmResponse = "[{\"key\": \"consolidated\", \"value\": \"merged\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 0, 0));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());

            // One self-scoped entry per contributing agent; nothing widened
            verify(store, never()).insertIfAbsent(argThat(entry -> entry.visibility() != Visibility.self));
            verify(store).insertIfAbsent(argThat(entry -> "agent-1".equals(entry.sourceAgentId())));
            verify(store).insertIfAbsent(argThat(entry -> "agent-2".equals(entry.sourceAgentId())));
        }

        @Test
        @DisplayName("group-scoped entries from multiple agents may still be merged")
        void groupScopedStillMerged() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);
            dreamConfig.setCrossAgentMaintenance(true); // other agents' entries are only in scope when opted in

            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "v1", "fact",
                            Visibility.group, "agent-1", List.of("team-a"), "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "v2", "fact",
                            Visibility.group, "agent-2", List.of("team-a"), "source", false, 0,
                            Instant.now().minusSeconds(50), Instant.now())));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenReturn("new-id");

            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult("[{\"key\": \"c\", \"value\": \"m\"}]", 0, 0));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());

            // Already shared → a single merged entry, still group-scoped
            verify(store, times(1)).insertIfAbsent(argThat(entry -> entry.visibility() == Visibility.group));
        }

        /**
         * A merge of several agents' entries is the housekeeping agent's own model
         * text. Crediting it to the first original's owner made it read as the user's
         * (a null owner) or as that agent's own, so a reader that requires peer
         * verification loaded the other agents' unsigned facts with it.
         */
        @Test
        @DisplayName("a merge of several agents' entries is credited to the housekeeping agent, not to the first original")
        void aCrossAgentMergeBelongsToTheHousekeepingAgent() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);
            dreamConfig.setCrossAgentMaintenance(true);

            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "the user's", "fact", Visibility.global, null, null, "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "agent a's", "fact", Visibility.global, "agent-a", null, "source", false, 0,
                            Instant.now().minusSeconds(90), Instant.now()),
                    new UserMemoryEntry("id3", "user-1", "k3", "agent b's", "fact", Visibility.global, "agent-b", null, "source", false, 0,
                            Instant.now().minusSeconds(80), Instant.now())));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenReturn("new-id");
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult("[{\"key\": \"merged\", \"value\": \"all three\"}]", 0, 0));

            assertTrue(dreamService.process("user-1", "housekeeper", dreamConfig).isSuccess());

            verify(store).insertIfAbsent(argThat(entry -> "merged".equals(entry.key()) && "housekeeper".equals(entry.sourceAgentId())
                    && "housekeeper".equals(entry.lastWriterAgentId())));
        }

        /**
         * The user's keys keep the user as owner when an agent overwrites them, so the
         * owners alone said "no agent" for a merge that carries agent b's text, and
         * every reader that requires peer verification loaded it as the user's.
         */
        @Test
        @DisplayName("a merge of the user's keys is credited to the agent that last wrote one of them")
        void aMergeOfValuesAnAgentWroteIsCreditedToThatAgent() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);
            dreamConfig.setCrossAgentMaintenance(true);

            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "the user's", "fact", Visibility.global, null, null, "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "agent b's", "fact", Visibility.global, null, null, "source", false, 0,
                            Instant.now().minusSeconds(90), Instant.now(), "agent-b")));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.insertIfAbsent(any(UserMemoryEntry.class))).thenReturn("new-id");
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult("[{\"key\": \"merged\", \"value\": \"both\"}]", 0, 0));

            assertTrue(dreamService.process("user-1", "housekeeper", dreamConfig).isSuccess());

            verify(store).insertIfAbsent(argThat(entry -> "merged".equals(entry.key()) && entry.sourceAgentId() == null
                    && "agent-b".equals(entry.lastWriterAgentId())));
        }
    }

    // ==================== buildGroups — groupBy strategies ====================

    @Nested
    @DisplayName("buildGroups — groupBy strategies")
    class BuildGroupsTests {

        @Test
        @DisplayName("groupBy 'all' puts everything in one group")
        void groupByAll() throws Exception {
            dreamConfig.setSummarizeGroupBy("all");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setCrossAgentMaintenance(true); // the agent-2 half is only in scope when opted in

            var entries = makeEntries(4, "fact", "agent-1");
            entries.addAll(makeEntries(2, "preference", "agent-2"));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.upsert(any(UserMemoryEntry.class))).thenReturn("new-id");

            String llmResponse = "[{\"key\": \"s\", \"value\": \"v\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 0, 0));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
            // One LLM call for the "all" group
            verify(summarizationService, times(1))
                    .summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any());
        }

        @Test
        @DisplayName("groupBy category with preserveAgentProvenance")
        void groupByCategoryWithProvenance() throws Exception {
            dreamConfig.setSummarizeGroupBy("category");
            dreamConfig.setPreserveAgentProvenance(true);
            dreamConfig.setSummarizeMinEntries(2);
            dreamConfig.setCrossAgentMaintenance(true); // the agent-2 sub-group is only in scope when opted in

            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "v1", "fact",
                            Visibility.global, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "v2", "fact",
                            Visibility.global, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(50), Instant.now()),
                    new UserMemoryEntry("id3", "user-1", "k3", "v3", "fact",
                            Visibility.global, "agent-2", null, "source", false, 0,
                            Instant.now().minusSeconds(25), Instant.now()),
                    new UserMemoryEntry("id4", "user-1", "k4", "v4", "fact",
                            Visibility.global, "agent-2", null, "source", false, 0,
                            Instant.now().minusSeconds(10), Instant.now())));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.upsert(any(UserMemoryEntry.class))).thenReturn("new-id");

            String llmResponse = "[{\"key\": \"s\", \"value\": \"v\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 0, 0));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
            // Two sub-groups: fact:agent-1 and fact:agent-2
            verify(summarizationService, times(2))
                    .summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any());
        }

        @Test
        @DisplayName("entries with null category default to 'fact'")
        void nullCategoryDefaultsFact() throws Exception {
            dreamConfig.setSummarizeGroupBy("category");
            dreamConfig.setPreserveAgentProvenance(false);
            dreamConfig.setSummarizeMinEntries(2);

            var entries = new ArrayList<>(List.of(
                    new UserMemoryEntry("id1", "user-1", "k1", "v1", null, // null category
                            Visibility.global, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(100), Instant.now()),
                    new UserMemoryEntry("id2", "user-1", "k2", "v2", null, // null category
                            Visibility.global, "agent-1", null, "source", false, 0,
                            Instant.now().minusSeconds(50), Instant.now())));
            when(store.getAllEntries("user-1")).thenReturn(entries);
            when(store.upsert(any(UserMemoryEntry.class))).thenReturn("new-id");

            String llmResponse = "[{\"key\": \"s\", \"value\": \"v\"}]";
            when(summarizationService.summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new SummarizationResult(llmResponse, 0, 0));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertTrue(result.isSuccess());
            verify(summarizationService, times(1))
                    .summarizeWithUsage(anyString(), anyString(), anyString(), anyString(), any(), any());
        }
    }

    // ==================== process — error during process ====================

    @Nested
    @DisplayName("process — exception handling")
    class ProcessExceptionTests {

        @Test
        @DisplayName("exception returns DreamResult with error")
        void exceptionReturnsError() throws Exception {
            when(store.getAllEntries("user-1")).thenThrow(new RuntimeException("DB error"));

            var result = dreamService.process("user-1", "agent-1", dreamConfig);
            assertFalse(result.isSuccess());
            assertNotNull(result.error());
            assertTrue(result.error().contains("DB error"));
        }
    }

    // ==================== DreamResult ====================

    @Nested
    @DisplayName("DreamResult")
    class DreamResultTests {

        @Test
        @DisplayName("isSuccess returns true when error is null")
        void isSuccessTrue() {
            var result = new DreamService.DreamResult("user1", 5, 2, 3, 100L, 0.25, null);
            assertTrue(result.isSuccess());
            assertEquals(0.25, result.estimatedCostUsd(), 1e-9);
        }

        @Test
        @DisplayName("isSuccess returns false when error is present")
        void isSuccessFalse() {
            var result = new DreamService.DreamResult("user1", 0, 0, 0, 50L, 0.0, "failed");
            assertFalse(result.isSuccess());
        }
    }

    // ==================== Helpers ====================

    private UserMemoryEntry makeEntry(String key, Visibility visibility, String agentId) {
        return new UserMemoryEntry("id-" + key, "user-1", key, "value-" + key, "fact",
                visibility, agentId, null, "source", false, 0,
                Instant.now().minusSeconds(100), Instant.now());
    }

    private ArrayList<UserMemoryEntry> makeEntries(int count, String category, String agentId) {
        var entries = new ArrayList<UserMemoryEntry>();
        for (int i = 0; i < count; i++) {
            entries.add(new UserMemoryEntry("id-" + i, "user-1", "key-" + i, "value-" + i, category,
                    Visibility.global, agentId, null, "source", false, 0,
                    Instant.now().minusSeconds(100 - i), Instant.now()));
        }
        return entries;
    }
}
