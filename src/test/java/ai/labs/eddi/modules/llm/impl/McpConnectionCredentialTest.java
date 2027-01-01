/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.AccessTokenSupplier;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionRegistry;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.modules.llm.impl.McpToolProviderManager.McpFailureKind;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.McpServerConfig;
import ai.labs.eddi.secrets.SecretResolver;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationContext;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.mcp.McpToolExecutor;
import dev.langchain4j.mcp.client.McpCallContext;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.service.tool.ToolExecutionResult;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProviderResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What a connection-bound MCP server actually puts on the wire, and how a
 * credential failure is classified once it comes back.
 * <p>
 * These are call-site tests. {@code ConnectionResolver} already has its own
 * suite, and it passed while a connection-bound MCP server registered ZERO
 * tools — because the manager withheld the credential from the
 * {@code initialize}/{@code tools/list} handshake for <em>every</em> binding,
 * the server answered 401, and the agent silently had no tools at all. So the
 * resolver here is the REAL one, driven through a mocked registry: a test that
 * stubbed {@code resolveForDiscovery} would be asserting its own stubbing
 * rather than the binding rule the fix turns on.
 */
@DisplayName("McpToolProviderManager — connection-bound credentials")
class McpConnectionCredentialTest {

    /** The MCP server, and the only origin the test connections allow. */
    private static final String SERVER_URL = "https://mcp.example.com/mcp";
    private static final String SERVER_ORIGIN = "https://mcp.example.com";

    /**
     * {@code authorizationHeader} is private because nothing outside the transport
     * lambda may call it. Reached reflectively rather than by widening production
     * visibility for a test's convenience; a rename surfaces here as an error, not
     * as a quietly-passing test.
     */
    private static final Method AUTHORIZATION_HEADER = authorizationHeaderMethod();

    private static Method authorizationHeaderMethod() {
        try {
            Method method = McpToolProviderManager.class.getDeclaredMethod("authorizationHeader", String.class, McpServerConfig.class,
                    boolean.class, boolean.class, McpCallContext.class);
            method.setAccessible(true);
            return method;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("McpToolProviderManager.authorizationHeader(...) has moved — this test pins what it puts "
                    + "on an MCP request and must be pointed at its replacement, not deleted.", e);
        }
    }

    private ConnectionRegistry registry;
    private SecretResolver secretResolver;
    private GlobalVariableResolver globalVariableResolver;
    private AccessTokenSupplier accessTokenSupplier;
    private ResolutionPrincipalContext resolutionPrincipalContext;
    private ConnectionResolver connectionResolver;

    @BeforeEach
    void setUp() {
        registry = mock(ConnectionRegistry.class);
        secretResolver = mock(SecretResolver.class);
        globalVariableResolver = mock(GlobalVariableResolver.class);
        accessTokenSupplier = mock(AccessTokenSupplier.class, Answers.CALLS_REAL_METHODS);
        resolutionPrincipalContext = new ResolutionPrincipalContext();

        lenient().when(globalVariableResolver.resolveValue(anyString())).thenAnswer(i -> i.getArgument(0));
        lenient().when(secretResolver.resolveValue(anyString(), any()))
                .thenAnswer(i -> i.<String>getArgument(0).replace("${vault:mcp-token}", "live-token"));

        connectionResolver = new ConnectionResolver(registry, new CredentialReferenceResolver(secretResolver, globalVariableResolver),
                mock(CallerIdentityContext.class), new SimpleMeterRegistry(), accessTokenSupplier, true);
        injectPrincipalContext(connectionResolver, resolutionPrincipalContext);
    }

    /**
     * The resolver takes its principal context by field injection, and the field is
     * package-private to its own package. Set reflectively rather than by making it
     * public for a test in another package.
     */
    private static void injectPrincipalContext(ConnectionResolver resolver, ResolutionPrincipalContext context) {
        try {
            Field field = ConnectionResolver.class.getDeclaredField("resolutionPrincipalContext");
            field.setAccessible(true);
            field.set(resolver, context);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("ConnectionResolver no longer takes its ResolutionPrincipalContext by field injection", e);
        }
    }

    @AfterEach
    void unbindPrincipal() {
        // A ThreadLocal on a thread JUnit reuses: a leaked principal would authorise
        // the next test's PER_USER resolution and turn a refusal into a pass.
        resolutionPrincipalContext.clear();
    }

    private McpToolProviderManager manager() {
        var callerContext = new CallerIdentityContext(null, null);
        return new McpToolProviderManager(globalVariableResolver, secretResolver, new CallerIdentityResolver(callerContext, true), callerContext,
                false, McpToolProviderManager.DEFAULT_MAX_DESCRIPTION_CHARS, McpToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES,
                McpToolProviderManager.DEFAULT_MAX_SCHEMA_BYTES_PER_SERVER, McpToolProviderManager.DEFAULT_TOOL_CACHE_TTL_MILLIS,
                connectionResolver);
    }

    private static McpServerConfig config(String apiKey) {
        var config = new McpServerConfig();
        config.setName("crm");
        config.setUrl(SERVER_URL);
        config.setTransport("http");
        config.setApiKey(apiKey);
        return config;
    }

