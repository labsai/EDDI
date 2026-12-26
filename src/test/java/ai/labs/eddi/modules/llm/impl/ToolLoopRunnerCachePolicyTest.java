/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryTurn.GroupFacts;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.modules.llm.guardrails.ToolResultGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.tools.ToolCacheService;
import ai.labs.eddi.modules.llm.tools.ToolCostTracker;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.modules.llm.tools.ToolRateLimiter;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.service.tool.ToolExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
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
