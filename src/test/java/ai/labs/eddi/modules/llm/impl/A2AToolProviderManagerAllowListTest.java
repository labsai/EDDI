/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.httpclient.OutboundTargetPolicy;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.secrets.SecretAccess;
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
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

/**
 * {@code eddi.security.ssrf-protection.allowed-hosts} admits an internal A2A
 * peer with protection on — through the real outbound facade, whose own SSRF
 * check and connected-peer check would otherwise refuse the loopback address —
 * and lifts nothing else.
 */
@DisplayName("A2AToolProviderManager — SSRF allow-list")
class A2AToolProviderManagerAllowListTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private A2AToolProviderManager manager;

    @BeforeEach
    void setUp() {
        var globals = mock(GlobalVariableResolver.class);
        var secrets = mock(SecretResolver.class);
        doReturn("k").when(globals).resolveValue(anyString());
        doReturn("k").when(secrets).resolveValue(anyString(), any());
        manager = new A2AToolProviderManager(globals, secrets, true);
    }

    @AfterEach
    void tearDown() {
        manager.shutdown();
    }

    private void allow(String allowedHosts) {
        manager.outboundTargetPolicy = new OutboundTargetPolicy(true, null, InetAddress::getAllByName,
                OutboundTargetPolicy.parseAllowedHosts(allowedHosts));
    }

    @Nested
    @DisplayName("against a peer on loopback")
    class OverHttp {

        private HttpServer server;
        private final List<String> requests = new CopyOnWriteArrayList<>();

        @BeforeEach
        void startPeer() throws IOException {
            Map<String, Object> card = fixture("card-eddi-6.5");
            Map<String, Object> result = fixture("legacy-eddi-6.5");
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                String path = exchange.getRequestURI().getPath();
                requests.add(exchange.getRequestMethod() + " " + path);
                if ("GET".equals(exchange.getRequestMethod())) {
                    serve(exchange, path.endsWith("/agent.json") ? 200 : 404, path.endsWith("/agent.json") ? card : Map.of());
                    return;
                }
                var request = MAPPER.readValue(exchange.getRequestBody().readAllBytes(), Map.class);
                serve(exchange, 200, Map.of("jsonrpc", "2.0", "id", request.get("id"), "result", result));
            });
            server.start();
        }

        @AfterEach
        void stopPeer() {
            server.stop(0);
        }

        private int port() {
            return server.getAddress().getPort();
        }

        private A2AToolProviderManager.A2AToolsResult discover() {
            var config = new A2AAgentConfig();
            config.setUrl("http://127.0.0.1:" + port() + "/a2a");
            config.setName("peer");
            config.setTimeoutMs(5000L);
            return manager.discoverTools(List.of(config), SecretAccess.agent("agent-1"));
        }

        @Test
        @DisplayName("a listed host:port is discovered and called with protection on")
        void listedPeerIsReachable() throws Exception {
            allow("127.0.0.1:" + port());

            var tools = discover();

            assertEquals(1, tools.toolSpecs().size(), "the listed peer's skill must be discovered: " + requests);
            String name = tools.toolSpecs().getFirst().name();
            String answer = tools.executors().get(name)
                    .execute(ToolExecutionRequest.builder().name(name).arguments("{\"message\":\"hi\"}").build(), null);
            assertEquals("hello back", answer);
            assertTrue(requests.contains("POST /a2a"), requests.toString());
        }

        @Test
        @DisplayName("an unlisted loopback peer is refused before any request is sent")
        void unlistedPeerIsRefused() {
            allow("10.0.0.5:" + port());

            var tools = discover();

            assertTrue(tools.toolSpecs().isEmpty(), "an unlisted private peer must contribute no tools");
            assertTrue(requests.isEmpty(), "nothing may reach an unlisted private peer: " + requests);
        }

        @Test
        @DisplayName("a host:port entry does not admit the same host on another port")
        void otherPortIsRefused() {
            allow("127.0.0.1:" + (port() == 65535 ? 65534 : port() + 1));

            var tools = discover();

            assertTrue(tools.toolSpecs().isEmpty(), "the entry names another port");
            assertTrue(requests.isEmpty(), requests.toString());
        }
    }

    @Nested
    @DisplayName("validatePeerUrl")
    class Validation {

        @Test
        @DisplayName("the cloud metadata service is refused even when it is listed")
        void metadataRefusedEvenWhenListed() {
            allow("169.254.169.254,169.254.169.254:80,metadata.google.internal");
            assertThrows(IllegalArgumentException.class, () -> manager.validatePeerUrl("http://169.254.169.254/latest/meta-data/"));
            assertThrows(IllegalArgumentException.class, () -> manager.validatePeerUrl("http://metadata.google.internal/a2a"));
        }

        @Test
        @DisplayName("a listed host is still held to http(s)")
        void listedHostStillNeedsHttp() {
            allow("10.0.0.5:8080");
            assertThrows(IllegalArgumentException.class, () -> manager.validatePeerUrl("ftp://10.0.0.5:8080/a2a"));
        }

        @Test
        @DisplayName("a listed private host passes; an unlisted one does not")
        void listedPassesUnlistedRefused() {
            allow("10.0.0.5:8080");
            manager.validatePeerUrl("http://10.0.0.5:8080/a2a");
            assertThrows(IllegalArgumentException.class, () -> manager.validatePeerUrl("http://10.0.0.6:8080/a2a"));
        }

        @Test
        @DisplayName("without an injected policy the allow-list is empty")
        void noPolicyMeansNoAllowList() {
            assertThrows(IllegalArgumentException.class, () -> manager.validatePeerUrl("http://10.0.0.5:8080/a2a"));
        }
    }

    /**
     * The policy each request is sent under — what the facade enforces on the URL
     * and on the address the connection reaches. Only a listed peer may go out
     * under {@code METADATA_ONLY} with protection on; every other one stays
     * {@code STRICT}, so the facade's connected-peer check still guards it.
     */
    @Nested
    @DisplayName("the request's facade policy")
    class FacadePolicy {

        private OutboundRequest request(A2AToolProviderManager target, String url) {
            var config = new A2AAgentConfig();
            config.setTimeoutMs(5000L);
            return target.a2aRequest(url, config).method("GET").build();
        }

        @Test
        @DisplayName("a listed host:port goes out under METADATA_ONLY, never following a redirect")
        void listedIsMetadataOnly() {
            allow("10.0.0.5:8080");
            var request = request(manager, "http://10.0.0.5:8080/a2a");
            assertEquals(SsrfPolicy.METADATA_ONLY, request.ssrfOverride());
            assertEquals(RedirectPolicy.NEVER, request.redirectOverride());
        }

        @Test
        @DisplayName("an unlisted host, or a listed host on another port, stays STRICT")
        void unlistedIsStrict() {
            allow("10.0.0.5:8080");
            assertEquals(SsrfPolicy.STRICT, request(manager, "http://10.0.0.6:8080/a2a").ssrfOverride());
            assertEquals(SsrfPolicy.STRICT, request(manager, "http://10.0.0.5:9090/a2a").ssrfOverride());
            assertEquals(RedirectPolicy.NEVER, request(manager, "http://10.0.0.6:8080/a2a").redirectOverride());
        }

        @Test
        @DisplayName("without an injected policy every request stays STRICT")
        void noPolicyIsStrict() {
            assertEquals(SsrfPolicy.STRICT, request(manager, "http://10.0.0.5:8080/a2a").ssrfOverride());
        }

        @Test
        @DisplayName("with protection off every request goes out under METADATA_ONLY, as before")
        void protectionOffIsMetadataOnly() {
            var unprotected = new A2AToolProviderManager(mock(GlobalVariableResolver.class), mock(SecretResolver.class), false);
            var request = request(unprotected, "http://10.0.0.6:8080/a2a");
            assertEquals(SsrfPolicy.METADATA_ONLY, request.ssrfOverride());
            assertEquals(RedirectPolicy.NEVER, request.redirectOverride());
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> fixture(String key) throws IOException {
        try (InputStream in = A2AToolProviderManagerAllowListTest.class.getResourceAsStream("/tests/a2a/client-responses.json")) {
            return (Map<String, Object>) MAPPER.readValue(in, Map.class).get(key);
        }
    }

    private static void serve(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