    private void register(ConnectionConfiguration connection) {
        lenient().when(registry.require(any(ConnectionReference.class))).thenReturn(connection);
        lenient().when(registry.find(any(ConnectionReference.class))).thenReturn(Optional.of(connection));
    }

    private static ConnectionConfiguration serviceConnection() {
        var connection = new ConnectionConfiguration();
        connection.setName("crm");
        connection.setAuthType(AuthType.STATIC);
        connection.setBinding(Binding.SERVICE);
        connection.setBaseUrlAllowlist(List.of(SERVER_ORIGIN));
        var auth = new StaticAuth();
        auth.setHeaderName("Authorization");
        auth.setValueTemplate("Bearer ${vault:mcp-token}");
        connection.setStaticAuth(auth);
        return connection;
    }

    private static ConnectionConfiguration perUserConnection() {
        var connection = new ConnectionConfiguration();
        connection.setName("crm");
        connection.setAuthType(AuthType.OAUTH2_AUTHORIZATION_CODE);
        connection.setBinding(Binding.PER_USER);
        connection.setBaseUrlAllowlist(List.of(SERVER_ORIGIN));
        var oauth = new OAuthConfig();
        oauth.setTokenUrl("https://auth.example.com/oauth/token");
        oauth.setAuthorizationUrl("https://auth.example.com/authorize");
        oauth.setClientId("client");
        oauth.setClientSecret("${vault:client-secret}");
        connection.setOauth(oauth);
        return connection;
    }

    /**
     * The handshake: langchain4j delegates {@code initialize} and
     * {@code tools/list} with a null invocation context, which is the ONLY thing
     * distinguishing them from a tool call.
     */
    private static McpCallContext discoveryCall() {
        return new McpCallContext(null, null);
    }

    /** A tool call: {@code McpToolExecutor} always builds an invocation context. */
    private static McpCallContext toolCall() {
        InvocationContext invocation = InvocationContext.builder().interfaceName("Agent").methodName("chat").build();
        return new McpCallContext(invocation, null);
    }

    /**
     * Invokes the header builder with the two flags derived exactly as
     * {@code createTransport} derives them, so the test cannot accidentally assert
     * a branch the production wiring would never take.
     */
    @SuppressWarnings("unchecked")
    private Map<String, String> headerFor(McpServerConfig config, McpCallContext callContext) {
        boolean callerBound = CallerIdentityResolver.containsReference(config.getApiKey());
        boolean connectionBound = ConnectionResolver.containsReference(config.getApiKey());
        try {
            return (Map<String, String>) AUTHORIZATION_HEADER.invoke(manager(), config.getApiKey(), config, callerBound, connectionBound,
                    callContext);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(e.getCause());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    @Nested
    @DisplayName("discovery versus tool call")
    class DiscoveryVersusToolCall {

        @Test
        @DisplayName("a SERVICE-bound connection sends its credential on the discovery handshake")
        void serviceBoundDiscoveryIsAuthenticated() {
            // The headline regression. Withholding here made initialize/tools-list go
            // out unauthenticated, the server answered 401, and the agent registered
            // zero tools with nothing anywhere naming the credential.
            register(serviceConnection());

            Map<String, String> headers = headerFor(config("${connection:crm}"), discoveryCall());

            assertEquals(Map.of("Authorization", "Bearer live-token"), headers,
                    "an unauthenticated handshake is answered 401 and the agent ends up with no tools at all");
        }

        @Test
        @DisplayName("a PER_USER connection is withheld from discovery but supplied to the tool call")
        void perUserIsWithheldFromDiscoveryOnly() {
            // Both halves in one test on purpose: an empty map on its own also passes
            // when the code does nothing whatsoever, so the withholding is only
            // meaningful next to proof that the same config DOES produce a credential
            // where one may safely be sent.
            register(perUserConnection());
            resolutionPrincipalContext.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.VERIFIED));
            when(accessTokenSupplier.accessToken(any(), eq("alice"))).thenReturn("ya29.alice");
            var config = config("${connection:crm}");

            assertEquals(Map.of(), headerFor(config, discoveryCall()),
                    "the MCP client is cached, so one user's token on the handshake would pin their session onto everybody after them");
            assertEquals(Map.of("Authorization", "Bearer ya29.alice"), headerFor(config, toolCall()),
                    "a tool call belongs to one conversation, so the turn's principal is exactly who it must resolve for");
        }

        @Test
        @DisplayName("the connection owns the header name — nothing hardcodes Authorization")
        void honoursTheConnectionsHeaderName() {
            var connection = serviceConnection();
            connection.getStaticAuth().setHeaderName("X-Api-Key");
            connection.getStaticAuth().setValueTemplate("${vault:mcp-token}");
            register(connection);

            Map<String, String> headers = headerFor(config("${connection:crm}"), discoveryCall());

            assertEquals(Map.of("X-Api-Key", "live-token"), headers,
                    "sending the value under Authorization instead would authenticate nothing and leak the key to a header the server ignores");
        }

        @Test
        @DisplayName("an ordinary static key is still bearer-prefixed on both discovery and tool calls")
        void staticKeyPathIsUnchanged() {
            // The connection branch sits in front of the path every existing agent
            // uses; this is the guard that it did not swallow it. createTransport
            // resolves a vault reference ONCE and hands the resolved value on, so a
            // plain token is exactly what arrives here.
            var config = config("plain-token");

            assertEquals(Map.of("Authorization", "Bearer plain-token"), headerFor(config, discoveryCall()));
            assertEquals(Map.of("Authorization", "Bearer plain-token"), headerFor(config, toolCall()),
                    "a static key is the same credential for everybody, so a tool call carries it too");
        }
    }

