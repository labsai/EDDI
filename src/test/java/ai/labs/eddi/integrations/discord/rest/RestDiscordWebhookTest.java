/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord.rest;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.discord.DiscordAppEventHandler;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler;
import ai.labs.eddi.integrations.discord.DiscordHitlSupport;
import ai.labs.eddi.integrations.discord.DiscordKeyProofGate;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Accepted;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Triage;
import ai.labs.eddi.integrations.discord.DiscordMetrics;
import ai.labs.eddi.integrations.discord.DiscordSignatureVerifier;
import ai.labs.eddi.integrations.discord.DiscordTestKeys;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@DisplayName("RestDiscordWebhook")
class RestDiscordWebhookTest {

    private static final String APP = "111222333444555666";
    private static final String CHANNEL = "987654321098765432";

    private final ObjectMapper mapper = new ObjectMapper();
    private DiscordTestKeys keys;
    private ChannelTargetRouter router;
    private DiscordInteractionHandler interactions;
    private DiscordAppEventHandler events;
    private DiscordHitlSupport hitl;
    private DiscordKeyProofGate keyProofs;
    private SimpleMeterRegistry meters;
    private RestDiscordWebhook webhook;
    private ICache<String, Boolean> dedupCache;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        keys = DiscordTestKeys.generate();
        router = mock(ChannelTargetRouter.class);
        interactions = mock(DiscordInteractionHandler.class);
        events = mock(DiscordAppEventHandler.class);
        hitl = mock(DiscordHitlSupport.class);
        keyProofs = mock(DiscordKeyProofGate.class);
        when(keyProofs.keyProven(any())).thenReturn(true);
        meters = new SimpleMeterRegistry();
        ICacheFactory cacheFactory = mock(ICacheFactory.class);
        ICache<String, Boolean> cache = mock(ICache.class);
        dedupCache = cache;
        Set<String> seenKeys = ConcurrentHashMap.newKeySet();
        when(cache.putIfAbsent(any(), any())).thenAnswer(call -> seenKeys.add(call.getArgument(0)) ? null : Boolean.TRUE);
        when(cacheFactory.<String, Boolean>getCache(eq(CacheFactory.DISCORD_INTERACTION_DEDUP), any(Duration.class))).thenReturn(cache);
        when(router.integrationsDeclaringApplication("discord", APP)).thenReturn(List.of(integration("a", keys.publicKeyHex())));
        when(interactions.dispatch(any())).thenReturn(true);
        webhook = new RestDiscordWebhook(router, new DiscordSignatureVerifier(), interactions, events, hitl, keyProofs, mapper, cacheFactory,
                new DiscordMetrics(meters), 4096);
    }

    static ChannelIntegrationConfiguration integration(String name, String publicKey) {
        var config = new ChannelIntegrationConfiguration();
        config.setName(name);
        config.setChannelType("discord");
        Map<String, String> pc = new HashMap<>();
        pc.put("applicationId", APP);
        pc.put("publicKey", publicKey);
        pc.put("channelId", CHANNEL);
        config.setPlatformConfig(pc);
        return config;
    }

    private static String now() {
        return String.valueOf(Instant.now().getEpochSecond());
    }

    private Response interact(String body) {
        String ts = now();
        return webhook.interactions(APP, keys.sign(ts, body), ts, body.getBytes(StandardCharsets.UTF_8));
    }

    private double refused(String reason) {
        var counter = meters.find("eddi_discord_requests_refused_total").tag("reason", reason).counter();
        return counter == null ? 0 : counter.count();
    }

    @Nested
    @DisplayName("verification")
    class Verification {

        @Test
        @DisplayName("a signed PING is answered with a PONG")
        void pingPong() {
            Response response = interact("{\"type\":1,\"application_id\":\"" + APP + "\"}");
            assertEquals(200, response.getStatus());
            assertEquals("{\"type\":1}", response.getEntity());
            verifyNoInteractions(interactions);
        }

        @Test
        @DisplayName("an approval button or modal submit goes to the HITL support and is answered synchronously")
        void approvalActionsGoToHitl() {
            when(hitl.handle(eq(APP), anyString(), any())).thenReturn(Map.of("type", 7));
            String custom = "eh:a:conv-1:ABCDEFGHIJKLMNOPQRSTUV";
            Response click = interact("{\"type\":3,\"id\":\"1\",\"application_id\":\"" + APP + "\",\"data\":{\"custom_id\":\"" + custom
                    + "\"}}");
            assertEquals(200, click.getStatus());
            assertEquals("{\"type\":7}", click.getEntity());
            Response submit = interact("{\"type\":5,\"id\":\"2\",\"application_id\":\"" + APP
                    + "\",\"data\":{\"custom_id\":\"eh:s:conv-1:ABCDEFGHIJKLMNOPQRSTUV\"}}");
            assertEquals("{\"type\":7}", submit.getEntity());
            verify(hitl, times(2)).handle(eq(APP), anyString(), any());
            verifyNoInteractions(interactions);
        }

        @Test
        @DisplayName("a component that is not an approval action is triaged as before")
        void otherComponentsAreTriaged() {
            when(interactions.triage(eq(APP), anyString(), any())).thenReturn(new Triage("no", null));
            interact("{\"type\":3,\"id\":\"3\",\"application_id\":\"" + APP + "\",\"data\":{\"custom_id\":\"other\"}}");
            verify(hitl, never()).handle(any(), any(), any());
            verify(interactions).triage(eq(APP), anyString(), any());
        }

        @Test
        @DisplayName("Discord's invalid-signature probe: a PING with a bad signature gets 401, not a PONG")
        void invalidSignatureProbe() {
            String body = "{\"type\":1,\"application_id\":\"" + APP + "\"}";
            String ts = now();
            String forged = DiscordTestKeys.generate().sign(ts, body);
            Response response = webhook.interactions(APP, forged, ts, body.getBytes(StandardCharsets.UTF_8));
            assertEquals(401, response.getStatus());
            assertEquals(1, refused("bad_signature"));
            verifyNoInteractions(interactions);
        }

        @Test
        void aTamperedBodyGets401() {
            String body = "{\"type\":1,\"application_id\":\"" + APP + "\"}";
            String ts = now();
            String signature = keys.sign(ts, body);
            byte[] tampered = body.replace("1,", "2,").getBytes(StandardCharsets.UTF_8);
            assertEquals(401, webhook.interactions(APP, signature, ts, tampered).getStatus());
        }

        @Test
        void missingHeadersGet401() {
            byte[] body = "{\"type\":1}".getBytes(StandardCharsets.UTF_8);
            assertEquals(401, webhook.interactions(APP, null, null, body).getStatus());
            assertEquals(1, refused("missing_header"));
        }

        @Test
        void aStaleTimestampGets401() {
            String body = "{\"type\":1,\"application_id\":\"" + APP + "\"}";
            String ts = String.valueOf(Instant.now().minusSeconds(600).getEpochSecond());
            assertEquals(401, webhook.interactions(APP, keys.sign(ts, body), ts, body.getBytes(StandardCharsets.UTF_8)).getStatus());
            assertEquals(1, refused("stale_timestamp"));
        }

        @Test
        @DisplayName("an unparseable body is authenticated first: unsigned garbage gets 401, not 400")
        void garbageIsAuthenticatedFirst() {
            byte[] garbage = "not json".getBytes(StandardCharsets.UTF_8);
            assertEquals(401, webhook.interactions(APP, "00".repeat(64), now(), garbage).getStatus());
            String ts = now();
            assertEquals(400, webhook.interactions(APP, keys.sign(ts, garbage), ts, garbage).getStatus());
        }

        @Test
        @DisplayName("an application no integration declares gets 401")
        void unknownApplication() {
            String body = "{\"type\":1,\"application_id\":\"222222222222222222\"}";
            String ts = now();
            assertEquals(401, webhook.interactions("222222222222222222", keys.sign(ts, body), ts,
                    body.getBytes(StandardCharsets.UTF_8)).getStatus());
            assertEquals(401, webhook.interactions("not-a-snowflake", keys.sign(ts, body), ts,
                    body.getBytes(StandardCharsets.UTF_8)).getStatus());
            assertEquals(2, refused("unknown_application"));
        }

        @Test
        @DisplayName("the body's application_id must be the path's")
        void applicationMismatch() {
            Response response = interact("{\"type\":1,\"application_id\":\"222222222222222222\"}");
            assertEquals(401, response.getStatus());
            assertEquals(1, refused("application_mismatch"));
        }

        @Test
        @DisplayName("with two keys on one application, each is tried and the verifying one is handed on")
        void triesEachDistinctKey() {
            DiscordTestKeys other = DiscordTestKeys.generate();
            when(router.integrationsDeclaringApplication("discord", APP))
                    .thenReturn(List.of(integration("bad-import", other.publicKeyHex()), integration("a", keys.publicKeyHex())));
            when(interactions.triage(anyString(), anyString(), any())).thenReturn(new Triage("no", null));
            String body = "{\"type\":2,\"id\":\"333333333333333333\",\"application_id\":\"" + APP + "\"}";
            assertEquals(200, interact(body).getStatus());
            verify(interactions).triage(eq(APP), eq(keys.publicKeyHex()), any(JsonNode.class));
        }

        @Test
        @DisplayName("odd keys cannot push the application's common key out of the three that are tried")
        void mostCommonKeysFirst() {
            when(router.integrationsDeclaringApplication("discord", APP)).thenReturn(List.of(
                    integration("x", DiscordTestKeys.generate().publicKeyHex()), integration("y", DiscordTestKeys.generate().publicKeyHex()),
                    integration("z", DiscordTestKeys.generate().publicKeyHex()), integration("a", keys.publicKeyHex()),
                    integration("b", keys.publicKeyHex())));
            assertEquals(200, interact("{\"type\":1,\"application_id\":\"" + APP + "\"}").getStatus());
            var counter = meters.find("eddi_discord_key_disagreement_total").counter();
            assertEquals(1, counter == null ? 0 : counter.count());
        }

        @Test
        @DisplayName("a binding whose key was never proven (an import) verifies nothing, however well it signs")
        void anUnprovenBindingIsRefused() {
            when(keyProofs.keyProven(any())).thenReturn(false);
            String body = "{\"type\":1,\"application_id\":\"" + APP + "\"}";
            assertEquals(401, interact(body).getStatus());
            assertEquals(1, refused("key_not_proven"));
            verifyNoInteractions(interactions);
        }

        @Test
        @DisplayName("an unproven binding does not displace the proven one; the proven key still answers")
        void anUnprovenBindingDoesNotShadowTheProvenOne() {
            DiscordTestKeys other = DiscordTestKeys.generate();
            var unproven = integration("bad-import", other.publicKeyHex());
            when(router.integrationsDeclaringApplication("discord", APP))
                    .thenReturn(List.of(unproven, integration("a", keys.publicKeyHex())));
            when(keyProofs.keyProven(unproven)).thenReturn(false);
            assertEquals(200, interact("{\"type\":1,\"application_id\":\"" + APP + "\"}").getStatus());
            String ts = now();
            String body = "{\"type\":1,\"application_id\":\"" + APP + "\"}";
            assertEquals(401, webhook.interactions(APP, other.sign(ts, body), ts, body.getBytes(StandardCharsets.UTF_8)).getStatus());
        }

        @Test
        void anOversizedBodyGets413() {
            byte[] big = new byte[5000];
            assertEquals(413, webhook.interactions(APP, "s", "t", 5000L, new ByteArrayInputStream(big)).getStatus());
            assertEquals(413, webhook.interactions(APP, "s", "t", null, new ByteArrayInputStream(big)).getStatus());
        }
    }

    @Nested
    @DisplayName("interactions")
    class Interactions {

        private final String command = "{\"type\":2,\"id\":\"333333333333333333\",\"token\":\"tok\",\"application_id\":\"" + APP + "\"}";

        @Test
        @DisplayName("an accepted command is deferred (type 5) and handed to the background")
        void defersAndDispatches() {
            Accepted accepted = new Accepted(null, null, Instant.now());
            when(interactions.triage(anyString(), anyString(), any())).thenReturn(new Triage(null, accepted));
            Response response = interact(command);
            assertEquals(200, response.getStatus());
            assertEquals("{\"type\":5}", response.getEntity());
            verify(interactions).dispatch(accepted);
        }

        @Test
        @DisplayName("a refusal is an ephemeral message with no mentions parsed")
        void refusalIsEphemeral() throws Exception {
            when(interactions.triage(anyString(), anyString(), any())).thenReturn(new Triage("Not here.", null));
            Response response = interact(command);
            JsonNode body = mapper.readTree((String) response.getEntity());
            assertEquals(4, body.path("type").asInt());
            assertEquals("Not here.", body.path("data").path("content").asText());
            assertEquals(64, body.path("data").path("flags").asInt());
            JsonNode parse = body.path("data").path("allowed_mentions").path("parse");
            assertTrue(parse.isArray(), "the no-mentions policy is sent, not merely absent: " + body);
            assertTrue(parse.isEmpty());
            verify(interactions, never()).dispatch(any());
        }

        @Test
        @DisplayName("the dedup cache fails closed in a cluster and is rate-sized for its window, not a fixed 10,000")
        void theDedupCacheHoldsItsWindow() {
            assertTrue(CacheFactory.failsClosed(CacheFactory.DISCORD_INTERACTION_DEDUP));
            assertEquals(60_000L, CacheFactory.maximumSizeFor(CacheFactory.DISCORD_INTERACTION_DEDUP, RestDiscordWebhook.DEDUP_WINDOW));
            assertEquals((long) CacheFactory.DISCORD_PEAK_DEDUP_KEYS_PER_SECOND * RestDiscordWebhook.DEDUP_WINDOW.toSeconds() * 2,
                    CacheFactory.maximumSizeFor(CacheFactory.DISCORD_INTERACTION_DEDUP, RestDiscordWebhook.DEDUP_WINDOW));
        }

        @Test
        @DisplayName("when every turn slot is taken, the command gets a private busy answer")
        void busy() throws Exception {
            when(interactions.triage(anyString(), anyString(), any())).thenReturn(new Triage(null, new Accepted(null, null, Instant.now())));
            when(interactions.dispatch(any())).thenReturn(false);
            JsonNode body = mapper.readTree((String) interact(command).getEntity());
            assertEquals(4, body.path("type").asInt());
            assertEquals(DiscordInteractionHandler.BUSY_TEXT, body.path("data").path("content").asText());
            assertEquals(64, body.path("data").path("flags").asInt(), "the busy answer is private");
        }

        @Test
        @DisplayName("the same interaction id is processed once")
        void deduplicates() {
            Accepted accepted = new Accepted(null, null, Instant.now());
            when(interactions.triage(anyString(), anyString(), any())).thenReturn(new Triage(null, accepted));
            interact(command);
            Response second = interact(command);
            assertEquals("{\"type\":5}", second.getEntity());
            verify(interactions, times(1)).triage(anyString(), anyString(), any());
            verify(interactions, times(1)).dispatch(any());
        }

        @Test
        @DisplayName("while shared state is unreachable (fail-closed de-duplication) the interaction is refused with 503, not run")
        void failsClosedWhenTheClusterIsUnreachable() {
            doThrow(new ClusterUnavailableException("NATS down")).when(dedupCache).putIfAbsent(any(), any());
            assertEquals(503, interact(command).getStatus());
            verify(interactions, never()).triage(anyString(), anyString(), any());
            verify(interactions, never()).dispatch(any());
            assertEquals(1.0, meters.counter("eddi_discord_requests_refused_total", "reason", "cluster_unavailable").count());
        }
    }

    @Nested
    @DisplayName("webhook events")
    class Events {

        private Response event(String body) {
            String ts = now();
            return webhook.events(APP, keys.sign(ts, body), ts, body.getBytes(StandardCharsets.UTF_8));
        }

        @Test
        void pingIs204() {
            assertEquals(204, event("{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":0}").getStatus());
            verifyNoInteractions(events);
        }

        @Test
        void anEventIs204AndDispatched() {
            String body = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{\"type\":\"APPLICATION_AUTHORIZED\"}}";
            assertEquals(204, event(body).getStatus());
            verify(events).dispatch(eq(APP), eq(keys.publicKeyHex()), any(JsonNode.class));
        }

        @Test
        void aBadSignatureGets401() {
            String body = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{}}";
            String ts = now();
            assertEquals(401, webhook.events(APP, DiscordTestKeys.generate().sign(ts, body), ts,
                    body.getBytes(StandardCharsets.UTF_8)).getStatus());
            verifyNoInteractions(events);
        }

        @Test
        void aReplayedDeliveryIsDispatchedOnce() {
            String body = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{\"type\":\"X\"}}";
            String ts = now();
            String sig = keys.sign(ts, body);
            webhook.events(APP, sig, ts, body.getBytes(StandardCharsets.UTF_8));
            webhook.events(APP, sig, ts, body.getBytes(StandardCharsets.UTF_8));
            verify(events, times(1)).dispatch(eq(APP), anyString(), any(JsonNode.class));
        }

        @Test
        @DisplayName("a replay is dropped, but a different event for the same application is still dispatched")
        void aDifferentEventForTheSameApplicationIsStillDispatched() {
            String first = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{\"type\":\"X\"}}";
            String second = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{\"type\":\"Y\"}}";
            String ts = now();
            webhook.events(APP, keys.sign(ts, first), ts, first.getBytes(StandardCharsets.UTF_8));
            webhook.events(APP, keys.sign(ts, first), ts, first.getBytes(StandardCharsets.UTF_8));
            webhook.events(APP, keys.sign(ts, second), ts, second.getBytes(StandardCharsets.UTF_8));
            verify(events, times(2)).dispatch(eq(APP), anyString(), any(JsonNode.class));
        }

        @Test
        @DisplayName("while shared state is unreachable an event is refused with 503, so Discord retries it")
        void anEventFailsClosedWhenTheClusterIsUnreachable() {
            doThrow(new ClusterUnavailableException("NATS down")).when(dedupCache).putIfAbsent(any(), any());
            String body = "{\"version\":1,\"application_id\":\"" + APP + "\",\"type\":1,\"event\":{\"type\":\"X\"}}";
            assertEquals(503, event(body).getStatus());
            verifyNoInteractions(events);
        }
    }
}
