/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.audit.IAuditEntryCollector;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalEntry;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.JournalFailedException;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore.Status;
import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.lifecycle.model.ToolCallDecision;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.model.ConversationProperties;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.OnError;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.ResponseValidation;
import ai.labs.eddi.modules.output.model.types.TextOutputItem;
import ai.labs.eddi.modules.templating.ITemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Stream;

import static ai.labs.eddi.engine.memory.MemoryKeys.ACTIONS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * R12: a HITL-resumed turn shares the recovery policies of a live one — the
 * onError fallback, the same-model re-ask of the final answer (a single model
 * call, no tool replay) and responseValidation's actions — and says so in its
 * recovery lines.
 */
@SuppressWarnings({"rawtypes", "unchecked"})
@DisplayName("LlmTask resume — recovery parity (R12)")
class LlmTaskResumeRecoveryTest {

    private static final String CONVERSATION = "conv-resume-recovery-1";
    private static final String VALID = "{\"answer\":\"hi\"}";
    private static final String PROSE = "Sure, here you go.";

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
    private AgentOrchestrator agentOrchestrator;
    @Mock
    private ChatModel chatModel;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;
    @Mock
    private ConversationEventSink sink;

    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final Map<String, Object> templateData = new HashMap<>();
    private final List<String> recoveryLines = new ArrayList<>();
    private LlmTask llmTask;

