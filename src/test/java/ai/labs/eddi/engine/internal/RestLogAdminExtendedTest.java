/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.runtime.InstanceIdProducer;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.mockito.Mockito.clearInvocations;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Extended tests for {@link RestLogAdmin} — covers the live listener callback,
 * filter logic, and sendEvent error handling.
 */
class RestLogAdminExtendedTest {

    private BoundedLogStore boundedLogStore;
    private IDatabaseLogs databaseLogs;
    private InstanceIdProducer instanceIdProducer;
    private RestLogAdmin restLogAdmin;

    @BeforeEach
    void setUp() throws Exception {
        boundedLogStore = mock(BoundedLogStore.class);
        databaseLogs = mock(IDatabaseLogs.class);
        instanceIdProducer = mock(InstanceIdProducer.class);
        restLogAdmin = new RestLogAdmin(boundedLogStore, databaseLogs, instanceIdProducer);
    }

    // ─── Live listener filter logic ─────────────────────────

    @Nested
    @DisplayName("streamLogs listener callback")
    class ListenerCallback {

        private SseEventSink eventSink;
        private Sse sse;
        @SuppressWarnings("unchecked")
        private Consumer<LogEntry> capturedListener;

        @BeforeEach
        void setUp() throws Exception {
            eventSink = mock(SseEventSink.class);
            sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            var event = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().name(anyString()).mediaType(any()).data(any(Class.class), any()).build()).thenReturn(event);
            when(eventSink.send(any(OutboundSseEvent.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(eventSink.isClosed()).thenReturn(false);
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());
            when(boundedLogStore.addListener(any())).thenReturn("listener-1");

            restLogAdmin.streamLogs("agent-1", "conv-1", "WARN", eventSink, sse);
            // The opening comment, and nothing else: the tests below count from here.
            verify(eventSink).send(any(OutboundSseEvent.class));
            clearInvocations(eventSink);

            var captor = ArgumentCaptor.forClass(Consumer.class);
            verify(boundedLogStore).addListener(captor.capture());
            capturedListener = captor.getValue();
        }

        @Test
        @DisplayName("should skip event when sink is closed")
        void skipsWhenClosed() throws Exception {
            when(eventSink.isClosed()).thenReturn(true);

            var entry = logEntry("agent-1", "conv-1", "WARN");
            capturedListener.accept(entry);

            verify(eventSink, never()).send(any(OutboundSseEvent.class));
        }

        @Test
        @DisplayName("should skip event when agentId doesn't match")
        void filtersAgentId() throws Exception {
            var entry = logEntry("other-agent", "conv-1", "WARN");
            capturedListener.accept(entry);

            verify(eventSink, never()).send(any(OutboundSseEvent.class));
        }

        @Test
        @DisplayName("should skip event when conversationId doesn't match")
        void filtersConversationId() throws Exception {
            var entry = logEntry("agent-1", "other-conv", "WARN");
            capturedListener.accept(entry);

            verify(eventSink, never()).send(any(OutboundSseEvent.class));
        }

        @Test
        @DisplayName("should skip event when level doesn't meet minimum")
        void filtersLevel() throws Exception {
            when(boundedLogStore.meetsMinimumLevel("DEBUG", "WARN")).thenReturn(false);

            var entry = logEntry("agent-1", "conv-1", "DEBUG");
            capturedListener.accept(entry);

            verify(eventSink, never()).send(any(OutboundSseEvent.class));
        }

        @Test
        @DisplayName("should send event when all filters pass")
        void sendsWhenFiltersPass() throws Exception {
            when(boundedLogStore.meetsMinimumLevel("ERROR", "WARN")).thenReturn(true);

            var entry = logEntry("agent-1", "conv-1", "ERROR");
            capturedListener.accept(entry);

            verify(eventSink, atLeastOnce()).send(any(OutboundSseEvent.class));
        }
    }

    // ─── sendEvent error handling ───────────────────────────

    @Nested
    @DisplayName("sendEvent error handling")
    class SendEventErrors {

        @Test
        @DisplayName("should handle exception in sendEvent gracefully")
        void handlesSendException() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(sse.newEventBuilder().name(anyString()).mediaType(any()).data(any(Class.class), any()).build())
                    .thenThrow(new RuntimeException("Build failed"));
            when(eventSink.isClosed()).thenReturn(false);

            // Initial batch with one entry
            var entry = logEntry("agent-1", null, "INFO");
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of(entry));
            when(boundedLogStore.addListener(any())).thenReturn("listener-err");

