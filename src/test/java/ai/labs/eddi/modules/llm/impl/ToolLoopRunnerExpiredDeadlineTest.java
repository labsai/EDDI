/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.shared.MutableTestClock;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("ToolLoopRunner — expired turn deadline")
class ToolLoopRunnerExpiredDeadlineTest {

    @Test
    @DisplayName("a tool is not run once the deadline has passed; the model gets an error result and the stop is counted")
    void expiredDeadlineSkipsTheTool() {
        var service = mock(ToolExecutionService.class);
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> i.getArgument(2));
        var runner = new ToolLoopRunner(service, truncator, null, null, null, null, null, new ToolResultGuardrail(new SimpleMeterRegistry()));

        var clock = new MutableTestClock();
        var deadline = TurnDeadline.of(clock, clock.millis(), 1_000, 0L);
        clock.advance(1_000);
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getTurnDeadline()).thenReturn(deadline);

        AtomicInteger executed = new AtomicInteger();
        Map<String, ToolExecutor> executors = new HashMap<>();
        executors.put("lookup", (req, id) -> "result " + executed.incrementAndGet());
        var request = ToolExecutionRequest.builder().id("c1").name("lookup").arguments("{}").build();
        var task = new LlmConfiguration.Task();
        task.setId("t");

        var meters = new SimpleMeterRegistry();
        Metrics.addRegistry(meters);
        try {
            String result = runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), executors, Map.of(), Map.of(), Map.of(), 100,
                    null, "conv-1", false, false, false, task, false, List.of(), new ArrayList<>());

            assertEquals(0, executed.get(), "the tool must not run");
            verifyNoInteractions(service);
            assertTrue(result.contains("turn deadline has passed"), result);
            assertEquals(1.0, meters.counter("eddi.llm.turn.deadline.exceeded", "stage", "tool").count());
        } finally {
            Metrics.removeRegistry(meters);
        }
    }

    @Test
    @DisplayName("a turn cancelled while the credential lookup waited does not run the tool")
    void cancelledTurnSkipsTheTool() {
        var service = mock(ToolExecutionService.class);
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> i.getArgument(2));
        var runner = new ToolLoopRunner(service, truncator, null, null, null, null, null, new ToolResultGuardrail(new SimpleMeterRegistry()));

        // The deadline is still valid; only the cancel flag is raised.
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.isCancelled()).thenReturn(true);

        AtomicInteger executed = new AtomicInteger();
        Map<String, ToolExecutor> executors = new HashMap<>();
        executors.put("lookup", (req, id) -> "result " + executed.incrementAndGet());
        var request = ToolExecutionRequest.builder().id("c1").name("lookup").arguments("{}").build();
        var task = new LlmConfiguration.Task();
        task.setId("t");

        String result = runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), executors, Map.of(), Map.of(), Map.of(), 100, null,
                "conv-1", false, false, false, task, false, List.of(), new ArrayList<>());

        assertEquals(0, executed.get(), "the tool must not run");
        verifyNoInteractions(service);
        assertTrue(result.contains("turn was cancelled"), result);
    }

    /** A cache-enabled credential-backed tool whose grant lookup is observable. */
    private String cacheableCall(IConversationMemory memory, GrantCheckedToolExecutor tool, AtomicInteger executed) {
        var service = mock(ToolExecutionService.class);
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> i.getArgument(2));
        var runner = new ToolLoopRunner(service, truncator, null, null, null, null, null, new ToolResultGuardrail(new SimpleMeterRegistry()));
        var request = ToolExecutionRequest.builder().id("c1").name("lookup_mcp").arguments("{}").build();
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setToolCacheScopes(Map.of("lookup_mcp", "user"));
        String result = runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), Map.of("lookup_mcp", tool), Map.of(), Map.of(),
                Map.of("lookup_mcp", "mcp"), 100, null, "conv-1", false, true, false, task, false, List.of(), new ArrayList<>());
        assertEquals(0, executed.get(), "the tool must not run");
        verifyNoInteractions(service);
        return result;
    }

    @Test
    @DisplayName("a turn already cancelled does not wait for the credential lookup of a cache-enabled tool")
    void alreadyCancelledTurnSkipsTheGrantLookup() {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.isCancelled()).thenReturn(true);
        AtomicInteger lookups = new AtomicInteger();
        GrantCheckedToolExecutor tool = new GrantCheckedToolExecutor() {
            @Override
            public String requireGrant() {
                lookups.incrementAndGet();
                return "${vault:k}";
            }

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new AssertionError("must not run");
            }
        };

        String result = cacheableCall(memory, tool, new AtomicInteger());

        assertEquals(0, lookups.get(), "the grant was looked up for a turn that was already cancelled");
        assertTrue(result.contains("turn was cancelled"), result);
    }

    @Test
    @DisplayName("a turn cancelled while the credential lookup runs: the lookup happened, the tool did not run")
    void cancellationDuringTheGrantLookupRunsNothing() {
        IConversationMemory memory = mock(IConversationMemory.class);
        AtomicBoolean cancelled = new AtomicBoolean();
        when(memory.isCancelled()).thenAnswer(i -> cancelled.get());
        AtomicInteger lookups = new AtomicInteger();
        GrantCheckedToolExecutor tool = new GrantCheckedToolExecutor() {
            @Override
            public String requireGrant() {
                lookups.incrementAndGet();
                cancelled.set(true);
                return "${vault:k}";
            }

            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                throw new AssertionError("must not run");
            }
        };

        String result = cacheableCall(memory, tool, new AtomicInteger());

        assertEquals(1, lookups.get(), "the lookup is what the cancellation arrived during");
        assertTrue(result.contains("turn was cancelled"), result);
    }
}
