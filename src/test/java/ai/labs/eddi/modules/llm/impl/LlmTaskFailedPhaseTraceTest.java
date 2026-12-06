/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * A model phase that fails after its tools ran keeps their trace on the step,
 * uncommitted ({@link UnrecordedToolTrace}): rethrown or answered with the
 * fallback, the next turn's {@code toolContext} can still show the model a
 * pinned write it already made.
 */
@DisplayName("LlmTask — the tool trace of a failed model phase")
class LlmTaskFailedPhaseTraceTest {

    private static final String TRACE_KEY = "langchain:trace:openai:taskA";

    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IDataFactory dataFactory;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private ITemplatingEngine templatingEngine;
    @Mock
    private PrePostUtils prePostUtils;
    @Mock
    private ChatModelRegistry chatModelRegistry;
    @Mock
    private RagContextProvider ragContextProvider;
    @Mock
    private PromptSnippetService promptSnippetService;
    @Mock
    private GlobalVariableResolver globalVariableResolver;
    @Mock
    private ConversationSummarizer conversationSummarizer;
    @Mock
    private CounterweightService counterweightService;
    @Mock
    private IdentityMaskingService identityMaskingService;
    @Mock
    private AgentOrchestrator agentOrchestrator;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;

    private final Map<String, IData<?>> created = new LinkedHashMap<>();
    private LlmTask llmTask;

    @BeforeEach
    void setUp() throws Exception {
        openMocks(this);
        lenient().when(promptSnippetService.getAll()).thenReturn(Map.of());
        lenient().when(promptSnippetService.getForAgent(any())).thenReturn(Map.of());
        lenient().when(globalVariableResolver.getTemplateData()).thenReturn(Map.of());
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(counterweightService.apply(anyString(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(identityMaskingService.apply(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(dataFactory.createData(anyString(), any())).thenAnswer(inv -> {
            IData<?> d = mock(IData.class);
            lenient().when(d.getKey()).thenReturn(inv.getArgument(0));
            lenient().when(d.getResult()).thenAnswer(x -> inv.getArgument(1));
            created.put(inv.getArgument(0), d);
            return d;
        });
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(memory.getAgentId()).thenReturn("aaaaaaaaaaaaaaaaaaaaaaaa");
        lenient().when(memory.getAgentVersion()).thenReturn(1);
        var actionData = mock(IData.class);
        lenient().when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);
        lenient().when(actionData.getResult()).thenReturn(List.of("action1"));
        lenient().when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());
        lenient().when(templatingEngine.processTemplate(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        var inputData = mock(IData.class);
        lenient().when(currentStep.getLatestData("input")).thenReturn(inputData);
        lenient().when(inputData.getResult()).thenReturn("question");
        lenient().when(memory.getConversationProperties()).thenReturn(new ConversationProperties(memory));
        var output = new ConversationOutput();
        output.put("input", "question");
        lenient().when(memory.getConversationOutputs()).thenReturn(List.of(output));
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest request) {
                return ChatResponse.builder().aiMessage(AiMessage.from("hi")).build();
            }
        });

        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, new JsonSerialization(new ObjectMapper()),
                prePostUtils, chatModelRegistry, mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), conversationSummarizer, promptSnippetService, globalVariableResolver,
                counterweightService, identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(), new SimpleMeterRegistry(),
                new CallerIdentityContext(null, null));
    }

    private static LlmConfiguration.Task task(String onError) {
        var t = new LlmConfiguration.Task();
        t.setId("taskA");
        t.setType("openai");
        t.setActions(List.of("action1"));
        var params = new HashMap<String, String>();
        params.put("apiKey", "key");
        params.put("modelName", "base-model");
        params.put("systemMessage", "You are helpful.");
        params.put("addToOutput", "true");
        t.setParameters(params);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        t.setRetry(retry);
        if (onError != null) {
            var policy = new LlmConfiguration.OnError();
            policy.setAction(onError);
            t.setOnError(policy);
        }
        return t;
    }