    @BeforeEach
    void setUp() throws Exception {
        openMocks(this);
        LlmRecoveryLog.observer = line -> {
            if (line.contains("conversationId=" + CONVERSATION)) {
                recoveryLines.add(line);
            }
        };
        lenient().when(promptSnippetService.getForAgent(any())).thenReturn(Map.of());
        lenient().when(globalVariableResolver.getTemplateData()).thenReturn(Map.of());
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        lenient().when(globalVariableResolver.resolveValue("${vars:fast-model}")).thenReturn("gemini-resolved-1");
        lenient().when(templatingEngine.processTemplate(anyString(), any()))
                .thenAnswer(inv -> inv.getArgument(0, String.class).replace("{|", "").replace("|}", ""));
        lenient().when(dataFactory.createData(anyString(), any())).thenAnswer(inv -> {
            IData d = mock(IData.class);
            lenient().when(d.getResult()).thenAnswer(x -> inv.getArgument(1));
            return d;
        });

        var counterweightService = mock(CounterweightService.class);
        lenient().when(counterweightService.apply(anyString(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(0));
        var identityMaskingService = mock(IdentityMaskingService.class);
        lenient().when(identityMaskingService.apply(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        llmTask = new LlmTask(resourceClientLibrary, dataFactory, memoryItemConverter, templatingEngine, new JsonSerialization(new ObjectMapper()),
                prePostUtils, chatModelRegistry, mock(IApiCallExecutor.class), mock(IAgentStore.class), mock(IWorkflowStore.class),
                ragContextProvider, new TokenCounterFactory(), mock(ConversationSummarizer.class), promptSnippetService, globalVariableResolver,
                counterweightService, identityMaskingService, agentOrchestrator, new ConversationHistoryBuilder(), meterRegistry,
                new CallerIdentityContext(null, null));

        var batch = new PendingToolCallBatch();
        batch.setLlmTaskId("taskA");
        batch.setLlmTaskIndex(0);
        var decision = new HitlDecision();
        decision.setVerdict(HitlVerdict.APPROVED);
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(memory.getConversationId()).thenReturn(CONVERSATION);
        lenient().when(memory.getAgentId()).thenReturn("aaaaaaaaaaaaaaaaaaaaaaaa");
        var actionData = mock(IData.class);
        lenient().when(currentStep.getLatestData(ACTIONS)).thenReturn(actionData);
        lenient().when(actionData.getResult()).thenReturn(List.of("action1"));
        lenient().when(memoryItemConverter.convert(memory)).thenReturn(templateData);
        var output = new ConversationOutput();
        output.put("input", "question");
        lenient().when(memory.getConversationOutputs()).thenReturn(List.of(output));
        lenient().when(memory.getConversationProperties()).thenReturn(new ConversationProperties(memory));
        lenient().when(memory.getHitlPendingToolCalls()).thenReturn(batch);
        lenient().when(memory.getHitlResumeDecision()).thenReturn(decision);
        lenient().when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenReturn(chatModel);
    }

    @AfterEach
    void tearDown() {
        LlmRecoveryLog.observer = null;
    }

    private static LlmConfiguration.Task task(Consumer<LlmConfiguration.Task> tweak) {
        var t = new LlmConfiguration.Task();
        t.setId("taskA");
        t.setType("openai");
        t.setActions(List.of("action1"));
        var params = new HashMap<String, String>();
        params.put("apiKey", "key");
        params.put("modelName", "base-model");
        params.put("addToOutput", "true");
        params.put("convertToObject", "true");
        t.setParameters(params);
        tweak.accept(t);
        return t;
    }

    private static Consumer<LlmConfiguration.Task> validation(Consumer<ResponseValidation> tweak) {
        return t -> {
            var v = new ResponseValidation();
            v.setEnabled(true);
            tweak.accept(v);
            t.setResponseValidation(v);
        };
    }

    private static Consumer<LlmConfiguration.Task> onErrorFallback() {
        return t -> {
            var onError = new OnError();
            onError.setAction(OnError.ACTION_FALLBACK);
            t.setOnError(onError);
        };
    }

    private void run(LlmConfiguration.Task task) throws Exception {
        llmTask.execute(memory, new LlmConfiguration(List.of(task)));
    }

    private static List<ChatMessage> transcript() {
        var call = ToolExecutionRequest.builder().id("call-1").name("lookup").arguments("{}").build();
        return List.of(SystemMessage.from("sys"), UserMessage.from("question"), AiMessage.from(call),
                ToolExecutionResultMessage.from(call, "{\"ok\":true}"));
    }

    private void resumeReturns(String answer, List<ChatMessage> resumeTranscript) throws Exception {
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult(answer, new ArrayList<>(), new HashMap<>(), List.of(), resumeTranscript));
    }

    private TextOutputItem outputItem() {
        var captor = ArgumentCaptor.forClass(List.class);
        verify(currentStep).addConversationOutputList(eq("output"), captor.capture());
        return assertInstanceOf(TextOutputItem.class, captor.getValue().get(0));
    }

    @Test
    @DisplayName("onError=fallback: a failed resumed model phase serves the fallback instead of failing the turn, and the pause is consumed")
    void failedResumeServesTheFallback() throws Exception {
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenThrow(new LifecycleException("provider down"));

        run(task(onErrorFallback().andThen(validation(v -> v.setFallbackMessage("Please try again later.")))));

        var item = outputItem();
        assertEquals("Please try again later.", item.getText());
        assertEquals(Boolean.TRUE, item.getFallback());
        assertEquals("Please try again later.", templateData.get("taskA"));
        verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
        verify(memory).setHitlPendingToolCalls(null);
        assertEquals(1, recoveryLines.stream().filter(l -> l.contains(" action=fallback ")).count(), recoveryLines.toString());
    }

    static List<RuntimeException> failuresNoFallbackMayHide() {
        var collision = OrgCollisionException.refused("fixture key");
        return List.of(new JournalFailedException("outage", new RuntimeException("Failed to claim HITL tool execution")),
                new JournalFailedException("collision", collision), collision,
                new RuntimeException("wrapped by an executor", new JournalFailedException("outage", new RuntimeException("down"))));
    }

    @ParameterizedTest
    @MethodSource("failuresNoFallbackMayHide")
    @DisplayName("onError=fallback: a failed or refused journal claim is no model failure — it propagates, and no answer hides that the tool never ran")
    void aFailedClaimIsNotAnsweredWithTheFallback(RuntimeException failure) throws Exception {
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any())).thenThrow(failure);

        var thrown = assertThrows(RuntimeException.class,
                () -> run(task(onErrorFallback().andThen(validation(v -> v.setFallbackMessage("Please try again later."))))));

        assertSame(failure, thrown);
        verify(currentStep, never()).addConversationOutputList(any(), any());
        verify(dataFactory, never()).createData(eq("llm:fallback:taskA"), any());
        verify(memory, never()).setHitlPendingToolCalls(null);
        assertTrue(recoveryLines.isEmpty(), recoveryLines.toString());
    }

    @Test
    @DisplayName("onError=fallback: a provider the registry refuses on resume is a failed model phase — fallback served, pause consumed")
    void refusedProviderOnResumeServesTheFallback() throws Exception {
        when(chatModelRegistry.getOrCreate(anyString(), any(), any()))
                .thenThrow(new ChatModelRegistry.UnsupportedLlmTaskException("provider 'jlama' is not allowed here"));

        run(task(onErrorFallback().andThen(validation(v -> v.setFallbackMessage("Please try again later.")))));

        var item = outputItem();
        assertEquals("Please try again later.", item.getText());
        assertEquals(Boolean.TRUE, item.getFallback());
        verify(memory).setHitlPendingToolCalls(null);
        verify(agentOrchestrator, never()).resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("without onError the failure still propagates and the pause stays pending (default behaviour)")
    void failedResumeWithoutOnErrorPropagates() throws Exception {
        when(agentOrchestrator.resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any()))
                .thenThrow(new LifecycleException("provider down"));

        assertThrows(LifecycleException.class, () -> run(task(t -> {
        })));

        verify(memory, never()).setHitlPendingToolCalls(null);
        assertTrue(recoveryLines.isEmpty(), recoveryLines.toString());
    }

    static Stream<Exception> refusedModels() {
        return Stream.of(new SecretResolver.SecretNotGrantedException("grant narrowed"),
                new RestrictedProviderPointing.SteerableException("steered by a variable an editor can change"),
                new ChatModelRegistry.UnsupportedLlmTaskException("no such provider"));
    }

    @ParameterizedTest
    @MethodSource("refusedModels")
    @DisplayName("a model refused on resume keeps the calls completed before the pause, uncommitted, and runs no tool (#1179)")
    void refusedModelOnResumeKeepsThePrePauseTrace(Exception refusal) throws Exception {
        Map<String, Object> write = new HashMap<>();
        write.put("tool", "createTicket");
        write.put("result", "ticket-7");
        List<Map<String, Object>> traceSoFar = List.of(write);
        memory.getHitlPendingToolCalls().setTraceSoFar(new ArrayList<>(traceSoFar));
        when(chatModelRegistry.getOrCreate(anyString(), any(), any())).thenThrow(refusal);
        IData traceData = mock(IData.class);
        when(dataFactory.createData(MemoryKeys.LANGCHAIN_TRACE_PREFIX + "openai:taskA", traceSoFar)).thenReturn(traceData);

        run(task(onErrorFallback().andThen(validation(v -> v.setFallbackMessage("Please try again later.")))));

        verify(agentOrchestrator, never()).resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any());
        assertEquals("Please try again later.", outputItem().getText());
        verify(dataFactory).createData(MemoryKeys.LANGCHAIN_TRACE_PREFIX + "openai:taskA", traceSoFar);
        verify(traceData).setCommitted(false);
        verify(currentStep).storeData(traceData);
    }

