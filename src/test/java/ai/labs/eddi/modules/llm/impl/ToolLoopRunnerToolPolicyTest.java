/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.agenttests.ToolMockRegistry;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalGate;
import ai.labs.eddi.engine.hitl.tools.ToolApprovalRequiredException;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolRepeatGuardConfig;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import ai.labs.eddi.modules.llm.tools.impl.AttachmentTextExtractor;
import ai.labs.eddi.modules.llm.tools.impl.ReadAttachmentTool;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.FinishReason;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Tool-loop policies wired through the real {@link ToolExecutionService} and
 * {@link ToolCacheService}: conversation-bound tools and failures are never
 * cached, {@code discover_tools} activates from its untruncated result, and the
 * per-response / per-turn call caps answer every refused call.
 */
@DisplayName("ToolLoopRunner — cache, discovery and call-cap policies")
class ToolLoopRunnerToolPolicyTest {

    private ToolLoopRunner runner;
    private ToolResponseTruncator truncator;
    private ToolCostTracker costTracker;
    private SimpleMeterRegistry serviceMeters;
    private LlmConfiguration.Task task;

    @BeforeEach
    void setUp() throws Exception {
        ToolCacheService cache = new ToolCacheService();
        setField(cache, "cacheFactory", new CacheFactory());
        setField(cache, "meterRegistry", new SimpleMeterRegistry());
        cache.init();

        ToolRateLimiter rateLimiter = new ToolRateLimiter();
        setField(rateLimiter, "meterRegistry", new SimpleMeterRegistry());
        rateLimiter.init();

        costTracker = new ToolCostTracker();
        setField(costTracker, "meterRegistry", new SimpleMeterRegistry());
        costTracker.init();
        serviceMeters = new SimpleMeterRegistry();

        ToolExecutionService service = new ToolExecutionService();
        setField(service, "cacheService", cache);
        setField(service, "rateLimiter", rateLimiter);
        setField(service, "costTracker", costTracker);
        setField(service, "meterRegistry", serviceMeters);
        service.init();

        truncator = mock(ToolResponseTruncator.class);
        lenient().when(truncator.truncateIfNeeded(any(), any(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> i.getArgument(2));

        runner = new ToolLoopRunner(service, truncator, null, null, new ToolApprovalGate(),
                new ToolApprovalGateSupport(new ChatTranscriptCodec()), null, new ToolResultGuardrail(new SimpleMeterRegistry()));
        task = new LlmConfiguration.Task();
        task.setId("tool-policy");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static IConversationMemory memory(String conversationId) {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getUserId()).thenReturn("user-1");
        when(memory.getAgentId()).thenReturn("agent-a");
        when(memory.getConversationId()).thenReturn(conversationId);
        return memory;
    }

    private String run(ToolExecutionRequest request, Map<String, ToolExecutor> executors, IConversationMemory memory, boolean lazy,
                       List<ToolSpecification> builtIns, List<ToolSpecification> active) {
        return runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), executors, Map.of(), Map.of(),
                Map.of(request.name(), "builtin"), 100, null, memory.getConversationId(), false, true, false, task, lazy, builtIns, active);
    }

    private static ToolExecutor reflected(Object tool, String method) throws Exception {
        return ToolObjectReflector.executorFor(tool, tool.getClass().getMethod(method));
    }

    @Nested
    @DisplayName("cache")
    class CacheTests {

        @Test
        @DisplayName("listAttachments in conversation B never returns conversation A's files (same user)")
        void attachmentListIsNotSharedAcrossConversations() throws Exception {
            IAttachmentStore store = mock(IAttachmentStore.class);
            when(store.listAccessible("conv-A"))
                    .thenReturn(List.of(new IAttachmentStore.Attachment("ref-a", "alpha-A.txt", "text/plain", 3, "conv-A")));
            when(store.listAccessible("conv-B")).thenReturn(List.of());
            var request = ToolExecutionRequest.builder().id("c1").name("listAttachments").arguments("{}").build();

            String inA = run(request, Map.of("listAttachments", reflected(new ReadAttachmentTool(store, new AttachmentTextExtractor(1000),
                    "conv-A"), "listAttachments")), memory("conv-A"), false, List.of(), new ArrayList<>());
            String inB = run(request, Map.of("listAttachments", reflected(new ReadAttachmentTool(store, new AttachmentTextExtractor(1000),
                    "conv-B"), "listAttachments")), memory("conv-B"), false, List.of(), new ArrayList<>());

            assertTrue(inA.contains("alpha-A.txt"), inA);
            assertTrue(inB.contains("No attachments are available"), "conversation B saw: " + inB);
        }

