/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.memory.ConcurrentConversationModificationException;
import ai.labs.eddi.engine.memory.ConversationFencedException;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.ConversationTooLargeException;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.PreviousConversationState;
import ai.labs.eddi.engine.memory.model.ConversationActivitySummary;
import ai.labs.eddi.engine.memory.model.ConversationGenerationCandidate;
import ai.labs.eddi.engine.memory.model.GenerationUpgradeOutcome;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.org.OrgSql;
import ai.labs.eddi.engine.lifecycle.exceptions.ConversationPauseException;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.ContinuationWithdrawal;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import ai.labs.eddi.engine.memory.model.StepAgentVersions;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import io.quarkus.arc.DefaultBean;
import org.jboss.logging.Logger;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static ai.labs.eddi.engine.model.Context.ContextType.valueOf;
import static ai.labs.eddi.engine.memory.model.ConversationState.ENDED;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL implementation of {@link IConversationMemoryStore}.
 * <p>
 * Stores conversation snapshots as JSONB in a dedicated
 * {@code conversation_memories} table with extracted indexed columns for
 * efficient querying.
 */
@ApplicationScoped
@DefaultBean
public class PostgresConversationMemoryStore implements IConversationMemoryStore, IResourceStore<ConversationMemorySnapshot> {

    private static final Logger LOGGER = Logger.getLogger(PostgresConversationMemoryStore.class);

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS conversation_memories (
                id UUID PRIMARY KEY,
                AGENT_ID TEXT NOT NULL,
                AGENT_VERSION INTEGER NOT NULL,
                conversation_state TEXT NOT NULL DEFAULT 'IN_PROGRESS',
                data JSONB NOT NULL
            )
            """;

    /**
     * How many times an append re-applies itself on a newer revision before giving
     * up and reporting the conflict. Mirrors the MongoDB store's bound.
     */
    private static final int MAX_APPEND_ATTEMPTS = 5;

    /**
     * The cluster fencing clause — see {@code ConversationMemoryStore.withFence}.
     * Appended only to the SQL of a write that carries a token, so an unfenced
     * write (single node, degraded mode) runs exactly the statement it always did.
     */
    private static final String FENCE_CLAUSE = " AND COALESCE((data->>'_fence')::bigint, 0) <= ?";

    private static final String CREATE_INDEX_STATE = "CREATE INDEX IF NOT EXISTS idx_conv_state ON conversation_memories (conversation_state)";
    private static final String CREATE_INDEX_AGENT = "CREATE INDEX IF NOT EXISTS idx_conv_agent ON conversation_memories (AGENT_ID, AGENT_VERSION)";
    /**
     * The continuation recovery sweep (#1180): a partial expression index over the
     * outbox record's {@code sweepAt} — its place in the sweep's queue, which a
     * sweep moves back after a failure — holding only the conversations whose
     * latest step decided to continue and whose record no sweep has handled yet.
     * The sweep's WHERE repeats the index predicate and expression verbatim, which
     * is what lets the planner use it.
     * <p>
     * It arrived after the table already held production data, so it is built
     * {@code CONCURRENTLY} on a background thread
     * ({@link #buildPendingContinuationIndex}) rather than in
     * {@link #initSchema()}: a plain build takes a SHARE lock and would stop every
     * conversation write for the length of a full-table scan. Until it is valid the
     * sweep reads nothing ({@link #findPendingContinuations}), so it never scans
     * the table either.
     */
    private static final String PENDING_CONTINUATION_PRESENT = "(data->'pendingContinuation') IS NOT NULL";
    private static final String PENDING_CONTINUATION_UNHANDLED = "(data->'pendingContinuation'->'decidedAt') IS NOT NULL";
    private static final String PENDING_CONTINUATION_NUMBER = " AND (data->'pendingContinuation'->>'number')::int = ?"
            + " AND (data->'pendingContinuation'->>'decisionId') IS NOT DISTINCT FROM ?::text";
    /**
     * The record's place in the queue, as an expression that cannot fail: a
     * {@code sweepAt} that is not a JSON number (a record edited by hand) yields
     * {@code NULL} instead of a cast error. A cast error would fail the index build
     * — and with it every sweep read, for every conversation, while the index is
     * not valid — or refuse every later write of that row. Such a record is out of
     * the sweep's reach ({@code NULL} never compares below a cutoff), as it is on
     * MongoDB, where a string never compares below a number; the engine itself only
     * ever writes a number there. {@code numeric}, not {@code bigint}: the JSON
     * number cast never fails on a fraction or a huge value either.
     */
    static final String PENDING_CONTINUATION_SWEEP_AT = "(CASE WHEN jsonb_typeof(data->'pendingContinuation'->'sweepAt') = 'number'"
            + " THEN (data->'pendingContinuation'->'sweepAt')::numeric END)";
    /**
     * Named apart from the indexes earlier builds of #1180 created (over
     * {@code decidedAt}, then over a {@code sweepAt} cast that could fail):
     * {@code IF NOT EXISTS} would keep their definitions.
     */
    public static final String PENDING_CONTINUATION_INDEX = "idx_conv_pending_continuation_queue";
    private static final String CREATE_INDEX_PENDING_CONTINUATION = "CREATE INDEX CONCURRENTLY IF NOT EXISTS " + PENDING_CONTINUATION_INDEX
            + " ON conversation_memories (" + PENDING_CONTINUATION_SWEEP_AT + ") WHERE " + PENDING_CONTINUATION_UNHANDLED;
    /** First half of the index build's advisory lock key ("pcon"). */
    private static final int PENDING_CONTINUATION_INDEX_LOCK = 0x70636f6e;
    /** Delays before the retries of an index build that failed transiently. */
    private static final long[] INDEX_RETRY_DELAYS_MILLIS = {30_000L, 120_000L, 600_000L};

    /** Where the index build runs: a virtual thread; replaced in tests. */
    Consumer<Runnable> indexBuildLauncher = task -> Thread.ofVirtual().name("pg-pending-continuation-index").start(task);
    private final AtomicBoolean indexBuildStarted = new AtomicBoolean();
    private volatile boolean pendingContinuationIndexReady;

    private final Instance<DataSource> dataSourceInstance;
    private final IJsonSerialization jsonSerialization;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresConversationMemoryStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.jsonSerialization = jsonSerialization;
    }

    private void ensureSchema() {
        // Lock-free once the table exists: this runs on every load, the hottest read
        // in the engine.
        if (!schemaInitialized) {
            initSchema();
        }
    }

    private synchronized void initSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresConversationMemoryStore", (conn, stmt) -> {
                stmt.execute(CREATE_TABLE);
                PostgresSchema.ensureIndex(conn, stmt, "conversation_memories", CREATE_INDEX_STATE);
                PostgresSchema.ensureIndex(conn, stmt, "conversation_memories", CREATE_INDEX_AGENT);
                OrgSql.ensureOrgColumn(conn, "conversation_memories");
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize conversation_memories table", e);
        }
    }

    /**
     * Runs {@link #buildPendingContinuationIndex} with its retries. Every way out
     * but a finished build — the retries used up, an interrupt, a
     * {@link RuntimeException} — clears {@code indexBuildStarted}, so the next
     * sweep that finds no index starts another round instead of waiting on a build
     * nobody runs any more.
     */
    private void buildPendingContinuationIndexWithRetries() {
        boolean built = false;
        try {
            for (int attempt = 0;; attempt++) {
                try {
                    buildPendingContinuationIndex();
                    built = true;
                    return;
                } catch (SQLException e) {
                    if (attempt >= INDEX_RETRY_DELAYS_MILLIS.length) {
                        LOGGER.warnf("Could not build the index %s (%s). Continuation crash recovery waits for it: the next sweep "
                                + "starts another round of attempts, or build it by hand (docs/long-jobs.md#crash-recovery).",
                                PENDING_CONTINUATION_INDEX, e.getMessage());
                        // Not for good: a sweep that finds no index starts the next round, so
                        // recovery comes back without a restart once the cause is gone.
                        return;
                    }
                    LOGGER.infof("Index %s build failed (%s); retrying in %d s", PENDING_CONTINUATION_INDEX, e.getMessage(),
                            INDEX_RETRY_DELAYS_MILLIS[attempt] / 1000);
                    try {
                        Thread.sleep(INDEX_RETRY_DELAYS_MILLIS[attempt]);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        } catch (RuntimeException e) {
            // Not an SQLException (a pool that refused the connection, a driver fault):
            // not retried here; the next sweep that finds no index starts another round.
            LOGGER.warnf("Could not build the index %s (%s); the next sweep tries again", PENDING_CONTINUATION_INDEX, e.toString());
        } finally {
            if (!built) {
                indexBuildStarted.set(false);
            }
        }
    }

    /**
     * Builds the sweep's index with {@code CREATE INDEX CONCURRENTLY}, which does
     * not block writes, under a session advisory lock so replicas starting together
     * do not build it twice. An index an interrupted build left INVALID is dropped
     * and rebuilt; a build that ends INVALID throws, so it is retried.
     */
    void buildPendingContinuationIndex() throws SQLException {
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            conn.setAutoCommit(true); // CREATE INDEX CONCURRENTLY refuses to run inside a transaction
            boolean locked;
            try {
                locked = advisoryLock(conn, "SELECT pg_try_advisory_lock(?, 0)");
            } catch (SQLException | RuntimeException e) {
                // The server may have granted the lock before reading or closing the
                // answer failed: the outcome is unknown, so the session is discarded
                // rather than handed back to the pool possibly still holding it.
                discardSession(conn);
                throw e;
            }
            if (!locked) {
                throw new SQLException("another instance is building " + PENDING_CONTINUATION_INDEX, "55P03");
            }
            try (Statement stmt = conn.createStatement()) {
                if (Boolean.FALSE.equals(PostgresAuditStore.isIndexValid(conn, PENDING_CONTINUATION_INDEX))) {
                    stmt.execute("DROP INDEX CONCURRENTLY IF EXISTS " + PENDING_CONTINUATION_INDEX);
                }
                stmt.execute(CREATE_INDEX_PENDING_CONTINUATION);
                if (!Boolean.TRUE.equals(PostgresAuditStore.isIndexValid(conn, PENDING_CONTINUATION_INDEX))) {
                    throw new SQLException("index " + PENDING_CONTINUATION_INDEX + " is not valid after its build", "55000");
                }
                pendingContinuationIndexReady = true;
            } finally {
                releaseIndexLock(conn);
            }
        }
    }

    /**
     * Releases the build's session lock. An unlock that fails (or finds the lock
     * not held) must not hand the session back to the pool still holding it: every
     * later build on another session would then fail to take the lock, and the
     * sweep stay without its index until that pooled session ended. So the physical
     * connection is discarded instead ({@link Connection#abort}), which ends the
     * session and its lock. Never throws, so a build's own failure stays the
     * exception the caller sees.
     */
    private static void releaseIndexLock(Connection conn) {
        boolean released;
        try {
            released = advisoryLock(conn, "SELECT pg_advisory_unlock(?, 0)");
        } catch (SQLException | RuntimeException e) {
            LOGGER.warnf("Could not release the build lock of %s (%s); discarding its connection", PENDING_CONTINUATION_INDEX, e.getMessage());
            released = false;
        }
        if (!released) {
            discardSession(conn);
        }
    }

    /**
     * Ends the physical session ({@link Connection#abort}), and with it any session
     * lock it holds. Never throws.
     */
    private static void discardSession(Connection conn) {
        try {
            conn.abort(Runnable::run);
        } catch (SQLException | RuntimeException e) {
            LOGGER.warnf("Discarding the connection that built %s failed: %s", PENDING_CONTINUATION_INDEX, e.getMessage());
        }
    }

    private static boolean advisoryLock(Connection conn, String sql) throws SQLException {
        // org-scoped: takes or releases an advisory lock, and reads no table
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, PENDING_CONTINUATION_INDEX_LOCK);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /**
     * Whether the sweep's index exists and is valid — once true, it stays true.
     * Asked again on every sweep until then, so an index another replica (or an
     * operator) built is picked up without a restart.
     */
    private boolean pendingContinuationIndexReady(Connection conn) throws SQLException {
        if (!pendingContinuationIndexReady && Boolean.TRUE.equals(PostgresAuditStore.isIndexValid(conn, PENDING_CONTINUATION_INDEX))) {
            pendingContinuationIndexReady = true;
        }
        return pendingContinuationIndexReady;
    }

    @Override
    public String storeConversationMemorySnapshot(ConversationMemorySnapshot snapshot) throws IResourceStore.ResourceStoreException {
        IConversationMemoryStore.carryQueuePlace(this, snapshot);
        ensureSchema();
        stamp(snapshot);
        try {
            String conversationId = snapshot.getConversationId();

            if (conversationId != null) {
                if (isPureAppend(snapshot)) {
                    appendConversationSteps(snapshot);
                    return conversationId;
                }
                long expectedRevision = snapshot.getRevision();
                // The revision the write CREATES, stamped before serializing: the row
                // stores the snapshot verbatim, so the persisted _rev must be the new one
                // or the guard below would keep matching the same revision forever.
                long loadedHistoryRevision = snapshot.getHistoryRevision();
                snapshot.setRevision(expectedRevision + 1);
                // A full-row write may rewrite the history, so it records itself as the
                // latest rewrite; an append in flight elsewhere reads this before retrying.
                snapshot.setHistoryRevision(expectedRevision + 1);
                Long fenceToken = snapshot.getFenceToken();
                Long loadedFence = snapshot.getFence();
                snapshot.setFence(snapshot.effectiveFence());
                // Serialized HERE and nowhere earlier: the append path above returns
                // without a full-document body, and this is the whole point of the
                // append path. Serializing up front cost every call one full
                // serialization of the entire conversation that nothing then used.
                String json = PostgresText.json(jsonSerialization.serialize(snapshot));
                // Update existing, guarded on the revision this write was derived from.
                // COALESCE because a row written before _rev existed carries no such key
                // and must still be writable (it upgrades in the process).
                // The last clause refuses to replace a stored ENDED unless this write ends
                // the conversation itself: ending is a narrow state write that does not
                // move _rev, so the revision guard alone would let a turn already in flight
                // resurrect it — see ConversationMemoryStore.fullReplaceFilter.
                // `_fence` never comes from the body (A4): see fencedData.
                String sql = "UPDATE conversation_memories SET AGENT_ID = ?, AGENT_VERSION = ?, conversation_state = ?, data = "
                        + fencedData(fenceToken) + """

