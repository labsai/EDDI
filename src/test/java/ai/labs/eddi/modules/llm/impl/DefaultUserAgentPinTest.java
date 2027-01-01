/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.apicalls.model.ApiCall;
import ai.labs.eddi.configs.apicalls.model.Request;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.hitl.tools.ChatTranscriptCodec;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.httpclient.impl.HttpClientWrapper;
import ai.labs.eddi.engine.httpclient.impl.VertxHttpClient;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.runtime.IRuntime;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerIdentityResolver;
import ai.labs.eddi.modules.apicalls.impl.ApiCallExecutor;
import ai.labs.eddi.modules.apicalls.impl.PrePostUtils;
import ai.labs.eddi.modules.apicalls.impl.RequestRedactor;
import ai.labs.eddi.modules.apicalls.impl.ResolvedRequest;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolApprovalGateSupport;
import ai.labs.eddi.modules.properties.impl.SecretPropertyVault;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import ai.labs.eddi.secrets.SecretResolver;
import io.quarkus.qute.Engine;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpHeaders;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.WebClientSession;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An approval that waits across an EDDI upgrade. The HTTP client's default
 * User-Agent names the release, and it was part of the request fingerprint, so
 * every pinned call approved after an upgrade was refused as "the request
 * changed after it was approved".
 * <p>
 * Runs the real chain — HTTP client, {@code resolve}, the resume's check — so
 * that "is this User-Agent EDDI's own" is decided where it is decided in
 * production.
 */
@DisplayName("HITL pin — EDDI's default User-Agent across an upgrade")
class DefaultUserAgentPinTest {

    private static final String OLD = "6.7.1";
    private static final String NEW = "6.8.0";
    private static final String OLD_AGENT = "EDDI.TECHNOLOGY/" + OLD;
    private static final String REFUSED = "the resolved request no longer matches the approved fingerprint";

    private ToolLoopResumer resumer;
    private IConversationMemory memory;