    /** A write that succeeded, then the model's next round failed. */
    private static List<Map<String, Object>> writeThenFailure() {
        return List.of(Map.of("type", "tool_call", "tool", "create_item", "callId", "c1", "arguments", "{\"title\":\"A\"}"),
                Map.of("type", "tool_result", "tool", "create_item", "callId", "c1", "result", "{\"id\":\"item-1\"}"));
    }

    private void modelPhaseFailsAfter(List<Map<String, Object>> trace) throws Exception {
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenThrow(UnrecordedToolTrace.attach(new LifecycleException("round 3 failed"), trace));
    }

    private void run(LlmConfiguration.Task task) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task)));
    }

    @Test
    @DisplayName("rethrown: the calls that ran are stored, uncommitted, before the failure leaves the task")
    void rethrown() throws Exception {
        modelPhaseFailsAfter(writeThenFailure());

        assertThrows(LifecycleException.class, () -> run(task(null)));

        IData<?> stored = created.get(TRACE_KEY);
        assertNotNull(stored, "the failed phase's trace is stored: " + created.keySet());
        assertEquals(writeThenFailure(), stored.getResult());
        verify(stored).setCommitted(false);
        verify(currentStep).storeData(stored);
    }

    @Test
    @DisplayName("onError fallback: the calls that ran are stored, uncommitted, next to the fallback answer")
    void fallback() throws Exception {
        modelPhaseFailsAfter(writeThenFailure());

        run(task("fallback"));

        IData<?> stored = created.get(TRACE_KEY);
        assertNotNull(stored, "the failed phase's trace is stored: " + created.keySet());
        assertEquals(writeThenFailure(), stored.getResult());
        verify(stored).setCommitted(false);
        verify(currentStep).storeData(stored);
    }

    /**
     * The tool loop returns an empty answer after its write; validation rejects it.
     */
    private void loopAnswersEmptyAfter(List<Map<String, Object>> trace) throws Exception {
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult("", trace, new HashMap<>(), List.of()));
    }

    private static LlmConfiguration.Task rejectingEmpty(LlmConfiguration.Task task) {
        var validation = new LlmConfiguration.ResponseValidation();
        validation.setEnabled(true);
        validation.setOnEmpty("error");
        task.setResponseValidation(validation);
        return task;
    }

    @Test
    @DisplayName("a rejected answer absorbed by onError: the loop's trace is stored uncommitted, not as a successful turn's")
    void rejectedAnswerFallback() throws Exception {
        loopAnswersEmptyAfter(writeThenFailure());

        run(rejectingEmpty(task("fallback")));

        IData<?> stored = created.get(TRACE_KEY);
        assertNotNull(stored, "the trace is stored: " + created.keySet());
        verify(stored).setCommitted(false);
        verify(currentStep).storeData(stored);
    }

    @Test
    @DisplayName("a rejected answer rethrown: the loop's trace is stored uncommitted before the failure leaves the task")
    void rejectedAnswerRethrown() throws Exception {
        loopAnswersEmptyAfter(writeThenFailure());

        assertThrows(LifecycleException.class, () -> run(rejectingEmpty(task(null))));

        IData<?> stored = created.get(TRACE_KEY);
        assertNotNull(stored, "the trace is stored: " + created.keySet());
        verify(stored).setCommitted(false);
    }

    @Test
    @DisplayName("a failure that ran no tool stores no trace")
    void noToolsNoTrace() throws Exception {
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenThrow(new LifecycleException("first round failed"));

        run(task("fallback"));

        assertTrue(!created.containsKey(TRACE_KEY), created.keySet().toString());
    }

    @Test
    @DisplayName("the carrier is drained once and survives being wrapped as a cause")
    void carrierDrainedOnce() {
        var inner = UnrecordedToolTrace.attach(new LifecycleException("round failed"), writeThenFailure());
        var outer = new LifecycleException("wrapped", inner);
        assertEquals(writeThenFailure(), UnrecordedToolTrace.drain(outer));
        assertTrue(UnrecordedToolTrace.drain(outer).isEmpty(), "a drained trace is never stored twice");
        var bare = new RuntimeException("x");
        UnrecordedToolTrace.attach(bare, List.of());
        assertEquals(0, bare.getSuppressed().length, "an empty trace attaches nothing");
    }
}
