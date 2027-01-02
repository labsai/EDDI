/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.runtime.LogCaptureFilter;
import ai.labs.eddi.secrets.ResolvedCredentials;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.utils.LogCaptureSupport;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.jboss.logmanager.ExtLogRecord;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.logging.LogRecord;

import dev.langchain4j.model.output.TokenUsage;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SummarizationServiceTest {

    private ChatModelRegistry chatModelRegistry;
    private MeterRegistry meterRegistry;
    private SummarizationService service;

    @BeforeEach
    void setUp() {
        chatModelRegistry = mock(ChatModelRegistry.class);
        meterRegistry = new SimpleMeterRegistry();
        service = new SummarizationService(chatModelRegistry, meterRegistry);
        service.initMetrics();
    }

    @Test
    void summarize_success_returnsSummaryText() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(eq("anthropic"), any(), any())).thenReturn(chatModel);

        var aiMessage = AiMessage.from("Concise summary of the conversation");
        var chatResponse = ChatResponse.builder().aiMessage(aiMessage).build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(chatResponse);

        // When
        String result = service.summarize("Long conversation text", "Summarize this", "anthropic", "claude-sonnet-4-6",
                SecretAccess.outsideAgentGrants("test"));

        // Then
        assertEquals("Concise summary of the conversation", result);
        assertEquals(1.0, meterRegistry.counter("eddi.summarization.calls").count());
    }

    @Test
    void summarize_passesCorrectModelParams() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        var access = SecretAccess.agent("agent-a");
        when(chatModelRegistry.getOrCreate(eq("openai"), paramsCaptor.capture(), eq(access))).thenReturn(chatModel);

        var aiMessage = AiMessage.from("summary");
        var chatResponse = ChatResponse.builder().aiMessage(aiMessage).build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(chatResponse);

        // When
        String result = service.summarize("text", "instructions", "openai", "gpt-4o-mini", access);

        // Then — the model is built for the caller's agent, not any other access
        assertEquals("summary", result);
        verify(chatModelRegistry).getOrCreate(eq("openai"), any(), eq(access));
        Map<String, String> params = paramsCaptor.getValue();
        assertEquals("gpt-4o-mini", params.get("modelName"));
    }

    @Test
    void summarize_passesSystemAndUserMessages() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);

        ArgumentCaptor<ChatRequest> requestCaptor = ArgumentCaptor.forClass(ChatRequest.class);
        var aiMessage = AiMessage.from("summary");
        var chatResponse = ChatResponse.builder().aiMessage(aiMessage).build();
        when(chatModel.chat(requestCaptor.capture())).thenReturn(chatResponse);

        // When
        service.summarize("conversation content", "System instructions here", "anthropic", "model", SecretAccess.outsideAgentGrants("test"));

        // Then
        ChatRequest request = requestCaptor.getValue();
        var messages = request.messages();
        assertEquals(2, messages.size());
        // First message is system message with instructions
        assertTrue(messages.get(0).toString().contains("System instructions here"));
        // Second message is user message with content
        assertTrue(messages.get(1).toString().contains("conversation content"));
    }

    @Test
    void summarize_llmError_returnsEmptyString() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);
        when(chatModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("LLM API error"));

        // When
        String result = service.summarize("text", "instructions", "anthropic", "model", SecretAccess.outsideAgentGrants("test"));

        // Then
        assertEquals("", result);
        // Metrics should still record the duration (finally block)
        assertTrue(meterRegistry.timer("eddi.summarization.duration").count() > 0);
    }

    @Test
    void summarize_emptyResponse_returnsEmptyString() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);

        var aiMessage = AiMessage.from("  ");
        var chatResponse = ChatResponse.builder().aiMessage(aiMessage).build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(chatResponse);

        // When
        String result = service.summarize("text", "instructions", "anthropic", "model", SecretAccess.outsideAgentGrants("test"));

        // Then — blank/whitespace-only responses should be treated as empty
        assertTrue(result.isBlank());
    }

    @Test
    void summarizeWithUsage_logLineDoesNotCarryAKeyTheProviderQuotes() throws Exception {
        String opaque = "opaque" + "7Qz".repeat(6);
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);
        when(chatModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("Incorrect key provided: " + opaque));
        var credentials = new ResolvedCredentials();
        credentials.record(List.of(opaque));
        credentials.activate();
        try {
            List<LogRecord> records = LogCaptureSupport.captureLogRecordsOf(SummarizationService.class, () -> assertThrows(RuntimeException.class,
                    () -> service.summarizeWithUsage("text", "instructions", "anthropic", "model", SecretAccess.outsideAgentGrants("test"))));

            assertTrue(records.stream().anyMatch(r -> String.valueOf(r.getThrown()).contains(opaque)), "the line that leaked");
            for (LogRecord record : records) {
                new LogCaptureFilter().isLoggable(record);
                String shown = ExtLogRecord.wrap(record).getFormattedMessage() + record.getThrown();
                assertFalse(shown.contains(opaque), shown);
            }
        } finally {
            ResolvedCredentials.deactivate();
        }
    }

    @Test
    void summarizeWithUsage_llmError_propagatesException() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);
        when(chatModel.chat(any(ChatRequest.class))).thenThrow(new RuntimeException("LLM API error"));

        // When/Then — summarizeWithUsage should propagate, not swallow
        assertThrows(RuntimeException.class,
                () -> service.summarizeWithUsage("text", "instructions", "anthropic", "model", SecretAccess.outsideAgentGrants("test")));

        // Metrics should still record the error and duration
        assertEquals(1.0, meterRegistry.counter("eddi.summarization.errors").count());
        assertTrue(meterRegistry.timer("eddi.summarization.duration").count() > 0);
    }

    @Test
    void summarizeWithUsage_returnsTokenCounts() throws Exception {
        // Given
        var chatModel = mock(ChatModel.class);
        when(chatModelRegistry.getOrCreate(any(), any(), any())).thenReturn(chatModel);

        var aiMessage = AiMessage.from("summary text");
        var chatResponse = ChatResponse.builder()
                .aiMessage(aiMessage)
                .tokenUsage(new TokenUsage(500, 100))
                .build();
        when(chatModel.chat(any(ChatRequest.class))).thenReturn(chatResponse);

        // When
        var result = service.summarizeWithUsage("input text", "instructions", "anthropic", "model", SecretAccess.outsideAgentGrants("test"));

        // Then
        assertEquals("summary text", result.summary());
        assertEquals(500, result.inputTokens());
        assertEquals(100, result.outputTokens());
        assertEquals(600, result.totalTokens());
    }

    @Test
    void summarizeWithUsage_checkedExceptionWrappedInRuntime() throws Exception {
        // Given — getOrCreate throws a checked UnsupportedLlmTaskException
        when(chatModelRegistry.getOrCreate(any(), any(), any()))
                .thenThrow(new ChatModelRegistry.UnsupportedLlmTaskException("unknown provider"));

        // When/Then — checked exception should be wrapped in RuntimeException
        var ex = assertThrows(RuntimeException.class,
                () -> service.summarizeWithUsage("text", "instructions", "bad-provider", "model", SecretAccess.outsideAgentGrants("test")));

        // The cause should be the original checked exception
        assertInstanceOf(ChatModelRegistry.UnsupportedLlmTaskException.class, ex.getCause());
        assertEquals(1.0, meterRegistry.counter("eddi.summarization.errors").count());
    }
}
