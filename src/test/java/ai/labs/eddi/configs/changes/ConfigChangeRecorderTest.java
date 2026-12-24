/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import ai.labs.eddi.datastore.postgres.PostgresText;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.gdpr.ErasedSubjects;
import ai.labs.eddi.engine.gdpr.GdprPseudonymizer;
import ai.labs.eddi.engine.gdpr.IErasedSubjectStore;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static org.mockito.Mockito.doReturn;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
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
        // A version's write goes in under a derived id; the assertions below look at
        // the appended row either way.
        when(store.appendIfAbsent(any(), any())).thenAnswer(invocation -> {
            ConfigChange row = invocation.getArgument(1);
            ConfigChange appended = store.append(row);
            // null means the id was taken, which no test here sets up.
            return appended != null ? appended : row;
        });
        context = mock(ConfigChangeContext.class);
        meters = new SimpleMeterRegistry();
        recorder = new ConfigChangeRecorder(store, context, meters, Clock.fixed(NOW, ZoneOffset.UTC));
        when(context.firstInRequest(any())).thenReturn(true);
    }

    private static ChangeContext byActor(String actor) {
        return new ChangeContext(actor, ChangeOrigin.API, "manager", null, "why", "cs", null, null);
    }

    private static ChangeContext byActor(String actor, Instant admittedAt) {
        return new ChangeContext(actor, ChangeOrigin.API, "manager", null, "why", "cs", null, null, admittedAt);
    }

    @Test
    @DisplayName("an actor the change log cannot match exactly gets no row, and the write is not failed")
    void anUnstorableActorIsNotRecorded() {
        when(context.current()).thenReturn(byActor("a\u0000"), byActor("a\uD800"), byActor("a\uDC00b"));

        assertDoesNotThrow(() -> recorder.record(ChangeKind.UPDATE, AGENT_V3, 2));
        assertDoesNotThrow(() -> recorder.record(ChangeKind.UPDATE, AGENT_V3, 2));
        assertDoesNotThrow(() -> recorder.record(ChangeKind.UPDATE, AGENT_V3, 2));

        verify(store, never()).append(any());
        assertEquals(3.0, meters.counter("eddi.config.changes.append_failures").count());
    }

    @Test
    void aSupplementaryCharacterInTheActorIsStorable() {
        when(context.current()).thenReturn(byActor("a\uD83D\uDE00"));

        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);

        verify(store).append(any());
    }

    @Test
    void storableActorsAreTheOnesPostgresStoresUnchanged() {
        for (String actor : new String[]{"alice", "", "a\uFFFD", "a\uD83D\uDE00", "a\u0000", "\uD800", "a\uDC00", "\uDE00\uD83D"}) {
            assertEquals(PostgresText.text(actor).equals(actor), IConfigChangeStore.isStorableActor(actor), actor);
        }
        assertTrue(IConfigChangeStore.isStorableActor(null));
    }

    @Nested
    @DisplayName("against a concurrent erasure of the actor")
    class ConcurrentErasure {

        private ErasedSubjects erasedSubjects;
        private GdprPseudonymizer pseudonymizer;
        private ConfigChangeRecorder guarded;

        @BeforeEach
        void setUp() {
            erasedSubjects = mock(ErasedSubjects.class);
            pseudonymizer = mock(GdprPseudonymizer.class);
            when(pseudonymizer.pseudonymFor("alice")).thenReturn("gdpr-erased:k1");
            guarded = new ConfigChangeRecorder(store, context, meters, Clock.fixed(NOW, ZoneOffset.UTC), erasedSubjects, pseudonymizer);
            when(store.append(any())).thenAnswer(inv -> ((ConfigChange) inv.getArgument(0)).withId("row-1"));
            when(context.current()).thenReturn(byActor("alice"));
        }

        @Test
        @DisplayName("a row stored after the erasure was recorded is pseudonymised, that row only")
        void aRowOfAnErasedActorIsScrubbed() {
            Instant at = NOW.truncatedTo(ChronoUnit.MILLIS);
            when(erasedSubjects.covers("alice", at)).thenReturn(true);

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).pseudonymizeRow("row-1", "alice", "gdpr-erased:k1");
            verify(store, never()).pseudonymizeActor(anyString(), anyString());
        }

        @Test
        @DisplayName("a row of an actor not erased since is kept as written")
        void aRowOfALiveActorIsKept() {
            when(erasedSubjects.covers(eq("alice"), any())).thenReturn(false);

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).append(any());
            verify(store, never()).pseudonymizeRow(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("an erased-subject check that cannot be read pseudonymises the row (fail closed)")
        void anUnreadableCheckFailsClosed() {
            when(erasedSubjects.covers(eq("alice"), any())).thenThrow(new IllegalStateException("store down"));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).pseudonymizeRow("row-1", "alice", "gdpr-erased:k1");
            assertEquals(1.0, meters.counter("eddi.config.changes.erasure_check_failures").count());
            assertEquals(1.0, meters.counter("eddi.config.changes.recorded").count());
        }

        @Test
        @DisplayName("the reserved actors name no person and are not checked")
        void reservedActorsAreNotChecked() {
            when(context.current()).thenReturn(ChangeContext.system("test", null), byActor(ChangeContext.ANONYMOUS_ACTOR));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);
            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(erasedSubjects, never()).covers(anyString(), any());
            verify(store, never()).pseudonymizeRow(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("a failed rewrite is logged and counted, never thrown")
        void aFailedRewriteDoesNotFailTheWrite() {
            when(erasedSubjects.covers(eq("alice"), any())).thenReturn(true);
            when(store.pseudonymizeRow(anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("db down"));

            assertDoesNotThrow(() -> guarded.record(ChangeKind.UPDATE, AGENT_V3, 2));

            assertEquals(1.0, meters.counter("eddi.config.changes.erasure_check_failures").count());
            assertEquals(0.0, meters.counter("eddi.config.changes.append_failures").count());
        }

        @Test
        @DisplayName("the check is measured from the write's admission, not from the row's later time")
        void theCheckUsesTheAdmissionTime() {
            Instant admitted = NOW.minusSeconds(20).truncatedTo(ChronoUnit.MILLIS);
            when(context.current()).thenReturn(byActor("alice", admitted));
            when(erasedSubjects.covers("alice", admitted)).thenReturn(true);

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(erasedSubjects).covers("alice", admitted);
            verify(store).pseudonymizeRow("row-1", "alice", "gdpr-erased:k1");
        }

        @Test
        @DisplayName("an admission time later than the row's (clock skew) is not used: the row's time is")
        void anAdmissionAfterTheRowFallsBackToTheRowTime() {
            Instant row = NOW.truncatedTo(ChronoUnit.MILLIS);
            assertEquals(row, ConfigChangeRecorder.erasureCheckTime(byActor("alice", NOW.plusSeconds(5)), row));
            assertEquals(row, ConfigChangeRecorder.erasureCheckTime(byActor("alice"), row));
            assertEquals(NOW.minusSeconds(5).truncatedTo(ChronoUnit.MILLIS),
                    ConfigChangeRecorder.erasureCheckTime(byActor("alice", NOW.minusSeconds(5)), row));
        }
    }

    /**
     * The late write the admission time exists for, against a real
     * {@link ErasedSubjects} over an in-memory store: the write was admitted before
     * the erasure, but its row is stored only after the erasure had finished.
     */
    @Nested
    @DisplayName("a write admitted before an erasure that lands after it")
    class LateWrite {

        private final Map<String, Instant> erasedTokens = new HashMap<>();
        private ErasedSubjects erasedSubjects;
        private ConfigChangeRecorder guarded;

        @BeforeEach
        void setUp() {
            IErasedSubjectStore erasedStore = new IErasedSubjectStore() {
                @Override
                public void record(String token, Instant erasedAt) {
                    erasedTokens.merge(token, erasedAt, (a, b) -> a.isAfter(b) ? a : b);
                }

                @Override
                public Optional<Instant> erasedAt(Collection<String> tokens) {
                    return tokens.stream().map(erasedTokens::get).filter(Objects::nonNull).max(Instant::compareTo);
                }
            };
            GdprPseudonymizer pseudonymizer = mock(GdprPseudonymizer.class);
            when(pseudonymizer.stableTokenFor(anyString())).thenAnswer(inv -> "token:" + inv.getArgument(0));
            when(pseudonymizer.pseudonymFor("alice")).thenReturn("gdpr-erased:k1");
            erasedSubjects = new ErasedSubjects(erasedStore, pseudonymizer, mock(AuditLedgerService.class));
            guarded = new ConfigChangeRecorder(store, context, meters, Clock.fixed(NOW, ZoneOffset.UTC), erasedSubjects, pseudonymizer);
            when(store.append(any())).thenAnswer(inv -> ((ConfigChange) inv.getArgument(0)).withId("row-1"));
        }

        @Test
        @DisplayName("admitted before the erasure, stored after it finished: the row is pseudonymised")
        void admittedBeforeTheErasureIsScrubbed() {
            erasedSubjects.record("alice", NOW.minusSeconds(10));
            when(context.current()).thenReturn(byActor("alice", NOW.minusSeconds(20)));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).pseudonymizeRow("row-1", "alice", "gdpr-erased:k1");
        }

        @Test
        @DisplayName("admitted in the same millisecond the erasure was recorded: the row is pseudonymised")
        void admittedInTheErasuresMillisecondIsScrubbed() {
            Instant erasedAt = NOW.minusSeconds(10).truncatedTo(ChronoUnit.MILLIS);
            erasedSubjects.record("alice", erasedAt);
            when(context.current()).thenReturn(byActor("alice", erasedAt.plusNanos(400_000)));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).pseudonymizeRow("row-1", "alice", "gdpr-erased:k1");
        }

        @Test
        @DisplayName("admitted after the erasure: a returning user's new data, kept")
        void admittedAfterTheErasureIsKept() {
            erasedSubjects.record("alice", NOW.minusSeconds(10));
            when(context.current()).thenReturn(byActor("alice", NOW.minusSeconds(5)));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store).append(any());
            verify(store, never()).pseudonymizeRow(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("no admission time: checked against the row's time, so an earlier erasure does not touch it")
        void noAdmissionTimeUsesTheRowTime() {
            erasedSubjects.record("alice", NOW.minusSeconds(10));
            when(context.current()).thenReturn(byActor("alice"));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store, never()).pseudonymizeRow(anyString(), anyString(), anyString());
        }

        @Test
        @DisplayName("another person's erasure does not touch the row")
        void anotherPersonsErasureIsIgnored() {
            erasedSubjects.record("bob", NOW.minusSeconds(10));
            when(context.current()).thenReturn(byActor("alice", NOW.minusSeconds(20)));

            guarded.record(ChangeKind.UPDATE, AGENT_V3, 2);

            verify(store, never()).pseudonymizeRow(anyString(), anyString(), anyString());
        }
    }

    @Test
    void aSecondDeleteOfTheSameResourceInOneRequestIsNotRecordedAgain() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));
        when(context.firstInRequest("delete:6740832a2b0f614abcaee7a1")).thenReturn(true, false);

        recorder.record(ChangeKind.DELETE, AGENT_V3, null);
        recorder.record(ChangeKind.DELETE, AGENT_V3, null);
        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);

        verify(store, times(2)).append(any());
    }

    /**
     * A permanent delete of a soft-deleted resource addressed at an old version:
     * RestVersionInfo records DELETE_PERMANENT, then DocumentDescriptorFilter reads
     * the old descriptor (still deleted=false) and reports DELETE. One row, the
     * permanent one.
     */
    @Test
    void aPlainDeleteAfterAPermanentOneInTheSameRequestIsNotRecorded() {
        when(context.current()).thenReturn(ChangeContext.system("test", null));
        when(context.firstInRequest("delete:6740832a2b0f614abcaee7a1")).thenReturn(true, false);

        recorder.record(ChangeKind.DELETE_PERMANENT, "ai.labs.agent", "6740832a2b0f614abcaee7a1", 2, null);
        recorder.record(ChangeKind.DELETE, URI.create("eddi://ai.labs.agent/agentstore/agents/6740832a2b0f614abcaee7a1?version=1"), null);

        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);
        verify(store).append(row.capture());
        assertEquals(ChangeKind.DELETE_PERMANENT, row.getValue().kind());
    }

    @Test
    void aCreateMadeByAnImportOrASyncIsRecordedAsSuch() {
        ArgumentCaptor<ConfigChange> row = ArgumentCaptor.forClass(ConfigChange.class);

        when(context.current()).thenReturn(new ChangeContext("alice", ChangeOrigin.IMPORT, null, "zip import", null, "cs", null, null));
        recorder.record(ChangeKind.CREATE, "ai.labs.connection", "c1", 1, null);
        when(context.current()).thenReturn(new ChangeContext("alice", ChangeOrigin.SYNC, null, "sync", null, "cs", null, null));
        recorder.record(ChangeKind.CREATE, "ai.labs.connection", "c2", 1, null);
        when(context.current()).thenReturn(new ChangeContext("alice", ChangeOrigin.API, null, null, null, "cs", null, null));
        recorder.record(ChangeKind.CREATE, "ai.labs.connection", "c3", 1, null);

        verify(store, times(3)).append(row.capture());
        assertEquals(List.of(ChangeKind.IMPORT, ChangeKind.SYNC, ChangeKind.CREATE),
                row.getAllValues().stream().map(ConfigChange::kind).toList());
    }

    @Test
    void aRowsTimeIsKeptToTheMillisecondHoweverItIsBuilt() {
        ConfigChange row = new ConfigChange(null, "ai.labs.agent", "a", 1, ChangeKind.CREATE, NOW, "alice", ChangeOrigin.API, null, null, null,
                null, null, null, null);

        assertEquals(Instant.parse("2026-12-06T10:00:00.123Z"), row.at());
        assertEquals(row.at(), row.withId("x").at());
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
    @DisplayName("the writes of one version share a row id, whatever layer or kind reports them")
    void theWritesOfOneVersionShareARowId() {
        when(context.current()).thenReturn(byActor("alice"));

        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);
        recorder.record(ChangeKind.IMPORT, AGENT_V3, null);
        recorder.record(ChangeKind.SYNC, AGENT_V3, null);

        ArgumentCaptor<String> ids = ArgumentCaptor.forClass(String.class);
        verify(store, times(3)).appendIfAbsent(ids.capture(), any());
        assertEquals(1, ids.getAllValues().stream().distinct().count());
        assertTrue(ids.getValue().matches("[0-9a-f]{24}"), "a valid ObjectId for MongoDB");
    }

    @Test
    @DisplayName("events that are not the write of a later version are always appended")
    void otherRowsAreAppended() {
        when(context.current()).thenReturn(byActor("alice"));

        recorder.record(ChangeKind.IMPORT, "ai.labs.agent", "6740832a2b0f614abcaee7a1", 1, null);
        recorder.record(ChangeKind.RENAME, AGENT_V3, null);
        recorder.record(ChangeKind.ROLLBACK, AGENT_V3, null);

        verify(store, never()).appendIfAbsent(any(), any());
        verify(store, times(3)).append(any());
    }

    @Test
    @DisplayName("a version that has its row is neither counted again nor a failure")
    void aSecondClaimIsNotCounted() {
        when(context.current()).thenReturn(byActor("alice"));
        doReturn(null).when(store).appendIfAbsent(any(), any());

        recorder.record(ChangeKind.UPDATE, AGENT_V3, 2);

        assertEquals(0.0, meters.counter("eddi.config.changes.recorded").count());
        assertEquals(0.0, meters.counter("eddi.config.changes.append_failures").count());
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
