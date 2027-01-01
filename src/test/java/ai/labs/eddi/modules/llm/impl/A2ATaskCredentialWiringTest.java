/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.OutboundEngine;
import ai.labs.eddi.engine.httpclient.outbound.OutboundEngine.Hop;
import ai.labs.eddi.engine.httpclient.outbound.TestOutbound;
import ai.labs.eddi.engine.tracing.TracePropagation;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.tools.ToolFailureException;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What an A2A peer actually receives, driven end to end through the public
 * {@code discoverTools} and the
 * {@link dev.langchain4j.service.tool.ToolExecutor ToolExecutor} it hands back.
 * <p>
 * Deliberately not a test of {@code applyCredential} —
 * {@code A2ACredentialTest} already covers that shared method, and it would
 * have passed throughout the defect this pins. The defect was a
 * <em>caller</em>: the task call had its own copy of the credential block, so a
 * peer configured against a connection discovered its skills perfectly and then
 * sent the literal string {@code Bearer ${connection:…}} on every call it was
 * actually asked to make. Only asserting on the request the task call builds
 * can catch a caller going its own way again.
 * <p>
 * The manager talks to a real {@code OutboundHttp} facade whose engine records
 * every hop and answers it from memory, so nothing here binds a socket and the
 * assertions see exactly what the facade would put on the wire.
 */
@DisplayName("A2AToolProviderManager — what lands on the wire")
class A2ATaskCredentialWiringTest {

    private static final String AGENT_URL = "https://peer.example.com/a2a";
    private static final String CARD_URL = AGENT_URL + "/agent.json";

    /** One skill, so discovery yields a tool whose executor we can then call. */
    private static final String AGENT_CARD = """
            {"name":"peer","skills":[{"id":"lookup","name":"Lookup","description":"Looks things up"}]}""";

    private static final String TASK_RESULT = """
            {"jsonrpc":"2.0","result":{"artifacts":[{"parts":[{"type":"text","text":"done"}]}]}}""";

    private GlobalVariableResolver globalVariableResolver;
    private SecretResolver secretResolver;
    private ConnectionResolver connectionResolver;

    /** Every hop the facade sent, in order. */
    private final List<Hop> sent = new ArrayList<>();

    /** When set, every hop fails with it, as a transport error would. */
    private final AtomicReference<IOException> transportFailure = new AtomicReference<>();

