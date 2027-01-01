/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration tests for {@link PostgresAuditStore} using Testcontainers.
 *
 * @since 6.0.0
 */
@DisplayName("PostgresAuditStore IT")
class PostgresAuditStoreTest extends PostgresTestBase {

    private static PostgresAuditStore store;
    private static DataSource ds;

    @BeforeAll
    static void init() {
        var dsInstance = createDataSourceInstance();
        ds = dsInstance.get();
        IJsonSerialization json = new JsonSerialization(
                SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        store = new PostgresAuditStore(dsInstance, json);
    }

    @BeforeEach
    void clean() {
        try {
            truncateTables(ds, "audit_ledger");
        } catch (SQLException ignored) {
        }
    }

    // ─── Core CRUD ──────────────────────────────────────────────

    @Nested
    @DisplayName("appendEntry + query")
    class AppendAndQuery {

        @Test
        @DisplayName("single entry round-trip")
        void singleEntry() {
            AuditEntry entry = createEntry("conv1", "agent1", 1, "user1", "parser", "input", 0, 0, 42L);
            store.appendEntry(entry);

            List<AuditEntry> results = store.getEntries("conv1", 0, 10);
            assertEquals(1, results.size());
            assertEquals("conv1", results.getFirst().conversationId());
            assertEquals("agent1", results.getFirst().agentId());
            assertEquals(42L, results.getFirst().durationMs());
        }

        @Test
        @DisplayName("multiple entries — ordered by created_at DESC")
        void multipleEntries() {
            store.appendEntry(createEntry("conv1", "agent1", 1, "user1", "parser", "input", 0, 0, 10L));
            store.appendEntry(createEntry("conv1", "agent1", 1, "user1", "behavior", "rules", 0, 1, 20L));
            store.appendEntry(createEntry("conv1", "agent1", 1, "user1", "llm", "langchain", 0, 2, 30L));

            List<AuditEntry> results = store.getEntries("conv1", 0, 10);
            assertEquals(3, results.size());
            // All 3 entries should be present — verify by taskId
            var taskIds = results.stream().map(AuditEntry::taskId).toList();
            assertTrue(taskIds.contains("parser"));
            assertTrue(taskIds.contains("behavior"));
            assertTrue(taskIds.contains("llm"));
        }

        @Test
        @DisplayName("getEntries with skip and limit")
        void skipAndLimit() {
            for (int i = 0; i < 5; i++) {
                store.appendEntry(createEntry("conv2", "a", 1, "u", "task" + i, "t", 0, i, i));
            }

            List<AuditEntry> page1 = store.getEntries("conv2", 0, 2);
            assertEquals(2, page1.size());

            List<AuditEntry> page2 = store.getEntries("conv2", 2, 2);
            assertEquals(2, page2.size());
        }

        @Test
        @DisplayName("empty conversation — returns empty list")
        void emptyConversation() {
            List<AuditEntry> results = store.getEntries("nonexistent", 0, 10);
            assertTrue(results.isEmpty());
        }
    }

    // ─── Batch insert ───────────────────────────────────────────

    @Nested
    @DisplayName("appendBatch")
    class BatchInsert {

        @Test
        @DisplayName("batch insert multiple entries")
        void batchInsert() {
            var entries = List.of(
                    createEntry("conv3", "a", 1, "u", "t1", "t", 0, 0, 10),
                    createEntry("conv3", "a", 1, "u", "t2", "t", 0, 1, 20));
            store.appendBatch(entries);

            assertEquals(2, store.countByConversation("conv3"));
        }

        @Test
        @DisplayName("null batch — no-op")
        void nullBatch() {
            assertDoesNotThrow(() -> store.appendBatch(null));
        }

        @Test
        @DisplayName("empty batch — no-op")
        void emptyBatch() {
            assertDoesNotThrow(() -> store.appendBatch(List.of()));
        }
    }

    // ─── Query by agent/user ────────────────────────────────────

    @Nested
    @DisplayName("Query by agent and user")
    class QueryFilters {

        @Test
        @DisplayName("getEntriesByAgent — filters by agentId")
        void byAgent() {
            store.appendEntry(createEntry("c1", "agentA", 1, "u", "t", "t", 0, 0, 10));
            store.appendEntry(createEntry("c2", "agentB", 1, "u", "t", "t", 0, 0, 10));

            List<AuditEntry> results = store.getEntriesByAgent("agentA", null, 0, 10);
            assertEquals(1, results.size());
            assertEquals("agentA", results.getFirst().agentId());
        }

        @Test
        @DisplayName("getEntriesByAgent — filters by agentId + version")
        void byAgentAndVersion() {
            store.appendEntry(createEntry("c1", "agentA", 1, "u", "t", "t", 0, 0, 10));
            store.appendEntry(createEntry("c2", "agentA", 2, "u", "t", "t", 0, 0, 10));

            List<AuditEntry> results = store.getEntriesByAgent("agentA", 2, 0, 10);
            assertEquals(1, results.size());
            assertEquals(2, results.getFirst().agentVersion());
        }

        @Test
        @DisplayName("getEntriesByUserId — filters by userId")
        void byUser() {
            store.appendEntry(createEntry("c1", "a", 1, "user1", "t", "t", 0, 0, 10));
            store.appendEntry(createEntry("c2", "a", 1, "user2", "t", "t", 0, 0, 10));

            List<AuditEntry> results = store.getEntriesByUserId("user1", 0, 10);
            assertEquals(1, results.size());
        }

        @Test
        @DisplayName("countByConversation — returns correct count")
        void count() {
            store.appendEntry(createEntry("conv_count", "a", 1, "u", "t1", "t", 0, 0, 10));
            store.appendEntry(createEntry("conv_count", "a", 1, "u", "t2", "t", 0, 1, 20));
            store.appendEntry(createEntry("other", "a", 1, "u", "t3", "t", 0, 0, 30));

            assertEquals(2, store.countByConversation("conv_count"));
            assertEquals(1, store.countByConversation("other"));
            assertEquals(0, store.countByConversation("nonexistent"));
        }
    }

    // ─── GDPR ───────────────────────────────────────────────────

    @Nested
    @DisplayName("GDPR Pseudonymization")
    class Gdpr {

        @Test
        @DisplayName("pseudonymize replaces userId")
        void pseudonymize() {
            store.appendEntry(createEntry("c1", "a", 1, "real_user", "t", "t", 0, 0, 10));
            store.appendEntry(createEntry("c2", "a", 1, "real_user", "t", "t", 0, 0, 10));
            store.appendEntry(createEntry("c3", "a", 1, "other_user", "t", "t", 0, 0, 10));

            long updated = store.pseudonymizeByUserId("real_user", "anon_123");
            assertEquals(2, updated);

            // Verify pseudonymization
            List<AuditEntry> results = store.getEntriesByUserId("anon_123", 0, 10);
            assertEquals(2, results.size());
            assertTrue(store.getEntriesByUserId("real_user", 0, 10).isEmpty());
        }

        @Test
        @DisplayName("pseudonymize non-existent user — returns 0")
        void pseudonymizeNonExistent() {
            assertEquals(0, store.pseudonymizeByUserId("ghost", "anon"));
        }
    }

    // ─── JSONB data round-trip ──────────────────────────────────

    @Test
    @DisplayName("JSONB data — input/output/actions round-trip")
    void jsonbDataRoundTrip() {
        var entry = new AuditEntry(UUID.randomUUID().toString(), "conv_json", "agent1", 1,
                "user1", "test", 0, "llm_task", "langchain", 0, 100L,
                Map.of("userInput", "hello"), Map.of("output", List.of("world")),
                Map.of("compiledPrompt", "You are...", "modelName", "gpt-4"),
                null, List.of("greet", "respond"), 0.05,
                Instant.now().truncatedTo(ChronoUnit.MILLIS), "hmac_val", null);

        store.appendEntry(entry);

        var results = store.getEntries("conv_json", 0, 10);
        assertEquals(1, results.size());
        var found = results.getFirst();
        assertEquals("hello", found.input().get("userInput"));
        assertNotNull(found.output());
        assertEquals(List.of("greet", "respond"), found.actions());
        assertEquals("hmac_val", found.hmac());
    }

    /**
     * G18 tamper detection rests entirely on this column: a per-entry HMAC cannot
     * see a <em>deleted</em> row, so a gap in the chain is the only evidence a
     * removal leaves behind. PostgreSQL originally persisted no sequence at all,
     * which left every Postgres deployment silently without deletion detection
     * while MongoDB had it — and reported that as UNAVAILABLE, which reads like
     * "not applicable" rather than "unprotected".
     * <p>
     * Asserting the exact values (not merely that the query stops throwing) is what
     * makes this a regression test: dropping the column from SELECT_ALL fails
     * loudly, but so does reading back a value the writer never wrote.
     */
    @Test
    @DisplayName("chain sequence survives the write/read round-trip")
    void sequenceRoundTrip() {
        store.appendEntry(createEntry("conv_seq", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(0L));
        store.appendEntry(createEntry("conv_seq", "agent1", 1, "user1", "behavior", "rules", 0, 1, 20L).withSequence(1L));
        store.appendEntry(createEntry("conv_seq", "agent1", 1, "user1", "llm", "langchain", 0, 2, 30L).withSequence(2L));

        var sequences = store.getEntries("conv_seq", 0, 10).stream().map(AuditEntry::sequence).sorted().toList();

        assertEquals(List.of(0L, 1L, 2L), sequences);
    }

    /**
     * Rows written before the sequence column existed are back-filled by the
     * migration's DEFAULT. They must read back as {@link AuditEntry#UNSEQUENCED} so
     * verification reports them as unverifiable rather than mistaking a pre-upgrade
     * ledger for a tampered one.
     */
    @Test
    @DisplayName("pre-migration rows read back as UNSEQUENCED, not as a broken chain")
    void legacyRowsReadAsUnsequenced() {
        store.appendEntry(createEntry("conv_legacy", "agent1", 1, "user1", "parser", "input", 0, 0, 10L));

        var results = store.getEntries("conv_legacy", 0, 10);

        assertEquals(1, results.size());
        assertEquals(AuditEntry.UNSEQUENCED, results.getFirst().sequence());
    }

    /**
     * The store must advertise support, or {@code AuditLedgerService} skips
     * assigning a sequence entirely and the column above is only ever written with
     * the sentinel — the exact shape of the original defect.
     */
    @Test
    @DisplayName("advertises sequence support so the ledger actually assigns one")
    void advertisesSequenceSupport() {
        assertTrue(store.supportsSequence());
    }

    /**
     * The batched read behind the ledger's flush-time collision check: the highest
     * stored position of each conversation asked about, in one query, and
     * UNSEQUENCED for one with no sequenced row — never a missing key.
     */
    @Test
    @DisplayName("maxSequences answers every conversation asked about, in one query")
    void maxSequencesAnswersEveryConversation() {
        store.appendEntry(createEntry("conv_a", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(0L));
        store.appendEntry(createEntry("conv_a", "agent1", 1, "user1", "llm", "langchain", 0, 1, 10L).withSequence(4L));
        store.appendEntry(createEntry("conv_a", "agent1", 1, "user1", "behavior", "rules", 0, 2, 10L).withSequence(2L));
        store.appendEntry(createEntry("conv_b", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(0L));
        store.appendEntry(createEntry("conv_legacy", "agent1", 1, "user1", "parser", "input", 0, 0, 10L));

        var maxima = store.maxSequences(List.of("conv_a", "conv_b", "conv_legacy", "conv_none"));

        assertEquals(Map.of("conv_a", 4L, "conv_b", 0L, "conv_legacy", AuditEntry.UNSEQUENCED, "conv_none", AuditEntry.UNSEQUENCED), maxima);
        for (String id : List.of("conv_a", "conv_b", "conv_legacy", "conv_none")) {
            assertEquals(store.maxSequence(id), maxima.get(id), "agrees with maxSequence for " + id);
        }
        assertTrue(store.maxSequences(List.of()).isEmpty());
    }

    @Test
    @DisplayName("firstSignedSequences is the lowest position with a signature, for a whole batch as for each conversation alone")
    void firstSignedSequences() {
        store.appendEntry(signedAt("conv_a", 0, null));
        store.appendEntry(signedAt("conv_a", 1, " "));
        store.appendEntry(signedAt("conv_a", 5, "v5:signed"));
        store.appendEntry(signedAt("conv_a", 3, "v5:signed"));
        store.appendEntry(signedAt("conv_b", 0, null));
        store.appendEntry(signedAt("conv_b", AuditEntry.UNSEQUENCED, "signed"));

        List<AuditEntry> many = new ArrayList<>();
        for (int i = 0; i < 97; i++) {
            many.add(signedAt("conv_" + i, 0, null));
            many.add(signedAt("conv_" + i, 1 + i, "v5:signed"));
            many.add(signedAt("conv_" + i, 200, "v5:signed"));
        }
        store.appendBatch(many);
        List<String> ids = new ArrayList<>(List.of("conv_a", "conv_b", "conv_none"));
        for (int i = 0; i < 97; i++) {
            ids.add("conv_" + i);
        }

        var batch = store.firstSignedSequences(ids);

        assertEquals(98, batch.size());
        assertEquals(3L, batch.get("conv_a"));
        assertEquals(97L, batch.get("conv_96"));
        for (String id : ids) {
            assertEquals(batch.containsKey(id) ? Map.of(id, batch.get(id)) : Map.of(), store.firstSignedSequences(List.of(id)), id);
        }
        assertTrue(store.firstSignedSequences(List.of()).isEmpty());
    }

    private static AuditEntry signedAt(String conversationId, long sequence, String hmac) {
        return new AuditEntry(UUID.randomUUID().toString(), conversationId, "agent1", 1, "user1", "production", 0, "parser", "input", 0, 10L,
                null, null, null, null, null, 0.0, Instant.now(), hmac, null, sequence);
    }

    // ─── Equal timestamps (scheduling-alerts-audit-2) ───────────

    /**
     * A turn's fast tasks are stamped in the same millisecond. Ordered by timestamp
     * alone, a window that cut through such a tie group kept some sequences and
     * dropped others, and chain verification reported an intact conversation
     * BROKEN.
     */
    @Test
    @DisplayName("chain-order windows are contiguous on the chain even inside a same-millisecond tie group")
    void chainOrderIsContiguousAcrossEqualTimestamps() {
        Instant sameMillis = Instant.parse("2026-12-01T10:00:00.123Z");
        for (long sequence = 0; sequence < 6; sequence++) {
            store.appendEntry(atSameMillis("conv_ties", "user_ties", sameMillis).withSequence(sequence));
        }

        assertEquals(List.of(5L, 4L, 3L), sequencesOf(store.getEntriesInChainOrder("conv_ties", 0, 3)));
        assertEquals(List.of(2L, 1L, 0L), sequencesOf(store.getEntriesInChainOrder("conv_ties", 3, 3)));
    }

    /**
     * The erasure sweep pages through a user's rows; without a unique tie-breaker a
     * page boundary inside a tie group could leave a row on neither page.
     */
    @Test
    @DisplayName("a user's pages cover every row exactly once when timestamps are equal")
    void userPagesCoverEveryRowWithEqualTimestamps() {
        Instant sameMillis = Instant.parse("2026-12-01T10:00:00.123Z");
        Set<String> written = new HashSet<>();
        for (int i = 0; i < 7; i++) {
            AuditEntry entry = atSameMillis("conv_user_ties_" + i, "user_ties", sameMillis);
            written.add(entry.id());
            store.appendEntry(entry);
        }

        List<String> seen = new ArrayList<>();
        for (int skip = 0; skip < 7; skip += 2) {
            store.getEntriesByUserId("user_ties", skip, 2).forEach(entry -> seen.add(entry.id()));
        }
        assertEquals(7, seen.size(), "no row twice");
        assertEquals(written, new HashSet<>(seen), "and none missing");
    }

    private static List<Long> sequencesOf(List<AuditEntry> entries) {
        return entries.stream().map(AuditEntry::sequence).toList();
    }

    private static AuditEntry atSameMillis(String convId, String userId, Instant timestamp) {
        return new AuditEntry(UUID.randomUUID().toString(), convId, "agent1", 1, userId, "test", 0, "task", "t", 0, 1L,
                null, null, null, null, null, 0.0, timestamp, null, null);
    }

    /**
     * One read answers both seed questions: no row at all is NO_ENTRIES (the ledger
     * then skips the count), a row without a sequence is UNSEQUENCED (the ledger
     * still counts), and maxSequence keeps reporting UNSEQUENCED for both.
     */
    @Test
    @DisplayName("maxSequenceOrNoEntries tells a conversation with no rows from one with unsequenced rows")
    void maxSequenceOrNoEntriesTellsNoRowsFromLegacyRows() {
        store.appendEntry(createEntry("conv_a", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(0L));
        store.appendEntry(createEntry("conv_a", "agent1", 1, "user1", "llm", "langchain", 0, 1, 10L).withSequence(3L));
        store.appendEntry(createEntry("conv_legacy", "agent1", 1, "user1", "parser", "input", 0, 0, 10L));

        assertEquals(3L, store.maxSequenceOrNoEntries("conv_a"));
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv_legacy"));
        assertEquals(IAuditStore.NO_ENTRIES, store.maxSequenceOrNoEntries("conv_none"));
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequence("conv_none"), "maxSequence's contract is unchanged");
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequence("conv_legacy"));
        assertEquals(3L, store.maxSequence("conv_a"));

        // a corrupt or hand-edited row holding the sentinel value, or below it, is
        // counted
        store.appendEntry(createEntry("conv_minus2", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(-2L));
        store.appendEntry(createEntry("conv_minus5", "agent1", 1, "user1", "parser", "input", 0, 0, 10L).withSequence(-5L));
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv_minus2"));
        assertEquals(AuditEntry.UNSEQUENCED, store.maxSequenceOrNoEntries("conv_minus5"));
    }

    // ─── Helpers ────────────────────────────────────────────────

    private static AuditEntry createEntry(String convId, String agentId, int version,
                                          String userId, String taskId, String taskType,
                                          int stepIdx, int taskIdx, long durationMs) {
        return new AuditEntry(UUID.randomUUID().toString(), convId, agentId, version,
                userId, "test", stepIdx, taskId, taskType, taskIdx, durationMs,
                null, null, null, null, null, 0.0,
                Instant.now(), null, null);
    }

}
