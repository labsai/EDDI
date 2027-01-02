/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.OutboundTimeoutException;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import ai.labs.eddi.integrations.channels.RequestDelivery;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TeamsConnectorClientTest {

    static final String SERVICE_URL = "https://smba.trafficmanager.net/emea/";

    private OutboundHttp http;
    private ChannelConnectionCredentials credentials;
    private final AtomicLong now = new AtomicLong(1_000_000);
    private final List<Long> sleeps = new ArrayList<>();
    private TeamsConnectorClient client;
    private ChannelIntegrationConfiguration integration;

    @BeforeEach
    void setUp() {
        http = mock(OutboundHttp.class);
        credentials = mock(ChannelConnectionCredentials.class);
        when(credentials.resolve(any(), any())).thenReturn(new ResolvedCredential("Authorization", "Bearer t"));
        client = new TeamsConnectorClient(http, credentials, new ObjectMapper(), now::get, millis -> {
            sleeps.add(millis);
            now.addAndGet(millis);
        });
        integration = new ChannelIntegrationConfiguration();
        integration.setName("teams");
        integration.setPlatformConfig(Map.of("appId", "11111111-2222-3333-4444-555555555555"));
    }

    @SuppressWarnings("unchecked")
    private void respond(int... statuses) throws Exception {
        var stubbing = when(http.send(any(OutboundRequest.class), any(BodyMode.class)));
        for (int status : statuses) {
            stubbing = stubbing.thenReturn(new OutboundResponse<>(status, "", Map.of(), URI.create(SERVICE_URL), List.of(),
                    "{\"id\":\"m" + status + "\"}", false));
        }
    }

    @Test
    @DisplayName("a reply goes to the conversation's activity, with a credential resolved for that URL")
    void reply() throws Exception {
        respond(201);
        assertEquals("m201", client.sendText(integration, SERVICE_URL, "19:a@thread.tacv2;messageid=1", "act 1", "hi"));
        URI expected = URI.create(SERVICE_URL + "v3/conversations/19%3Aa%40thread.tacv2%3Bmessageid%3D1/activities/act%201");
        verify(credentials).resolve(integration, expected);
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(request.capture(), any());
        assertEquals(expected, request.getValue().uri());
    }

    @Test
    @DisplayName("429, 412, 502 and 504 are retried with backoff; the credential is resolved per attempt")
    void retries() throws Exception {
        respond(429, 412, 502, 200);
        client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        verify(credentials, times(4)).resolve(any(), any());
        assertEquals(3, sleeps.size());
        assertTrue(sleeps.get(0) >= 1_600 && sleeps.get(0) <= 2_400, "first backoff around 2 s: " + sleeps);
    }

    @Test
    @DisplayName("retries give up after three; other errors are not retried")
    void givesUp() throws Exception {
        respond(504, 504, 504, 504);
        assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:1", null, "hi"));
        verify(http, times(4)).send(any(), any());
        respond(403);
        assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:2", null, "hi"));
    }

    @Test
    @DisplayName("eight sends in one second wait for the 7/s window")
    void pacingPerSecond() throws Exception {
        respond(200);
        for (int i = 0; i < 8; i++) {
            client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        }
        assertEquals(1, sleeps.size());
        assertTrue(sleeps.get(0) <= 1_001);
    }

    @Test
    @DisplayName("a connection lost after the request may have left is not retried: Teams may have posted the message")
    void lostConnectionIsNotRetried() throws Exception {
        // The JDK client raises SSLHandshakeException also after the server has read
        // the
        // whole request (a TLS 1.2 renegotiation that fails), so it proves nothing.
        for (IOException lost : List.of(new IOException("Connection reset"), new HttpTimeoutException("request timed out"),
                new OutboundTimeoutException("Body read timeout exceeded"), new IOException("send failed", new SocketException("Broken pipe")),
                new SSLHandshakeException("Remote host terminated the handshake"))) {
            reset(http);
            when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenThrow(lost);
            var failure = assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:1", null, "hi"));
            assertTrue(failure.isOutcomeUnknown());
            verify(http, times(1)).send(any(), any());
        }
        assertEquals(List.of(), sleeps);
    }

    @Test
    @DisplayName("a connection that was never made is retried like a busy service")
    void refusedConnectionIsRetried() throws Exception {
        when(http.send(any(OutboundRequest.class), any(BodyMode.class)))
                .thenThrow(new ConnectException("refused"))
                .thenThrow(new HttpConnectTimeoutException("connect timed out"))
                .thenThrow(new IOException("send failed", new UnknownHostException("smba")))
                .thenReturn(new OutboundResponse<>(200, "", Map.of(), URI.create(SERVICE_URL), List.of(), "{}", false));
        client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        verify(http, times(4)).send(any(), any());

        reset(http);
        when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenThrow(new ConnectException("refused"));
        var failure = assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:2", null, "hi"));
        assertFalse(failure.isOutcomeUnknown(), "nothing was sent");
        verify(http, times(4)).send(any(), any());
    }

    @Test
    @DisplayName("the hourly cap refuses instead of waiting")
    void hourlyCap() {
        for (int i = 0; i < 1_800; i++) {
            client.pace("k");
            now.addAndGet(1_000);
        }
        assertThrows(TeamsDeliveryException.class, () -> client.pace("k"));
    }

    @Test
    void serviceUrlMustBeHttps() {
        assertThrows(TeamsDeliveryException.class, () -> TeamsConnectorClient.activityUri("http://smba.trafficmanager.net/", "a:1", null));
        assertThrows(TeamsDeliveryException.class, () -> TeamsConnectorClient.activityUri("https://u:p@host/", "a:1", null));
    }

    @Test
    void chunking() {
        assertEquals(List.of(), TeamsConnectorClient.chunk(" "));
        String longText = "x".repeat(TeamsConnectorClient.MAX_CHUNK_CHARS) + "y";
        var chunks = TeamsConnectorClient.chunk(longText);
        assertEquals(2, chunks.size());
        assertEquals(longText, String.join("", chunks));
        String lines = ("a".repeat(15_000) + "\n").repeat(3);
        var lineChunks = TeamsConnectorClient.chunk(lines);
        assertTrue(lineChunks.get(0).endsWith("\n"));
        assertEquals(lines, String.join("", lineChunks));
        String emoji = "x".repeat(TeamsConnectorClient.MAX_CHUNK_CHARS - 1) + "😀";
        assertEquals(emoji, String.join("", TeamsConnectorClient.chunk(emoji)));
        assertTrue(Character.isHighSurrogate(TeamsConnectorClient.chunk(emoji).get(1).charAt(0)));
    }

    @Test
    @DisplayName("messages are sent as extendedmarkdown")
    void textFormat() throws Exception {
        respond(200);
        client.sendText(integration, SERVICE_URL, "a:1", null, "**hi**");
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(request.capture(), any());
        assertTrue(String.valueOf(request.getValue().body()).contains("extendedmarkdown"), String.valueOf(request.getValue().body()));
    }

    @SuppressWarnings("unchecked")
    private void respondWithRetryAfter(String seconds) throws Exception {
        when(http.send(any(OutboundRequest.class), any(BodyMode.class)))
                .thenReturn(new OutboundResponse<>(429, "", Map.of("Retry-After", List.of(seconds)), URI.create(SERVICE_URL), List.of(), "", false))
                .thenReturn(new OutboundResponse<>(200, "", Map.of(), URI.create(SERVICE_URL), List.of(), "{\"id\":\"m\"}", false));
    }

    @Test
    @DisplayName("Retry-After is a floor: the wait is never shorter than the service asked")
    void retryAfterIsAFloor() throws Exception {
        for (int i = 0; i < 20; i++) {
            sleeps.clear();
            reset(http);
            respondWithRetryAfter("10");
            client.sendText(integration, SERVICE_URL, "a:" + i, null, "hi");
            assertTrue(sleeps.get(0) >= 10_000 && sleeps.get(0) <= 12_000, "waited " + sleeps);
        }
        // past the general backoff cap, but inside the delivery budget
        sleeps.clear();
        reset(http);
        respondWithRetryAfter("45");
        client.sendText(integration, SERVICE_URL, "a:x", null, "hi");
        assertTrue(sleeps.get(0) >= 45_000 && sleeps.get(0) <= 54_000, "waited " + sleeps);
    }

    @Test
    @DisplayName("a Retry-After past the delivery deadline gives up rather than retrying early; a huge value does not wrap")
    void retryAfterPastTheDeadline() throws Exception {
        // no jitter: a Retry-After past the budget must give up on its own, not because
        // jitter adds to it
        client.jitter = () -> 0;
        for (String asked : List.of("61", "9223372036854776", "99999999999999999999",
                DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now.get() + 61_000).atZone(ZoneOffset.UTC)))) {
            sleeps.clear();
            reset(http);
            respondWithRetryAfter(asked);
            assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:" + asked, null, "hi"));
            assertTrue(sleeps.isEmpty(), asked + " slept " + sleeps);
            verify(http, times(1)).send(any(), any());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("waits and attempts together stay inside one delivery budget")
    void oneBudgetPerActivity() throws Exception {
        var limited = new OutboundResponse<>(429, "", Map.of("Retry-After", List.of("40")), URI.create(SERVICE_URL), List.of(), "", false);
        when(http.send(any(OutboundRequest.class), any(BodyMode.class))).thenReturn(limited, limited,
                new OutboundResponse<>(200, "", Map.of(), URI.create(SERVICE_URL), List.of(), "{\"id\":\"m\"}", false));
        // 40 s fits the 60 s budget once; a second 40 s wait would end past it
        assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:1", null, "hi"));
        assertEquals(1, sleeps.size(), "slept " + sleeps);
        verify(http, times(2)).send(any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("each attempt's timeout is the shorter of the default and the budget left")
    void attemptTimeoutShrinks() throws Exception {
        when(http.send(any(OutboundRequest.class), any(BodyMode.class)))
                .thenReturn(new OutboundResponse<>(429, "", Map.of("Retry-After", List.of("46")), URI.create(SERVICE_URL), List.of(), "", false))
                .thenReturn(new OutboundResponse<>(200, "", Map.of(), URI.create(SERVICE_URL), List.of(), "{\"id\":\"m\"}", false));
        client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http, times(2)).send(request.capture(), any());
        assertEquals(OutboundHttp.DEFAULT_REQUEST_TIMEOUT, request.getAllValues().get(0).timeoutOverride());
        long left = 60_000 - sleeps.get(0);
        assertEquals(Duration.ofMillis(left), request.getAllValues().get(1).timeoutOverride());
        // The answer's body shares the same budget, with a second at least.
        ArgumentCaptor<BodyMode<String>> mode = ArgumentCaptor.forClass(BodyMode.class);
        verify(http, times(2)).send(any(), mode.capture());
        assertEquals(Duration.ofSeconds(60).minus(OutboundHttp.DEFAULT_REQUEST_TIMEOUT), mode.getAllValues().get(0).readBudget());
        assertEquals(Duration.ofMillis(TeamsConnectorClient.MIN_BODY_WAIT_MS), mode.getAllValues().get(1).readBudget());
    }

    @Test
    @DisplayName("an HTTP-date Retry-After is a floor too; an unreadable one falls back to the computed backoff")
    void retryAfterAsADate() throws Exception {
        String inThirty = DateTimeFormatter.RFC_1123_DATE_TIME.format(Instant.ofEpochMilli(now.get() + 30_000).atZone(ZoneOffset.UTC));
        respondWithRetryAfter(inThirty);
        client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        assertTrue(sleeps.get(0) >= 30_000 && sleeps.get(0) <= 36_000, "waited " + sleeps);
        assertEquals(-1, TeamsConnectorClient.retryAfterMillis("soon", now.get()));
        assertEquals(5_000, TeamsConnectorClient.retryAfterMillis("0000000000000000000005", now.get()), "leading zeros do not make it long");
        assertEquals(0, TeamsConnectorClient.retryAfterMillis("0000000000000000000000", now.get()));
        assertEquals(0, TeamsConnectorClient.retryAfterMillis("Thu, 01 Jan 1970 00:00:00 GMT", now.get()));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the token fetch spends the same delivery budget as the attempt")
    void tokenFetchSpendsTheBudget() throws Exception {
        when(credentials.resolve(any(), any())).thenAnswer(inv -> {
            now.addAndGet(50_000);
            return new ResolvedCredential("Authorization", "Bearer t");
        });
        respond(200);
        client.sendText(integration, SERVICE_URL, "a:1", null, "hi");
        ArgumentCaptor<OutboundRequest> request = ArgumentCaptor.forClass(OutboundRequest.class);
        verify(http).send(request.capture(), any());
        assertEquals(Duration.ofSeconds(10), request.getValue().timeoutOverride());
    }

    @Test
    @DisplayName("a cyclic cause chain ends the search rather than looping")
    void cyclicCauseChain() {
        var a = new IOException("a");
        var b = new IOException("b", a);
        a.initCause(b);
        assertTrue(RequestDelivery.mayHaveBeenAccepted(a));
    }

    @Test
    @DisplayName("a pacing wait that would end past the deadline is refused, not started")
    void pacingRespectsTheDeadline() {
        for (int i = 0; i < 7; i++) {
            client.pace("k");
        }
        assertThrows(TeamsDeliveryException.class, () -> client.pace("k", now.get() + 500));
        assertTrue(sleeps.isEmpty());
        client.pace("k", now.get() + 5_000);
        assertEquals(1, sleeps.size());
    }

    @Test
    @DisplayName("a retry is paced like a first send: it cannot pass the hourly cap")
    void retriesArePaced() throws Exception {
        String key = TeamsConnectorClient.paceKey(integration, "a:1");
        for (int i = 0; i < 1_799; i++) {
            client.pace(key);
            now.addAndGet(1_000);
        }
        respond(429, 200);
        assertThrows(TeamsDeliveryException.class, () -> client.sendText(integration, SERVICE_URL, "a:1", null, "hi"));
        verify(http, times(1)).send(any(), any());
    }
}