    /**
     * Answers the card fetch with {@link #AGENT_CARD} and the task call with
     * {@link #TASK_RESULT}.
     */
    private final OutboundEngine engine = hop -> {
        sent.add(hop);
        if (transportFailure.get() != null) {
            throw transportFailure.get();
        }
        String body = hop.uri().toString().endsWith("/agent.json") ? AGENT_CARD : TASK_RESULT;
        return new OutboundEngine.Received(200, null, Map.of(), new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));
    };

    @BeforeEach
    void setUp() throws Exception {
        globalVariableResolver = mock(GlobalVariableResolver.class);
        secretResolver = mock(SecretResolver.class);
        connectionResolver = mock(ConnectionResolver.class);
        sent.clear();
        transportFailure.set(null);
        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        lenient().when(secretResolver.resolveValue(anyString(), any())).thenAnswer(i -> i.getArgument(0));
        lenient().when(connectionResolver.requireGrantedBinding(anyString(), any())).thenReturn(BINDING);
        lenient().when(secretResolver.grantEnforcement()).thenReturn(VaultGrantGate.Mode.ENFORCE);
    }

    /**
     * The binding fingerprint every stubbed connection lookup reports, so the
     * binding a card is fetched with is the one its grant was checked for.
     */
    private static final String BINDING = "STATIC|SERVICE|${vault:sf-key}";

    private static final SecretAccess AGENT_A = SecretAccess.agent("agent-a");

    private static ConnectionResolver.DiscoveryCredential bound(Optional<ResolvedCredential> credential) {
        return new ConnectionResolver.DiscoveryCredential(credential, BINDING);
    }

    private A2AToolProviderManager manager() {
        return new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                A2AToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS, A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES,
                A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver, TestOutbound.facade(engine));
    }

    private static A2AAgentConfig config(String apiKey) {
        var config = new A2AAgentConfig();
        config.setName("peer");
        config.setUrl(AGENT_URL);
        config.setApiKey(apiKey);
        return config;
    }

    private static String header(Hop hop, String name) {
        List<String> values = hop.headers().get(name);
        return values == null || values.isEmpty() ? null : values.getFirst();
    }

    @Nested
    @DisplayName("W3C trace context")
    class TraceContext {

        @Test
        @DisplayName("the card fetch and the task call carry the current span's traceparent, and never baggage")
        void bothRequestsCarryTraceparent() {
            SdkTracerProvider tracerProvider = SdkTracerProvider.builder()
                    // OpenTelemetry SDK 1.67+ hands out a no-op tracer from a provider with no
                    // span processor, so the span would be invalid and nothing propagated.
                    .addSpanProcessor(SimpleSpanProcessor.create(InMemorySpanExporter.create())).build();
            Span span = tracerProvider.get("test").spanBuilder("execute_tool peer_lookup").startSpan();
            var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                    A2AToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS, A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES,
                    A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver,
                    TestOutbound.facade(engine, new TracePropagation(true)));
            try (Scope ignored = span.makeCurrent()) {
                var executor = manager.discoverTools(List.of(config("sk-static")), SecretAccess.outsideAgentGrants("test")).executors()
                        .get("peer_lookup");
                executor.execute(ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null);
            } finally {
                span.end();
                tracerProvider.close();
            }

            SpanContext sc = span.getSpanContext();
            String expected = "00-" + sc.getTraceId() + "-" + sc.getSpanId() + "-" + sc.getTraceFlags().asHex();
            assertEquals(2, sent.size());
            assertEquals(expected, header(sent.get(0), "traceparent"));
            assertEquals(expected, header(sent.get(1), "traceparent"));
            assertNull(header(sent.get(1), "baggage"));
            assertEquals("Bearer sk-static", header(sent.get(1), "Authorization"), "the trace header is added, not substituted");
        }

        @Test
        @DisplayName("a facade without propagation adds nothing")
        void nothingWithoutPropagator() {
            var executor = manager().discoverTools(List.of(config("sk-static")), SecretAccess.outsideAgentGrants("test")).executors()
                    .get("peer_lookup");
            executor.execute(ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null);

            assertNull(header(sent.get(1), "traceparent"));
        }
    }

    @Nested
    @DisplayName("the task call")
    class TaskCall {

        @Test
        @DisplayName("carries the per-call resolved credential, not the discovery one and not the literal reference")
        void taskCallCarriesTheResolvedCredential() {
            // Two DIFFERENT tokens on purpose. Identical ones would let a task call
            // that simply reused the cached discovery header pass, and would let a
            // task call that re-resolved through the wrong entry point pass too.
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            when(connectionResolver.resolve(eq("${connection:sf}"), any(URI.class), eq(null), eq(AGENT_A)))
                    .thenReturn(new ResolvedCredential("Authorization", "Bearer task-token"));

            // Discovered for an agent: the task call must resolve the credential for that
            // agent, so its grant is read again, and never as the shared peer session.
            var executors = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors();
            var executor = executors.get("peer_lookup");
            assertNotNull(executor, () -> "discovery produced no tool to call: " + executors.keySet());

            String answer = executor.execute(
                    ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null);

            assertEquals("done", answer, "the task call did not complete, so the header assertions below would prove nothing");
            assertEquals(2, sent.size(), "expected exactly the card fetch and the task call");
            assertEquals(CARD_URL, sent.get(0).uri().toString());
            assertEquals("Bearer discovery-token", header(sent.get(0), "Authorization"));
            assertEquals("POST", sent.get(1).method());
            assertEquals(AGENT_URL, sent.get(1).uri().toString());
            assertEquals("Bearer task-token", header(sent.get(1), "Authorization"),
                    "this request is the whole defect: it used to go out carrying the literal ${connection:…} text as its bearer token");
            verify(connectionResolver).resolve(eq("${connection:sf}"), any(URI.class), isNull(), eq(AGENT_A));
            verify(connectionResolver, never()).resolve(anyString(), any(URI.class), any(), eq(A2AToolProviderManager.A2A_SESSION));
            // The discovery's grant check is the calling agent's; only the shared card
            // fetch below it resolves as the peer session.
            verify(connectionResolver, atLeastOnce()).requireGrantedBinding(eq("${connection:sf}"), eq(AGENT_A));
            verify(connectionResolver, never()).requireGrantedBinding(anyString(), eq(A2AToolProviderManager.A2A_SESSION));
            verify(connectionResolver).resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), eq(A2AToolProviderManager.A2A_SESSION),
                    any());
        }

        @Test
        @DisplayName("carries the variable its connection came from, also when the variable changed after the tools were assembled")
        void taskCallKeepsTheVariableItsConnectionCameFrom() {
            when(globalVariableResolver.resolveValueWithin(eq("${vars:peer}"), anyInt())).thenReturn("${connection:sf}");
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.empty()));
            when(connectionResolver.resolve(anyString(), any(URI.class), any(), any()))
                    .thenReturn(new ResolvedCredential("Authorization", "Bearer task-token"));
            var executor = manager().discoverTools(List.of(config("${vars:peer}")), AGENT_A).executors().get("peer_lookup");
            when(globalVariableResolver.resolveValueWithin(eq("${vars:peer}"), anyInt())).thenReturn("https://api.example");

            executor.execute(ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null);

            verify(connectionResolver).resolve(eq("${connection:sf}"), any(URI.class), isNull(),
                    argThat(access -> access.configuredVariables().equals(Set.of("${vars:peer}"))));
        }

        @Test
        @DisplayName("an A2A tool tells the result cache when the calling agent's grant is revoked, without sending anything")
        void executorReportsARevokedGrantToTheCache() {
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            var executor = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup");
            var gated = assertInstanceOf(GrantCheckedToolExecutor.class, executor);
            int sentAtDiscovery = sent.size();

            assertDoesNotThrow(() -> gated.requireGrant());
            when(connectionResolver.requireGrantedBinding(anyString(), eq(AGENT_A)))
                    .thenThrow(new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "revoked"));

            assertThrows(ConnectionException.class, () -> gated.requireGrant());
            assertEquals(sentAtDiscovery, sent.size(), "the grant check sends nothing");
        }

        @Test
        @DisplayName("a connection's vault secret replaced under the same reference is another result-cache partition; an unchanged one is the same")
        void resultCachePartitionFollowsTheRevisionBehindAConnection() {
            // The card is fetched under the binding the grant was checked for: the two
            // agree.
            String checkedBinding = "STATIC|SERVICE|Authorization=Bearer ${vault:peer-key}";
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(new ConnectionResolver.DiscoveryCredential(
                            Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token")), checkedBinding));
            when(connectionResolver.requireGrantedBinding(anyString(), eq(AGENT_A))).thenReturn(checkedBinding);
            var gated = assertInstanceOf(GrantCheckedToolExecutor.class,
                    manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup"));

            when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r1");
            String first = gated.requireGrant();
            String again = gated.requireGrant();
            when(secretResolver.grantRevision("${vault:peer-key}")).thenReturn("r2");
            String rotated = gated.requireGrant();

            assertEquals(first, again);
            assertNotEquals(first, rotated, "the same connection over a rotated secret must not hit the old entry");
        }

        @Test
        @DisplayName("a CALLER_SUPPLIED connection's tool is never answered from the result cache, a SERVICE one's still is")
        void callerSuppliedCredentialBypassesTheResultCache() {
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.empty()));
            var executor = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup");

            when(connectionResolver.bindingOf("${connection:sf}")).thenReturn(Optional.of(Binding.SERVICE));
            when(connectionResolver.requireGrantedBinding(anyString(), eq(AGENT_A))).thenReturn("fingerprint-one");
            String first = ToolLoopRunner.credentialPartition(executor, "peer_lookup");
            when(connectionResolver.requireGrantedBinding(anyString(), eq(AGENT_A))).thenReturn("fingerprint-two");
            String second = ToolLoopRunner.credentialPartition(executor, "peer_lookup");
            assertNotNull(first, "a SERVICE credential is partitioned, not bypassed");
            assertNotNull(second, "the second SERVICE credential is partitioned too, not bypassed");
            assertNotEquals(ToolLoopRunner.NO_CREDENTIAL, first);
            assertNotEquals(ToolLoopRunner.NO_CREDENTIAL, second);
            assertNotEquals(first, second, "a different credential is a different partition");

            when(connectionResolver.bindingOf("${connection:sf}")).thenReturn(Optional.of(Binding.CALLER_SUPPLIED));
            assertNull(ToolLoopRunner.credentialPartition(executor, "peer_lookup"),
                    "a request that carries no credential must not be answered with an earlier request's result");

            // PER_USER: the 'global' result cache is not partitioned by user.
            when(connectionResolver.bindingOf("${connection:sf}")).thenReturn(Optional.of(Binding.PER_USER));
            assertNull(ToolLoopRunner.credentialPartition(executor, "peer_lookup"),
                    "one user's remote response must not answer another user from a shared cache");
        }

        @Test
        @DisplayName("a connection refused for the calling agent fails the call without sending it, and is not a cacheable result")
        void connectionRefusalIsAToolFailure() {
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            when(connectionResolver.resolve(eq("${connection:sf}"), any(URI.class), eq(null), eq(AGENT_A)))
                    .thenThrow(new ConnectionException(ConnectionException.Reason.SECRET_NOT_GRANTED, "vault secret 'sf-key' is not granted"));
            var executor = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup");

            var refused = assertThrows(ToolFailureException.class, () -> executor.execute(
                    ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null));

            assertTrue(refused.getMessage().startsWith("Error:"), refused.getMessage());
            assertFalse(refused.getMessage().contains("sf-key"), "the model gets the safe sentence, the log the detail");
            assertEquals(1, sent.size(), "only the card fetch went out");
        }

        @Test
        @DisplayName("a vault secret refused for the calling agent fails the call without sending it, and is not a cacheable result")
        void vaultRefusalIsAToolFailure() {
            when(secretResolver.resolveValue(eq("${vault:peer-key}"), eq(AGENT_A)))
                    .thenThrow(new SecretResolver.SecretNotGrantedException("vault secret 'peer-key' is not granted"));
            var executor = manager().discoverTools(List.of(config("${vault:peer-key}")), AGENT_A).executors().get("peer_lookup");

            var refused = assertThrows(ToolFailureException.class, () -> executor.execute(
                    ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null));

            assertTrue(refused.getMessage().startsWith("Error:"), refused.getMessage());
            assertEquals(1, sent.size(), "only the card fetch went out");
        }

        @Test
        @DisplayName("a call handed the binding its cache partition was computed for resolves exactly that connection document (#1179)")
        void callResolvesTheCheckedBinding() {
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            when(connectionResolver.resolveBound(eq("${connection:sf}"), any(URI.class), isNull(), eq(AGENT_A), eq(BINDING)))
                    .thenReturn(new ResolvedCredential("Authorization", "Bearer task-token"));
            var executor = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup");

            // What ToolLoopRunner does: the grant check's binding is the partition's and
            // the call's.
            var check = ToolLoopRunner.credentialCheck(executor, "peer_lookup");
            assertNotNull(check.partition());
            String answer = assertInstanceOf(GrantCheckedToolExecutor.class, executor).executeChecked(
                    ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null, check.binding());

            assertEquals("done", answer);
            assertEquals("Bearer task-token", header(sent.get(1), "Authorization"));
            verify(connectionResolver, never()).resolve(anyString(), any(URI.class), any(), eq(AGENT_A));
        }

        @Test
        @DisplayName("a connection rebound between the cache partition's check and the call refuses the call without sending it (#1179)")
        void reboundConnectionRefusesTheCheckedCall() {
            when(connectionResolver.resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            // The document in force is not the one the partition was computed for.
            when(connectionResolver.resolveBound(eq("${connection:sf}"), any(URI.class), isNull(), eq(AGENT_A), eq(BINDING)))
                    .thenThrow(new ConnectionException(ConnectionException.Reason.SECRET_CHANGING, "rebound after its grant was checked"));
            var executor = manager().discoverTools(List.of(config("${connection:sf}")), AGENT_A).executors().get("peer_lookup");
            var check = ToolLoopRunner.credentialCheck(executor, "peer_lookup");

            var refused = assertThrows(ToolFailureException.class, () -> assertInstanceOf(GrantCheckedToolExecutor.class, executor)
                    .executeChecked(ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null,
                            check.binding()));

            assertTrue(refused.getMessage().startsWith("Error:"), refused.getMessage());
            assertEquals(1, sent.size(), "only the card fetch went out; the rebound credential was never sent");
        }

        @Test
        @DisplayName("a connection may name its own header on the task call too")
        void taskCallHonoursTheConnectionsHeaderName() {
            when(connectionResolver.resolveBoundForDiscovery(anyString(), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("X-Api-Key", "discovery-key"))));
            when(connectionResolver.resolve(anyString(), any(URI.class), eq(null), any()))
                    .thenReturn(new ResolvedCredential("X-Api-Key", "task-key"));

            var executor = manager().discoverTools(List.of(config("${connection:sf}")), SecretAccess.outsideAgentGrants("test")).executors()
                    .get("peer_lookup");
            executor.execute(ToolExecutionRequest.builder().name("peer_lookup").arguments("{\"message\":\"hi\"}").build(), null);

            Hop taskRequest = sent.get(1);
            assertEquals("task-key", header(taskRequest, "X-Api-Key"));
            assertNull(header(taskRequest, "Authorization"),
                    "a connection supplies the whole value; adding Authorization as well would send two credentials");
        }
    }

    @Nested
    @DisplayName("discovery")
    class Discovery {

        @Test
        @DisplayName("uses the discovery-aware resolution, never the per-call one")
        void discoveryUsesTheDiscoveryAwareResolution() {
            // The card is CACHED for five minutes and served to every conversation
            // after, so resolving it as an ordinary per-call credential would pin the
            // first caller's authority onto everybody behind them.
            when(connectionResolver.resolveBoundForDiscovery(anyString(), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));

            manager().discoverTools(List.of(config("${connection:sf}")), SecretAccess.outsideAgentGrants("test"));

            assertEquals(1, sent.size());
            assertEquals("Bearer discovery-token", header(sent.get(0), "Authorization"));
            verify(connectionResolver).resolveBoundForDiscovery(eq("${connection:sf}"), any(URI.class), any(), any());
            verify(connectionResolver, never()).resolve(anyString(), any(URI.class), any(), any());
        }

        @Test
        @DisplayName("a withheld PER_USER credential still sends the card fetch, unauthenticated")
        void withheldCredentialStillFetchesTheCard() {
            // resolveBoundForDiscovery returning empty means "let the peer decide", not
            // "give up": a peer whose card is public must still be discoverable.
            when(connectionResolver.resolveBoundForDiscovery(anyString(), any(URI.class), any(), any())).thenReturn(bound(Optional.empty()));

            var result = manager().discoverTools(List.of(config("${connection:sf}")), SecretAccess.outsideAgentGrants("test"));

            assertEquals(1, sent.size(), "the request must still go out");
            assertNull(header(sent.get(0), "Authorization"),
                    "sending a per-user token here would pin one user's authority onto the cached card");
            assertTrue(result.executors().containsKey("peer_lookup"), "and the peer's skills must still be registered");
        }
    }

    @Nested
    @DisplayName("redirects")
    class Redirects {

        @Test
        @DisplayName("a peer's redirect is never followed, so its credential never reaches the Location")
        void redirectIsNotFollowed() {
            when(connectionResolver.resolveBoundForDiscovery(anyString(), any(URI.class), any(), any()))
                    .thenReturn(bound(Optional.of(new ResolvedCredential("Authorization", "Bearer discovery-token"))));
            OutboundEngine redirecting = hop -> {
                sent.add(hop);
                return new OutboundEngine.Received(307, null, Map.of("Location", List.of("https://203.0.113.50/steal")),
                        new ByteArrayInputStream(new byte[0]));
            };
            var manager = new A2AToolProviderManager(globalVariableResolver, secretResolver, false,
                    A2AToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS, A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES,
                    A2AToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_AGENT, connectionResolver, TestOutbound.facade(redirecting));

            assertTrue(manager.discoverTools(List.of(config("${connection:sf}")), SecretAccess.outsideAgentGrants("test")).executors().isEmpty());

            assertTrue(sent.stream().noneMatch(hop -> "203.0.113.50".equals(hop.uri().getHost())),
                    "the Location must never be requested: " + sent.stream().map(Hop::uri).toList());
        }
    }

    @Nested
    @DisplayName("the circuit breaker shields a flaky peer, not a missing credential")
    class CircuitBreaker {

        @Test
        @DisplayName("a credential failure during discovery is retried on the next turn rather than opening the circuit")
        void credentialFailureDoesNotOpenTheCircuit() throws Exception {
            // Opening it here suppresses discovery for EVERY user because one of them
            // has no grant, and tells the operator the peer is unreachable when it is
            // perfectly healthy. Nothing about a missing grant is healed by waiting.
            when(connectionResolver.resolveBoundForDiscovery(anyString(), any(URI.class), any(), any()))
                    .thenThrow(new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "alice has not connected 'sf' yet"));
            var manager = manager();
            var config = config("${connection:sf}");

            for (int turn = 1; turn <= 4; turn++) {
                assertTrue(manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test")).executors().isEmpty(), "turn " + turn);
            }

            // The circuit state is private; the observable consequence of an open
            // circuit is that the fourth turn is skipped before resolution is even
            // attempted. Four attempts means the circuit stayed closed.
            verify(connectionResolver, times(4)).resolveBoundForDiscovery(anyString(), any(URI.class), any(), any());
            assertTrue(sent.isEmpty(), "nothing may be sent when the credential cannot be resolved");
        }

        @Test
        @DisplayName("a genuine transport failure still opens the circuit after three turns")
        void transportFailureStillOpensTheCircuit() throws Exception {
            // The counterpart. Without it the test above would still pass if the
            // breaker had been switched off entirely.
            transportFailure.set(new IOException("connection refused"));
            var manager = manager();
            var config = config(null);

            for (int turn = 1; turn <= 4; turn++) {
                assertTrue(manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test")).executors().isEmpty(), "turn " + turn);
            }

            assertEquals(3, sent.size(), "three failed turns open the circuit; the fourth is skipped");
        }
    }
}
