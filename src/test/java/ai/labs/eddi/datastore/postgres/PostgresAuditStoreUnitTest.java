/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.audit.AuditHmac;
import ai.labs.eddi.engine.audit.AuditKeyring;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import javax.sql.DataSource;
import java.io.IOException;
import java.sql.*;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.*;

class PostgresAuditStoreUnitTest {

    @Mock
    private Instance<DataSource> dataSourceInstance;
    @Mock
    private DataSource dataSource;
    @Mock
    private Connection connection;
    @Mock
    private Statement statement;
    @Mock
    private PreparedStatement preparedStatement;
    @Mock
    private ResultSet resultSet;
    @Mock
    private IJsonSerialization jsonSerialization;

    private PostgresAuditStore store;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        lenient().when(dataSourceInstance.get()).thenReturn(dataSource);
        lenient().when(dataSource.getConnection()).thenReturn(connection);
        lenient().when(connection.createStatement()).thenReturn(statement);
        lenient().when(connection.prepareStatement(anyString())).thenReturn(preparedStatement);

        store = new PostgresAuditStore(dataSourceInstance, jsonSerialization);
        // The late indexes are built on a background thread in production; here it
        // would interleave its statements with the ones these tests verify.
        store.indexBuildLauncher = task -> {
        };
    }

    // ─── appendEntry ───

    @Test
    void appendEntry_happyPath() throws Exception {
        AuditEntry entry = createEntry();
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> store.appendEntry(entry));
        verify(preparedStatement).executeUpdate();
    }

    /**
     * G18's tamper detection rests on a signed per-conversation sequence. This
     * backend did not persist it and left supportsSequence() at its false default,
     * so AuditLedgerService skipped assigning one and every PostgreSQL deployment
     * silently degraded to HMAC-only — where a DELETED audit row leaves nothing
     * behind to fail verification. MongoDB deployments were protected; these were
     * not, and nothing said so.
     */
    @Test
    void appendEntry_persistsTheSequenceSoTheChainCanBeVerified() throws Exception {
        AuditEntry entry = new AuditEntry("id-1", "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L, null, null, null, null, null, 0.0, Instant.now(), "hmac", null, 7L);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.appendEntry(entry);

        verify(preparedStatement).setLong(16, 7L);
    }

    /**
     * {@code eddi.audit.agent-signing-enabled} defaults to true and the Ed25519
     * signature was computed for every entry — but this backend had no column for
     * it and its row-mapper hard-coded null, so the signature was discarded on
     * write and read back absent. The non-repudiation half of the ledger was
     * silently inert on PostgreSQL while MongoDB deployments had it.
     */
    @Test
    void appendEntry_persistsTheAgentSignature() throws Exception {
        AuditEntry entry = new AuditEntry("id-1", "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L, null, null, null, null, null, 0.0, Instant.now(), "hmac", "ed25519-signature", 7L);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.appendEntry(entry);

        verify(preparedStatement).setString(17, "ed25519-signature");
    }

    @Test
    void ensureSchema_addsTheAgentSignatureColumnToExistingLedgers() throws Exception {
        AuditEntry entry = createEntry();
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.appendEntry(entry);

        verify(statement).execute("ALTER TABLE audit_ledger ADD COLUMN IF NOT EXISTS agent_signature TEXT");
    }

    /**
     * Findings c1 and 01. {@code agentVersion} is a nullable {@link Integer}
     * precisely because "unknown" is a value the rest of the system produces: the
     * GDPR compliance entries have no conversation and no agent at all, and the
     * HITL and group oversight entries know the conversation but not the agent
     * version. This backend bound it with
     * {@code ps.setInt(4, entry.agentVersion())}, which auto-unboxes — so every one
     * of those entries threw an NPE before the statement was even sent,
     * {@code appendBatch}'s {@code SQLException|IOException} catch did not see it,
     * and the escaping exception took the ledger's whole flush batch down. On
     * PostgreSQL that repeated every time an approval was cancelled, a paused
     * conversation was ended, a group HITL decision was recorded or a facilitator
     * emitted a checkpoint.
     */
    @Test
    void appendEntry_acceptsANullAgentVersion() throws Exception {
        AuditEntry entry = new AuditEntry("id-1", "conv-1", null, null, "user-1", "production",
                0, "task-1", "hitl.approval", 0, 100L, null, null, null, null, null, 0.0, Instant.now(), "hmac", null, 0L);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> store.appendEntry(entry));
        verify(preparedStatement).setObject(4, null, Types.INTEGER);
    }

    /**
     * The three columns those entries leave empty were {@code NOT NULL}, so even
     * once the binding is fixed an existing ledger would reject the row. Dropping a
     * constraint a column does not have is a no-op in PostgreSQL, so the ALTERs are
     * idempotent and safe on every start.
     */
    @Test
    void ensureSchema_relaxesTheNotNullConstraintsOnExistingLedgers() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.appendEntry(createEntry());

        verify(statement).execute("ALTER TABLE audit_ledger ALTER COLUMN conversation_id DROP NOT NULL");
        verify(statement).execute("ALTER TABLE audit_ledger ALTER COLUMN AGENT_ID DROP NOT NULL");
        verify(statement).execute("ALTER TABLE audit_ledger ALTER COLUMN AGENT_VERSION DROP NOT NULL");
    }

    /**
     * Finding 02: the ledger recovers from a failed bulk write by retrying the
     * batch one entry at a time, and a JDBC batch in autocommit stops at the first
     * failing statement having already committed the ones before it. Without
     * {@code ON CONFLICT (id) DO NOTHING} that retry collides with the rows that
     * did land, so every entry fails again and the whole batch is dead-lettered —
     * exactly the outcome the per-entry fallback exists to avoid.
     */
    @Test
    void insert_isIdempotentSoThePerEntryRetryCanReofferRowsThatLanded() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        store.appendEntry(createEntry());

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection).prepareStatement(sql.capture());
        assertTrue(sql.getValue().contains("ON CONFLICT (id) DO NOTHING"),
                "the single-entry insert must accept a row the aborted batch already committed: " + sql.getValue());
    }

    /**
     * Finding 09: GDPR export and erasure both select on {@code user_id}, and the
     * ledger is the largest never-pruned table in the system. The index is built
     * concurrently, off the audit-writer thread (see the late-index tests below).
     */
    @Test
    void ensureSchema_indexesUserIdForTheGdprScans() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);
        store.indexBuildLauncher = Runnable::run;
        stubIndexState(true, null, true);

        store.appendEntry(createEntry());

        verify(statement).execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_user ON audit_ledger (user_id)");
    }

    /**
     * Finding 03: seeding a sequence counter from {@code MAX(sequence)} rather than
     * a row count is what stops a dead-lettered gap turning into a re-issued
     * position, which {@code /auditstore/verify} grades as {@code BROKEN}. SQL
     * {@code MAX} over an empty set is NULL, which {@code getLong} reports as 0 —
     * indistinguishable from a real position 0 without {@code wasNull()}.
     */
    @Test
    void maxSequence_distinguishesAnEmptyChainFromPositionZero() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);

        when(resultSet.getLong(1)).thenReturn(9L);
        when(resultSet.wasNull()).thenReturn(false);
        assertEquals(9L, store.maxSequence("conv-1"));

        when(resultSet.getLong(1)).thenReturn(0L);
        when(resultSet.wasNull()).thenReturn(true);
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequence("conv-1"),
                "an empty chain must not look like a chain whose position 0 is taken");
    }

    /**
     * The seed read: NULL (no row) is NO_ENTRIES, so the ledger skips the count; -1
     * (rows that predate the sequence column) stays UNSEQUENCED, so it does not.
     */
    @Test
    void maxSequenceOrNoEntries_tellsNoRowsFromLegacyRows() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);

        when(resultSet.getLong(1)).thenReturn(0L);
        when(resultSet.wasNull()).thenReturn(true);
        assertEquals(IAuditStore.NO_ENTRIES, store.maxSequenceOrNoEntries("conv-1"));

        when(resultSet.getLong(1)).thenReturn(-1L);
        when(resultSet.wasNull()).thenReturn(false);
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv-1"));

        when(resultSet.getLong(1)).thenReturn(4L);
        assertEquals(4L, store.maxSequenceOrNoEntries("conv-1"));
    }

    /**
     * NO_ENTRIES comes from SQL NULL only, never from the value: a corrupt or
     * hand-edited row holding -2 (the sentinel's own value) or -5 must still be
     * counted, not read as "no rows" and re-seeded at 0.
     */
    @Test
    void maxSequenceOrNoEntries_aStoredNegativeBelowMinusOneIsUnsequencedNotNoEntries() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.wasNull()).thenReturn(false);

        when(resultSet.getLong(1)).thenReturn(-2L);
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv-1"));

        when(resultSet.getLong(1)).thenReturn(-5L);
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv-1"));
    }

    @Test
    void firstSignedSequences_leavesOutAConversationWithoutASignedEntry() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, true, false);
        when(resultSet.getObject(2)).thenReturn(0L, (Object) null);
        when(resultSet.getString(1)).thenReturn("conv-1");

        assertEquals(Map.of("conv-1", 0L), store.firstSignedSequences(List.of("conv-1", "conv-2")));
        assertTrue(store.firstSignedSequences(List.of()).isEmpty());
        verify(preparedStatement, times(1)).executeQuery();
        verify(resultSet).close();
    }

    /** No result row at all is a driver oddity, not "no rows": count them. */
    @Test
    void maxSequenceOrNoEntries_noResultRowIsUnsequenced() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv-1"));
    }

    /**
     * A driver that returns no row at all (rather than one NULL row) must reach the
     * same verdict as an empty chain. Reading a stale local variable, or falling
     * off the method, would hand the ledger a position it never verified — and the
     * seed derived from it decides where the next signed entry sits in the chain.
     */
    @Test
    void maxSequence_anEmptyResultSetIsAnEmptyChain() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequence("conv-1"));
        verify(resultSet, never()).getLong(1);
    }

    /**
     * The seed must never be guessed. A failed read has to propagate so
     * {@code AuditLedgerService.prewarmSequenceCounter} can fall back to
     * {@code UNSEQUENCED} — returning 0 here would re-issue position 0 for a
     * conversation that already has one, and the chain verifier grades a duplicate
     * exactly like a deletion.
     */
    @Test
    void maxSequence_aFailedReadThrowsRatherThanGuessingAPosition() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("connection reset"));

        var thrown = assertThrows(RuntimeException.class, () -> store.maxSequence("conv-1"));

        assertEquals("Failed to read max audit sequence", thrown.getMessage());
        assertInstanceOf(SQLException.class, thrown.getCause(),
                "the driver failure has to stay attached or the outage is undiagnosable");
    }

    /**
     * The ledger is the busiest reader in the system — {@code maxSequence} runs
     * once per conversation and {@code getEntries} backs both the verify endpoint
     * and the GDPR export — so a {@code ResultSet} left open here leaks a cursor
     * per call until the pool starves. Every read path must close it, and on a mock
     * only {@code verify(close())} can say so: a missing try-with-resources changes
     * nothing else observable, which is exactly why nothing caught it.
     */
    @Test
    void maxSequence_closesTheResultSet() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(9L);

        store.maxSequence("conv-1");

        verify(resultSet).close();
    }

    /** The same guard on the row-reading path. */
    @Test
    void getEntries_closesTheResultSet() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();

        store.getEntries("conv-1", 0, 10);

        verify(resultSet).close();
    }

    /** And on the path that counts, which returns before any row is read. */
    @Test
    void countByConversation_closesTheResultSet() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(5L);

        store.countByConversation("conv-1");

        verify(resultSet).close();
    }

    @Test
    void supportsSequence_isTrueSoTheChainIsActuallyChecked() {
        assertTrue(store.supportsSequence(),
                "returning false here silently disables deletion detection on this backend");
    }

    @Test
    void appendEntry_nullId_generatesUuid() throws Exception {
        AuditEntry entry = new AuditEntry(null, "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L, null, null, null, null, null, 0.0, Instant.now(), null, null);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> store.appendEntry(entry));
        verify(preparedStatement).setString(eq(1), anyString()); // UUID generated
    }

    @Test
    void appendEntry_nullTimestamp_usesNow() throws Exception {
        AuditEntry entry = new AuditEntry("id-1", "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L, null, null, null, null, null, 0.0, null, null, null);
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> store.appendEntry(entry));
        verify(preparedStatement).setTimestamp(eq(14), any(Timestamp.class));
    }

    @Test
    void appendEntry_withAllDataFields() throws Exception {
        AuditEntry entry = new AuditEntry("id-1", "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L,
                Map.of("key", "val"), Map.of("out", "val"),
                Map.of("model", "gpt"), Map.of("tool", "web"),
                List.of("action1"), 0.05, Instant.now(), "hmac-val", null);
        when(jsonSerialization.serialize(any())).thenReturn("{\"input\":{}}");
        when(preparedStatement.executeUpdate()).thenReturn(1);

        assertDoesNotThrow(() -> store.appendEntry(entry));
    }

    @Test
    void appendEntry_sqlException_throwsRuntimeException() throws Exception {
        AuditEntry entry = createEntry();
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("DB error"));

        assertThrows(RuntimeException.class, () -> store.appendEntry(entry));
    }

    // ─── appendBatch ───

    @Test
    void appendBatch_nullEntries_doesNothing() {
        assertDoesNotThrow(() -> store.appendBatch(null));
        verifyNoInteractions(dataSource);
    }

    @Test
    void appendBatch_emptyEntries_doesNothing() {
        assertDoesNotThrow(() -> store.appendBatch(List.of()));
        verifyNoInteractions(dataSource);
    }

    @Test
    void appendBatch_multipleEntries() throws Exception {
        AuditEntry entry1 = createEntry();
        AuditEntry entry2 = createEntry();
        when(jsonSerialization.serialize(any())).thenReturn("{}");

        store.appendBatch(List.of(entry1, entry2));

        verify(preparedStatement, times(2)).addBatch();
        verify(preparedStatement).executeBatch();
    }

    @Test
    void appendBatch_sqlException_throwsRuntimeException() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeBatch()).thenThrow(new SQLException("batch error"));

        assertThrows(RuntimeException.class, () -> store.appendBatch(List.of(createEntry())));
    }

    // ─── getEntries ───

    @Test
    void getEntries_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();

        List<AuditEntry> entries = store.getEntries("conv-1", 0, 10);
        assertEquals(1, entries.size());
        assertEquals("conv-1", entries.get(0).conversationId());
        assertEquals(1, entries.get(0).agentVersion(), "the stored agent version must survive the round trip");
    }

    /**
     * The read half of the null-agentVersion fix, and the half nothing asserted.
     * <p>
     * {@code getInt} maps SQL NULL to {@code 0}, so every entry the system
     * legitimately stores without a version — GDPR compliance events, HITL
     * approvals, group oversight, facilitator checkpoints — read back as version 0.
     * The HMAC canonical form renders {@code null} and {@code 0} differently, so
     * {@code /auditstore/verify} would grade every one of those rows as tampered,
     * permanently, and precisely on the EU-AI-Act human-oversight records the
     * ledger exists to hold.
     */
    @Test
    void getEntries_mapsASqlNullAgentVersionToNullNotZero() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();
        // A row written by one of the six call sites that have no agent version.
        when(resultSet.getObject("AGENT_VERSION", Integer.class)).thenReturn(null);

        List<AuditEntry> entries = store.getEntries("conv-1", 0, 10);

        assertEquals(1, entries.size());
        assertNull(entries.get(0).agentVersion(),
                "a stored SQL NULL must read back as null; 0 is a different HMAC input and verifies as tampered");
    }

    @Test
    void getEntries_empty() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        List<AuditEntry> entries = store.getEntries("conv-1", 0, 10);
        assertTrue(entries.isEmpty());
    }

    @Test
    void getEntries_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.getEntries("conv", 0, 10));
    }

    // ─── getEntriesByAgent ───

    @Test
    void getEntriesByAgent_withVersion() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();

        List<AuditEntry> entries = store.getEntriesByAgent("agent-1", 1, 0, 10);
        assertEquals(1, entries.size());
        assertEquals(1, entries.get(0).agentVersion(), "the stored agent version must survive the round trip");
    }

    @Test
    void getEntriesByAgent_withoutVersion() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();

        List<AuditEntry> entries = store.getEntriesByAgent("agent-1", null, 0, 10);
        assertEquals(1, entries.size());
        assertEquals(1, entries.get(0).agentVersion(), "the stored agent version must survive the round trip");
    }

    // ─── countByConversation ───

    @Test
    void countByConversation_returnsCount() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true);
        when(resultSet.getLong(1)).thenReturn(5L);

        assertEquals(5L, store.countByConversation("conv-1"));
    }

    @Test
    void countByConversation_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeQuery()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.countByConversation("conv"));
    }

    // ─── getEntriesByUserId ───

    @Test
    void getEntriesByUserId_returnsList() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(true, false);
        mockAuditResultSet();

        List<AuditEntry> entries = store.getEntriesByUserId("user-1", 0, 10);
        assertEquals(1, entries.size());
        assertEquals(1, entries.get(0).agentVersion(), "the stored agent version must survive the round trip");
    }

    // ─── GDPR: pseudonymizeByUserId ───

    @Test
    void pseudonymizeByUserId_returnsCount() throws Exception {
        when(preparedStatement.executeUpdate()).thenReturn(3);

        assertEquals(3, store.pseudonymizeByUserId("user-1", "anon-123"));
        verify(preparedStatement).setString(1, "anon-123");
        verify(preparedStatement).setString(2, "user-1");
    }

    /**
     * L-S2: v5 rows get the keyed pseudonym of the key that signed them first; the
     * catch-all then gives the remaining rows the caller's pseudonym.
     */
    @Test
    @SuppressWarnings("unchecked")
    void pseudonymizeByUserId_keysV5RowsFirst() throws Exception {
        AuditKeyring keyring = AuditKeyring.fromMasterKey("master-key-1234567890");
        Instance<AuditKeyring> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(keyring);
        var keyed = new PostgresAuditStore(dataSourceInstance, jsonSerialization, instance);
        when(preparedStatement.executeUpdate()).thenReturn(2, 1);

        assertEquals(3, keyed.pseudonymizeByUserId("user-1", "anon-123"));

        var key = keyring.signingKey();
        verify(preparedStatement).setString(1, AuditHmac.keyedPseudonymFor("user-1", key.pseudonymKey()));
        verify(preparedStatement).setString(3, "v5:" + key.id() + ":%");
        verify(preparedStatement).setString(1, "anon-123");
    }

    /**
     * The rows hold a NUL as U+FFFD, and so did the id the ledger signed: the keyed
     * pseudonym must come from that form, or a v5 row stops verifying.
     */
    @Test
    @SuppressWarnings("unchecked")
    void pseudonymizeByUserId_derivesTheKeyedPseudonymFromTheStoredId() throws Exception {
        AuditKeyring keyring = AuditKeyring.fromMasterKey("master-key-1234567890");
        Instance<AuditKeyring> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(keyring);
        var keyed = new PostgresAuditStore(dataSourceInstance, jsonSerialization, instance);

        keyed.pseudonymizeByUserId("us" + (char) 0 + "er", "anon-123");

        verify(preparedStatement).setString(1, AuditHmac.keyedPseudonymFor("us\uFFFDer", keyring.signingKey().pseudonymKey()));
    }

    // ─── GDPR: redactEntry ───

    @Test
    void redactEntry_rewritesOnlyTheErasureColumns_conditionalOnTheHmac() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{\"input\":{}}");
        when(preparedStatement.executeUpdate()).thenReturn(1);
        AuditEntry redacted = new AuditEntry("6f1c1a52-58f2-4b3c-9a9f-2f7bb0a7f1d1", "conv-1", "agent-1", 1, "gdpr-erased:k1:abc", "production",
                0, "ai.labs.llm", "llm", 0, 5L, Map.of("gdprRedaction", Map.of("reason", "x")), null, null, null, List.of("reply"), 0.0,
                Instant.now(), "v5:new", null, 2L);

        assertTrue(store.redactEntry(redacted, "v5:old"));

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        String update = sql.getAllValues().getLast();
        assertTrue(update.startsWith("UPDATE audit_ledger SET user_id = ?, data = ?::jsonb, hmac = ?, agent_signature = ?"), update);
        assertTrue(update.contains("WHERE id = ?::uuid AND hmac IS NOT DISTINCT FROM ?"), update);
        assertFalse(update.contains("sequence"), "the chain position is never rewritten");
        verify(preparedStatement).setString(1, "gdpr-erased:k1:abc");
        verify(preparedStatement).setString(3, "v5:new");
        verify(preparedStatement).setString(6, "v5:old");
        ArgumentCaptor<Object> data = ArgumentCaptor.forClass(Object.class);
        verify(jsonSerialization, atLeastOnce()).serialize(data.capture());
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) data.getValue();
        assertEquals(Set.of("input", "actions"), payload.keySet(), "output, llmDetail and toolCalls are gone");
    }

    @Test
    void redactEntry_staleRow_returnsFalse() throws Exception {
        when(jsonSerialization.serialize(any())).thenReturn("{}");
        when(preparedStatement.executeUpdate()).thenReturn(0);

        assertFalse(store.redactEntry(createEntry(), "v5:old"));
    }

    @Test
    void pseudonymizeByUserId_sqlException_throwsRuntimeException() throws Exception {
        when(preparedStatement.executeUpdate()).thenThrow(new SQLException("error"));
        assertThrows(RuntimeException.class, () -> store.pseudonymizeByUserId("u", "p"));
    }

    // ─── Helpers ───

    private AuditEntry createEntry() {
        return new AuditEntry("entry-1", "conv-1", "agent-1", 1, "user-1", "production",
                0, "task-1", "langchain", 0, 100L, null, null, null, null, null, 0.0, Instant.now(), null, null);
    }

    @SuppressWarnings("unchecked")
    private void mockAuditResultSet() throws Exception {
        Timestamp now = Timestamp.from(Instant.now());
        when(resultSet.getString("id")).thenReturn("entry-1");
        when(resultSet.getString("conversation_id")).thenReturn("conv-1");
        when(resultSet.getString("AGENT_ID")).thenReturn("agent-1");
        // getObject, not getInt: fromRow reads the nullable Integer through
        // getObject("AGENT_VERSION", Integer.class). The getInt stub this fixture
        // used to carry was dead — Mockito is not in strict-stubs mode here, so it
        // was silent — and every test built on the fixture quietly round-tripped
        // agentVersion = null while claiming to exercise version 1.
        when(resultSet.getObject("AGENT_VERSION", Integer.class)).thenReturn(1);
        when(resultSet.getString("user_id")).thenReturn("user-1");
        when(resultSet.getString("environment")).thenReturn("production");
        when(resultSet.getInt("step_index")).thenReturn(0);
        when(resultSet.getString("task_id")).thenReturn("task-1");
        when(resultSet.getString("task_type")).thenReturn("langchain");
        when(resultSet.getInt("task_index")).thenReturn(0);
        when(resultSet.getLong("duration_ms")).thenReturn(100L);
        when(resultSet.getDouble("cost")).thenReturn(0.0);
        when(resultSet.getString("hmac")).thenReturn(null);
        when(resultSet.getTimestamp("created_at")).thenReturn(now);
        when(resultSet.getString("data")).thenReturn("{}");
        when(jsonSerialization.deserialize(eq("{}"), eq(Map.class))).thenReturn(Map.of());
    }

    // ─── getEntriesByTask ───

    @Test
    void getEntriesByTask_withActor_filtersByTaskAndUser() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        store.getEntriesByTask("ai.labs.admin", "admin-ann", 5, 20);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().getLast().contains("WHERE task_id = ? AND user_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?"),
                sql.getAllValues().getLast());
        verify(preparedStatement).setString(1, "ai.labs.admin");
        verify(preparedStatement).setString(2, "admin-ann");
        verify(preparedStatement).setInt(3, 20);
        verify(preparedStatement).setInt(4, 5);
    }

    @Test
    void getEntriesByTask_withActorAndDocument_filtersInTheStatement() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        store.getEntriesByTask("ai.labs.documents.library", "ann", "00ff", 5, 20);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().getLast().contains("WHERE task_id = ? AND user_id = ? AND data->'output'->>'documentId' = ? "
                + "ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?"), sql.getAllValues().getLast());
        verify(preparedStatement).setString(3, "00ff");
        verify(preparedStatement).setInt(4, 20);
        verify(preparedStatement).setInt(5, 5);
    }

    @Test
    void getEntriesByTask_withoutActor_filtersByTaskOnly() throws Exception {
        when(preparedStatement.executeQuery()).thenReturn(resultSet);
        when(resultSet.next()).thenReturn(false);

        store.getEntriesByTask("ai.labs.admin", null, 0, 10);

        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        verify(connection, atLeastOnce()).prepareStatement(sql.capture());
        assertTrue(sql.getAllValues().getLast().contains("WHERE task_id = ? ORDER BY created_at DESC"), sql.getAllValues().getLast());
    }

    // ─── Late indexes: built CONCURRENTLY in the background ───

    private static final String LOCK_SQL = "SELECT pg_try_advisory_lock(?, ?)";
    private static final String VALID_SQL = "SELECT i.indisvalid FROM pg_index i WHERE i.indexrelid = to_regclass(?)";

    /**
     * Stubs the advisory lock and the validity probe: valid before (null = absent),
     * then after.
     */
    private void stubIndexState(boolean lockGranted, Boolean before, Boolean after) throws Exception {
        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet lockRs = mock(ResultSet.class);
        when(connection.prepareStatement(LOCK_SQL)).thenReturn(lock);
        when(lock.executeQuery()).thenReturn(lockRs);
        when(lockRs.next()).thenReturn(true);
        when(lockRs.getBoolean(1)).thenReturn(lockGranted);
        PreparedStatement valid = mock(PreparedStatement.class);
        ResultSet validRs = mock(ResultSet.class);
        when(connection.prepareStatement(VALID_SQL)).thenReturn(valid);
        when(valid.executeQuery()).thenReturn(validRs);
        // per index: probe before, probe after
        when(validRs.next()).thenReturn(before != null, true, before != null, true);
        int[] calls = {0};
        when(validRs.getBoolean(1)).thenAnswer(invocation -> before != null && calls[0]++ % 2 == 0 ? before : after);
    }

    @Test
    void ensureSchema_doesNotBuildTheLargeIndexesInline_butStartsTheBackgroundBuildOnce() throws Exception {
        var launched = new AtomicInteger();
        store.indexBuildLauncher = task -> launched.incrementAndGet();
        when(preparedStatement.executeQuery()).thenReturn(resultSet);

        store.getEntries("conv-1", 0, 10);
        store.countByConversation("conv-1");

        assertEquals(1, launched.get(), "one background build per store");
        ArgumentCaptor<String> ddl = ArgumentCaptor.forClass(String.class);
        verify(statement, atLeastOnce()).execute(ddl.capture());
        assertTrue(ddl.getAllValues().stream().noneMatch(sql -> sql.contains("idx_audit_user") || sql.contains("idx_audit_task")),
                "the audit-writer thread must not build them: " + ddl.getAllValues());
    }

    @Test
    void buildLateIndexes_createsConcurrentlyUnderAnAdvisoryLock() throws Exception {
        stubIndexState(true, null, true);

        store.buildLateIndexes();

        verify(connection).setAutoCommit(true);
        verify(statement).execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_user ON audit_ledger (user_id)");
        verify(statement).execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS idx_audit_task ON audit_ledger (task_id, created_at DESC)");
        verify(statement, never()).execute(startsWith("DROP INDEX"));
        verify(connection, times(2)).prepareStatement("SELECT pg_advisory_unlock(?, ?)");
    }

    @Test
    void buildLateIndexes_repairsAnIndexAnInterruptedBuildLeftInvalid() throws Exception {
        stubIndexState(true, false, true);

        store.buildLateIndexes();

        verify(statement).execute("DROP INDEX CONCURRENTLY IF EXISTS idx_audit_user");
        verify(statement).execute("DROP INDEX CONCURRENTLY IF EXISTS idx_audit_task");
    }

    @Test
    void buildLateIndexes_anIndexStillInvalidAfterItsBuild_isAnErrorSoItIsRetried() throws Exception {
        stubIndexState(true, null, false);

        assertThrows(SQLException.class, () -> store.buildLateIndexes());
    }

    @Test
    void buildLateIndexes_lockHeldByAnotherInstance_buildsNothing() throws Exception {
        stubIndexState(false, null, true);

        var thrown = assertThrows(SQLException.class, () -> store.buildLateIndexes());

        assertEquals("55P03", thrown.getSQLState());
        verify(statement, never()).execute(startsWith("CREATE INDEX CONCURRENTLY"));
    }
}
