/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.ApiCallsConfiguration;
import ai.labs.eddi.configs.apicalls.model.ForEachInstruction;
import ai.labs.eddi.configs.apicalls.model.HttpPostResponse;
import ai.labs.eddi.configs.apicalls.model.OutputBuildingInstruction;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.properties.model.Property;
import ai.labs.eddi.configs.properties.model.Property.Scope;
import ai.labs.eddi.configs.properties.model.PropertyInstruction;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.httpclient.IHttpClient;
import ai.labs.eddi.engine.httpclient.IRequest;
import ai.labs.eddi.engine.httpclient.IResponse;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.DataFactory;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.MemoryItemConverter;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import ai.labs.eddi.modules.properties.impl.SecretPropertyVault;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which tool calls the result cache may answer, and how its entries are
 * partitioned, through the real {@link ToolExecutionService} and
 * {@link ToolCacheService}.
 * <p>
 * The NEW finding: HTTP, MCP and A2A tools were cached by default, so a second
 * identical POST within the TTL was answered from the cache and never sent.
 * M-T3: the key had no agent and no source, so same-named tools of two agents
 * serving one user answered each other.
 */
@DisplayName("ToolLoopRunner — tool result cache policy")
class ToolLoopRunnerCachePolicyTest {

    private ToolLoopRunner runner;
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

        ToolCostTracker costTracker = new ToolCostTracker();
        setField(costTracker, "meterRegistry", new SimpleMeterRegistry());
        costTracker.init();

        ToolExecutionService service = new ToolExecutionService();
        setField(service, "cacheService", cache);
        setField(service, "rateLimiter", rateLimiter);
        setField(service, "costTracker", costTracker);
        setField(service, "meterRegistry", new SimpleMeterRegistry());
        service.init();

        var truncator = mock(ToolResponseTruncator.class);
        lenient().when(truncator.truncateIfNeeded(any(), anyString(), anyString(), any(), any(), any(), any(), any()))
                .thenAnswer(i -> i.getArgument(2));

        runner = new ToolLoopRunner(service, truncator, null, null, null, null, null, new ToolResultGuardrail(new SimpleMeterRegistry()));
        task = new LlmConfiguration.Task();
        task.setId("cache-policy");
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static IConversationMemory memory(String agentId) {
        IConversationMemory memory = mock(IConversationMemory.class);
        when(memory.getUserId()).thenReturn("user-1");
        when(memory.getAgentId()).thenReturn(agentId);
        return memory;
    }

