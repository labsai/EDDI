/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.rest;

import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.integrations.teams.TeamsActivityHandler;
import ai.labs.eddi.integrations.teams.TeamsHitlSupport;
import ai.labs.eddi.integrations.teams.TeamsMetrics;
import ai.labs.eddi.integrations.teams.TeamsTokenVerifier;
import ai.labs.eddi.integrations.teams.TeamsTokenVerifier.Outcome;
import ai.labs.eddi.integrations.teams.TeamsTokenVerifier.Verification;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class RestTeamsWebhookTest {

    static final String APP = "11111111-2222-3333-4444-555555555555";
    static final byte[] BODY = ("{\"type\":\"message\",\"id\":\"a1\",\"channelId\":\"msteams\",\"serviceUrl\":\"https://smba.trafficmanager.net/emea/\","
            + "\"conversation\":{\"id\":\"a:1\"}}").getBytes(StandardCharsets.UTF_8);

    private TeamsTokenVerifier verifier;
    private TeamsActivityHandler handler;
    private ICacheFactory cacheFactory;
    private ICache<String, Boolean> cache;
    private TeamsHitlSupport hitl;
    private RestTeamsWebhook webhook;

    @BeforeEach
    void setUp() {
        verifier = mock(TeamsTokenVerifier.class);
        handler = mock(TeamsActivityHandler.class);
        cacheFactory = mock(ICacheFactory.class);
        cache = mock(ICache.class);
        Map<String, Boolean> seen = new ConcurrentHashMap<>();
        when(cache.putIfAbsent(any(), any())).thenAnswer(inv -> seen.putIfAbsent(inv.getArgument(0), inv.getArgument(1)));
        when(cache.remove(any(), any())).thenAnswer(inv -> seen.remove(inv.getArgument(0), inv.getArgument(1)));
        when(cacheFactory.<String, Boolean>getCache(eq(CacheFactory.TEAMS_ACTIVITY_DEDUP), any(Duration.class))).thenReturn(cache);
        hitl = mock(TeamsHitlSupport.class);
        webhook = new RestTeamsWebhook(verifier, handler, hitl, new ObjectMapper(), cacheFactory, TeamsMetrics.none(), 1024);
    }

    @Test
    @DisplayName("an unverified request is refused and never reaches the handler")
    void refused() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.SIGNATURE, null));
        assertEquals(401, webhook.messages("Bearer x", BODY).getStatus());
        verify(handler, never()).handleAsync(any(), any());
    }

    @Test
    @DisplayName("refusals are logged at WARN at most once a minute; the rest go to DEBUG")
    void refusalWarningsAreThrottled() {
        assertTrue(webhook.refusalWarningDue());
        assertFalse(webhook.refusalWarningDue());
        assertFalse(webhook.refusalWarningDue());
    }

    @Test
    @DisplayName("signing keys that could not be fetched answer 503, not 401, and nothing is handled")
    void keysUnavailableIsRetryable() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.KEYS_UNAVAILABLE, null));
        assertEquals(503, webhook.messages("Bearer x", BODY).getStatus());
        verifyNoInteractions(handler);
    }

    @Test
    @DisplayName("a key not endorsed for the channel answers 403")
    void endorsement() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.ENDORSEMENT, null));
        assertEquals(403, webhook.messages("Bearer x", BODY).getStatus());
    }

    @Test
    @DisplayName("a verified activity is acknowledged, passed on once, and its retry skipped")
    void verifiedAndDeduplicated() {
        when(verifier.verify(eq("Bearer x"), eq("https://smba.trafficmanager.net/emea/"), eq("msteams"), any()))
                .thenReturn(new Verification(Outcome.VALID, APP));
        assertEquals(200, webhook.messages("Bearer x", BODY).getStatus());
        assertEquals(200, webhook.messages("Bearer x", BODY).getStatus());
        verify(handler, times(1)).handleAsync(eq(APP), any());
    }

    @Test
    @DisplayName("an oversized body is refused before verification")
    void oversized() {
        assertEquals(413, webhook.messages("Bearer x", new byte[2048]).getStatus());
        verify(verifier, never()).verify(any(), any(), any(), any());
    }

    @Test
    @DisplayName("an unparseable body is authenticated first, and refused like a missing token")
    void garbage() {
        when(verifier.verify(any(), eq(null), eq(null), any())).thenReturn(new Verification(Outcome.MISSING, null));
        assertEquals(401, webhook.messages(null, "not json".getBytes(StandardCharsets.UTF_8)).getStatus());
    }

    @Test
    @DisplayName("an activity nothing could take answers 503 and its retry is handled, not skipped as a duplicate")
    void refusedHandOffReleasesTheKey() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.VALID, APP));
        doThrow(new RejectedExecutionException("shutting down")).doNothing().when(handler).handleAsync(any(), any());

        assertEquals(503, webhook.messages("Bearer x", BODY).getStatus());
        assertEquals(200, webhook.messages("Bearer x", BODY).getStatus());
        verify(handler, times(2)).handleAsync(eq(APP), any());
    }

    @Test
    @DisplayName("cluster mode, NATS unreachable: the claim cannot be checked, so the activity is refused retryably and not run")
    void claimUncheckableIsRefusedRetryably() {
        TeamsMetrics metrics = mock(TeamsMetrics.class);
        webhook = new RestTeamsWebhook(verifier, handler, hitl, new ObjectMapper(), cacheFactory, metrics, 1024);
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.VALID, APP));
        doThrow(new ClusterUnavailableException("NATS down")).when(cache).putIfAbsent(any(), any());

        assertEquals(503, webhook.messages("Bearer x", BODY).getStatus());
        verify(handler, never()).handleAsync(any(), any());
        verify(metrics).activity(TeamsMetrics.DEDUP_UNAVAILABLE);
    }

    @Test
    @DisplayName("a claim that cannot be released after a refused hand-off still answers 503")
    void unreleasableClaimStillAnswers503() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.VALID, APP));
        doThrow(new RejectedExecutionException("busy")).when(handler).handleAsync(any(), any());
        doThrow(new ClusterUnavailableException("NATS down")).when(cache).remove(any(), any());

        assertEquals(503, webhook.messages("Bearer x", BODY).getStatus());
    }

    @Test
    @DisplayName("a card action is answered synchronously with the body the approval support returns, and never deduplicated")
    void cardActionInvoke() {
        byte[] invoke = ("{\"type\":\"invoke\",\"name\":\"adaptiveCard/action\",\"id\":\"i1\",\"channelId\":\"msteams\","
                + "\"serviceUrl\":\"https://smba.trafficmanager.net/emea/\",\"conversation\":{\"id\":\"19:a@thread.tacv2\"}}")
                .getBytes(StandardCharsets.UTF_8);
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.VALID, APP));
        when(hitl.handleInvoke(eq(APP), any())).thenReturn(Map.of("statusCode", 200, "type", "application/vnd.microsoft.activity.message"));
        var first = webhook.messages("Bearer x", invoke);
        var second = webhook.messages("Bearer x", invoke);
        assertEquals(200, first.getStatus());
        assertEquals(Map.of("statusCode", 200, "type", "application/vnd.microsoft.activity.message"), first.getEntity());
        assertEquals(200, second.getStatus());
        verify(hitl, times(2)).handleInvoke(eq(APP), any());
        verify(handler, never()).handleAsync(any(), any());
    }

    @Test
    @DisplayName("an unverified card action never reaches the approval support")
    void unverifiedInvoke() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.SIGNATURE, null));
        webhook.messages("Bearer x", "{\"type\":\"invoke\",\"name\":\"adaptiveCard/action\"}".getBytes(StandardCharsets.UTF_8));
        verify(hitl, never()).handleInvoke(any(), any());
    }

    @Test
    @DisplayName("a failing card action still answers with the body Teams expects, never a 500")
    void failingInvoke() {
        when(verifier.verify(any(), any(), any(), any())).thenReturn(new Verification(Outcome.VALID, APP));
        when(hitl.handleInvoke(eq(APP), any())).thenThrow(new IllegalStateException("cache refresh failed"));
        var response = webhook.messages("Bearer x", "{\"type\":\"invoke\",\"name\":\"adaptiveCard/action\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(200, response.getStatus());
        assertEquals(TeamsHitlSupport.messageResponse(TeamsHitlSupport.RETRY), response.getEntity());
    }
}
