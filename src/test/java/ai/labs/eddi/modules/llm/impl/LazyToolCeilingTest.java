/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.MemorySnapshotService;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.QuotaCheckResult;
import ai.labs.eddi.modules.apicalls.impl.IApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.ToolRepeatGuardConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolInvocation;
import ai.labs.eddi.modules.llm.tools.impl.CalculatorTool;
import ai.labs.eddi.modules.llm.tools.impl.DataFormatterTool;
import ai.labs.eddi.modules.llm.tools.impl.DateTimeTool;
import ai.labs.eddi.modules.llm.tools.impl.DiscoverToolsTool;
import ai.labs.eddi.modules.llm.tools.impl.FetchToolResponsePageTool;
import ai.labs.eddi.modules.llm.tools.impl.PdfReaderTool;
import ai.labs.eddi.modules.llm.tools.impl.TextSummarizerTool;
import ai.labs.eddi.modules.llm.tools.impl.WeatherTool;
import ai.labs.eddi.modules.llm.tools.impl.WebScraperTool;
import ai.labs.eddi.modules.llm.tools.impl.WebSearchTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code maxToolsInContext} as a ceiling on the lazily-activated tools of a
 * turn: several discoveries in one turn, eviction order, what is never evicted,
 * the note to the model and retention across turns.
 */
