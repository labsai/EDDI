/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.audit.AuditKeyring;
import ai.labs.eddi.engine.audit.AuditStoreInitializationException;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.audit.model.AuditEntryRef;
import io.quarkus.arc.DefaultBean;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.io.IOException;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

/**
 * PostgreSQL implementation of {@link IAuditStore}.
 * <p>
 * Uses a dedicated {@code audit_ledger} table with INSERT-only semantics. No
 * DELETE at all, and UPDATE only for the two GDPR Art. 17 mutations the
 * contract permits: {@link #pseudonymizeByUserId} and {@link #redactEntry}.
 * <p>
 * Selected at runtime by {@code DataStoreProducers} when
 * {@code eddi.datastore.type=postgres}; the bean itself is
 * {@code @DefaultBean}.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresAuditStore implements IAuditStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresAuditStore.class);

    /**
     * {@code conversation_id}, {@code AGENT_ID} and {@code AGENT_VERSION} are
     * deliberately nullable.
     * <p>
     * They used to be {@code NOT NULL}, which made this backend unable to store
     * entries the rest of the system legitimately produces: GDPR compliance events
     * have no conversation and no agent, and the HITL/group oversight entries know
     * the conversation but not the agent version. {@link AuditEntry#agentVersion()}
     * is an {@code Integer} precisely because "unknown" is a value, and MongoDB
     * stores and returns it as null. On PostgreSQL those entries failed on write —
     * and because {@code AuditLedgerService.flush} re-queued the whole batch, a
     * single one of them discarded three flush windows of unrelated conversations'
     * audit data every time a pending approval was cancelled or a facilitator
     * emitted a checkpoint.
     */
    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS audit_ledger (
                id UUID PRIMARY KEY,
                conversation_id TEXT,
                AGENT_ID TEXT,
                AGENT_VERSION INTEGER,
                user_id TEXT,
                environment TEXT,
                step_index INTEGER NOT NULL,
                task_id TEXT NOT NULL,
                task_type TEXT,
                task_index INTEGER NOT NULL,
                duration_ms BIGINT NOT NULL,
                cost DOUBLE PRECISION NOT NULL DEFAULT 0,
                hmac TEXT,
                agent_signature TEXT,
                created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                sequence BIGINT NOT NULL DEFAULT -1,
                data JSONB NOT NULL
            )
            """;

    /**
     * Adds {@code sequence} to ledgers created before it existed. Without it this
     * backend cannot persist the per-conversation sequence, so
     * {@link #supportsSequence()} would have to stay false and deletion/reordering
     * of audit rows would be undetectable on PostgreSQL while MongoDB deployments
     * were protected. Defaults to the UNSEQUENCED sentinel so pre-existing rows
     * keep reporting the chain as UNAVAILABLE rather than BROKEN.
     */
    private static final String ADD_SEQUENCE_COLUMN = "ALTER TABLE audit_ledger ADD COLUMN IF NOT EXISTS sequence BIGINT NOT NULL DEFAULT -1";

    /**
     * Adds {@code agent_signature} to ledgers created before it existed.
     * <p>
     * {@code eddi.audit.agent-signing-enabled} defaults to true and the Ed25519
     * signature was duly computed for every entry — but this backend had no column
     * to put it in and its row-mapper hard-coded {@code null}, so the signature was
     * discarded on write and read back absent. The second, non-repudiation half of
     * the ledger's integrity story was silently inert on PostgreSQL while MongoDB
     * deployments had it. Nullable, because rows written before this column existed
     * genuinely have no signature to record.
     */
    private static final String ADD_AGENT_SIGNATURE_COLUMN = "ALTER TABLE audit_ledger ADD COLUMN IF NOT EXISTS agent_signature TEXT";

    /**
     * Relaxes the three {@code NOT NULL} constraints on ledgers created before this
     * fix. Dropping a constraint a column does not have is a no-op in PostgreSQL,
     * so these are idempotent and safe to run on every start.
     */
    private static final String[] DROP_NOT_NULL_COLUMNS = {"conversation_id", "agent_id", "agent_version"};

    private static final String[] DROP_NOT_NULL_CONSTRAINTS = {
            "ALTER TABLE audit_ledger ALTER COLUMN conversation_id DROP NOT NULL",
            "ALTER TABLE audit_ledger ALTER COLUMN AGENT_ID DROP NOT NULL",
            "ALTER TABLE audit_ledger ALTER COLUMN AGENT_VERSION DROP NOT NULL"};

    private static final String CREATE_INDEX_CONV = "CREATE INDEX IF NOT EXISTS idx_audit_conv ON audit_ledger (conversation_id)";
    /** Chain verification reads a conversation's entries in sequence order. */
    private static final String CREATE_INDEX_CONV_SEQ = "CREATE INDEX IF NOT EXISTS idx_audit_conv_seq ON audit_ledger (conversation_id, sequence)";

    private static final String CREATE_INDEX_AGENT = "CREATE INDEX IF NOT EXISTS idx_audit_agent ON audit_ledger (AGENT_ID, AGENT_VERSION)";
    private static final String CREATE_INDEX_TS = "CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit_ledger (created_at DESC)";

    /**
     * The two indexes over the whole ledger that arrived after it already had
     * production data: {@code idx_audit_user} (GDPR export and erasure scan by
     * {@code user_id}) and {@code idx_audit_task} (the administrative-action
     * listing). They are built {@code CONCURRENTLY}, in the background — see
     * {@link #buildLateIndexes()}.
     * <p>
     * They used to be plain {@code CREATE INDEX} statements in
     * {@link #ensureSchema()}, which runs lazily on the first audit write, on the
     * audit-ledger-writer thread, holding this class's monitor. A plain build takes
     * a {@code SHARE} lock, so on a multi-million-row ledger audit inserts blocked
     * for minutes, the ledger's queue filled toward its bound and REST audit reads
     * waited on the monitor. Operators had to build them out of band before
     * deploying.
     */
    static final List<String[]> LATE_INDEXES = List.of(
            new String[]{"idx_audit_user", "audit_ledger (user_id)"},
            new String[]{"idx_audit_task", "audit_ledger (task_id, created_at DESC)"});

    /**
     * First half of the advisory-lock key of a late index build (ASCII "eaud"). The
     * second half is the index name's hash, so two replicas never build the same
     * index at once while different indexes do not wait for each other.
     */
    private static final int INDEX_LOCK_CLASS = 0x65617564;

    /** Delays before the retries of a late-index build that failed transiently. */
    private static final long[] INDEX_RETRY_DELAYS_MILLIS = {30_000L, 120_000L, 600_000L};

    /**
     * Where {@link #buildLateIndexes()} runs. A virtual thread in production; a
     * unit test that drives this store with mocked JDBC swaps it for a no-op or a
     * synchronous call, so the build's statements do not interleave with the ones
     * it verifies.
     */
    Consumer<Runnable> indexBuildLauncher = task -> Thread.ofVirtual().name("pg-audit-index-build").start(task);

    private final AtomicBoolean lateIndexBuildStarted = new AtomicBoolean();

    /**
     * {@code ON CONFLICT (id) DO NOTHING} makes the insert idempotent, which is
     * what lets {@code AuditLedgerService} retry a failed batch entry by entry: a
     * JDBC batch in autocommit stops at the first failing statement and commits the
     * ones before it, so a plain retry of the whole batch would collide with rows
     * that already landed. Re-inserting an entry with a different body under the
     * same id is not a scenario the ledger has — entry ids are per-submission
     * UUIDs.
     * <p>
     * The idempotency holds only for an entry that <em>has</em> an id, which is why
     * {@code AuditLedgerService.scrubSecrets} stamps one before signing rather than
     * leaving it to {@link #setEntryParams}: a fresh UUID minted per attempt here
     * would give the batch write and the per-entry retry different primary keys and
     * store the same entry twice, which the chain verifier grades as a DUPLICATE
     * ({@code BROKEN}). The fallback below remains for direct callers that bypass
     * the ledger.
     */
    private static final String INSERT_SQL = """
            INSERT INTO audit_ledger
                (id, conversation_id, AGENT_ID, AGENT_VERSION, user_id, environment,
                 step_index, task_id, task_type, task_index, duration_ms, cost, hmac, created_at, data, sequence,
                 agent_signature)
            VALUES (?::uuid, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?)
            ON CONFLICT (id) DO NOTHING
            """;

    private static final String SELECT_ALL = """
            id, conversation_id, AGENT_ID, AGENT_VERSION, user_id, environment,
            step_index, task_id, task_type, task_index, duration_ms, cost, hmac, created_at, data,
            sequence, agent_signature
            """;

    private final Instance<DataSource> dataSourceInstance;
    private final IJsonSerialization jsonSerialization;
    private volatile boolean schemaInitialized = false;

    /**
     * Supplies the keyed pseudonyms v5 rows need; absent for a store built outside
     * CDI, which then pseudonymises every row with the caller's pseudonym as it
     * always did.
     */
    private final Instance<AuditKeyring> keyring;

    public PostgresAuditStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization) {
        this(dataSourceInstance, jsonSerialization, null);
    }

    @Inject
    public PostgresAuditStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization, Instance<AuditKeyring> keyring) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.jsonSerialization = jsonSerialization;
        this.keyring = keyring;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresAuditStore", stmt -> {
                stmt.execute(CREATE_TABLE);
                // Upgrades of a ledger an earlier release created. An ALTER TABLE takes an
                // ACCESS
                // EXCLUSIVE lock even when it changes nothing, which on a busy ledger queues
                // behind
                // every running query and blocks every query behind it - so it runs only when
                // the
                // column or constraint is actually missing.
                if (PostgresSchema.columnMissing(stmt, "audit_ledger", "sequence")) {
                    stmt.execute(ADD_SEQUENCE_COLUMN);
                }
                if (PostgresSchema.columnMissing(stmt, "audit_ledger", "agent_signature")) {
                    stmt.execute(ADD_AGENT_SIGNATURE_COLUMN);
                }
                for (int i = 0; i < DROP_NOT_NULL_COLUMNS.length; i++) {
                    if (PostgresSchema.columnHasNotNull(stmt, "audit_ledger", DROP_NOT_NULL_COLUMNS[i])) {
                        stmt.execute(DROP_NOT_NULL_CONSTRAINTS[i]);
                    }
                }
                stmt.execute(CREATE_INDEX_CONV);
                stmt.execute(CREATE_INDEX_CONV_SEQ);
                stmt.execute(CREATE_INDEX_AGENT);
                stmt.execute(CREATE_INDEX_TS);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new AuditStoreInitializationException("Failed to initialize audit_ledger table", e);
        }
        if (lateIndexBuildStarted.compareAndSet(false, true)) {
            indexBuildLauncher.accept(this::buildLateIndexesWithRetries);
        }
    }

    private void buildLateIndexesWithRetries() {
        for (int attempt = 0;; attempt++) {
            try {
                buildLateIndexes();
                return;
            } catch (SQLException e) {
                if (attempt >= INDEX_RETRY_DELAYS_MILLIS.length) {
                    LOGGER.warnf("Could not build the audit ledger indexes %s (%s). GDPR export/erasure and the admin-action listing "
                            + "fall back to scans until the next restart retries; or build them by hand (docs/audit-ledger.md).",
                            lateIndexNames(), e.getMessage());
                    return;
                }
                LOGGER.infof("Audit index build failed (%s, SQLState %s); retrying in %d s", e.getMessage(), e.getSQLState(),
                        INDEX_RETRY_DELAYS_MILLIS[attempt] / 1000);
                try {
                    Thread.sleep(INDEX_RETRY_DELAYS_MILLIS[attempt]);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    /**
     * Builds every {@link #LATE_INDEXES} entry with {@code CREATE INDEX
     * CONCURRENTLY}, which does not block writes. Each build holds a session
     * advisory lock, so replicas starting together do not build the same index
     * twice (the loser gets an exception and retries later, by which time the index
     * exists and the statement is a no-op). An index an interrupted build left
     * INVALID is dropped and rebuilt — the one failure mode {@code CONCURRENTLY}
     * has that a plain build does not, and the reason it used to be avoided here. A
     * build that ends INVALID throws, so it is retried rather than trusted.
     */
    void buildLateIndexes() throws SQLException {
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            conn.setAutoCommit(true); // CREATE INDEX CONCURRENTLY refuses to run inside a transaction
            for (String[] index : LATE_INDEXES) {
                String name = index[0];
                int key = name.hashCode();
                if (!tryIndexLock(conn, key)) {
                    throw new SQLException("another instance is building " + name, "55P03");
                }
                try (Statement stmt = conn.createStatement()) {
                    if (Boolean.FALSE.equals(isIndexValid(conn, name))) {
                        LOGGER.infof("Rebuilding audit index %s, left invalid by an interrupted build", name);
                        stmt.execute("DROP INDEX CONCURRENTLY IF EXISTS " + name);
                    }
                    stmt.execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS " + name + " ON " + index[1]);
                    if (!Boolean.TRUE.equals(isIndexValid(conn, name))) {
                        throw new SQLException("index " + name + " is not valid after its build", "55000");
                    }
                } finally {
                    releaseIndexLock(conn, key);
                }
            }
        }
    }

    /** {@code pg_index.indisvalid} of an index, or null when it does not exist. */
    static Boolean isIndexValid(Connection conn, String indexName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT i.indisvalid FROM pg_index i WHERE i.indexrelid = to_regclass(?)")) {
            ps.setString(1, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBoolean(1) : null;
            }
        }
    }

    private static boolean tryIndexLock(Connection conn, int key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
            ps.setInt(1, INDEX_LOCK_CLASS);
            ps.setInt(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void releaseIndexLock(Connection conn, int key) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?, ?)")) {
            ps.setInt(1, INDEX_LOCK_CLASS);
            ps.setInt(2, key);
            ps.execute();
        } catch (SQLException e) {
            LOGGER.warnf("Could not release the audit index lock: %s", e.getMessage());
        }
    }

    private static List<String> lateIndexNames() {
        return LATE_INDEXES.stream().map(index -> index[0]).toList();
    }

    /**
     * {@link PostgresText#text}: the function the sanitising data source applies to
     * every text parameter of this store's statements, and whose result
     * {@link PostgresText#json} leaves unchanged in the serialised payload.
     */
    @Override
    public UnaryOperator<String> storableText() {
        return PostgresText::text;
    }

    @Override
    public void appendEntry(AuditEntry entry) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            setEntryParams(ps, entry);
            ps.executeUpdate();
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to insert audit entry", e);
        }
    }

    @Override
    public void appendBatch(List<AuditEntry> entries) {
        if (entries == null || entries.isEmpty())
            return;
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(INSERT_SQL)) {
            for (AuditEntry entry : entries) {
                setEntryParams(ps, entry);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to batch-insert audit entries", e);
        }
    }

    @Override
    public List<AuditEntry> getEntries(String conversationId, int skip, int limit) {
        ensureSchema();
        String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger" + " WHERE conversation_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
        return queryEntries(sql, conversationId, limit, skip);
    }

    @Override
    public List<AuditEntry> getEntriesInChainOrder(String conversationId, int skip, int limit) {
        ensureSchema();
        // Served by idx_audit_conv_seq; id breaks the tie between unsequenced rows.
        String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger" + " WHERE conversation_id = ? ORDER BY sequence DESC, id DESC LIMIT ? OFFSET ?";
        return queryEntries(sql, conversationId, limit, skip);
    }

    @Override
    public List<AuditEntry> getEntriesByAgent(String agentId, Integer agentVersion, int skip, int limit) {
        ensureSchema();
        if (agentVersion != null) {
            String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger"
                    + " WHERE AGENT_ID = ? AND AGENT_VERSION = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
            try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, agentId);
                ps.setInt(2, agentVersion);
                ps.setInt(3, limit);
                ps.setInt(4, skip);
                return readEntries(ps);
            } catch (SQLException | IOException e) {
                throw new RuntimeException("Failed to query audit entries by agent", e);
            }
        } else {
            String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger" + " WHERE AGENT_ID = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
            return queryEntries(sql, agentId, limit, skip);
        }
    }

    @Override
    public long countByConversation(String conversationId) {
        ensureSchema();
        String sql = "SELECT COUNT(*) FROM audit_ledger WHERE conversation_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to count audit entries", e);
        }
    }

    @Override
    public long maxSequence(String conversationId) {
        Long max = readMaxSequence(conversationId);
        return max == null ? AuditEntry.UNSEQUENCED : max;
    }

    /**
     * The same single {@code MAX(sequence)} read. {@link #NO_ENTRIES} is decided
     * only by SQL NULL — no row for the conversation, because {@code sequence} is
     * {@code NOT NULL DEFAULT -1} and a MAX over one or more rows is never NULL —
     * and never by the value read: any negative maximum (-1 for rows that predate
     * the column, or a corrupt or hand-edited row holding -2 or less) answers
     * {@link AuditEntry#UNSEQUENCED}, so the ledger counts the rows instead of
     * re-issuing positions from 0.
     */
    @Override
    public long maxSequenceOrNoEntries(String conversationId) {
        Long max = readMaxSequence(conversationId);
        if (max == null) {
            return NO_ENTRIES;
        }
        return max >= 0 ? max : AuditEntry.UNSEQUENCED;
    }

    /**
     * {@code MAX(sequence)} for one conversation: null when it is SQL NULL (no
     * row), {@link AuditEntry#UNSEQUENCED} when the driver returns no result row at
     * all (an aggregate always returns one, so that is not "no rows" either).
     */
    private Long readMaxSequence(String conversationId) {
        ensureSchema();
        String sql = "SELECT MAX(sequence) FROM audit_ledger WHERE conversation_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long max = rs.getLong(1);
                    // MAX over an empty set is SQL NULL, which getLong reports as 0 —
                    // indistinguishable from a real position 0 without wasNull().
                    return rs.wasNull() ? null : max;
                }
            }
            return AuditEntry.UNSEQUENCED;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read max audit sequence", e);
        }
    }

    @Override
    public Map<String, Long> maxSequences(Collection<String> conversationIds) {
        Map<String, Long> result = new LinkedHashMap<>();
        if (conversationIds.isEmpty()) {
            return result;
        }
        ensureSchema();
        // One correlated MAX per id: each is an index probe on idx_audit_conv_seq,
        // where MAX ... GROUP BY over the whole batch would read every entry.
        String sql = "SELECT c.id, (SELECT MAX(a.sequence) FROM audit_ledger a WHERE a.conversation_id = c.id) "
                + "FROM unnest(?::text[]) AS c(id)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("text", conversationIds.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    // getObject, not getLong + wasNull: the scalar subquery's NULL (no row
                    // for the conversation) must stay distinguishable from position 0.
                    Object max = rs.getObject(2);
                    result.put(rs.getString(1), max instanceof Number n ? n.longValue() : AuditEntry.UNSEQUENCED);
                }
            }
            return result;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read max audit sequences", e);
        }
    }

    /**
     * One subquery per conversation: each walks idx_audit_conv_seq from the start
     * of its conversation and stops at the first signed entry.
     */
    @Override
    public Map<String, Long> firstSignedSequences(Collection<String> conversationIds) {
        Map<String, Long> result = new HashMap<>();
        if (conversationIds.isEmpty()) {
            return result;
        }
        ensureSchema();
        String sql = "SELECT c.id, (SELECT a.sequence FROM audit_ledger a WHERE a.conversation_id = c.id AND a.sequence >= 0 "
                + "AND a.hmac ~ '\\S' ORDER BY a.sequence LIMIT 1) FROM unnest(?::text[]) AS c(id)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("text", conversationIds.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (rs.getObject(2) instanceof Number first) {
                        result.put(rs.getString(1), first.longValue());
                    }
                }
            }
            return result;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read the first signed audit sequences", e);
        }
    }

    @Override
    public List<AuditEntry> getEntriesByUserId(String userId, int skip, int limit) {
        ensureSchema();
        String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger"
        // id: a unique tie-breaker for the erasure sweep, which pages through this
        // read; see AuditStore.getEntriesByUserId.
                + " WHERE user_id = ? ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
        return queryEntries(sql, userId, limit, skip);
    }

    @Override
    public List<AuditEntry> getEntriesByTask(String taskId, String userId, int skip, int limit) {
        return getEntriesByTask(taskId, userId, null, skip, limit);
    }

    @Override
    public List<AuditEntry> getEntriesByTask(String taskId, String userId, String documentId, int skip, int limit) {
        ensureSchema();
        String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger WHERE task_id = ?" + (userId == null ? "" : " AND user_id = ?")
                + (documentId == null ? "" : " AND data->'output'->>'documentId' = ?") + " ORDER BY created_at DESC, id DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            ps.setString(i++, taskId);
            if (userId != null) {
                ps.setString(i++, userId);
            }
            if (documentId != null) {
                ps.setString(i++, documentId);
            }
            ps.setInt(i++, limit);
            ps.setInt(i, skip);
            return readEntries(ps);
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to query audit entries by task", e);
        }
    }

    // -- Internal helpers --

    private void setEntryParams(PreparedStatement ps, AuditEntry entry) throws SQLException, IOException {
        // Build JSONB with variable-length map fields
        var data = new LinkedHashMap<String, Object>();
        if (entry.input() != null)
            data.put("input", entry.input());
        if (entry.output() != null)
            data.put("output", entry.output());
        if (entry.llmDetail() != null)
            data.put("llmDetail", entry.llmDetail());
        if (entry.toolCalls() != null)
            data.put("toolCalls", entry.toolCalls());
        if (entry.actions() != null)
            data.put("actions", entry.actions());

        ps.setString(1, entry.id() != null ? entry.id() : UUID.randomUUID().toString());
        ps.setString(2, entry.conversationId());
        ps.setString(3, entry.agentId());
        // setObject, not setInt: agentVersion is a nullable Integer and unboxing a
        // null here threw an NPE that escaped appendBatch's SQLException|IOException
        // catch entirely, taking the whole flush batch down with it.
        ps.setObject(4, entry.agentVersion(), Types.INTEGER);
        ps.setString(5, entry.userId());
        ps.setString(6, entry.environment());
        ps.setInt(7, entry.stepIndex());
        ps.setString(8, entry.taskId());
        ps.setString(9, entry.taskType());
        ps.setInt(10, entry.taskIndex());
        ps.setLong(11, entry.durationMs());
        ps.setDouble(12, entry.cost());
        ps.setString(13, entry.hmac());
        ps.setTimestamp(14, entry.timestamp() != null ? Timestamp.from(entry.timestamp()) : Timestamp.from(Instant.now()));
        ps.setString(15, PostgresText.json(jsonSerialization.serialize(data)));
        ps.setLong(16, entry.sequence());
        ps.setString(17, entry.agentSignature());
    }

    private List<AuditEntry> queryEntries(String sql, String param, int limit, int skip) {
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            ps.setInt(2, limit);
            ps.setInt(3, skip);
            return readEntries(ps);
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to query audit entries", e);
        }
    }

    @SuppressWarnings("unchecked")
    private List<AuditEntry> readEntries(PreparedStatement ps) throws SQLException, IOException {
        List<AuditEntry> results = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> data = jsonSerialization.deserialize(rs.getString("data"), Map.class);
                results.add(fromRow(rs, data));
            }
        }
        return results;
    }

    @SuppressWarnings("unchecked")
    private AuditEntry fromRow(ResultSet rs, Map<String, Object> data) throws SQLException {
        Timestamp ts = rs.getTimestamp("created_at");
        // getObject, not getInt: getInt maps SQL NULL to 0, and the HMAC canonical
        // form renders null and 0 differently — so a null-versioned entry would read
        // back as version 0 and report as tampered forever.
        Integer agentVersion = rs.getObject("AGENT_VERSION", Integer.class);
        return new AuditEntry(rs.getString("id"), rs.getString("conversation_id"), rs.getString("AGENT_ID"), agentVersion,
                rs.getString("user_id"), rs.getString("environment"), rs.getInt("step_index"), rs.getString("task_id"), rs.getString("task_type"),
                rs.getInt("task_index"), rs.getLong("duration_ms"), (Map<String, Object>) data.get("input"), (Map<String, Object>) data.get("output"),
                (Map<String, Object>) data.get("llmDetail"), (Map<String, Object>) data.get("toolCalls"),
                data.get("actions") instanceof List<?> list ? (List<String>) list : null, rs.getDouble("cost"), ts != null ? ts.toInstant() : null,
                rs.getString("hmac"), rs.getString("agent_signature"), rs.getLong("sequence"));
    }
    /**
     * PostgreSQL persists the per-conversation sequence, so the chain continuity
     * check applies here exactly as it does on MongoDB. Without this the ledger
     * silently degraded to HMAC-only on one of the two supported backends, and a
     * deleted audit row would have gone unnoticed.
     */
    @Override
    public boolean supportsSequence() {
        return true;
    }

    // === GDPR ===

    /**
     * Rewrites {@code user_id}, the {@code data} payload (which carries input,
     * output, LLM detail, tool calls and actions), {@code hmac} and
     * {@code agent_signature} of one row — see {@link IAuditStore#redactEntry}.
     * {@code IS NOT DISTINCT FROM} makes the HMAC condition match an unsigned row
     * (SQL NULL) as well as a signed one.
     */
    @Override
    public boolean redactEntry(AuditEntry redacted, String expectedHmac) {
        ensureSchema();
        var data = new LinkedHashMap<String, Object>();
        if (redacted.input() != null)
            data.put("input", redacted.input());
        if (redacted.output() != null)
            data.put("output", redacted.output());
        if (redacted.llmDetail() != null)
            data.put("llmDetail", redacted.llmDetail());
        if (redacted.toolCalls() != null)
            data.put("toolCalls", redacted.toolCalls());
        if (redacted.actions() != null)
            data.put("actions", redacted.actions());
        String sql = "UPDATE audit_ledger SET user_id = ?, data = ?::jsonb, hmac = ?, agent_signature = ?"
                + " WHERE id = ?::uuid AND hmac IS NOT DISTINCT FROM ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, redacted.userId());
            ps.setString(2, PostgresText.json(jsonSerialization.serialize(data)));
            ps.setString(3, redacted.hmac());
            ps.setString(4, redacted.agentSignature());
            ps.setString(5, redacted.id());
            ps.setString(6, expectedHmac);
            return ps.executeUpdate() == 1;
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to redact audit entry", e);
        }
    }

    /**
     * v5 rows sign a <em>keyed</em> pseudonym, so each key's rows get the pseudonym
     * computed under that key first; every remaining row — v1 to v4, unsigned, or
     * signed with a key this deployment no longer holds — then gets the caller's
     * pseudonym, as before.
     */
    @Override
    public long pseudonymizeByUserId(String rawUserId, String pseudonym) {
        ensureSchema();
        // the keyed pseudonyms are derived from the id as the rows hold it — the form
        // the ledger signed (see storableText) — not from the caller's spelling
        String userId = PostgresText.text(rawUserId);
        Map<String, String> keyed = keyring != null && keyring.isResolvable() ? keyring.get().keyedPseudonymsFor(userId) : Map.of();
        String keyedSql = "UPDATE audit_ledger SET user_id = ? WHERE user_id = ? AND hmac LIKE ?";
        String sql = "UPDATE audit_ledger SET user_id = ? WHERE user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            long modified = 0;
            if (!keyed.isEmpty()) {
                try (PreparedStatement ps = conn.prepareStatement(keyedSql)) {
                    for (var entry : keyed.entrySet()) {
                        // Key ids are hex, so the LIKE pattern has no wildcard to escape.
                        ps.setString(1, entry.getValue());
                        ps.setString(2, userId);
                        ps.setString(3, "v5:" + entry.getKey() + ":%");
                        modified += ps.executeUpdate();
                    }
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, pseudonym);
                ps.setString(2, userId);
                return modified + ps.executeUpdate();
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to pseudonymize audit entries for userId", e);
        }
    }

    // === Checkpoints ===

    /** A range on {@code idx_audit_ts}, read in index order. */
    @Override
    public List<AuditEntryRef> getEntryRefsByTimeRange(Instant fromInclusive, Instant toExclusive, int limit) {
        ensureSchema();
        String sql = "SELECT id, conversation_id, sequence, created_at, hmac, agent_signature FROM audit_ledger"
                + " WHERE created_at >= ? AND created_at < ? ORDER BY created_at ASC LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, Timestamp.from(fromInclusive));
            ps.setTimestamp(2, Timestamp.from(toExclusive));
            ps.setInt(3, Math.max(1, limit));
            List<AuditEntryRef> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new AuditEntryRef(rs.getString("id"), rs.getString("conversation_id"), rs.getLong("sequence"),
                            rs.getTimestamp("created_at").toInstant(), rs.getString("hmac"), rs.getString("agent_signature")));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new RuntimeException("Failed to read audit entries by time", e);
        }
    }

    /**
     * By primary key. An id that is not a UUID cannot be stored here, so it is left
     * out of the query instead of failing the cast for the whole batch.
     */
    @Override
    public List<AuditEntry> getEntriesByIds(Collection<String> ids) {
        List<UUID> uuids = new ArrayList<>();
        if (ids != null) {
            for (String id : ids) {
                try {
                    uuids.add(UUID.fromString(id));
                } catch (RuntimeException notAUuid) {
                    // cannot be a row of this table
                }
            }
        }
        if (uuids.isEmpty()) {
            return new ArrayList<>();
        }
        ensureSchema();
        String sql = "SELECT " + SELECT_ALL + " FROM audit_ledger WHERE id = ANY(?)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("uuid", uuids.toArray()));
            return readEntries(ps);
        } catch (SQLException | IOException e) {
            throw new RuntimeException("Failed to read audit entries by id", e);
        }
    }
}
