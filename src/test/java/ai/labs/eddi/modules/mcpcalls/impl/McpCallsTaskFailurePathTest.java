/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.mcpcalls.impl;

import ai.labs.eddi.configs.apicalls.model.PostResponse;
import ai.labs.eddi.configs.apicalls.model.PreRequest;
import ai.labs.eddi.configs.mcpcalls.model.McpCall;
import ai.labs.eddi.configs.mcpcalls.model.McpCallsConfiguration;
import ai.labs.eddi.configs.shared.RetryConfiguration;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.lifecycle.exceptions.LifecycleException;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IMemoryItemConverter;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.service.tool.ToolExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.MockitoAnnotations.openMocks;

/**
 * Routing rule-triggered MCP calls through {@code ToolExecutionService} must
 * not cost them their failure signal.
 * <p>
 * {@code ToolExecutionService.executeToolWrapped} catches every exception and
 * <em>returns</em> {@code "Error: …"}. These tests stub it the way the real
 * service behaves (rather than as a rethrowing pass-through, which is what the
 * other {@code McpCallsTask} tests do) and assert that a failing MCP tool still
 * retries, still writes the {@code <name>Error} memory entry, still runs
 * {@code postResponse} with HTTP 500, still honours {@code continueOnError} —
 * and is never stored as a successful response.
 * <p>
 * The {@code configure()} tests cover the other half: a config already stored
 * in MongoDB that violates the newer transport/URL rules must still load,
 * because a throw there kills every other step of the agent too.
 */
@DisplayName("McpCallsTask — failure signal through the metering wrapper")
class McpCallsTaskFailurePathTest {

    private static final String RESPONSE_OBJECT = "transferResponse";
    private static final String ERROR_OBJECT = "transferResponseError";

    @Mock
    private IResourceClientLibrary resourceClientLibrary;
    @Mock
    private IMemoryItemConverter memoryItemConverter;
    @Mock
    private IJsonSerialization jsonSerialization;
    @Mock
    private McpToolProviderManager mcpToolProviderManager;
    @Mock
    private PrePostUtils prePostUtils;
    @Mock
    private ToolExecutionService toolExecutionService;
    @Mock
    private IConversationMemory memory;
    @Mock
    private IWritableConversationStep currentStep;
    @Mock
    private ToolExecutor executor;

    private McpCallsTask task;
    private AutoCloseable mocks;

    @BeforeEach
    void setUp() {
        mocks = openMocks(this);
        task = new McpCallsTask(resourceClientLibrary, memoryItemConverter, jsonSerialization,
                mcpToolProviderManager, prePostUtils, toolExecutionService);
        task.defaultRateLimit = 100;

        IData<List<String>> actions = new Data<>("actions", List.of("do_transfer"));
        lenient().when(memory.getCurrentStep()).thenReturn(currentStep);
        lenient().when(currentStep.<List<String>>getLatestData("actions")).thenReturn(actions);
        lenient().when(memory.getConversationId()).thenReturn("conv-1");
        lenient().when(memoryItemConverter.convert(memory)).thenReturn(new HashMap<>());

        var specs = List.of(ToolSpecification.builder().name("wire_transfer").build());
        var toolsResult = new McpToolProviderManager.McpToolsResult(specs, Map.of("wire_transfer", executor));
        lenient().when(mcpToolProviderManager.discoverTools(anyList(), any())).thenReturn(toolsResult);
    }

    @AfterEach
    void tearDown() throws Exception {
        mocks.close();
    }

    // ─── helpers ─────────────────────────────────────────────────────────

    private McpCallsConfiguration configWithOneCall(Boolean continueOnError, int maxAttempts) {
        var retry = new RetryConfiguration();
        retry.setMaxAttempts(maxAttempts);
        retry.setBackoffDelayMs(1L);
        retry.setMaxBackoffDelayMs(1L);

        var call = new McpCall();
        call.setName("transfer");
        call.setToolName("wire_transfer");
        call.setActions(List.of("do_transfer"));
        call.setSaveResponse(true);
        call.setResponseObjectName(RESPONSE_OBJECT);
        call.setPostResponse(new PostResponse());
        call.setContinueOnError(continueOnError);
        call.setRetry(retry);

        var config = new McpCallsConfiguration();
        config.setMcpServerUrl("http://mcp.example.com/mcp");
        config.setMcpCalls(List.of(call));
        return config;
    }

