/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ToolResponseLimits;
import ai.labs.eddi.modules.llm.tools.PaginatedResponseStore;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.SocketTimeoutException;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link ToolResponseTruncator}.
 */
class ToolResponseTruncatorTest {

    private ToolResponseTruncator truncator;
    private SimpleMeterRegistry meterRegistry;

    private static final String TASK_TYPE = "openai";
    private static final Map<String, String> TASK_PARAMS = Map.of(
            "apiKey", "sk-test", "modelName", "gpt-4o");

    private ChatModelRegistry chatModelRegistry;
    private GlobalVariableResolver globalVariableResolver;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        chatModelRegistry = mock(ChatModelRegistry.class);
        globalVariableResolver = mock(GlobalVariableResolver.class);
        when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        truncator = new ToolResponseTruncator(meterRegistry, chatModelRegistry, globalVariableResolver, mock(PaginatedResponseStore.class));
    }

    @Test
    @DisplayName("summarize resolves a ${vars:...} provider type before building the summarizer")
    void summarizeResolvesAVariableProviderType() throws Exception {
        // LlmTask resolves the task's type through GlobalVariableResolver; this path
        // passed the raw '${vars:provider}' to the registry, which cannot build a
        // model for it, and the summarize strategy silently became truncation.
        when(globalVariableResolver.resolveValue("${vars:provider}")).thenReturn("openai");
        ChatModel summarizer = mock(ChatModel.class);
        when(summarizer.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("short summary")).build());
        when(chatModelRegistry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(summarizer);
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(100);
        limits.setTruncationStrategy("summarize");
        limits.setSummarizerModel("gpt-4o-mini");

        String result = truncator.truncateIfNeeded("webScraper", "a".repeat(500), limits, "${vars:provider}", TASK_PARAMS);

        assertTrue(result.startsWith("[SUMMARY"), result);
        assertTrue(result.endsWith("short summary"), result);
        verify(chatModelRegistry).getOrCreate(eq("openai"), anyMap(), any());
    }

    @Test
    @DisplayName("summarize re-acquires the model for a retry, so a narrowed grant stops the second attempt")
    void summarizeReacquiresTheModelOnEachAttempt() throws Exception {
        ChatModel summarizer = mock(ChatModel.class);
        when(summarizer.chat(any(ChatRequest.class))).thenThrow(new RuntimeException(new SocketTimeoutException("timed out")));
        when(chatModelRegistry.getOrCreate(eq("openai"), anyMap(), any())).thenReturn(summarizer)
                .thenThrow(new IllegalStateException("grant narrowed"));
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(100);
        limits.setTruncationStrategy("summarize");
        limits.setSummarizerModel("gpt-4o-mini");

        String result = truncator.truncateIfNeeded("webScraper", "a".repeat(500), limits, "openai", TASK_PARAMS);

        assertFalse(result.startsWith("[SUMMARY"), result);
        verify(chatModelRegistry, atLeast(2)).getOrCreate(eq("openai"), anyMap(), any());
        verify(summarizer, times(1)).chat(any(ChatRequest.class));
    }

    @Test
    @DisplayName("summarize does not follow a ${vars:...} provider type onto a restricted provider")
    void summarizeRefusesAVariableResolvingToARestrictedProvider() throws Exception {
        // LlmTask refuses a type that only reaches Bedrock through a variable
        // (ProviderTypes); the summarizer runs on the task's type too, so it must
        // refuse it the same way and fall back to truncation.
        when(globalVariableResolver.resolveValue("${vars:provider}")).thenReturn("bedrock");
        ChatModel summarizer = mock(ChatModel.class);
        when(summarizer.chat(any(ChatRequest.class)))
                .thenReturn(ChatResponse.builder().aiMessage(AiMessage.from("short summary")).build());
        when(chatModelRegistry.getOrCreate(eq("bedrock"), anyMap(), any())).thenReturn(summarizer);
        when(chatModelRegistry.getOrCreate(eq("${vars:provider}"), anyMap(), any()))
                .thenThrow(new IllegalArgumentException("unsupported type"));
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(100);
        limits.setTruncationStrategy("summarize");
        limits.setSummarizerModel("big-model");

        String result = truncator.truncateIfNeeded("webScraper", "a".repeat(500), limits, "${vars:provider}", TASK_PARAMS);

        assertFalse(result.startsWith("[SUMMARY"), result);
        verify(chatModelRegistry, never()).getOrCreate(eq("bedrock"), anyMap(), any());
    }

    @Test
    void truncateIfNeeded_nullLimits_returnsOriginal() {
        String result = truncator.truncateIfNeeded("myTool", "some response", null, TASK_TYPE, TASK_PARAMS);
        assertEquals("some response", result);
    }

    @Test
    @DisplayName("no toolResponseLimits configured: a 30 MB remote result is still cut to the 50,000-char default")
    void truncateIfNeeded_nullLimits_appliesBuiltInDefault() {
        String huge = "A".repeat(30 * 1024 * 1024);

        String result = truncator.truncateIfNeeded("remote_tool", huge, null, TASK_TYPE, TASK_PARAMS);

        int defaultMax = new ToolResponseLimits().getDefaultMaxChars();
        assertTrue(result.length() < defaultMax + 1_000, "capped near the default, was " + result.length());
        assertTrue(result.length() < huge.length());
    }

    @Test
    void truncateIfNeeded_nullResult_returnsNull() {
        var limits = new ToolResponseLimits();
        assertNull(truncator.truncateIfNeeded("myTool", null, limits, TASK_TYPE, TASK_PARAMS));
    }

    @Test
    void truncateIfNeeded_withinLimit_returnsOriginal() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(100);
        String input = "short response";
        assertEquals(input, truncator.truncateIfNeeded("myTool", input, limits, TASK_TYPE, TASK_PARAMS));
    }

    @Test
    void truncateIfNeeded_exceedsLimit_truncates() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(10);
        limits.setTruncationStrategy("truncate"); // start only; the default keeps head and tail
        String input = "a".repeat(100);

        String result = truncator.truncateIfNeeded("myTool", input, limits, TASK_TYPE, TASK_PARAMS);

        assertTrue(result.startsWith("a".repeat(10)));
        assertTrue(result.contains("[TRUNCATED"));
        assertTrue(result.contains("100 characters"));
        assertTrue(result.contains("limit is 10"));
    }

    @Test
    void truncateIfNeeded_perToolOverride_usesOverride() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(1000);
        limits.setPerToolLimits(Map.of("verboseTool", 5));
        String input = "a".repeat(50);

        // Tool with override
        String result = truncator.truncateIfNeeded("verboseTool", input, limits, TASK_TYPE, TASK_PARAMS);
        assertTrue(result.contains("[TRUNCATED"));

        // Tool without override uses default (1000) — not truncated
        String result2 = truncator.truncateIfNeeded("otherTool", input, limits, TASK_TYPE, TASK_PARAMS);
        assertEquals(input, result2);
    }

    @Test
    void truncateIfNeeded_exactlyAtLimit_noTruncation() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(10);
        String input = "a".repeat(10);
        assertEquals(input, truncator.truncateIfNeeded("myTool", input, limits, TASK_TYPE, TASK_PARAMS));
    }

    @Test
    void truncateIfNeeded_incrementsMetric() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(5);
        String input = "a".repeat(100);

        truncator.truncateIfNeeded("webscraper", input, limits, TASK_TYPE, TASK_PARAMS);

        var counter = meterRegistry.find("eddi.mcp.response.truncation.count").tag("tool", "webscraper").counter();
        assertNotNull(counter);
        assertEquals(1.0, counter.count());
    }

    @Test
    void truncateIfNeeded_defaultMaxChars_is50000() {
        var limits = new ToolResponseLimits();
        assertEquals(50000, limits.getDefaultMaxChars());
    }

    // ─────────────────────────────────────────────────────────────────────────
    // A per-tool entry that is present but null. This is the authoritative guard
    // — ToolLoopRunner drops such entries before it gets here, but nothing
    // obliges every caller to.
    // ─────────────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("a per-tool entry present but null falls back to the default limit")
    void truncateIfNeeded_nullPerToolEntry_usesDefaultLimit() {
        // perToolLimits is deserialized from agent JSON, where
        // {"myTool": null} is a legal document. The containsKey-then-get form
        // unboxed that null and turned one character of config into an NPE that
        // failed the whole turn.
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(10);
        var perToolLimits = new HashMap<String, Integer>();
        perToolLimits.put("myTool", null);
        limits.setPerToolLimits(perToolLimits);

        String result = truncator.truncateIfNeeded("myTool", "a".repeat(100), limits, TASK_TYPE, TASK_PARAMS);

        // Head and tail (the default): 7 from the start and 3 from the end — 10 in all.
        assertTrue(result.startsWith("a".repeat(7) + "\n"), result);
        assertTrue(result.endsWith("\n" + "a".repeat(3)), result);
        assertTrue(result.contains("limit is 10"),
                "the default ceiling must be what applies, not a limit derived from the null entry: " + result);
    }

    @Test
    @DisplayName("a null entry for one tool leaves another tool's own override intact")
    void truncateIfNeeded_nullPerToolEntry_doesNotDisturbOtherTools() {
        var limits = new ToolResponseLimits();
        limits.setDefaultMaxChars(1000);
        var perToolLimits = new HashMap<String, Integer>();
        perToolLimits.put("brokenEntry", null);
        perToolLimits.put("verboseTool", 5);
        limits.setPerToolLimits(perToolLimits);
        String input = "a".repeat(50);

        assertTrue(truncator.truncateIfNeeded("verboseTool", input, limits, TASK_TYPE, TASK_PARAMS).contains("limit is 5"),
                "the sibling override must still apply");
        assertEquals(input, truncator.truncateIfNeeded("brokenEntry", input, limits, TASK_TYPE, TASK_PARAMS),
                "and the null entry must read as 'no limit configured', leaving the 1000-char default in force");
    }
}