    // ─── a resume that ends before its tool loop accounts for every call ───

    private IHitlToolJournalStore journalOfAnEarlierAttempt() {
        var calls = new ArrayList<PendingToolCallBatch.PendingToolCall>();
        for (String name : List.of("bookFlight", "bookHotel", "bookCar", "sendMail")) {
            var call = new PendingToolCallBatch.PendingToolCall();
            call.setCallId("id-" + name);
            call.setToolName(name);
            calls.add(call);
        }
        var batch = memory.getHitlPendingToolCalls();
        batch.setPauseEpoch("epoch-1");
        batch.setCalls(calls);
        var refused = new ToolCallDecision();
        refused.setVerdict(HitlVerdict.REJECTED);
        memory.getHitlResumeDecision().setToolDecisions(Map.of("id-sendMail", refused));
        var journal = mock(IHitlToolJournalStore.class);
        when(journal.find(any(), any(), any())).thenReturn(Optional.empty());
        when(journal.find(CONVERSATION, "epoch-1", "id-bookFlight")).thenReturn(
                Optional.of(new JournalEntry(CONVERSATION, "epoch-1", "id-bookFlight", "bookFlight", Status.EXECUTED, "ok", Instant.now(), "r")));
        when(journal.find(CONVERSATION, "epoch-1", "id-bookCar")).thenReturn(
                Optional.of(new JournalEntry(CONVERSATION, "epoch-1", "id-bookCar", "bookCar", Status.EXECUTING, null, null, "r")));
        llmTask.hitlToolJournal = journal;
        return journal;
    }