    /**
     * Stub {@code executeToolWrapped} exactly as the real service behaves: run the
     * supplier, and on any exception swallow it and return the error sentinel.
     */
    @SuppressWarnings("unchecked")
    private void meteringSwallowsExceptions() {
        lenient().when(toolExecutionService.executeToolWrapped(anyString(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt()))
                .thenAnswer(invocation -> {
                    Supplier<String> supplier = invocation.getArgument(4);
                    try {
                        return supplier.get();
                    } catch (RuntimeException e) {
                        return "Error: tool 'x' failed with an internal error (reference test).";
                    }
                });
    }

    /** Stub a wrapper that returns without ever dispatching to the executor. */
    private void meteringShortCircuitsWith(String returned) {
        lenient().when(toolExecutionService.executeToolWrapped(anyString(), any(), any(), any(), any(),
                anyBoolean(), anyBoolean(), anyBoolean(), anyInt()))
                .thenReturn(returned);
    }

    private String capturedMemoryEntry(String objectName) {
        ArgumentCaptor<Object> value = ArgumentCaptor.forClass(Object.class);
        verify(prePostUtils).createMemoryEntry(eq(currentStep), value.capture(), eq(objectName), eq("mcpCalls"));
        return String.valueOf(value.getValue());
    }

    // ─── tool failures ───────────────────────────────────────────────────

    @Nested
    @DisplayName("a server whose tool discovery failed")
    class FailedDiscovery {

        private void discoveryFails() {
            var failure = new McpToolProviderManager.McpServerFailure("crm", "http://mcp.example.com/mcp",
                    McpToolProviderManager.McpFailureKind.INVALID_CONFIGURATION, "vault secret 'k' is not granted to the agent");
            when(mcpToolProviderManager.discoverTools(anyList(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of(failure)));
        }

        @Test
        @DisplayName("a triggered call fails as a call does: error entry, postResponse 500, the step fails")
        void triggeredCallFailsTheStep() throws Exception {
            discoveryFails();
            var config = configWithOneCall(false, 3);

            var thrown = assertThrows(LifecycleException.class, () -> task.execute(memory, config));

            assertTrue(thrown.getMessage().contains("INVALID_CONFIGURATION"), thrown.getMessage());
            assertFalse(thrown.getMessage().contains("not granted"), "the provider's diagnostics stay in the server log");
            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("Tool discovery failed"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), eq(200), eq(false));
            verify(executor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("the failure hook runs after the call's preRequest, so a property it sets reaches postResponse, as on a tool failure")
        void preRequestRunsBeforeTheFailureHook() throws Exception {
            discoveryFails();
            var config = configWithOneCall(true, 3);
            var preRequest = new PreRequest();
            config.getMcpCalls().getFirst().setPreRequest(preRequest);
            Map<String, Object> prepared = new HashMap<>(Map.of("label", "set by preRequest"));
            when(prePostUtils.executePreRequestPropertyInstructions(eq(memory), anyMap(), eq(preRequest))).thenReturn(prepared);

            task.execute(memory, config);

            var order = inOrder(prePostUtils);
            order.verify(prePostUtils).executePreRequestPropertyInstructions(eq(memory), anyMap(), eq(preRequest));
            order.verify(prePostUtils).runPostResponse(eq(memory), any(), same(prepared), eq(500), eq(true));
            verify(executor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("continueOnError=true → the turn goes on, the failure still recorded")
        void continueOnErrorKeepsTheTurn() throws Exception {
            discoveryFails();
            var config = configWithOneCall(true, 3);

            task.execute(memory, config);

            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("INVALID_CONFIGURATION"));
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
            verify(executor, never()).execute(any(), any());
        }

        @Test
        @DisplayName("a turn cancelled while discovery waited is interrupted: no error entry, no preRequest, no failure hook")
        void cancelledTurnStartsNoFailureHooks() throws Exception {
            discoveryFails();
            when(memory.isCancelled()).thenReturn(true);
            var config = configWithOneCall(true, 3);
            config.getMcpCalls().getFirst().setPreRequest(new PreRequest());

            assertThrows(LifecycleException.LifecycleInterruptedException.class, () -> task.execute(memory, config));

            verify(prePostUtils, never()).executePreRequestPropertyInstructions(any(), anyMap(), any());
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), anyString(), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("a turn past its deadline, or whose worker was interrupted by the watchdog, starts no failure hook either")
        void expiredTurnStartsNoFailureHooks() throws Exception {
            discoveryFails();
            when(memory.getTurnDeadline()).thenReturn(TurnDeadline.of(Clock.systemUTC(), System.currentTimeMillis() - 10_000L, 2_000L, 0L));
            var config = configWithOneCall(true, 3);
            config.getMcpCalls().getFirst().setPreRequest(new PreRequest());

            assertThrows(LifecycleException.LifecycleInterruptedException.class, () -> task.execute(memory, config));

            verify(prePostUtils, never()).executePreRequestPropertyInstructions(any(), anyMap(), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("a mail turn's refused call runs no discovery-failure hook: DENIED entry only, no preRequest, no postResponse")
        void emailGateRefusesBeforeTheFailureHook() throws Exception {
            discoveryFails();
            when(memory.getOrigin()).thenReturn(TurnOrigin.EMAIL);
            IData<Object> gate = new Data<>("context:" + EmailApprovalGate.CONTEXT_KEY,
                    EmailApprovalGate.contextValue("actions", List.of(), false, null, null));
            when(currentStep.getData("context:" + EmailApprovalGate.CONTEXT_KEY)).thenReturn(gate);
            var config = configWithOneCall(false, 3);
            config.getMcpCalls().getFirst().setPreRequest(new PreRequest());

            task.execute(memory, config);

            verify(prePostUtils).createMemoryEntry(eq(currentStep), contains("not read-only"), eq(ERROR_OBJECT),
                    eq("mcpCalls"));
            verify(prePostUtils, never()).executePreRequestPropertyInstructions(any(), anyMap(), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("a preRequest that fails partway leaves the failure hook an empty context, never the partially scrubbed map")
        @SuppressWarnings("unchecked")
        void failedPreRequestGivesTheHookASafeContext() throws Exception {
            discoveryFails();
            var config = configWithOneCall(true, 3);
            var preRequest = new PreRequest();
            config.getMcpCalls().getFirst().setPreRequest(preRequest);
            // A second triggered call, with no preRequest of its own.
            var second = new McpCall();
            second.setName("other");
            second.setToolName("wire_transfer");
            second.setActions(List.of("do_transfer"));
            second.setPostResponse(new PostResponse());
            second.setContinueOnError(true);
            config.setMcpCalls(List.of(config.getMcpCalls().getFirst(), second));
            Map<String, Object> shared = new HashMap<>(Map.of("context", Map.of("secretField", "plaintext-value")));
            Map<String, Object> fresh = new HashMap<>(Map.of("context", Map.of("secretField", "scrubbed")));
            when(memoryItemConverter.convert(memory)).thenReturn(shared, fresh);
            when(prePostUtils.executePreRequestPropertyInstructions(eq(memory), anyMap(), eq(preRequest)))
                    .thenThrow(new IllegalStateException("second vault write failed"));

            task.execute(memory, config);

            ArgumentCaptor<Map<String, Object>> hookData = ArgumentCaptor.forClass(Map.class);
            verify(prePostUtils, times(2)).runPostResponse(eq(memory), any(), hookData.capture(), eq(500), eq(true));
            assertTrue(hookData.getAllValues().get(0).isEmpty(), "the hook must not see the shared template map: " + hookData.getAllValues().get(0));
            assertSame(fresh, hookData.getAllValues().get(1), "the next call must not inherit the partially scrubbed map");
        }

        @Test
        @DisplayName("an unnamed server's error entry names its host only: no userinfo, path, token query or provider text")
        void unnamedServerErrorEntryCarriesNoCredential() throws Exception {
            String url = "https://alice:s3cret@mcp.example.com:8443/mcp/tenant-42?access_token=tok-123";
            var failure = new McpToolProviderManager.McpServerFailure(url, url, McpToolProviderManager.McpFailureKind.CONNECTION_FAILURE,
                    "Connection refused: " + url);
            when(mcpToolProviderManager.discoverTools(anyList(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of(failure)));
            var config = configWithOneCall(true, 3);
            config.setMcpServerUrl(url);

            task.execute(memory, config);

            String entry = capturedMemoryEntry(ERROR_OBJECT);
            assertTrue(entry.contains("'https://mcp.example.com:8443'"), entry);
            assertTrue(entry.contains("CONNECTION_FAILURE"), entry);
            for (String leaked : List.of("alice", "s3cret", "tenant-42", "tok-123", "access_token", "Connection refused")) {
                assertFalse(entry.contains(leaked), leaked + " in " + entry);
            }
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
        }

        @Test
        @DisplayName("a named server's error entry uses its configured name")
        void namedServerErrorEntryUsesTheName() throws Exception {
            String url = "https://alice:s3cret@mcp.example.com/mcp?access_token=tok-123";
            var failure = new McpToolProviderManager.McpServerFailure("crm", url, McpToolProviderManager.McpFailureKind.CONNECTION_FAILURE,
                    "Connection refused: " + url);
            when(mcpToolProviderManager.discoverTools(anyList(), any()))
                    .thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of(), List.of(failure)));
            var config = configWithOneCall(true, 3);
            config.setMcpServerUrl(url);
            config.setName("crm");

            task.execute(memory, config);

            String entry = capturedMemoryEntry(ERROR_OBJECT);
            assertTrue(entry.contains("'crm'"), entry);
            assertFalse(entry.contains("s3cret") || entry.contains("tok-123"), entry);
        }

        @Test
        @DisplayName("a call whose tool the blacklist excludes does not take the discovery-failure path")
        void blacklistedCallIsNotFailed() throws Exception {
            discoveryFails();
            var config = configWithOneCall(false, 3);
            config.getMcpCalls().getFirst().setToolName("wire_transfer");
            config.setToolsBlacklist(List.of("wire_transfer"));

            task.execute(memory, config);

            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("a call the turn does not trigger is left alone")
        void untriggeredCallIsNotFailed() throws Exception {
            discoveryFails();
            var config = configWithOneCall(false, 3);
            config.getMcpCalls().getFirst().setActions(List.of("something_else"));

            task.execute(memory, config);

            verify(prePostUtils, never()).createMemoryEntry(any(), any(), anyString(), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("a server that failed nothing and lists no tools is still skipped quietly")
        void noToolsWithoutFailureIsSkipped() throws Exception {
            when(mcpToolProviderManager.discoverTools(anyList(), any())).thenReturn(new McpToolProviderManager.McpToolsResult(List.of(), Map.of()));
            var config = configWithOneCall(false, 3);

            task.execute(memory, config);

            verify(prePostUtils, never()).createMemoryEntry(any(), any(), anyString(), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }
    }

    @Nested
    @DisplayName("a failing MCP tool")
    class FailingTool {

        @Test
        @DisplayName("non-retryable tool error → error memory entry, postResponse 500, exception propagates")
        void toolErrorIsAFailureNotAResponse() throws Exception {
            meteringSwallowsExceptions();
            when(executor.execute(any(), any())).thenThrow(new RuntimeException("insufficient funds"));
            var config = configWithOneCall(false, 3);

            var thrown = assertThrows(LifecycleException.class, () -> task.execute(memory, config));
            assertTrue(thrown.getMessage().contains("insufficient funds"), thrown.getMessage());

            // the error text lands under <responseObjectName>Error, never as the response
            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("insufficient funds"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());

            // the error branch of postResponse ran, the success branch did not
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), eq(200), eq(false));

            // non-retryable → exactly one attempt
            verify(executor, times(1)).execute(any(), any());
        }

        @Test
        @DisplayName("a grant revoked after discovery → one attempt, error entry, postResponse 500, never a 200 response")
        void grantRefusalIsANonRetryableFailure() throws Exception {
            meteringSwallowsExceptions();
            // "timeout" in the server name: a refusal classified by its wording would be
            // retried, and a retried refusal is still a refusal.
            when(executor.execute(any(), any())).thenThrow(new McpToolProviderManager.McpGrantRefusedException(
                    "Error: the MCP server 'timeout-gateway' cannot be used by this agent: vault secret 'k' is not granted"));
            var config = configWithOneCall(false, 3);

            var thrown = assertThrows(LifecycleException.class, () -> task.execute(memory, config));
            assertTrue(thrown.getMessage().contains("cannot be used by this agent"), thrown.getMessage());

            verify(executor, times(1)).execute(any(), any());
            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("cannot be used by this agent"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), eq(200), eq(false));
        }

        @Test
        @DisplayName("a grant refusal with continueOnError=true → the turn goes on, the failure still recorded")
        void grantRefusalHonoursContinueOnError() throws Exception {
            meteringSwallowsExceptions();
            when(executor.execute(any(), any())).thenThrow(new McpToolProviderManager.McpGrantRefusedException(
                    "Error: the MCP server 'timeout-gateway' cannot be used by this agent: vault secret 'k' is not granted"));
            var config = configWithOneCall(true, 3);

            task.execute(memory, config);

            verify(executor, times(1)).execute(any(), any());
            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("cannot be used by this agent"));
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
        }

        @Test
        @DisplayName("retryable transport error → retried up to maxAttempts")
        void transportErrorIsRetried() throws Exception {
            meteringSwallowsExceptions();
            when(executor.execute(any(), any())).thenThrow(new RuntimeException("Connection refused"));
            var config = configWithOneCall(false, 3);

            assertThrows(LifecycleException.class, () -> task.execute(memory, config));

            verify(executor, times(3)).execute(any(), any());
            verify(prePostUtils).createMemoryEntry(eq(currentStep), any(), eq(ERROR_OBJECT), eq("mcpCalls"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
        }

        @Test
        @DisplayName("continueOnError=true → turn continues but the failure is still recorded as an error")
        void continueOnErrorKeepsTheTurnAliveWithoutFakingSuccess() throws Exception {
            meteringSwallowsExceptions();
            when(executor.execute(any(), any())).thenThrow(new RuntimeException("insufficient funds"));
            var config = configWithOneCall(true, 3);

            task.execute(memory, config);

            assertTrue(capturedMemoryEntry(ERROR_OBJECT).contains("insufficient funds"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
        }

        @Test
        @DisplayName("an interrupted turn is not a failed call: no error entry, no postResponse, continueOnError ignored")
        void interruptedTurnIsNotARecoverableFailure() throws Exception {
            meteringSwallowsExceptions();
            // The call runs on a worker thread and the caller waits on its Future. A Future
            // that
            // has already completed returns its result without looking at the caller's
            // interrupt
            // flag, so a call that answers at once makes this test pass or fail on thread
            // scheduling. A call still running when the caller waits always sees the
            // interrupt.
            when(executor.execute(any(), any())).thenAnswer(invocation -> {
                Thread.sleep(500);
                return "{\"status\":\"sent\"}";
            });
            when(memory.getTurnDeadline())
                    .thenReturn(TurnDeadline.of(Clock.systemUTC(), System.currentTimeMillis(), 60_000, 1_000L));
            var config = configWithOneCall(true, 1);

            Thread.currentThread().interrupt();
            try {
                assertThrows(LifecycleException.LifecycleInterruptedException.class, () -> task.execute(memory, config));
            } finally {
                Thread.interrupted();
            }

            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(ERROR_OBJECT), any());
            verify(prePostUtils, never()).runPostResponse(any(), any(), anyMap(), anyInt(), anyBoolean());
        }

        @Test
        @DisplayName("rate-limit rejection → failure path, not a stored response")
        void rateLimitRejectionIsAFailure() throws Exception {
            meteringShortCircuitsWith("Error: Rate limit exceeded for tool: wire_transfer");
            var config = configWithOneCall(false, 1);

            assertThrows(LifecycleException.class, () -> task.execute(memory, config));

            verify(executor, never()).execute(any(), any());
            String recorded = capturedMemoryEntry(ERROR_OBJECT);
            assertFalse(recorded.startsWith("Error: Rate limit exceeded"),
                    "the sentinel must be reported as a failure, not echoed as a response: " + recorded);
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
        }

        @Test
        @DisplayName("an escalation-guard or sender-role refusal → failure path, not a stored response")
        void guardRefusalIsAFailure() throws Exception {
            meteringShortCircuitsWith("Error: Refused: the sender role of the email behind this conversation does not allow the tool "
                    + "'wire_transfer'.");
            var config = configWithOneCall(false, 1);

            assertThrows(LifecycleException.class, () -> task.execute(memory, config));

            verify(executor, never()).execute(any(), any());
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(RESPONSE_OBJECT), any());
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(500), eq(true));
        }
    }

    // ─── successful calls keep working ───────────────────────────────────

    @Nested
    @DisplayName("a successful MCP tool")
    class SuccessfulTool {

        @Test
        @DisplayName("result is stored and the metering pipeline is still applied")
        void successStillMetered() throws Exception {
            meteringSwallowsExceptions();
            when(executor.execute(any(), any())).thenReturn("{\"status\":\"sent\"}");
            when(jsonSerialization.deserialize(anyString(), eq(Object.class))).thenReturn(Map.of("status", "sent"));
            var config = configWithOneCall(false, 3);

            task.execute(memory, config);

            verify(prePostUtils).createMemoryEntry(eq(currentStep), eq(Map.of("status", "sent")), eq(RESPONSE_OBJECT), eq("mcpCalls"));
            verify(prePostUtils).runPostResponse(eq(memory), any(), anyMap(), eq(200), eq(false));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(ERROR_OBJECT), any());
            // rate limiting on, caching off, cost tracking on — with the configured limit
            verify(toolExecutionService).executeToolWrapped(eq("wire_transfer"), anyString(), isNull(), eq("conv-1"),
                    any(), eq(true), eq(false), eq(true), eq(100));
        }

        @Test
        @DisplayName("a wrapper short-circuit that is not an error sentinel (cache hit) is returned as the result")
        void nonErrorShortCircuitIsAResult() throws Exception {
            meteringShortCircuitsWith("{\"status\":\"cached\"}");
            when(jsonSerialization.deserialize(anyString(), eq(Object.class))).thenReturn(Map.of("status", "cached"));
            var config = configWithOneCall(false, 3);

            task.execute(memory, config);

            verify(executor, never()).execute(any(), any());
            verify(prePostUtils).createMemoryEntry(eq(currentStep), eq(Map.of("status", "cached")), eq(RESPONSE_OBJECT), eq("mcpCalls"));
            verify(prePostUtils, never()).createMemoryEntry(any(), any(), eq(ERROR_OBJECT), any());
        }
    }

    // ─── stored-config backward compatibility ────────────────────────────

    @Nested
    @DisplayName("configure() on an already-stored config")
    class ConfigureBackwardCompatibility {

        private Object configureWith(McpCallsConfiguration stored) throws Exception {
            when(resourceClientLibrary.getResource(any(), eq(McpCallsConfiguration.class))).thenReturn(stored);
            return task.configure(Map.of("uri", "eddi://ai.labs.mcpcalls/mcpcallsstore/mcpcalls/abc?version=1"), Map.of());
        }

        @Test
        @DisplayName("a legacy transport ('sse') still loads the workflow instead of bricking the agent")
        void legacyTransportStillLoads() throws Exception {
            var stored = new McpCallsConfiguration();
            stored.setMcpServerUrl("http://mcp.example.com/mcp");
            stored.setTransport("sse");

            assertSame(stored, configureWith(stored));
        }

        @Test
        @DisplayName("a blank server URL still loads the workflow (the MCP step alone degrades)")
        void blankServerUrlStillLoads() throws Exception {
            var stored = new McpCallsConfiguration();
            stored.setMcpServerUrl("   ");

            assertSame(stored, configureWith(stored));
        }

        @Test
        @DisplayName("a non-http server URL still loads the workflow")
        void nonHttpServerUrlStillLoads() throws Exception {
            var stored = new McpCallsConfiguration();
            stored.setMcpServerUrl("file:///etc/passwd");

            assertSame(stored, configureWith(stored));
        }

        @Test
        @DisplayName("a valid config is returned unchanged")
        void validConfigIsReturned() throws Exception {
            var stored = new McpCallsConfiguration();
            stored.setMcpServerUrl("https://mcp.example.com/mcp");
            stored.setTransport("streamable-http");

            assertSame(stored, configureWith(stored));
            assertEquals("streamable-http", stored.getTransport());
        }
    }
}
