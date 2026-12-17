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
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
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
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import dev.langchain4j.data.message.UserMessage;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.guardrails.GuardrailService;
import ai.labs.eddi.modules.llm.guardrails.impl.RegexFilterGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ResponseValidation;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel.Step;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.FinishReason;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * {@code streamTextField} and the {@code retract} mode of output guardrails
 * through the whole LLM task, on the legacy streaming path: what reaches the
 * client while the model writes, what is retracted, and that a task without
 * either setting streams exactly as before.
 */
@DisplayName("LlmTask — streamTextField and retracting output guardrails")
class LlmTaskStreamTextFieldTest {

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
    @Mock
    private ConversationEventSink sink;
    @Mock
    private ChatModel chatModel;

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
        lenient().when(memory.getEventSink()).thenReturn(sink);
        lenient().when(sink.canRetractStreamedText()).thenReturn(true);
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
        lenient().when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(chatModel);

        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, new JsonSerialization(new ObjectMapper()),
                prePostUtils, chatModelRegistry, mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), conversationSummarizer, promptSnippetService, globalVariableResolver,
                counterweightService, identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(), meterRegistry,
                new CallerIdentityContext(null, null));
        llmTask.guardrailService = new GuardrailService(List.of(new RegexFilterGuardrail()), meterRegistry);
    }

    /** A streaming model that answers call N with the chunks of script N. */
    private static final class ScriptedStreamingModel implements StreamingChatModel {
        private final List<List<String>> scripts;
        private final AtomicInteger calls = new AtomicInteger();

        @SafeVarargs
        ScriptedStreamingModel(List<String>... scripts) {
            this.scripts = List.of(scripts);
        }

        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            List<String> chunks = scripts.get(Math.min(calls.getAndIncrement(), scripts.size() - 1));
            for (String chunk : chunks) {
                handler.onPartialResponse(chunk);
            }
            handler.onCompleteResponse(
                    ChatResponse.builder().aiMessage(AiMessage.from(String.join("", chunks))).finishReason(FinishReason.STOP).build());
        }
    }

    private static LlmConfiguration.Task task(boolean convertToObject, String addToOutput) {
        var t = new LlmConfiguration.Task();
        t.setId("taskA");
        t.setType("openai");
        t.setActions(List.of("action1"));
        var params = new HashMap<String, String>();
        params.put("apiKey", "key");
        params.put("modelName", "m");
        params.put("systemMessage", "You are helpful.");
        params.put("convertToObject", String.valueOf(convertToObject));
        params.put("addToOutput", addToOutput);
        t.setParameters(params);
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(1);
        t.setRetry(retry);
        return t;
    }

    private static GuardrailConfig regexGuardrail(String action, String pattern, String streaming) {
        var g = new GuardrailConfig();
        g.setType(RegexFilterGuardrail.TYPE);
        g.setAction(action);
        g.setParameters(Map.of("patterns", pattern));
        g.setStreaming(streaming);
        return g;
    }

    private void run(LlmConfiguration.Task task) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task)));
    }

    private List<String> tokens() {
        var captor = ArgumentCaptor.forClass(String.class);
        verify(sink, atLeast(0)).onToken(captor.capture());
        return new ArrayList<>(captor.getAllValues());
    }

    @Nested
    @DisplayName("streamTextField")
    class TextField {

        @Test
        @DisplayName("addToOutput false: only the field's text streams, the reply is parsed as usual")
        void streamsOnlyTheField() throws Exception {
            var model = new ScriptedStreamingModel(
                    List.of("{\"answer\": \"Hel", "lo!\", \"analysis\": {\"mood\": \"ok\"}, \"quickReplies\": [\"a\"]}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");

            run(task);

            assertEquals(List.of("Hel", "lo!"), tokens());
            assertEquals("Hello!", ((Map<?, ?>) templateData.get("taskA")).get("answer"));
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_TEXT_FIELD).tag("outcome", "streamed").counter().count());
        }

        @Test
        @DisplayName("the field later in the object streams once it is reached")
        void fieldLater() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"analysis\": {\"answer\": \"nested\"}, ", "\"answer\": \"top\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "true");
            task.setStreamTextField("answer");

            run(task);

            assertEquals(List.of("top"), tokens());
        }

        @Test
        @DisplayName("a field that only exists after a rename is shown once from the parsed object, never as raw JSON")
        void aliasedFieldSingleChunk() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"reply\": \"renamed\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");
            task.setFieldAliases(Map.of("reply", "answer"));

            run(task);

            assertEquals(List.of("renamed"), tokens());
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_TEXT_FIELD).tag("outcome", "single_chunk").counter().count());
        }

        @Test
        @DisplayName("a re-ask retracts the streamed text and streams the re-ask's field")
        void reaskRetracts() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"bro", "ken"), List.of("{\"answer\": \"fixed\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");
            var validation = new ResponseValidation();
            validation.setEnabled(true);
            validation.setOnInvalidJson("retry");
            task.setResponseValidation(validation);

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("bro");
            order.verify(sink).onToken("ken");
            order.verify(sink).onStreamRetracted(eq("retry"), eq("taskA"), anyInt());
            order.verify(sink).onLlmRetry("invalid_json", 1);
            order.verify(sink).onToken("fixed");
            assertEquals("fixed", ((Map<?, ?>) templateData.get("taskA")).get("answer"));
        }

        @Test
        @DisplayName("a client that cannot take text back gets a re-asking task buffered: the field once, at the end")
        void reaskBufferedForNonRetractingClient() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"buffered\"}")));
            var task = task(true, "false");
            task.setStreamTextField("answer");
            var validation = new ResponseValidation();
            validation.setEnabled(true);
            validation.setOnInvalidJson("retry");
            task.setResponseValidation(validation);

            run(task);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("buffered"), tokens());
            verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("without streamTextField, addToOutput false still streams nothing (unchanged)")
        void unchangedWithoutField() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"x\"}")));

            run(task(true, "false"));

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            verify(sink, never()).onToken(anyString());
        }
    }

    @Nested
    @DisplayName("output guardrail streaming: retract")
    class Retract {

        @Test
        @DisplayName("a plain answer streams; a redaction retracts it and sends the redacted text")
        void redactRetracts() throws Exception {
            var model = new ScriptedStreamingModel(List.of("The code is ", "SECRET42."));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("The code is ");
            order.verify(sink).onToken("SECRET42.");
            order.verify(sink).onStreamRetracted(eq("guardrail"), eq("taskA"), anyInt());
            order.verify(sink).onToken("The code is [REDACTED].");
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_RETRACTED).tags("reason", "guardrail", "cause", "regex-filter")
                    .counter().count());
        }

        @Test
        @DisplayName("an answer the guardrail passes streams and is not retracted")
        void passes() throws Exception {
            var model = new ScriptedStreamingModel(List.of("All ", "fine."));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("block", "SECRET\\d+", "retract")));

            run(task);

            assertEquals(List.of("All ", "fine."), tokens());
            verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("a block retracts the streamed answer and sends the block message")
        void blockRetracts() throws Exception {
            var model = new ScriptedStreamingModel(List.of("SECRET1 leaked"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(false, "true");
            var guardrail = regexGuardrail("block", "SECRET\\d+", "retract");
            guardrail.setBlockMessage("Sorry, I can't share that.");
            task.setOutputGuardrails(List.of(guardrail));

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("SECRET1 leaked");
            order.verify(sink).onStreamRetracted(eq("guardrail"), eq("taskA"), anyInt());
            order.verify(sink).onToken("Sorry, I can't share that.");
        }

        @Test
        @DisplayName("buffer (the default) still holds the answer back: never streamed, never retracted")
        void bufferUnchanged() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("The code is SECRET42.")));
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", null)));

            run(task);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("The code is [REDACTED]."), tokens());
            verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("a client that cannot take text back gets the retracting guardrail's answer buffered")
        void nonRetractingClientBuffers() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("The code is SECRET42.")));
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));

            run(task);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("The code is [REDACTED]."), tokens());
        }

        @Test
        @DisplayName("with streamTextField: a redaction retracts the field and streams the redacted field once")
        void fieldRedactRetracts() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"code SECRET9\", \"x\": 1}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("code SECRET9");
            order.verify(sink).onStreamRetracted(eq("guardrail"), eq("taskA"), anyInt());
            order.verify(sink).onToken("code [REDACTED]");
        }
    }

    @Nested
    @DisplayName("review round 1")
    class ReviewRound1 {

        private LlmConfiguration.Task fallbackTask() {
            var task = task(true, "true");
            task.setStreamTextField("answer");
            task.setNonBlankFields(List.of("summary"));
            var validation = new ResponseValidation();
            validation.setEnabled(true);
            validation.setOnSchemaMismatch("fallback");
            validation.setFallbackMessage("Sorry, try again.");
            task.setResponseValidation(validation);
            return task;
        }

        @Test
        @DisplayName("a client that cannot retract gets a field task buffered: a fallback replaces nothing it was shown")
        void fieldBufferedOnNonRetractingClient() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"Hello\"}")));

            run(fallbackTask());

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("Sorry, try again."), tokens());
            verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());
        }

        @Test
        @DisplayName("a client that cannot retract gets the field of a plain field task once, after the parse")
        void plainFieldTaskBufferedOnNonRetractingClient() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"Hello\", \"quickReplies\": []}")));
            var task = task(true, "false");
            task.setStreamTextField("answer");

            run(task);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("Hello"), tokens());
        }

        @Test
        @DisplayName("a client that can retract gets the streamed text retracted, then the fallback")
        void fallbackAfterRetraction() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"Hel", "lo\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);

            run(fallbackTask());

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("lo");
            order.verify(sink).onStreamRetracted("fallback", "taskA", 5);
            order.verify(sink).onToken("Sorry, try again.");
        }

        @Test
        @DisplayName("with the turn's text observer in the chain: a streamed field answer that validation rejects (error, onError "
                + "fallback) is retracted and the fallback served, not the turn failed")
        void validationErrorFallbackRetractsThroughObserver() throws Exception {
            // A memory that really holds its sink, so LlmTask's per-task observer sits in
            // the live answer's chain as it does in production.
            var current = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> current.get());
            doAnswer(inv -> {
                current.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"Hel", "lo\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = fallbackTask();
            task.getResponseValidation().setOnSchemaMismatch("error");
            var onError = new LlmConfiguration.OnError();
            onError.setAction("fallback");
            task.setOnError(onError);

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("lo");
            order.verify(sink).onStreamRetracted("fallback", "taskA", 5);
            order.verify(sink).onToken(anyString());
        }

        @Test
        @DisplayName("field mode: a guardrail that changes only JSON the user never saw does not retract")
        void invisibleChangeNotRetracted() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"All good\", \"analysis\": {\"note\": \"SECRET7\"}}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));

            run(task);

            assertEquals(List.of("All good"), tokens());
            verify(sink, never()).onStreamRetracted(anyString(), anyString(), anyInt());
            assertEquals("[REDACTED]", ((Map<?, ?>) ((Map<?, ?>) templateData.get("taskA")).get("analysis")).get("note"));
        }
    }

    @Nested
    @DisplayName("review round 3")
    class ReviewRound3 {

        @Test
        @DisplayName("a plain answer with a retracting guardrail stays buffered while validation can replace it with the fallback")
        void plainRetractKeepsValidationBuffer() throws Exception {
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(FaultInjectingChatModel.script(Step.text("All fine.")));
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));
            var validation = new ResponseValidation();
            validation.setEnabled(true);
            validation.setOnTruncation("fallback");
            validation.setFallbackMessage("Sorry.");
            task.setResponseValidation(validation);

            run(task);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(List.of("All fine."), tokens());
        }

        @Test
        @DisplayName("guardrail_triggered comes before the stream_retracted that withdraws the preview, then the replacement")
        void guardrailEventPrecedesRetraction() throws Exception {
            var model = new ScriptedStreamingModel(List.of("The code is ", "SECRET42."));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(false, "true");
            task.setOutputGuardrails(List.of(regexGuardrail("redact", "SECRET\\d+", "retract")));

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("SECRET42.");
            order.verify(sink).onGuardrailTriggered(eq("regex-filter"), eq("output"), anyString(), eq("taskA"));
            order.verify(sink).onStreamRetracted(eq("guardrail"), eq("taskA"), anyInt());
            order.verify(sink).onToken("The code is [REDACTED].");
        }

        @Test
        @DisplayName("a field streamed from an object the parser did not keep is retracted")
        void fieldOfDiscardedObjectRetracted() throws Exception {
            var model = new ScriptedStreamingModel(List.of("{\"analysis\": \"first\"}\n", "{\"answer\": \"discarded\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");

            run(task);

            // the parser keeps the first object, which has no answer
            assertEquals(Map.of("analysis", "first"), templateData.get("taskA"));
            InOrder order = inOrder(sink);
            order.verify(sink).onToken("discarded");
            order.verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_REPLACED, "taskA", 9);
        }

        @Test
        @DisplayName("no-tools streaming: a transient failure after held-back raw JSON but before any field text is retried")
        void transientFailureBeforeFieldTextRetried() throws Exception {
            var calls = new AtomicInteger();
            StreamingChatModel model = new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    if (calls.getAndIncrement() == 0) {
                        handler.onPartialResponse("{\"analysis\": \"x\", \"ans");
                        handler.onError(new RuntimeException("503 service unavailable"));
                        return;
                    }
                    handler.onPartialResponse("{\"answer\": \"Hello\"}");
                    handler.onCompleteResponse(ChatResponse.builder().aiMessage(AiMessage.from("{\"answer\": \"Hello\"}"))
                            .finishReason(FinishReason.STOP).build());
                }
            };
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "false");
            task.setStreamTextField("answer");
            var retry = new RetryConfiguration();
            retry.setMaxAttempts(2);
            retry.setBackoffDelayMs(1L);
            task.setRetry(retry);

            run(task);

            assertEquals(2, calls.get());
            assertEquals(List.of("Hello"), tokens());
            assertEquals("Hello", ((Map<?, ?>) templateData.get("taskA")).get("answer"));
        }
    }

    @Nested
    @DisplayName("review round 4")
    class ReviewRound4 {

        /**
         * A memory that really holds its sink, so LlmTask's per-task observer is in the
         * chain.
         */
        private void holdSink() {
            var current = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> current.get());
            doAnswer(inv -> {
                current.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
        }

        @Test
        @DisplayName("onError fallback: a provider failure after the field preview streamed retracts it and serves the fallback")
        void providerFailureAfterPreviewServesFallback() throws Exception {
            holdSink();
            StreamingChatModel model = new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    handler.onPartialResponse("{\"answer\": \"Hel");
                    handler.onError(new RuntimeException("400 bad request"));
                }
            };
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "true");
            task.setStreamTextField("answer");
            var onError = new LlmConfiguration.OnError();
            onError.setAction("fallback");
            task.setOnError(onError);

            run(task);

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("Hel");
            order.verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_FALLBACK, "taskA", 3);
            order.verify(sink).onToken(anyString());
        }

        @Test
        @DisplayName("validation error without a fallback: the rejected preview is withdrawn before the turn fails")
        void rejectedPreviewWithdrawnBeforeFailure() throws Exception {
            holdSink();
            var model = new ScriptedStreamingModel(List.of("{\"answer\": \"Hel", "lo\"}"));
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "true");
            task.setStreamTextField("answer");
            task.setNonBlankFields(List.of("summary"));
            var validation = new ResponseValidation();
            validation.setEnabled(true);
            validation.setOnSchemaMismatch("error");
            task.setResponseValidation(validation);

            assertThrows(Exception.class, () -> run(task));

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("lo");
            order.verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_REPLACED, "taskA", 5);
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_RETRACTED).tag("cause", LiveAnswerStream.CAUSE_REJECTED).counter().count());
        }
    }

    @Nested
    @DisplayName("review round 5")
    class ReviewRound5 {

        @Test
        @DisplayName("no fallback: a provider failure after the field preview streamed withdraws the preview before the turn fails")
        void providerFailureWithoutFallbackWithdrawsPreview() throws Exception {
            var current = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> current.get());
            doAnswer(inv -> {
                current.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            StreamingChatModel model = new StreamingChatModel() {
                @Override
                public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
                    handler.onPartialResponse("{\"answer\": \"Hel");
                    handler.onError(new RuntimeException("400 bad request"));
                }
            };
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(model);
            var task = task(true, "true");
            task.setStreamTextField("answer");

            assertThrows(Exception.class, () -> run(task));

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("Hel");
            order.verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_REPLACED, "taskA", 3);
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_RETRACTED).tag("cause", LiveAnswerStream.CAUSE_FAILED).counter().count());
        }

        @Test
        @DisplayName("a tool call that pauses the turn for approval after the field preview streamed withdraws the preview")
        void approvalPauseWithdrawsPreview() throws Exception {
            var current = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> current.get());
            doAnswer(inv -> {
                current.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any()))
                    .thenReturn(new ScriptedStreamingModel(List.of("{\"answer\": \"Hel", "lo\"}")));
            llmTask.toolLoopStreamingEnabled = true;
            when(agentOrchestrator.offersTools(any(), any())).thenReturn(true);
            // The tool round streams its answer field, and asks for a gated tool call.
            when(agentOrchestrator.executeIfToolsEnabled(any(), any(), any(), any(), any(), any(), anyInt(), anyInt(), any())).thenAnswer(inv -> {
                ChatModel bridge = inv.getArgument(0);
                bridge.chat(ChatRequest.builder().messages(UserMessage.from("hi")).build());
                throw new ToolApprovalRequiredException("approval required", null);
            });
            var task = task(true, "false");
            task.setStreamTextField("answer");

            assertThrows(ToolApprovalRequiredException.class, () -> run(task));

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("Hel");
            order.verify(sink).onStreamRetracted(LiveAnswerStream.RETRACT_REPLACED, "taskA", 5);
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_RETRACTED).tag("cause", LiveAnswerStream.CAUSE_PAUSED).counter().count());
        }

        @Test
        @DisplayName("addToOutput false: a postResponse that fails after the field preview withdraws the preview before the turn fails")
        void postResponseFailureWithdrawsPreview() throws Exception {
            var current = new AtomicReference<ConversationEventSink>(sink);
            when(memory.getEventSink()).thenAnswer(inv -> current.get());
            doAnswer(inv -> {
                current.set(inv.getArgument(0));
                return null;
            }).when(memory).setEventSink(any());
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any()))
                    .thenReturn(new ScriptedStreamingModel(List.of("{\"answer\": \"Hel", "lo\"}")));
            doThrow(new IOException("postResponse failed")).when(prePostUtils).runPostResponse(any(), any(), any(), anyInt(), anyBoolean());
            var task = task(true, "false");
            task.setStreamTextField("answer");

            assertThrows(Exception.class, () -> run(task));

            InOrder order = inOrder(sink);
            order.verify(sink).onToken("Hel");
            order.verify(sink).onStreamRetracted(eq(LiveAnswerStream.RETRACT_REPLACED), eq("taskA"), anyInt());
            assertEquals(1, meterRegistry.find(LiveAnswerStream.METER_RETRACTED).tag("cause", LiveAnswerStream.CAUSE_FAILED).counter().count());
        }
    }

    @Nested
    @DisplayName("CodeRabbit review of 6e92751")
    class ReviewRound6 {

        @Test
        @DisplayName("a client that cannot take text back gets the field only after postResponse accepted the turn")
        void singleChunkWaitsForPostResponse() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"Hello\"}")));
            doThrow(new IOException("postResponse failed")).when(prePostUtils).runPostResponse(any(), any(), any(), anyInt(), anyBoolean());
            var task = task(true, "false");
            task.setStreamTextField("answer");

            var failure = assertThrows(Exception.class, () -> run(task));

            assertEquals("postResponse failed", rootCause(failure).getMessage());
            verify(sink, never()).onToken(anyString());
        }

        @Test
        @DisplayName("once postResponse ran, the field follows it as one chunk")
        void singleChunkAfterPostResponse() throws Exception {
            when(sink.canRetractStreamedText()).thenReturn(false);
            when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                    .thenReturn(FaultInjectingChatModel.script(Step.text("{\"answer\": \"Hello\"}")));
            var task = task(true, "false");
            task.setStreamTextField("answer");

            run(task);

            InOrder order = inOrder(prePostUtils, sink);
            order.verify(prePostUtils).runPostResponse(any(), any(), any(), anyInt(), anyBoolean());
            order.verify(sink).onToken("Hello");
        }

        private static Throwable rootCause(Throwable t) {
            while (t.getCause() != null && t.getCause() != t) {
                t = t.getCause();
            }
            return t;
        }
    }
}
