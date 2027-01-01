/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.engine.attachments.ClearedFiles;
import ai.labs.eddi.engine.attachments.EgressGate;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.PeerBinding;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteDialect;
import ai.labs.eddi.modules.llm.impl.A2AToolProviderManager.RemoteEndpoint;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AAgentConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.A2AFilesConfig;
import ai.labs.eddi.secrets.SecretResolver;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The wire side of A2A outbound files: inline bytes in the peer's dialect,
 * never a URL; the pre-0.2 dialect refused; the per-peer byte cap only lowers
 * the operator bound; and the strict argument parser both sides share.
 */
class A2AOutboundFilesTest {

    private static final byte[] BYTES = "%PDF-1.7 body".getBytes(StandardCharsets.US_ASCII);
    private static final ObjectMapper JSON = new ObjectMapper();

    private static EgressGate.ClearedFile file() {
        return ClearedFiles.of("report.pdf", "application/pdf", BYTES);
    }

    @Nested
    @DisplayName("wire format")
    class Wire {

        @Test
        @DisplayName("A2A 1.0: a flat file part with raw bytes, file name and media type")
        @SuppressWarnings("unchecked")
        void v1() {
            Map<String, Object> request = A2AToolProviderManager.buildSendRequest(RemoteDialect.V1_0, "review this", List.of(file()));

            var parts = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) request.get("params")).get("message"))
                    .get("parts");
            assertEquals(2, parts.size());
            assertEquals("review this", parts.get(0).get("text"));
            Map<String, Object> filePart = parts.get(1);
            assertEquals(Base64.getEncoder().encodeToString(BYTES), filePart.get("raw"));
            assertEquals("report.pdf", filePart.get("filename"));
            assertEquals("application/pdf", filePart.get("mediaType"));
            assertEquals(Set.of("raw", "filename", "mediaType"), filePart.keySet(), "no url, ever");
        }

        @Test
        @DisplayName("A2A 0.3: a nested file part with inline bytes")
        @SuppressWarnings("unchecked")
        void v03() {
            Map<String, Object> request = A2AToolProviderManager.buildSendRequest(RemoteDialect.V0_3, "review this", List.of(file()));

            var parts = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) request.get("params")).get("message"))
                    .get("parts");
            Map<String, Object> filePart = parts.get(1);
            assertEquals("file", filePart.get("kind"));
            Map<String, Object> nested = (Map<String, Object>) filePart.get("file");
            assertEquals(Set.of("name", "mimeType", "bytes"), nested.keySet(), "no uri, ever");
            assertEquals(Base64.getEncoder().encodeToString(BYTES), nested.get("bytes"));
        }

        @Test
        @DisplayName("no URL or URI key appears anywhere in a request with files")
        void neverAUrl() throws Exception {
            for (RemoteDialect dialect : List.of(RemoteDialect.V1_0, RemoteDialect.V0_3)) {
                String json = JSON.writeValueAsString(A2AToolProviderManager.buildSendRequest(dialect, "x", List.of(file())));
                assertFalse(json.contains("\"url\"") || json.contains("\"uri\""), json);
            }
        }

        @Test
        @DisplayName("the pre-0.2 dialect carries no files")
        void legacyRefused() {
            assertThrows(IllegalArgumentException.class,
                    () -> A2AToolProviderManager.buildSendRequest(RemoteDialect.LEGACY, "x", List.of(file())));
            // and without files it is unchanged
            assertEquals("tasks/send", A2AToolProviderManager.buildSendRequest(RemoteDialect.LEGACY, "x", List.of()).get("method"));
        }

        @Test
        @DisplayName("a pre-0.2 peer is refused before anything is sent")
        void legacyNotSent() {
            var manager = new A2AToolProviderManager(mock(GlobalVariableResolver.class), mock(SecretResolver.class), false);
            var peer = new PeerBinding(new RemoteEndpoint("https://old.example.com/a2a", RemoteDialect.LEGACY), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager.executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertTrue(result.text().contains("pre-0.2"), result.text());
        }
    }

    @Nested
    @DisplayName("sending, with the HTTP facade mocked (no sockets)")
    class Sending {

        private final OutboundHttp http = mock(OutboundHttp.class);

        private A2AToolProviderManager manager() {
            return new A2AToolProviderManager(mock(GlobalVariableResolver.class), mock(SecretResolver.class), false, 1024, 32_768, 524_288L,
                    null, http);
        }

        private static OutboundResponse<byte[]> ok(String json) {
            return new OutboundResponse<>(200, "OK", Map.of(), URI.create("https://peer.example.com/a2a"), List.of(),
                    json.getBytes(StandardCharsets.UTF_8), false);
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> sentBody() throws Exception {
            ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
            verify(http).send(request.capture(), any());
            return JSON.readValue(new String(request.getValue().body().toBytes(), StandardCharsets.UTF_8), Map.class);
        }

        @SuppressWarnings("unchecked")
        private static List<Map<String, Object>> parts(Map<String, Object> body) {
            return (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) body.get("params")).get("message")).get("parts");
        }

        @Test
        @DisplayName("a file call posts inline parts, reads the reply and reports that it sent")
        void sendsFiles() throws Exception {
            when(http.send(any(), any())).thenReturn((OutboundResponse) ok(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"message\":{\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"reviewed\"}]}}}"));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "review", List.of(file()));

            assertTrue(result.sent());
            assertEquals("reviewed", result.text());
            List<Map<String, Object>> parts = parts(sentBody());
            assertEquals("review", parts.get(0).get("text"));
            assertEquals(Base64.getEncoder().encodeToString(BYTES), parts.get(1).get("raw"));
        }

        @Test
        @DisplayName("a file call whose task is not finished yet still reports the peer's state and that the files left")
        void unfinishedTaskKeepsItsTextAndTheSentMark() throws Exception {
            when(http.send(any(), any())).thenReturn((OutboundResponse) ok(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"task\":{\"id\":\"t-1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}}}"));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "review", List.of(file()));

            assertTrue(result.sent());
            assertEquals("A2A agent task is still working (task id t-1); no result yet", result.text());
        }

        @Test
        @DisplayName("a plain tool call is unchanged: one text part, the reply as before")
        void textCallUnchanged() throws Exception {
            when(http.send(any(), any())).thenReturn((OutboundResponse) ok(
                    "{\"jsonrpc\":\"2.0\",\"id\":\"1\",\"result\":{\"message\":{\"role\":\"ROLE_AGENT\",\"parts\":[{\"text\":\"hello\"}]}}}"));
            var config = new A2AAgentConfig();
            config.setUrl("https://peer.example.com/a2a");
            var endpoint = new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0);
            // No files: the same send() the plain tool executor uses.
            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(new PeerBinding(endpoint, config), "hi", List.of());

            assertEquals("hello", result.text());
            List<Map<String, Object>> parts = parts(sentBody());
            assertEquals(1, parts.size());
            assertEquals(Map.of("text", "hi"), parts.get(0));
        }

        @Test
        @DisplayName("a turn under a sender role's tool ceiling sends no files to a peer")
        void ceilingRefusesFileDelegation() throws Exception {
            var principals = new ResolutionPrincipalContext();
            principals.bind(new ResolutionPrincipal("email:x:ann@customer-a.com", ResolutionPrincipal.Provenance.SELF_ASSERTED, TurnOrigin.EMAIL,
                    Set.of("kb_search")));
            try {
                var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

                A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "x", List.of(file()));

                assertFalse(result.sent());
                assertTrue(result.text().startsWith("Error: Refused"), result.text());
                verify(http, never()).send(any(), any());
            } finally {
                principals.clear();
            }
        }

        @Test
        @DisplayName("a refused credential is named as such, as for a call without files, and nothing is sent")
        void refusedCredentialIsNamed() throws Exception {
            var secrets = mock(SecretResolver.class);
            when(secrets.resolveValue(any(), any())).thenThrow(new SecretResolver.SecretNotGrantedException("vault secret 'peer-key'"));
            var variables = mock(GlobalVariableResolver.class);
            when(variables.resolveValue(any())).thenAnswer(inv -> inv.getArgument(0));
            var config = new A2AAgentConfig();
            config.setApiKey("${vault:peer-key}");
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), config);

            A2AToolProviderManager.FileCallResult result = new A2AToolProviderManager(variables, secrets, false, 1024, 32_768, 524_288L,
                    null, http).executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertTrue(result.text().contains("its credential cannot be used for this agent"), result.text());
            assertFalse(result.text().contains("peer-key"), result.text());
            verify(http, never()).send(any(), any());
        }

        @Test
        @DisplayName("an account that is not used on purpose is answered with the sentence written for the person, and nothing is sent")
        void accountNotUsedOnPurpose() throws Exception {
            var secrets = mock(SecretResolver.class);
            when(secrets.resolveValue(any(), any())).thenThrow(new ConnectionException(ConnectionException.Reason.NOT_PERMITTED,
                    "The connection 'mail' is not used for this agent. Its owner can allow it."));
            var variables = mock(GlobalVariableResolver.class);
            when(variables.resolveValue(any())).thenAnswer(inv -> inv.getArgument(0));
            var config = new A2AAgentConfig();
            config.setApiKey("${vault:peer-key}");
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), config);

            A2AToolProviderManager.FileCallResult result = new A2AToolProviderManager(variables, secrets, false, 1024, 32_768, 524_288L,
                    null, http).executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertEquals("Error: The connection 'mail' is not used for this agent. Its owner can allow it.", result.text());
            verify(http, never()).send(any(), any());
        }

        @Test
        @DisplayName("files are never sent to a plain http:// peer unless the operator allows it")
        void cleartextPeerRefused() throws Exception {
            var peer = new PeerBinding(new RemoteEndpoint("http://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertTrue(result.text().contains("https"), result.text());
            verify(http, never()).send(any(), any());
        }

        @Test
        @DisplayName("a target the SSRF check refuses: nothing is sent, and the result says so")
        void refusedTargetSendsNothing() throws Exception {
            var peer = new PeerBinding(new RemoteEndpoint("http://169.254.169.254/latest", RemoteDialect.V1_0), new A2AAgentConfig());
            var manager = manager();
            manager.allowCleartextFiles = true;

            A2AToolProviderManager.FileCallResult result = manager.executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertTrue(result.text().startsWith("Error calling A2A agent"), result.text());
            verify(http, never()).send(any(), any());
        }

        @Test
        @DisplayName("a request the facade refuses before dispatch is not reported as sent")
        void facadeRefusalIsNotSent() throws Exception {
            when(http.send(any(), any())).thenThrow(new OutboundBlockedException("target refused by the SSRF policy"));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
            assertTrue(result.text().startsWith("Error calling A2A agent"), result.text());
        }

        @Test
        @DisplayName("a refusal after the request went out (rebinding re-check) counts as sent")
        void postExchangeRefusalIsSent() throws Exception {
            when(http.send(any(), any()))
                    .thenThrow(new OutboundBlockedException("Response discarded: the target no longer passes the SSRF check", true));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "x", List.of(file()));

            assertTrue(result.sent());
            assertTrue(result.text().startsWith("Error calling A2A agent"), result.text());
        }

        @Test
        @DisplayName("an engine configuration failure (missing TLS config) is thrown before dispatch and is not sent")
        void engineConfigurationFailureIsNotSent() throws Exception {
            when(http.send(any(), any())).thenThrow(new IllegalStateException("No TLS configuration named 'x'"));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            A2AToolProviderManager.FileCallResult result = manager().executeWithFiles(peer, "x", List.of(file()));

            assertFalse(result.sent());
        }

        @Test
        @DisplayName("a failure after dispatch still counts as sent: the files may have left")
        void failureAfterDispatchIsSent() throws Exception {
            when(http.send(any(), any())).thenThrow(new IOException("connection reset"));
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());

            assertTrue(manager().executeWithFiles(peer, "x", List.of(file())).sent());

            doThrow(new HttpTimeoutException("request timed out")).when(http).send(any(), any());
            assertTrue(manager().executeWithFiles(peer, "x", List.of(file())).sent());
        }

        @Test
        @DisplayName("a connection that was never made sent nothing")
        void noConnectionIsNotSent() throws Exception {
            var peer = new PeerBinding(new RemoteEndpoint("https://peer.example.com/a2a", RemoteDialect.V1_0), new A2AAgentConfig());
            for (IOException failure : List.of(new ConnectException("refused"), new HttpConnectTimeoutException("connect timed out"))) {
                doThrow(failure).when(http).send(any(), any());

                assertFalse(manager().executeWithFiles(peer, "x", List.of(file())).sent(), failure.toString());
            }
        }
    }

    @Nested
    @DisplayName("limits")
    class Limits {

        private A2AToolProviderManager manager() {
            var manager = new A2AToolProviderManager(mock(GlobalVariableResolver.class), mock(SecretResolver.class), false);
            manager.outboundMaxBytesPerCall = 1000;
            manager.maxFilesPerCall = 3;
            return manager;
        }

        private static A2AAgentConfig peer(Boolean allow, Long maxBytes, List<String> mimeTypes) {
            var files = new A2AFilesConfig();
            files.setAllow(allow);
            files.setMaxBytesPerCall(maxBytes);
            files.setMimeTypes(mimeTypes);
            var config = new A2AAgentConfig();
            config.setUrl("https://peer.example.com/a2a");
            config.setFiles(files);
            return config;
        }

        @Test
        @DisplayName("no files block: not allowed, operator bounds")
        void defaults() {
            EgressGate.Policy policy = manager().filePolicy(new A2AAgentConfig());

            assertFalse(policy.designerOptIn());
            assertEquals(1000, policy.maxBytes());
            assertEquals(3, policy.maxFiles());
        }

        @Test
        @DisplayName("a lower peer value lowers the cap; a higher one is clamped to the bound")
        void peerOnlyLowers() {
            assertEquals(400, manager().filePolicy(peer(true, 400L, null)).maxBytes());
            assertEquals(1000, manager().filePolicy(peer(true, 5000L, null)).maxBytes());
        }

        @Test
        @DisplayName("media types are normalized")
        void mimeTypes() {
            EgressGate.Policy policy = manager().filePolicy(peer(true, null, List.of(" Application/PDF ")));

            assertTrue(policy.designerOptIn());
            assertEquals(Set.of("application/pdf"), policy.allowedMimeTypes());
        }
    }

    @Nested
    @DisplayName("argument parsing — one parse for the rule and the executor")
    class Arguments {

        @Test
        void names() {
            assertEquals(List.of("a.pdf", "b.png"), A2AFileArguments.names("{\"message\":\"x\",\"attachments\":[\"a.pdf\",\"b.png\"]}"));
            assertEquals(List.of(), A2AFileArguments.names("{\"message\":\"x\"}"));
            assertEquals(List.of(), A2AFileArguments.names("{\"attachments\":null}"));
            assertEquals(List.of(), A2AFileArguments.names(null));
        }

        @Test
        void strict() {
            assertThrows(IllegalArgumentException.class, () -> A2AFileArguments.names("{\"attachments\":\"a.pdf\"}"));
            assertThrows(IllegalArgumentException.class, () -> A2AFileArguments.names("{\"attachments\":[1]}"));
            assertThrows(IllegalArgumentException.class, () -> A2AFileArguments.names("{\"attachments\":[],\"attachments\":[\"a\"]}"));
            assertThrows(IllegalArgumentException.class, () -> A2AFileArguments.names("[\"a\"]"));
            assertThrows(IllegalArgumentException.class, () -> A2AFileArguments.names("{"));
        }

        @Test
        void carriesFiles() {
            assertTrue(A2AFileArguments.carriesFiles("{\"attachments\":[\"a.pdf\"]}"));
            assertTrue(A2AFileArguments.carriesFiles("{\"attachments\":\"a.pdf\"}"), "unreadable counts as carrying files");
            assertFalse(A2AFileArguments.carriesFiles("{\"attachments\":[]}"));
            assertFalse(A2AFileArguments.carriesFiles("{\"message\":\"hi\"}"));
        }

        @Test
        void message() {
            assertEquals("hi", A2AFileArguments.message("{\"message\":\"hi\",\"attachments\":[]}"));
            assertEquals("", A2AFileArguments.message("{}"));
        }
    }
}