        @Test
        @DisplayName("a typed failure is executed again on the next call, not served from the cache")
        void failureIsNotCached() throws Exception {
            FlakyTool tool = new FlakyTool();
            // Identical arguments on every call: they are what the cache key is built
            // from, so a cached failure would be served back for all three.
            var request = ToolExecutionRequest.builder().id("c1").name("fetch").arguments("{\"page\":\"https://example.com\"}").build();
            Map<String, ToolExecutor> executors = Map.of("fetch", ToolObjectReflector.executorFor(tool,
                    FlakyTool.class.getMethod("fetch")));

            String first = run(request, executors, memory("conv-1"), false, List.of(), new ArrayList<>());
            String second = run(request, executors, memory("conv-1"), false, List.of(), new ArrayList<>());
            String third = run(request, executors, memory("conv-1"), false, List.of(), new ArrayList<>());

            assertTrue(first.contains("Error: upstream unavailable"), first);
            assertTrue(second.contains("page content"), "the recovered call must run, was: " + second);
            assertTrue(third.contains("page content"), third);
            assertEquals(2, tool.calls.get(), "the success IS cached; only the failure was not");
        }
    }

    /** An httpcall-like tool that counts how often it is really asked. */
    private static final class CountingHttpTool implements ToolExecutor, RefusalAwareToolExecutor {
        final AtomicInteger asked = new AtomicInteger();
        private final boolean refuses;

        CountingHttpTool(boolean refuses) {
            this.refuses = refuses;
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            return executeJudged(request, null).result();
        }

        @Override
        public Outcome executeJudged(ToolExecutionRequest request, ToolMockRegistry.MockResult mock) {
            asked.incrementAndGet();
            return refuses
                    ? Outcome.refused("{\"error\": \"The request was NOT sent: the arguments cannot be placed.\"}")
                    : Outcome.ran("{\"id\": 7}");
        }
    }

    @Nested
    @DisplayName("cache and argument refusals")
    class RefusalCacheTests {

        private String callTwice(CountingHttpTool tool) {
            task.setToolCacheScopes(Map.of("createUser", "global"));
            var request = ToolExecutionRequest.builder().id("c1").name("createUser").arguments("{\"name\":\"x\"}").build();
            String first = null;
            for (int i = 0; i < 2; i++) {
                first = runner.executeSingleToolCallResult(request, memory("conv-1"), new ArrayList<>(), Map.of("createUser", tool), Map.of(),
                        Map.of(), Map.of("createUser", "http"), 100, null, "conv-1", false, true, false, task, false, List.of(),
                        new ArrayList<>());
            }
            return first;
        }

        @Test
        @DisplayName("a refusal is judged again by the next identical call, not served from the cache")
        void refusalIsNotCached() {
            CountingHttpTool tool = new CountingHttpTool(true);
            callTwice(tool);
            assertEquals(2, tool.asked.get(), "the second call must reach the tool, not replay the refusal");
        }

        @Test
        @DisplayName("a successful httpcall result is still cached")
        void successIsStillCached() {
            CountingHttpTool tool = new CountingHttpTool(false);
            callTwice(tool);
            assertEquals(1, tool.asked.get());
        }
    }

