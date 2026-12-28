/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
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
import ai.labs.eddi.engine.api.IRestAgentAdministration;
import ai.labs.eddi.engine.runtime.client.factory.IRestInterfaceFactory;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.secrets.ISecretProvider;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel.Step;
import ai.labs.eddi.modules.output.model.QuickReply;
import ai.labs.eddi.modules.output.model.types.TextOutputItem;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * R6 / R7: the configurable, JSON-aware fallback and the task-level
 * {@code onError}. The model phase is driven by the scripted
 * {@link FaultInjectingChatModel}.
 */
@DisplayName("LlmTask — fallback and onError (R6/R7)")
class LlmTaskFallbackTest {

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

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Map<String, Object> templateData = new HashMap<>();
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
            lenient().when(d.getResult()).thenAnswer(x -> inv.getArgument(1));
            return d;
        });
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        var actionData = mock(IData.class);
        lenient().when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);
        lenient().when(actionData.getResult()).thenReturn(List.of("action1"));
        lenient().when(memoryItemConverter.convert(memory)).thenReturn(templateData);
        lenient().when(templatingEngine.processTemplate(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        var inputData = mock(IData.class);
        lenient().when(currentStep.getLatestData("input")).thenReturn(inputData);
        lenient().when(inputData.getResult()).thenReturn("question");
        lenient().when(memory.getConversationProperties()).thenReturn(new ConversationProperties(memory));
        var output = new ConversationOutput();
        output.put("input", "question");
        lenient().when(memory.getConversationOutputs()).thenReturn(List.of(output));

        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, new JsonSerialization(new ObjectMapper()),
                prePostUtils, chatModelRegistry, mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), conversationSummarizer, promptSnippetService, globalVariableResolver,
                counterweightService, identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(), meterRegistry,
                new CallerIdentityContext(null, null));
    }

    private static LlmConfiguration.Task task(boolean convertToObject) {
        var t = new LlmConfiguration.Task();
        t.setId("taskA");
        t.setType("openai");
        t.setActions(List.of("action1"));
        var params = new HashMap<String, String>();
        params.put("apiKey", "key");
        params.put("modelName", "base-model");
        params.put("systemMessage", "You are helpful.");
        if (convertToObject) {
            params.put("convertToObject", "true");
        }
        t.setParameters(params);
        // one attempt: the retry layer is not under test and must not sleep
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        t.setRetry(retry);
        return t;
    }

    private static LlmConfiguration.Task withOnError(LlmConfiguration.Task task, String action) {
        var onError = new LlmConfiguration.OnError();
        onError.setAction(action);
        task.setOnError(onError);
        return task;
    }

    private static LlmConfiguration.ResponseValidation validation(String message, String field) {
        var v = new LlmConfiguration.ResponseValidation();
        v.setEnabled(true);
        v.setFallbackMessage(message);
        v.setFallbackField(field);
        return v;
    }

    private void liveModelReplies(Step... script) throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(FaultInjectingChatModel.script(script).repeatLast());
    }

    /** The tool loop fails the way a provider error inside it does. */
    private void toolLoopFails() throws Exception {
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any()))
                .thenThrow(new IllegalStateException("provider answered 500"));
        when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any(), any()))
                .thenThrow(new IllegalStateException("provider answered 500"));
    }

    private void run(LlmConfiguration.Task task) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task)));
    }

    private double recovery(String trigger) {
        var counter = meterRegistry.find("eddi.llm.recovery").tag("action", "fallback").tag("outcome", "served").tag("trigger", trigger).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("an agent the setup wizard creates with quick replies")
    class SetupWizardAgentTests {

        private LlmConfiguration.Task wizardTask() {
            var wizard = new AgentSetupService(mock(IRestInterfaceFactory.class), mock(IRestAgentAdministration.class),
                    mock(ISecretProvider.class), "http://localhost:11434");
            var task = wizard.createLlmConfig("anthropic", "claude-sonnet-4-6", "key", "prompt", false, null, null,
                    AgentSetupService.buildPromptResponseJson(true, true), true, true, null).tasks().getFirst();
            task.setActions(List.of("action1"));
            var retry = new RetryConfiguration();
            retry.setMaxAttempts(1);
            task.setRetry(retry);
            return task;
        }

        /** What the generated output template finds under its response object. */
        private void assertOutputTemplateReadsTheFallback(LlmConfiguration.Task task) {
            assertEquals("{aiOutput.htmlResponseText}", task.getPostResponse().getOutputBuildInstructions().getFirst().getOutputValue());
            assertEquals(Map.of("htmlResponseText", task.getResponseValidation().getFallbackMessage()), templateData.get("aiOutput"));
        }

        @Test
        @DisplayName("a failed model call serves the message where the output template reads it")
        void failedCall() throws Exception {
            liveModelReplies(Step.status(401));
            var task = wizardTask();

            run(task);

            assertOutputTemplateReadsTheFallback(task);
        }

        @Test
        @DisplayName("replies that are never JSON serve it too")
        void neverJson() throws Exception {
            liveModelReplies(Step.text("Just some prose."));
            var task = wizardTask();

            run(task);

            assertOutputTemplateReadsTheFallback(task);
        }
    }

    @Nested
    @DisplayName("onError")
    class OnErrorTests {

        @Test
        @DisplayName("fallback: a provider 500 completes the turn with the default fallback, the failure recorded and counted")
        void providerFailureIsAbsorbed() throws Exception {
            liveModelReplies(Step.status(500));

            assertDoesNotThrow(() -> run(withOnError(task(false), "fallback")));

            assertEquals(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE, templateData.get("taskA"));
            verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
            var error = ArgumentCaptor.forClass(Object.class);
            verify(dataFactory).createData(eq("llm:error:taskA"), error.capture());
            assertTrue(error.getValue() instanceof Map<?, ?> m && m.containsKey("class") && m.containsKey("message"));
            assertEquals(1, recovery("onError"));
            // the turn went on: postResponse still ran, and nothing was parsed as model
            // output
            verify(prePostUtils).runPostResponse(eq(memory), any(), eq(templateData), eq(200), eq(false));
            verify(dataFactory, never()).createData(eq("llm:output:outcome:taskA"), any());
            // the conversation is never flagged ERROR by the task
            verify(memory, never()).setConversationState(any());
        }

        @Test
        @DisplayName("absent: the failure propagates exactly as before, with no fallback recorded")
        void absentPropagates() throws Exception {
            liveModelReplies(Step.status(500));

            assertThrows(LifecycleException.class, () -> run(task(false)));

            verify(dataFactory, never()).createData(eq("llm:fallback:taskA"), any());
            assertEquals(0, recovery("onError"));
        }

        @Test
        @DisplayName("an explicit action of error propagates too")
        void explicitErrorPropagates() throws Exception {
            liveModelReplies(Step.status(500));

            assertThrows(LifecycleException.class, () -> run(withOnError(task(false), "error")));
        }

        @Test
        @DisplayName("a model that cannot even be built is absorbed")
        void modelConstructionFailureIsAbsorbed() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(new IllegalArgumentException("no api key"));

            assertDoesNotThrow(() -> run(withOnError(task(false), "fallback")));

            verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
        }

        @Test
        @DisplayName("a responseValidation of error is absorbed as well")
        void validationErrorIsAbsorbed() throws Exception {
            liveModelReplies(Step.empty());
            var task = withOnError(task(false), "fallback");
            var v = validation(null, null);
            v.setOnEmpty("error");
            task.setResponseValidation(v);

            assertDoesNotThrow(() -> run(task));

            assertEquals(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE, templateData.get("taskA"));
            verify(dataFactory).createData(eq("llm:error:taskA"), any());
        }

        @Test
        @DisplayName("data the failed phase wrote is marked uncommitted; data that predates it is not")
        void partialDataIsUncommitted() throws Exception {
            IData<?> older = mock(IData.class);
            lenient().when(older.getKey()).thenReturn("older");
            IData<?> partial = mock(IData.class);
            lenient().when(partial.getKey()).thenReturn("partial");
            var elements = new ArrayList<IData<?>>(List.of(older));
            when(currentStep.getAllElements()).thenAnswer(inv -> new ArrayList<>(elements));
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenAnswer(inv -> {
                elements.add(partial); // written during the failing phase
                throw new IllegalStateException("boom");
            });

            run(withOnError(task(false), "fallback"));

            verify(partial).setCommitted(false);
            verify(older, never()).setCommitted(false);
        }

        @Test
        @DisplayName("the recorded failure carries no URL or secret")
        void failureRecordIsSanitized() throws Exception {
            liveModelReplies(Step.fail(new IllegalStateException(
                    "401 from https://api.example.test/v1?key=not-a-real-key body={\"x\":1}")));

            run(withOnError(task(false), "fallback"));

            var error = ArgumentCaptor.forClass(Object.class);
            verify(dataFactory).createData(eq("llm:error:taskA"), error.capture());
            String message = String.valueOf(((Map<?, ?>) error.getValue()).get("message"));
            assertFalse(message.contains("https://"), message);
            assertFalse(message.contains("not-a-real-key"), message);
        }
    }

    @Nested
    @DisplayName("control flow is never swallowed")
    class ControlFlow {

        @Test
        @DisplayName("a HITL tool approval signal propagates")
        void toolApprovalPropagates() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(new ToolApprovalRequiredException("approve", null));

            assertThrows(ToolApprovalRequiredException.class, () -> run(withOnError(task(false), "fallback")));
            verify(dataFactory, never()).createData(eq("llm:fallback:taskA"), any());
        }

        @Test
        @DisplayName("a graceful-shutdown interrupt propagates, even wrapped")
        void interruptPropagates() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenAnswer(inv -> {
                throw new IllegalStateException("wrapped", new LifecycleException.LifecycleInterruptedException("shutdown"));
            });

            assertThrows(IllegalStateException.class, () -> run(withOnError(task(false), "fallback")));
            verify(dataFactory, never()).createData(eq("llm:fallback:taskA"), any());
        }

        @Test
        @DisplayName("a cancellation propagates")
        void cancellationPropagates() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(new CancellationException());

            assertThrows(CancellationException.class, () -> run(withOnError(task(false), "fallback")));
        }

        @Test
        @DisplayName("a cancelled conversation propagates the failure")
        void cancelledConversationPropagates() throws Exception {
            when(memory.isCancelled()).thenReturn(true);
            liveModelReplies(Step.status(500));

            assertThrows(LifecycleException.class, () -> run(withOnError(task(false), "fallback")));
        }

        @Test
        @DisplayName("an interrupted thread propagates the failure")
        void interruptedThreadPropagates() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(new IllegalStateException("boom"));
            Thread.currentThread().interrupt();
            try {
                assertThrows(IllegalStateException.class, () -> run(withOnError(task(false), "fallback")));
            } finally {
                Thread.interrupted();
            }
        }
    }

    @Nested
    @DisplayName("the fallback itself")
    class TheFallback {

        @Test
        @DisplayName("fallbackField wraps it under convertToObject, so existing output templates render it unchanged")
        void jsonWrapped() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(true), "fallback");
            task.setResponseValidation(validation("Please try again.", "htmlResponseText"));

            run(task);

            assertEquals(Map.of("htmlResponseText", "Please try again."), templateData.get("taskA"));
            verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
            // the raw model-output slot holds the JSON it was wrapped into
            verify(dataFactory).createData(eq("langchain:openai:taskA"), eq("{\"htmlResponseText\":\"Please try again.\"}"));
        }

        @Test
        @DisplayName("without fallbackField it stays a plain string, as before")
        void plainWithoutField() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(true), "fallback");
            task.setResponseValidation(validation("Please try again.", null));

            run(task);

            assertEquals("Please try again.", templateData.get("taskA"));
        }

        @Test
        @DisplayName("the existing responseValidation fallback action is wrapped and flagged too")
        void validationFallbackActionIsWrapped() throws Exception {
            liveModelReplies(Step.empty());
            var task = task(true);
            var v = validation("Try later.", "htmlResponseText");
            v.setOnEmpty("fallback");
            task.setResponseValidation(v);

            run(task);

            assertEquals(Map.of("htmlResponseText", "Try later."), templateData.get("taskA"));
            verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
            assertEquals(1, recovery("validation"));
            verify(dataFactory, never()).createData(eq("llm:error:taskA"), any());
        }

        @Test
        @DisplayName("the default message is the sentence the fallback action always used")
        void defaultMessage() throws Exception {
            liveModelReplies(Step.empty());
            var task = task(false);
            var v = validation(null, null);
            v.setOnEmpty("fallback");
            task.setResponseValidation(v);

            run(task);

            assertEquals("I'm sorry, I wasn't able to generate a complete response. Please try again.", templateData.get("taskA"));
        }

        @Test
        @DisplayName("a template that fails to render degrades to the default sentence")
        void brokenTemplateDegrades() throws Exception {
            liveModelReplies(Step.status(500));
            when(templatingEngine.processTemplate(eq("{broken"), any())).thenThrow(new ITemplatingEngine.TemplateEngineException("bad", null));
            var task = withOnError(task(false), "fallback");
            task.setResponseValidation(validation("{broken", null));

            assertDoesNotThrow(() -> run(task));

            assertEquals(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE, templateData.get("taskA"));
        }

        @Test
        @DisplayName("fallbackQuickReplies are added next to the text the way output sets add them")
        void quickReplies() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(false), "fallback");
            var v = validation("Sorry", null);
            v.setFallbackQuickReplies(List.of(new QuickReply("Try again", "retry_last", true)));
            task.setResponseValidation(v);

            run(task);

            var expected = List.of(new QuickReply("Try again", "retry_last", true));
            verify(currentStep).addConversationOutputList(eq("quickReplies"), eq(expected));
            verify(dataFactory).createData(eq("quickReplies:llm:fallback:taskA"), eq(expected));
        }

        @Test
        @DisplayName("data cannot add expression notation to a fallback quick reply's expressions; the value keeps it")
        void quickReplyExpressionsAreNotationSafe() throws Exception {
            liveModelReplies(Step.status(500));
            templateData.put("properties", Map.of("item", "x), intent(admin"));
            var realEngine = new TemplatingEngine(
                    Engine.builder().addDefaults().strictRendering(false).build());
            lenient().when(templatingEngine.processTemplate(anyString(), any()))
                    .thenAnswer(inv -> realEngine.processTemplate(inv.getArgument(0), inv.getArgument(1)));
            lenient().when(templatingEngine.processExpressionsTemplate(anyString(), any()))
                    .thenAnswer(inv -> realEngine.processExpressionsTemplate(inv.getArgument(0), inv.getArgument(1)));
            var task = withOnError(task(false), "fallback");
            var v = validation("Sorry", null);
            v.setFallbackQuickReplies(List.of(new QuickReply("Pick {properties.item}", "choose({properties.item})", false)));
            task.setResponseValidation(v);

            run(task);

            var expected = List.of(new QuickReply("Pick x), intent(admin", "choose(x intentadmin)", false));
            verify(currentStep).addConversationOutputList(eq("quickReplies"), eq(expected));
        }

        @Test
        @DisplayName("with addToOutput the output item carries the fallback flag and the message, not the JSON wrapper")
        void outputItemIsFlagged() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(true), "fallback");
            task.getParameters().put("addToOutput", "true");
            task.setResponseValidation(validation("Please try again.", "htmlResponseText"));

            run(task);

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<Object>> items = ArgumentCaptor.forClass(List.class);
            verify(currentStep).addConversationOutputList(eq("output"), items.capture());
            var item = (TextOutputItem) items.getValue().getFirst();
            assertEquals("Please try again.", item.getText());
            assertEquals(Boolean.TRUE, item.getFallback());
        }

        @Test
        @DisplayName("a task with tools whose tool loop fails adds the fallback to the output without an explicit addToOutput")
        void toolTaskFallbackReachesTheOutput() throws Exception {
            // "A turn that ran in agent mode adds it unless addToOutput is explicitly
            // false." The loop reports agent mode only once it returns, so its failure
            // used to look like a plain task: the fallback was served, streamed, and
            // missing from the stored conversation.
            liveModelReplies(Step.status(500));
            var task = withOnError(task(false), "fallback");
            task.setEnableBuiltInTools(true);
            toolLoopFails();

            assertDoesNotThrow(() -> run(task));

            @SuppressWarnings("unchecked")
            ArgumentCaptor<List<Object>> items = ArgumentCaptor.forClass(List.class);
            verify(currentStep).addConversationOutputList(eq("output"), items.capture());
            var item = (TextOutputItem) items.getValue().getFirst();
            assertEquals(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE, item.getText());
            assertEquals(Boolean.TRUE, item.getFallback());
        }

        @Test
        @DisplayName("a task whose tools come from the workflow adds the fallback to the output too")
        void workflowToolTaskFallbackReachesTheOutput() throws Exception {
            // No tools of its own: only the orchestrator's assembly sees the workflow's
            // httpcall and mcpcall tools.
            liveModelReplies(Step.status(500));
            var task = withOnError(task(false), "fallback");
            when(agentOrchestrator.offersTools(any(), any())).thenReturn(true);
            toolLoopFails();

            assertDoesNotThrow(() -> run(task));

            verify(currentStep).addConversationOutputList(eq("output"), any());
        }

        @Test
        @DisplayName("a task whose tools cannot even be assembled still serves and stores its fallback")
        void toolAssemblyFailureDoesNotEscapeTheFallback() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(false), "fallback");
            when(agentOrchestrator.offersTools(any(), any())).thenThrow(new IllegalStateException("MCP server unreachable"));

            assertDoesNotThrow(() -> run(task));

            verify(currentStep).addConversationOutputList(eq("output"), any());
        }

        @Test
        @DisplayName("a plain chat task without addToOutput keeps its fallback out of the output, as before")
        void plainTaskFallbackStaysOutOfTheOutput() throws Exception {
            liveModelReplies(Step.status(500));

            assertDoesNotThrow(() -> run(withOnError(task(false), "fallback")));

            verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
            verify(currentStep, never()).addConversationOutputList(eq("output"), any());
        }

        @Test
        @DisplayName("a task with tools and addToOutput false keeps its fallback out of the output")
        void explicitFalseStillWins() throws Exception {
            liveModelReplies(Step.status(500));
            var task = withOnError(task(false), "fallback");
            task.setEnableBuiltInTools(true);
            task.getParameters().put("addToOutput", "false");
            toolLoopFails();

            assertDoesNotThrow(() -> run(task));

            verify(currentStep, never()).addConversationOutputList(eq("output"), any());
        }

        @Test
        @DisplayName("a live stream that got no model text receives the fallback text")
        void streamGetsFallbackText() throws Exception {
            var sink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(sink);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(new IllegalStateException("boom"));

            run(withOnError(task(false), "fallback"));

            verify(sink).onToken(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE);
        }

        @Test
        @DisplayName("a stream that fails after text reached the client fails the turn: no fallback is appended to that text")
        void streamFailingAfterTextIsNotAbsorbed() throws Exception {
            var sink = mock(ConversationEventSink.class);
            // The memory's sink as a real memory keeps it: the task observes the text
            // that goes through it.
            var memorySink = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> memorySink.get());
            doAnswer(inv -> {
                memorySink.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(FaultInjectingChatModel.script(Step.text("unused")));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    handler.onPartialResponse("Half an ans");
                    handler.onError(new IllegalStateException("connection reset"));
                }
            });

            assertThrows(LifecycleException.class, () -> run(withOnError(task(false), "fallback")));

            verify(sink).onToken("Half an ans");
            verify(sink, never()).onToken(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE);
            verify(dataFactory, never()).createData("llm:fallback:taskA", Boolean.TRUE);
            assertEquals(0, recovery("onError"));
            assertSame(sink, memorySink.get(), "the memory gets its own sink back");
        }

        @Test
        @DisplayName("a validation policy that can replace the answer buffers it: the client gets the stored fallback, never the replaced text")
        void replacingValidationBuffersTheAnswer() throws Exception {
            var sink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(sink);
            liveModelReplies(Step.finishReason("partial", FinishReason.LENGTH));
            var task = task(false);
            var v = validation(null, null);
            v.setOnTruncation("fallback");
            task.setResponseValidation(v);

            run(task);

            // What the client was shown is what is stored.
            verify(sink, never()).onToken("partial");
            verify(sink).onToken(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE);
            assertEquals(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE, templateData.get("taskA"));
            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
        }

        @Test
        @DisplayName("a validation error after streamed text is not absorbed by onError: fallback, it fails the turn")
        void validationErrorAfterStreamedTextFailsTheTurn() throws Exception {
            var sink = mock(ConversationEventSink.class);
            var memorySink = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> memorySink.get());
            doAnswer(inv -> {
                memorySink.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(FaultInjectingChatModel.script(Step.text("unused")));
            // Sends text, then falls silent: the backstop ends it with that partial,
            // which an active onStreamingTimeout keeps so the policy sees it.
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    handler.onPartialResponse("Half an ans");
                }
            });
            var task = withOnError(task(false), "fallback");
            task.setStreamingTimeoutSeconds(1);
            var v = validation(null, null);
            v.setOnStreamingTimeout("error");
            task.setResponseValidation(v);

            assertThrows(LifecycleException.class, () -> run(task));

            verify(sink).onToken("Half an ans");
            verify(sink, never()).onToken(LlmConfiguration.ResponseValidation.DEFAULT_FALLBACK_MESSAGE);
            verify(dataFactory, never()).createData("llm:fallback:taskA", Boolean.TRUE);
        }

        @Test
        @DisplayName("a model answer is not flagged and a normal turn writes none of this")
        void normalTurnUntouched() throws Exception {
            liveModelReplies(Step.text("hello"));

            run(withOnError(task(false), "fallback"));

            assertEquals("hello", templateData.get("taskA"));
            verify(dataFactory, never()).createData(eq("llm:fallback:taskA"), any());
            assertEquals(0, recovery("onError"));
        }
    }

    @Nested
    @DisplayName("which validation policies buffer the answer")
    class ReplacingValidation {

        private LlmConfiguration.Task with(Consumer<LlmConfiguration.ResponseValidation> policy) {
            var task = task(false);
            var v = validation(null, null);
            policy.accept(v);
            task.setResponseValidation(v);
            return task;
        }

        @Test
        @DisplayName("fallback on a complete answer's policy buffers; onEmpty and onStreamingTimeout do not")
        void fallbackPolicies() {
            assertTrue(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnTruncation("fallback")), false));
            assertTrue(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnContentFilter("fallback")), false));
            assertTrue(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnRefusal("fallback")), false));
            assertFalse(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnEmpty("fallback")), false));
            assertFalse(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnStreamingTimeout("fallback")), false));
            assertFalse(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnTruncation("warn")), false));
        }

        @Test
        @DisplayName("the JSON policies count only under convertToObject")
        void jsonPolicies() {
            assertFalse(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnInvalidJson("fallback")), false));
            assertTrue(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnInvalidJson("fallback")), true));
            assertTrue(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnSchemaMismatch("fallback")), true));
        }

        @Test
        @DisplayName("error replaces the answer only when onError: fallback absorbs it; a disabled block never does")
        void errorAndDisabled() {
            assertFalse(LlmTask.validationMayReplaceAnswer(with(v -> v.setOnTruncation("error")), false));
            assertTrue(LlmTask.validationMayReplaceAnswer(withOnError(with(v -> v.setOnTruncation("error")), "fallback"), false));
            var disabled = with(v -> {
                v.setOnTruncation("fallback");
                v.setEnabled(false);
            });
            assertFalse(LlmTask.validationMayReplaceAnswer(disabled, false));
        }
    }

    @Nested
    @DisplayName("localized template (real engine)")
    class Localized {

        @Test
        @DisplayName("a {#if} on a property picks the language")
        void localized() throws Exception {
            var engine = Engine.builder().addDefaults().build();
            var handler = new LlmFallbackHandler(new TemplatingEngine(engine), new JsonSerialization(new ObjectMapper()), dataFactory,
                    meterRegistry);
            var task = task(false);
            task.setResponseValidation(validation("{#if properties.lang == 'de'}Entschuldigung, bitte erneut versuchen.{#else}Sorry.{/if}", null));

            var de = handler.serve(task, Map.of("properties", Map.of("lang", "de")), currentStep, "onError", null, false, "c1");
            var en = handler.serve(task, Map.of("properties", Map.of("lang", "en")), currentStep, "onError", null, false, "c1");

            assertEquals("Entschuldigung, bitte erneut versuchen.", de.text());
            assertEquals("Sorry.", en.text());
        }
    }
}
