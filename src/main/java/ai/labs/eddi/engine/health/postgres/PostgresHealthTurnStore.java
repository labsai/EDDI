/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthTurnStore;
import ai.labs.eddi.engine.health.model.ConversationActivity;
import ai.labs.eddi.engine.health.model.HealthFailure;
import ai.labs.eddi.engine.health.model.HealthDeletedRows;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthTurn;
import ai.labs.eddi.engine.health.model.HealthUsage;
import ai.labs.eddi.engine.health.model.HealthUsagePoint;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * PostgreSQL implementation of {@link IHealthTurnStore}: table
 * {@code health_turns}, primary key {@code (conversation_id, execution_id)}.
 * <p>
 * {@link #upsert} is one {@code INSERT ... ON CONFLICT DO UPDATE SET} of every
 * column from {@code EXCLUDED} — a replace, never an increment — except:
 * {@code day} and {@code recorded_at_ms} keep the stored value
 * ({@code COALESCE}, first recorded wins); {@code discarded} only ever turns
 * true ({@code health_turns.discarded OR EXCLUDED.discarded}); and the update
 * applies only
 * {@code WHERE health_turns.updated_at_ms <= EXCLUDED.updated_at_ms} (or the
 * stored row is a discard marker), so a stale write is ignored.
 * {@link #insertIfAbsent} is {@code ON CONFLICT DO NOTHING}. A late write's
 * stamp is {@code written_at_ms}, replaced by every applied write (an on-time
 * one sets it {@code NULL}); its index is partial, over the stamped rows only.
 * <p>
 * A discard marker has {@code discarded_at_ms} and no {@code recorded_at_ms};
 * reads skip it. Actions are a {@code TEXT[]}, the failure list a small
 * {@code JSONB}. The schema is created on first use, never at construction: on
 * a MongoDB deployment the datasource bean is inactive.
 */
@ApplicationScoped
@DefaultBean
public class PostgresHealthTurnStore implements IHealthTurnStore {

    static final String TABLE = "health_turns";

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> FAILURE_LIST = new TypeReference<>() {
    };

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_turns (
                conversation_id VARCHAR(255) NOT NULL,
                execution_id VARCHAR(64) NOT NULL,
                step_index INTEGER,
                agent_id VARCHAR(255),
                agent_version INTEGER,
                previous_agent_version INTEGER,
                user_id VARCHAR(512),
                origin VARCHAR(32),
                day DATE,
                recorded_at_ms BIGINT,
                updated_at_ms BIGINT,
                cost_usd DOUBLE PRECISION,
                discarded_cost_usd DOUBLE PRECISION,
                input_tokens BIGINT,
                output_tokens BIGINT,
                total_tokens BIGINT,
                duration_ms BIGINT,
                error_kind VARCHAR(32),
                paused BOOLEAN NOT NULL DEFAULT FALSE,
                failures JSONB,
                fallback_served BOOLEAN NOT NULL DEFAULT FALSE,
                tool_calls INTEGER NOT NULL DEFAULT 0,
                tool_failures INTEGER NOT NULL DEFAULT 0,
                tool_refusals INTEGER NOT NULL DEFAULT 0,
                guardrail_trips INTEGER NOT NULL DEFAULT 0,
                user_input BOOLEAN NOT NULL DEFAULT FALSE,
                agent_output BOOLEAN NOT NULL DEFAULT FALSE,
                last_output_question BOOLEAN NOT NULL DEFAULT FALSE,
                actions TEXT[],
                discarded BOOLEAN NOT NULL DEFAULT FALSE,
                discarded_at_ms BIGINT,
                self_reported_outcome VARCHAR(32),
                refs TEXT[],
                written_at_ms BIGINT,
                PRIMARY KEY (conversation_id, execution_id)
            )
            """;

    /**
     * Rollups and drill-down read an agent's days; erasure finds rows by user;
     * retention deletes by day and markers by their time; the orphan sweep finds
     * recently written rows by {@code updated_at_ms} (and markers by their time);
     * the rollup's self-heal finds rows written or discarded since its last pass.
     * Rows by conversation use the primary key.
     */
    static final String[] CREATE_INDEXES = {"CREATE INDEX IF NOT EXISTS idx_health_turns_agent_day ON health_turns (agent_id, day)",
            "CREATE INDEX IF NOT EXISTS idx_health_turns_user ON health_turns (user_id)",
            "CREATE INDEX IF NOT EXISTS idx_health_turns_day ON health_turns (day)",
            "CREATE INDEX IF NOT EXISTS idx_health_turns_discarded_at ON health_turns (discarded_at_ms) WHERE day IS NULL",
            "CREATE INDEX IF NOT EXISTS idx_health_turns_discarded_rows ON health_turns (discarded_at_ms) WHERE day IS NOT NULL "
                    + "AND discarded_at_ms IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS idx_health_turns_updated ON health_turns (updated_at_ms)",
            // Late rows only: the self-heal finds them by when they were written.
            "CREATE INDEX IF NOT EXISTS idx_health_turns_written_late ON health_turns (written_at_ms) WHERE written_at_ms IS NOT NULL"};

    /**
     * The late-write stamp, added after the table first shipped on development
     * branches; checked in the catalog first, like
     * {@link #HAS_SELF_REPORTED_COLUMN}.
     */
    static final String HAS_WRITTEN_AT_COLUMN = "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass('health_turns') "
            + "AND attname = 'written_at_ms' AND NOT attisdropped";
    static final String ADD_WRITTEN_AT_COLUMN = "ALTER TABLE health_turns ADD COLUMN IF NOT EXISTS written_at_ms BIGINT";

    /**
     * Added in H3; a table created before lacks it. Checked in the catalog first:
     * even with {@code IF NOT EXISTS} an {@code ALTER TABLE} takes an ACCESS
     * EXCLUSIVE lock, on every node start. The table checked is the one the search
     * path resolves {@code health_turns} to — the one the statements use — not a
     * namesake in another schema.
     */
    static final String HAS_SELF_REPORTED_COLUMN = "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass('health_turns') "
            + "AND attname = 'self_reported_outcome' AND NOT attisdropped";
    static final String ADD_SELF_REPORTED_COLUMN = "ALTER TABLE health_turns ADD COLUMN IF NOT EXISTS self_reported_outcome VARCHAR(32)";

    /** Added in H5 (business references), checked like the column above. */
    static final String HAS_REFS_COLUMN = "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass('health_turns') AND attname = 'refs' AND NOT attisdropped";
    static final String ADD_REFS_COLUMN = "ALTER TABLE health_turns ADD COLUMN IF NOT EXISTS refs TEXT[]";

    /** The columns a row write binds, in bind order. */
    static final List<String> WRITTEN = List.of("conversation_id", "execution_id", "step_index", "agent_id", "agent_version",
            "previous_agent_version", "user_id", "origin", "day", "recorded_at_ms", "updated_at_ms", "cost_usd", "discarded_cost_usd",
            "input_tokens", "output_tokens", "total_tokens", "duration_ms", "error_kind", "paused", "failures", "fallback_served", "tool_calls",
            "tool_failures", "tool_refusals", "guardrail_trips", "user_input", "agent_output", "last_output_question", "actions", "discarded",
            "self_reported_outcome", "refs");

    /** Columns a replace does not overwrite with the written value. */
    private static final Set<String> NOT_REPLACED = Set.of("conversation_id", "execution_id", "day", "recorded_at_ms", "discarded");

    static final String COLUMNS = String.join(", ", WRITTEN);

    private static final String VALUES = WRITTEN.stream().map(c -> "failures".equals(c) ? "CAST(? AS JSONB)" : "?")
            .collect(Collectors.joining(", "));

    /** {@link #WRITTEN}, then the late-write stamp, bound last. */
    private static final String INSERT = "INSERT INTO health_turns (" + COLUMNS + ", written_at_ms) VALUES (" + VALUES + ", ?) ";

    static final String UPSERT = INSERT + "ON CONFLICT (conversation_id, execution_id) DO UPDATE SET "
            + WRITTEN.stream().filter(c -> !NOT_REPLACED.contains(c)).map(c -> c + " = EXCLUDED." + c).collect(Collectors.joining(", "))
            + ", day = COALESCE(health_turns.day, EXCLUDED.day), recorded_at_ms = COALESCE(health_turns.recorded_at_ms, EXCLUDED.recorded_at_ms)"
            + ", discarded = health_turns.discarded OR EXCLUDED.discarded, written_at_ms = EXCLUDED.written_at_ms"
            + " WHERE health_turns.updated_at_ms IS NULL OR health_turns.updated_at_ms <= EXCLUDED.updated_at_ms";

    static final String INSERT_IF_ABSENT = INSERT + "ON CONFLICT (conversation_id, execution_id) DO NOTHING";

    static final String MARK_DISCARDED = "INSERT INTO health_turns (conversation_id, execution_id, agent_id, user_id, discarded, discarded_at_ms) "
            + "VALUES (?, ?, ?, ?, TRUE, ?) ON CONFLICT (conversation_id, execution_id) DO UPDATE SET discarded = TRUE, "
            // When the discard happened, set once — the self-heal finds an existing row's
            // day by it; updated_at_ms stays the write-ordering guard.
            + "discarded_at_ms = CASE WHEN health_turns.discarded THEN COALESCE(health_turns.discarded_at_ms, EXCLUDED.discarded_at_ms) "
            + "ELSE EXCLUDED.discarded_at_ms END";

    private static final String SELECT = "SELECT " + WRITTEN.stream().map(c -> "failures".equals(c) ? "failures::text AS failures" : c)
            .collect(Collectors.joining(", ")) + " FROM health_turns ";

    static final String BY_CONVERSATION = SELECT
            + "WHERE conversation_id = ? AND recorded_at_ms IS NOT NULL ORDER BY step_index, recorded_at_ms LIMIT ?";
    static final String BY_CONVERSATION_STEPS = SELECT
            + "WHERE conversation_id = ? AND step_index >= ? AND step_index < ? AND recorded_at_ms IS NOT NULL ORDER BY step_index, recorded_at_ms "
            + "LIMIT ?";
    /**
     * A row's activity for the outcome feed: the later of its capture
     * ({@code updated_at_ms}) and its late-write stamp ({@code written_at_ms},
     * {@code NULL} on an on-time row, which {@code GREATEST} ignores). A row
     * written long after its capture is found by when it was written, which the
     * feed's cursor has not passed yet, not by a capture time already behind it.
     */
    private static final String ACTIVITY = "GREATEST(updated_at_ms, written_at_ms)";
    /**
     * The range of {@link #ACTIVITY} as two bounded index ranges, one per column —
     * a row whose capture or stamp lies in the window — and the exact upper bound
     * on the later of the two (a row captured in the window but written after it is
     * the next window's).
     */
    private static final String ACTIVE_FROM = "((updated_at_ms >= ? AND updated_at_ms < ?) OR (written_at_ms >= ? AND written_at_ms < ?)) AND "
            + ACTIVITY + " < ? ";
    static final String CONVERSATIONS_UPDATED_BETWEEN = "SELECT conversation_id, MAX(" + ACTIVITY + ") AS last FROM health_turns WHERE "
            + ACTIVE_FROM + "AND recorded_at_ms IS NOT NULL GROUP BY conversation_id ORDER BY last, conversation_id LIMIT ?";
    /** As above, after the pair (since, conversation id) in its order. */
    static final String CONVERSATIONS_UPDATED_AFTER = "SELECT conversation_id, MAX(" + ACTIVITY + ") AS last FROM health_turns WHERE "
            + ACTIVE_FROM + "AND recorded_at_ms IS NOT NULL GROUP BY conversation_id HAVING MAX(" + ACTIVITY + ") > ? OR (MAX(" + ACTIVITY
            + ") = ? AND conversation_id > ?) ORDER BY last, conversation_id LIMIT ?";
    static final String BY_AGENT_DAYS = SELECT + "WHERE agent_id = ? AND day >= ? AND day <= ? ORDER BY day, recorded_at_ms LIMIT ?";
    static final String BY_AGENT_DAY = SELECT + "WHERE agent_id = ? AND day = ?";
    static final String BY_USER = SELECT + "WHERE user_id = ? AND recorded_at_ms IS NOT NULL ORDER BY recorded_at_ms DESC LIMIT ?";
    static final String CONVERSATIONS_UPDATED_SINCE = "SELECT DISTINCT conversation_id FROM health_turns "
            + "WHERE updated_at_ms >= ? OR (day IS NULL AND discarded_at_ms >= ?) LIMIT ?";
    /**
     * The (conversation, agent) pairs of at most {@code limit} conversations: the
     * limit counts conversations, so a conversation with two agents does not take
     * the room of another.
     */
    static final String CONVERSATION_AGENTS_UPDATED_SINCE = "SELECT DISTINCT conversation_id, agent_id FROM health_turns "
            + "WHERE (updated_at_ms >= ? OR (day IS NULL AND discarded_at_ms >= ?)) AND conversation_id IN (SELECT DISTINCT conversation_id "
            + "FROM health_turns WHERE (updated_at_ms >= ? OR (day IS NULL AND discarded_at_ms >= ?)) AND conversation_id IS NOT NULL LIMIT ?)";
    /** The delete and the days of what it deleted, in one statement. */
    static final String DELETE_CONVERSATION_RETURNING = "DELETE FROM health_turns WHERE conversation_id = ? RETURNING agent_id, day";
    static final String DELETE_USER_RETURNING = "DELETE FROM health_turns WHERE user_id = ? RETURNING agent_id, day";
    static final String DELETE_OLDER = "DELETE FROM health_turns WHERE day < ? OR (day IS NULL AND discarded_at_ms < ?)";

    /**
     * The longest a turn-row write (and a discard batch) may run, lock waits
     * included, before PostgreSQL cancels it — and with it the uncommitted row. The
     * rollup's self-heal scans for rows by their capture or write time, one minute
     * ({@code HealthRollupService.SELF_HEAL_GRACE}) behind the clock; the recorder
     * treats a row more than half that old as late and stamps it with the time its
     * write starts. A write that waited on a row lock for longer than the rest of
     * the grace would commit a row whose time the self-heal had already scanned
     * past, and if the node then stopped before its dirty mark was flushed, the
     * day's counts would stay stale. Bounded here, such a write fails instead
     * (counted in {@code eddi_health_dropped_total}). The first ingestion write
     * after a start also runs the schema DDL, which shares the one budget: it is
     * taken before the store's monitor and the cluster-wide schema lock are
     * requested, so a write that waited for either past it fails before its row is
     * written (also when another thread finished the setup meanwhile), and the row
     * statement gets what is left of it. The wait for the schema lock itself is
     * bounded by that lock's own timeout (60 s), not by this one.
     */
    static final int WRITE_TIMEOUT_SECONDS = 15;

    /** Rows fetched per round trip while a rollup streams an agent-day. */
    static final int STREAM_FETCH_SIZE = 500;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresHealthTurnStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    /**
     * Adds a column only when the catalog lacks it: even with {@code IF NOT EXISTS}
     * an {@code ALTER TABLE} waits for an ACCESS EXCLUSIVE lock, and a node
     * starting during a long streaming read would queue every later reader behind
     * it. The {@code ALTER} is bounded like the other schema statements.
     */
    private static void addColumnIfMissing(Statement statement, String hasColumn, String addColumn, boolean bounded, long deadlineNanos)
            throws SQLException {
        boolean present;
        try (ResultSet column = statement.executeQuery(hasColumn)) {
            present = column != null && column.next();
        }
        if (!present) {
            executeDdl(statement, addColumn, bounded, deadlineNanos);
        }
    }

    /**
     * Creates the schema if this node has not, without the ingestion budget: reads,
     * deletes and the erasure verification counts must reach their statement even
     * on a replica whose index build or DDL lock wait is slow, so they wait for the
     * DDL as they did before the ingestion bound existed. The schema lock's own
     * timeout (60 s, for the lock and for each statement's lock waits) still
     * applies: past it the call fails and the next one retries.
     */
    private void ensureSchema() {
        ensureSchema(false, 0L);
    }

    /**
     * The schema step of an ingestion write (a turn row or a discard batch): the
     * DDL shares a budget of {@link #WRITE_TIMEOUT_SECONDS}, so a first write stays
     * inside the self-heal grace. Only these writes carry the bound.
     */
    private void ensureSchemaBounded(long deadline) {
        ensureSchema(true, deadline);
    }

    /**
     * The instant, on the {@code nanoTime} clock, at which a write started now runs
     * out of budget.
     */
    private static long writeDeadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(WRITE_TIMEOUT_SECONDS);
    }

    /**
     * What is left of a write's budget, in whole seconds (rounded up, at least
     * one), for the row statement's own timeout. Fails the write when the budget is
     * spent: a wait for this store's monitor or for another thread's DDL is charged
     * to it, so the row never commits after the self-heal scanned past its time.
     */
    private static int remainingSeconds(long deadlineNanos) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            throw new HealthStoreException("The " + TABLE + " write exceeded " + WRITE_TIMEOUT_SECONDS + "s before its row was written",
                    null);
        }
        return (int) Math.max(1, Math.min(WRITE_TIMEOUT_SECONDS, TimeUnit.NANOSECONDS.toSeconds(remaining + TimeUnit.SECONDS.toNanos(1) - 1)));
    }

    synchronized void ensureSchema(boolean bounded, long deadline) {
        if (schemaInitialized) {
            if (bounded) {
                // A writer that queued for the monitor while another thread set the schema
                // up is charged for the wait, like one that did the DDL itself.
                remainingSeconds(deadline);
            }
            return;
        }
        // The deadline is taken by the caller before the monitor is requested, so a
        // wait
        // for it or for the schema lock counts against the budget: a write whose DDL
        // could not start in time fails before its row is written. The wait for the
        // lock
        // is bounded by PostgresSchema's lock_timeout, not by this.
        try {
            // Under the schema lock, like every other store: two nodes creating the table
            // at once otherwise lose a catalog race. PostgresSchema.run, not runOnce:
            // runOnce's back-off would refuse an unbounded read right after a bounded
            // write gave up, and schemaInitialized already remembers success.
            PostgresSchema.run(dataSourceInstance.get(), "PostgresHealthTurnStore", statement -> {
                executeDdl(statement, CREATE_TABLE, bounded, deadline);
                // Before the indexes: one of them is on written_at_ms.
                addColumnIfMissing(statement, HAS_WRITTEN_AT_COLUMN, ADD_WRITTEN_AT_COLUMN, bounded, deadline);
                addColumnIfMissing(statement, HAS_SELF_REPORTED_COLUMN, ADD_SELF_REPORTED_COLUMN, bounded, deadline);
                addColumnIfMissing(statement, HAS_REFS_COLUMN, ADD_REFS_COLUMN, bounded, deadline);
                for (String index : CREATE_INDEXES) {
                    executeDdl(statement, index, bounded, deadline);
                }
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            // Thrown: the recorder rate-limits its own report (PostgresSchema.run also
            // logs each failed attempt), and schemaInitialized stays false so the next
            // call retries the DDL.
            throw new HealthStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    /**
     * One schema statement. On an ingestion write it is bounded by what is left of
     * the schema budget, so a lock wait in the first write's DDL cannot outlast
     * {@link #WRITE_TIMEOUT_SECONDS}; on every other path it is unbounded.
     */
    private static void executeDdl(Statement statement, String sql, boolean bounded, long deadlineNanos) throws SQLException {
        if (bounded) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                throw new SQLException("The " + TABLE + " schema setup exceeded " + WRITE_TIMEOUT_SECONDS + "s");
            }
            statement.setQueryTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toSeconds(remaining)));
        }
        statement.execute(sql);
    }

    @Override
    public void upsert(HealthTurn turn, Instant lateWrittenAt) {
        write(UPSERT, turn, lateWrittenAt);
    }

    @Override
    public void insertIfAbsent(HealthTurn turn, Instant lateWrittenAt) {
        write(INSERT_IF_ABSENT, turn, lateWrittenAt);
    }

    private void write(String sql, HealthTurn turn, Instant lateWrittenAt) {
        long deadline = writeDeadline();
        ensureSchemaBounded(deadline);
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(remainingSeconds(deadline));
            bind(connection, statement, turn);
            setLong(statement, WRITTEN.size() + 1, millis(lateWrittenAt));
            statement.executeUpdate();
        } catch (SQLException | JsonProcessingException e) {
            throw new HealthStoreException("Could not store a health turn", e);
        }
    }

    static void bind(Connection connection, PreparedStatement s, HealthTurn turn) throws SQLException, JsonProcessingException {
        int i = 1;
        s.setString(i++, turn.conversationId());
        s.setString(i++, turn.executionId());
        s.setInt(i++, turn.stepIndex());
        s.setString(i++, turn.agentId());
        setInteger(s, i++, turn.agentVersion());
        setInteger(s, i++, turn.previousAgentVersion());
        s.setString(i++, turn.userId());
        s.setString(i++, turn.origin());
        s.setObject(i++, turn.day());
        setLong(s, i++, millis(turn.timestamp()));
        setLong(s, i++, millis(turn.updatedAt()));
        setDouble(s, i++, turn.costUsd());
        setDouble(s, i++, turn.discardedCostUsd());
        setLong(s, i++, turn.inputTokens());
        setLong(s, i++, turn.outputTokens());
        setLong(s, i++, turn.totalTokens());
        setLong(s, i++, turn.durationMs());
        s.setString(i++, turn.errorKind());
        s.setBoolean(i++, turn.paused());
        s.setString(i++, failuresJson(turn.failures()));
        s.setBoolean(i++, turn.fallbackServed());
        s.setInt(i++, turn.toolCalls());
        s.setInt(i++, turn.toolFailures());
        s.setInt(i++, turn.toolRefusals());
        s.setInt(i++, turn.guardrailTrips());
        s.setBoolean(i++, turn.userInput());
        s.setBoolean(i++, turn.agentOutput());
        s.setBoolean(i++, turn.lastOutputWasQuestion());
        s.setArray(i++, connection.createArrayOf("text", turn.actions().toArray(new String[0])));
        s.setBoolean(i++, turn.discarded());
        s.setString(i++, turn.selfReportedOutcome());
        s.setArray(i, connection.createArrayOf("text", turn.refs().toArray(new String[0])));
    }

    private static Long millis(Instant instant) {
        return instant == null ? null : instant.toEpochMilli();
    }

    static String failuresJson(List<HealthFailure> failures) throws JsonProcessingException {
        List<Map<String, Object>> entries = new ArrayList<>(failures.size());
        for (HealthFailure failure : failures) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put(HealthFailure.KEY_CLASS, failure.failureClass());
            entry.put(HealthFailure.KEY_MODEL, failure.model());
            entry.put(HealthFailure.KEY_RECOVERY, failure.recovery());
            entries.add(entry);
        }
        return JSON.writeValueAsString(entries);
    }

    static List<HealthFailure> failuresOf(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<HealthFailure> failures = new ArrayList<>();
            for (Map<String, Object> entry : JSON.readValue(json, FAILURE_LIST)) {
                HealthFailure failure = HealthFailure.fromRecord(entry);
                if (failure != null) {
                    failures.add(failure);
                }
            }
            return failures;
        } catch (JsonProcessingException e) {
            return List.of();
        }
    }

    @Override
    public long markDiscarded(HealthTurn replacing, Collection<String> executionIds, Instant lateWrittenAt) {
        if (replacing == null || replacing.conversationId() == null || executionIds == null || executionIds.isEmpty()) {
            return 0L;
        }
        long deadline = writeDeadline();
        ensureSchemaBounded(deadline);
        long at = (lateWrittenAt != null ? lateWrittenAt : replacing.updatedAt() != null ? replacing.updatedAt() : Instant.now()).toEpochMilli();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(MARK_DISCARDED)) {
            statement.setQueryTimeout(remainingSeconds(deadline));
            Set<String> ids = new LinkedHashSet<>(executionIds);
            for (String executionId : ids) {
                statement.setString(1, replacing.conversationId());
                statement.setString(2, executionId);
                statement.setString(3, replacing.agentId());
                statement.setString(4, replacing.userId());
                statement.setLong(5, at);
                statement.addBatch();
            }
            statement.executeBatch();
            return ids.size();
        } catch (SQLException e) {
            throw new HealthStoreException("Could not mark health turns discarded", e);
        }
    }

    @Override
    public List<HealthTurn> findByConversation(String conversationId, int limit) {
        return query(BY_CONVERSATION, "Could not read the health turns of a conversation", s -> {
            s.setString(1, conversationId);
            s.setInt(2, Math.max(1, limit));
        });
    }

    @Override
    public List<HealthTurn> findByConversationSteps(String conversationId, int fromStep, Integer toStep, int limit) {
        return query(BY_CONVERSATION_STEPS, "Could not read the health turns of a conversation", s -> {
            s.setString(1, conversationId);
            s.setInt(2, fromStep);
            s.setInt(3, toStep == null ? Integer.MAX_VALUE : toStep);
            s.setInt(4, Math.max(1, limit));
        });
    }

    @Override
    public List<ConversationActivity> conversationsUpdatedBetween(Instant since, String afterConversationId, Instant until, int limit) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection
                        .prepareStatement(afterConversationId == null ? CONVERSATIONS_UPDATED_BETWEEN : CONVERSATIONS_UPDATED_AFTER)) {
            int i = 1;
            // The capture range, the stamp range, then the bound on the later of the two.
            statement.setLong(i++, since.toEpochMilli());
            statement.setLong(i++, until.toEpochMilli());
            statement.setLong(i++, since.toEpochMilli());
            statement.setLong(i++, until.toEpochMilli());
            statement.setLong(i++, until.toEpochMilli());
            if (afterConversationId != null) {
                statement.setLong(i++, since.toEpochMilli());
                statement.setLong(i++, since.toEpochMilli());
                statement.setString(i++, afterConversationId);
            }
            statement.setInt(i, Math.max(1, limit));
            List<ConversationActivity> found = new ArrayList<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    found.add(new ConversationActivity(r.getString(1), Instant.ofEpochMilli(r.getLong(2))));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the conversations of recent health turns", e);
        }
    }

    @Override
    public List<HealthTurn> findByAgentAndDayRange(String agentId, LocalDate from, LocalDate to, int limit) {
        return query(BY_AGENT_DAYS, "Could not read the health turns of an agent", s -> {
            s.setString(1, agentId);
            s.setObject(2, from);
            s.setObject(3, to);
            s.setInt(4, Math.max(1, limit));
        });
    }

    @Override
    public void forEachByAgentAndDay(String agentId, LocalDate day, Consumer<HealthTurn> consumer) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            // A cursor-backed fetch needs a transaction on PostgreSQL; without one the
            // driver reads the whole result before returning the first row.
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(BY_AGENT_DAY)) {
                statement.setFetchSize(STREAM_FETCH_SIZE);
                statement.setString(1, agentId);
                statement.setObject(2, day);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        consumer.accept(read(rows));
                    }
                }
                connection.commit();
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the health turns of an agent's day", e);
        }
    }

    static final String DAYS_OF = "SELECT DISTINCT day FROM health_turns WHERE conversation_id = ? AND execution_id = ANY(?) AND day IS NOT NULL";

    @Override
    public Set<LocalDate> daysOf(String conversationId, Collection<String> executionIds) {
        if (conversationId == null || executionIds == null || executionIds.isEmpty()) {
            return Set.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(DAYS_OF)) {
            statement.setString(1, conversationId);
            statement.setArray(2, connection.createArrayOf("text", new LinkedHashSet<>(executionIds).toArray(new String[0])));
            Set<LocalDate> days = new TreeSet<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    days.add(rows.getObject(1, LocalDate.class));
                }
            }
            return days;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the days of health turns", e);
        }
    }

    /**
     * The rows an adoption count reads: recorded, not discarded, in range. Binds
     * agent, from, to, the origins array and — when {@code withVersion} — the
     * version, in that order.
     */
    static String usageWhere(boolean withVersion) {
        return "agent_id = ? AND day >= ? AND day <= ? AND recorded_at_ms IS NOT NULL AND NOT discarded AND origin = ANY(?)"
                + (withVersion ? " AND agent_version = ?" : "");
    }

    /**
     * Engaged: the last turn with a person's input comes after the first turn with
     * output.
     */
    private static final String CONVERSATION_SUMMARY = "MIN(step_index) FILTER (WHERE agent_output) AS min_out, "
            + "MAX(step_index) FILTER (WHERE user_input) AS max_in, COUNT(*) AS turns";

    static String usageSessionsSql(boolean withVersion) {
        return "SELECT COUNT(*), COUNT(*) FILTER (WHERE max_in > min_out), COALESCE(SUM(turns), 0) FROM (SELECT conversation_id, "
                + CONVERSATION_SUMMARY + " FROM health_turns WHERE " + usageWhere(withVersion) + " GROUP BY conversation_id) c";
    }

    static String usageUsersSql(boolean withVersion) {
        return "SELECT COUNT(*), COUNT(*) FILTER (WHERE first_day < ?) FROM (SELECT user_id, MIN(day) AS first_day, MAX(day) AS last_day "
                + "FROM health_turns WHERE " + usageWhere(withVersion) + " AND user_id IS NOT NULL GROUP BY user_id) u WHERE last_day >= ?";
    }

    /**
     * Daily usage. Distinct users are every user id of the day's rows (of the
     * group), the same rule as the period count and as the MongoDB store: a
     * conversation with turns of two users counts both.
     */
    static String dailyUsageSql(boolean withVersion, String groupBy) {
        String group = switch (groupBy == null ? "none" : groupBy) {
            case "version" -> "CAST(agent_version AS TEXT)";
            case "origin" -> "origin";
            default -> "CAST(NULL AS TEXT)";
        };
        return "WITH r AS (SELECT day, " + group + " AS grp, conversation_id, step_index, agent_output, user_input, user_id FROM health_turns "
                + "WHERE " + usageWhere(withVersion) + "), "
                + "c AS (SELECT day, grp, conversation_id, " + CONVERSATION_SUMMARY + " FROM r GROUP BY day, grp, conversation_id), "
                + "u AS (SELECT day, grp, COUNT(DISTINCT user_id) AS users FROM r GROUP BY day, grp) "
                + "SELECT c.day, c.grp, COUNT(*), COUNT(*) FILTER (WHERE c.max_in > c.min_out), COALESCE(SUM(c.turns), 0), MAX(u.users) "
                + "FROM c JOIN u ON c.day = u.day AND c.grp IS NOT DISTINCT FROM u.grp GROUP BY c.day, c.grp";
    }

    /**
     * The portfolio's traffic in one pass: one row per (agent, conversation) with
     * flags for where it had turns, summed per agent. Binds the window's first day
     * three times (in the select list), then agents, baseline start, last day, the
     * interactive origins (twice) and all origins.
     */
    static final String PORTFOLIO_SESSIONS = "SELECT agent_id, SUM(i_now), SUM(a_now), SUM(i_before), SUM(a_before) FROM (SELECT agent_id, "
            + "conversation_id, MAX(CASE WHEN day >= ? AND origin = ANY(?) THEN 1 ELSE 0 END) AS i_now, "
            + "MAX(CASE WHEN day >= ? THEN 1 ELSE 0 END) AS a_now, MAX(CASE WHEN day < ? AND origin = ANY(?) THEN 1 ELSE 0 END) AS i_before, "
            + "MAX(CASE WHEN day < ? THEN 1 ELSE 0 END) AS a_before FROM health_turns WHERE agent_id = ANY(?) AND day >= ? AND day <= ? "
            + "AND recorded_at_ms IS NOT NULL AND NOT discarded AND origin = ANY(?) GROUP BY agent_id, conversation_id) c GROUP BY agent_id";

    /**
     * Rows written, discarded, or written late in the window: a discard leaves
     * updated_at_ms as it was, and a late row's updated_at_ms is its capture time.
     */
    static final String AGENT_DAYS_UPDATED_SINCE = "SELECT DISTINCT agent_id, day FROM health_turns WHERE ((updated_at_ms >= ? AND updated_at_ms < ?) "
            + "OR (discarded_at_ms >= ? AND discarded_at_ms < ?) OR (written_at_ms >= ? AND written_at_ms < ?)) AND day IS NOT NULL "
            + "AND agent_id IS NOT NULL LIMIT ?";
    static final String AGENT_DAYS_OF_USER = "SELECT DISTINCT agent_id, day FROM health_turns WHERE user_id = ? AND day IS NOT NULL "
            + "AND agent_id IS NOT NULL LIMIT ?";
    static final String AGENT_DAYS_OF_CONVERSATION = "SELECT DISTINCT agent_id, day FROM health_turns WHERE conversation_id = ? "
            + "AND day IS NOT NULL AND agent_id IS NOT NULL";

    private static int bindUsage(Connection connection, PreparedStatement s, HealthUsageQuery query, LocalDate from, int start)
            throws SQLException {
        int i = start;
        s.setString(i++, query.agentId());
        s.setObject(i++, from);
        s.setObject(i++, query.to());
        s.setArray(i++, connection.createArrayOf("text", query.origins().toArray(new String[0])));
        if (query.version() != null) {
            s.setInt(i++, query.version());
        }
        return i;
    }

    @Override
    public HealthUsage usage(HealthUsageQuery query, LocalDate lookbackFrom) {
        if (query.origins().isEmpty()) {
            return HealthUsage.EMPTY;
        }
        ensureSchema();
        boolean withVersion = query.version() != null;
        LocalDate lookback = lookbackFrom == null || lookbackFrom.isAfter(query.from()) ? query.from() : lookbackFrom;
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement sessions = connection.prepareStatement(usageSessionsSql(withVersion));
                PreparedStatement users = connection.prepareStatement(usageUsersSql(withVersion))) {
            bindUsage(connection, sessions, query, query.from(), 1);
            long sessionCount = 0;
            long engaged = 0;
            long turnCount = 0;
            try (ResultSet r = sessions.executeQuery()) {
                if (r.next()) {
                    sessionCount = r.getLong(1);
                    engaged = r.getLong(2);
                    turnCount = r.getLong(3);
                }
            }
            // The first placeholder is the returning-user cut-off in the select list.
            users.setObject(1, query.from());
            int i = bindUsage(connection, users, query, lookback, 2);
            users.setObject(i, query.from());
            long userCount = 0;
            long returning = 0;
            try (ResultSet r = users.executeQuery()) {
                if (r.next()) {
                    userCount = r.getLong(1);
                    returning = r.getLong(2);
                }
            }
            return new HealthUsage(sessionCount, engaged, turnCount, userCount, returning);
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the usage of an agent", e);
        }
    }

    @Override
    public List<HealthUsagePoint> dailyUsage(HealthUsageQuery query, String groupBy) {
        if (query.origins().isEmpty()) {
            return List.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(dailyUsageSql(query.version() != null, groupBy))) {
            bindUsage(connection, statement, query, query.from(), 1);
            List<HealthUsagePoint> points = new ArrayList<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    points.add(new HealthUsagePoint(r.getObject(1, LocalDate.class), r.getString(2), r.getLong(3), r.getLong(4), r.getLong(5),
                            r.getLong(6)));
                }
            }
            return points;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the daily usage of an agent", e);
        }
    }

    @Override
    public Map<String, HealthPortfolioSessions> portfolioSessions(Collection<String> agentIds, LocalDate baselineFrom, LocalDate windowFrom,
                                                                  LocalDate to, Collection<String> interactive, Collection<String> origins) {
        if (agentIds == null || agentIds.isEmpty() || origins == null || origins.isEmpty()) {
            return Map.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(PORTFOLIO_SESSIONS)) {
            Array interactiveArray = connection.createArrayOf("text", (interactive == null ? List.<String>of() : interactive).toArray(new String[0]));
            int i = 1;
            statement.setObject(i++, windowFrom);
            statement.setArray(i++, interactiveArray);
            statement.setObject(i++, windowFrom);
            statement.setObject(i++, windowFrom);
            statement.setArray(i++, interactiveArray);
            statement.setObject(i++, windowFrom);
            statement.setArray(i++, connection.createArrayOf("text", agentIds.toArray(new String[0])));
            statement.setObject(i++, baselineFrom);
            statement.setObject(i++, to);
            statement.setArray(i, connection.createArrayOf("text", origins.toArray(new String[0])));
            Map<String, HealthPortfolioSessions> sessions = new LinkedHashMap<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    sessions.put(r.getString(1), new HealthPortfolioSessions(r.getLong(2), r.getLong(3), r.getLong(4), r.getLong(5)));
                }
            }
            return sessions;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the sessions of agents", e);
        }
    }

    @Override
    public void forEachAgentDayUpdatedSince(Instant since, Instant until, int limit, BiConsumer<String, LocalDate> consumer) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(AGENT_DAYS_UPDATED_SINCE)) {
            statement.setLong(1, since.toEpochMilli());
            statement.setLong(2, until.toEpochMilli());
            statement.setLong(3, since.toEpochMilli());
            statement.setLong(4, until.toEpochMilli());
            statement.setLong(5, since.toEpochMilli());
            statement.setLong(6, until.toEpochMilli());
            statement.setInt(7, Math.max(1, limit));
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    consumer.accept(r.getString(1), r.getObject(2, LocalDate.class));
                }
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the days of recent health turns", e);
        }
    }

    @Override
    public Map<String, Set<LocalDate>> agentDaysOfUser(String userId, int limit) {
        return agentDays(AGENT_DAYS_OF_USER, s -> {
            s.setString(1, userId);
            s.setInt(2, Math.max(1, limit));
        });
    }

    @Override
    public Map<String, Set<LocalDate>> agentDaysOfConversation(String conversationId) {
        return agentDays(AGENT_DAYS_OF_CONVERSATION, s -> s.setString(1, conversationId));
    }

    @Override
    public HealthDeletedRows deleteConversationReturningDays(String conversationId) {
        return deleteReturning(DELETE_CONVERSATION_RETURNING, conversationId, "Could not delete a conversation's health turns");
    }

    @Override
    public HealthDeletedRows deleteByUserIdReturningDays(String userId) {
        return deleteReturning(DELETE_USER_RETURNING, userId, "Could not delete a user's health turns");
    }

    /** One {@code DELETE ... RETURNING agent_id, day}: the rows and their days. */
    private HealthDeletedRows deleteReturning(String sql, String key, String failure) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            long deleted = 0;
            Map<String, Set<LocalDate>> days = new LinkedHashMap<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    deleted++;
                    String agentId = r.getString(1);
                    LocalDate day = r.getObject(2, LocalDate.class);
                    if (agentId != null && day != null) {
                        days.computeIfAbsent(agentId, k -> new TreeSet<>()).add(day);
                    }
                }
            }
            return new HealthDeletedRows(deleted, days);
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    @Override
    public void forEachConversationAgentUpdatedSince(Instant since, int limit, BiConsumer<String, String> consumer) {
        ensureSchema();
        long at = since.toEpochMilli();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(CONVERSATION_AGENTS_UPDATED_SINCE)) {
            statement.setLong(1, at);
            statement.setLong(2, at);
            statement.setLong(3, at);
            statement.setLong(4, at);
            statement.setInt(5, Math.max(1, limit));
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    consumer.accept(r.getString(1), r.getString(2));
                }
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the conversations of recent health turns", e);
        }
    }

    private Map<String, Set<LocalDate>> agentDays(String sql, Binder binder) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            Map<String, Set<LocalDate>> days = new LinkedHashMap<>();
            try (ResultSet r = statement.executeQuery()) {
                while (r.next()) {
                    days.computeIfAbsent(r.getString(1), k -> new TreeSet<>()).add(r.getObject(2, LocalDate.class));
                }
            }
            return days;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the days of health turns", e);
        }
    }

    @Override
    public List<HealthTurn> findByUserId(String userId, int limit) {
        return query(BY_USER, "Could not read a user's health turns", s -> {
            s.setString(1, userId);
            s.setInt(2, Math.max(1, limit));
        });
    }

    @Override
    public long deleteByUserId(String userId) {
        return delete("DELETE FROM health_turns WHERE user_id = ?", "Could not delete a user's health turns", s -> s.setString(1, userId));
    }

    @Override
    public long deleteByConversationId(String conversationId) {
        return delete("DELETE FROM health_turns WHERE conversation_id = ?", "Could not delete a conversation's health turns",
                s -> s.setString(1, conversationId));
    }

    @Override
    public long deleteRow(String conversationId, String executionId) {
        return delete("DELETE FROM health_turns WHERE conversation_id = ? AND execution_id = ?", "Could not delete a health turn", s -> {
            s.setString(1, conversationId);
            s.setString(2, executionId);
        });
    }

    @Override
    public long countByUserId(String userId) {
        return count("SELECT COUNT(*) FROM health_turns WHERE user_id = ?", "Could not count a user's health turns", s -> s.setString(1, userId));
    }

    @Override
    public long countByConversationId(String conversationId) {
        return count("SELECT COUNT(*) FROM health_turns WHERE conversation_id = ?", "Could not count a conversation's health turns",
                s -> s.setString(1, conversationId));
    }

    private long count(String sql, String failure, Binder binder) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    @Override
    public void forEachConversationUpdatedSince(Instant since, int limit, Consumer<String> consumer) {
        ensureSchema();
        long at = since.toEpochMilli();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            // Cursor-backed, as in forEachByAgentAndDay: a large window streams.
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try (PreparedStatement statement = connection.prepareStatement(CONVERSATIONS_UPDATED_SINCE)) {
                statement.setFetchSize(STREAM_FETCH_SIZE);
                statement.setLong(1, at);
                statement.setLong(2, at);
                statement.setInt(3, Math.max(1, limit));
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        consumer.accept(rows.getString(1));
                    }
                }
                connection.commit();
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the conversations of recent health turns", e);
        }
    }

    @Override
    public long deleteOlderThan(LocalDate day) {
        return delete(DELETE_OLDER, "Could not delete expired health turns", s -> {
            s.setObject(1, day);
            s.setLong(2, day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli());
        });
    }

    @FunctionalInterface
    private interface Binder {
        void bind(PreparedStatement statement) throws SQLException;
    }

    private List<HealthTurn> query(String sql, String failure, Binder binder) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            List<HealthTurn> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(read(rows));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    private long delete(String sql, String failure, Binder binder) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            binder.bind(statement);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    static HealthTurn read(ResultSet r) throws SQLException {
        List<String> actions = new ArrayList<>();
        Array array = r.getArray("actions");
        if (array != null && array.getArray() instanceof Object[] values) {
            for (Object value : values) {
                if (value != null) {
                    actions.add(String.valueOf(value));
                }
            }
        }
        Integer stepIndex = integer(r, "step_index");
        Long recorded = longValue(r, "recorded_at_ms");
        Long updated = longValue(r, "updated_at_ms");
        return new HealthTurn(r.getString("conversation_id"), stepIndex == null ? -1 : stepIndex, r.getString("execution_id"),
                r.getString("agent_id"), integer(r, "agent_version"), integer(r, "previous_agent_version"), r.getString("user_id"),
                r.getString("origin"), r.getObject("day", LocalDate.class), recorded == null ? null : Instant.ofEpochMilli(recorded),
                updated == null ? null : Instant.ofEpochMilli(updated), decimal(r, "cost_usd"), decimal(r, "discarded_cost_usd"),
                longValue(r, "input_tokens"), longValue(r, "output_tokens"), longValue(r, "total_tokens"), longValue(r, "duration_ms"),
                r.getString("error_kind"), r.getBoolean("paused"), failuresOf(r.getString("failures")), r.getBoolean("fallback_served"),
                r.getInt("tool_calls"), r.getInt("tool_failures"), r.getInt("tool_refusals"), r.getInt("guardrail_trips"), r.getBoolean("user_input"),
                r.getBoolean("agent_output"), r.getBoolean("last_output_question"), actions, r.getBoolean("discarded"),
                r.getString("self_reported_outcome"), textArray(r, "refs"));
    }

    private static List<String> textArray(ResultSet r, String column) throws SQLException {
        List<String> values = new ArrayList<>();
        Array array = r.getArray(column);
        if (array != null && array.getArray() instanceof Object[] entries) {
            for (Object value : entries) {
                if (value != null) {
                    values.add(String.valueOf(value));
                }
            }
        }
        return values;
    }

    private static Integer integer(ResultSet r, String column) throws SQLException {
        int value = r.getInt(column);
        return r.wasNull() ? null : value;
    }

    private static Long longValue(ResultSet r, String column) throws SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : value;
    }

    private static Double decimal(ResultSet r, String column) throws SQLException {
        double value = r.getDouble(column);
        return r.wasNull() ? null : value;
    }

    private static void setInteger(PreparedStatement s, int index, Integer value) throws SQLException {
        if (value == null) {
            s.setNull(index, Types.INTEGER);
        } else {
            s.setInt(index, value);
        }
    }

    private static void setLong(PreparedStatement s, int index, Long value) throws SQLException {
        if (value == null) {
            s.setNull(index, Types.BIGINT);
        } else {
            s.setLong(index, value);
        }
    }

    private static void setDouble(PreparedStatement s, int index, Double value) throws SQLException {
        if (value == null || !Double.isFinite(value)) {
            s.setNull(index, Types.DOUBLE);
        } else {
            s.setDouble(index, value);
        }
    }
}