    @Nested
    @DisplayName("a value that is not exactly one connection reference")
    class MixedReferences {

        /**
         * A spy whose {@code fetchToolsFromServer} would blow up if it were reached:
         * every case in here must be refused BEFORE the server is contacted, and a
         * silently-successful discovery would otherwise look like a pass.
         */
        private McpToolProviderManager rejectingManager() {
            McpToolProviderManager manager = spy(manager());
            doThrow(new AssertionError("the server must not be contacted with a credential the config cannot supply"))
                    .when(manager).fetchToolsFromServer(any());
            return manager;
        }

        @Test
        @DisplayName("a scheme spelled out in front of the reference is refused, naming the offending text")
        void refusesASchemePrefix() {
            // A connection supplies the WHOLE header value. "Bearer ${connection:crm}"
            // used to drop the word Bearer silently and send a bare token, and the 401
            // that came back named nothing at all.
            var result = rejectingManager().discoverTools(List.of(config("Bearer ${connection:crm}")), SecretAccess.outsideAgentGrants("test"));

            assertEquals(1, result.failures().size());
            var failure = result.failures().get(0);
            assertEquals(McpFailureKind.INVALID_CONFIGURATION, failure.kind(),
                    "a config an operator must edit is not a connectivity problem and must never reach the breaker");
            assertTrue(failure.message().contains("apiKey"), failure.message());
            assertTrue(failure.message().contains("Bearer"),
                    "the author has to be told WHICH text is in the way, or the message is not actionable: " + failure.message());
            assertTrue(failure.message().contains("valueTemplate"),
                    "and where the scheme belongs instead: " + failure.message());
        }

        @Test
        @DisplayName("two references in one value are refused rather than silently using the first")
        void refusesTwoReferences() {
            var result = rejectingManager().discoverTools(List.of(config("${connection:crm} ${connection:billing}")),
                    SecretAccess.outsideAgentGrants("test"));

            assertEquals(1, result.failures().size());
            var failure = result.failures().get(0);
            assertEquals(McpFailureKind.INVALID_CONFIGURATION, failure.kind());
            assertTrue(failure.message().contains("a second ${connection:…} reference"),
                    "only the first reference is ever parsed, so the second one vanishing has to be said out loud: " + failure.message());
        }

        @Test
        @DisplayName("a lone reference is accepted and the server IS contacted")
        void aSoleReferenceIsAccepted() {
            // The control. Without it the two refusals above would still pass if the
            // guard rejected every connection-bound config outright. Discovery itself
            // is stubbed out — a null result is the manager's "server exposed nothing"
            // case — so nothing here builds a transport or opens a socket.
            McpToolProviderManager manager = spy(manager());
            doReturn(null).when(manager).fetchToolsFromServer(any());

            var result = manager.discoverTools(List.of(config("${connection:crm}")), SecretAccess.outsideAgentGrants("test"));

            verify(manager).fetchToolsFromServer(any());
            assertTrue(result.failures().isEmpty(), () -> "a well-formed reference must not be rejected: " + result.failures());
        }
    }

    @Nested
    @DisplayName("failure classification")
    class FailureClassification {

        private McpToolProviderManager failingWith(RuntimeException failure) {
            McpToolProviderManager manager = spy(manager());
            doThrow(failure).when(manager).fetchToolsFromServer(any());
            return manager;
        }

        /**
         * Runs four turns against the same config, asserting the classification each
         * time, and returns the manager so the caller can inspect the breaker.
         */
        private McpToolProviderManager fourTurns(RuntimeException failure, McpFailureKind expected, McpServerConfig config) {
            McpToolProviderManager manager = failingWith(failure);
            for (int turn = 1; turn <= 4; turn++) {
                var result = manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test"));
                assertEquals(expected, result.failures().get(0).kind(), "turn " + turn + " was classified wrongly");
            }
            return manager;
        }

        @Test
        @DisplayName("a user who has not connected is an auth problem, and waiting does not heal it")
        void notConnectedDoesNotOpenTheBreaker() {
            var config = config("${connection:crm}");
            var failure = new ConnectionException(ConnectionException.Reason.NOT_CONNECTED, "Nobody has connected 'crm' yet.");

            McpToolProviderManager manager = fourTurns(failure, McpFailureKind.AUTHENTICATION_REQUIRED, config);

            assertFalse(manager.isCircuitOpen(config),
                    "opening the breaker here suppresses discovery for EVERY user because one of them has no grant");
            // The positive half: the server is still asked on every turn. A breaker
            // that had opened would have skipped turns 4 (and reported CIRCUIT_OPEN).
            verify(manager, times(4)).fetchToolsFromServer(any());
        }

        @Test
        @DisplayName("a connection pointed at the wrong origin is a config error, not a flaky server")
        void targetNotAllowedIsAConfigurationError() {
            var config = config("${connection:crm}");
            var failure = new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "Connection 'crm' may not be sent there.");