    /**
     * Runs the tool twice with identical arguments; returns how often it really
     * executed.
     */
    private int executions(String toolName, String source, IConversationMemory first, IConversationMemory second) {
        AtomicInteger calls = new AtomicInteger();
        Map<String, ToolExecutor> executors = new HashMap<>();
        executors.put(toolName, (req, memoryId) -> "result " + calls.incrementAndGet());
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("c1").name(toolName).arguments("{\"item\":\"pizza\"}").build();
        for (IConversationMemory memory : List.of(first, second)) {
            runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), executors, Map.of(), Map.of(), Map.of(toolName, source), 100,
                    null, "conv-1", false, true, false, task, false, List.of(), new ArrayList<>());
        }
        return calls.get();
    }

    @Test
    @DisplayName("an HTTP tool is executed every time — a cache hit would skip a POST")
    void httpToolIsNotCachedByDefault() {
        assertEquals(2, executions("placeOrder", "http", memory("agent-a"), memory("agent-a")));
    }

    @Test
    @DisplayName("MCP and A2A tools are not cached by default either")
    void mcpAndA2aAreNotCachedByDefault() {
        assertEquals(2, executions("write_file", "mcp", memory("agent-a"), memory("agent-a")));
        assertEquals(2, executions("ask_peer", "a2a", memory("agent-a"), memory("agent-a")));
    }

    @Test
    @DisplayName("naming an HTTP tool in toolCacheScopes opts it into caching")
    void explicitOptInCachesHttpTool() {
        task.setToolCacheScopes(Map.of("lookupCustomer", "user"));
        assertEquals(1, executions("lookupCustomer", "http", memory("agent-a"), memory("agent-a")));
    }

    /**
     * A credential-backed tool whose agent grant can be revoked: refuses the call
     * itself, as the MCP and A2A executors do, once it is.
     */
    private static final class RevocableTool implements GrantCheckedToolExecutor {
        final AtomicBoolean granted = new AtomicBoolean(true);
        final AtomicInteger ran = new AtomicInteger();
        final AtomicReference<String> binding = new AtomicReference<>("${vault:key-a}");
        Runnable onGrantCheck = () -> {
        };
        /**
         * Rebinds the tool right after the grant check answered, before the call runs.
         */
        String reboundAfterCheck;
        final AtomicReference<String> checkedBindingSeen = new AtomicReference<>();
        /** As an MCP executor over a CALLER_SUPPLIED connection says no. */
        boolean cacheable = true;

        @Override
        public boolean cacheable(String checkedBinding) {
            return cacheable;
        }

        @Override
        public String requireGrant() {
            onGrantCheck.run();
            if (!granted.get()) {
                throw new IllegalStateException("revoked");
            }
            String checked = binding.get();
            if (reboundAfterCheck != null) {
                binding.set(reboundAfterCheck);
            }
            return checked;
        }

        /**
         * As the A2A executor: resolves the binding checked, or refuses when it is not
         * in force any more.
         */
        @Override
        public String executeChecked(ToolExecutionRequest request, Object memoryId, String checkedBinding) {
            checkedBindingSeen.set(checkedBinding);
            if (!checkedBinding.equals(binding.get())) {
                throw new ToolFailureException("Error: the credential was rebound after it was checked.");
            }
            return execute(request, memoryId);
        }

        @Override
        public String execute(ToolExecutionRequest request, Object memoryId) {
            if (!granted.get()) {
                throw new ToolFailureException("Error: the credential cannot be used for this agent.");
            }
            return "result " + ran.incrementAndGet() + " with " + binding.get();
        }
    }

    private String call(String toolName, String source, ToolExecutor executor) {
        ToolExecutionRequest request = ToolExecutionRequest.builder().id("c1").name(toolName).arguments("{\"q\":\"x\"}").build();
        return runner.executeSingleToolCallResult(request, memory("agent-a"), new ArrayList<>(), Map.of(toolName, executor), Map.of(), Map.of(),
                Map.of(toolName, source), 100, null, "conv-1", false, true, false, task, false, List.of(), new ArrayList<>());
    }

    @Test
    @DisplayName("an opted-in credential-backed tool: a cached success is not served once the agent's grant is revoked")
    void cachedSuccessIsNotServedAfterTheGrantIsRevoked() {
        for (String source : List.of("mcp", "a2a")) {
            task.setToolCacheScopes(Map.of("lookup_" + source, "user"));
            var tool = new RevocableTool();

            // A remote tool's answer reaches the model wrapped as data; the text inside
            // is what the tool returned.
            assertTrue(call("lookup_" + source, source, tool).contains("result 1"));
            assertTrue(call("lookup_" + source, source, tool).contains("result 1"), "while granted, the opt-in caches as before");
            assertEquals(1, tool.ran.get());

            tool.granted.set(false);
            String afterRevocation = call("lookup_" + source, source, tool);

            assertFalse(afterRevocation.contains("result 1 with"), source + ": the cached success outlived the grant: " + afterRevocation);
            assertTrue(afterRevocation.contains("cannot be used for this agent"), afterRevocation);
            assertEquals(1, tool.ran.get(), "the refused call did not run");

            tool.granted.set(true);
            assertTrue(call("lookup_" + source, source, tool).contains("result 1"), "a refusal is never cached; the success still is");
            assertEquals(1, tool.ran.get());
        }
    }

    @Test
    @DisplayName("an opted-in credential-backed tool rebound to another credential is not answered with the old credential's result (#1179)")
    void cachedResultIsNotServedAfterARebind() {
        for (String source : List.of("mcp", "a2a")) {
            task.setToolCacheScopes(Map.of("lookup_" + source, "user"));
            var tool = new RevocableTool();

            assertTrue(call("lookup_" + source, source, tool).contains("with ${vault:key-a}"));
            assertTrue(call("lookup_" + source, source, tool).contains("result 1 with ${vault:key-a}"), "same credential: cached");

            // Rebound: the agent is granted the new credential too, the user and the
            // arguments are the same.
            tool.binding.set("${vault:key-b}");
            String afterRebind = call("lookup_" + source, source, tool);

            assertTrue(afterRebind.contains("result 2 with ${vault:key-b}"), source + ": served the old credential's result: " + afterRebind);
            assertEquals(2, tool.ran.get());
        }
    }

    @Test
    @DisplayName("a tool whose credential the caller supplies per request is neither answered from nor stored in the cache")
    void callerSuppliedCredentialBypassesTheCache() {
        task.setToolCacheScopes(Map.of("lookup_mcp", "user"));
        var tool = new RevocableTool();
        tool.cacheable = false;

        assertTrue(call("lookup_mcp", "mcp", tool).contains("result 1"));
        assertTrue(call("lookup_mcp", "mcp", tool).contains("result 2"), "the second call must run live, not replay the first");
        assertEquals(2, tool.ran.get());
        assertEquals("${vault:key-a}", tool.checkedBindingSeen.get(), "the live call is still bound to the binding the grant was checked for");
    }

    @Test
    @DisplayName("the call runs under the binding its cache partition was computed for, or is refused and not cached (#1179)")
    void callRunsUnderTheCheckedBinding() {
        task.setToolCacheScopes(Map.of("lookup_a2a", "user"));
        var tool = new RevocableTool();

        assertTrue(call("lookup_a2a", "a2a", tool).contains("result 1 with ${vault:key-a}"));
        assertEquals("${vault:key-a}", tool.checkedBindingSeen.get(), "the executor is handed the binding the grant was checked for");

        // The tool is rebound between the grant check and the call: the call must not
        // run under
        // the new binding while its result would be stored under the old binding's
        // partition.
        var rebinding = new RevocableTool();
        rebinding.binding.set("${vault:key-c}");
        rebinding.reboundAfterCheck = "${vault:key-d}";
        String refused = call("lookup_a2a", "a2a", rebinding);
        assertTrue(refused.contains("rebound after it was checked"), refused);
        assertEquals(0, rebinding.ran.get(), "nothing ran under the rebound credential");

        // The refusal was not cached; settled on the new binding, the call runs under
        // it.
        assertTrue(call("lookup_a2a", "a2a", rebinding).contains("result 1 with ${vault:key-d}"));
        assertEquals("${vault:key-d}", rebinding.checkedBindingSeen.get());
    }

    @Test
    @DisplayName("a deadline that passed during the grant lookup: the tool is neither answered from the cache nor run (#1179)")
    void deadlinePassedDuringTheGrantLookupRunsNothing() {
        task.setToolCacheScopes(Map.of("lookup_mcp", "user"));
        var tool = new RevocableTool();
        assertTrue(call("lookup_mcp", "mcp", tool).contains("result 1"));

        var now = new AtomicLong(1_000_000L);
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now.get());
            }
        };
        IConversationMemory memory = memory("agent-a");
        when(memory.getTurnDeadline()).thenReturn(TurnDeadline.of(clock, now.get(), 5_000L, null));
        // The grant lookup outlives what was left of the turn.
        tool.onGrantCheck = () -> now.addAndGet(10_000L);

        ToolExecutionRequest request = ToolExecutionRequest.builder().id("c2").name("lookup_mcp").arguments("{\"q\":\"x\"}").build();
        String result = runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), Map.of("lookup_mcp", tool), Map.of(), Map.of(),
                Map.of("lookup_mcp", "mcp"), 100, null, "conv-1", false, true, false, task, false, List.of(), new ArrayList<>());

        assertTrue(result.contains("turn deadline has passed"), result);
        assertFalse(result.contains("result 1 with"), "answered from the cache after the turn expired: " + result);
        assertEquals(1, tool.ran.get(), "run after the turn expired");
    }

    @Test
    @DisplayName("a turn that is already over does not wait for the grant lookup of a cache-enabled tool")
    void expiredTurnSkipsTheGrantLookup() {
        task.setToolCacheScopes(Map.of("lookup_mcp", "user"));
        var tool = new RevocableTool();
        var now = new AtomicLong(1_000_000L);
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(now.get());
            }
        };
        IConversationMemory memory = memory("agent-a");
        when(memory.getTurnDeadline()).thenReturn(TurnDeadline.of(clock, now.get(), 5_000L, null));
        now.addAndGet(10_000L);
        AtomicInteger lookups = new AtomicInteger();
        tool.onGrantCheck = lookups::incrementAndGet;

        ToolExecutionRequest request = ToolExecutionRequest.builder().id("c3").name("lookup_mcp").arguments("{\"q\":\"x\"}").build();
        String result = runner.executeSingleToolCallResult(request, memory, new ArrayList<>(), Map.of("lookup_mcp", tool), Map.of(), Map.of(),
                Map.of("lookup_mcp", "mcp"), 100, null, "conv-1", false, true, false, task, false, List.of(), new ArrayList<>());

        assertTrue(result.contains("turn deadline has passed"), result);
        assertEquals(0, lookups.get(), "the grant was looked up for a turn that was already over");
        assertEquals(0, tool.ran.get());
    }

    /** A turn of {@code user-1} that answers into {@code discussionId}. */
    private static IConversationMemory inDiscussion(String discussionId, Boolean sharedAtStart) {
        var step = mock(IWritableConversationStep.class);
        IData<Object> discussion = new Data<>("context:groupConversationId", new Context(Context.ContextType.string, discussionId));
        when(step.getData("context:groupConversationId")).thenReturn(discussion);
        if (sharedAtStart != null) {
            IData<Object> mark = new Data<>(DiscussionAudience.KEY_SHARED, sharedAtStart);
            when(step.getData(DiscussionAudience.KEY_SHARED)).thenReturn(mark);
        }
        IConversationMemory memory = memory("agent-a");
        when(memory.getCurrentStep()).thenReturn(step);
        return memory;
    }

    private void roster(boolean shared) {
        var roster = mock(TeamLibraryEnvironment.class);
        when(roster.audience(any(), any())).thenReturn(Optional.of(
                new GroupFacts("user-1", null, shared ? List.of("user-1", "user-2") : List.of("user-1"), false, false)));
        runner.teamLibraryEnvironment = roster;
    }

    @Test
    @DisplayName("a discussion other people read is not answered from the starter's own entries, nor from its own before they joined")
    void sharedDiscussionHasItsOwnEntries() {
        roster(true);
        for (String scope : List.of("user", "conversation")) {
            task.setToolCacheScopes(Map.of("lookup", scope));
            assertEquals(2, executions("lookup", "http", memory("agent-a"), inDiscussion("gc-" + scope, true)), scope);
        }
        // The same conversation, before and after somebody joined.
        task.setToolCacheScopes(Map.of("orders", "conversation"));
        roster(false);
        var before = inDiscussion("gc-1", false);
        assertEquals(1, executions("orders", "http", before, before));
        roster(true);
        var after = inDiscussion("gc-1", false);
        assertEquals(1, executions("orders", "http", after, after), "run once more, then answered from the discussion's own entry");
    }

    @Test
    @DisplayName("what a shared discussion cached does not answer the starter's private chat")
    void privateChatIsNotAnsweredFromTheDiscussion() {
        roster(true);
        assertEquals(2, executions("calculate", "builtin", inDiscussion("gc-1", true), memory("agent-a")));
    }

    @Test
    @DisplayName("without other readers, and on the global scope, a discussion shares entries as before")
    void otherEntriesAreSharedAsBefore() {
        roster(false);
        assertEquals(1, executions("calculate", "builtin", memory("agent-a"), inDiscussion("gc-1", false)));
        roster(true);
        task.setToolCacheScopes(Map.of("rates", "global"));
        assertEquals(1, executions("rates", "http", memory("agent-a"), inDiscussion("gc-1", true)));
    }

    /**
     * The httpcall tool {@code lookup} with one declared parameter
     * {@code accountId}, sent by the real executor to a server that answers with
     * the address it was asked for.
     */
    private String callOverHttp(IConversationMemory memory, String path, String arguments) throws Exception {
        return callOverHttp(memory, path, arguments, null);
    }

    private String callOverHttp(IConversationMemory memory, String path, String arguments, HttpPostResponse postResponse) throws Exception {
        return callOverHttp(memory, path, arguments, 200, apiCall -> apiCall.setPostResponse(postResponse));
    }

    /**
     * @param brokenStatus
     *            what the server answers an address that ends in {@code broken}
     */
    private String callOverHttp(IConversationMemory memory, String path, String arguments, int brokenStatus, Consumer<ApiCall> configure)
            throws Exception {
        WorkflowTraversal.clearCache();
        var json = new JsonSerialization(new ObjectMapper());
        var httpClient = mock(IHttpClient.class);
        when(httpClient.newRequest(any(URI.class), any())).thenAnswer(invocation -> {
            var response = mock(IResponse.class);
            String address = invocation.<URI>getArgument(0).getPath();
            when(response.getHttpCode()).thenReturn(address.endsWith("broken") ? brokenStatus : 200);
            when(response.getHttpHeader()).thenReturn(Map.of("Content-Type", "text/plain"));
            when(response.getContentAsString()).thenReturn("answer of " + address);
            var request = mock(IRequest.class, RETURNS_SELF);
            when(request.toMap()).thenReturn(new HashMap<>());
            when(request.send()).thenReturn(response);
            return request;
        });
        var callerIdentity = mock(CallerIdentityResolver.class);
        when(callerIdentity.resolveValue(anyString(), any())).thenAnswer(i -> i.getArgument(0));
        when(callerIdentity.redactCallerToken(anyString(), anyString())).thenAnswer(i -> i.getArgument(0));
        var secrets = mock(SecretResolver.class);
        when(secrets.resolveValue(anyString(), any())).thenAnswer(i -> i.getArgument(0));
        var variables = mock(GlobalVariableResolver.class);
        when(variables.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        var templates = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build());
        var executor = new ApiCallExecutor(httpClient, json, mock(IRuntime.class),
                new PrePostUtils(json, templates, new DataFactory(), mock(SecretPropertyVault.class)), variables, secrets, callerIdentity,
                new CallerIdentityContext(null, null), new RequestRedactor(callerIdentity), null, false, 30_000L, 2_000_000);

        var request = new Request();
        request.setMethod("get");
        request.setPath(path);
        var apiCall = new ApiCall();
        apiCall.setName("lookup");
        apiCall.setParameters(Map.of("accountId", "The account"));
        apiCall.setSaveResponse(true);
        apiCall.setResponseObjectName("answer");
        apiCall.setRequest(request);
        configure.accept(apiCall);
        var apiCalls = new ApiCallsConfiguration();
        apiCalls.setTargetServerUrl("https://api.example");
        apiCalls.setHttpCalls(List.of(apiCall));
        var resources = mock(IResourceClientLibrary.class);
        when(resources.getResource(any(), eq(ApiCallsConfiguration.class))).thenReturn(apiCalls);
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-1?version=1")));
        var agents = mock(IAgentStore.class);
        when(agents.read("agent-a", 1)).thenReturn(agent);
        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.httpcalls"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.httpcalls/apicallstore/apicalls/api-1?version=1"));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        var workflows = mock(IWorkflowStore.class);
        when(workflows.read("wf-1", 1)).thenReturn(workflow);

        ToolExecutor tool = new HttpCallToolsProvider(agents, workflows, resources, executor, json, new MemoryItemConverter()).discover(memory)
                .executors().get("lookup");
        ToolExecutionRequest toolRequest = ToolExecutionRequest.builder().id("c1").name("lookup").arguments(arguments).build();
        return runner.executeSingleToolCallResult(toolRequest, memory, new ArrayList<>(), Map.of("lookup", tool), Map.of(), Map.of(),
                Map.of("lookup", "http"), 100, null, memory.getConversationId(), false, true, false, task, false, List.of(), new ArrayList<>());
    }

    private static ConversationMemory conversationOf(String userId) {
        return new ConversationMemory("conv-" + userId, "agent-a", 1, userId);
    }

    @Test
    @DisplayName("a declared parameter the model leaves out: each user gets the account their client sent, also on the global scope")
    void anArgumentLeftToTheContextIsNotAnsweredFromTheCache() throws Exception {
        task.setToolCacheScopes(Map.of("lookup", "global"));
        for (String userId : List.of("alice", "bob")) {
            var memory = conversationOf(userId);
            memory.getCurrentStep()
                    .storeData(new Data<>("context:accountId", new Context(Context.ContextType.string, "of-" + userId)));

            String answer = callOverHttp(memory, "/accounts/{accountId}", "{}");

            assertTrue(answer.contains("answer of /accounts/of-" + userId), answer);
        }
    }

    @Test
    @DisplayName("a path that reads a property follows the property, whatever the scope")
    void aChangedPropertyIsNotAnsweredFromTheCache() throws Exception {
        for (String scope : List.of("user", "conversation", "global")) {
            task.setToolCacheScopes(Map.of("lookup", scope));
            var memory = conversationOf("alice");
            for (String orderNo : List.of("1", "2")) {
                memory.getConversationProperties().put("orderNo", new Property("orderNo", orderNo, Scope.conversation));

                String answer = callOverHttp(memory, "/orders/{properties.orderNo}", "{}");

                assertTrue(answer.contains("answer of /orders/" + orderNo), scope + ": " + answer);
            }
        }
    }

    @Test
    @DisplayName("a call repeated per element is cached once every element succeeded, not while one failed")
    void aRepeatedCallWithFailedItemsIsNotCached() throws Exception {
        task.setToolCacheScopes(Map.of("lookup", "global"));
        Consumer<ApiCall> perOrder = apiCall -> {
            apiCall.setParameters(Map.of("orders", "The orders", "order", "One of them"));
            var forEach = new ForEachInstruction();
            forEach.setPathToTargetArray("orders");
            forEach.setIterationObjectName("order");
            apiCall.setForEach(forEach);
        };
        String arguments = "{\"orders\":[\"7\",\"broken\"]}";

        String partial = callOverHttp(conversationOf("alice"), "/orders/{order}", arguments, 500, perOrder);
        assertTrue(partial.contains("207"), partial);
        assertTrue(partial.contains("answer of /orders/7"), "the model still gets what succeeded: " + partial);

        String complete = callOverHttp(conversationOf("alice"), "/orders/{order}", arguments, 200, perOrder);
        assertFalse(complete.contains("207"), complete);
        assertTrue(complete.contains("answer of /orders/broken"), complete);

        assertEquals(complete, callOverHttp(conversationOf("bob"), "/orders/{order}", arguments, 500, perOrder), "answered from the cache");
    }

    private static HttpPostResponse answering(String outputTemplate) {
        var output = new OutputBuildingInstruction();
        output.setOutputType("text");
        output.setOutputValue(outputTemplate);
        var instruction = new PropertyInstruction();
        instruction.setName("seen");
        instruction.setValueString("{properties.city}");
        instruction.setScope(Scope.conversation);
        var postResponse = new HttpPostResponse();
        postResponse.setOutputBuildInstructions(List.of(output));
        postResponse.setPropertyInstructions(List.of(instruction));
        return postResponse;
    }

    @Test
    @DisplayName("what the response templates make of the conversation is not in the cached result, and their failure is not cached")
    void responseTemplatesDoNotReachTheCache() throws Exception {
        task.setToolCacheScopes(Map.of("lookup", "global"));
        var alice = conversationOf("alice");
        alice.getConversationProperties().put("city", new Property("city", "Graz", Scope.conversation));

        String failed = callOverHttp(alice, "/accounts/{accountId}", "{\"accountId\":\"7\"}", answering("{#if properties.city}"));
        assertTrue(failed.contains("error"), failed);

        String answer = callOverHttp(alice, "/accounts/{accountId}", "{\"accountId\":\"7\"}", answering("From {properties.city}"));
        assertTrue(answer.contains("answer of /accounts/7"), answer);
        assertFalse(answer.contains("Graz"), answer);
        assertEquals("Graz", alice.getConversationProperties().get("seen").getValueString(), "the templates did run");

        assertEquals(answer, callOverHttp(conversationOf("bob"), "/elsewhere", "{\"accountId\":\"7\"}"), "answered from the cache");
    }

    @Test
    @DisplayName("built-in tools keep caching by default")
    void builtinStillCached() {
        assertEquals(1, executions("calculate", "builtin", memory("agent-a"), memory("agent-a")));
    }

    @Test
    @DisplayName("M-T3: two agents serving one user do not share an opted-in tool's entry")
    void agentsDoNotShareEntries() {
        task.setToolCacheScopes(Map.of("lookup", "user"));
        assertEquals(2, executions("lookup", "http", memory("agent-a"), memory("agent-b")),
                "agent B's `lookup` is a different HTTP call than agent A's, whatever the name says");
    }

    @Test
    @DisplayName("namespacedScopeTag: source always, agent unless a global built-in")
    void namespacedScopeTag() {
        assertNull(ToolCacheService.namespacedScopeTag(null, "a", "http"));
        String userTag = ToolCacheService.resolveScopeTag("calc", "calculator", null, null, "u", "c");
        assertNotEquals(ToolCacheService.namespacedScopeTag(userTag, "agent-a", "builtin"),
                ToolCacheService.namespacedScopeTag(userTag, "agent-b", "builtin"));
        assertNotEquals(ToolCacheService.namespacedScopeTag(userTag, "agent-a", "builtin"),
                ToolCacheService.namespacedScopeTag(userTag, "agent-a", "mcp"));
        String globalTag = ToolCacheService.resolveScopeTag("calc", "calculator", null, "global", "u", "c");
        assertEquals(ToolCacheService.namespacedScopeTag(globalTag, "agent-a", "builtin"),
                ToolCacheService.namespacedScopeTag(globalTag, "agent-b", "builtin"),
                "a global built-in is the same tool for every agent — sharing it is what global means");
        assertNotEquals(ToolCacheService.namespacedScopeTag(globalTag, "agent-a", "http"),
                ToolCacheService.namespacedScopeTag(globalTag, "agent-b", "http"));
    }

    @Test
    @DisplayName("mayCache: built-ins and unknown sources yes, side-effecting sources only when named")
    void mayCache() {
        assertTrue(ToolCacheService.mayCache("builtin", "calc", "calculator", null));
        assertTrue(ToolCacheService.mayCache(null, "calc", "calc", null));
        assertFalse(ToolCacheService.mayCache("http", "post", "post", null));
        assertFalse(ToolCacheService.mayCache("mcp", "post", "post", Map.of("other", "user")));
        assertTrue(ToolCacheService.mayCache("a2a", "ask", "ask", Map.of("ask", "conversation")));
    }
}
