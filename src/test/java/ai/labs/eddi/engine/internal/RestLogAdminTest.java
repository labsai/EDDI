/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.runtime.InstanceIdProducer;
import ai.labs.eddi.utils.PageBounds;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.core.MediaType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import jakarta.ws.rs.sse.SseEventSink;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.OutboundSseEvent;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link RestLogAdmin}.
 */
class RestLogAdminTest {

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

    @Nested
    @DisplayName("getRecentLogs")
    class GetRecentLogs {

        @Test
        @DisplayName("should delegate to bounded log store")
        void delegatesToStore() throws Exception {
            var entry = new LogEntry(System.currentTimeMillis(), "INFO", "test.Logger", "message",
                    null, "agent-1", null, "conv-1", null, null);
            when(boundedLogStore.getEntries("agent-1", null, "INFO", 50))
                    .thenReturn(List.of(entry));

            List<LogEntry> result = restLogAdmin.getRecentLogs("agent-1", null, "INFO", 50);

            assertEquals(1, result.size());
            assertEquals("message", result.get(0).message());
        }

        @Test
        @DisplayName("should return empty when no matching entries")
        void empty() throws Exception {
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt()))
                    .thenReturn(List.of());

            List<LogEntry> result = restLogAdmin.getRecentLogs(null, null, null, 100);

            assertTrue(result.isEmpty());
        }
    }

    @Nested
    @DisplayName("getHistoryLogs")
    class GetHistoryLogs {

        @Test
        @DisplayName("should delegate to database logs")
        void delegatesToDbLogs() throws Exception {
            when(databaseLogs.getLogs(any(), anyString(), anyInt(), any(), any(), any(), anyInt(), anyInt()))
                    .thenReturn(List.of());

            List<LogEntry> result = restLogAdmin.getHistoryLogs(
                    Deployment.Environment.production, "agent-1", 1,
                    null, null, null, 0, 100);

            assertTrue(result.isEmpty());
            verify(databaseLogs).getLogs(Deployment.Environment.production, "agent-1", 1,
                    null, null, null, 0, 100);
        }

        @Test
        @DisplayName("a non-positive limit reads the default page, never the store's unlimited query")
        void nonPositiveLimitReadsTheDefaultPage() throws Exception {
            restLogAdmin.getHistoryLogs(Deployment.Environment.production, null, null, null, null, null, 0, 0);
            restLogAdmin.getHistoryLogs(Deployment.Environment.production, null, null, null, null, null, 0, -5);
            restLogAdmin.getHistoryLogs(Deployment.Environment.production, null, null, null, null, null, 0, null);

            verify(databaseLogs, times(3)).getLogs(Deployment.Environment.production, null, null, null, null, null, 0,
                    RestLogAdmin.DEFAULT_HISTORY_LIMIT);
        }

        @Test
        @DisplayName("L10: a limit above the page ceiling, or a negative skip, is refused before the store is read")
        void boundsAreEnforced() throws Exception {
            assertThrows(BadRequestException.class, () -> restLogAdmin.getHistoryLogs(
                    Deployment.Environment.production, null, null, null, null, null, 0, PageBounds.maxLimit() + 1));
            assertThrows(BadRequestException.class, () -> restLogAdmin.getHistoryLogs(
                    Deployment.Environment.production, null, null, null, null, null, -1, 10));
            assertThrows(BadRequestException.class,
                    () -> restLogAdmin.getRecentLogs(null, null, "INFO", PageBounds.maxLimit() + 1));

            verify(databaseLogs, never()).getLogs(any(), any(), any(), any(), any(), any(), any(), any());
            verify(boundedLogStore, never()).getEntries(any(), any(), any(), anyInt());
        }
    }

    @Nested
    @DisplayName("getInstanceId")
    class GetInstanceId {

        @Test
        @DisplayName("should return instance info with ID from producer")
        void returnsInstanceInfo() throws Exception {
            when(instanceIdProducer.getInstanceId()).thenReturn("instance-abc-123");

            var result = restLogAdmin.getInstanceId();

            assertEquals("instance-abc-123", result.instanceId());
        }
    }

    @Nested
    @DisplayName("streamLogs")
    class StreamLogs {

        @Test
        @DisplayName("should send initial batch and register listener")
        void sendsInitialBatchAndRegistersListener() throws Exception {
            var entry = new LogEntry(System.currentTimeMillis(), "INFO", "test.Logger", "msg",
                    null, "agent-1", null, "conv-1", null, null);
            when(boundedLogStore.getEntries("agent-1", null, "INFO", 50))
                    .thenReturn(List.of(entry));
            when(boundedLogStore.addListener(any())).thenReturn("listener-1");

            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class, RETURNS_DEEP_STUBS);
            var event = mock(OutboundSseEvent.class);

            // The stub chain must mirror RestLogAdmin#sendEvent exactly. With
            // RETURNS_DEEP_STUBS an unmatched link silently yields a *different* deep
            // stub, so build() returns some other OutboundSseEvent and the verify
            // below fails comparing two unrelated mocks. This drifted when sendEvent
            // started setting mediaType and switched to data(Class, Object) to
            // serialize log entries as JSON.
            when(sse.newEventBuilder()
                    .name(anyString())
                    .mediaType(any(MediaType.class))
                    .data(any(Class.class), any())
                    .build())
                    .thenReturn(event);
            when(eventSink.send(any(OutboundSseEvent.class)))
                    .thenReturn(CompletableFuture.completedFuture(null));
            when(eventSink.isClosed()).thenReturn(true); // close immediately to prevent cleanup thread from running long

            restLogAdmin.streamLogs("agent-1", null, "INFO", eventSink, sse);

            // Verify initial batch was sent
            verify(eventSink).send(event);
            // Verify listener was registered
            verify(boundedLogStore).addListener(any());
        }

        @Test
        @DisplayName("should handle empty initial batch")
        void emptyInitialBatch() throws Exception {
            when(boundedLogStore.getEntries(any(), any(), any(), anyInt())).thenReturn(List.of());
            when(boundedLogStore.addListener(any())).thenReturn("listener-2");

            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class);
            when(eventSink.isClosed()).thenReturn(true);

            restLogAdmin.streamLogs(null, null, null, eventSink, sse);

            verify(eventSink, never()).send(any());
            verify(boundedLogStore).addListener(any());
        }
    }
}