    private void spendingLimitReached() {
        llmTask.spendGate = mock(LlmSpendGate.class);
        when(llmTask.spendGate.check(any())).thenReturn(new LlmSpendGate.Refusal("conversation_ceiling", "spent"));
    }

    private List<String> visibleTexts() {
        var captor = ArgumentCaptor.forClass(List.class);
        verify(currentStep, atLeast(0)).addConversationOutputList(eq("output"), captor.capture());
        return captor.getAllValues().stream().flatMap(items -> ((List<Object>) items).stream()).map(item -> ((TextOutputItem) item).getText())
                .toList();
    }

    @Test
    @DisplayName("spending limit after a restored pause: no call runs, and each is reported as what it is, in the reply and in the trace")
    void aSpendRefusalAccountsForEveryCall() throws Exception {
        var journal = journalOfAnEarlierAttempt();
        spendingLimitReached();

        run(task(validation(v -> v.setFallbackMessage("Please try again later."))));

        verify(agentOrchestrator, never()).resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any());
        verify(journal, never()).tryClaim(any(), any(), any(), any(), any());
        String notice = visibleTexts().getFirst();
        assertTrue(notice.contains("Already carried out: bookFlight."), notice);
        assertTrue(notice.contains("unknown outcome, please check: bookCar."), notice);
        assertTrue(notice.contains("Approved but not carried out: bookHotel."), notice);
        assertFalse(notice.contains("sendMail"), "the reviewer rejected it: " + notice);
        var trace = ArgumentCaptor.forClass(Object.class);
        verify(dataFactory).createData(eq(MemoryKeys.LANGCHAIN_TRACE_PREFIX + "openai:taskA"), trace.capture());
        assertEquals(List.of("hitl_replayed", "hitl_not_executed", "hitl_outcome_unknown", "hitl_rejected"),
                ((List<Map<String, Object>>) trace.getValue()).stream().map(entry -> entry.get("type")).toList());
        verify(memory).setHitlPendingToolCalls(null);
    }

    @Test
    @DisplayName("spending limit: a task whose reply is not shown shows no notice either")
    void aSpendRefusalOfASilentTaskStaysSilent() throws Exception {
        journalOfAnEarlierAttempt();
        spendingLimitReached();

        run(task(t -> t.getParameters().put("addToOutput", "false")));

        assertTrue(visibleTexts().isEmpty(), visibleTexts().toString());
    }

    @Test
    @DisplayName("spending limit with the journal down: what ran is unknown, so the pause is kept instead of guessing")
    void aSpendRefusalWithoutTheJournalKeepsThePause() throws Exception {
        var journal = journalOfAnEarlierAttempt();
        when(journal.find(any(), any(), any())).thenThrow(new RuntimeException("down"));
        spendingLimitReached();

        assertThrows(JournalFailedException.class, () -> run(task(onErrorFallback())));

        verify(memory, never()).setHitlPendingToolCalls(null);
        assertTrue(visibleTexts().isEmpty(), visibleTexts().toString());
    }

    @Test
    @DisplayName("journal down: the resume stops before it reads or builds anything else, so the outage costs one timeout and not several")
    void theJournalIsAskedBeforeAnythingElse() throws Exception {
        var journal = journalOfAnEarlierAttempt();
        when(journal.find(any(), any(), any())).thenThrow(new RuntimeException("down"));

        assertThrows(JournalFailedException.class, () -> run(task(onErrorFallback())));

        verify(journal, times(1)).find(any(), any(), any());
        verifyNoInteractions(agentOrchestrator, chatModelRegistry);
    }

    @Test
    @DisplayName("changed configuration after a restored pause: the message does not claim that nothing ran")
    void aDriftedConfigurationNamesWhatRan() throws Exception {
        journalOfAnEarlierAttempt();

        run(task(t -> t.setId("another-task")));

        String message = visibleTexts().getFirst();
        assertFalse(message.contains("No gated action was executed"), message);
        assertTrue(message.contains("Already carried out: bookFlight."), message);
        verify(memory).setHitlPendingToolCalls(null);
    }

    @Test
    @DisplayName("onInvalidJson=retry: the resumed answer is re-asked once, over the resumed transcript, and no tool loop runs again")
    void invalidResumedAnswerIsReasked() throws Exception {
        resumeReturns(PROSE, transcript());
        when(agentOrchestrator.reaskFinalAnswer(any(), any(), any(), any(), any(), any()))
                .thenReturn(new AgentOrchestrator.ExecutionResult(VALID, List.of(), Map.of()));

        run(task(validation(v -> v.setOnInvalidJson("retry"))));

        verify(agentOrchestrator, times(1)).resumeToolLoop(any(), any(), any(), any(), any(), anyBoolean(), any());
        var messages = ArgumentCaptor.forClass(List.class);
        verify(agentOrchestrator, times(1)).reaskFinalAnswer(eq(chatModel), messages.capture(), any(), any(), eq(memory), any());
        List<ChatMessage> sent = messages.getValue();
        assertEquals(transcript().size() + 2, sent.size(), "transcript + the bad answer + the corrective message");
        assertInstanceOf(ToolExecutionResultMessage.class, sent.get(3));
        assertInstanceOf(UserMessage.class, sent.get(sent.size() - 1));
        assertEquals(Map.of("answer", "hi"), templateData.get("taskA"));
        assertEquals(1, recoveryLines.stream().filter(l -> l.contains(" action=retry outcome=recovered ")).count(), recoveryLines.toString());
    }

    @Test
    @DisplayName("a resume that recorded no transcript cannot re-ask: nothing is guessed, responseValidation's fallbackAction decides")
    void noTranscriptNoReask() throws Exception {
        resumeReturns(PROSE, List.of());

        run(task(validation(v -> {
            v.setOnInvalidJson("retry");
            v.setFallbackMessage("Please try again.");
        })));

        verify(agentOrchestrator, never()).reaskFinalAnswer(any(), any(), any(), any(), any(), any());
        assertEquals("Please try again.", templateData.get("taskA"));
        verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
    }

    @Test
    @DisplayName("responseValidation applies to a resumed answer: an empty reply with onEmpty=fallback serves the fallback")
    void responseValidationAppliesOnResume() throws Exception {
        resumeReturns("", List.of());

        run(task(validation(v -> {
            v.setOnEmpty("fallback");
            v.setFallbackMessage("Nothing to say.");
        })));

        assertEquals("Nothing to say.", outputItem().getText());
        verify(dataFactory).createData("llm:fallback:taskA", Boolean.TRUE);
    }

    @Test
    @DisplayName("a task that may re-ask is buffered: the resumed answer reaches the stream once, no streaming bridge is built")
    void retryTaskIsBufferedOnResume() throws Exception {
        when(memory.getEventSink()).thenReturn(sink);
        resumeReturns(VALID, transcript());

        run(task(validation(v -> v.setOnInvalidJson("retry"))));

        verify(chatModelRegistry, never()).getOrCreateStreaming(anyString(), any(), any());
        verify(sink, times(1)).onToken(VALID);
    }

    @Test
    @DisplayName("audit:model_name of a resumed turn is the resolved model, not the ${vars:...} template")
    void resumedAuditNameIsResolved() throws Exception {
        when(memory.getAuditCollector()).thenReturn(mock(IAuditEntryCollector.class));
        resumeReturns(VALID, List.of());
        var task = task(t -> {
        });
        task.getParameters().put("modelName", "${vars:fast-model}");

        run(task);

        verify(dataFactory).createData(MemoryKeys.AUDIT_MODEL_NAME, "gemini-resolved-1");
    }

    @Test
    @DisplayName("answeredFrom drops the final text answer and keeps everything the model saw")
    void answeredFromDropsTheFinalAnswer() {
        var call = ToolExecutionRequest.builder().id("c").name("t").arguments("{}").build();
        List<ChatMessage> seen = List.of(UserMessage.from("q"), AiMessage.from(call), ToolExecutionResultMessage.from(call, "r"));
        List<ChatMessage> withAnswer = new ArrayList<>(seen);
        withAnswer.add(AiMessage.from("the answer"));

        assertEquals(seen, ToolLoopResumer.answeredFrom(withAnswer));
        assertEquals(seen, ToolLoopResumer.answeredFrom(seen), "an exhausted loop ends on tool results: nothing to drop");
        assertTrue(ToolLoopResumer.answeredFrom(List.of()).isEmpty());
    }
}
