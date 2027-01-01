/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.Call;
import ai.labs.eddi.integrations.discord.DiscordRestTransport.DiscordResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("DiscordRestTransport")
class DiscordRestTransportTest {

    private OutboundHttp http;
    private SimpleMeterRegistry meters;
    private AtomicReference<Instant> now;
    private List<Duration> sleeps;
    private DiscordRestTransport transport;
    private Clock clock;

    private static final Function<URI, ResolvedCredential> BOT = uri -> new ResolvedCredential("Authorization", "Bot t0k");

    @BeforeEach
    void setUp() {
        http = mock(OutboundHttp.class);
        meters = new SimpleMeterRegistry();
        now = new AtomicReference<>(Instant.ofEpochSecond(1_800_000_000L));
        sleeps = new ArrayList<>();
        clock = new Clock() {
            @Override
            public ZoneOffset getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        transport = new DiscordRestTransport(http, new ObjectMapper(), new DiscordMetrics(meters), clock, d -> {
            sleeps.add(d);
            now.set(now.get().plus(d));
        });
    }

    static OutboundResponse<String> response(int status, String body, Map<String, String> headers) {
        Map<String, List<String>> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        headers.forEach((k, v) -> map.put(k, List.of(v)));
        return new OutboundResponse<>(status, "", map, URI.create("https://discord.com/api/v10"), List.of(), body, false);
    }

    private static Call call(String breaker, String bucket) {
        return new Call("create_message", breaker, bucket, "POST", "/channels/987654321098765432/messages", Map.of("content", "hi"));
    }

    private double count(String name, String... tags) {
        var counter = meters.find(name).tags(tags).counter();
        return counter == null ? 0 : counter.count();
    }

    @Test
    @DisplayName("sends to the fixed host with the bot token, no SSRF lookup and no redirects")
    void sendsToTheFixedHost() throws Exception {
        when(http.<String>send(any(), any())).thenReturn(response(200, "{\"id\":\"1\"}", Map.of()));
        DiscordResponse result = transport.send(call("i", "b"), BOT);
        assertTrue(result.ok());
        var captor = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(captor.capture(), any());
        OutboundRequest request = captor.getValue();
        assertEquals(URI.create("https://discord.com/api/v10/channels/987654321098765432/messages"), request.uri());
        assertEquals(SsrfPolicy.NONE, request.ssrfOverride());
        assertEquals(RedirectPolicy.NEVER, request.redirectOverride());
        assertEquals(List.of("Bot t0k"), request.headers().get("Authorization"));
        assertEquals(1, count("eddi_discord_api_requests_total", "route", "create_message", "outcome", "ok"));
    }

    @Test
    void interactionWebhookCallsSendNoAuthorization() throws Exception {
        when(http.<String>send(any(), any())).thenReturn(response(200, "{}", Map.of()));
        transport.send(new Call("followup", "i", null, "POST", "/webhooks/111222333444555666/tok-en", Map.of()), null);
        var captor = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(captor.capture(), any());
        assertEquals(null, captor.getValue().headers().get("Authorization"));
    }

    @Test
    void refusesAPathThatIsNotOneTheAdapterBuilds() {
        for (String bad : List.of("/channels/1?x=2", "/channels/../oauth2", "channels/1", "/channels/a b", "//evil.example/x")) {
            assertThrows(IllegalArgumentException.class, () -> DiscordRestTransport.uri(bad), bad);
        }
    }

    @Test
    void aClientErrorIsReturnedWithDiscordsCode() throws Exception {
        when(http.<String>send(any(), any())).thenReturn(response(404, "{\"message\":\"Unknown Message\",\"code\":10008}", Map.of()));
        DiscordResponse result = transport.send(call("i", "b"), BOT);
        assertFalse(result.ok());
        assertEquals(10008, result.errorCode());
    }

    @Test
    void aServerErrorThrows() throws Exception {
        when(http.<String>send(any(), any())).thenReturn(response(502, "", Map.of()));
        assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "b"), BOT));
    }

    @Test
    void aNetworkErrorThrows() throws Exception {
        when(http.<String>send(any(), any())).thenThrow(new IOException("reset"));
        assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "b"), BOT));
        assertEquals(1, count("eddi_discord_api_requests_total", "route", "create_message", "outcome", "network"));
    }

    @Test
    @DisplayName("an unchecked refusal from the facade (it names the URI, so the interaction token) keeps neither its message nor its cause")
    void anUncheckedErrorDropsTheUri() throws Exception {
        when(http.<String>send(any(), any())).thenThrow(new IllegalStateException("refused https://discord.com/api/v10/webhooks/111/tok-en"));
        var thrown = assertThrows(DiscordDeliveryException.class,
                () -> transport.send(new Call("followup", "i", null, "POST", "/webhooks/111222333444555666/tok-en", Map.of()), null));
        assertFalse(thrown.getMessage().contains("tok-en"), thrown.getMessage());
        assertEquals(null, thrown.getCause());
    }

    @Nested
    @DisplayName("rate limits")
    class RateLimits {

        @Test
        @DisplayName("a global pause that starts while a call waits for its bucket holds that call back too")
        void rechecksTheGlobalPauseAfterTheBucketWait() throws Exception {
            AtomicBoolean interleaved = new AtomicBoolean();
            transport = new DiscordRestTransport(http, new ObjectMapper(), new DiscordMetrics(meters), clock, d -> {
                sleeps.add(d);
                now.set(now.get().plus(d));
                if (interleaved.compareAndSet(false, true)) {
                    // Another call meets a global 429 while this one sleeps.
                    assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-b"), BOT));
                }
            });
            when(http.<String>send(any(), any())).thenReturn(
                    response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "2")),
                    response(429, "{}", Map.of("Retry-After", "6", "X-RateLimit-Global", "true")),
                    response(200, "{}", Map.of()));
            transport.send(call("i", "bucket-a"), BOT);
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-a"), BOT));
            // The waiting call was not sent into the global pause.
            verify(http, times(2)).send(any(), any());
        }

        @Test
        @DisplayName("a short 429 is retried once after Retry-After")
        void retriesAShort429Once() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(429, "{}", Map.of("Retry-After", "1.5")),
                    response(200, "{}", Map.of()));
            assertTrue(transport.send(call("i", "b"), BOT).ok());
            assertEquals(List.of(Duration.ofMillis(1500)), sleeps);
            verify(http, times(2)).send(any(), any());
        }

        @Test
        void aSecond429Throws() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(429, "{}", Map.of("Retry-After", "1")));
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "b"), BOT));
            verify(http, times(2)).send(any(), any());
        }

        @Test
        void aLong429IsNotWaitedFor() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(429, "{}", Map.of("Retry-After", "60")));
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "b"), BOT));
            verify(http, times(1)).send(any(), any());
            assertEquals(List.of(), sleeps);
        }

        @Test
        @DisplayName("an exhausted bucket waits for its reset before the next call")
        void exhaustedBucketWaits() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(
                    response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "2")),
                    response(200, "{}", Map.of()));
            transport.send(call("i", "bucket-a"), BOT);
            transport.send(call("i", "bucket-a"), BOT);
            assertEquals(List.of(Duration.ofSeconds(2)), sleeps);
        }

        @Test
        @DisplayName("the last remaining request of a bucket is reserved: a call that arrives while it is out is not admitted")
        void theLastRequestIsReservedBeforeItsAnswer() throws Exception {
            int[] sent = {0};
            when(http.<String>send(any(), any())).thenAnswer(invocation -> {
                int n = sent[0]++;
                if (n == 0) {
                    return response(200, "{}", Map.of("X-RateLimit-Remaining", "1", "X-RateLimit-Reset-After", "60"));
                }
                if (n == 1) {
                    // the one remaining request is out: a second caller must not take it too
                    assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-r"), BOT));
                    return response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "60"));
                }
                return response(200, "{}", Map.of());
            });
            transport.send(call("i", "bucket-r"), BOT);
            transport.send(call("i", "bucket-r"), BOT);
            assertEquals(2, sent[0], "the refused caller never reached Discord");
        }

        @Test
        @DisplayName("an older overlapping answer with remaining capacity does not reopen an exhausted bucket")
        void overlappingAnswerKeepsTheExhaustion() throws Exception {
            int[] sent = {0};
            when(http.<String>send(any(), any())).thenAnswer(invocation -> {
                if (sent[0]++ == 0) {
                    // while this call is in flight, a second one on the same bucket finishes
                    // first and exhausts it
                    when(http.<String>send(any(), any())).thenReturn(
                            response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "2")),
                            response(200, "{}", Map.of()));
                    transport.send(call("i", "bucket-a"), BOT);
                    return response(200, "{}", Map.of("X-RateLimit-Remaining", "1", "X-RateLimit-Reset-After", "2"));
                }
                return response(200, "{}", Map.of());
            });
            transport.send(call("i", "bucket-a"), BOT);
            transport.send(call("i", "bucket-a"), BOT);
            assertEquals(List.of(Duration.ofSeconds(2)), sleeps);
        }

        @Test
        @DisplayName("an older overlapping answer that also reports zero does not shorten the exhaustion a newer one set")
        void anOlderZeroDoesNotShortenTheExhaustion() throws Exception {
            int[] sent = {0};
            when(http.<String>send(any(), any())).thenAnswer(invocation -> {
                if (sent[0]++ == 0) {
                    // the newer window answers while this call is still in flight
                    when(http.<String>send(any(), any())).thenReturn(
                            response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "3")),
                            response(200, "{}", Map.of()));
                    transport.send(call("i", "bucket-a"), BOT);
                    return response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "1"));
                }
                return response(200, "{}", Map.of());
            });
            transport.send(call("i", "bucket-a"), BOT);
            transport.send(call("i", "bucket-a"), BOT);
            assertEquals(List.of(Duration.ofSeconds(3)), sleeps, "the newer, later deadline stands");
        }

        @Test
        void anotherBucketDoesNotWait() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(
                    response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "2")),
                    response(200, "{}", Map.of()));
            transport.send(call("i", "bucket-a"), BOT);
            transport.send(call("i", "bucket-b"), BOT);
            assertEquals(List.of(), sleeps);
        }

        @Test
        @DisplayName("a bucket exhausted for longer than the wait limit fails without a request")
        void longExhaustionFailsUnsent() throws Exception {
            when(http.<String>send(any(), any()))
                    .thenReturn(response(200, "{}", Map.of("X-RateLimit-Remaining", "0", "X-RateLimit-Reset-After", "30")));
            transport.send(call("i", "bucket-a"), BOT);
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-a"), BOT));
            verify(http, times(1)).send(any(), any());
        }

        @Test
        @DisplayName("a global 429 pauses every bucket")
        void global429PausesAll() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(429, "{}", Map.of("Retry-After", "30", "X-RateLimit-Global", "true")));
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "a"), BOT));
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("j", "other"), BOT));
            verify(http, times(1)).send(any(), any());
        }

        @Test
        @DisplayName("a global 429 pauses the bot that met it, not another bot and not an interaction-webhook call")
        void globalPauseIsPerBot() throws Exception {
            Function<URI, ResolvedCredential> otherBot = uri -> new ResolvedCredential("Authorization", "Bot other");
            when(http.<String>send(any(), any())).thenReturn(response(429, "{}", Map.of("Retry-After", "65", "X-RateLimit-Global", "true")),
                    response(200, "{}", Map.of()), response(200, "{}", Map.of()));
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "a"), BOT));
            assertTrue(transport.send(call("j", "other"), otherBot).ok());
            assertTrue(transport.send(new Call("followup", "i", null, "POST", "/webhooks/111222333444555666/tok-en", Map.of()), null).ok());
            verify(http, times(3)).send(any(), any());
        }

        @Test
        @DisplayName("a resource 429 that still reports remaining capacity holds its bucket for the Retry-After")
        void resourceLimitHoldsItsBucket() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(
                    response(429, "{}", Map.of("Retry-After", "60", "X-RateLimit-Remaining", "9", "X-RateLimit-Reset-After", "1")),
                    response(200, "{}", Map.of("X-RateLimit-Remaining", "9", "X-RateLimit-Reset-After", "1")));
            assertTrue(assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-a"), BOT)).isNotApplied(),
                    "a rate limit definitely refused the call");
            assertTrue(assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "bucket-a"), BOT)).isNotApplied());
            verify(http, times(1)).send(any(), any());
            // another bucket is unaffected
            assertTrue(transport.send(call("i", "bucket-b"), BOT).ok());
        }
    }

    @Nested
    @DisplayName("overlapping global limits")
    class OverlappingGlobalLimits {

        @Test
        @DisplayName("of two in-flight global 429s the longer deadline holds, whichever answer is recorded last")
        void theLongerGlobalDeadlineWins() throws Exception {
            AtomicInteger calls = new AtomicInteger();
            when(http.<String>send(any(), any())).thenAnswer(inv -> {
                if (calls.getAndIncrement() == 0) {
                    // while the first call is in flight, a second one meets the longer global limit
                    assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "b"), BOT));
                    return response(429, "{}", Map.of("Retry-After", "40", "X-RateLimit-Global", "true"));
                }
                return response(429, "{}", Map.of("Retry-After", "120", "X-RateLimit-Global", "true"));
            });
            assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "a"), BOT));
            // 60 seconds on: past the shorter deadline, inside the longer one
            now.set(now.get().plusSeconds(60));
            var refused = assertThrows(DiscordDeliveryException.class, () -> transport.send(call("i", "c"), BOT));
            assertTrue(refused.getMessage().contains("rate-limited") || refused.getMessage().contains("exhausted"), refused.getMessage());
            verify(http, times(2)).send(any(), any());
        }
    }

    @Nested
    @DisplayName("circuit breaker")
    class Breaker {

        @Test
        @DisplayName("five 401/403 answers in a row stop the integration's calls")
        void opensAfterFiveFailures() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(401, "{}", Map.of()));
            for (int i = 0; i < DiscordCircuitBreaker.FAILURE_THRESHOLD; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            var refused = assertThrows(DiscordDeliveryException.class, () -> transport.send(call("tenant-a", null), BOT));
            assertTrue(refused.isCircuitOpen());
            verify(http, times(DiscordCircuitBreaker.FAILURE_THRESHOLD)).send(any(), any());
            assertEquals(1, count("eddi_discord_circuit_opened_total"));
            assertEquals(1, count("eddi_discord_api_requests_total", "route", "create_message", "outcome", "circuit_open"));
        }

        @Test
        @DisplayName("one integration's breaker does not stop another's")
        void isPerIntegration() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(403, "{}", Map.of()));
            for (int i = 0; i < DiscordCircuitBreaker.FAILURE_THRESHOLD; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            assertFalse(transport.allows("tenant-a"));
            assertTrue(transport.allows("tenant-b"));
            transport.send(call("tenant-b", null), BOT);
        }

        @Test
        void aSuccessResetsTheCount() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(401, "{}", Map.of()), response(401, "{}", Map.of()),
                    response(401, "{}", Map.of()), response(401, "{}", Map.of()), response(200, "{}", Map.of()),
                    response(401, "{}", Map.of()));
            for (int i = 0; i < 6; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            assertTrue(transport.allows("tenant-a"));
        }

        @Test
        @DisplayName("after the open period a probe goes out, and one more failure re-opens at once")
        void probesAfterTheOpenPeriod() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(401, "{}", Map.of()));
            for (int i = 0; i < DiscordCircuitBreaker.FAILURE_THRESHOLD; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
            assertTrue(transport.allows("tenant-a"));
            transport.send(call("tenant-a", null), BOT);
            assertFalse(transport.allows("tenant-a"));
            assertEquals(2, count("eddi_discord_circuit_opened_total"));
        }

        @Test
        @DisplayName("interaction-webhook calls neither count nor are blocked: they carry their own token")
        void webhookCallsAreOutsideTheBreaker() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(401, "{}", Map.of()));
            Call webhook = new Call("followup", "tenant-a", null, "POST", "/webhooks/111222333444555666/tok", Map.of());
            for (int i = 0; i < 10; i++) {
                transport.send(webhook, null);
            }
            assertTrue(transport.allows("tenant-a"));
            for (int i = 0; i < DiscordCircuitBreaker.FAILURE_THRESHOLD; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            assertFalse(transport.allows("tenant-a"));
            when(http.<String>send(any(), any())).thenReturn(response(200, "{}", Map.of()));
            assertTrue(transport.send(webhook, null).ok());
        }

        @Test
        @DisplayName("a 404 between 401s does not close the breaker; only a success does")
        void onlySuccessCloses() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(401, "{}", Map.of()), response(404, "{}", Map.of()),
                    response(401, "{}", Map.of()), response(404, "{}", Map.of()), response(401, "{}", Map.of()),
                    response(401, "{}", Map.of()), response(401, "{}", Map.of()));
            for (int i = 0; i < 7; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            assertFalse(transport.allows("tenant-a"));
        }

        @Test
        @DisplayName("a network failure on a webhook call does not carry the URI (and its token) as a cause")
        void networkFailureCarriesNoCause() throws Exception {
            when(http.<String>send(any(), any())).thenThrow(new IOException("timeout for https://discord.com/api/v10/webhooks/1/secret-token"));
            var e = assertThrows(DiscordDeliveryException.class,
                    () -> transport.send(new Call("followup", "i", null, "POST", "/webhooks/111222333444555666/secret-token", Map.of()), null));
            assertEquals(null, e.getCause());
            assertFalse(e.getMessage().contains("secret-token"));
        }

        @Test
        void otherClientErrorsDoNotCount() throws Exception {
            when(http.<String>send(any(), any())).thenReturn(response(404, "{}", Map.of()));
            for (int i = 0; i < 10; i++) {
                transport.send(call("tenant-a", null), BOT);
            }
            assertTrue(transport.allows("tenant-a"));
            verify(http, times(10)).send(any(), any());
        }
    }
}
