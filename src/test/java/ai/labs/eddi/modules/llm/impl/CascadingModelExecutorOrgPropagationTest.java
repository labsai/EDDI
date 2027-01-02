/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.ingestion.extract.ExtractionPool;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ModelCascadeConfig;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.jboss.logging.MDC;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A cascade step runs on a separate thread; the turn's org binding must reach
 * it, or a vault or grant lookup inside the step fails closed.
 */
@DisplayName("CascadingModelExecutor — the org binding reaches the step task")
class CascadingModelExecutorOrgPropagationTest {

    @Test
    @DisplayName("the step's model call sees the org and the user of the calling thread")
    void stepSeesCallerOrg() throws Exception {
        var seen = new AtomicReference<Optional<OrgId>>();
        var user = new AtomicReference<String>();
        ChatResponse response = ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        ChatModel model = mock(ChatModel.class);
        when(model.chat(any(ChatRequest.class))).thenAnswer(inv -> {
            seen.set(OrgContext.current());
            user.set(ExtractionPool.currentUser());
            return response;
        });
        when(model.chat(anyList())).thenAnswer(inv -> {
            seen.set(OrgContext.current());
            user.set(ExtractionPool.currentUser());
            return response;
        });
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        when(registry.getOrCreate(eq("cheap"), anyMap(), any())).thenReturn(model);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getEventSink()).thenReturn(mock(ConversationEventSink.class));

        GlobalVariableResolver resolver = mock(GlobalVariableResolver.class);
        when(resolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        var executor = new CascadingModelExecutor(registry, resolver, null, new LegacyChatExecutor(), new StreamingLegacyChatExecutor(), null,
                new CallerIdentityContext(null, null));

        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType("openai");
        task.setParameters(Map.of("apiKey", "test-key"));
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        retry.setBackoffDelayMs(1L);
        task.setRetry(retry);

        var step = new CascadeStep();
        step.setType("cheap");
        step.setTimeoutMs(30_000L);
        var cascade = new ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setEvaluationStrategy("none");
        cascade.setSteps(List.of(step));
        List<ChatMessage> messages = List.of(SystemMessage.from("sys"), UserMessage.from("hi"));

        MDC.put("userId", "alice");
        Callable<Object> turn;
        try {
            turn = ExtractionPool.carryUser(() -> executor.execute(cascade, messages, "sys", Map.of("apiKey", "k"), task, memory,
                    mock(AgentOrchestrator.class), Map.of(), false, false, false));
        } finally {
            MDC.remove("userId");
        }
        OrgContext.callAs(OrgId.DEFAULT, turn::call);

        assertEquals(Optional.of(OrgId.DEFAULT), seen.get());
        assertEquals("alice", user.get(), "the threads PDFs are read on are shared out by user");
    }
}
