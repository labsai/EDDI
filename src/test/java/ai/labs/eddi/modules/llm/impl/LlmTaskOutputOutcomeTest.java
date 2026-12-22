/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import dev.langchain4j.model.chat.StreamingChatModel;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel;
import ai.labs.eddi.modules.llm.testing.FaultInjectingChatModel.Step;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * R3: {@code convertToObject} never throws on malformed model output, on either
 * the live path or the HITL resume path, and records what it found under
 * {@code llm:output:outcome:<taskId>} and {@code eddi.llm.output{outcome}}. The
 * live path is driven by the scripted {@link FaultInjectingChatModel}.
 */
@DisplayName("LlmTask — output outcome (R3)")
class LlmTaskOutputOutcomeTest {

    private static final String OUTCOME_KEY = "llm:output:outcome:taskA";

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

        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine,
                new JsonSerialization(new ObjectMapper()), prePostUtils, chatModelRegistry,
                mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), conversationSummarizer,
                promptSnippetService, globalVariableResolver, counterweightService,
                identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(),
                meterRegistry, new CallerIdentityContext(null, null));
    }

    private static LlmConfiguration.Task task(boolean convertToObject, boolean tools) {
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
        t.setEnableBuiltInTools(tools);
        return t;
    }

    private void liveModelReplies(Step... script) throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(FaultInjectingChatModel.script(script));
    }

    private void resumeReplies(String reply) throws Exception {
        var batch = new PendingToolCallBatch();
        batch.setLlmTaskId("taskA");
        batch.setLlmTaskIndex(0);
        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.APPROVED);
        when(memory.getHitlPendingToolCalls()).thenReturn(batch);
        when(memory.getHitlResumeDecision()).thenReturn(decision);
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(mock(ChatModel.class));
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult(reply, new ArrayList<>()));
    }

    private void runLive(boolean convertToObject) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task(convertToObject, false))));
    }

    private void runResume() throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task(true, true))));
    }

    private double counted(String outcome) {
        var counter = meterRegistry.find("eddi.llm.output").tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("live path")
    class Live {

        @Test
        @DisplayName("truncated JSON does not fail the turn; the raw string is stored and the outcome is invalid")
        void truncatedJsonDoesNotThrow() throws Exception {
            String truncated = "{\"htmlResponseText\": \"half an ans";
            liveModelReplies(Step.text(truncated));

            assertDoesNotThrow(() -> runLive(true));

            assertEquals(truncated, templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            assertEquals(1, counted("invalid"));
        }

        @Test
        @DisplayName("prose does not fail the turn either")
        void proseDoesNotThrow() throws Exception {
            liveModelReplies(Step.text("Sorry, I can only answer in prose."));

            assertDoesNotThrow(() -> runLive(true));

            assertEquals("Sorry, I can only answer in prose.", templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
        }

        @Test
        @DisplayName("a fenced reply is repaired into an object")
        void fencedReplyIsRepaired() throws Exception {
            liveModelReplies(Step.text("```json\n{\"htmlResponseText\":\"hi\"}\n```"));

            runLive(true);

            assertEquals(Map.of("htmlResponseText", "hi"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "repaired");
            assertEquals(1, counted("repaired"));
        }

        @Test
        @DisplayName("a clean reply is valid")
        void cleanReplyIsValid() throws Exception {
            liveModelReplies(Step.text("{\"htmlResponseText\":\"hi\"}"));

            runLive(true);

            assertEquals(Map.of("htmlResponseText", "hi"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "valid");
            assertEquals(1, counted("valid"));
        }

        @Test
        @DisplayName("an empty reply is recorded as empty")
        void emptyReply() throws Exception {
            liveModelReplies(Step.empty());

            assertDoesNotThrow(() -> runLive(true));

            verify(dataFactory).createData(OUTCOME_KEY, "empty");
            assertEquals(1, counted("empty"));
        }

        @Test
        @DisplayName("without convertToObject nothing is parsed and no outcome is recorded")
        void noConvertNoOutcome() throws Exception {
            liveModelReplies(Step.text("```json\n{}\n```"));

            runLive(false);

            assertEquals("```json\n{}\n```", templateData.get("taskA"));
            verify(dataFactory, never()).createData(eq(OUTCOME_KEY), any());
            assertEquals(0, meterRegistry.find("eddi.llm.output").counters().size());
        }

        @Test
        @DisplayName("the outcome key is not a client-visible snapshot key")
        void outcomeKeyStaysOutOfSnapshots() {
            // ConversationMemoryUtilities passes only input:initial, actions*, output*
            // and quickReplies* keys into a client snapshot.
            String key = LlmTask.KEY_OUTPUT_OUTCOME;
            assertTrue(key.startsWith("llm:"));
            assertFalse(key.startsWith("output") || key.startsWith("actions") || key.startsWith("quickReplies") || key.startsWith("input"));
        }
    }

    private static final String REASON_KEY = "llm:output:reason:taskA";
    private static final String SHAPE_SCHEMA = "{\"type\":\"object\",\"required\":[\"htmlResponseText\"],"
            + "\"properties\":{\"htmlResponseText\":{\"type\":\"string\",\"minLength\":1}}}";

    private LlmConfiguration shaped(String schema, List<String> nonBlank, boolean tools) {
        var t = task(true, tools);
        if (schema != null) {
            t.getParameters().put("responseSchema", schema);
        }
        t.setNonBlankFields(nonBlank);
        return new LlmConfiguration(List.of(t));
    }

    @Nested
    @DisplayName("shape validation (R4)")
    class Shape {

        @Test
        @DisplayName("valid JSON missing a required field: parsed object kept, outcome schema_mismatch, reason recorded")
        void requiredMissingKeepsParsedObject() throws Exception {
            liveModelReplies(Step.text("{\"other\":\"x\"}"));

            assertDoesNotThrow(() -> llmTask.execute(memory, shaped(SHAPE_SCHEMA, null, false)));

            assertEquals(Map.of("other", "x"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "schema_mismatch");
            verify(dataFactory).createData(REASON_KEY, "schema: $.htmlResponseText required");
            assertEquals(1, counted("schema_mismatch"));
            assertEquals(0, counted("valid"));
        }

        @Test
        @DisplayName("an empty answer is caught by nonBlankFields with no schema at all")
        void blankFieldWithoutSchema() throws Exception {
            liveModelReplies(Step.text("{\"htmlResponseText\":\"\"}"));

            llmTask.execute(memory, shaped(null, List.of("htmlResponseText"), false));

            verify(dataFactory).createData(OUTCOME_KEY, "schema_mismatch");
            verify(dataFactory).createData(REASON_KEY, "nonBlank: $.htmlResponseText");
            assertEquals(Map.of("htmlResponseText", ""), templateData.get("taskA"));
        }

        @Test
        @DisplayName("a conforming reply is valid and records no reason")
        void conformingIsValid() throws Exception {
            liveModelReplies(Step.text("{\"htmlResponseText\":\"hi\"}"));

            llmTask.execute(memory, shaped(SHAPE_SCHEMA, List.of("htmlResponseText"), false));

            verify(dataFactory).createData(OUTCOME_KEY, "valid");
            verify(dataFactory, never()).createData(eq(REASON_KEY), any());
        }

        @Test
        @DisplayName("an unusable responseSchema skips validation; the turn and the outcome are unaffected")
        void unusableSchemaSkipped() throws Exception {
            liveModelReplies(Step.text("{\"other\":\"x\"}"));

            assertDoesNotThrow(() -> llmTask.execute(memory, shaped("{not a schema", null, false)));

            verify(dataFactory).createData(OUTCOME_KEY, "valid");
        }

        @Test
        @DisplayName("invalid JSON keeps outcome invalid and records the parser's reason")
        void invalidKeepsParserReason() throws Exception {
            liveModelReplies(Step.text("{\"htmlResponseText\": \"cut"));

            llmTask.execute(memory, shaped(SHAPE_SCHEMA, null, false));

            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            verify(dataFactory).createData(REASON_KEY, "truncated JSON");
        }

        @Test
        @DisplayName("the resume path validates the shape the same way")
        void resumePathValidates() throws Exception {
            resumeReplies("{\"other\":1}");

            llmTask.execute(memory, shaped(SHAPE_SCHEMA, null, true));

            verify(dataFactory).createData(OUTCOME_KEY, "schema_mismatch");
            verify(dataFactory).createData(REASON_KEY, "schema: $.htmlResponseText required");
            assertEquals(Map.of("other", 1), templateData.get("taskA"));
        }

        @Test
        @DisplayName("the task's responseSchema reaches the outgoing request natively for openai, and not for anthropic")
        void nativeSchemaWiredThroughTask() throws Exception {
            var model = FaultInjectingChatModel.script(Step.text("{\"htmlResponseText\":\"hi\"}")).repeatLast();
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);

            llmTask.execute(memory, shaped(SHAPE_SCHEMA, null, false));

            var openAiRequest = model.requests().getFirst();
            assertNotNull(openAiRequest.responseFormat());
            assertNotNull(openAiRequest.responseFormat().jsonSchema(), "responseSchema must be forwarded to the policy");

            var anthropic = shaped(SHAPE_SCHEMA, null, false);
            anthropic.tasks().getFirst().setType("anthropic");
            llmTask.execute(memory, anthropic);

            assertNull(model.requests().get(1).responseFormat(), "anthropic cannot take a JSON format, schema or not");
        }

        @Test
        @DisplayName("the reason key is not a client-visible snapshot key")
        void reasonKeyStaysOutOfSnapshots() {
            assertTrue(LlmTask.KEY_OUTPUT_REASON.startsWith("llm:"));
        }
    }

    @Nested
    @DisplayName("HITL resume path")
    class Resume {

        @Test
        @DisplayName("truncated JSON after a resume does not fail the turn and records the outcome")
        void truncatedJsonDoesNotThrow() throws Exception {
            resumeReplies("{\"htmlResponseText\": \"cut o");

            assertDoesNotThrow(() -> runResume());

            assertEquals("{\"htmlResponseText\": \"cut o", templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            assertEquals(1, counted("invalid"));
        }

        @Test
        @DisplayName("a fenced reply after a resume is repaired the same way as on the live path")
        void fencedReplyIsRepaired() throws Exception {
            resumeReplies("```json\n{\"htmlResponseText\":\"ok\"}\n```");

            runResume();

            assertEquals(Map.of("htmlResponseText", "ok"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "repaired");
        }

        @Test
        @DisplayName("plain text after a resume is wrapped the same way as on the live path")
        void plainTextIsWrapped() throws Exception {
            resumeReplies("Done 🎉");

            llmTask.execute(memory, new LlmConfiguration(List.of(rescueTask(true, "wrap", "ignore", null))));

            assertEquals(Map.of("htmlResponseText", "Done 🎉", "quickReplies", List.of()), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "wrapped");
        }
    }

    private static LlmConfiguration.Task rescueTask(boolean tools, String onInvalidJson, String fallbackAction, Map<String, String> aliases) {
        var t = task(true, tools);
        var v = new LlmConfiguration.ResponseValidation();
        v.setEnabled(true);
        v.setOnInvalidJson(onInvalidJson);
        v.setFallbackAction(fallbackAction);
        if ("wrap".equals(onInvalidJson)) {
            v.setWrapField("htmlResponseText");
            v.setWrapDefaults(Map.of("quickReplies", List.of()));
        }
        t.setResponseValidation(v);
        t.setFieldAliases(aliases);
        t.setNonBlankFields(List.of("htmlResponseText"));
        return t;
    }

    private double recovered(String action, String outcome) {
        var counter = meterRegistry.find("eddi.llm.recovery").tag("action", action).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("local rescue of near-miss replies (live path)")
    class Rescue {

        private void run(LlmConfiguration.Task task) throws Exception {
            llmTask.execute(memory, new LlmConfiguration(List.of(task)));
        }

        @Test
        @DisplayName("onInvalidJson=wrap: a plain-text reply is stored as the wrapped object, outcome wrapped, counted, no extra model call")
        void plainTextIsWrapped() throws Exception {
            liveModelReplies(Step.text("您好，已经完成 <strong style=\"color:rgb(230, 0, 0)\">3</strong>"));

            run(rescueTask(false, "wrap", "ignore", null));

            assertEquals(Map.of("htmlResponseText", "您好，已经完成 <strong style=\"color:rgb(230, 0, 0)\">3</strong>", "quickReplies", List.of()),
                    templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "wrapped");
            assertEquals(1, counted("wrapped"));
            assertEquals(1, recovered("wrap", "recovered"));
            assertEquals(0, recovered("retry", "recovered"), "no second model call was asked for");
        }

        @Test
        @DisplayName("a wrapped reply that then breaks the shape is schema_mismatch and is not counted as a recovery")
        void wrappedThenMismatchIsNotRecovered() throws Exception {
            liveModelReplies(Step.text("just text"));
            var t = rescueTask(false, "wrap", "ignore", null);
            t.getResponseValidation().setWrapDefaults(null);
            t.getParameters().put("responseSchema", "{\"type\":\"object\",\"required\":[\"htmlResponseText\",\"other\"]}");

            run(t);

            verify(dataFactory).createData(OUTCOME_KEY, "schema_mismatch");
            assertEquals(0, recovered("wrap", "recovered"));
        }

        @Test
        @DisplayName("wrap leaves a recovery log line")
        void wrapIsLogged() throws Exception {
            var lines = new ArrayList<String>();
            LlmRecoveryLog.observer = lines::add;
            try {
                liveModelReplies(Step.text("just text"));
                run(rescueTask(false, "wrap", "ignore", null));
            } finally {
                LlmRecoveryLog.observer = null;
            }

            assertTrue(lines.stream().anyMatch(l -> l.contains("action=wrap") && l.contains("outcome=recovered") && l.contains("class=invalid_json")),
                    lines.toString());
        }

        @Test
        @DisplayName("a double-escaped reply is repaired, not wrapped")
        void doubleEscaped() throws Exception {
            liveModelReplies(Step.text("{\\\"htmlResponseText\\\": \\\"<p>x</p>\\\"}"));

            run(rescueTask(false, "wrap", "ignore", null));

            assertEquals(Map.of("htmlResponseText", "<p>x</p>"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "repaired");
        }

        @Test
        @DisplayName("fieldAliases rename the key before the shape is checked, with no validation block at all")
        void aliasWithoutResponseValidation() throws Exception {
            liveModelReplies(Step.text("{\"htmlResponseStr\": \"<p>x</p>\"}"));
            var t = task(true, false);
            t.setFieldAliases(Map.of("htmlResponseStr", "htmlResponseText"));
            t.setNonBlankFields(List.of("htmlResponseText"));

            run(t);

            assertEquals(Map.of("htmlResponseText", "<p>x</p>"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "repaired");
        }

        @Test
        @DisplayName("broken JSON is not wrapped: it stays invalid and the not-wrappable decision is counted")
        void brokenJsonIsNotWrapped() throws Exception {
            String broken = "{\"htmlResponseText\": \"cut o";
            liveModelReplies(Step.text(broken));

            run(rescueTask(false, "wrap", "warn", null));

            assertEquals(broken, templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            assertEquals(0, counted("wrapped"));
            assertEquals(1, recovered("wrap", "not_wrappable"));
        }

        @Test
        @DisplayName("a task without the new fields: prose is invalid and stored raw, exactly as before")
        void unconfiguredIsUnchanged() throws Exception {
            liveModelReplies(Step.text("just text"));

            run(task(true, false));

            assertEquals("just text", templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            assertEquals(0, counted("wrapped"));
        }

        @Test
        @DisplayName("recoverFields: a reply with an unescaped quote is stored as the recovered object, outcome recovered, counted and logged, no model call")
        void brokenJsonIsRecovered() throws Exception {
            var lines = new ArrayList<String>();
            LlmRecoveryLog.observer = lines::add;
            var model = FaultInjectingChatModel.script(Step.text("{\n  \"htmlResponseText\": \"Welcome! Type \"ready\" to start. <br>\"\n}"));
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
            var t = rescueTask(false, "wrap", "ignore", null);
            t.getResponseValidation().setRecoverFields(List.of("htmlResponseText"));
            try {
                run(t);
            } finally {
                LlmRecoveryLog.observer = null;
            }

            assertEquals(Map.of("htmlResponseText", "Welcome! Type \"ready\" to start. <br>", "quickReplies", List.of()), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "recovered");
            assertEquals(1, counted("recovered"));
            assertEquals(1, recovered("recover_fields", "recovered"));
            assertEquals(0, recovered("repair", "recovered"), "a recovery is not also counted as a repair");
            assertEquals(1, model.requests().size());
            assertTrue(lines.stream().anyMatch(l -> l.contains("action=recover_fields") && l.contains("outcome=recovered")), lines.toString());
        }

        @Test
        @DisplayName("a streamed turn with recoverFields is buffered: no live streaming model is used, no token reaches the sink before validation, the stored object is the recovered one")
        void recoveredReplyIsNotStreamedLive() throws Exception {
            var sink = mock(ConversationEventSink.class);
            when(memory.getEventSink()).thenReturn(sink);
            when(chatModelRegistry.getOrCreateStreaming(anyString(), any(), any())).thenReturn(mock(StreamingChatModel.class));
            String broken = "{\"htmlResponseText\": \"Type \"ready\" to start";
            liveModelReplies(Step.text(broken));
            var t = rescueTask(false, "ignore", "ignore", null);
            t.getResponseValidation().setRecoverFields(List.of("htmlResponseText"));

            run(t);

            verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
            assertEquals(Map.of("htmlResponseText", "Type \"ready\" to start"), templateData.get("taskA"));
            verify(dataFactory).createData(OUTCOME_KEY, "recovered");
        }

        @Test
        @DisplayName("onUnwrappable=retry: broken JSON is re-asked once and the second reply is stored")
        void unwrappableIsReasked() throws Exception {
            var model = FaultInjectingChatModel.script(Step.text("{\"htmlResponseText\": \"cut o"), Step.text("{\"htmlResponseText\":\"fixed\"}"));
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
            var t = rescueTask(false, "wrap", "fallback", null);
            t.getResponseValidation().setOnUnwrappable("retry");

            run(t);

            assertEquals(Map.of("htmlResponseText", "fixed"), templateData.get("taskA"));
            assertEquals(2, model.requests().size());
            verify(dataFactory).createData(OUTCOME_KEY, "valid");
        }

        @Test
        @DisplayName("onUnwrappable=retry: when the re-ask is also broken, one re-ask only, then fallbackAction applies")
        void unwrappableThenFallback() throws Exception {
            var model = FaultInjectingChatModel.script(Step.text("{\"htmlResponseText\": \"cut o")).repeatLast();
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);
            var t = rescueTask(false, "wrap", "warn", null);
            t.getResponseValidation().setOnUnwrappable("retry");

            run(t);

            assertEquals(2, model.requests().size(), "the first call and exactly one re-ask");
            verify(dataFactory).createData(OUTCOME_KEY, "invalid");
            assertEquals(1, recovered("wrap", "not_wrappable"));
        }

        @Test
        @DisplayName("without onUnwrappable the same broken reply is not re-asked")
        void unwrappableOffByDefault() throws Exception {
            var model = FaultInjectingChatModel.script(Step.text("{\"htmlResponseText\": \"cut o")).repeatLast();
            when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(model);

            run(rescueTask(false, "wrap", "warn", null));

            assertEquals(1, model.requests().size());
        }
    }
}