                                WHERE id = ?::uuid AND COALESCE((data->>'_rev')::bigint, 0) = ?
                                  AND (conversation_state IS DISTINCT FROM 'ENDED' OR ? = 'ENDED')
                                """;
                if (fenceToken != null) {
                    sql = sql.stripTrailing() + FENCE_CLAUSE;
                }
                OrgSql.Predicate org = OrgSql.predicate();
                sql = sql.stripTrailing() + org.sql();
                try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                    int i = 1;
                    ps.setString(i++, snapshot.getAgentId());
                    ps.setInt(i++, snapshot.getAgentVersion());
                    ps.setString(i++, snapshot.getConversationState().name());
                    ps.setString(i++, json);
                    if (fenceToken != null) {
                        ps.setLong(i++, fenceToken);
                    }
                    i = bindPendingContinuation(ps, i, snapshot);
                    ps.setString(i++, conversationId);
                    ps.setLong(i++, expectedRevision);
                    ps.setString(i++, snapshot.getConversationState().name());
                    if (fenceToken != null) {
                        ps.setLong(i++, fenceToken);
                    }
                    org.bind(ps, i);
                    // No upsert on purpose: zero affected rows means either the row was
                    // deleted while the turn was running (GDPR erasure, retention sweep) or
                    // another writer committed first. Discarding the count dropped the
                    // turn's memory silently and still returned a normal response to the
                    // caller — surface the conflict instead, exactly as the MongoDB store
                    // does.
                    if (ps.executeUpdate() == 0) {
                        // Leave the caller's snapshot describing the revision it was actually
                        // derived from, so a retry re-presents that one.
                        snapshot.setRevision(expectedRevision);
                        snapshot.setHistoryRevision(loadedHistoryRevision);
                        snapshot.setFence(loadedFence);
                        throw conversationNotWritten(conn, conversationId, expectedRevision, fenceToken, org);
                    }
                }
                snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
            } else {
                // Insert new
                conversationId = UUID.randomUUID().toString();
                snapshot.setId(conversationId);
                // A fresh conversation starts at revision 1, so a legacy-shaped row (no
                // _rev, read as UNVERSIONED_REVISION) can never be mistaken for one.
                snapshot.setRevision(ConversationMemorySnapshot.UNVERSIONED_REVISION + 1);
                snapshot.setHistoryRevision(ConversationMemorySnapshot.UNVERSIONED_REVISION + 1);
                snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
                String json2 = PostgresText.json(jsonSerialization.serialize(snapshot)); // re-serialize with ID and revision
                String sql = """
                        INSERT INTO conversation_memories (id, AGENT_ID, AGENT_VERSION, conversation_state, data, org_id)
                        VALUES (?::uuid, ?, ?, ?, ?::jsonb, ?)
                        """;
                try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, conversationId);
                    ps.setString(2, snapshot.getAgentId());
                    ps.setInt(3, snapshot.getAgentVersion());
                    ps.setString(4, snapshot.getConversationState() != null ? snapshot.getConversationState().name() : "IN_PROGRESS");
                    ps.setString(5, json2);
                    ps.setString(6, snapshot.getOrgId());
                    ps.executeUpdate();
                }
            }
            return conversationId;
        } catch (IOException | SQLException e) {
            throw new RuntimeException("Failed to store conversation memory", e);
        }
    }

    @Override
    public boolean storeConversationMemorySnapshotIfState(ConversationMemorySnapshot snapshot, ConversationState expectedState)
            throws IResourceStore.ResourceStoreException {
        IConversationMemoryStore.carryQueuePlace(this, snapshot);
        ensureSchema();
        stamp(snapshot);
        String conversationId = snapshot.getConversationId();
        if (conversationId == null || expectedState == null) {
            // A conditional store only makes sense against an existing row with a known
            // expected state. expectedState can be null when the caller derives it from
            // a live lookup (say-path preTurnPersistedState, undo/redo loaded state) and
            // the row was deleted concurrently — treat as a CAS miss, not an NPE at
            // expectedState.name().
            return false;
        }
        try {
            long expectedRevision = snapshot.getRevision();
            long loadedHistoryRevision = snapshot.getHistoryRevision();
            Long fenceToken = snapshot.getFenceToken();
            Long loadedFence = snapshot.getFence();
            snapshot.setRevision(expectedRevision + 1);
            snapshot.setHistoryRevision(expectedRevision + 1);
            snapshot.setFence(snapshot.effectiveFence());
            String json = PostgresText.json(jsonSerialization.serialize(snapshot));
            // Atomic compare-and-store on BOTH arbiters: the state column (see
            // compareAndSetState), so a concurrent terminal writer that moved the row off
            // expectedState is not overwritten; and the revision, so a concurrent
            // NON-terminal writer — a say turn that appended a step while an undo was in
            // flight — is not overwritten either, which the state filter alone cannot see
            // because both writers leave the same state behind.
            String sql = "UPDATE conversation_memories SET AGENT_ID = ?, AGENT_VERSION = ?, conversation_state = ?, data = "
                    + fencedData(fenceToken) + """