@DisplayName("LAZY tool ceiling (maxToolsInContext)")
class LazyToolCeilingTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name + " does things").build();
    }

    private static List<String> names(List<ToolSpecification> specs) {
        return specs.stream().map(ToolSpecification::name).toList();
    }

    private static String discovered(String... names) throws Exception {
        List<Map<String, String>> tools = new ArrayList<>();
        for (String name : names) {
            tools.add(Map.of("name", name));
        }
        return MAPPER.writeValueAsString(Map.of("tools", tools, "count", names.length));
    }

    // ─── LazyToolCeiling directly ───

    @Nested
    @DisplayName("activation and eviction")
    class Unit {

        private final List<ToolSpecification> lazy = new ArrayList<>();
        private final ToolSpecification discover = spec(DiscoverToolsTool.NAME);
        private final ToolSpecification eager = spec("eagerTool");
        private final ToolSpecification reply = spec("reply");

        @BeforeEach
        void setUp() {
            for (int i = 1; i <= 8; i++) {
                lazy.add(spec("t" + i));
            }
            lazy.add(discover);
        }

        private List<ToolSpecification> active(String... lazyNames) {
            List<ToolSpecification> active = new ArrayList<>(List.of(discover, eager, reply));
            for (String name : lazyNames) {
                active.add(lazy.stream().filter(s -> s.name().equals(name)).findFirst().orElseThrow());
            }
            return active;
        }

        @Test
        @DisplayName("least recently activated first; a re-discovered tool becomes the most recent")
        void leastRecentlyActivatedFirst() throws Exception {
            var active = active("t1", "t2", "t3", "t4");

            var first = LazyToolCeiling.activate(discovered("t5", "t6"), lazy, active, 5);
            assertEquals(List.of("t1"), first.unloaded());
            assertEquals(2, first.activated());
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t2", "t3", "t4", "t5", "t6"), names(active));

            // t2 is re-discovered: no new activation, but it is now the most recent ...
            var again = LazyToolCeiling.activate(discovered("t2"), lazy, active, 5);
            assertEquals(0, again.activated());
            assertTrue(again.unloaded().isEmpty());
            // ... so the next discovery unloads t3, not t2.
            var next = LazyToolCeiling.activate(discovered("t7"), lazy, active, 5);
            assertEquals(List.of("t3"), next.unloaded());
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t4", "t5", "t6", "t2", "t7"), names(active));
        }

        @Test
        @DisplayName("the current call's tools, discover_tools, the reply tool and eager tools are never evicted")
        void protectedToolsStay() throws Exception {
            var active = active("t1", "t2");

            var activation = LazyToolCeiling.activate(discovered("t3", "t4"), lazy, active, 2);

            assertEquals(List.of("t1", "t2"), activation.unloaded());
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t3", "t4"), names(active));
        }

        @Test
        @DisplayName("a discovery naming more than the ceiling activates its first ones only, and the total is the ceiling")
        void oversizedDiscoveryIsCapped() throws Exception {
            var active = active("t1");

            var activation = LazyToolCeiling.activate(discovered("t2", "t3", "t4", "t5"), lazy, active, 3);

            assertEquals(List.of("t1"), activation.unloaded());
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t2", "t3", "t4"), names(active));
        }

        @Test
        @DisplayName("the note is the first field of the result and names the unloaded tools; nothing unloaded leaves it unchanged")
        void noteInResult() throws Exception {
            String result = discovered("t3");
            assertSame(result, LazyToolCeiling.annotate(result, new LazyToolCeiling.Activation(1, List.of())));

            String annotated = LazyToolCeiling.annotate(result, new LazyToolCeiling.Activation(1, List.of("t1", "t2")));
            JsonNode root = MAPPER.readTree(annotated);
            assertEquals("note", root.fieldNames().next());
            assertTrue(root.get("note").asText().startsWith("2 tools from earlier discoveries were unloaded to stay within the limit"),
                    annotated);
            assertTrue(root.get("note").asText().contains("call discover_tools again to reload any of them"), annotated);
            assertEquals("t1", root.get("unloaded").get(0).asText());
            assertEquals("t3", root.get("tools").get(0).get("name").asText(), "the discovery itself is kept");
        }

        @Test
        @DisplayName("enforce trims an oversized starting surface to the ceiling, oldest first, lazy tools only")
        void enforceTrimsStartingSurface() {
            var active = active("t1", "t2", "t3", "t4");

            var unloaded = LazyToolCeiling.enforce(active, lazy, Set.of(), 2);

            assertEquals(List.of("t1", "t2"), unloaded);
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t3", "t4"), names(active));
        }

        @Test
        @DisplayName("the legacy three-argument activation still activates everything it is given")
        void legacyActivationUnbounded() throws Exception {
            var active = active();
            ToolLoopRunner.activateDiscoveredTools(discovered("t1", "t2", "t3"), lazy, active);
            assertEquals(List.of("discover_tools", "eagerTool", "reply", "t1", "t2", "t3"), names(active));
        }
    }

    // ─── through the real tool loop ───

    private static final int GROUPS = 4;
    private static final int TOOLS_PER_GROUP = 20;
    private static final String SCHEMA = "{\"type\":\"object\",\"properties\":{\"htmlResponseText\":{\"type\":\"string\"}},"
            + "\"required\":[\"htmlResponseText\"]}";

    private AgentOrchestrator orchestrator;
    private ConversationMemory memory;
    private final List<String> executed = new ArrayList<>();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUpOrchestrator() throws Exception {
        WorkflowTraversal.clearCache();

        var agentStore = mock(IAgentStore.class);
        var workflowStore = mock(IWorkflowStore.class);
        var resourceClientLibrary = mock(IResourceClientLibrary.class);
        var agentConfig = new AgentConfiguration();
        agentConfig.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf1?version=1")));
        when(agentStore.read("agent-1", 1)).thenReturn(agentConfig);
        var workflow = new WorkflowConfiguration();
        for (int g = 0; g < GROUPS; g++) {
            var step = new WorkflowConfiguration.WorkflowStep();
            step.setType(URI.create("eddi://ai.labs.httpcalls"));
            step.getConfig().put("uri", "eddi://ai.labs.apicalls/apicallstore/apicalls/group" + g + "?version=1");
            workflow.getWorkflowSteps().add(step);
            when(resourceClientLibrary.getResource(URI.create("eddi://ai.labs.apicalls/apicallstore/apicalls/group" + g + "?version=1"),
                    ApiCallsConfiguration.class)).thenReturn(group(g));
        }
        when(workflowStore.read("wf1", 1)).thenReturn(workflow);

        IJsonSerialization json = mock(IJsonSerialization.class);
        when(json.deserialize(anyString(), any(Class.class))).thenAnswer(inv -> MAPPER.readValue((String) inv.getArgument(0), Map.class));
        when(json.serialize(any())).thenAnswer(inv -> MAPPER.writeValueAsString(inv.getArgument(0)));
        IMemoryItemConverter converter = mock(IMemoryItemConverter.class);
        when(converter.convert(any())).thenAnswer(inv -> new HashMap<String, Object>());

        IApiCallExecutor apiCallExecutor = mock(IApiCallExecutor.class);
        when(apiCallExecutor.execute(any(ApiCall.class), any(), any(), any())).thenAnswer(inv -> {
            executed.add(((ApiCall) inv.getArgument(0)).getName());
            return Map.of("status", 200);
        });
        when(apiCallExecutor.resolve(any(ApiCall.class), any(), any(), any())).thenAnswer(inv -> ResolvedRequest.of(
                ((ApiCall) inv.getArgument(0)).getRequest().getMethod(), "http://api.example.com/x", Map.of(), Map.of(), "{}", true));

        var toolExecutionService = mock(ToolExecutionService.class);
        when(toolExecutionService.executeToolWrapped(any(ToolInvocation.class), anyString(), nullable(String.class), any(), any(Supplier.class),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt(), anyInt())).thenAnswer(inv -> ((Supplier<String>) inv.getArgument(4)).get());
        var tenantQuotaService = mock(TenantQuotaService.class);
        when(tenantQuotaService.getDefaultTenantId()).thenReturn("t");
        when(tenantQuotaService.checkCostBudget(any(), anyDouble())).thenReturn(QuotaCheckResult.OK);
        var journalStore = mock(IHitlToolJournalStore.class);
        when(journalStore.tryClaim(anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn(true);
        var truncator = mock(ToolResponseTruncator.class);
        when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any())).thenAnswer(inv -> inv.getArgument(2));
        var calculator = mock(CalculatorTool.class);
        when(calculator.calculate(anyString())).thenReturn("42");

        orchestrator = new AgentOrchestrator(calculator, mock(DateTimeTool.class), mock(WebSearchTool.class), mock(DataFormatterTool.class),
                mock(WebScraperTool.class), mock(TextSummarizerTool.class), mock(PdfReaderTool.class), mock(WeatherTool.class),
                mock(FetchToolResponsePageTool.class), toolExecutionService, mock(McpToolProviderManager.class), mock(A2AToolProviderManager.class),
                workflowStore, resourceClientLibrary, apiCallExecutor, json, converter, mock(IUserMemoryStore.class), truncator,
                tenantQuotaService, mock(MemorySnapshotService.class), null, null, null, null, agentStore, journalStore,
                new ConversationHistoryBuilder(), new TokenCounterFactory());

        memory = new ConversationMemory("conv-1", "agent-1", 1, "user-1");
    }

    private static ApiCallsConfiguration group(int g) {
        var config = new ApiCallsConfiguration();
        config.setTargetServerUrl("http://api.example.com");
        config.setDescription("Area" + g + ": read area-" + g + " resources");
        List<ApiCall> calls = new ArrayList<>();
        for (int t = 0; t < TOOLS_PER_GROUP; t++) {
            var request = new Request();
            request.setMethod("GET");
            request.setPath("/area" + g + "/resources/{resourceId}/op" + t);
            var call = new ApiCall();
            call.setName(toolName(g, t));
            call.setDescription("GET /area" + g + "/op" + t + ": reads op" + t + " of one area-" + g + " resource.");
            Map<String, String> parameters = new LinkedHashMap<>();
            parameters.put("resourceId", "The id of the resource.");
            call.setParameters(parameters);
            call.setRequest(request);
            calls.add(call);
        }
        config.setHttpCalls(calls);
        return config;
    }

    private static String toolName(int g, int t) {
        return "readArea" + g + "Op" + t;
    }

    private static LlmConfiguration.Task task() {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-A");
        task.setEnableBuiltInTools(false);
        task.setEnableHttpCallTools(true);
        task.setEnableMcpCallTools(false);
        task.setMaxToolContextTokens(-1);
        task.setToolLoadingStrategy(LlmConfiguration.ToolLoadingStrategy.LAZY);
        task.setLazySources(List.of("http"));
        return task;
    }

    private static ToolExecutionRequest call(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    private static ToolExecutionRequest discoverGroup(String id, int g) {
        return call(id, DiscoverToolsTool.NAME, "{\"group\":\"group" + g + "\"}");
    }

    private static final class ScriptedModel implements ChatModel {
        final List<ChatRequest> requests = new ArrayList<>();
        private final Deque<ChatResponse> script = new ArrayDeque<>();

        ScriptedModel then(ToolExecutionRequest... calls) {
            script.add(ChatResponse.builder().aiMessage(AiMessage.from(List.of(calls))).build());
            return this;
        }

        ScriptedModel thenAnswer(String text) {
            script.add(ChatResponse.builder().aiMessage(AiMessage.from(text)).build());
            return this;
        }

        @Override
        public ChatResponse doChat(ChatRequest request) {
            requests.add(request);
            return script.isEmpty() ? ChatResponse.builder().aiMessage(AiMessage.from("done")).build() : script.poll();
        }

        List<String> requestNames(int index) {
            var specs = requests.get(index).toolSpecifications();
            return specs == null ? List.of() : names(specs);
        }

        List<String> toolResults() {
            List<String> results = new ArrayList<>();
            for (ChatMessage message : requests.get(requests.size() - 1).messages()) {
                if (message instanceof ToolExecutionResultMessage result) {
                    results.add(result.text());
                }
            }
            return results;
        }
    }

    private void run(ScriptedModel model, LlmConfiguration.Task task) throws Exception {
        orchestrator.executeIfToolsEnabled(model, "You operate the API.", List.of(UserMessage.from("check everything")), task, memory, null, 0);
    }

    private static long lazyCount(List<String> requestNames) {
        return requestNames.stream().filter(n -> n.startsWith("readArea")).count();
    }

    @Test
    @DisplayName("three grouped discoveries of 20 tools each in one turn leave at most 20 lazily active")
    void threeDiscoveriesStayWithinCeiling() throws Exception {
        var model = new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1)).then(discoverGroup("c3", 2))
                .thenAnswer("ok");

        run(model, task());

        assertEquals(4, model.requests.size());
        for (int i = 0; i < model.requests.size(); i++) {
            assertTrue(lazyCount(model.requestNames(i)) <= 20, "request " + i + ": " + model.requestNames(i));
            assertTrue(model.requestNames(i).contains(DiscoverToolsTool.NAME), "discover_tools is never unloaded");
        }
        // The last discovery's tools are the ones loaded.
        var last = model.requestNames(3);
        assertEquals(IntStream.range(0, TOOLS_PER_GROUP).mapToObj(t -> toolName(2, t)).toList(),
                last.stream().filter(n -> n.startsWith("readArea")).toList());
    }

    @Test
    @DisplayName("the discovery that unloads tools says so in its result")
    void evictionNoteReachesTheModel() throws Exception {
        var model = new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1)).thenAnswer("ok");

        run(model, task());

        var results = model.toolResults();
        assertEquals(2, results.size());
        assertFalse(results.get(0).contains("unloaded"), results.get(0));
        assertTrue(results.get(1).contains("20 tools from earlier discoveries were unloaded"), results.get(1));
        assertTrue(results.get(1).contains(toolName(0, 0)), "names the unloaded tools: " + results.get(1));
    }

    @Test
    @DisplayName("the reply tool and eager (non-lazy) tools stay on every request; only lazy tools count")
    void replyAndEagerToolsStay() throws Exception {
        var task = task();
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator"));
        task.setAnswerMode("tool");
        Map<String, String> parameters = new HashMap<>();
        parameters.put("convertToObject", "true");
        parameters.put("responseSchema", SCHEMA);
        task.setParameters(parameters);
        task.setMaxToolsInContext(5);
        var model = new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1)).then(discoverGroup("c3", 2))
                .then(call("r1", "reply", "{\"htmlResponseText\":\"ok\"}"));

        run(model, task);

        for (int i = 0; i < model.requests.size(); i++) {
            var request = model.requestNames(i);
            assertTrue(request.contains("reply"), "request " + i + ": " + request);
            assertTrue(request.contains("calculate"), "request " + i + ": " + request);
            assertTrue(lazyCount(request) <= 5, "request " + i + ": " + request);
        }
        assertEquals(5, lazyCount(model.requestNames(3)));
    }

    @Test
    @DisplayName("lazyRetention: conversation carries the post-eviction set, at most the ceiling")
    void retentionStaysWithinCeiling() throws Exception {
        var task = task();
        task.setLazyRetention("conversation");
        run(new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1)).thenAnswer("ok"), task);

        @SuppressWarnings("unchecked")
        List<String> remembered = (List<String>) memory.getCurrentStep().getLatestData(LazyToolCatalog.activatedKey(task)).getResult();
        assertEquals(20, remembered.size());
        assertTrue(remembered.stream().allMatch(n -> n.startsWith("readArea1")), remembered.toString());

        memory.startNextStep();
        var next = new ScriptedModel().thenAnswer("ok");
        run(next, task);
        assertEquals(20, lazyCount(next.requestNames(0)));
    }

    @Test
    @DisplayName("a carried record from before the ceiling (over the cap) is trimmed to the most recent, in recorded order")
    void oversizedLegacyRecordIsTrimmed() throws Exception {
        var task = task();
        task.setLazyRetention("conversation");
        task.setMaxToolsInContext(3);
        List<String> legacy = List.of(toolName(0, 0), toolName(1, 5), toolName(0, 1), toolName(2, 7), toolName(0, 2));
        memory.getCurrentStep().storeData(new Data<>(LazyToolCatalog.activatedKey(task), legacy));
        memory.startNextStep();

        var model = new ScriptedModel().thenAnswer("ok");
        run(model, task);

        assertEquals(List.of(toolName(0, 1), toolName(2, 7), toolName(0, 2)),
                model.requestNames(0).stream().filter(n -> n.startsWith("readArea")).toList());
    }

    @Test
    @DisplayName("the built-in LAZY path (ungrouped discover_tools) is held to the ceiling too")
    void builtinLazyPath() throws Exception {
        var task = new LlmConfiguration.Task();
        task.setId("llmTask-B");
        task.setEnableBuiltInTools(true);
        task.setBuiltInToolsWhitelist(List.of("calculator", "datetime", "weather", "websearch"));
        task.setEnableHttpCallTools(false);
        task.setEnableMcpCallTools(false);
        task.setMaxToolContextTokens(-1);
        task.setToolLoadingStrategy(LlmConfiguration.ToolLoadingStrategy.LAZY);
        task.setMaxToolsInContext(2);
        List<String> builtins = orchestrator.buildToolSetup(task, memory).builtInSpecs().stream().map(ToolSpecification::name)
                .filter(n -> !DiscoverToolsTool.NAME.equals(n)).toList();
        assertTrue(builtins.size() >= 3, builtins.toString());

        var model = new ScriptedModel();
        for (int i = 0; i < 3; i++) {
            model.then(call("d" + i, DiscoverToolsTool.NAME, "{\"keywords\":\"" + builtins.get(i) + "\"}"));
        }
        model.thenAnswer("ok");
        run(model, task);

        var last = model.requestNames(3);
        long active = last.stream().filter(builtins::contains).count();
        assertTrue(active <= 2, last.toString());
        assertTrue(last.contains(builtins.get(2)), "the latest discovery is loaded: " + last);
        assertFalse(last.contains(builtins.get(0)), "the oldest is unloaded: " + last);
    }

    @Test
    @DisplayName("an unloaded tool is refused until the model reloads it, and the identical reload discovery is not refused")
    void reloadAfterEviction() throws Exception {
        var model = new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1))
                .then(call("c3", toolName(0, 3), "{\"resourceId\":\"7\"}")).then(discoverGroup("c4", 0))
                .then(call("c5", toolName(0, 3), "{\"resourceId\":\"7\"}")).thenAnswer("ok");

        run(model, task());

        var results = model.toolResults();
        assertEquals(5, results.size(), results.toString());
        assertTrue(results.get(2).contains("NOT_EXECUTED"), "the unloaded tool is refused: " + results.get(2));
        assertFalse(results.get(3).contains("NOT_EXECUTED"), "the reload is not refused as a repeat: " + results.get(3));
        assertTrue(results.get(3).contains(toolName(0, 3)), results.get(3));
        assertEquals(List.of(toolName(0, 3)), executed, "the reloaded tool runs, once");
    }

    @Test
    @DisplayName("with toolRepeatGuard.maxIdenticalCalls set, an unloaded group can still be reloaded by the identical discovery")
    void reloadWithIdenticalCallLimit() throws Exception {
        var task = task();
        var repeatGuard = new ToolRepeatGuardConfig();
        repeatGuard.setMaxIdenticalCalls(1);
        task.setToolRepeatGuard(repeatGuard);
        var model = new ScriptedModel().then(discoverGroup("c1", 0)).then(discoverGroup("c2", 1)).then(discoverGroup("c3", 0))
                .then(call("c4", toolName(0, 3), "{\"resourceId\":\"7\"}")).thenAnswer("ok");

        run(model, task);

        var results = model.toolResults();
        assertFalse(results.get(2).contains("NOT_EXECUTED"), "the identical reload discovery is not refused: " + results.get(2));
        assertEquals(List.of(toolName(0, 3)), executed);
    }

    private PendingToolCallBatch resumeBatch(ToolExecutionRequest approved, List<String> activatedToolNames) {
        var gated = new PendingToolCallBatch.PendingToolCall();
        gated.setCallId(approved.id());
        gated.setToolName(approved.name());
        gated.setSource("http");
        gated.setArgumentsRaw(approved.arguments());
        gated.setArgsTruncated(false);
        var batch = new PendingToolCallBatch();
        batch.setPauseEpoch("epoch-1");
        batch.setLlmTaskId("llmTask-A");
        batch.setLlmTaskIndex(0);
        batch.setIterationIndex(0);
        batch.setActivatedToolNames(activatedToolNames);
        batch.setPauseCountThisTurn(1);
        batch.setAutoApproveCount(0);
        batch.setCalls(List.of(gated));
        batch.setTraceSoFar(new ArrayList<>());
        List<ChatMessage> transcript = new ArrayList<>();
        transcript.add(UserMessage.from("check it"));
        transcript.add(AiMessage.from(List.of(approved)));
        var serialized = new ChatTranscriptCodec().serialize(transcript, PendingToolCallBatch.TRANSCRIPT_MAX_BYTES_DEFAULT);
        batch.setChatTranscriptJson(serialized.json());
        batch.setTranscriptOmitted(serialized.omitted());
        return batch;
    }

    private ScriptedModel resume(LlmConfiguration.Task task, PendingToolCallBatch batch) throws Exception {
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        decision.setDecidedBy("reviewer-1");
        var model = new ScriptedModel().thenAnswer("done");
        orchestrator.resumeToolLoop(model, task, memory, batch, decision, true);
        return model;
    }

    @Test
    @DisplayName("a resumed pause that recorded more than the ceiling starts within it, most recent kept")
    void resumeOverCeilingIsTrimmed() throws Exception {
        var task = task();
        task.setMaxToolsInContext(3);
        // Recorded before the ceiling existed: six loaded tools, oldest first.
        var batch = resumeBatch(call("c9", toolName(1, 1), "{\"resourceId\":\"7\"}"),
                List.of(DiscoverToolsTool.NAME, toolName(0, 0), toolName(0, 1), toolName(0, 2), toolName(1, 0), toolName(1, 1), toolName(1, 2)));

        var model = resume(task, batch);

        assertEquals(List.of(toolName(1, 0), toolName(1, 1), toolName(1, 2)),
                model.requestNames(0).stream().filter(n -> n.startsWith("readArea")).toList());
    }

    @Test
    @DisplayName("a resume keeps the recorded recency, not the catalog order, and persists what it trimmed to")
    void resumeKeepsRecordedOrder() throws Exception {
        var task = task();
        task.setMaxToolsInContext(3);
        // Recorded in the reverse of catalog order: group 1 was loaded first.
        var batch = resumeBatch(call("c9", toolName(0, 0), "{\"resourceId\":\"7\"}"),
                List.of(DiscoverToolsTool.NAME, toolName(1, 2), toolName(1, 1), toolName(1, 0), toolName(0, 2), toolName(0, 1), toolName(0, 0)));

        var model = resume(task, batch);

        var expected = List.of(toolName(0, 2), toolName(0, 1), toolName(0, 0));
        assertEquals(expected, model.requestNames(0).stream().filter(n -> n.startsWith("readArea")).toList());
        @SuppressWarnings("unchecked")
        List<String> remembered = (List<String>) memory.getCurrentStep().getLatestData(LazyToolCatalog.activatedKey(task)).getResult();
        assertEquals(expected, remembered, "the trimmed surface is what is persisted");
    }
}