            // Should not throw
            assertDoesNotThrow(() -> restLogAdmin.streamLogs(null, null, null, eventSink, sse));
        }
    }

    // ─── Multiple initial entries sent in reverse ───────────

    @Nested
    @DisplayName("Initial batch ordering")
    class InitialBatch {

        @Test
        @DisplayName("should send initial entries in reverse order (newest first)")
        void sendsInReverseOrder() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class);
            var builder = mock(OutboundSseEvent.Builder.class);
            var event = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder()).thenReturn(builder);
            when(builder.name(anyString())).thenReturn(builder);
            when(builder.mediaType(any())).thenReturn(builder);
            when(builder.data(any(Class.class), any())).thenReturn(builder);
            when(builder.build()).thenReturn(event);
            when(eventSink.send(any(OutboundSseEvent.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(eventSink.isClosed()).thenReturn(false); // keep open so the initial batch can be sent

            var entry1 = logEntry("a1", null, "INFO");
            var entry2 = logEntry("a2", null, "WARN");
            var entry3 = logEntry("a3", null, "ERROR");
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt()))
                    .thenReturn(List.of(entry1, entry2, entry3));
            when(boundedLogStore.addListener(any())).thenReturn("listener-3");

            restLogAdmin.streamLogs(null, null, null, eventSink, sse);

            // Verify order: entry3, then entry2, then entry1
            var inOrder = inOrder(builder);
            inOrder.verify(builder).data(eq(LogEntry.class), eq(entry3));
            inOrder.verify(builder).data(eq(LogEntry.class), eq(entry2));
            inOrder.verify(builder).data(eq(LogEntry.class), eq(entry1));
            verify(eventSink, times(3)).send(event);
        }
    }

    // ─── Heartbeat tests ────────────────────────────────────

    @Nested
    @DisplayName("Heartbeat")
    class Heartbeat {

        @Test
        @DisplayName("should send heartbeat comment event when idle")
        void shouldSendHeartbeatWhenIdle() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(eventSink.isClosed()).thenReturn(false);
            when(eventSink.send(any())).thenReturn(CompletableFuture.completedFuture(null));

            var heartbeatEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().comment("heartbeat").build()).thenReturn(heartbeatEvent);

            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());
            when(boundedLogStore.addListener(any())).thenReturn("listener-hb");

            long t0 = System.currentTimeMillis();
            var time = new AtomicLong(t0);
            var admin = new RestLogAdmin(boundedLogStore, databaseLogs, instanceIdProducer, time::get);

            admin.streamLogs(null, null, null, eventSink, sse);

            // Advance time by 20 seconds (exceeds 15s heartbeat interval)
            time.set(t0 + 20_000L);

            try {
                // Verify heartbeat is sent within 5s (allows Thread.sleep(2000) + scheduling)
                verify(eventSink, timeout(5000).atLeastOnce()).send(heartbeatEvent);
            } finally {
                when(eventSink.isClosed()).thenReturn(true);
            }
        }

        @Test
        @DisplayName("should not send heartbeat when recent events sent")
        void shouldNotSendHeartbeatWhenRecentEventsSent() throws InterruptedException {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(eventSink.isClosed()).thenReturn(false);
            when(eventSink.send(any())).thenReturn(CompletableFuture.completedFuture(null));

            var heartbeatEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().comment("heartbeat").build()).thenReturn(heartbeatEvent);

            var logEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().name("log").mediaType(any()).data(any(Class.class), any()).build()).thenReturn(logEvent);

            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());

            var captor = ArgumentCaptor.forClass(Consumer.class);
            when(boundedLogStore.addListener(captor.capture())).thenReturn("listener-hb");

            // Clock advances past 15s threshold, but a log event at t0+18s keeps
            // lastEventTime fresh
            long t0 = System.currentTimeMillis();
            var time = new AtomicLong(t0);
            var admin = new RestLogAdmin(boundedLogStore, databaseLogs, instanceIdProducer, time::get);

            admin.streamLogs(null, null, null, eventSink, sse);

            @SuppressWarnings("unchecked")
            Consumer<LogEntry> listener = captor.getValue();

            // Advance to 18s — send a log event which updates lastEventTime to t0+18s
            time.set(t0 + 18_000L);
            listener.accept(logEntry("agent-1", "conv-1", "INFO"));

            // Advance to 20s — only 2s since last event, well below 15s threshold
            time.set(t0 + 20_000L);

            try {
                Thread.sleep(2500);
                // (t0+20_000) - (t0+18_000) = 2_000 < 15_000 → no heartbeat
                verify(eventSink, never()).send(heartbeatEvent);
            } finally {
                when(eventSink.isClosed()).thenReturn(true);
            }
        }

        @Test
        @DisplayName("should stop heartbeat when sink closed")
        void shouldStopHeartbeatWhenSinkClosed() throws InterruptedException {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(eventSink.isClosed()).thenReturn(true);

            var heartbeatEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().comment("heartbeat").build()).thenReturn(heartbeatEvent);

            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());
            when(boundedLogStore.addListener(any())).thenReturn("listener-hb");

            restLogAdmin.streamLogs(null, null, null, eventSink, sse);

            Thread.sleep(2500);
            // Only the opening comment, written by the request itself.
            verify(eventSink, never()).send(heartbeatEvent);
            verify(eventSink, times(1)).send(any());
        }
    }

    @Nested
    @DisplayName("Token expiry")
    class TokenExpiry {

        @Test
        @DisplayName("stops delivering and closes the stream once the opening access token has expired")
        void streamEndsWithTheToken() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(eventSink.isClosed()).thenReturn(false);
            when(eventSink.send(any())).thenReturn(CompletableFuture.completedFuture(null));
            var logEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().name("log").mediaType(any()).data(any(Class.class), any()).build()).thenReturn(logEvent);
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());
            var captor = ArgumentCaptor.forClass(Consumer.class);
            when(boundedLogStore.addListener(captor.capture())).thenReturn("listener-exp");

            long t0 = System.currentTimeMillis();
            var time = new AtomicLong(t0);
            var admin = new RestLogAdmin(boundedLogStore, databaseLogs, instanceIdProducer, time::get);
            var identity = mock(SecurityIdentity.class);
            var jwt = mock(JsonWebToken.class);
            // Expires 60 s after the stream opens (JWT exp is in seconds).
            when(jwt.getExpirationTime()).thenReturn(t0 / 1000L + 60L);
            when(identity.getPrincipal()).thenReturn(jwt);
            admin.identity = identity;

            admin.streamLogs(null, null, null, eventSink, sse);
            @SuppressWarnings("unchecked")
            Consumer<LogEntry> listener = captor.getValue();

            listener.accept(logEntry("agent-1", "conv-1", "INFO"));
            verify(eventSink, times(1)).send(logEvent);

            time.set(t0 + 61_000L);
            listener.accept(logEntry("agent-1", "conv-1", "INFO"));
            verify(eventSink, times(1)).send(logEvent);

            verify(boundedLogStore, timeout(5000)).removeListener("listener-exp");
            verify(eventSink, timeout(5000)).close();
        }
    }

    @Nested
    @DisplayName("Token expiry during the initial batch")
    class InitialBatchExpiry {

        @Test
        @DisplayName("stops sending the initial batch as soon as the token has expired")
        void initialBatchStopsAtExpiry() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            when(eventSink.isClosed()).thenReturn(true); // no cleanup thread
            var logEvent = mock(OutboundSseEvent.class);
            when(sse.newEventBuilder().name("log").mediaType(any()).data(any(Class.class), any()).build()).thenReturn(logEvent);
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt()))
                    .thenReturn(List.of(logEntry("a", "c", "INFO"), logEntry("a", "c", "INFO"), logEntry("a", "c", "INFO")));
            when(boundedLogStore.addListener(any())).thenReturn("listener-batch");

            long t0 = System.currentTimeMillis();
            var time = new AtomicLong(t0);
            // The first record goes out; sending it takes the clock past the token's
            // expiry.
            when(eventSink.send(any())).thenAnswer(invocation -> {
                if (invocation.getArgument(0) == logEvent) {
                    time.set(t0 + 61_000L);
                }
                return CompletableFuture.completedFuture(null);
            });
            var admin = new RestLogAdmin(boundedLogStore, databaseLogs, instanceIdProducer, time::get);
            var identity = mock(SecurityIdentity.class);
            var jwt = mock(JsonWebToken.class);
            when(jwt.getExpirationTime()).thenReturn(t0 / 1000L + 60L);
            when(identity.getPrincipal()).thenReturn(jwt);
            admin.identity = identity;

            admin.streamLogs(null, null, null, eventSink, sse);

            verify(eventSink, times(1)).send(logEvent);
        }
    }

    private LogEntry logEntry(String agentId, String conversationId, String level) {
        return new LogEntry(System.currentTimeMillis(), level, "test.Logger", "message",
                null, agentId, null, conversationId, null, null);
    }
}