                            WHERE id = ?::uuid AND conversation_state = ? AND COALESCE((data->>'_rev')::bigint, 0) = ?
                            """;
            if (fenceToken != null) {
                sql = sql.stripTrailing() + FENCE_CLAUSE;
            }
            OrgSql.Predicate org = OrgSql.predicate();
            sql = sql.stripTrailing() + org.sql();
            try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                int i = 1;
                ps.setString(i++, snapshot.getAgentId());
                ps.setInt(i++, snapshot.getAgentVersion());
                ps.setString(i++, snapshot.getConversationState() != null ? snapshot.getConversationState().name() : "IN_PROGRESS");
                ps.setString(i++, json);
                if (fenceToken != null) {
                    ps.setLong(i++, fenceToken);
                }
                i = bindPendingContinuation(ps, i, snapshot);
                ps.setString(i++, conversationId);
                ps.setString(i++, expectedState.name());
                ps.setLong(i++, expectedRevision);
                if (fenceToken != null) {
                    ps.setLong(i++, fenceToken);
                }
                org.bind(ps, i);
                if (ps.executeUpdate() > 0) {
                    snapshot.setPersistedStepCount(snapshot.getConversationSteps().size());
                    return true;
                }
                snapshot.setRevision(expectedRevision);
                snapshot.setHistoryRevision(loadedHistoryRevision);
                snapshot.setFence(loadedFence);
                // A6: a miss caused by the fence is a fenced write, not a state handover —
                // reported so the turn is dead-lettered instead of silently discarded.
                if (fenceToken != null && conversationNotWritten(conn, conversationId, expectedRevision,
                        fenceToken, org) instanceof ConversationFencedException fenced) {
                    throw fenced;
                }
                return false;
            }
        } catch (IOException | SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to conditionally store conversation memory", e);
        }
    }

    /**
     * Whether this write only <em>adds</em> steps to the row it was derived from,
     * which is what every ordinary turn does. Same three conditions as the MongoDB
     * store — see {@code ConversationMemoryStore.isPureAppend} for why each one
     * matters and what makes leaving the prefix untouched safe.
     */
    private static boolean isPureAppend(ConversationMemorySnapshot snapshot) {
        int baseline = snapshot.getPersistedStepCount();
        int steps = snapshot.getConversationSteps().size();
        int outputs = snapshot.getConversationOutputs().size();
        return baseline >= 0 && steps == outputs && steps > baseline;
    }

    /**
     * Persists a pure-append turn by concatenating only the new steps and outputs
     * onto the stored arrays, server-side.
     * <p>
     * PostgreSQL rewrites the row either way (MVCC), so unlike MongoDB this is not
     * about write amplification — it is about the merge. Re-applying a
     * concatenation on top of whatever a concurrent writer committed keeps both
     * turns; re-applying a whole-row replace would be exactly the overwrite the
     * revision guard exists to refuse.
     * <p>
     * {@code (bodyWithoutArrays) || jsonb_build_object(arrays…)} is shallow object
     * merge with the right side winning, so the result carries exactly the new
     * document's keys plus the concatenated arrays — nothing the snapshot omitted
     * survives. That is what makes this equivalent to the full replace without a
     * field list, and why Postgres needs no counterpart to the MongoDB store's
     * {@code $unset} of the unemitted keys.
     */
    private void appendConversationSteps(ConversationMemorySnapshot snapshot) throws IResourceStore.ResourceStoreException {
        String conversationId = snapshot.getConversationId();
        int baseline = snapshot.getPersistedStepCount();
        int totalSteps = snapshot.getConversationSteps().size();
        // The revision this turn was LOADED at — the retry precondition compares
        // against
        // it and a conflict report names it, so it must not move with the attempts.
        final long loadedRevision = snapshot.getRevision();
        final Long fenceToken = snapshot.getFenceToken();

        String newStepsJson;
        String newOutputsJson;
        String bodyJson;
        var steps = snapshot.getConversationSteps();
        var outputs = snapshot.getConversationOutputs();
        try {
            newStepsJson = PostgresText.json(jsonSerialization.serialize(List.copyOf(steps.subList(baseline, totalSteps))));
            newOutputsJson = PostgresText.json(jsonSerialization.serialize(List.copyOf(outputs.subList(baseline, outputs.size()))));
            // The body is serialized with EMPTY arrays, so the stored history is neither
            // re-serialized nor shipped; the SQL supplies the arrays by concatenation.
            snapshot.setConversationSteps(new LinkedList<>());
            snapshot.setConversationOutputs(new LinkedList<>());
            bodyJson = PostgresText.json(jsonSerialization.serialize(snapshot));
        } catch (IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to serialize the conversation turn", e);
        } finally {
            snapshot.setConversationSteps(steps);
            snapshot.setConversationOutputs(outputs);
        }

        // `-` drops the body's (empty) arrays before the merge so the concatenation is
        // what
        // lands. `_histRev` is carried over from the stored row: an append does not
        // rewrite
        // the history and must not reset the marker a concurrent append relies on.
        // The last two WHERE clauses are the retry preconditions — see
        // ConversationMemoryStore.appendPreconditions for why each exists.
        // `_fence` is never taken from the body (it carries the value loaded with the
        // turn): an append is re-applied on top of newer revisions, and a stale body
        // value would move the stored fence backwards. A fenced write raises it with
        // GREATEST; an unfenced one keeps whatever is stored (nothing, on a single
        // node).
        String fenceValue = fenceValue(fenceToken);
        String sql = """
                UPDATE conversation_memories
                SET AGENT_ID = ?, AGENT_VERSION = ?, conversation_state = ?,
                    data = (((?::jsonb) - 'conversationSteps' - 'conversationOutputs' - '_fence' - 'continuationWithdrawal')
                           || jsonb_build_object(
                                '_rev', COALESCE((data->>'_rev')::bigint, 0) + 1,
                                '_histRev', COALESCE((data->>'_histRev')::bigint, 0),
                                'conversationSteps',
                                    COALESCE(data->'conversationSteps', '[]'::jsonb) || ?::jsonb,
                                'conversationOutputs',
                                    COALESCE(data->'conversationOutputs', '[]'::jsonb) || ?::jsonb)
                           || """ + fenceValue + " || " + STORED_A2A_PEER_MARK + " || " + KEPT_CONTINUATION_WITHDRAWAL + ") - "
                + WITHDRAWN_CONTINUATION_KEY + """

                        WHERE id = ?::uuid AND COALESCE((data->>'_rev')::bigint, 0) = ?
                          AND COALESCE((data->>'_histRev')::bigint, 0) <= ?
                          AND conversation_state NOT IN ('ENDED', 'AWAITING_HUMAN', 'IN_PROGRESS')""";
        if (fenceToken != null) {
            sql = sql + FENCE_CLAUSE;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql = sql + org.sql();

        long attemptRevision = loadedRevision;
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            for (int attempt = 1;; attempt++) {
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, snapshot.getAgentId());
                    ps.setInt(2, snapshot.getAgentVersion());
                    ps.setString(3, snapshot.getConversationState() != null ? snapshot.getConversationState().name() : "IN_PROGRESS");
                    int i = 4;
                    ps.setString(i++, bodyJson);
                    ps.setString(i++, newStepsJson);
                    ps.setString(i++, newOutputsJson);
                    if (fenceToken != null) {
                        ps.setLong(i++, fenceToken);
                    }
                    i = bindPendingContinuation(ps, i, snapshot);
                    ps.setString(i++, conversationId);
                    ps.setLong(i++, attemptRevision);
                    ps.setLong(i++, loadedRevision);
                    if (fenceToken != null) {
                        ps.setLong(i++, fenceToken);
                    }
                    org.bind(ps, i);
                    if (ps.executeUpdate() > 0) {
                        if (attempt == 1) {
                            snapshot.setRevision(loadedRevision + 1);
                            snapshot.setPersistedStepCount(totalSteps);
                        } else {
                            // Merged on top of another turn's append: the live memory no longer
                            // mirrors the row. Leave it on the loaded revision so any further
                            // write from it is refused instead of erasing the winner's step.
                            snapshot.setRevision(loadedRevision);
                            snapshot.setPersistedStepCount(ConversationMemorySnapshot.UNKNOWN_PERSISTED_STEP_COUNT);
                        }
                        return;
                    }
                }
                Long maxDocumentBytes = snapshot.getMaxDocumentBytes();
                boolean sizeBound = maxDocumentBytes != null && maxDocumentBytes > 0;
                StoredMarkers stored = readMarkers(conn, conversationId, sizeBound, org);
                if (stored == null) {
                    throw new IResourceStore.ResourceStoreException(
                            "Conversation '" + conversationId + "' no longer exists — the turn was NOT persisted. "
                                    + "The conversation row was deleted concurrently (e.g. erasure or retention cleanup).");
                }
                if (fenceToken != null && stored.fence() > fenceToken) {
                    // A newer lease holder has written: a zombie write. Never retried.
                    throw new ConversationFencedException(conversationId, fenceToken, stored.fence());
                }
                if (stored.historyRevision() > loadedRevision || NON_APPENDABLE_STATES.contains(stored.state())) {
                    // The winner rewrote the history or moved the conversation into a state a
                    // say turn must never overwrite — see the Mongo store. Refuse and report.
                    throw new ConcurrentConversationModificationException(conversationId, loadedRevision);
                }
                if (attempt >= MAX_APPEND_ATTEMPTS) {
                    LOGGER.warnf("Gave up appending the turn of conversation %s after %d attempts (loaded revision %d, now %d)",
                            conversationId, attempt, loadedRevision, stored.revision());
                    throw new ConcurrentConversationModificationException(conversationId, loadedRevision);
                }
                if (sizeBound) {
                    // The size guard checked the history this turn loaded plus its tail; the
                    // retry lands the tail on the winner's longer row. Re-checked against the
                    // row as it stands at stored.revision(), and the retry is bound to that
                    // revision: a further write in between misses and is checked again.
                    long merged = stored.size() + newStepsJson.getBytes(StandardCharsets.UTF_8).length
                            + newOutputsJson.getBytes(StandardCharsets.UTF_8).length;
                    if (merged > maxDocumentBytes) {
                        throw new ConversationTooLargeException(conversationId, merged, maxDocumentBytes);
                    }
                }
                // Every write since the load was an append: re-apply the SAME concatenation.
                attemptRevision = stored.revision();
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to append the conversation turn", e);
        }
    }

    /**
     * The {@code _fence} a write leaves on the row, as a one-key jsonb object: a
     * fenced write raises the stored value to its token with {@code GREATEST}; an
     * unfenced one keeps whatever is stored (nothing, on a single node). Takes one
     * parameter, the token, when {@code fenceToken} is set.
     */
    private static String fenceValue(Long fenceToken) {
        return fenceToken != null
                ? "jsonb_build_object('_fence', GREATEST(COALESCE((data->>'_fence')::bigint, 0), ?))"
                : "(CASE WHEN data->'_fence' IS NOT NULL THEN jsonb_build_object('_fence', data->'_fence') ELSE '{}'::jsonb END)";
    }

    /**
     * The new {@code data} of a full-row write: the serialized snapshot without its
     * own {@code _fence}, which carries the value LOADED with the turn, plus
     * {@link #fenceValue}. Writing the body's value verbatim moved the fence
     * backwards whenever a newer lease holder had raised it since the load: a raise
     * does not touch {@code _rev}, so an unfenced writer (a degraded-mode turn, a
     * schedule carrying properties) still passed the revision guard, and the stale
     * holder the raise had shut out could write again (A4). Takes the snapshot JSON
     * parameter, then the token when {@code fenceToken} is set.
     */
    private static String fencedData(Long fenceToken) {
        return "(((?::jsonb) - '_fence' - 'continuationWithdrawal') || " + fenceValue(fenceToken) + " || " + STORED_A2A_PEER_MARK + " || "
                + KEPT_CONTINUATION_WITHDRAWAL + ") - " + WITHDRAWN_CONTINUATION_KEY;
    }

    /**
     * Sets the snapshot's org to the bound org before any write, overwriting what
     * it carried (plan §6.4, §8.1). Every write serializes the snapshot, so the org
     * lands in {@code data} with the write; an insert also binds it to
     * {@code org_id}. Updates leave the column alone: the predicate already limits
     * them to rows of the bound org.
     */
    private static void stamp(ConversationMemorySnapshot snapshot) {
        snapshot.setOrgId(OrgSql.stampValue());
    }

    /**
     * The stored A2A peer mark, carried over a write of a body that lacks it: the
     * mark is only ever set, possibly after the writer loaded the conversation.
     */
    private static final String STORED_A2A_PEER_MARK = "CASE WHEN data->'a2aPeer' = 'true'::jsonb THEN '{\"a2aPeer\":true}'::jsonb "
            + "ELSE '{}'::jsonb END";

    /**
     * The stored {@link ContinuationWithdrawal}, carried over every write: the
     * body's was loaded with the turn, and a cancel may have landed since.
     */
    private static final String KEPT_CONTINUATION_WITHDRAWAL = "(CASE WHEN data->'continuationWithdrawal' IS NOT NULL "
            + "THEN jsonb_build_object('continuationWithdrawal', data->'continuationWithdrawal') ELSE '{}'::jsonb END)";

    /**
     * The key a write removes from its own body: {@code pendingContinuation} when
     * the stored withdrawal covers it, none ({@code ''}) otherwise —
     * {@link ContinuationWithdrawal#covers}, evaluated on the row being updated.
     * Takes the three parameters of {@link #bindPendingContinuation}.
     */
    private static final String WITHDRAWN_CONTINUATION_KEY = "(CASE WHEN COALESCE(?::bigint < "
            + "(data->'continuationWithdrawal'->>'epoch')::bigint, FALSE) OR (?::text IS NOT NULL "
            + "AND COALESCE(data->'continuationWithdrawal'->'withdrawn' @> to_jsonb(?::text), FALSE)) "
            + "THEN 'pendingContinuation' ELSE '' END)";

    private static int bindPendingContinuation(PreparedStatement ps, int index, ConversationMemorySnapshot snapshot) throws SQLException {
        PendingContinuation pending = snapshot.getPendingContinuation();
        int i = index;
        ps.setObject(i++, pending != null ? pending.getEpoch() : null, Types.BIGINT);
        ps.setString(i++, pending != null ? pending.getDecisionId() : null);
        ps.setString(i++, pending != null ? pending.getDecisionId() : null);
        return i;
    }

    /** States a say turn's append must never be applied over. */
    private static final Set<String> NON_APPENDABLE_STATES = Set.of(ENDED.name(),
            ConversationState.AWAITING_HUMAN.name(), ConversationState.IN_PROGRESS.name());

    private record StoredMarkers(long revision, long historyRevision, String state, long fence, long size) {
    }

    /** The row's concurrency markers, or null when the row no longer exists. */
    /**
     * @param withSize
     *            also read the row's size as JSON text (the whole document is
     *            rendered for it, so only for a size-guarded retry); 0 otherwise
     */
    private StoredMarkers readMarkers(Connection conn, String conversationId, boolean withSize, OrgSql.Predicate org) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE((data->>'_rev')::bigint, 0) AS rev, COALESCE((data->>'_histRev')::bigint, 0) AS hist, "
                        + "COALESCE((data->>'_fence')::bigint, 0) AS fence, "
                        + (withSize ? "octet_length(data::text)" : "0") + " AS size, "
                        + "conversation_state FROM conversation_memories WHERE id = ?::uuid" + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? new StoredMarkers(rs.getLong("rev"), rs.getLong("hist"), rs.getString("conversation_state"), rs.getLong("fence"),
                                rs.getLong("size"))
                        : null;
            }
        }
    }

    /**
     * A zero-row write has exactly two causes and they need different answers from
     * the caller, so tell them apart with one extra probe on the id alone: the row
     * is gone (deleted mid-turn — nothing to retry against) or it is there at a
     * different revision (another writer committed first — a retry from a fresh
     * load can still land).
     */
    private IResourceStore.ResourceStoreException conversationNotWritten(Connection conn, String conversationId, long expectedRevision,
                                                                         Long fenceToken, OrgSql.Predicate org)
            throws SQLException {
        // An unfenced write keeps the probe it always ran; a fenced one also reads the
        // stored fence, to tell "taken over by another node" from a plain conflict.
        // The probe takes the write's own predicate: another org's row is "gone", not a
        // concurrent modification.
        String probeSql = (fenceToken == null
                ? "SELECT 1 FROM conversation_memories WHERE id = ?::uuid"
                : "SELECT COALESCE((data->>'_fence')::bigint, 0) AS fence FROM conversation_memories WHERE id = ?::uuid") + org.sql();
        try (PreparedStatement probe = conn.prepareStatement(probeSql)) {
            probe.setString(1, conversationId);
            org.bind(probe, 2);
            try (ResultSet rs = probe.executeQuery()) {
                if (rs.next()) {
                    if (fenceToken != null) {
                        long storedFence = rs.getLong("fence");
                        if (storedFence > fenceToken) {
                            return new ConversationFencedException(conversationId, fenceToken, storedFence);
                        }
                    }
                    return new ConcurrentConversationModificationException(conversationId, expectedRevision);
                }
            }
        }
        return new IResourceStore.ResourceStoreException(
                "Conversation '" + conversationId + "' no longer exists — the turn was NOT persisted. "
                        + "The conversation row was deleted concurrently (e.g. erasure or retention cleanup).");
    }

    @Override
    public ConversationMemorySnapshot loadConversationMemorySnapshot(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            // Not a UUID: not a conversation this store can hold — see PostgresIds.
            return null;
        }
        // A read can be the first statement against a fresh database (GET of an
        // unknown conversation before any was created): without the table it failed
        // with "relation does not exist" — a 500 for what is a plain 404.
        ensureSchema();
        return loadSnapshot(conversationId, "SELECT conversation_state, data FROM conversation_memories WHERE id = ?::uuid");
    }

    /**
     * JSONB expression: {@code document} minus the pending batch's resume-only
     * fields (the frozen transcript, the gating assistant message, the running
     * trace, the batch fingerprint and the plan nonce) — see
     * {@link IConversationMemoryStore#loadConversationMemorySnapshotForApprover}.
     * Each call's {@code argumentsRaw} stays: what an approver is shown is derived
     * from it, and the projections remove it before anything is served.
     */
    private static String withoutResumeOnlyFields(String document) {
        return "(" + document + " #- '{hitlPendingToolCalls,chatTranscriptJson}' #- '{hitlPendingToolCalls,gatingAssistantMessageJson}' "
                + "#- '{hitlPendingToolCalls,traceSoFar}' #- '{hitlPendingToolCalls,fingerprint}' #- '{hitlPendingToolCalls,planNonce}')";
    }

    /**
     * jsonpath selecting the {@code result} of every spend entry of the steps under
     * {@code %s}, in document order (step, workflow, entry) — the order
     * {@code ConversationMemoryUtilities#conversationCost} sums them in.
     */
    private static final String SPEND_VALUES_PATH = "'$.%s[*].workflows[*].lifecycleTasks[*] "
            + "? (@.key == \"audit:cost\" || @.key == \"audit:discarded_cost\" || @.key == \"audit:delegated_cost\").result'";

    /**
     * The tail read — see {@link ConversationMemoryTail}. Cuts the two history
     * arrays down to their last element (only when they are arrays, so any other
     * stored shape deserializes exactly as the full load would), drops the redo
     * cache and the resume-only batch fields, and computes the totals in the
     * database.
     */
    private static final String TAIL_SQL = "SELECT conversation_state, "
            + "(" + withoutResumeOnlyFields("(data - 'redoCache')") + " || " + lastElementOnly("conversationSteps")
            + " || " + lastElementOnly("conversationOutputs") + ") AS data, "
            + arrayLength("conversationSteps") + " AS step_count, "
            + arrayLength("conversationOutputs") + " AS output_count, "
            + arrayLength("redoCache") + " AS redo_count, "
            + "jsonb_path_query_array(data, " + SPEND_VALUES_PATH.formatted("conversationSteps") + ") AS live_spend, "
            + "jsonb_path_query_array(data, " + SPEND_VALUES_PATH.formatted("redoCache") + ") AS redo_spend, "
            + "(jsonb_path_exists(data, '$.conversationSteps[*].packages') OR jsonb_path_exists(data, '$.redoCache[*].packages')) AS legacy_steps "
            + "FROM conversation_memories WHERE id = ?::uuid";

    private static String arrayLength(String key) {
        return "(CASE WHEN jsonb_typeof(data->'" + key + "') = 'array' THEN jsonb_array_length(data->'" + key + "') ELSE 0 END)";
    }

    private static String lastElementOnly(String key) {
        return "(CASE WHEN jsonb_typeof(data->'" + key + "') <> 'array' THEN '{}'::jsonb "
                + "WHEN jsonb_array_length(data->'" + key + "') = 0 THEN jsonb_build_object('" + key + "', '[]'::jsonb) "
                + "ELSE jsonb_build_object('" + key + "', jsonb_build_array(data->'" + key + "'->-1)) END)";
    }

    @Override
    public ConversationMemorySnapshot loadConversationMemorySnapshotForApprover(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        return loadSnapshot(conversationId,
                "SELECT conversation_state, " + withoutResumeOnlyFields("data") + " AS data FROM conversation_memories WHERE id = ?::uuid");
    }

    /**
     * One row: the document without its history plus the totals the current-step
     * projection needs. A document that still stores a step under EDDI 5's
     * {@code packages} key (read by the load's {@code @JsonAlias}, but not by the
     * jsonpath above) is loaded in full instead, so its cost is never
     * under-counted.
     */
    @Override
    public ConversationMemoryTail loadConversationMemoryTail(String conversationId) throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(TAIL_SQL + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                if (rs.getBoolean("legacy_steps")) {
                    var full = loadConversationMemorySnapshot(conversationId);
                    return full == null ? null : ConversationMemoryTail.ofFullSnapshot(full);
                }
                ConversationMemorySnapshot snapshot = jsonSerialization.deserialize(rs.getString("data"), ConversationMemorySnapshot.class);
                fixContextTypes(snapshot);
                snapshot.setConversationId(conversationId);
                applyStateColumn(snapshot, rs.getString("conversation_state"));
                List<?> liveSpend = jsonSerialization.deserialize(rs.getString("live_spend"), List.class);
                List<?> redoSpend = jsonSerialization.deserialize(rs.getString("redo_spend"), List.class);
                return ConversationMemoryTail.ofProjection(snapshot, rs.getInt("step_count"), rs.getInt("output_count"), rs.getInt("redo_count"),
                        liveSpend, redoSpend);
            }
        } catch (IOException | SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to load conversation memory", e);
        }
    }

    /**
     * {@code sql} ends with its {@code WHERE id = ?::uuid}; the org predicate
     * follows it.
     */
    private ConversationMemorySnapshot loadSnapshot(String conversationId, String sql) {
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    ConversationMemorySnapshot snapshot = jsonSerialization.deserialize(rs.getString("data"), ConversationMemorySnapshot.class);
                    fixContextTypes(snapshot);
                    snapshot.setConversationId(conversationId);
                    applyStateColumn(snapshot, rs.getString("conversation_state"));
                    return snapshot;
                }
                return null;
            }
        } catch (IOException | SQLException e) {
            throw new RuntimeException("Failed to load conversation memory", e);
        }
    }

    @Override
    public List<ConversationMemorySnapshot> loadActiveConversationMemorySnapshot(String agentId, Integer agentVersion)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // A null agentVersion means every version. setInt would unbox it into an NPE.
        String sql = agentVersion != null
                ? "SELECT conversation_state, data FROM conversation_memories WHERE AGENT_ID = ? AND AGENT_VERSION = ? AND conversation_state != ?"
                : "SELECT conversation_state, data FROM conversation_memories WHERE AGENT_ID = ? AND conversation_state != ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            int index = 1;
            ps.setString(index++, agentId);
            if (agentVersion != null) {
                ps.setInt(index++, agentVersion);
            }
            ps.setString(index++, ENDED.toString());
            org.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                List<ConversationMemorySnapshot> results = new ArrayList<>();
                while (rs.next()) {
                    ConversationMemorySnapshot snapshot = jsonSerialization.deserialize(rs.getString("data"), ConversationMemorySnapshot.class);
                    applyStateColumn(snapshot, rs.getString("conversation_state"));
                    results.add(snapshot);
                }
                return results;
            }
        } catch (IOException | SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The newest step-data timestamp of a row, in epoch milliseconds, computed by
     * the database from
     * {@code conversationSteps[].workflows[].lifecycleTasks[].timestamp}. Stored
     * timestamps are numeric (epoch millis); an ISO-8601 string — what a mapper
     * configured otherwise would have written — is read too. {@code NULL} when no
     * step data carries a timestamp, which in a comparison is unknown and so never
     * matches: a conversation that cannot be proven idle is never selected.
     */
    private static final String LAST_INTERACTION_MS = "(SELECT max(CASE "
            + "WHEN jsonb_typeof(ts) = 'number' THEN (ts #>> '{}')::numeric "
            + "WHEN jsonb_typeof(ts) = 'string' AND (ts #>> '{}') ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T' "
            + "THEN extract(epoch FROM (ts #>> '{}')::timestamptz) * 1000 END) "
            + "FROM jsonb_path_query(data, '$.conversationSteps[*].workflows[*].lifecycleTasks[*].timestamp') AS ts)";

    private static final String ACTIVITY_SELECT = "SELECT id, conversation_state, AGENT_ID, AGENT_VERSION, " + LAST_INTERACTION_MS
            + " AS last_interaction_ms FROM conversation_memories";

    /** How many rows one statement of {@link #endIdleConversations} ends. */
    private static final int END_IDLE_BATCH_SIZE = 500;

    /**
     * The state a projection reports: {@code null} for a value this version does
     * not know (a row written by a newer one) rather than an exception that would
     * abort a whole page — the same mapping as the MongoDB store.
     */
    private static ConversationState stateOrNull(String state) {
        if (state == null) {
            return null;
        }
        try {
            return ConversationState.valueOf(state);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static ConversationActivitySummary toActivitySummary(ResultSet rs) throws SQLException {
        String state = rs.getString("conversation_state");
        BigDecimal lastInteractionMs = rs.getBigDecimal("last_interaction_ms");
        return new ConversationActivitySummary(rs.getString("id"), stateOrNull(state),
                rs.getString("AGENT_ID"), rs.getObject("AGENT_VERSION", Integer.class),
                lastInteractionMs == null ? null : Instant.ofEpochMilli(lastInteractionMs.longValue()));
    }

    @Override
    public List<ConversationActivitySummary> loadOpenConversationActivity(String agentId, Integer agentVersion, String afterConversationId,
                                                                          int limit)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        var sql = new StringBuilder(ACTIVITY_SELECT).append(" WHERE AGENT_ID = ? AND conversation_state <> ?");
        if (agentVersion != null) {
            sql.append(" AND AGENT_VERSION = ?");
        }
        if (afterConversationId != null) {
            sql.append(" AND id > ?::uuid");
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());
        sql.append(" ORDER BY id LIMIT ?");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int index = 1;
            ps.setString(index++, agentId);
            ps.setString(index++, ENDED.toString());
            if (agentVersion != null) {
                ps.setInt(index++, agentVersion);
            }
            if (afterConversationId != null) {
                ps.setString(index++, afterConversationId);
            }
            index = org.bind(ps, index);
            ps.setInt(index, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<ConversationActivitySummary> batch = new ArrayList<>();
                while (rs.next()) {
                    batch.add(toActivitySummary(rs));
                }
                return batch;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public ConversationActivitySummary loadConversationActivity(String conversationId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try {
            UUID.fromString(conversationId);
        } catch (IllegalArgumentException | NullPointerException e) {
            return null;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(ACTIVITY_SELECT + " WHERE id = ?::uuid" + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? toActivitySummary(rs) : null;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    /**
     * The generation is absent (or JSON null — {@code ->>} reads both as SQL NULL)
     * or lower than the bound parameter.
     */
    private static final String GENERATION_BELOW = "(data->>'compatibilityGeneration' IS NULL OR (data->>'compatibilityGeneration')::int < ?)";

    /**
     * The stored {@code compatibilityGeneration} JSON text as a number, or
     * {@code null} when absent or not a number. The candidate query casts the field
     * in SQL, so a malformed value fails there first; this keeps the Java side from
     * throwing on one regardless, and treats it like a conversation without a
     * generation.
     */
    static Integer parseGeneration(String conversationId, String generation) {
        if (generation == null) {
            return null;
        }
        try {
            return Integer.valueOf(generation.trim());
        } catch (NumberFormatException e) {
            LOGGER.warnf("Conversation %s has a malformed compatibilityGeneration; treating it as none", sanitize(conversationId));
            return null;
        }
    }

    @Override
    public List<ConversationGenerationCandidate> loadGenerationUpgradeCandidates(String agentId, Collection<Integer> agentVersions,
                                                                                 int belowGeneration, String afterConversationId, int limit)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        boolean versionFilter = agentVersions != null && !agentVersions.isEmpty();
        var sql = new StringBuilder(
                "SELECT id, conversation_state, AGENT_VERSION, data->>'compatibilityGeneration' AS generation FROM conversation_memories "
                        + "WHERE AGENT_ID = ? AND conversation_state <> 'ENDED' AND " + GENERATION_BELOW);
        if (versionFilter) {
            sql.append(" AND AGENT_VERSION IN (").append(String.join(",", Collections.nCopies(agentVersions.size(), "?"))).append(")");
        }
        if (afterConversationId != null) {
            sql.append(" AND id > ?::uuid");
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());
        sql.append(" ORDER BY id LIMIT ?");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int index = 1;
            ps.setString(index++, agentId);
            ps.setInt(index++, belowGeneration);
            if (versionFilter) {
                for (Integer version : agentVersions) {
                    ps.setInt(index++, version);
                }
            }
            if (afterConversationId != null) {
                ps.setString(index++, afterConversationId);
            }
            index = org.bind(ps, index);
            ps.setInt(index, limit);
            try (ResultSet rs = ps.executeQuery()) {
                List<ConversationGenerationCandidate> batch = new ArrayList<>();
                while (rs.next()) {
                    String generation = rs.getString("generation");
                    batch.add(new ConversationGenerationCandidate(rs.getString("id"), stateOrNull(rs.getString("conversation_state")),
                            rs.getObject("AGENT_VERSION", Integer.class), parseGeneration(rs.getString("id"), generation)));
                }
                return batch;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public boolean isValidConversationId(String id) {
        return PostgresIds.isStorableId(id);
    }

    @Override
    public Map<Integer, Long> countEndedGenerationUpgradeCandidates(String agentId, Collection<Integer> agentVersions, int belowGeneration)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        boolean versionFilter = agentVersions != null && !agentVersions.isEmpty();
        var sql = new StringBuilder("SELECT AGENT_VERSION, count(*) AS n FROM conversation_memories "
                + "WHERE AGENT_ID = ? AND conversation_state = 'ENDED' AND " + GENERATION_BELOW);
        if (versionFilter) {
            sql.append(" AND AGENT_VERSION IN (").append(String.join(",", Collections.nCopies(agentVersions.size(), "?"))).append(")");
        }
        OrgSql.Predicate org = OrgSql.predicate();
        sql.append(org.sql());
        sql.append(" GROUP BY AGENT_VERSION");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql.toString())) {
            int index = 1;
            ps.setString(index++, agentId);
            ps.setInt(index++, belowGeneration);
            if (versionFilter) {
                for (Integer version : agentVersions) {
                    ps.setInt(index++, version);
                }
            }
            org.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                Map<Integer, Long> counts = new HashMap<>();
                while (rs.next()) {
                    counts.put(rs.getInt("AGENT_VERSION"), rs.getLong("n"));
                }
                return counts;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public GenerationUpgradeOutcome upgradeCompatibilityGeneration(String conversationId, String agentId, int targetGeneration)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return GenerationUpgradeOutcome.NOT_FOUND;
        }
        ensureSchema();
        String states = GenerationUpgradeOutcome.UPGRADABLE_STATES.stream().map(state -> "'" + state.name() + "'")
                .collect(Collectors.joining(", "));
        // Every reference to `data` on the right-hand side is the OLD row, so the new
        // revision and history revision are both old + 1 — the history revision is what
        // makes an append that loaded the old row refuse (see the interface Javadoc).
        String sql = "UPDATE conversation_memories SET data = jsonb_set(jsonb_set(jsonb_set(data, '{compatibilityGeneration}', to_jsonb(?::int)), "
                + "'{_rev}', to_jsonb(COALESCE((data->>'_rev')::bigint, 0) + 1)), "
                + "'{_histRev}', to_jsonb(COALESCE((data->>'_rev')::bigint, 0) + 1)) "
                + "WHERE id = ?::uuid AND AGENT_ID = ? AND conversation_state IN (" + states + ") AND " + GENERATION_BELOW;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
                ps.setInt(1, targetGeneration);
                ps.setString(2, conversationId);
                ps.setString(3, agentId);
                ps.setInt(4, targetGeneration);
                org.bind(ps, 5);
                if (ps.executeUpdate() > 0) {
                    return GenerationUpgradeOutcome.UPGRADED;
                }
            }
            try (PreparedStatement probe = conn
                    .prepareStatement("SELECT AGENT_ID, conversation_state, data->>'compatibilityGeneration' AS generation "
                            + "FROM conversation_memories WHERE id = ?::uuid" + org.sql())) {
                probe.setString(1, conversationId);
                org.bind(probe, 2);
                try (ResultSet rs = probe.executeQuery()) {
                    if (!rs.next()) {
                        return GenerationUpgradeOutcome.NOT_FOUND;
                    }
                    String generation = rs.getString("generation");
                    return GenerationUpgradeOutcome.whyNotUpgraded(true,
                            agentId != null && PostgresText.text(agentId).equals(rs.getString("AGENT_ID")),
                            parseGeneration(conversationId, generation), targetGeneration,
                            stateOrNull(rs.getString("conversation_state")));
                }
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to upgrade the compatibility generation of conversation " + conversationId, e);
        }
    }

    /**
     * Counts, or ends in batches of {@link #END_IDLE_BATCH_SIZE} rows per statement
     * — each statement its own transaction, so ending tens of thousands of large
     * rows never holds one multi-gigabyte transaction (and its WAL) open. The idle
     * predicate is repeated on the outer statement so a row that turns active
     * between the batch's selection and its update is re-checked and left alone.
     */
    @Override
    public long endIdleConversations(Instant idleSince, String agentId, String endReason, boolean dryRun)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // The org fragment ends the predicate, so each use of it (the count, the inner
        // selection, the outer re-check) binds it after its cutoff.
        OrgSql.Predicate org = OrgSql.predicate();
        String predicate = "conversation_state = 'READY' AND " + (agentId != null ? "AGENT_ID = ? AND " : "") + LAST_INTERACTION_MS + " < ?"
                + org.sql();
        long cutoffMs = idleSince.toEpochMilli();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            if (dryRun) {
                try (PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM conversation_memories WHERE " + predicate)) {
                    int index = 1;
                    if (agentId != null) {
                        ps.setString(index++, agentId);
                    }
                    ps.setLong(index++, cutoffMs);
                    org.bind(ps, index);
                    try (ResultSet rs = ps.executeQuery()) {
                        rs.next();
                        return rs.getLong(1);
                    }
                }
            }
            String update = "UPDATE conversation_memories SET conversation_state = 'ENDED', "
                    + "data = jsonb_set(" + (endReason != null ? "jsonb_set(data, '{endReason}', to_jsonb(?::text))" : "data")
                    + ", '{conversationState}', to_jsonb('ENDED'::text)) "
                    + "WHERE id IN (SELECT id FROM conversation_memories WHERE " + predicate + " LIMIT " + END_IDLE_BATCH_SIZE + ") AND "
                    + predicate;
            long ended = 0;
            while (true) {
                int updated;
                try (PreparedStatement ps = conn.prepareStatement(update)) {
                    int index = 1;
                    if (endReason != null) {
                        ps.setString(index++, endReason);
                    }
                    for (int pass = 0; pass < 2; pass++) {
                        if (agentId != null) {
                            ps.setString(index++, agentId);
                        }
                        ps.setLong(index++, cutoffMs);
                        index = org.bind(ps, index);
                    }
                    updated = ps.executeUpdate();
                }
                ended += updated;
                if (updated == 0) {
                    return ended;
                }
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to end idle conversations", e);
        }
    }

    /**
     * The indexed {@code conversation_state} column is the single source of truth
     * for the state: CAS transitions ({@link #compareAndSetState}) and
     * {@link #setConversationState} update the column, while the JSONB document
     * still carries the state it had when the full snapshot was last stored.
     * Loading MUST reconcile the two, or a cancelled/timed-out pause keeps
     * reporting AWAITING_HUMAN from the stale document — wedging say() and
     * resurrecting terminated approvals (parity with MongoDB, where the state lives
     * once in the document the codec reads).
     */
    private static void applyStateColumn(ConversationMemorySnapshot snapshot, String stateColumn) {
        if (stateColumn != null) {
            snapshot.setConversationState(ConversationState.valueOf(stateColumn));
        }
    }

    @Override
    public void setConversationState(String conversationId, ConversationState conversationState) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return;
        }
        ensureSchema();
        // Patch the JSONB copy of the state along with the column so direct
        // document readers can never observe the pre-transition state.
        String sql = "UPDATE conversation_memories SET conversation_state = ?, "
                + "data = jsonb_set(data, '{conversationState}', to_jsonb(?::text)) WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationState.name());
            ps.setString(2, conversationState.name());
            ps.setString(3, conversationId);
            org.bind(ps, 4);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set conversation state", e);
        }
    }

    @Override
    public void markA2aPeer(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return;
        }
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        // Matches an unmarked conversation only: a peer's later messages write nothing.
        String sql = "UPDATE conversation_memories SET data = jsonb_set(data, '{a2aPeer}', 'true'::jsonb) "
                + "WHERE id = ?::uuid AND data->'a2aPeer' IS DISTINCT FROM 'true'::jsonb" + org.sql();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to mark a conversation as an A2A peer's", e);
        }
    }

    @Override
    public boolean isA2aPeer(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT 1 FROM conversation_memories WHERE id = ?::uuid AND data->'a2aPeer' = 'true'::jsonb" + org.sql();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read a conversation's A2A peer mark", e);
        }
    }

    /**
     * One statement: the row is locked by the sub-select, so the state it returns
     * is the one the update replaced.
     */
    @Override
    public ConversationState swapConversationState(String conversationId, ConversationState conversationState) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "WITH previous AS (SELECT id, conversation_state FROM conversation_memories WHERE id = ?::uuid" + org.sql() + " FOR UPDATE) "
                + "UPDATE conversation_memories c SET conversation_state = ?, "
                + "data = jsonb_set(c.data, '{conversationState}', to_jsonb(?::text)) "
                + "FROM previous WHERE c.id = previous.id RETURNING previous.conversation_state";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            int index = org.bind(ps, 2);
            ps.setString(index++, conversationState.name());
            ps.setString(index, conversationState.name());
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    // Already written: an unknown value must not fail the end after the fact.
                    return PreviousConversationState.parse(rs.getString(1), conversationId, conversationState);
                }
                return null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set conversation state", e);
        }
    }

    @Override
    public void setConversationEndReason(String conversationId, String endReason) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return;
        }
        ensureSchema();
        String sql = "UPDATE conversation_memories SET data = jsonb_set(data, '{endReason}', to_jsonb(?::text)) WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, endReason);
            ps.setString(2, conversationId);
            org.bind(ps, 3);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to set conversation end reason", e);
        }
    }

    @Override
    public void deleteConversationMemorySnapshot(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return;
        }
        ensureSchema();
        String sql = "DELETE FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to delete conversation memory", e);
        }
    }

    /**
     * One query for the whole batch, reading the indexed columns and three JSONB
     * fields; the steps are counted by the server and never sent.
     */
    @Override
    public Map<String, ConversationListingSummary> loadListingSummaries(Collection<String> conversationIds) {
        ensureSchema();
        Map<String, ConversationListingSummary> summaries = new HashMap<>();
        Map<UUID, String> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            try {
                if (conversationId != null) {
                    requested.put(UUID.fromString(conversationId), conversationId);
                }
            } catch (IllegalArgumentException e) {
                // not a UUID, so not a conversation this store can hold: no entry
            }
        }
        if (requested.isEmpty()) {
            return summaries;
        }

        String sql = "SELECT id, conversation_state, AGENT_ID, AGENT_VERSION, data->>'userId' AS user_id, "
                + "data->>'environment' AS environment, "
                + "COALESCE(jsonb_array_length(CASE WHEN jsonb_typeof(data->'conversationSteps') = 'array' "
                + "THEN data->'conversationSteps' END), 0) AS step_count "
                + "FROM conversation_memories WHERE id = ANY(?)";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setArray(1, conn.createArrayOf("uuid", requested.keySet().toArray()));
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String conversationId = requested.get(rs.getObject("id", UUID.class));
                    String state = rs.getString("conversation_state");
                    String environment = rs.getString("environment");
                    Integer agentVersion = rs.getObject("AGENT_VERSION", Integer.class);
                    summaries.put(conversationId, new ConversationListingSummary(conversationId, rs.getString("user_id"),
                            environment == null ? null : Deployment.Environment.fromString(environment),
                            stateOrNull(state), rs.getString("AGENT_ID"),
                            agentVersion, rs.getInt("step_count")));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to load conversation listing summaries", e);
        }
        return summaries;
    }

    /**
     * Per step, in order, the {@code result} of each of its
     * {@link StepAgentVersions#KEYS} entries.
     */
    private static final String STEP_VERSIONS_SQL = "SELECT id, (SELECT jsonb_agg(jsonb_path_query_array(s.step, "
            + "'$.workflows[*].lifecycleTasks[*] ? ("
            + StepAgentVersions.KEYS.stream().map(key -> "@.key == \"" + key + "\"").collect(Collectors.joining(" || "))
            + ").result') ORDER BY s.position) "
            + "FROM jsonb_array_elements(CASE WHEN jsonb_typeof(data->'conversationSteps') = 'array' THEN data->'conversationSteps' "
            + "ELSE '[]'::jsonb END) WITH ORDINALITY AS s(step, position)) AS step_versions "
            + "FROM conversation_memories WHERE id = ANY(?)";

    /** One query; the recorded versions are picked out by the server. */
    @Override
    public Map<String, List<Set<Integer>>> loadStepAgentVersions(Collection<String> conversationIds) {
        ensureSchema();
        Map<String, List<Set<Integer>>> versions = new HashMap<>();
        Map<UUID, String> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            try {
                if (conversationId != null) {
                    requested.put(UUID.fromString(conversationId), conversationId);
                }
            } catch (IllegalArgumentException e) {
                // not a UUID, so not a conversation this store can hold: no entry
            }
        }
        if (requested.isEmpty()) {
            return versions;
        }
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(STEP_VERSIONS_SQL + org.sql())) {
            ps.setArray(1, conn.createArrayOf("uuid", requested.keySet().toArray()));
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<Set<Integer>> steps = new ArrayList<>();
                    // No steps aggregate to SQL NULL.
                    String recorded = rs.getString("step_versions");
                    if (recorded != null) {
                        for (Object step : jsonSerialization.deserialize(recorded, List.class)) {
                            steps.add(StepAgentVersions.fromRecorded(step instanceof List<?> values ? values : null));
                        }
                    }
                    versions.put(requested.get(rs.getObject("id", UUID.class)), steps);
                }
            }
        } catch (IOException | SQLException e) {
            throw new RuntimeException("Failed to load the agent versions of conversation steps", e);
        }
        return versions;
    }

    /**
     * One query reading the ids only. One server, no replicas to lag: the ordinary
     * read is the authoritative one. Ids are resolved as
     * {@link #loadListingSummaries} resolves them — one that is not a UUID cannot
     * be stored, so it is not returned.
     */
    @Override
    public Set<String> existingConversationIds(Collection<String> conversationIds) {
        Set<String> existing = new HashSet<>();
        // Every requested spelling of an id (upper and lower case parse to one UUID):
        // each is returned when the conversation exists, so no caller mistakes one of
        // them for a missing conversation.
        Map<UUID, List<String>> requested = new HashMap<>();
        for (String conversationId : conversationIds) {
            try {
                if (conversationId != null) {
                    requested.computeIfAbsent(UUID.fromString(conversationId), k -> new ArrayList<>()).add(conversationId);
                }
            } catch (IllegalArgumentException e) {
                // not a UUID, so not a conversation this store can hold
            }
        }
        if (requested.isEmpty()) {
            return existing;
        }
        ensureSchema();
        String sql = "SELECT id FROM conversation_memories WHERE id = ANY(?)";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setArray(1, conn.createArrayOf("uuid", requested.keySet().toArray()));
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<String> spellings = requested.get(rs.getObject("id", UUID.class));
                    if (spellings != null) {
                        existing.addAll(spellings);
                    }
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read which conversations exist", e);
        }
        return existing;
    }

    @Override
    public ConversationState getConversationState(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        String sql = "SELECT conversation_state FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return ConversationState.valueOf(rs.getString("conversation_state"));
                }
                return null;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to get conversation state", e);
        }
    }

    @Override
    public Long getRevision(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        String sql = "SELECT COALESCE((data->>'_rev')::bigint, 0) AS rev FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong("rev") : null;
            }
        } catch (SQLException e) {
            // "Unknown", not "changed": the caller then keeps the memory it has, which is
            // exactly what it did before it asked.
            LOGGER.warnf("Could not read the revision of conversation %s: %s", conversationId, e.getMessage());
            return null;
        }
    }

    @Override
    public StateAndRevision getStateAndRevision(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return new StateAndRevision(null, null);
        }
        ensureSchema();
        String sql = "SELECT conversation_state, COALESCE((data->>'_rev')::bigint, 0) AS rev, (data->>'_fence')::bigint AS fence, "
                + "data->'continuationWithdrawal' AS withdrawal_json FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return new StateAndRevision(null, null);
                }
                // 0 is "never fenced" (what an unfenced row stores), as an absent _fence on
                // MongoDB.
                long fence = rs.getLong("fence");
                Long raised = rs.wasNull() || fence <= 0 ? null : fence;
                return new StateAndRevision(ConversationState.valueOf(rs.getString("conversation_state")), rs.getLong("rev"), raised,
                        readWithdrawal(rs.getString("withdrawal_json")));
            }
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to get conversation state and revision", e);
        }
    }

    @Override
    public Long getActiveConversationCount(String agentId, Integer agentVersion) {
        ensureSchema();
        // Plan §10(a): AWAITING_HUMAN does not count as active (mirrors the Mongo
        // store) — otherwise a forgotten approval blocks undeploy/GC forever.
        // A null version used to throw a NullPointerException here (setInt of a null
        // Integer). MongoDB
        // answers eq(version, null) with the documents that have no version, and so do
        // we.
        String sql = "SELECT COUNT(*) FROM conversation_memories WHERE AGENT_ID = ? AND "
                + (agentVersion == null ? "AGENT_VERSION IS NULL" : "AGENT_VERSION = ?") + " AND conversation_state NOT IN (?, ?)";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            int index = 1;
            ps.setString(index++, agentId);
            if (agentVersion != null) {
                ps.setInt(index++, agentVersion);
            }
            ps.setString(index++, ENDED.toString());
            ps.setString(index++, ConversationState.AWAITING_HUMAN.toString());
            org.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count active conversations", e);
        }
    }

    @Override
    public Map<Integer, Long> getActiveConversationCountsByGeneration(String agentId) {
        ensureSchema();
        // The generation lives in the snapshot JSON; a conversation without one has a
        // NULL there and groups under a null key.
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT (data ->> 'compatibilityGeneration')::int, COUNT(*) FROM conversation_memories "
                + "WHERE AGENT_ID = ? AND conversation_state NOT IN (?, ?)" + org.sql() + " GROUP BY 1";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, agentId);
            ps.setString(2, ENDED.toString());
            ps.setString(3, ConversationState.AWAITING_HUMAN.toString());
            org.bind(ps, 4);
            Map<Integer, Long> counts = new LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    counts.put(rs.getObject(1, Integer.class), rs.getLong(2));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count active conversations by generation", e);
        }
    }

    @Override
    public ConversationUsage getConversationUsage(String agentId) {
        ensureSchema();
        String sql = "SELECT COUNT(*), COUNT(*) FILTER (WHERE conversation_state <> ?), COUNT(DISTINCT data ->> 'userId') "
                + "FROM conversation_memories WHERE AGENT_ID = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, ENDED.toString());
            ps.setString(2, agentId);
            org.bind(ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return new ConversationUsage(rs.getLong(1), rs.getLong(2), rs.getLong(3));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count conversation usage", e);
        }
    }

    @Override
    public List<String> getEndedConversationIds() {
        ensureSchema();
        String sql = "SELECT id FROM conversation_memories WHERE conversation_state = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, ENDED.toString());
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getString("id"));
                }
                return ids;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to list ended conversations", e);
        }
    }

    @Override
    public boolean compareAndSetState(String conversationId, ConversationState expected, ConversationState target)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        // Column is the CAS arbiter; the JSONB copy is patched in the same
        // statement so document and column can never diverge on this transition.
        String sql = "UPDATE conversation_memories SET conversation_state = ?, "
                + "data = jsonb_set(data, '{conversationState}', to_jsonb(?::text)) "
                + "WHERE id = ?::uuid AND conversation_state = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, target.name());
            ps.setString(2, target.name());
            ps.setString(3, conversationId);
            ps.setString(4, expected.name());
            org.bind(ps, 5);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to compare-and-set conversation state", e);
        }
    }

    @Override
    public StateAndPause getStateAndPauseFromPrimary(String conversationId) {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        // One server, no replicas to lag: the ordinary read is the authoritative one.
        // The pause test is endIfStateAndNotPaused's, negated.
        String sql = "SELECT conversation_state, (data->'hitlPausedAt' IS NOT NULL AND jsonb_typeof(data->'hitlPausedAt') <> 'null') AS paused "
                + "FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                String state = rs.getString("conversation_state");
                return new StateAndPause(state != null ? ConversationState.valueOf(state) : null, rs.getBoolean("paused"));
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read conversation state", e);
        }
    }

    @Override
    public boolean endIfStateAndNotPaused(String conversationId, ConversationState expected) throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        // As compareAndSetState, plus: no pause bookmark (absent, or a JSON null).
        String sql = "UPDATE conversation_memories SET conversation_state = ?, "
                + "data = jsonb_set(data, '{conversationState}', to_jsonb(?::text)) "
                + "WHERE id = ?::uuid AND conversation_state = ? "
                + "AND (data->'hitlPausedAt' IS NULL OR jsonb_typeof(data->'hitlPausedAt') = 'null')";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, ConversationState.ENDED.name());
            ps.setString(2, ConversationState.ENDED.name());
            ps.setString(3, conversationId);
            ps.setString(4, expected.name());
            org.bind(ps, 5);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to end conversation", e);
        }
    }

    @Override
    public boolean compareAndSetStateFenced(String conversationId, ConversationState expected, ConversationState target, long fence)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        String sql = "UPDATE conversation_memories SET conversation_state = ?, "
                + "data = jsonb_set(data, '{conversationState}', to_jsonb(?::text)) "
                + "WHERE id = ?::uuid AND conversation_state = ?" + FENCE_CLAUSE;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, target.name());
            ps.setString(2, target.name());
            ps.setString(3, conversationId);
            ps.setString(4, expected.name());
            ps.setLong(5, fence);
            org.bind(ps, 6);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to compare-and-set conversation state", e);
        }
    }

    @Override
    public List<String> findConversationIdsByState(ConversationState state, int limit) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id FROM conversation_memories WHERE conversation_state = ?" + org.sql() + " LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, state.name());
            ps.setInt(org.bind(ps, 2), Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getString("id"));
                }
                return ids;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to find conversations by state", e);
        }
    }

    @Override
    public List<String> findConversationIdsByState(ConversationState state) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT id FROM conversation_memories WHERE conversation_state = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, state.name());
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getString("id"));
                }
                return ids;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to find conversations by state", e);
        }
    }

    @Override
    public long raiseFence(String conversationId, long fence) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // GREATEST: never lowers; `_rev` is deliberately not touched — see
        // IConversationMemoryStore#raiseFence. Written only when it moves (a lease
        // handed to its next turn raises the same fence again); otherwise the stored
        // fence is read, since the caller must know whether the raise moved it.
        String raise = "UPDATE conversation_memories SET data = jsonb_set(data, '{_fence}', to_jsonb(?::bigint)) "
                + "WHERE id = ?::uuid AND COALESCE((data->>'_fence')::bigint, 0) < ?";
        String read = "SELECT (data->>'_fence')::bigint FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(raise + org.sql())) {
                ps.setLong(1, fence);
                ps.setString(2, conversationId);
                ps.setLong(3, fence);
                org.bind(ps, 4);
                if (ps.executeUpdate() > 0) {
                    return 0; // moved it
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(read + org.sql())) {
                ps.setString(1, conversationId);
                org.bind(ps, 2);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        long stored = rs.getLong(1);
                        return rs.wasNull() ? 0 : stored;
                    }
                    return 0; // no document: nothing to fence
                }
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to raise the fence of conversation " + conversationId, e);
        }
    }

    @Override
    public boolean liftFence(String conversationId, long expected, long lifted) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "UPDATE conversation_memories SET data = jsonb_set(data, '{_fence}', to_jsonb(?::bigint)) "
                + "WHERE id = ?::uuid AND (data->>'_fence')::bigint = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setLong(1, lifted);
            ps.setString(2, conversationId);
            ps.setLong(3, expected);
            org.bind(ps, 4);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to lift the fence of conversation " + conversationId, e);
        }
    }

    @Override
    public void clearHitlBookmark(String conversationId) throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return;
        }
        ensureSchema();
        // Terminal cleanup must also drop the tool-level HITL fields so no stale
        // hitlPauseType / pending batch lingers on an ended or cancelled document.
        String sql = "UPDATE conversation_memories SET data = data "
                + "- 'hitlPausedWorkflowId' - 'hitlPausedAbsoluteTaskIndex' - 'hitlPausedAt' "
                + "- 'hitlPauseReason' - 'hitlTimeoutPolicy' - 'hitlApprovalTimeout' - 'hitlApprovalContext' - 'hitlPlanHash' "
                + "- 'hitlPauseType' - 'hitlPendingToolCalls' "
                + "WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to clear HITL bookmark", e);
        }
    }

    @Override
    public List<PendingContinuationCandidate> findPendingContinuations(long dueBefore, int limit)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT id, AGENT_ID, conversation_state, data->>'userId' AS user_id, data->'pendingContinuation' AS pending_json, "
                + PENDING_CONTINUATION_SWEEP_AT + " AS sweep_at, data->'pendingContinuation'->>'sweepAttempts' AS sweep_attempts"
                + " FROM conversation_memories WHERE " + PENDING_CONTINUATION_UNHANDLED + " AND "
                + PENDING_CONTINUATION_SWEEP_AT + " < ?" + org.sql() + " ORDER BY " + PENDING_CONTINUATION_SWEEP_AT + " ASC LIMIT ?";
        List<PendingContinuationCandidate> out = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            if (!pendingContinuationIndexReady(conn)) {
                // Never a full-table scan every minute: nothing is swept until the index
                // is built — started here, by the first sweep, so nothing that merely
                // opens the store pays for it. The records wait in the documents meanwhile.
                if (indexBuildStarted.compareAndSet(false, true)) {
                    indexBuildLauncher.accept(this::buildPendingContinuationIndexWithRetries);
                }
                return out;
            }
            return readPendingContinuations(conn, sql, org, dueBefore, limit, out);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to list pending continuations", e);
        }
    }

    private List<PendingContinuationCandidate> readPendingContinuations(Connection conn, String sql, OrgSql.Predicate org, long dueBefore, int limit,
                                                                        List<PendingContinuationCandidate> out)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, dueBefore);
            ps.setInt(org.bind(ps, 2), Math.max(1, limit));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    PendingContinuation pending = readPendingContinuation(rs.getString("id"), rs.getString("pending_json"));
                    if (pending == null || pending.getNumber() == null) {
                        // Listed without a number all the same: skipped, it would keep its place
                        // at the head of the index and take a slot of every read. The sweep moves
                        // it back.
                        pending = new PendingContinuation();
                        pending.setSweepAt(rs.getLong("sweep_at"));
                        pending.setSweepAttempts(intOrNull(rs.getString("sweep_attempts")));
                    }
                    out.add(new PendingContinuationCandidate(rs.getString("id"), rs.getString("AGENT_ID"), rs.getString("user_id"),
                            stateOrNull(rs.getString("conversation_state")), pending));
                }
            }
            return out;
        }
    }

    @Override
    public PendingContinuationCandidate readPendingContinuation(String conversationId) throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        String sql = "SELECT AGENT_ID, conversation_state, data->>'userId' AS user_id, data->'pendingContinuation' AS pending_json"
                + " FROM conversation_memories WHERE id = ?::uuid AND " + PENDING_CONTINUATION_PRESENT;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return null;
                }
                PendingContinuation pending = readPendingContinuation(conversationId, rs.getString("pending_json"));
                return pending != null && pending.getNumber() != null
                        ? new PendingContinuationCandidate(conversationId, rs.getString("AGENT_ID"), rs.getString("user_id"),
                                stateOrNull(rs.getString("conversation_state")), pending)
                        : null;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read the pending continuation", e);
        }
    }

    @Override
    public boolean markPendingContinuationHandled(String conversationId, int number, String decisionId)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        // Narrow on purpose: neither _rev nor _fence moves. The row count is the rows
        // MATCHED, so a record another sweep already marked still names the
        // continuation.
        String sql = "UPDATE conversation_memories SET data = data #- '{pendingContinuation,decidedAt}' #- '{pendingContinuation,sweepAt}' "
                + "WHERE id = ?::uuid AND " + PENDING_CONTINUATION_PRESENT + PENDING_CONTINUATION_NUMBER;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            ps.setInt(2, number);
            ps.setString(3, decisionId);
            org.bind(ps, 4);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark the pending continuation handled", e);
        }
    }

    @Override
    public boolean deferPendingContinuation(String conversationId, Integer number, String decisionId, long expectedSweepAt, long sweepAt,
                                            int attempts)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        // Narrow, like the mark: neither _rev nor _fence moves. Only while the record
        // is still where the sweep read it — a mark removes sweepAt, a newer turn
        // writes its own.
        String sql = "UPDATE conversation_memories SET data = jsonb_set(jsonb_set(data, '{pendingContinuation,sweepAt}', to_jsonb(?::bigint)), "
                + "'{pendingContinuation,sweepAttempts}', to_jsonb(?::int)) WHERE id = ?::uuid AND " + PENDING_CONTINUATION_PRESENT + " AND "
                + PENDING_CONTINUATION_SWEEP_AT + " = ?" + (number != null ? PENDING_CONTINUATION_NUMBER : "");
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setLong(1, sweepAt);
            ps.setInt(2, attempts);
            ps.setString(3, conversationId);
            ps.setLong(4, expectedSweepAt);
            int index = 5;
            if (number != null) {
                ps.setInt(index++, number);
                ps.setString(index++, decisionId);
            }
            org.bind(ps, index);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to defer the pending continuation", e);
        }
    }

    @Override
    public boolean clearPendingContinuation(String conversationId, Integer expectedNumber, String expectedDecisionId)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        // One statement: the row is locked and read as it was, then the record is
        // removed, so whether it was still unhandled comes from the same write. Neither
        // _rev nor _fence moves.
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "WITH old AS (SELECT id, " + PENDING_CONTINUATION_UNHANDLED + " AS unhandled FROM conversation_memories WHERE id = ?::uuid AND "
                + PENDING_CONTINUATION_PRESENT + (expectedNumber != null ? PENDING_CONTINUATION_NUMBER : "") + org.sql() + " FOR UPDATE)"
                + " UPDATE conversation_memories c SET data = c.data - 'pendingContinuation' FROM old WHERE c.id = old.id RETURNING old.unhandled";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            int index = 2;
            if (expectedNumber != null) {
                ps.setInt(index++, expectedNumber);
                ps.setString(index++, expectedDecisionId);
            }
            org.bind(ps, index);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to clear the pending continuation", e);
        }
    }

    @Override
    public boolean withdrawContinuations(String conversationId, long epochAtLeast, Collection<String> scheduleIds)
            throws IResourceStore.ResourceStoreException {
        return withdraw(conversationId, null, null, epochAtLeast, scheduleIds);
    }

    @Override
    public boolean withdrawContinuation(String conversationId, int number, String decisionId, String scheduleId)
            throws IResourceStore.ResourceStoreException {
        return withdraw(conversationId, number, decisionId, 0, List.of(decisionId != null ? decisionId : scheduleId));
    }

    /**
     * Records a withdrawal and removes the record it withdrew, on the locked row.
     * Neither {@code _rev} nor {@code _fence} moves, so a turn in flight still
     * stores.
     *
     * @param number
     *            the one decision withdrawn, with {@code decisionId}; {@code null}
     *            for all of them, which also raises the epoch
     */
    private boolean withdraw(String conversationId, Integer number, String decisionId, long epochAtLeast, Collection<String> ids)
            throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return false;
        }
        ensureSchema();
        String read = "SELECT data->'pendingContinuation' AS pending_json, data->'continuationWithdrawal' AS withdrawal_json, "
                + PENDING_CONTINUATION_UNHANDLED + " AS unhandled FROM conversation_memories WHERE id = ?::uuid";
        String write = "UPDATE conversation_memories SET data = (data - ?::text) || jsonb_build_object('continuationWithdrawal', ?::jsonb) "
                + "WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                PendingContinuation pending;
                ContinuationWithdrawal stored;
                boolean unhandled;
                try (PreparedStatement ps = conn.prepareStatement(read + org.sql() + " FOR UPDATE")) {
                    ps.setString(1, conversationId);
                    org.bind(ps, 2);
                    try (ResultSet rs = ps.executeQuery()) {
                        if (!rs.next()) {
                            conn.rollback();
                            return false;
                        }
                        pending = readPendingContinuation(conversationId, rs.getString("pending_json"));
                        stored = readWithdrawal(rs.getString("withdrawal_json"));
                        unhandled = rs.getBoolean("unhandled");
                    }
                }
                boolean removes = number == null
                        || pending != null && number.equals(pending.getNumber()) && Objects.equals(decisionId, pending.getDecisionId());
                List<String> withdrawn = new ArrayList<>(stored != null && stored.withdrawn() != null ? stored.withdrawn() : List.of());
                if (number == null && pending != null && pending.getEpoch() == null && pending.getDecisionId() != null) {
                    // A record without an epoch can only be recognised by its name later on.
                    withdrawn.add(pending.getDecisionId());
                }
                withdrawn.addAll(ids);
                long epoch = stored != null ? stored.epoch() : 0;
                var next = new ContinuationWithdrawal(number == null ? Math.max(epoch + 1, epochAtLeast) : epoch,
                        Math.max((stored != null ? stored.version() : 0) + 1, System.currentTimeMillis()),
                        withdrawn.subList(Math.max(0, withdrawn.size() - ContinuationWithdrawal.MAX_WITHDRAWN), withdrawn.size()));
                try (PreparedStatement ps = conn.prepareStatement(write + org.sql())) {
                    ps.setString(1, removes ? "pendingContinuation" : "");
                    ps.setString(2, PostgresText.json(jsonSerialization.serialize(next)));
                    ps.setString(3, conversationId);
                    org.bind(ps, 4);
                    ps.executeUpdate();
                }
                conn.commit();
                return removes && unhandled;
            } catch (SQLException | IOException | RuntimeException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException | IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to withdraw the continuations", e);
        }
    }

    @Override
    public ContinuationWithdrawal readContinuationWithdrawal(String conversationId) throws IResourceStore.ResourceStoreException {
        if (!PostgresIds.isStorableId(conversationId)) {
            return null;
        }
        ensureSchema();
        String sql = "SELECT data->'continuationWithdrawal' AS withdrawal_json FROM conversation_memories WHERE id = ?::uuid";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? readWithdrawal(rs.getString("withdrawal_json")) : null;
            }
        } catch (SQLException | IOException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read the withdrawn continuations", e);
        }
    }

    private ContinuationWithdrawal readWithdrawal(String json) throws IOException {
        return json != null ? jsonSerialization.deserialize(json, ContinuationWithdrawal.class) : null;
    }

    private static Integer intOrNull(String value) {
        try {
            return value != null ? Integer.valueOf(value) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private PendingContinuation readPendingContinuation(String conversationId, String json) {
        if (json == null) {
            return null;
        }
        try {
            return jsonSerialization.deserialize(json, PendingContinuation.class);
        } catch (IOException | RuntimeException e) {
            LOGGER.warnf("Unparseable pendingContinuation for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            return null;
        }
    }

    /**
     * Projected columns for pending-approval summaries — never the full document.
     * {@code hitlPendingToolCalls} is projected as JSON text and reduced to tool
     * NAMES ONLY in {@link #readPendingSummaries} — arguments never leave the
     * database for this bulk listing.
     */
    private static final String PENDING_SUMMARY_SELECT = "SELECT id, AGENT_ID, data->>'userId' AS user_id, data->'hitlPausedAt' AS paused_at_json, "
            + "data->>'hitlPauseReason' AS pause_reason, data->>'hitlTimeoutPolicy' AS timeout_policy, "
            + "data->>'hitlApprovalTimeout' AS approval_timeout, data->>'hitlPauseType' AS pause_type, "
            + "data->'hitlPendingToolCalls'->'calls' AS pending_calls_json "
            + "FROM conversation_memories WHERE conversation_state = ?";

    /**
     * Oldest pause first, undated pauses last, so the limit never drops the oldest
     * approval — which the retention sweep and
     * {@code eddi_hitl_pending_oldest_age_seconds} both depend on. The pause time
     * lives only inside {@code data}, as whatever the snapshot mapper wrote: epoch
     * seconds (a JSON number) or an ISO-8601 string. Both are normalised to a
     * timestamp; a string that does not look like a date sorts as undated instead
     * of failing the whole listing on a cast error.
     */
    private static final String PENDING_OLDEST_FIRST = " ORDER BY CASE jsonb_typeof(data->'hitlPausedAt')"
            + " WHEN 'number' THEN to_timestamp((data->>'hitlPausedAt')::double precision)"
            + " WHEN 'string' THEN CASE WHEN data->>'hitlPausedAt' ~ '^[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9:.]+(Z|[+-][0-9:]+)$'"
            + " THEN (data->>'hitlPausedAt')::timestamptz END END ASC NULLS LAST";

    @Override
    public List<PendingApprovalSummary> findPendingApprovalSummaries(int limit)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Single bounded query with JSONB field extraction — this listing is
        // polled and backs the crash-recovery sweep; deserializing full multi-MB
        // documents here violates the interface's projection contract.
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = PENDING_SUMMARY_SELECT + org.sql() + PENDING_OLDEST_FIRST + " LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ConversationState.AWAITING_HUMAN.name());
            ps.setInt(org.bind(ps, 2), limit);
            return readPendingSummaries(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to list pending approvals", e);
        }
    }

    @Override
    public List<PendingApprovalSummary> findPendingApprovalSummaries(String ownerUserId, int limit)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Owner filter INSIDE the query: the limit applies after the restriction,
        // so a user's inbox is complete even behind a large global backlog.
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = PENDING_SUMMARY_SELECT + " AND data->>'userId' = ?" + org.sql() + PENDING_OLDEST_FIRST + " LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, ConversationState.AWAITING_HUMAN.name());
            ps.setString(2, ownerUserId);
            ps.setInt(org.bind(ps, 3), limit);
            return readPendingSummaries(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to list pending approvals for owner", e);
        }
    }

    private List<PendingApprovalSummary> readPendingSummaries(PreparedStatement ps)
            throws SQLException {
        List<PendingApprovalSummary> out = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String id = rs.getString("id");
                var summary = new PendingApprovalSummary(
                        id, rs.getString("AGENT_ID"), rs.getString("user_id"),
                        parseInstantJson(id, rs.getString("paused_at_json")),
                        rs.getString("pause_reason"), rs.getString("timeout_policy"));
                summary.setApprovalTimeout(rs.getString("approval_timeout"));
                // Null for a rule pause stored before the type was kept — see
                // ConversationMemoryStore.collectPendingSummaries.
                String pauseType = rs.getString("pause_type");
                summary.setPauseType(pauseType != null ? pauseType : ConversationPauseException.PauseOrigin.RULE.name());
                summary.setToolNames(parsePendingToolNamesJson(id, rs.getString("pending_calls_json")));
                out.add(summary);
            }
        }
        return out;
    }

    /**
     * Deserializes the raw JSON value of {@code hitlPausedAt} ({@code data->},
     * keeping the JSON representation) through the SAME mapper that serialized the
     * snapshot — correct for both ISO-string and numeric-timestamp configurations.
     */
    private Instant parseInstantJson(String conversationId, String rawJson) {
        if (rawJson == null || rawJson.isBlank() || "null".equals(rawJson)) {
            return null;
        }
        try {
            return jsonSerialization.deserialize(rawJson, Instant.class);
        } catch (Exception e) {
            LOGGER.warnf("Unparseable hitlPausedAt for conversation %s: %s", conversationId, e.getMessage());
            return null;
        }
    }

    /**
     * Reduces the JSON array projected from {@code hitlPendingToolCalls.calls} to
     * tool NAMES ONLY — never deserializes {@code argumentsRaw}/
     * {@code argumentsRedacted} into memory for this bulk listing.
     */
    private List<String> parsePendingToolNamesJson(String conversationId, String rawJson) {
        if (rawJson == null || rawJson.isBlank() || "null".equals(rawJson)) {
            return null;
        }
        try {
            var calls = jsonSerialization.deserialize(rawJson,
                    PendingToolCallBatch.PendingToolCall[].class);
            if (calls == null) {
                return null;
            }
            return Arrays.stream(calls)
                    .map(PendingToolCallBatch.PendingToolCall::getToolName)
                    .toList();
        } catch (Exception e) {
            LOGGER.warnf("Unparseable hitlPendingToolCalls for conversation %s: %s", conversationId, e.getMessage());
            return null;
        }
    }

    // -- IResourceStore<ConversationMemorySnapshot> methods --

    @Override
    public ConversationMemorySnapshot readIncludingDeleted(String id, Integer version) {
        return loadConversationMemorySnapshot(id);
    }

    @Override
    public IResourceStore.IResourceId create(ConversationMemorySnapshot content) throws IResourceStore.ResourceStoreException {
        String id = storeConversationMemorySnapshot(content);
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return 0;
            }
        };
    }

    @Override
    public ConversationMemorySnapshot read(String id, Integer version) {
        return loadConversationMemorySnapshot(id);
    }

    @Override
    public Integer update(String id, Integer version, ConversationMemorySnapshot content) throws IResourceStore.ResourceStoreException {
        storeConversationMemorySnapshot(content);
        return 0;
    }

    @Override
    public void delete(String id, Integer version) {
        deleteConversationMemorySnapshot(id);
    }

    @Override
    public void deleteAllPermanently(String id) {
        deleteConversationMemorySnapshot(id);
    }

    @Override
    public IResourceStore.IResourceId getCurrentResourceId(String id) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return 0;
            }
        };
    }

    // === GDPR ===

    @Override
    public List<String> getConversationIdsByUserId(String userId) {
        return conversationIdsWhere("data->>'userId' = ?", userId);
    }

    @Override
    public List<String> getConversationIdsByUserIdPrefix(String prefix) {
        return conversationIdsWhere("starts_with(data->>'userId', ?)", prefix);
    }

    private List<String> conversationIdsWhere(String condition, String value) {
        ensureSchema();
        String sql = "SELECT id FROM conversation_memories WHERE " + condition;
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, value);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                List<String> ids = new ArrayList<>();
                while (rs.next()) {
                    ids.add(rs.getString("id"));
                }
                return ids;
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to find conversations by userId", e);
        }
    }

    @Override
    public long deleteConversationsByUserId(String userId) {
        ensureSchema();
        String sql = "DELETE FROM conversation_memories WHERE data->>'userId' = ?";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, userId);
            org.bind(ps, 2);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new RuntimeException("Failed to delete conversations by userId", e);
        }
    }

    /**
     * Fix deserialized context types — same logic as the MongoDB implementation.
     * When deserialized from JSON, Context objects may be represented as
     * LinkedHashMap.
     */
    @SuppressWarnings("unchecked")
    private void fixContextTypes(ConversationMemorySnapshot snapshot) {
        for (var conversationStep : snapshot.getConversationSteps()) {
            for (var aWorkflow : conversationStep.getWorkflows()) {
                for (var lifecycleTask : aWorkflow.getLifecycleTasks()) {
                    if (lifecycleTask.getKey().startsWith("context")) {
                        var result = lifecycleTask.getResult();
                        if (result instanceof LinkedHashMap) {
                            var map = (LinkedHashMap<String, Object>) result;
                            var context = new Context(valueOf(map.get("type").toString()), map.get("value"));
                            // Keep the secret flag, as the MongoDB store does: a HITL resume may
                            // re-supply a secret only for a key the paused turn stored as one.
                            if (map.get("secret") instanceof Boolean secret) {
                                context.setSecret(secret);
                            }
                            lifecycleTask.setResult(context);
                        }
                    }
                }
            }
        }
    }
}
