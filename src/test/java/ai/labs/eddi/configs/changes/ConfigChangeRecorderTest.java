/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("ConfigChangeRecorder")
class ConfigChangeRecorderTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00.123456Z");
    private static final URI AGENT_V3 = URI.create("eddi://ai.labs.agent/agentstore/agents/6740832a2b0f614abcaee7a1?version=3");

    private IConfigChangeStore store;
    private ConfigChangeContext context;
    private SimpleMeterRegistry meters;
    private ConfigChangeRecorder recorder;

    @BeforeEach
    void setUp() {
        store = mock(IConfigChangeStore.class);
        context = mock(ConfigChangeContext.class);
        meters = new SimpleMeterRegistry();
        recorder = new ConfigChangeRecorder(store, context, meters, Clock.fixed(NOW, ZoneOffset.UTC));
        when(context.firstInRequest(any())).thenReturn(true);
    }

    @Test
    void aSecondDeleteOfTheSameResourceInOneRequestIsNotRecordedAgain() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));
        when(context.firstInRequest("DELETE:6740832a2b0f614abcaee7a1")).thenReturn(true, false);

        recorder.record(ChangeKind.DELETE, AGENT_V3, null);
        recorder.record(ChangeKind.DELETE, AGENT_V3, null);
        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);

        verify(store, times(2)).append(any());
    }

    @Test
    void aVersionlessUriIsRecordedWithoutAVersion() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));

        recorder.record(ChangeKind.RENAME, URI.create("eddi://ai.labs.agent/agentstore/agents/6740832a2b0f614abcaee7a1"), null);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals(null, row.getValue().resourceVersion());
    }

    @Test
    void aWriteIsRecordedWithTheContextInEffect() {
        when(context.current()).thenReturn(new ChangeContext("alice", ChangeOrigin.API, "manager", null, "Tighter prompt", "cs-7", 1, true));

        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals(
                new ConfigChange(null, "ai.labs.agent", "6740832a2b0f614abcaee7a1", 3, ChangeKind.UPDATE, Instant.parse("2026-12-06T10:00:00.123Z"),
                        "alice", ChangeOrigin.API, "manager", null, "Tighter prompt", "cs-7", 2, 1, true),
                row.getValue());
        assertEquals(1.0, meters.counter("eddi.config.changes.recorded").count());
    }

    @Test
    void aWriteWithNoContextIsRecordedAsSystemAndCounted() {
        recorder.record(ChangeKind.CREATE, AGENT_V3, null);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals(ChangeOrigin.SYSTEM, row.getValue().origin());
        assertEquals(ChangeContext.SYSTEM_ACTOR, row.getValue().actor());
        assertEquals(1.0, meters.counter("eddi.config.changes.unbound").count());
    }

    @Test
    void aResourceASyncCreatesThroughTheImportPathIsRecordedAsASync() {
        when(context.current()).thenReturn(new ChangeContext("alice", ChangeOrigin.SYNC, null, "sync from peer:7070", null, "cs", null, null));

        recorder.record(ChangeKind.IMPORT, AGENT_V3, null);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals(ChangeKind.SYNC, row.getValue().kind());
    }

    @Test
    void noneAndConversationsRecordNothing() {
        recorder.record(ChangeKind.NONE, AGENT_V3, null);
        recorder.record(ChangeKind.DELETE, URI.create("eddi://ai.labs.conversation/conversationstore/conversations/abc?version=1"), null);
        recorder.record(ChangeKind.DELETE, "ai.labs.conversation", "abc", 1, null);
        recorder.record(ChangeKind.UPDATE, (URI) null, null);

        verify(store, never()).append(any());
    }

    @Test
    void aFailingStoreNeverFailsTheWrite() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));
        when(store.append(any())).thenThrow(new IllegalStateException("database down"));

        assertDoesNotThrow(() -> recorder.record(ChangeKind.UPDATE, AGENT_V3, 2));
        assertDoesNotThrow(() -> recorder.record(ChangeKind.DELETE_PERMANENT, "ai.labs.agent", "x", null, null));
        assertEquals(2.0, meters.counter("eddi.config.changes.append_failures").count());
    }

    @Test
    void aRemovalWithoutADescriptorIsRecordedById() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));

        recorder.record(ChangeKind.DELETE_PERMANENT, null, "orphan", null, null);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals("orphan", row.getValue().resourceId());
        assertEquals(ChangeKind.DELETE_PERMANENT, row.getValue().kind());
    }
}