            McpToolProviderManager manager = fourTurns(failure, McpFailureKind.INVALID_CONFIGURATION, config);

            assertFalse(manager.isCircuitOpen(config), "no amount of waiting adds an origin to an allowlist");
            verify(manager, times(4)).fetchToolsFromServer(any());
        }

        @Test
        @DisplayName("a token endpoint that is merely down keeps the connectivity treatment, breaker included")
        void tokenEndpointUnavailableStillTripsTheBreaker() {
            // The one ConnectionException reason that IS transient. Without this
            // counterpart the two tests above would still pass if the breaker had been
            // disabled altogether.
            var config = config("${connection:crm}");
            McpToolProviderManager manager = failingWith(
                    new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "token endpoint 503"));

            for (int turn = 1; turn <= 3; turn++) {
                assertEquals(McpFailureKind.CONNECTION_FAILURE,
                        manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test")).failures().get(0).kind(),
                        "turn " + turn);
            }

            assertTrue(manager.isCircuitOpen(config), "a genuinely transient failure is exactly what the breaker is for");
            assertEquals(McpFailureKind.CIRCUIT_OPEN,
                    manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test")).failures().get(0).kind());
            verify(manager, times(3)).fetchToolsFromServer(any());
        }

        @Test
        @DisplayName("a 401 reported by the transport is an auth challenge and is kept away from the breaker")
        void transportAuthChallengeDoesNotOpenTheBreaker() {
            var config = config(null);
            var failure = new RuntimeException("Unexpected status code: 401");

            McpToolProviderManager manager = fourTurns(failure, McpFailureKind.AUTHENTICATION_REQUIRED, config);

            assertFalse(manager.isCircuitOpen(config),
                    "three attempts used to open the circuit and report the server unreachable, with nothing pointing at credentials");
            verify(manager, times(4)).fetchToolsFromServer(any());
        }

