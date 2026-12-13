/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ToolResponseLimits;
import ai.labs.eddi.modules.llm.tools.PaginatedResponseStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("ToolResponseTruncator Extended Tests")
class ToolResponseTruncatorExtendedTest {

    private ToolResponseTruncator truncator;
    private PaginatedResponseStore paginatedResponseStore;
    private ChatModelRegistry chatModelRegistry;

    // Default task context for tests
    private static final String TASK_TYPE = "openai";
    private static final Map<String, String> TASK_PARAMS = Map.of(
            "apiKey", "sk-test-key",
            "modelName", "gpt-4o",
            "baseUrl", "https://api.openai.com");

    @BeforeEach
    void setUp() {
        chatModelRegistry = mock(ChatModelRegistry.class);
        paginatedResponseStore = mock(PaginatedResponseStore.class);
        var globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        truncator = new ToolResponseTruncator(new SimpleMeterRegistry(), chatModelRegistry, globalVariableResolver, paginatedResponseStore);
    }

    @Nested
    @DisplayName("Truncate Strategy")
    class TruncateStrategyTests {

        @Test
        @DisplayName("Should not truncate when within limit")
        void testWithinLimit() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);

            String result = truncator.truncateIfNeeded("testTool", "short response", limits, TASK_TYPE, TASK_PARAMS);
            assertEquals("short response", result);
        }

        @Test
        @DisplayName("Should truncate and append note when exceeding limit")
        void testExceedsLimit() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(10);
            limits.setTruncationStrategy("truncate");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(100), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.startsWith("AAAAAAAAAA"));
            assertTrue(result.contains("[TRUNCATED:"));
            assertTrue(result.contains("100 characters"));
        }

        @Test
        @DisplayName("Should return null input unchanged")
        void testNullInput() {
            var limits = new ToolResponseLimits();
            assertNull(truncator.truncateIfNeeded("testTool", null, limits, TASK_TYPE, TASK_PARAMS));
        }

        @Test
        @DisplayName("Should return result unchanged when limits is null")
        void testNullLimits() {
            assertEquals("content", truncator.truncateIfNeeded("testTool", "content", null, TASK_TYPE, TASK_PARAMS));
        }

        @Test
        @DisplayName("Should use per-tool limits when configured")
        void testPerToolLimits() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(1000);
            limits.setPerToolLimits(Map.of("specialTool", 5));
            limits.setTruncationStrategy("truncate");

            String result = truncator.truncateIfNeeded("specialTool", "A".repeat(20), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.startsWith("AAAAA"));
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should not truncate when maxChars is 0 (disabled)")
        void testMaxCharsZero() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(0);

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(100), limits, TASK_TYPE, TASK_PARAMS);
            assertEquals("A".repeat(100), result);
        }
    }

    @Nested
    @DisplayName("Head-and-tail Strategy (default)")
    class HeadTailStrategyTests {

        private static final String HEAD = "H".repeat(100);
        private static final String MIDDLE = "M".repeat(800);
        private static final String TAIL = "T".repeat(100);

        @Test
        @DisplayName("an unset strategy keeps the start and the end, not just the start")
        void defaultKeepsHeadAndTail() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);

            String result = truncator.truncateIfNeeded("testTool", HEAD + MIDDLE + TAIL + "exit code 2", limits, TASK_TYPE, TASK_PARAMS);

            assertTrue(result.startsWith("H".repeat(70)), "70% of the limit comes from the start");
            assertTrue(result.endsWith("T".repeat(19) + "exit code 2"), "30% from the end, where the exit code is: " + result);
            assertTrue(result.contains("[TRUNCATED: Response was 1011 characters, limit is 100."));
            assertTrue(result.contains("The middle 911 characters were omitted; the first 70 and the last 30 are shown."), result);
            assertFalse(result.contains("MMM"), "the middle is gone");
        }

        @Test
        @DisplayName("the kept content is exactly the limit")
        void keptContentIsTheLimit() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(37);
            limits.setTruncationStrategy("headTail");

            String result = truncator.truncateIfNeeded("testTool", "x".repeat(500), limits, TASK_TYPE, TASK_PARAMS);

            assertEquals(37, result.chars().filter(c -> c == 'x').count());
        }

        @Test
        @DisplayName("strategy names are case-insensitive")
        void caseInsensitive() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("HEADTAIL");

            String result = truncator.truncateIfNeeded("testTool", HEAD + MIDDLE + TAIL, limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.endsWith("T".repeat(30)));
        }

        @Test
        @DisplayName("neither cut splits a surrogate pair")
        void cutsKeepSurrogatePairsWhole() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(10);

            // head ends at index 7, tail starts at length - 3: put a pair across each
            String text = "aaaaaa😀" + "m".repeat(50) + "😀bb";
            String result = truncator.truncateIfNeeded("testTool", text, limits, TASK_TYPE, TASK_PARAMS);

            int marker = result.indexOf("\n\n[TRUNCATED");
            assertFalse(Character.isHighSurrogate(result.charAt(marker - 1)), "no lone high surrogate before the note");
            int tail = result.indexOf("]\n\n") + 3;
            assertFalse(Character.isLowSurrogate(result.charAt(tail)), "no lone low surrogate after the note");
        }

        @Test
        @DisplayName("explicit truncate still keeps the start only")
        void explicitTruncateKeepsHeadOnly() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("truncate");

            String result = truncator.truncateIfNeeded("testTool", HEAD + MIDDLE + TAIL, limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.startsWith(HEAD));
            assertFalse(result.contains("TTT"), "the end is dropped under truncate");
        }
    }

    @Nested
    @DisplayName("Paginate Strategy")
    class PaginateStrategyTests {

        @Test
        @DisplayName("Should paginate and return first page with responseId")
        void testPaginateResponse() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("paginate");

            when(paginatedResponseStore.store("conv-1", "testTool", "A".repeat(200), 50)).thenReturn("resp-123");
            when(paginatedResponseStore.getPageCount("conv-1", "resp-123")).thenReturn(4);

            String result = truncator.truncateIfNeeded("conv-1", "testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[PAGINATED:"));
            assertTrue(result.contains("resp-123"));
            assertTrue(result.contains("page 1 of 4"));
        }

        @Test
        @DisplayName("Should fallback to truncate when store returns null")
        void testPaginateFallback() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("paginate");

            when(paginatedResponseStore.store(anyString(), anyString(), anyString(), anyInt())).thenReturn(null);

            String result = truncator.truncateIfNeeded("conv-1", "testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("L13: without a conversation to scope the pages to, pagination falls back to truncation and stores nothing")
        void testPaginateNeedsAConversation() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("paginate");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);

            assertTrue(result.contains("[TRUNCATED:"), result);
            verify(paginatedResponseStore, never()).store(anyString(), anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("Should fallback to truncate when response exceeds pagination ceiling")
        void testPaginateCeilingFallback() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("paginate");

            // Response exceeding PAGINATE_MAX_STORABLE_CHARS (500K)
            String hugeResponse = "X".repeat(ToolResponseTruncator.PAGINATE_MAX_STORABLE_CHARS + 1);

            String result = truncator.truncateIfNeeded("testTool", hugeResponse, limits, TASK_TYPE, TASK_PARAMS);

            // Should fall back to truncation — store should NOT be called
            assertTrue(result.contains("[TRUNCATED:"));
            verifyNoInteractions(paginatedResponseStore);
        }
    }

    @Nested
    @DisplayName("Summarize Strategy")
    class SummarizeStrategyTests {

        @Test
        @DisplayName("Should summarize successfully when model returns concise summary")
        void testSummarizeSuccess() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(mockModel);

            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Concise summary of the data.");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);

            String result = truncator.truncateIfNeeded("webScraper", "A".repeat(500), limits, TASK_TYPE, TASK_PARAMS);

            assertTrue(result.contains("[SUMMARY"));
            assertTrue(result.contains("Concise summary of the data."));
            assertTrue(result.contains("500 chars"));
            assertTrue(result.contains("webScraper"));
        }

        @Test
        @DisplayName("Should inherit API key from parent task parameters")
        void testSummarizeInheritsApiKey() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Summary");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);

            // Capture the params passed to ChatModelRegistry
            when(chatModelRegistry.getOrCreate(eq("openai"), argThat(params -> "sk-test-key".equals(params.get("apiKey")) &&
                    "gpt-4o-mini".equals(params.get("modelName")) &&
                    "https://api.openai.com".equals(params.get("baseUrl"))), any())).thenReturn(mockModel);

            String result = truncator.truncateIfNeeded("tool1", "A".repeat(500), limits, TASK_TYPE, TASK_PARAMS);

            // Verify the model was created with correct inherited params
            verify(chatModelRegistry).getOrCreate(eq("openai"), argThat(params -> "sk-test-key".equals(params.get("apiKey")) &&
                    "gpt-4o-mini".equals(params.get("modelName")) &&
                    "https://api.openai.com".equals(params.get("baseUrl"))), any());
            assertTrue(result.contains("[SUMMARY"));
        }

        @Test
        @DisplayName("Should override modelName with summarizerModel")
        void testSummarizeOverridesModel() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("claude-haiku-4.6");

            Map<String, String> anthropicParams = Map.of(
                    "apiKey", "sk-ant-key",
                    "modelName", "claude-sonnet-4-6");

            ChatModel mockModel = mock(ChatModel.class);
            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Summary");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);
            when(chatModelRegistry.getOrCreate(eq("anthropic"), anyMap(), any())).thenReturn(mockModel);

            truncator.truncateIfNeeded("tool1", "A".repeat(500), limits, "anthropic", anthropicParams);

            // Verify modelName was overridden to the summarizer model
            verify(chatModelRegistry).getOrCreate(eq("anthropic"), argThat(params -> "claude-haiku-4.6".equals(params.get("modelName")) &&
                    "sk-ant-key".equals(params.get("apiKey"))), any());
        }

        @Test
        @DisplayName("Should fallback to truncate when no summarizer model configured")
        void testSummarizeNoModel() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("summarize");
            // No summarizerModel set

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when response too large for summarization")
        void testSummarizeTooLarge() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(300_000), limits, TASK_TYPE, TASK_PARAMS);
            // Should fallback to truncation due to cost ceiling
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when ChatModelRegistry throws")
        void testSummarizeFallbackOnModelFailure() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any()))
                    .thenThrow(new ChatModelRegistry.UnsupportedLlmTaskException("unknown type"));

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(500), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when LLM call throws RuntimeException")
        void testSummarizeFallbackOnLlmError() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);
            when(mockModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("API timeout"));

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(500), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when summary exceeds maxChars limit")
        void testSummarizeFallbackOnLongerOutput() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            // Model returns text longer than maxChars
            when(mockMessage.text()).thenReturn("X".repeat(100));
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when summary is empty")
        void testSummarizeFallbackOnEmptySummary() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when summary is null")
        void testSummarizeFallbackOnNullSummary() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn(null);
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when taskType is null")
        void testSummarizeFallbackOnNullTaskType() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, null, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should fallback when taskParameters is null")
        void testSummarizeFallbackOnNullTaskParams() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, null);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should not modify original task parameters")
        void testDoesNotMutateTaskParameters() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            Map<String, String> mutableParams = new HashMap<>(TASK_PARAMS);

            ChatModel mockModel = mock(ChatModel.class);
            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Summary");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, mutableParams);

            // Verify original params were not mutated
            assertEquals("gpt-4o", mutableParams.get("modelName"));
        }

        @Test
        @DisplayName("Should strip responseFormat from summarizer params")
        void testStripsResponseFormat() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");

            // Parent task uses JSON response format
            Map<String, String> jsonParams = new HashMap<>(TASK_PARAMS);
            jsonParams.put("responseFormat", "json");

            ChatModel mockModel = mock(ChatModel.class);
            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Summary");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, jsonParams);

            // Verify responseFormat was stripped (not passed to model registry)
            verify(chatModelRegistry).getOrCreate(eq("openai"), argThat(params -> !params.containsKey("responseFormat") &&
                    "gpt-4o-mini".equals(params.get("modelName"))), any());
        }
    }

    @Nested
    @DisplayName("Strategy Selection")
    class StrategySelectionTests {

        @Test
        @DisplayName("Should default to truncate when strategy is null")
        void testNullStrategy() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            // truncationStrategy is null (default)

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Should default to truncate for unknown strategy")
        void testUnknownStrategy() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("unknown_strategy");

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[TRUNCATED:"));
        }

        @Test
        @DisplayName("Strategy selection should be case-insensitive")
        void testCaseInsensitiveStrategy() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(50);
            limits.setTruncationStrategy("PAGINATE");

            when(paginatedResponseStore.store(anyString(), anyString(), anyString(), anyInt())).thenReturn("id-1");
            when(paginatedResponseStore.getPageCount("conv-1", "id-1")).thenReturn(2);

            String result = truncator.truncateIfNeeded("conv-1", "testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[PAGINATED:"));
        }

        @Test
        @DisplayName("Summarize strategy should be case-insensitive")
        void testCaseInsensitiveSummarize() throws Exception {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(100);
            limits.setTruncationStrategy("SUMMARIZE");
            limits.setSummarizerModel("gpt-4o-mini");

            ChatModel mockModel = mock(ChatModel.class);
            ChatResponse mockResponse = mock(ChatResponse.class);
            AiMessage mockMessage = mock(AiMessage.class);
            when(mockResponse.aiMessage()).thenReturn(mockMessage);
            when(mockMessage.text()).thenReturn("Summary");
            when(mockModel.chat(any(ChatRequest.class))).thenReturn(mockResponse);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(mockModel);

            String result = truncator.truncateIfNeeded("testTool", "A".repeat(200), limits, TASK_TYPE, TASK_PARAMS);
            assertTrue(result.contains("[SUMMARY"));
        }
    }

    @Nested
    @DisplayName("Constants")
    class ConstantsTests {

        @Test
        @DisplayName("Cost ceiling should be 200_000 characters")
        void testCostCeiling() {
            assertEquals(200_000, ToolResponseTruncator.SUMMARIZE_COST_CEILING_CHARS);
        }

        @Test
        @DisplayName("System prompt should contain maxChars placeholder")
        void testSystemPromptPlaceholder() {
            assertTrue(ToolResponseTruncator.SUMMARIZER_SYSTEM_PROMPT.contains("%d"));
        }
    }

    @Nested
    @DisplayName("Summarize strategy — spend")
    class SummarizeSpendTests {

        private ToolResponseLimits summarizeLimits() {
            var limits = new ToolResponseLimits();
            limits.setDefaultMaxChars(200);
            limits.setTruncationStrategy("summarize");
            limits.setSummarizerModel("gpt-4o-mini");
            return limits;
        }

        private static final class RecordingSpend implements ToolResponseTruncator.SummarizerSpend {
            final boolean allow;
            Map<String, Object> charged;

            RecordingSpend(boolean allow) {
                this.allow = allow;
            }

            @Override
            public boolean admit() {
                return allow;
            }

            @Override
            public void charge(Map<String, Object> tokenUsage) {
                charged = tokenUsage;
            }
        }

        @Test
        @DisplayName("a refused spend check truncates instead and never calls the summarizer")
        void refusedSpendTruncates() {
            var spend = new RecordingSpend(false);

            String result = truncator.truncateIfNeeded(null, "testTool", "A".repeat(1000), summarizeLimits(), TASK_TYPE, new HashMap<>(TASK_PARAMS),
                    spend, SecretAccess.outsideAgentGrants("test"));

            assertTrue(result.contains("[TRUNCATED:"), result);
            verifyNoInteractions(chatModelRegistry);
            assertNull(spend.charged);
        }

        @Test
        @DisplayName("a turn that stops while the summarizer model is acquired sends nothing and is not retried: the result is truncated")
        void turnStoppedDuringModelAcquisitionTruncates() throws Exception {
            ChatModel model = mock(ChatModel.class);
            var acquisitions = new AtomicInteger();
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenAnswer(invocation -> {
                acquisitions.incrementAndGet();
                return model;
            });
            // Admitted before the call, refused once the model is in hand: the deadline
            // passed meanwhile.
            var admissions = new AtomicInteger();
            ToolResponseTruncator.SummarizerSpend spend = new ToolResponseTruncator.SummarizerSpend() {
                @Override
                public boolean admit() {
                    return admissions.incrementAndGet() == 1;
                }

                @Override
                public void charge(Map<String, Object> tokenUsage) {
                    throw new AssertionError("nothing was sent, so nothing is charged");
                }
            };

            String result = truncator.truncateIfNeeded(null, "testTool", "A".repeat(1000), summarizeLimits(), TASK_TYPE, new HashMap<>(TASK_PARAMS),
                    spend, SecretAccess.outsideAgentGrants("test"));

            assertTrue(result.contains("[TRUNCATED:"), result);
            verify(model, never()).chat(any(ChatRequest.class));
            assertEquals(1, acquisitions.get(), "a stopped turn is not retried");
        }

        @Test
        @DisplayName("an admitted summarizer call is charged its token usage")
        void admittedCallIsCharged() throws Exception {
            ChatModel model = mock(ChatModel.class);
            when(chatModelRegistry.getOrCreate(anyString(), anyMap(), any())).thenReturn(model);
            when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("short summary"))
                    .tokenUsage(new TokenUsage(4000, 50)).build());
            var spend = new RecordingSpend(true);

            truncator.truncateIfNeeded(null, "testTool", "A".repeat(1000), summarizeLimits(), TASK_TYPE, new HashMap<>(TASK_PARAMS), spend,
                    SecretAccess.outsideAgentGrants("test"));

            assertEquals(4000, spend.charged.get("inputTokens"));
            assertEquals(50, spend.charged.get("outputTokens"));
        }
    }
}