    @BeforeEach
    void setUp() {
        resumer = new ToolLoopResumer(mock(AgentOrchestrator.class), mock(ToolLoopRunner.class),
                mock(ToolApprovalGateSupport.class), mock(ChatTranscriptCodec.class), mock(IHitlToolJournalStore.class));
        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IWritableConversationStep.class));
    }

    /** What an EDDI of {@code version} with this fix resolves the call to. */
    private ResolvedRequest resolveOn(String version, ApiCall call) throws Exception {
        var client = mock(VertxHttpClient.class);
        var webClient = mock(WebClientSession.class);
        when(client.getWebClient()).thenReturn(webClient);
        when(webClient.requestAbs(any(), anyString())).thenAnswer(inv -> vertxRequest());

        var json = mock(IJsonSerialization.class);
        var secrets = mock(SecretResolver.class);
        var caller = mock(CallerIdentityResolver.class);
        var variables = mock(GlobalVariableResolver.class);
        when(secrets.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(variables.resolveValue(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(caller.resolveValue(anyString(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(caller.redactCallerToken(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(0));
        var prePostUtils = new PrePostUtils(json, new TemplatingEngine(Engine.builder().addDefaults().build()), mock(IDataFactory.class),
                mock(SecretPropertyVault.class));
        var executor = new ApiCallExecutor(new HttpClientWrapper(client, "eddi.technology", version), json, mock(IRuntime.class), prePostUtils,
                variables, secrets, caller, mock(CallerIdentityContext.class), new RequestRedactor(caller), null, false, 30_000L, 2_000_000);
        return executor.resolve(call, memory, new HashMap<>(), "https://api.example");
    }

    /** A Vert.x request that keeps the headers put on it, without a transport. */
    @SuppressWarnings("unchecked")
    private static HttpRequest<Buffer> vertxRequest() {
        HttpRequest<Buffer> request = mock(HttpRequest.class);
        var headers = HttpHeaders.headers();
        when(request.headers()).thenReturn(headers);
        when(request.putHeader(anyString(), anyString())).thenAnswer(inv -> {
            headers.set((String) inv.getArgument(0), (String) inv.getArgument(1));
            return request;
        });
        when(request.addQueryParam(anyString(), anyString())).thenReturn(request);
        when(request.timeout(anyLong())).thenReturn(request);
        return request;
    }

    private static ApiCall call(Map<String, String> headers, String dryRun, String body) {
        var request = new Request();
        request.setPath("/orders");
        request.setMethod("POST");
        request.setHeaders(new LinkedHashMap<>(headers));
        request.setQueryParams(new LinkedHashMap<>(Map.of("dry", dryRun)));
        request.setContentType("application/json");
        request.setBody(body);
        var call = new ApiCall();
        call.setName("order");
        call.setSaveResponse(false);
        call.setFireAndForget(false);
        call.setRequest(request);
        return call;
    }

    private static ApiCall order(Map<String, String> headers) {
        return call(headers, "false", "{\"qty\":1}");
    }

    private static PendingToolCallBatch.PendingToolCall pending(String fingerprint, Map<String, String> previewHeaders) {
        var preview = new PendingToolCallBatch.ResolvedRequestPreview();
        preview.setHeaders(previewHeaders);
        var c = new PendingToolCallBatch.PendingToolCall();
        c.setCallId("c1");
        c.setToolName("order");
        c.setSource("http");
        c.setArgumentsRaw("{}");
        c.setRequestFingerprint(fingerprint);
        c.setRequestPreview(preview);
        return c;
    }

    /** The pause this release stores. */
    private PendingToolCallBatch.PendingToolCall pausedBy(String version, ApiCall call) throws Exception {
        var resolved = resolveOn(version, call);
        assertNotNull(resolved.fingerprint());
        return pending(resolved.fingerprint(), resolved.headers());
    }

    /**
     * The pause 6.7.1 stored: every header hashed, its default User-Agent included.
     */
    private PendingToolCallBatch.PendingToolCall pausedByOldRelease(ApiCall call) throws Exception {
        var shown = resolveOn(OLD, call);
        // Nothing in this request is redacted, so the shown parts are what was hashed.
        var everyHeader = ResolvedRequest.of(shown.method(), shown.uri(),
                Map.of("dry", List.of(shown.queryParams().get("dry"))), shown.headers(), shown.body(), true);
        return pending(everyHeader.fingerprint(), shown.headers());
    }

    private String resumeOn(String version, ApiCall current, PendingToolCallBatch.PendingToolCall paused) {
        return resumer.requestChangedSinceApproval(paused, null, Map.of("order", request -> {
            try {
                return resolveOn(version, current);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
    }

    @Nested
    @DisplayName("a pause stored by 6.7.1")
    class StoredByAnOldRelease {

        @Test
        @DisplayName("resumes on the new release when nothing but EDDI's version differs")
        void resumes() throws Exception {
            var paused = pausedByOldRelease(order(Map.of("X-Tenant", "acme")));
            assertEquals(OLD_AGENT, paused.getRequestPreview().getHeaders().get("user-agent"));
            assertNull(resumeOn(NEW, order(Map.of("X-Tenant", "acme")), paused));
        }

        @Test
        @DisplayName("resumes with a fingerprint 6.7.1 computed, byte for byte")
        void encodingIsUnchanged() {
            // SHA-256 of the documented encoding, computed outside this code base:
            // a change of the encoding would refuse every stored approval.
            var headers = Map.of("Accept", "application/json", "User-Agent", "EDDI.TECHNOLOGY/6.8.0", "X-Tenant", "acme");
            var current = ResolvedRequest.of("POST", "https://api.example/orders", Map.of("dry", List.of("false")), headers, "{\"qty\":1}", true,
                    "EDDI.TECHNOLOGY/6.8.0");
            assertNull(resumer.requestChangedSinceApproval(
                    pending("b3186aac322f0d2660befdb04fb81bf45f281b6506c271a66e98b5eb18d75617", Map.of("user-agent", OLD_AGENT)), null,
                    Map.of("order", request -> current)));
        }

        @Test
        @DisplayName("is refused when another header, the query or the body changed as well")
        void anyOtherDifferenceIsRefused() throws Exception {
            var paused = pausedByOldRelease(order(Map.of("X-Tenant", "acme")));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("X-Tenant", "other")), paused));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("X-Tenant", "acme", "Z-New", "1")), paused));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of()), paused));
            assertEquals(REFUSED, resumeOn(NEW, call(Map.of("X-Tenant", "acme"), "true", "{\"qty\":1}"), paused));
            assertEquals(REFUSED, resumeOn(NEW, call(Map.of("X-Tenant", "acme"), "false", "{\"qty\":2}"), paused));
        }

        @Test
        @DisplayName("is refused when the designer configured a User-Agent meanwhile")
        void aUserAgentConfiguredMeanwhileIsRefused() throws Exception {
            var paused = pausedByOldRelease(order(Map.of()));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("User-Agent", "acme-bot/1")), paused));
            // Even one that reads like EDDI's own: it is configured, so it is pinned.
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("user-agent", "EDDI.TECHNOLOGY/6.8.0")), paused));
        }

        @ParameterizedTest
        @ValueSource(strings = {"acme-bot/6.7.1", "EDDI.TECHNOLOGY/internal", "EDDI.TECHNOLOGY/6.7.1 (acme)", "EDDI.TECHNOLOGY/",
                "eddi.technology/6.7.1"})
        @DisplayName("is refused when the configured User-Agent it was approved with was removed")
        void aConfiguredUserAgentThatWasRemovedIsRefused(String configured) throws Exception {
            var paused = pausedByOldRelease(order(Map.of("User-Agent", configured)));
            assertEquals(configured, paused.getRequestPreview().getHeaders().get("user-agent"));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of()), paused));
        }

        @Test
        @DisplayName("with a configured User-Agent resumes while it is unchanged, and is refused once it changed")
        void aConfiguredUserAgentStaysPinned() throws Exception {
            var paused = pausedByOldRelease(order(Map.of("User-Agent", "acme-bot/1")));
            assertNull(resumeOn(NEW, order(Map.of("User-Agent", "acme-bot/1")), paused));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("User-Agent", "acme-bot/2")), paused));
        }

        @Test
        @DisplayName("is refused when the pause recorded no User-Agent to compare with")
        void nothingRecordedIsRefused() throws Exception {
            var paused = pausedByOldRelease(order(Map.of()));
            paused.setRequestPreview(null);
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of()), paused));
            paused.setRequestPreview(new PendingToolCallBatch.ResolvedRequestPreview());
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of()), paused));
        }

        @Test
        @DisplayName("is refused when the recorded User-Agent is not the one that was hashed")
        void aRecordedValueThatWasNotHashedIsRefused() throws Exception {
            var paused = pausedByOldRelease(order(Map.of()));
            paused.getRequestPreview().setHeaders(Map.of("user-agent", "EDDI.TECHNOLOGY/6.6.0"));
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of()), paused));
        }
    }

    @Nested
    @DisplayName("a pause stored by this release")
    class StoredByThisRelease {

        @Test
        @DisplayName("resumes on any other release that has the fix, newer or older")
        void resumesAcrossReleases() throws Exception {
            var call = order(Map.of("X-Tenant", "acme"));
            assertNull(resumeOn("6.9.0", call, pausedBy(NEW, call)));
            assertNull(resumeOn(NEW, call, pausedBy("6.9.0", call)));
        }

        @Test
        @DisplayName("still shows the approver the default User-Agent")
        void theDefaultIsShown() throws Exception {
            assertEquals("EDDI.TECHNOLOGY/6.8.0", resolveOn(NEW, order(Map.of())).headers().get("user-agent"));
        }

        @Test
        @DisplayName("is refused when a configured User-Agent was added, changed or removed")
        void aConfiguredUserAgentIsPinned() throws Exception {
            var none = order(Map.of());
            var one = order(Map.of("User-Agent", "acme-bot/1"));
            var two = order(Map.of("USER-AGENT", "acme-bot/2"));
            assertNull(resumeOn(NEW, one, pausedBy(NEW, one)));
            assertEquals(REFUSED, resumeOn(NEW, one, pausedBy(NEW, none)));
            assertEquals(REFUSED, resumeOn(NEW, two, pausedBy(NEW, one)));
            assertEquals(REFUSED, resumeOn(NEW, none, pausedBy(NEW, one)));
        }

        @Test
        @DisplayName("resumes when a configured value that reads exactly like EDDI's default was removed — documented, not detectable")
        void removingALookalikeIsTolerated() throws Exception {
            var lookalike = order(Map.of("User-Agent", OLD_AGENT));
            assertNull(resumeOn(NEW, order(Map.of()), pausedBy(NEW, lookalike)));
            // Any other difference next to it is still refused.
            assertEquals(REFUSED, resumeOn(NEW, order(Map.of("X-Tenant", "acme")), pausedBy(NEW, lookalike)));
        }

        @Test
        @DisplayName("is refused by a release without the fix, which hashes its own User-Agent")
        void anOldReleaseRefusesIt() throws Exception {
            var call = order(Map.of());
            var recomputedByOldRelease = pausedByOldRelease(call).getRequestFingerprint();
            assertFalse(recomputedByOldRelease.equals(pausedBy(NEW, call).getRequestFingerprint()));
        }
    }

    @Test
    @DisplayName("the raw request kept to rebuild a fingerprint is never printed")
    void rawMaterialIsNotPrinted() {
        var resolved = ResolvedRequest.of("POST", "https://api.example/?api_key=hunter2hunter2", Map.of(), Map.of("User-Agent", OLD_AGENT),
                "{\"password\":\"raw-body-value\"}", true, OLD_AGENT);
        String printed = String.valueOf(resolved.defaultUserAgent());
        assertEquals("DefaultUserAgent[" + OLD_AGENT + "]", printed);
        assertFalse(resolved.toString().contains("hunter2hunter2"), resolved.toString());
    }
}