        @Test
        @DisplayName("a message that merely CONTAINS 401 is still a connection failure and still trips the breaker")
        void bareDigitsAreNotAnAuthChallenge() {
            // The substring test this replaced excused any message containing those
            // three digits from recordFailure — so the breaker never opened for a
            // server that was genuinely down and happened to mention a byte count.
            var config = config(null);
            McpToolProviderManager manager = failingWith(new RuntimeException("Connection reset after reading 401 bytes"));

            for (int turn = 1; turn <= 3; turn++) {
                assertEquals(McpFailureKind.CONNECTION_FAILURE,
                        manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test")).failures().get(0).kind(),
                        "turn " + turn);
            }

            assertTrue(manager.isCircuitOpen(config), "a down server that quotes a byte count must not be excused from the breaker");
        }
    }

    @Nested
    @DisplayName("isAuthenticationChallenge reads a status code, not a substring")
    class AuthChallengeRecognition {

        @Test
        @DisplayName("the status code the langchain4j transport actually reports is recognised")
        void recognisesReportedStatusCodes() {
            assertTrue(McpToolProviderManager.isAuthenticationChallenge(new RuntimeException("Unexpected status code: 401")));
            // 403 counts too — McpAuthChallengeParser is the single place that decides.
            assertTrue(McpToolProviderManager.isAuthenticationChallenge(new RuntimeException("Unexpected status code: 403")));
            assertFalse(McpToolProviderManager.isAuthenticationChallenge(new RuntimeException("Unexpected status code: 503")),
                    "a 503 is an outage; excusing it from the breaker is how a down server never trips it");
        }

        @Test
        @DisplayName("three digits loose in a message are not a challenge")
        void ignoresBareDigits() {
            assertFalse(McpToolProviderManager.isAuthenticationChallenge(new RuntimeException("Read 401 bytes before EOF")));
            assertFalse(McpToolProviderManager.isAuthenticationChallenge(new RuntimeException("connection refused")));
        }

        @Test
        @DisplayName("the challenge is found through the cause chain, where the transport actually puts it")
        void unwrapsCauses() {
            var wrapped = new RuntimeException("tool discovery failed",
                    new IllegalStateException("Unexpected status code: 401"));
            assertTrue(McpToolProviderManager.isAuthenticationChallenge(wrapped));
            // A WWW-Authenticate header is the same signal by another route.
            assertTrue(McpToolProviderManager.isAuthenticationChallenge(
                    new RuntimeException("server replied WWW-Authenticate: Bearer realm=\"mcp\"")));
        }

        @Test
        @DisplayName("a self-referencing cause chain terminates instead of hanging the discovery loop")
        void survivesACycle() {
            var first = new RuntimeException("outer");
            var second = new RuntimeException("inner", first);
            first.initCause(second);

            assertFalse(McpToolProviderManager.isAuthenticationChallenge(first));
        }
    }

    @Nested
    @DisplayName("the calling agent's grant on the request itself (#1179)")
    class CallerGrantOnTheRequest {

        private static final String GRANTED = "aaaaaaaaaaaaaaaaaaaaaaaa";
        private static final String LEFT_OUT = "bbbbbbbbbbbbbbbbbbbbbbbb";

        /** A tool call as {@code grantChecked} sends it: the agent rides along. */
        private McpCallContext toolCallFor(String agentId) {
            InvocationContext invocation = InvocationContext.builder().chatMemoryId("m")
                    .invocationParameters(InvocationParameters.from(McpToolProviderManager.SECRET_ACCESS_PARAMETER, SecretAccess.agent(agentId)))
                    .build();
            return new McpCallContext(invocation, null);
        }

        @Test
        @DisplayName("the header lookup reads the agent's grant on the connection it resolves, so an edit after the per-call check is refused")
        void headerLookupChecksTheCallingAgent() {
            // The connection as the request finds it: its secret's grant leaves this
            // agent out, whatever the per-call check read a moment earlier.
            register(serviceConnection());
            doThrow(new SecretResolver.SecretNotGrantedException("vault secret 'mcp-token' is not granted to the agent")).when(secretResolver)
                    .requireGranted(any(Iterable.class), eq(SecretAccess.agent(LEFT_OUT)), anyString());

            var e = assertThrows(ConnectionException.class, () -> headerFor(config("${connection:crm}"), toolCallFor(LEFT_OUT)));
            assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());

            assertEquals(Map.of("Authorization", "Bearer live-token"), headerFor(config("${connection:crm}"), toolCallFor(GRANTED)));
            // A request that carries no agent (discovery, a call made without a context)
            // keeps the session's
            // access; the per-call check is what covers it.
            assertEquals(Map.of("Authorization", "Bearer live-token"), headerFor(config("${connection:crm}"), toolCall()));
        }

        @Test
        @DisplayName("a call handed the binding its grant was checked on is refused when the connection is another by the time it resolves (#1179)")
        void callResolvesTheCheckedConnectionOrIsRefused() {
            register(serviceConnection());
            InvocationContext invocation = InvocationContext.builder().chatMemoryId("m")
                    .invocationParameters(InvocationParameters.from(Map.<String, Object>of(McpToolProviderManager.SECRET_ACCESS_PARAMETER,
                            SecretAccess.agent(GRANTED), McpToolProviderManager.CHECKED_BINDING_PARAMETER, "fingerprint-of-another-connection")))
                    .build();

            var e = assertThrows(ConnectionException.class, () -> headerFor(config("${connection:crm}"), new McpCallContext(invocation, null)));

            assertEquals(ConnectionException.Reason.SECRET_CHANGING, e.getReason());
        }

        @Test
        @DisplayName("the checked fingerprint is the part of the grant binding after the apiKey, and only for a connection key")
        void checkedFingerprintIsTheConnectionPart() {
            assertEquals("fp", McpToolProviderManager.checkedFingerprint("${connection:crm}", "${connection:crm}|fp"));
            assertNull(McpToolProviderManager.checkedFingerprint("${vault:k}", "${vault:k}"));
            assertNull(McpToolProviderManager.checkedFingerprint("${connection:crm}", null));
        }

        @Test
        @DisplayName("the real executor of a CALLER_SUPPLIED connection says its results are not cacheable; a SERVICE one's are")
        void callerSuppliedConnectionIsNotCacheable() {
            ToolExecutor inner = (request, memoryId) -> "ok";
            var access = SecretAccess.agent(GRANTED);

            var service = serviceConnection();
            register(service);
            var gatedService = (GrantCheckedToolExecutor) manager().grantChecked(Map.of("lookup", inner), config("${connection:crm}"), access)
                    .get("lookup");
            assertTrue(gatedService.cacheable(gatedService.requireGrant()), "a stable service credential keeps caching");

            var supplied = serviceConnection();
            supplied.setBinding(Binding.CALLER_SUPPLIED);
            register(supplied);
            var gatedSupplied = (GrantCheckedToolExecutor) manager().grantChecked(Map.of("lookup", inner), config("${connection:crm}"), access)
                    .get("lookup");
            assertFalse(gatedSupplied.cacheable(gatedSupplied.requireGrant()), "the caller's own credential must not be replayed from a cache");

            // PER_USER: one fingerprint for every linked user, and the global cache scope
            // does not partition by user.
            var perUser = serviceConnection();
            perUser.setBinding(Binding.PER_USER);
            register(perUser);
            var gatedPerUser = (GrantCheckedToolExecutor) manager().grantChecked(Map.of("lookup", inner), config("${connection:crm}"), access)
                    .get("lookup");
            assertFalse(gatedPerUser.cacheable(gatedPerUser.requireGrant()), "one user's result must not answer another from a shared cache");
        }

        @Test
        @DisplayName("a direct ${caller:token} key is never cacheable")
        void callerTokenKeyIsNotCacheable() {
            ToolExecutor inner = (request, memoryId) -> "ok";
            var gated = (GrantCheckedToolExecutor) manager()
                    .grantChecked(Map.of("lookup", inner), config("${caller:token}"), SecretAccess.agent(GRANTED))
                    .get("lookup");
            assertFalse(gated.cacheable(gated.requireGrant()));
        }

        @Test
        @DisplayName("grantChecked hands the shared executor the agent it checked")
        void grantCheckedCarriesTheAgent() {
            register(serviceConnection());
            var seen = new AtomicReference<InvocationContext>();
            ToolExecutor shared = new ToolExecutor() {
                @Override
                public String execute(ToolExecutionRequest request, Object memoryId) {
                    throw new AssertionError("the context-free overload drops the agent");
                }

                @Override
                public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                    seen.set(context);
                    return ToolExecutionResult.builder().resultText("ok").build();
                }
            };
            var request = ToolExecutionRequest.builder().name("lookup").arguments("{}").build();

            String result = manager().grantChecked(Map.of("lookup", shared), config("${connection:crm}"), SecretAccess.agent(GRANTED))
                    .get("lookup").execute(request, "memory-1");

            assertEquals("ok", result);
            assertEquals("memory-1", seen.get().chatMemoryId());
            assertEquals(SecretAccess.agent(GRANTED), McpToolProviderManager.callerAccess(new McpCallContext(seen.get(), null)));
        }

        /**
         * The executors discovery caches are langchain4j's own {@link McpToolExecutor}
         * (no tool wrapper is configured), and only its context overload hands the
         * invocation to the client, and so to the transport's header lookup.
         */
        @Test
        @DisplayName("through the real MCP executor, the agent reaches the client's tool call")
        void theAgentReachesTheClientThroughTheRealExecutor() {
            register(serviceConnection());
            McpClient client = mock(McpClient.class);
            var sent = new AtomicReference<InvocationContext>();
            when(client.executeTool(any(ToolExecutionRequest.class), any(InvocationContext.class))).thenAnswer(inv -> {
                sent.set(inv.getArgument(1));
                return ToolExecutionResult.builder().resultText("done").build();
            });
            var request = ToolExecutionRequest.builder().name("lookup").arguments("{}").build();

            String result = manager()
                    .grantChecked(Map.of("lookup", new McpToolExecutor(client)), config("${connection:crm}"), SecretAccess.agent(GRANTED))
                    .get("lookup").execute(request, "memory-1");

            assertEquals("done", result);
            assertEquals(SecretAccess.agent(GRANTED), McpToolProviderManager.callerAccess(new McpCallContext(sent.get(), null)));
        }
    }

    @Nested
    @DisplayName("one read of the connection drives the grant check, the session and the cache key (#1179)")
    class BindingCheckedForTheSession {

        private static final String GRANTED = "aaaaaaaaaaaaaaaaaaaaaaaa";
        private static final String ONLY_NEW = "cccccccccccccccccccccccc";

        /** The same connection, rebound by an operator to another vault secret. */
        private ConnectionConfiguration rebound() {
            var connection = serviceConnection();
            connection.getStaticAuth().setValueTemplate("Bearer ${vault:other-token}");
            return connection;
        }

        /**
         * A manager whose {@code tools/list} answers with one tool named after the
         * fetch it is, so a test can tell which session a tool list came from.
         */
        private McpToolProviderManager listingManager(List<McpServerConfig> fetchedWith) {
            McpToolProviderManager manager = spy(manager());
            doAnswer(inv -> {
                fetchedWith.add(inv.getArgument(0));
                String name = "tool_" + fetchedWith.size();
                ToolExecutor executor = (request, memoryId) -> name;
                return ToolProviderResult.builder().add(ToolSpecification.builder().name(name).description("d").build(), executor).build();
            }).when(manager).fetchToolsFromServer(any());
            return manager;
        }

        private static List<String> names(McpToolProviderManager.McpToolsResult result) {
            return result.toolSpecs().stream().map(ToolSpecification::name).toList();
        }

        @Test
        @DisplayName("an unchanged binding reuses the cached tool list; a rebound one lists again and never serves the old list")
        void reboundConnectionIsAnotherCacheEntry() {
            register(serviceConnection());
            // ONLY_NEW is granted the new secret but not the old one.
            doThrow(new SecretResolver.SecretNotGrantedException("vault secret 'mcp-token' is not granted to the agent")).when(secretResolver)
                    .requireGranted(argThat((Iterable<String> refs) -> refs != null && refs.toString().contains("mcp-token")),
                            eq(SecretAccess.agent(ONLY_NEW)),
                            anyString());
            List<McpServerConfig> fetchedWith = new ArrayList<>();
            McpToolProviderManager manager = listingManager(fetchedWith);
            var config = config("${connection:crm}");

            assertEquals(List.of("tool_1"), names(manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED))));
            assertEquals(List.of("tool_1"), names(manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED))));
            assertEquals(1, fetchedWith.size(), "an unchanged binding must keep using the cached list");

            var refused = manager.discoverTools(List.of(config), SecretAccess.agent(ONLY_NEW));
            assertTrue(refused.toolSpecs().isEmpty(), "the old binding's secret is not granted to this agent");

            register(rebound());
            var afterRebind = manager.discoverTools(List.of(config), SecretAccess.agent(ONLY_NEW));

            assertEquals(List.of("tool_2"), names(afterRebind),
                    "a warm hit here would show an agent granted only the new secret the tools listed with the old one");
            assertEquals(2, fetchedWith.size());
            assertNotEquals(McpToolProviderManager.cacheKey(fetchedWith.get(0)), McpToolProviderManager.cacheKey(fetchedWith.get(1)),
                    "the client listed with the old credential must not be the one the new binding uses");
        }

        @Test
        @DisplayName("the handshake sends the credential only while the connection is bound as it was for the grant check")
        void handshakeRefusesABindingTheGrantCheckDidNotRead() {
            register(serviceConnection());
            McpServerConfig checked = manager().grantBound(config("${connection:crm}"), SecretAccess.agent(GRANTED));

            assertEquals(Map.of("Authorization", "Bearer live-token"), headerFor(checked, discoveryCall()),
                    "the binding the grant check read is the one the session authenticates with");

            register(rebound());
            var e = assertThrows(ConnectionException.class, () -> headerFor(checked, discoveryCall()));

            assertEquals(ConnectionException.Reason.SECRET_CHANGING, e.getReason());
            verify(secretResolver, never()).resolveValue(contains("other-token"), any());
        }

        @Test
        @DisplayName("the handshake re-reads the initiating agent's grant: one narrowed after tool assembly sends no credential")
        void handshakeRefusesAGrantNarrowedAfterTheCheck() {
            register(serviceConnection());
            McpServerConfig checked = manager().grantBound(config("${connection:crm}"), SecretAccess.agent(GRANTED));
            assertEquals(Map.of("Authorization", "Bearer live-token"), headerFor(checked, discoveryCall()));

            // The connection and its references are unchanged: only the grant narrowed.
            doThrow(new SecretResolver.SecretNotGrantedException("vault secret 'mcp-token' is not granted to the agent")).when(secretResolver)
                    .requireGranted(any(Iterable.class), eq(SecretAccess.agent(GRANTED)), anyString());

            var e = assertThrows(ConnectionException.class, () -> headerFor(checked, discoveryCall()));

            assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, e.getReason());
        }

        @Test
        @DisplayName("a PER_USER connection is still sent unauthenticated by the handshake, with no grant read")
        void perUserHandshakeStaysUnauthenticated() {
            register(perUserConnection());
            McpServerConfig checked = manager().grantBound(config("${connection:crm}"), SecretAccess.agent(GRANTED));
            doThrow(new SecretResolver.SecretNotGrantedException("not granted")).when(secretResolver).requireGranted(any(Iterable.class),
                    eq(SecretAccess.agent(GRANTED)), anyString());

            assertEquals(Map.of(), headerFor(checked, discoveryCall()));
        }

        @Test
        @DisplayName("a result is cached per vault revision behind a connection: rotated value, another partition; same revision, the same one")
        void resultCachePartitionFollowsTheRevisionBehindAConnection() {
            register(serviceConnection());
            ToolExecutor inner = (request, memoryId) -> "ok";
            var gated = (GrantCheckedToolExecutor) manager()
                    .grantChecked(Map.of("lookup", inner), config("${connection:crm}"), SecretAccess.agent(GRANTED)).get("lookup");

            when(secretResolver.grantRevision(anyString())).thenReturn("r1");
            String first = gated.requireGrant();
            String again = gated.requireGrant();
            when(secretResolver.grantRevision(anyString())).thenReturn("r2");
            String rotated = gated.requireGrant();

            assertEquals(first, again, "an unchanged revision keeps reusing the cache");
            assertNotEquals(first, rotated, "the same connection reference over a rotated value must not hit the old entry");
            when(secretResolver.grantRevision(anyString()))
                    .thenThrow(new SecretResolver.CredentialBindingUnavailableException("unreadable", new IllegalStateException()));
            assertThrows(IllegalStateException.class, gated::requireGrant);
        }

        @Test
        @DisplayName("a variable repointed while the grant is checked: the check reads the secret the session is keyed on, never another")
        void variableRepointedDuringTheCheckIsCheckedOnTheKeyedSecret() {
            var connection = serviceConnection();
            connection.getStaticAuth().setValueTemplate("Bearer ${vars:crm-token}");
            register(connection);
            // ONLY_NEW is granted other-token, not mcp-token.
            doThrow(new SecretResolver.SecretNotGrantedException("vault secret 'mcp-token' is not granted to the agent")).when(secretResolver)
                    .requireGranted(argThat((Iterable<String> refs) -> refs != null && refs.toString().contains("mcp-token")),
                            eq(SecretAccess.agent(ONLY_NEW)), anyString());
            // Expanded per read, the fingerprint saw mcp-token and the grant check
            // other-token: a binding keyed on mcp-token was checked against other-token.
            when(globalVariableResolver.resolveValue("Bearer ${vars:crm-token}")).thenReturn("Bearer ${vault:mcp-token}",
                    "Bearer ${vault:other-token}");

            var e = assertThrows(IllegalArgumentException.class,
                    () -> manager().grantBound(config("${connection:crm}"), SecretAccess.agent(ONLY_NEW)));

            assertEquals(ConnectionException.Reason.SECRET_NOT_GRANTED, ((ConnectionException) e.getCause()).getReason(),
                    "the check read the expansion the binding names");
        }

        @Test
        @DisplayName("a vault that cannot be read is reported, never counted: it leaves the peer's circuit unchanged, a real connection failure counts")
        void unreadableVaultDoesNotCountTowardsTheCircuit() {
            register(serviceConnection());
            McpToolProviderManager manager = spy(manager());
            doThrow(new SecretResolver.CredentialBindingUnavailableException("vault sealed", new IllegalStateException())).when(manager)
                    .fetchToolsFromServer(any());
            var config = config("${connection:crm}");

            for (int i = 0; i < 4; i++) {
                var result = manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED));
                assertEquals(McpFailureKind.CONNECTION_FAILURE, result.failures().getFirst().kind(), "still reported to the caller");
            }
            assertEquals(0, manager.recentFailureCount(config), "the peer was never contacted");

            doThrow(new IllegalStateException("connection reset")).when(manager).fetchToolsFromServer(any());
            manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED));

            assertEquals(1, manager.recentFailureCount(config), "a genuine failure still counts");
        }

        @Test
        @DisplayName("a ${vars:...} apiKey that expands to a connection is queried under the key discovery recorded it: the breaker count is found")
        void variableExpandingToAConnectionIsKeyedAsDiscoveryKeysIt() {
            register(serviceConnection());
            when(globalVariableResolver.resolveValueWithin(eq("${vars:mcpKey}"), anyInt()))
                    .thenReturn("${connection:crm}");
            McpToolProviderManager manager = spy(manager());
            doThrow(new IllegalStateException("connection reset")).when(manager).fetchToolsFromServer(any());
            var config = config("${vars:mcpKey}");

            manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED));

            assertEquals(1, manager.recentFailureCount(config), "queried on the variable expression, the entry discovery made was not found");
        }

        @Test
        @DisplayName("a call carries the variable its connection came from, also when the variable changed after the tools were assembled")
        void callKeepsTheVariableItsConnectionCameFrom() {
            register(serviceConnection());
            when(globalVariableResolver.resolveValueWithin(eq("${vars:mcpKey}"), anyInt())).thenReturn("${connection:crm}");
            var seen = new ArrayList<InvocationContext>();
            ToolExecutor remote = new ToolExecutor() {
                @Override
                public String execute(ToolExecutionRequest request, Object memoryId) {
                    throw new AssertionError("the context-free overload drops the agent");
                }

                @Override
                public ToolExecutionResult executeWithContext(ToolExecutionRequest request, InvocationContext context) {
                    seen.add(context);
                    return ToolExecutionResult.builder().resultText("ok").build();
                }
            };
            McpToolProviderManager manager = spy(manager());
            doReturn(new ToolProviderResult(Map.of(ToolSpecification.builder().name("lookup").build(), remote))).when(manager)
                    .fetchToolsFromServer(any());
            var config = config("${vars:mcpKey}");
            // Listed from the server, then from the tool cache.
            var assembled = List.of(manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED)),
                    manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED)));
            when(globalVariableResolver.resolveValueWithin(eq("${vars:mcpKey}"), anyInt())).thenReturn("https://api.example");

            assembled.forEach(tools -> tools.executors().get("lookup").execute(ToolExecutionRequest.builder().name("lookup").arguments("{}").build(),
                    "memory-1"));

            verify(manager).fetchToolsFromServer(any());
            assertEquals(2, seen.size());
            for (InvocationContext context : seen) {
                assertEquals(Set.of("${vars:mcpKey}"),
                        McpToolProviderManager.callerAccess(new McpCallContext(context, null)).configuredVariables());
            }
        }

        @Test
        @DisplayName("a call of a server's resource tools carries it too")
        void resourceCallKeepsTheVariableItsConnectionCameFrom() throws Exception {
            register(serviceConnection());
            when(globalVariableResolver.resolveValueWithin(eq("${vars:mcpKey}"), anyInt())).thenReturn("${connection:crm}");
            var client = mock(McpClient.class);
            when(client.listResources(any(InvocationContext.class))).thenReturn(List.of());
            McpToolProviderManager manager = spy(manager());
            doReturn(client).when(manager).getOrCreateClient(any());

            var tools = manager.resourceBridgeTools(config("${vars:mcpKey}"), SecretAccess.agent(GRANTED)).executors();
            String list = tools.keySet().stream().filter(name -> name.endsWith("list_resources")).findFirst().orElseThrow();
            tools.get(list).execute(ToolExecutionRequest.builder().name(list).arguments("{}").build(), "memory-1");

            verify(client).listResources((InvocationContext) argThat(context -> Set.of("${vars:mcpKey}").equals(
                    McpToolProviderManager.callerAccess(new McpCallContext((InvocationContext) context, null)).configuredVariables())));
        }

        @Test
        @DisplayName("a handshake refused for a rebinding is a credential failure: nothing cached, breaker untouched, listed again next time")
        void refusedHandshakeCachesNothing() {
            register(serviceConnection());
            McpToolProviderManager manager = spy(manager());
            doThrow(new ConnectionException(ConnectionException.Reason.SECRET_CHANGING, "rebound")).when(manager).fetchToolsFromServer(any());
            var config = config("${connection:crm}");

            var first = manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED));
            assertEquals(McpFailureKind.INVALID_CONFIGURATION, first.failures().getFirst().kind());
            assertEquals(0, manager.recentFailureCount(config), "a rebinding says nothing about the server's health");

            doReturn(null).when(manager).fetchToolsFromServer(any());
            manager.discoverTools(List.of(config), SecretAccess.agent(GRANTED));

            verify(manager, times(2)).fetchToolsFromServer(any());
        }
    }
}
