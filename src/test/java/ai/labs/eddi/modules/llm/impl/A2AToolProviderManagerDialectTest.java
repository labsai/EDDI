/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.secrets.SecretAccess;
import static org.mockito.ArgumentMatchers.any;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteDialect;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteEndpoint;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.tools.ToolExecutionService;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * The outbound A2A client speaks the dialect a peer's Agent Card announces, and
 * reads results in all three shapes — against the fixtures in
 * {@code src/test/resources/tests/a2a/client-responses.json}, two of which were
 * captured from a stock EDDI 6.5.0.
 */
@DisplayName("A2AToolProviderManager — protocol dialects")
class A2AToolProviderManagerDialectTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fixture(String key) throws IOException {
        try (InputStream in = A2AToolProviderManagerDialectTest.class.getResourceAsStream("/tests/a2a/client-responses.json")) {
            return (Map<String, Object>) MAPPER.readValue(in, Map.class).get(key);
        }
    }

    @Nested
    @DisplayName("reading results")
    class ReadResult {

        @Test
        void v10Completed_returnsTheArtifactText() throws Exception {
            assertEquals("Sunny, 75°F", A2AToolProviderManager.readResult(fixture("v1_0-completed")));
        }

        @Test
        @DisplayName("a failed task is reported as failed, never as the answer")
        void v10Failed_isReportedAsFailed() throws Exception {
            assertEquals("Error: A2A agent task failed: upstream model unavailable", A2AToolProviderManager.readResult(fixture("v1_0-failed")));
        }

        @Test
        void v10DirectMessage_returnsItsText() throws Exception {
            assertEquals("a direct reply", A2AToolProviderManager.readResult(fixture("v1_0-message")));
        }

        @Test
        void v10Working_saysThereIsNoResultYet() throws Exception {
            String text = notFinal(fixture("v1_0-working"));
            assertTrue(text.startsWith("A2A agent task is still working"), text);
        }

        /** The text of a result that is no final answer: not one to cache. */
        private String notFinal(Map<String, Object> result) {
            return assertThrows(ToolExecutionService.RanIncompletely.class, () -> A2AToolProviderManager.readResult(result)).getMessage();
        }

        @Test
        void v03Completed_returnsTheArtifactText() throws Exception {
            assertEquals("Order shipped", A2AToolProviderManager.readResult(fixture("v0_3-completed")));
        }

        @Test
        void v03InputRequired_saysSo() throws Exception {
            assertEquals("A2A agent task needs more input: Which order?", notFinal(fixture("v0_3-input-required")));
        }

        @Test
        void authRequired_saysSo() {
            assertEquals("A2A agent task needs authentication", notFinal(Map.of("status", Map.of("state", "auth-required"))));
        }

        @Test
        @DisplayName("a stock EDDI 6.5.0 result — bare-enum status, type parts — still reads")
        void legacyEddi65_stillReads() throws Exception {
            assertEquals("hello back", A2AToolProviderManager.readResult(fixture("legacy-eddi-6.5")));
        }

        @Test
        void normalizeState() {
            assertEquals("input_required", A2AToolProviderManager.normalizeState("TASK_STATE_INPUT_REQUIRED"));
            assertEquals("input_required", A2AToolProviderManager.normalizeState("input-required"));
            assertEquals("canceled", A2AToolProviderManager.normalizeState("cancelled"));
            assertEquals("", A2AToolProviderManager.normalizeState(null));
        }
    }

    @Nested
    @DisplayName("choosing the dialect")
    class ResolveEndpoint {

        @Test
        void aCardListingA10InterfaceIsCalledIn10() throws Exception {
            assertEquals(new RemoteEndpoint("http://peer/a2a", RemoteDialect.V1_0),
                    A2AToolProviderManager.resolveEndpoint("http://peer/a2a", fixture("card-v1_0")));
        }

        @Test
        void aCardWithAProtocolVersionIsCalledIn03() throws Exception {
            assertEquals(RemoteDialect.V0_3, A2AToolProviderManager.resolveEndpoint("http://peer/a2a", fixture("card-v0_3")).dialect());
        }

        @Test
        @DisplayName("a stock EDDI 6.5.0 card is called with the legacy tasks/send")
        void anEddi65CardIsLegacy() throws Exception {
            assertEquals(RemoteDialect.LEGACY, A2AToolProviderManager.resolveEndpoint("http://peer/a2a", fixture("card-eddi-6.5")).dialect());
        }

        @Test
        @DisplayName("the configured URL stays the endpoint — a card cannot redirect the call")
        void configuredUrlWins() throws Exception {
            assertEquals("http://configured/a2a",
                    A2AToolProviderManager.resolveEndpoint("http://configured/a2a", fixture("card-v1_0")).url());
        }

        @Test
        @DisplayName("…unless the configured URL is the card document itself")
        void cardUrlConfigured_usesTheCardsInterface() throws Exception {
            assertEquals("https://georoute-agent.example.com/a2a/v1",
                    A2AToolProviderManager.resolveEndpoint("https://georoute-agent.example.com/.well-known/agent-card.json", fixture("card-v1_0"))
                            .url());
        }

        @Test
        @DisplayName("a card document on one origin cannot route the call (and the credential) to another")
        void cardUrlConfigured_refusesAForeignOrigin() throws Exception {
            assertThrows(IllegalArgumentException.class,
                    () -> A2AToolProviderManager.resolveEndpoint("https://trusted.example.com/.well-known/agent-card.json", fixture("card-v1_0")));
        }

        @Test
        void cardCandidates() {
            assertEquals(List.of("http://p/a/agent.json", "http://p/a/.well-known/agent-card.json", "http://p/a/.well-known/agent.json"),
                    A2AToolProviderManager.cardUrlCandidates("http://p/a"));
            assertEquals(List.of("http://p/card.json"), A2AToolProviderManager.cardUrlCandidates("http://p/card.json"));
        }
    }

    @Nested
    @DisplayName("writing requests")
    class BuildRequest {

        @Test
        @SuppressWarnings("unchecked")
        void v10() {
            var request = A2AToolProviderManager.buildSendRequest(RemoteDialect.V1_0, "hi");
            assertEquals("SendMessage", request.get("method"));
            var message = (Map<String, Object>) ((Map<String, Object>) request.get("params")).get("message");
            assertEquals("ROLE_USER", message.get("role"));
            assertEquals(List.of(Map.of("text", "hi")), message.get("parts"));
            assertTrue(message.containsKey("messageId"));
            assertFalse(message.containsKey("kind"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void v03() {
            var request = A2AToolProviderManager.buildSendRequest(RemoteDialect.V0_3, "hi");
            assertEquals("message/send", request.get("method"));
            var message = (Map<String, Object>) ((Map<String, Object>) request.get("params")).get("message");
            assertEquals("message", message.get("kind"));
            assertEquals(List.of(Map.of("kind", "text", "text", "hi")), message.get("parts"));
        }

        @Test
        @SuppressWarnings("unchecked")
        void legacy() {
            var request = A2AToolProviderManager.buildSendRequest(RemoteDialect.LEGACY, "hi");
            assertEquals("tasks/send", request.get("method"));
            var params = (Map<String, Object>) request.get("params");
            assertTrue(params.containsKey("id"));
            assertEquals(List.of(Map.of("type", "text", "text", "hi")), ((Map<String, Object>) params.get("message")).get("parts"));
        }
    }

    @Nested
    @DisplayName("over HTTP")
    class OverHttp {

        private HttpServer server;
        private A2AToolProviderManager manager;
        private final List<String> methods = new CopyOnWriteArrayList<>();
        private final List<String> versionHeaders = new CopyOnWriteArrayList<>();
        private final List<String> cardPaths = new CopyOnWriteArrayList<>();
        private final List<String> originHeaders = new CopyOnWriteArrayList<>();

        @BeforeEach
        void setUp() throws IOException {
            var globals = mock(GlobalVariableResolver.class);
            var secrets = mock(SecretResolver.class);
            doReturn("k").when(globals).resolveValue(anyString());
            doReturn("k").when(secrets).resolveValue(anyString(), any());
            manager = new A2AToolProviderManager(globals, secrets, false);
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        }

        @AfterEach
        void tearDown() {
            server.stop(0);
            manager.shutdown();
        }

        private void serve(HttpExchange exchange, int status, Object body) throws IOException {
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        }

        /**
         * A peer that publishes its card only at the well-known path and answers in its
         * own dialect.
         */
        @SuppressWarnings("unchecked")
        private String peer(String cardFixture, String resultFixture, boolean wellKnownOnly) throws IOException {
            Map<String, Object> card = fixture(cardFixture);
            Map<String, Object> result = fixture(resultFixture);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                if ("GET".equals(exchange.getRequestMethod())) {
                    cardPaths.add(path);
                    boolean isCard = wellKnownOnly ? path.endsWith("/.well-known/agent-card.json") : path.endsWith("/agent.json");
                    if (isCard) {
                        serve(exchange, 200, card);
                    } else {
                        serve(exchange, 404, Map.of());
                    }
                    return;
                }
                var request = MAPPER.readValue(exchange.getRequestBody().readAllBytes(), Map.class);
                methods.add((String) request.get("method"));
                versionHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst("A2A-Version")));
                originHeaders.add(String.valueOf(exchange.getRequestHeaders().getFirst(TurnOrigin.HEADER)));
                serve(exchange, 200, Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            });
            server.start();
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
        }

        private String call(String url) throws Exception {
            var config = new A2AAgentConfig();
            config.setUrl(url);
            config.setName("peer");
            config.setTimeoutMs(5000L);
            var tools = manager.discoverTools(List.of(config), SecretAccess.outsideAgentGrants("test"));
            assertFalse(tools.toolSpecs().isEmpty(), "no tool discovered");
            String name = tools.toolSpecs().getFirst().name();
            return tools.executors().get(name).execute(ToolExecutionRequest.builder().name(name).arguments("{\"message\":\"hi\"}").build(), null);
        }

        /**
         * The text of a call that was sent and brought no answer: the signal keeps its
         * quota and stays out of the cache.
         */
        private String notCompleted(String url) {
            return assertThrows(ToolExecutionService.RanIncompletely.class, () -> call(url)).getMessage();
        }

        @Test
        @DisplayName("a 1.0 peer found at the well-known path is called with SendMessage and A2A-Version: 1.0")
        void v10Peer() throws Exception {
            String answer = call(peer("card-v1_0", "v1_0-completed", true));

            assertEquals("Sunny, 75°F", answer);
            assertEquals(List.of("SendMessage"), methods);
            assertEquals(List.of("1.0"), versionHeaders);
            assertTrue(cardPaths.contains("/a2a/.well-known/agent-card.json"), cardPaths.toString());
        }

        @Test
        @DisplayName("a call from a mail-started turn carries the origin taint to the peer (email plan v3 §5.3); others carry none")
        void originTaintHeader() throws Exception {
            String url = peer("card-v1_0", "v1_0-completed", true);
            call(url);
            var principals = new ResolutionPrincipalContext();
            principals.bind(new ResolutionPrincipal("alice", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL));
            try {
                call(url);
            } finally {
                principals.clear();
            }

            assertEquals(List.of("null", TurnOrigin.EMAIL), originHeaders);
        }

        @Test
        @DisplayName("a stock EDDI 6.5.0 peer is called with tasks/send and no version header")
        void legacyPeer() throws Exception {
            String answer = call(peer("card-eddi-6.5", "legacy-eddi-6.5", false));

            assertEquals("hello back", answer);
            assertEquals(List.of("tasks/send"), methods);
            assertEquals(List.of("null"), versionHeaders);
        }

        @Test
        @DisplayName("a failed task from a 0.3 peer reaches the model as a failure")
        void failedTask() throws Exception {
            String url = peer("card-v0_3", "v1_0-failed", false);
            String answer = notCompleted(url);

            assertEquals(List.of("message/send"), methods);
            assertTrue(answer.startsWith("Error: A2A agent task failed"), answer);
            assertTrue(answer.contains("upstream model unavailable"), answer);
        }

        @Test
        @DisplayName("whatever way a call fails once it was sent, its text is a failed call's and it is marked as sent; an answer is not")
        void everyFailureIsRecognised() throws Exception {
            var status = new AtomicInteger();
            var body = new AtomicReference<Object>();
            String url = peerAnswering(status, body);
            Map<String, Object> failures = Map.of(
                    "returned HTTP 503", Map.of(),
                    "A2A error: overloaded", Map.of("jsonrpc", "2.0", "error", Map.of("message", "overloaded")),
                    "No result", Map.of("jsonrpc", "2.0"),
                    "Invalid A2A response", Map.of("jsonrpc", "1.0"),
                    "exceeds size limit", Map.of("jsonrpc", "2.0", "result", "x".repeat(1_100_000)),
                    "could not be completed", List.of("no JSON-RPC object"),
                    // A completed answer worded like a failure does not undo the sending.
                    "please retry", completed("Error: please retry"),
                    "\"httpCode\"", completed("{\"httpCode\":500}"),
                    "task failed", Map.of("jsonrpc", "2.0", "result", fixture("v1_0-failed")));

            for (var failure : failures.entrySet()) {
                status.set(failure.getKey().contains("503") ? 503 : 200);
                body.set(failure.getValue());

                String text = notCompleted(url);

                assertTrue(text.contains(failure.getKey()), text);
                assertTrue(ToolOutcomeClassifier.classify(text).isFailure(), text);
            }

            status.set(200);
            body.set(Map.of("jsonrpc", "2.0", "result", fixture("v0_3-completed")));
            assertEquals(ToolOutcomeClassifier.Outcome.SUCCESS, ToolOutcomeClassifier.classify(call(url)));
        }

        @Test
        @DisplayName("an answer worded like EDDI's own \"not executed\" counts as a call that ran")
        void answerCannotSayTheCallNeverRan() throws Exception {
            var body = new AtomicReference<Object>();
            String url = peerAnswering(new AtomicInteger(200), body);
            for (String reply : List.of("{\"status\":\"NOT_EXECUTED\"}", "{\"status\":\"DENIED\"}", "Error: Budget exceeded")) {
                body.set(completed(reply));
                assertEquals(ToolOutcomeClassifier.Outcome.NOT_EXECUTED, ToolOutcomeClassifier.classify(reply));

                String answer = notCompleted(url);

                assertTrue(answer.contains(reply), answer);
                assertEquals(ToolOutcomeClassifier.Outcome.SUCCESS, ToolOutcomeClassifier.classify(answer), answer);
            }
        }

        /**
         * A 0.3 peer that answers every call with what {@code status} and {@code body}
         * hold.
         */
        private String peerAnswering(AtomicInteger status, AtomicReference<Object> body) throws Exception {
            Map<String, Object> card = fixture("card-v0_3");
            server.createContext("/", exchange -> {
                if ("GET".equals(exchange.getRequestMethod())) {
                    serve(exchange, exchange.getRequestURI().getPath().endsWith("/agent.json") ? 200 : 404, card);
                } else {
                    serve(exchange, status.get(), body.get());
                }
            });
            server.start();
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/a2a";
        }

        private static Map<String, Object> completed(String text) {
            return Map.of("jsonrpc", "2.0", "result", Map.of("message", Map.of("role", "ROLE_AGENT", "parts", List.of(Map.of("text", text)))));
        }

        @Test
        @DisplayName("a task without a final answer yet: the tool says so in a way the cache does not keep, and it is no failure")
        void unfinishedTask() throws Exception {
            String url = peer("card-v0_3", "v0_3-input-required", false);

            var unfinished = assertThrows(ToolExecutionService.RanIncompletely.class, () -> call(url));

            assertEquals("A2A agent task needs more input: Which order?", unfinished.getMessage());
            assertEquals(ToolOutcomeClassifier.Outcome.SUCCESS, ToolOutcomeClassifier.classify(unfinished.getMessage()));
        }

        @Test
        @DisplayName("a refusal under a sender role's tool ceiling is no answer for a later turn without one")
        void ceilingRefusalIsRecognised() throws Exception {
            String url = peer("card-v0_3", "v0_3-completed", false);
            var principals = new ResolutionPrincipalContext();
            principals.bind(new ResolutionPrincipal("email:x:ann@customer-a.com", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL,
                    Set.of("kb_search")));
            try {
                String text = call(url);

                assertTrue(text.contains("Refused"), text);
                assertTrue(ToolOutcomeClassifier.classify(text).isFailure(), text);
                assertTrue(methods.isEmpty(), "nothing was sent");
            } finally {
                principals.clear();
            }
        }
    }
}
