/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import ai.labs.eddi.engine.internal.SseStreamsTestSupport;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.integrations.openai.model.ChatCompletionRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.integrations.openai.OpenAiTestFixtures.AGENT_ID_SUPPORT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Unit tests for the request-shaping logic in {@link RestOpenAiAdapter}.
 * <p>
 * Deliberately not a {@code @QuarkusTest} — these need no HTTP server, and
 * socket-binding tests are not runnable in the local sandbox. The wire-level
 * behaviour of the endpoint (notably that {@code stream:true} produces
 * {@code text/event-stream}) still needs an integration test in CI.
 */
class RestOpenAiAdapterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private final AgentModelResolver.ResolvedModel stateful = new AgentModelResolver.ResolvedModel(
            AGENT_ID_SUPPORT, Environment.production, "Support",
            "support-a3f9c1", "support-a3f9c1", 0L, false);

    private final AgentModelResolver.ResolvedModel stateless = new AgentModelResolver.ResolvedModel(
            AGENT_ID_SUPPORT, Environment.production, "Support",
            "support-a3f9c1:stateless", "support-a3f9c1:stateless", 0L, true);

    private RestOpenAiAdapter adapter(OpenAiCompatConfig config) {
        return new RestOpenAiAdapter(mock(AgentModelResolver.class), mock(OpenAiConversationBridge.class),
                config, objectMapper);
    }

    private ChatCompletionRequest parse(String json) throws Exception {
        return objectMapper.readValue(json, ChatCompletionRequest.class);
    }

    // ─── binding ───

    @Test
    void statelessField_bindsFromTheBody() throws Exception {
        assertTrue(parse("""
                {"model":"m","messages":[{"role":"user","content":"Hi"}],"stateless":true}""").isStateless());
    }

    @Test
    void statelessField_defaultsToFalseWhenAbsentOrNull() throws Exception {
        assertFalse(parse("""
                {"model":"m","messages":[{"role":"user","content":"Hi"}]}""").isStateless());
        assertFalse(parse("""
                {"model":"m","messages":[{"role":"user","content":"Hi"}],"stateless":null}""").isStateless());
        assertFalse(parse("""
                {"model":"m","messages":[{"role":"user","content":"Hi"}],"stateless":false}""").isStateless());
    }

    // ─── override semantics ───

    @Test
    void bodyFieldForcesStateless_onAStatefulModel() throws Exception {
        var request = parse("""
                {"model":"support-a3f9c1","messages":[{"role":"user","content":"Hi"}],"stateless":true}""");

        var result = adapter(OpenAiTestFixtures.enabledConfig()).applyStatelessOverride(stateful, request);

        assertTrue(result.stateless());
        assertEquals("support-a3f9c1:stateless", result.canonicalModelId());
    }

    @Test
    void absentBodyField_leavesTheModelUntouched() throws Exception {
        var request = parse("""
                {"model":"support-a3f9c1","messages":[{"role":"user","content":"Hi"}]}""");

        assertSame(stateful, adapter(OpenAiTestFixtures.enabledConfig()).applyStatelessOverride(stateful, request));
    }

    @Test
    void statelessFalse_doesNotUndoTheSuffix() throws Exception {
        // The combination is self-contradictory. Of the two readings, running
        // stateless only loses continuity, while running stateful would persist a
        // conversation the caller may not have wanted — so the flags are OR-ed.
        var request = parse("""
                {"model":"support-a3f9c1:stateless","messages":[{"role":"user","content":"Hi"}],
                 "stateless":false}""");

        var result = adapter(OpenAiTestFixtures.enabledConfig()).applyStatelessOverride(stateless, request);

        assertTrue(result.stateless());
    }

    @Test
    void bothRoutesProduceTheSameModel() throws Exception {
        var viaBody = parse("""
                {"model":"support-a3f9c1","messages":[{"role":"user","content":"Hi"}],"stateless":true}""");

        var fromBody = adapter(OpenAiTestFixtures.enabledConfig()).applyStatelessOverride(stateful, viaBody);

        assertEquals(stateless.agentId(), fromBody.agentId());
        assertEquals(stateless.canonicalModelId(), fromBody.canonicalModelId());
        assertEquals(stateless.stateless(), fromBody.stateless());
    }

    @Test
    void nullRequest_isTolerated() {
        assertSame(stateful, adapter(OpenAiTestFixtures.enabledConfig()).applyStatelessOverride(stateful, null));
    }

    // ─── the config gate applies to both routes ───

    @Test
    void bodyField_isRejectedWhenStatelessVariantsAreDisabled() throws Exception {
        // Otherwise the kill switch could be circumvented by moving the request
        // out of the model id and into the body.
        var config = OpenAiTestFixtures.config(b -> b.exposeStatelessVariants = false);
        var request = parse("""
                {"model":"support-a3f9c1","messages":[{"role":"user","content":"Hi"}],"stateless":true}""");

        var exception = assertThrows(OpenAiApiException.class,
                () -> adapter(config).applyStatelessOverride(stateful, request));

        assertEquals(400, exception.getStatus());
        assertTrue(exception.getMessage().contains("expose-stateless-variants"),
                "the error must name the setting that caused it");
    }

    @Test
    void disabledVariants_stillAllowOrdinaryStatefulRequests() throws Exception {
        var config = OpenAiTestFixtures.config(b -> b.exposeStatelessVariants = false);
        var request = parse("""
                {"model":"support-a3f9c1","messages":[{"role":"user","content":"Hi"}]}""");

        assertSame(stateful, adapter(config).applyStatelessOverride(stateful, request));
    }

    // ─── the streaming permit ───

    @Test
    void streamingBodyRunsInTheRequestsOrgAfterTheMethodReturned() throws Exception {
        // The StreamingOutput body runs after the @OrgBound method has returned, on a
        // thread without the request's binding (plan §6.2).
        var resolver = mock(AgentModelResolver.class);
        var bridge = mock(OpenAiConversationBridge.class);
        var adapter = new RestOpenAiAdapter(resolver, bridge, OpenAiTestFixtures.config(b -> b.maxConcurrentRequests = 1), objectMapper);
        when(resolver.resolve(any())).thenReturn(stateless);
        when(bridge.prepare(any(), any(), any(), any()))
                .thenReturn(new OpenAiConversationBridge.PreparedTurn("66c0ffee0000000000000001", null, true));
        var requestContext = mock(ContainerRequestContext.class);
        when(requestContext.getProperty(OpenAiAuthFilter.PROP_USER_ID)).thenReturn("u_812");
        var request = parse("""
                {"model":"support-a3f9c1:stateless","messages":[{"role":"user","content":"Hi"}],"stream":true}""");
        var bound = new AtomicReference<Optional<OrgId>>();
        doAnswer(invocation -> {
            bound.set(OrgContext.current());
            return null;
        }).when(bridge).stream(any(), any());

        var body = OrgContext.callAs(OrgId.DEFAULT,
                () -> (StreamingOutput) adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext).getEntity());
        body.write(new ByteArrayOutputStream());

        assertEquals(Optional.of(OrgId.DEFAULT), bound.get());
    }

    @Test
    void streamThatCannotGetAPermit_abandonsItsStatelessConversation() throws Exception {
        // prepare() starts a stateless turn's conversation before the body runs, and
        // only bridge.stream() ended it. A body refused a permit returned without
        // calling stream(), so every in-band busy error left a conversation open.
        var resolver = mock(AgentModelResolver.class);
        var bridge = mock(OpenAiConversationBridge.class);
        var adapter = new RestOpenAiAdapter(resolver, bridge,
                OpenAiTestFixtures.config(b -> b.maxConcurrentRequests = 1), objectMapper);
        when(resolver.resolve(any())).thenReturn(stateless);
        var first = new OpenAiConversationBridge.PreparedTurn("66c0ffee0000000000000001", null, true);
        var second = new OpenAiConversationBridge.PreparedTurn("66c0ffee0000000000000002", null, true);
        when(bridge.prepare(any(), any(), any(), any())).thenReturn(first, second);
        var requestContext = mock(ContainerRequestContext.class);
        when(requestContext.getProperty(OpenAiAuthFilter.PROP_USER_ID)).thenReturn("u_812");
        var request = parse("""
                {"model":"support-a3f9c1:stateless","messages":[{"role":"user","content":"Hi"}],"stream":true}""");

        var firstBody = (StreamingOutput) adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext)
                .getEntity();
        var secondBody = (StreamingOutput) adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext)
                .getEntity();
        var secondOut = new ByteArrayOutputStream();
        // The second body runs while the first stream holds the only permit.
        doAnswer(invocation -> {
            secondBody.write(secondOut);
            return null;
        }).when(bridge).stream(eq(first), any());

        firstBody.write(new ByteArrayOutputStream());

        assertTrue(secondOut.toString(StandardCharsets.UTF_8).contains("Too many concurrent requests"),
                secondOut.toString(StandardCharsets.UTF_8));
        verify(bridge, never()).stream(eq(second), any());
        verify(bridge).abandon(second);
        verify(bridge, never()).abandon(first);
    }

    @Test
    void streamWhoseSlotExpiredBeforeItsBodyRan_writesNothingAndAbandonsTheTurn() throws Exception {
        var resolver = mock(AgentModelResolver.class);
        var bridge = mock(OpenAiConversationBridge.class);
        var adapter = new RestOpenAiAdapter(resolver, bridge, OpenAiTestFixtures.config(b -> {
        }), objectMapper);
        var guards = SseStreamsTestSupport.guardList();
        adapter.sseStreams = SseStreamsTestSupport.withManualGuards(guards);
        when(resolver.resolve(any())).thenReturn(stateless);
        var turn = new OpenAiConversationBridge.PreparedTurn("66c0ffee0000000000000003", null, true);
        when(bridge.prepare(any(), any(), any(), any())).thenReturn(turn);
        var requestContext = mock(ContainerRequestContext.class);
        when(requestContext.getProperty(OpenAiAuthFilter.PROP_USER_ID)).thenReturn("u_812");
        var request = parse("""
                {"model":"support-a3f9c1:stateless","messages":[{"role":"user","content":"Hi"}],"stream":true}""");

        var body = (StreamingOutput) adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext).getEntity();
        // The body did not start within the grace: the slot frees itself.
        guards.forEach(Runnable::run);
        assertEquals(0, SseStreamsTestSupport.totalActive(adapter.sseStreams), "the expired slot's capacity is free");
        verify(bridge, timeout(5_000)).abandon(turn);

        var out = new ByteArrayOutputStream();
        body.write(out);

        assertEquals(0, out.size(), "a body that lost to expiry writes nothing");
        verify(bridge, never()).stream(any(), any());
        verify(bridge, times(1)).abandon(turn);
        assertEquals(0, SseStreamsTestSupport.totalActive(adapter.sseStreams));
    }
    @Test
    void streamRefusedAtTheNodeStreamCap_answersInTheOpenAiEnvelopeWithItsRetryAfter() throws Exception {
        var resolver = mock(AgentModelResolver.class);
        var bridge = mock(OpenAiConversationBridge.class);
        var adapter = new RestOpenAiAdapter(resolver, bridge, OpenAiTestFixtures.config(b -> {
        }), objectMapper);
        var guards = SseStreamsTestSupport.guardList();
        adapter.sseStreams = SseStreamsTestSupport.withManualGuards(guards, 1);
        when(resolver.resolve(any())).thenReturn(stateless);
        when(bridge.prepare(any(), any(), any(), any()))
                .thenReturn(new OpenAiConversationBridge.PreparedTurn("66c0ffee0000000000000004", null, true));
        var requestContext = mock(ContainerRequestContext.class);
        when(requestContext.getProperty(OpenAiAuthFilter.PROP_USER_ID)).thenReturn("u_812");
        var request = parse("""
                {"model":"support-a3f9c1:stateless","messages":[{"role":"user","content":"Hi"}],"stream":true}""");
        // The one stream the node accepts.
        adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext);

        var refused = assertThrows(OpenAiApiException.class,
                () -> adapter.chatCompletions(request, mock(HttpHeaders.class), requestContext));

        assertEquals(503, refused.getStatus());
        assertEquals("capacity_exceeded", refused.toErrorResponse().error().code());
        int retryAfter = refused.getRetryAfterSeconds();
        assertTrue(retryAfter >= 3 && retryAfter <= 8, "the cap's own jittered Retry-After is kept: " + retryAfter);
        verify(bridge, times(1)).prepare(any(), any(), any(), any());
    }
}