    @Test
    @DisplayName("discover_tools activates from its untruncated result even when a response limit applies")
    void discoverToolsParsesUntruncatedResult() {
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(i -> {
            String result = i.getArgument(2);
            return result.substring(0, Math.min(20, result.length()));
        });
        StringBuilder json = new StringBuilder("{\"tools\":[");
        List<ToolSpecification> builtIns = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            json.append(i > 0 ? "," : "").append("{\"name\":\"tool").append(i).append("\",\"description\":\"a long description\"}");
            builtIns.add(ToolSpecification.builder().name("tool" + i).description("d").build());
        }
        json.append("]}");
        var request = ToolExecutionRequest.builder().id("c1").name("discover_tools").arguments("{}").build();
        List<ToolSpecification> active = new ArrayList<>();

        run(request, Map.of("discover_tools", (req, id) -> json.toString()), memory("conv-1"), true, builtIns, active);

        // Thirty listed, the first maxToolsInContext (default 20) activated: a parse
        // of the truncated text would have activated none.
        assertEquals(20, active.size(), "the discovered tools are activated, up to the ceiling");
    }

    @Nested
    @DisplayName("repeat guard")
    class RepeatGuardTests {

        private final AtomicInteger executed = new AtomicInteger();
        private final List<ChatRequest> requests = new ArrayList<>();

        private AgentOrchestrator.ToolSetup setup(String result) {
            ToolExecutor failing = (request, memoryId) -> {
                executed.incrementAndGet();
                return result;
            };
            var spec = ToolSpecification.builder().name("getUser").description("d").build();
            return new AgentOrchestrator.ToolSetup(List.of(spec), Map.of("getUser", failing), Map.of("getUser", "http"), List.of(spec),
                    Map.of(), Map.of(), Map.of());
        }

        /**
         * A model that sends the same call every round, with the key order shuffled.
         */
        private ChatModel stubbornModel() {
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                String args = requests.size() % 2 == 0 ? "{\"a\":1,\"b\":2}" : "{\"b\":2,\"a\":1}";
                return ChatResponse.builder().aiMessage(AiMessage
                        .from(ToolExecutionRequest.builder().id("call_" + requests.size()).name("getUser").arguments(args).build())).build();
            });
            return model;
        }

        private AgentOrchestrator.ExecutionResult runStubborn() throws Exception {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            return runner.executeWithTools(stubbornModel(), null, List.of(UserMessage.from("go")),
                    setup("{\"httpCode\":403,\"body\":\"no\"}"), task, memory("conv-1"), null, -1, 0, null);
        }

        @Test
        @DisplayName("a repeated 403 runs once, is refused, and the turn ends with the escalation message after 3 refusals")
        void repeatedTerminalFailureIsRefusedThenEscalates() throws Exception {
            var result = runStubborn();

            assertEquals(1, executed.get(), "the failing tool must run exactly once");
            assertEquals(4, requests.size(), "1 executed round + 3 refused rounds, then no further model request");
            assertEquals(ToolRepeatGuard.stoppedMessage(3), result.response());
        }

        @Test
        @DisplayName("the classifier sees the RAW result: a 403 wrapped by the provenance guardrail is still refused")
        void classifiesRawResultNotTheGovernedOne() throws Exception {
            String raw = "{\"httpCode\":403,\"body\":\"no\"}";
            runStubborn();

            var firstResult = requests.get(1).messages().stream().filter(m -> m instanceof ToolExecutionResultMessage)
                    .map(m -> ((ToolExecutionResultMessage) m).text()).findFirst().orElseThrow();
            assertTrue(!firstResult.equals(raw) && !firstResult.stripLeading().startsWith("{"),
                    "precondition: the model is shown a guardrail-wrapped result, not the raw JSON: " + firstResult);
            assertEquals(1, executed.get(), "refused although the governed text no longer looks like a 403");
        }

        @Test
        @DisplayName("the allowed-call observer fires only for calls that ran, never for repeat-guard refusals")
        void observerSkipsRefusedCalls() throws Exception {
            var observed = new AtomicInteger();
            runner.setAllowedCallObserver((memory, request, sources, endpoints, approvals, trace) -> observed.incrementAndGet());

            runStubborn();

            assertEquals(1, executed.get());
            assertEquals(1, observed.get(), "3 refused rounds must not be reported as allowed calls");
        }

        /** An httpcall-like tool that refuses its arguments before sending anything. */
        private static class RefusingTool implements ToolExecutor, RefusalAwareToolExecutor {
            @Override
            public String execute(ToolExecutionRequest request, Object memoryId) {
                return executeJudged(request, null).result();
            }

            @Override
            public Outcome executeJudged(ToolExecutionRequest request, ToolMockRegistry.MockResult mock) {
                return Outcome.refused("{\"error\": \"The request was NOT sent: an argument value would change the JSON.\"}");
            }
        }

        @Test
        @DisplayName("a call the tool refused before running is not reported to the allowed-call observer")
        void observerSkipsArgumentRefusals() throws Exception {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            var observed = new AtomicInteger();
            runner.setAllowedCallObserver((memory, request, sources, endpoints, approvals, trace) -> observed.incrementAndGet());
            var spec = ToolSpecification.builder().name("createUser").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(spec), new HashMap<>(Map.of("createUser", new RefusingTool())),
                    new HashMap<>(Map.of("createUser", "http")), List.of(spec), new HashMap<>(), new HashMap<>(), new HashMap<>());
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                return requests.size() == 1
                        ? ChatResponse.builder().aiMessage(AiMessage.from(
                                ToolExecutionRequest.builder().id("c1").name("createUser").arguments("{\"name\":\"x\"}").build())).build()
                        : ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
            });

            var result = runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task, memory("conv-1"), null, -1, 0, null);

            assertEquals("done", result.response());
            assertEquals(0, observed.get(), "an argument refusal is no executed call");
        }

        @Test
        @DisplayName("a call the tool refused before running is neither charged, cached nor counted as a success")
        void argumentRefusalIsNotChargedCachedOrASuccess() throws Exception {
            // CodeRabbit 4728304293: the refusal used to come back to the wrapper as an
            // ordinary result, which charged the tool's price and counted a success.
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(true);
            var judged = new AtomicInteger();
            ToolExecutor tool = new RefusingTool() {
                @Override
                public Outcome executeJudged(ToolExecutionRequest request, ToolMockRegistry.MockResult mock) {
                    judged.incrementAndGet();
                    return super.executeJudged(request, mock);
                }
            };
            var spec = ToolSpecification.builder().name("createUser").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(spec), new HashMap<>(Map.of("createUser", tool)),
                    new HashMap<>(Map.of("createUser", "http")), List.of(spec), new HashMap<>(), new HashMap<>(), new HashMap<>());
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                return requests.size() <= 2
                        ? ChatResponse.builder().aiMessage(AiMessage.from(ToolExecutionRequest.builder().id("c" + requests.size())
                                .name("createUser").arguments("{\"name\":\"x\"}").build())).build()
                        : ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
            });

            var result = runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task, memory("conv-1"), null, -1, 0, null);

            assertEquals("done", result.response());
            assertEquals(2, judged.get(), "the identical second call is judged again, not served the refusal from the cache");
            assertNull(costTracker.getToolCosts("createUser"), "a call that never ran is not charged");
            assertNull(serviceMeters.find("eddi.tool.execution.success").tag("tool", "createUser").counter(),
                    "a refusal is no success");
            assertEquals(2.0, serviceMeters.get("eddi.tool.execution.failure").tag("tool", "createUser").counter().count());
        }

        /**
         * Maps that tolerate a null key, like the real ones; Map.of throws on a null
         * lookup.
         */
        private AgentOrchestrator.ToolSetup hashMapSetup() {
            var spec = ToolSpecification.builder().name("getUser").description("d").build();
            return new AgentOrchestrator.ToolSetup(List.of(spec), new HashMap<>(), new HashMap<>(), List.of(spec),
                    new HashMap<>(), new HashMap<>(), new HashMap<>());
        }

        @Test
        @DisplayName("a repeated nameless call degrades to tool-not-found instead of failing the turn")
        void namelessRepeatedCallDoesNotFailTheTurn() throws Exception {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                return requests.size() <= 3
                        ? ChatResponse.builder().aiMessage(AiMessage.from(
                                ToolExecutionRequest.builder().id("call_" + requests.size()).name(null).arguments("{}").build())).build()
                        : ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
            });

            var result = runner.executeWithTools(model, null, List.of(UserMessage.from("go")), hashMapSetup(), task, memory("conv-1"), null, -1,
                    0, null);

            assertEquals("done", result.response());
        }

        @Test
        @DisplayName("the ungated half of a gated batch is guarded too: a repeated failing call is refused, not run, before the pause")
        void ungatedHalfOfGatedBatchIsGuarded() throws Exception {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            ToolExecutor failing = (request, memoryId) -> {
                executed.incrementAndGet();
                return "{\"httpCode\":403,\"body\":\"no\"}";
            };
            ToolExecutor gatedTool = (request, memoryId) -> "deployed";
            var getUser = ToolSpecification.builder().name("getUser").description("d").build();
            var deploy = ToolSpecification.builder().name("deploy").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(getUser, deploy), new HashMap<>(Map.of("getUser", failing, "deploy", gatedTool)),
                    new HashMap<>(Map.of("getUser", "http", "deploy", "http")), List.of(getUser, deploy), new HashMap<>(), new HashMap<>(),
                    new HashMap<>());
            ChatModel model = mock(ChatModel.class);
            when(model.chat(any(ChatRequest.class))).thenReturn(ChatResponse.builder().aiMessage(AiMessage.from(List.of(
                    ToolExecutionRequest.builder().id("c1").name("getUser").arguments("{\"a\":1,\"b\":2}").build(),
                    ToolExecutionRequest.builder().id("c2").name("getUser").arguments("{\"b\":2,\"a\":1}").build(),
                    ToolExecutionRequest.builder().id("c3").name("deploy").arguments("{}").build()))).build());
            var approvals = new ToolApprovalsConfig();
            approvals.setRequireApproval(List.of("deploy"));

            var pause = assertThrows(ToolApprovalRequiredException.class,
                    () -> runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task, memory("conv-1"), approvals, 0, 0,
                            null));

            assertEquals(1, executed.get(), "the identical second call must be refused by the guard on the pre-pause path");
            assertTrue(pause.getBatch().getTraceSoFar().stream().anyMatch(t -> "tool_repeat_refused".equals(t.get("type"))),
                    "trace: " + pause.getBatch().getTraceSoFar());
        }

        @Test
        @DisplayName("enabled:false restores the old behaviour: the call runs every round up to the iteration cap")
        void disabledGuardRunsEveryRound() throws Exception {
            var config = new ToolRepeatGuardConfig();
            config.setEnabled(false);
            task.setToolRepeatGuard(config);

            runStubborn();

            assertEquals(10, executed.get());
        }
    }

    @Nested
    @DisplayName("call caps")
    class CallCapTests {

        private AiMessage response(int calls) {
            return AiMessage.from(IntStream.range(0, calls)
                    .mapToObj(i -> ToolExecutionRequest.builder().id("call_" + i).name("calculate").arguments("{}").build()).toList());
        }

        @Test
        @DisplayName("50 calls in one response: 20 admitted, 30 answered NOT_EXECUTED")
        void perResponseCap() {
            List<ChatMessage> messages = new ArrayList<>();
            List<Map<String, Object>> trace = new ArrayList<>();

            var call = response(50);
            var admission = ToolLoopRunner.admitWithinCallCaps(call, 20, 100, 0);
            assertTrue(messages.isEmpty(), "nothing is answered before the admitted calls ran");
            admission.answerRefused(call, messages, trace, null);
            var admitted = admission.admitted();

            assertEquals(20, admitted.size());
            assertEquals(30, messages.size(), "every refused call still gets its one result");
            var refusal = (ToolExecutionResultMessage) messages.getFirst();
            assertEquals("call_20", refusal.id());
            assertTrue(refusal.text().contains("NOT_EXECUTED") && refusal.text().contains("maxToolCallsPerIteration"), refusal.text());
            assertEquals(30, trace.stream().filter(t -> "tool_call_capped".equals(t.get("type"))).count());
        }

        @Test
        @DisplayName("through the loop: refused results follow the executed ones, so every result is in call order")
        void resultsStayInCallOrder() throws Exception {
            task.setMaxToolCallsPerIteration(2);
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            AtomicInteger executed = new AtomicInteger();
            ToolExecutor calc = (request, memoryId) -> "result " + executed.incrementAndGet();
            var spec = ToolSpecification.builder().name("calculate").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(spec), Map.of("calculate", calc), Map.of("calculate", "builtin"), List.of(spec),
                    Map.of(), Map.of(), Map.of());
            ChatModel model = mock(ChatModel.class);
            List<ChatRequest> requests = new ArrayList<>();
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                return requests.size() == 1
                        ? ChatResponse.builder().aiMessage(response(3)).build()
                        : ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
            });

            var result = runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task, memory("conv-1"), null, -1, 0,
                    null);

            assertEquals("done", result.response());
            assertEquals(2, executed.get());
            List<String> resultIds = requests.get(1).messages().stream().filter(m -> m instanceof ToolExecutionResultMessage)
                    .map(m -> ((ToolExecutionResultMessage) m).id()).toList();
            assertEquals(List.of("call_0", "call_1", "call_2"), resultIds);
            var last = (ToolExecutionResultMessage) requests.get(1).messages().getLast();
            assertTrue(last.text().contains("NOT_EXECUTED"), last.text());
        }

        @Test
        @DisplayName("a response cut off at the output token limit: no call runs, each is answered, and the model can try again")
        void cutOffCallsDoNotRun() throws Exception {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            AtomicInteger executed = new AtomicInteger();
            ToolExecutor calc = (request, memoryId) -> "result " + executed.incrementAndGet();
            var spec = ToolSpecification.builder().name("calculate").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(spec), Map.of("calculate", calc), Map.of("calculate", "builtin"), List.of(spec),
                    Map.of(), Map.of(), Map.of());
            ChatModel model = mock(ChatModel.class);
            List<ChatRequest> requests = new ArrayList<>();
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                requests.add(invocation.getArgument(0));
                return switch (requests.size()) {
                    case 1 -> ChatResponse.builder().aiMessage(response(2)).finishReason(FinishReason.LENGTH).build();
                    case 2 -> ChatResponse.builder().aiMessage(response(1)).finishReason(FinishReason.TOOL_EXECUTION).build();
                    default -> ChatResponse.builder().aiMessage(AiMessage.from("done")).build();
                };
            });

            var result = runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task, memory("conv-1"), null, -1, 0,
                    null);

            assertEquals("done", result.response());
            assertEquals(1, executed.get(), "only the call of the complete response ran");
            List<String> refusals = requests.get(1).messages().stream().filter(m -> m instanceof ToolExecutionResultMessage)
                    .map(m -> ((ToolExecutionResultMessage) m).text()).toList();
            assertEquals(2, refusals.size(), "every call still gets its one result");
            assertTrue(refusals.stream().allMatch(text -> text.contains("NOT_EXECUTED") && text.contains("output token limit")),
                    refusals.toString());
        }

        @Test
        @DisplayName("a turn cancelled mid-loop (lost cluster lease, /cancel, GDPR stop) runs no further tool and no further model call")
        void cancelledTurnStopsTheLoop() {
            task.setMaxToolContextTokens(-1);
            task.setEnableToolCaching(false);
            AtomicBoolean cancelled = new AtomicBoolean();
            AtomicInteger executed = new AtomicInteger();
            ToolExecutor calc = (request, memoryId) -> {
                executed.incrementAndGet();
                cancelled.set(true); // e.g. the lease was taken over while this tool ran
                return "result";
            };
            var spec = ToolSpecification.builder().name("calculate").description("d").build();
            var setup = new AgentOrchestrator.ToolSetup(List.of(spec), Map.of("calculate", calc), Map.of("calculate", "builtin"), List.of(spec),
                    Map.of(), Map.of(), Map.of());
            ChatModel model = mock(ChatModel.class);
            AtomicInteger modelCalls = new AtomicInteger();
            when(model.chat(any(ChatRequest.class))).thenAnswer(invocation -> {
                modelCalls.incrementAndGet();
                return ChatResponse.builder().aiMessage(response(3)).build();
            });
            IConversationMemory memory = memory("conv-1");
            when(memory.isCancelled()).thenAnswer(i -> cancelled.get());

            assertThrows(LifecycleException.class, () -> runner.executeWithTools(model, null, List.of(UserMessage.from("go")), setup, task,
                    memory, null, -1, 0, null));

            assertEquals(1, executed.get(), "the other two calls of the batch must not run once the turn is cancelled");
            assertEquals(1, modelCalls.get(), "no further model call for a cancelled turn");
        }

        @Test
        @DisplayName("the per-turn cap counts the calls already made this turn")
        void perTurnCap() {
            List<ChatMessage> messages = new ArrayList<>();

            var call = response(10);
            var admission = ToolLoopRunner.admitWithinCallCaps(call, 20, 100, 95);
            admission.answerRefused(call, messages, new ArrayList<>(), null);
            var admitted = admission.admitted();

            assertEquals(5, admitted.size());
            assertTrue(((ToolExecutionResultMessage) messages.getFirst()).text().contains("maxToolCallsPerTurn"));
        }

        @Test
        @DisplayName("within the caps nothing is refused")
        void withinCaps() {
            List<ChatMessage> messages = new ArrayList<>();
            var admission = ToolLoopRunner.admitWithinCallCaps(response(3), 20, 100, 0);
            admission.answerRefused(response(3), messages, new ArrayList<>(), null);
            assertEquals(3, admission.admitted().size());
            assertTrue(messages.isEmpty());
        }

        @Test
        @DisplayName("defaults, the -1 opt-out, and the maxToolIterations ceiling")
        void capResolution() {
            assertEquals(20, ToolLoopRunner.effectiveCallCap(null, ToolLoopRunner.DEFAULT_MAX_TOOL_CALLS_PER_ITERATION));
            assertEquals(Integer.MAX_VALUE, ToolLoopRunner.effectiveCallCap(-1, 20));
            assertEquals(Integer.MAX_VALUE, ToolLoopRunner.effectiveCallCap(0, 20));
            assertEquals(7, ToolLoopRunner.effectiveCallCap(7, 20));
            assertEquals(2, ToolLoopRunner.admitWithinCallCaps(response(2), Integer.MAX_VALUE, Integer.MAX_VALUE, 500).admitted().size(),
                    "uncapped admits everything");

            var task = new LlmConfiguration.Task();
            assertEquals(10, ToolLoopRunner.effectiveMaxToolIterations(task));
            task.setMaxToolIterations(5_000);
            assertEquals(ToolLoopRunner.MAX_TOOL_ITERATIONS_CEILING, ToolLoopRunner.effectiveMaxToolIterations(task));
            task.setMaxToolIterations(3);
            assertEquals(3, ToolLoopRunner.effectiveMaxToolIterations(task));
        }

        @Test
        @DisplayName("tool_call entries in the trace are what the per-turn count resumes from")
        void countsTraceCalls() {
            List<Map<String, Object>> trace = new ArrayList<>(List.of(Map.of("type", "tool_call"), Map.of("type", "tool_result"),
                    Map.of("type", "tool_call")));
            assertEquals(2, ToolLoopRunner.countToolCalls(trace));
        }
    }

    /** A shared bean that fails once, then answers. */
    @ApplicationScoped
    public static class FlakyTool {
        final AtomicInteger calls = new AtomicInteger();

        @Tool("fetch a page")
        public String fetch() {
            if (calls.incrementAndGet() == 1) {
                throw new ToolFailureException("Error: upstream unavailable");
            }
            return "page content";
        }
    }
}
