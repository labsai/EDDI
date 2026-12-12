/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthSessionQuery;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * PostgreSQL implementation of {@link IHealthOutcomeStore}: table
 * {@code health_outcomes}, primary key {@code (conversation_id, session_no)},
 * written by an {@code UPDATE} conditional on the row's {@code revision} (an
 * {@code INSERT ... ON CONFLICT DO NOTHING} for a new session). The incremental
 * feed's cursor is two rows of {@code health_rollup_state}: the forward
 * position in {@value #WATERMARK} ({@code at_ms}, {@code ref} the last
 * conversation read at it) and the overlap replay's in {@value #REPLAY}, absent
 * when none is pending — written together in one transaction. Rating marks a
 * shutdown could not store wait in {@code health_pending_marks}, one row per
 * conversation (its id, a time and a revision each save sets, {@code NULL} on a
 * row an older node wrote). The schema is created on first use, never at
 * construction: on a MongoDB deployment the datasource bean is inactive. It
 * runs through {@link PostgresSchema#runOnce} — once per JVM, under an advisory
 * lock per step shared by every node — in three steps: the outcomes, the state
 * table ({@link PostgresHealthRollupState}, shared with the dirty-day store)
 * and the pending marks.
 */
@ApplicationScoped
@DefaultBean
public class PostgresHealthOutcomeStore implements IHealthOutcomeStore {

    static final String TABLE = "health_outcomes";
    static final String WATERMARK = "outcomes";
    static final String REPLAY = "outcomes.replay";

    static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS health_outcomes (
                conversation_id VARCHAR(255) NOT NULL,
                session_no INTEGER NOT NULL,
                agent_id VARCHAR(255),
                agent_version INTEGER,
                user_id VARCHAR(512),
                origin VARCHAR(32),
                engaged BOOLEAN NOT NULL DEFAULT FALSE,
                started_at_ms BIGINT,
                ended_at_ms BIGINT,
                turns INTEGER NOT NULL DEFAULT 0,
                cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                failures INTEGER NOT NULL DEFAULT 0,
                outcome VARCHAR(32),
                evidence VARCHAR(32),
                provisional BOOLEAN NOT NULL DEFAULT FALSE,
                day DATE,
                due_at_ms BIGINT,
                first_output_step INTEGER,
                last_actions TEXT[],
                evaluated_at_ms BIGINT,
                refs TEXT[],
                rating_mark_ms BIGINT,
                revision BIGINT NOT NULL DEFAULT 0,
                PRIMARY KEY (conversation_id, session_no)
            )
            """;

    /**
     * The store-internal rating mark ({@link IHealthOutcomeStore#markDue}), added
     * to a table created before it existed.
     */
    static final String ADD_RATING_MARK_COLUMN = "ALTER TABLE health_outcomes ADD COLUMN IF NOT EXISTS rating_mark_ms BIGINT";
    /**
     * The store-internal revision ({@link IHealthOutcomeStore#upsert}), added to a
     * table created before it existed: its rows read {@code 0}.
     */
    static final String ADD_REVISION_COLUMN = "ALTER TABLE health_outcomes ADD COLUMN IF NOT EXISTS revision BIGINT NOT NULL DEFAULT 0";

    static final String[] CREATE_INDEXES = {"CREATE INDEX IF NOT EXISTS idx_health_outcomes_agent_day ON health_outcomes (agent_id, day)",
            "CREATE INDEX IF NOT EXISTS idx_health_outcomes_user ON health_outcomes (user_id)",
            "CREATE INDEX IF NOT EXISTS idx_health_outcomes_day ON health_outcomes (day)",
            "CREATE INDEX IF NOT EXISTS idx_health_outcomes_due ON health_outcomes (due_at_ms) WHERE due_at_ms IS NOT NULL",
            "CREATE INDEX IF NOT EXISTS idx_health_outcomes_evaluated ON health_outcomes (evaluated_at_ms)"};

    /**
     * Added in H5 (business references); checked in the catalog first, like
     * {@code health_turns.self_reported_outcome}: an {@code ALTER TABLE} locks the
     * table on every node start even with {@code IF NOT EXISTS}. The table checked
     * is the one the search path resolves {@code health_outcomes} to — the one the
     * statements use — not a namesake in another schema.
     */
    static final String HAS_REFS_COLUMN = "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass('health_outcomes') AND attname = 'refs' "
            + "AND NOT attisdropped";
    static final String ADD_REFS_COLUMN = "ALTER TABLE health_outcomes ADD COLUMN IF NOT EXISTS refs TEXT[]";
    static final String CREATE_REFS_INDEX = "CREATE INDEX IF NOT EXISTS idx_health_outcomes_refs ON health_outcomes USING GIN (refs)";
    /**
     * Rating marks a shutdown could not store, for the next pass to replay: the
     * conversation and a time, nothing else.
     */
    static final String CREATE_PENDING = "CREATE TABLE IF NOT EXISTS health_pending_marks (conversation_id VARCHAR(255) PRIMARY KEY, "
            + "at_ms BIGINT NOT NULL)";
    static final String CREATE_PENDING_INDEX = "CREATE INDEX IF NOT EXISTS idx_health_pending_marks_at ON health_pending_marks (at_ms)";
    /**
     * A pending mark's revision ({@link IHealthOutcomeStore.PendingMark}), added to
     * a table created before it existed; {@code NULL} on the rows of an older node.
     */
    static final String ADD_PENDING_REVISION_COLUMN = "ALTER TABLE health_pending_marks ADD COLUMN IF NOT EXISTS revision VARCHAR(36)";
    /**
     * Keeps the later time of an entry another node kept for the conversation; the
     * revision changes whatever the time. Binds the conversation, the time and the
     * revision.
     */
    static final String SAVE_PENDING = "INSERT INTO health_pending_marks (conversation_id, at_ms, revision) VALUES (?, ?, ?) "
            + "ON CONFLICT (conversation_id) DO UPDATE SET at_ms = GREATEST(health_pending_marks.at_ms, EXCLUDED.at_ms), "
            + "revision = EXCLUDED.revision";
    static final String READ_PENDING = "SELECT conversation_id, at_ms, revision FROM health_pending_marks ORDER BY at_ms, conversation_id "
            + "LIMIT ?";
    /**
     * Removes a replayed mark only while it is the entry read: the same revision
     * (also {@code NULL}, an older node's row) and a time not after the one read
     * (an older node keeping it again raises the time but leaves the revision).
     * Binds the conversation, the revision and the time.
     */
    static final String DELETE_PENDING = "DELETE FROM health_pending_marks WHERE conversation_id = ? AND revision IS NOT DISTINCT FROM ? "
            + "AND at_ms <= ?";
    static final String DELETE_PENDING_OF_CONVERSATION = "DELETE FROM health_pending_marks WHERE conversation_id = ?";
    /**
     * Holds off every other write to the pending marks — saves, replay deletes, a
     * conversation delete — for the trim's transaction (they wait; reads do not),
     * so the rows it ranks are the rows it deletes. {@code SHARE ROW EXCLUSIVE}
     * conflicts with itself, so two trims run one after the other.
     */
    static final String LOCK_PENDING = "LOCK TABLE health_pending_marks IN SHARE ROW EXCLUSIVE MODE";
    /**
     * How long a trim waits for {@link #LOCK_PENDING}, this transaction only:
     * {@code set_config(..., true)} is {@code SET LOCAL} with a bound value (in
     * milliseconds; never 0, which would mean no limit).
     */
    static final String TRIM_LOCK_TIMEOUT = "SELECT set_config('lock_timeout', ?, true)";
    /** How long each statement of a trim with a budget may run, as above. */
    static final String TRIM_STATEMENT_TIMEOUT = "SELECT set_config('statement_timeout', ?, true)";
    /** The longest a trim waits for {@link #LOCK_PENDING}. */
    static final Duration TRIM_LOCK_WAIT = Duration.ofSeconds(5);
    /**
     * Removes every mark beyond the newest {@code ?} by (time, conversation), each
     * only while it is the row ranked — the same time and revision ({@code NULL}
     * included). Run under {@link #LOCK_PENDING}, where no row changes between the
     * ranking and the delete; the row match keeps a refreshed row should it ever
     * run without.
     */
    static final String TRIM_PENDING = "DELETE FROM health_pending_marks p USING (SELECT conversation_id, at_ms, revision FROM "
            + "health_pending_marks ORDER BY at_ms DESC, conversation_id DESC OFFSET ?) s WHERE p.conversation_id = s.conversation_id "
            + "AND p.at_ms = s.at_ms AND p.revision IS NOT DISTINCT FROM s.revision";
    /** The step of {@link PostgresSchema#runOnce} for the outcomes table. */
    static final String SCHEMA_STEP = "PostgresHealthOutcomeStore";
    /** The step of {@link PostgresSchema#runOnce} for the pending marks. */
    static final String PENDING_SCHEMA_STEP = "PostgresHealthOutcomeStore.pendingMarks";

    static final List<String> COLUMNS = List.of("conversation_id", "session_no", "agent_id", "agent_version", "user_id", "origin", "engaged",
            "started_at_ms", "ended_at_ms", "turns", "cost_usd", "failures", "outcome", "evidence", "provisional", "day", "due_at_ms",
            "first_output_step", "last_actions", "evaluated_at_ms", "refs");

    /** The {@link #COLUMNS} but the key, in their order. */
    static final List<String> VALUE_COLUMNS = COLUMNS.subList(2, COLUMNS.size());

    /**
     * Replaces an observed session: only while the row still holds the observed
     * revision and rating mark. Clears the mark (the evaluation observed it) and
     * moves the revision on. Binds the {@link #VALUE_COLUMNS}, then the key, the
     * observed revision and the observed mark.
     */
    static final String REPLACE = "UPDATE health_outcomes SET " + VALUE_COLUMNS.stream().map(c -> c + " = ?").collect(Collectors.joining(", "))
            + ", rating_mark_ms = NULL, revision = revision + 1 WHERE conversation_id = ? AND session_no = ? AND revision = ? "
            + "AND rating_mark_ms IS NOT DISTINCT FROM CAST(? AS BIGINT)";
    /**
     * Inserts a new session: only where none is stored. Binds the {@link #COLUMNS},
     * then the row's first revision ({@link HealthOutcomeRevision#firstOfNewRow}).
     */
    static final String INSERT_NEW = "INSERT INTO health_outcomes (" + String.join(", ", COLUMNS) + ", revision) VALUES ("
            + COLUMNS.stream().map(c -> "?").collect(Collectors.joining(", ")) + ", ?) ON CONFLICT (conversation_id, session_no) DO NOTHING";
    /**
     * Serialises the writes of one conversation's sessions ({@link #upsert}) for
     * the rest of the transaction. Binds the key {@link #upsertLockKey} builds.
     */
    static final String CONVERSATION_LOCK = "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))";
    /** The sessions stored for a conversation. */
    static final String SESSION_NOS = "SELECT session_no FROM health_outcomes WHERE conversation_id = ?";
    /**
     * Makes every session of a conversation due at the earlier of its due time and
     * the given one.
     */
    static final String CONVERSATION_DUE = "UPDATE health_outcomes SET due_at_ms = LEAST(due_at_ms, ?) WHERE conversation_id = ?";
    /**
     * Makes a session whose write lost due at the earlier of its due time and the
     * given one (LEAST skips a NULL).
     */
    static final String DUE_AFTER_LOSS = "UPDATE health_outcomes SET due_at_ms = LEAST(due_at_ms, ?) WHERE conversation_id = ? AND session_no = ?";
    /**
     * Deletes an observed session: only while the row still holds the observed
     * revision and rating mark. Binds the key, the observed revision and mark.
     */
    static final String DELETE_OBSERVED = "DELETE FROM health_outcomes WHERE conversation_id = ? AND session_no = ? AND revision = ? "
            + "AND rating_mark_ms IS NOT DISTINCT FROM CAST(? AS BIGINT)";
    static final String REVISIONS = "SELECT session_no, revision, rating_mark_ms FROM health_outcomes WHERE conversation_id = ?";

    private static final String SELECT = "SELECT " + String.join(", ", COLUMNS) + " FROM health_outcomes ";

    static final String BY_CONVERSATION = SELECT + "WHERE conversation_id = ? ORDER BY session_no";
    static final String DUE = SELECT + "WHERE due_at_ms IS NOT NULL AND due_at_ms <= ? ORDER BY due_at_ms LIMIT ?";
    /**
     * LEAST and GREATEST skip a NULL: a session without a due time or a mark takes
     * this one; the mark only ever moves on.
     */
    static final String MARK_DUE = "UPDATE health_outcomes SET due_at_ms = LEAST(due_at_ms, ?), rating_mark_ms = GREATEST(rating_mark_ms, ?), "
            + "revision = revision + 1 WHERE conversation_id = ?";
    static final String MARK_DUE_SESSIONS = MARK_DUE + " AND session_no = ANY(?)";
    static final String SCHEDULE_DUE = "UPDATE health_outcomes SET due_at_ms = ? WHERE conversation_id = ?";
    static final String SCHEDULE_DUE_SESSIONS = SCHEDULE_DUE + " AND session_no = ANY(?)";
    static final String BY_USER = SELECT + "WHERE user_id = ? ORDER BY ended_at_ms DESC LIMIT ?";
    /**
     * Per conversation its earliest session carrying a reference (the one that set
     * it), chosen before the cap; of those, the ones started by the bound time (or
     * without a start), newest start first.
     */
    static final String BY_REFS = SELECT + "WHERE (conversation_id, session_no) IN (SELECT DISTINCT ON (conversation_id) conversation_id, session_no "
            + "FROM health_outcomes WHERE agent_id = ? AND refs && ? ORDER BY conversation_id, session_no) "
            + "AND (started_at_ms IS NULL OR started_at_ms <= ?) ORDER BY started_at_ms DESC NULLS LAST, conversation_id DESC LIMIT ?";
    static final String EVALUATED_SINCE = "SELECT DISTINCT conversation_id FROM health_outcomes WHERE evaluated_at_ms >= ? LIMIT ?";
    static final String READ_CURSOR = "SELECT name, at_ms, ref FROM health_rollup_state WHERE name IN (?, ?)";
    static final String WRITE_CURSOR = "INSERT INTO health_rollup_state (name, at_ms, ref) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE SET "
            + "at_ms = EXCLUDED.at_ms, ref = EXCLUDED.ref";
    /** The first cursor: only where none is stored. */
    static final String START_CURSOR = "INSERT INTO health_rollup_state (name, at_ms, ref) VALUES (?, ?, ?) ON CONFLICT (name) DO NOTHING";
    /**
     * The forward position, locked for the rest of the transaction: every cursor
     * write locks it first, so the two rows are compared and written as one.
     */
    static final String LOCK_CURSOR = "SELECT at_ms, ref FROM health_rollup_state WHERE name = ? FOR UPDATE";
    static final String READ_CURSOR_ROW = "SELECT at_ms, ref FROM health_rollup_state WHERE name = ?";
    static final String DELETE_CURSOR = "DELETE FROM health_rollup_state WHERE name = ?";
    /** The orphan sweep's full-scan position: a {@code health_rollup_state} row. */
    static final String ORPHAN_SCAN = "outcomes.orphan-scan";
    static final String READ_SCAN_POSITION = "SELECT ref FROM health_rollup_state WHERE name = ?";
    /** Walks the primary key's order. */
    static final String CONVERSATIONS_AFTER = "SELECT DISTINCT conversation_id FROM health_outcomes WHERE conversation_id > ? "
            + "ORDER BY conversation_id LIMIT ?";
    /**
     * Moves a stored position: only while it is the one expected. Binds the
     * position, the time, the name and the expected position.
     */
    static final String ADVANCE_SCAN_POSITION = "UPDATE health_rollup_state SET ref = ?, at_ms = ? WHERE name = ? AND ref = ?";
    /**
     * Stores a first position: only where none is stored — no row, or a row without
     * one. Binds the name, the time and the position.
     */
    static final String START_SCAN_POSITION = "INSERT INTO health_rollup_state (name, at_ms, ref) VALUES (?, ?, ?) ON CONFLICT (name) DO UPDATE "
            + "SET at_ms = EXCLUDED.at_ms, ref = EXCLUDED.ref WHERE health_rollup_state.ref IS NULL";
    /** Resets a stored position: only while it is the one expected. */
    static final String RESET_SCAN_POSITION = "DELETE FROM health_rollup_state WHERE name = ? AND ref = ?";
    /** The sessions of a conversation and its pending mark. */
    static final String COUNT_CONVERSATION = "SELECT (SELECT COUNT(*) FROM health_outcomes WHERE conversation_id = ?) + "
            + "(SELECT COUNT(*) FROM health_pending_marks WHERE conversation_id = ?)";

    /**
     * Binds agent, from, to, the origins array and, with a version, the version.
     */
    static String scopeWhere(boolean withVersion) {
        return "agent_id = ? AND day >= ? AND day <= ? AND origin = ANY(?)" + (withVersion ? " AND agent_version = ?" : "");
    }

    static String countsSql(boolean withVersion, boolean perDay, String groupBy) {
        String group = switch (groupBy == null ? "none" : groupBy) {
            case "version" -> "CAST(agent_version AS TEXT)";
            case "origin" -> "origin";
            default -> "CAST(NULL AS TEXT)";
        };
        String day = perDay ? "day" : "CAST(NULL AS DATE)";
        return "SELECT outcome, evidence, engaged, provisional, " + day + " AS d, " + group + " AS g, COUNT(*), COALESCE(SUM(turns), 0) "
                + "FROM health_outcomes WHERE " + scopeWhere(withVersion) + " GROUP BY outcome, evidence, engaged, provisional, d, g";
    }

    static String endingActionsSql(boolean withVersion) {
        return "SELECT a, COUNT(*) FROM (SELECT DISTINCT conversation_id, session_no, UNNEST(last_actions) AS a FROM health_outcomes WHERE "
                + scopeWhere(withVersion) + " AND engaged AND NOT provisional AND outcome IS NOT NULL) x GROUP BY a";
    }

    static String sessionsSql(boolean withOutcomes, boolean withEvidence) {
        return SELECT + "WHERE agent_id = ? AND day >= ? AND day <= ? AND agent_version = ANY(?) AND origin = ANY(?)"
                + (withOutcomes ? " AND outcome = ANY(?)" : "") + (withEvidence ? " AND evidence = ANY(?)" : "")
                + " ORDER BY ended_at_ms DESC, conversation_id, session_no OFFSET ? LIMIT ?";
    }

    /**
     * Binds the window's first day and the interactive origins in the select list,
     * then agents, baseline start, last day and all origins.
     */
    static final String PORTFOLIO_SESSIONS = "SELECT agent_id, COUNT(*) FILTER (WHERE day >= ? AND origin = ANY(?)), "
            + "COUNT(*) FILTER (WHERE day >= ?), COUNT(*) FILTER (WHERE day < ? AND origin = ANY(?)), COUNT(*) FILTER (WHERE day < ?) "
            + "FROM health_outcomes WHERE agent_id = ANY(?) AND day >= ? AND day <= ? AND origin = ANY(?) GROUP BY agent_id";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresHealthOutcomeStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            DataSource dataSource = dataSourceInstance.get();
            PostgresSchema.runOnce(dataSource, SCHEMA_STEP, statement -> {
                statement.execute(CREATE_TABLE);
                // An ALTER TABLE locks the table even when it changes nothing.
                if (PostgresSchema.columnMissing(statement, TABLE, "rating_mark_ms")) {
                    statement.execute(ADD_RATING_MARK_COLUMN);
                }
                if (PostgresSchema.columnMissing(statement, TABLE, "revision")) {
                    statement.execute(ADD_REVISION_COLUMN);
                }
                if (PostgresSchema.columnMissing(statement, TABLE, "refs")) {
                    statement.execute(ADD_REFS_COLUMN);
                }
                for (String index : CREATE_INDEXES) {
                    statement.execute(index);
                }
                statement.execute(CREATE_REFS_INDEX);
            });
            // The rollup's state table, shared with the dirty-day store: its own step, so
            // both stores create it under the same schema lock.
            PostgresHealthRollupState.ensure(dataSource);
            PostgresSchema.runOnce(dataSource, PENDING_SCHEMA_STEP, statement -> {
                statement.execute(CREATE_PENDING);
                // An ALTER TABLE locks the table even when it changes nothing.
                if (PostgresSchema.columnMissing(statement, "health_pending_marks", "revision")) {
                    statement.execute(ADD_PENDING_REVISION_COLUMN);
                }
                statement.execute(CREATE_PENDING_INDEX);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    private Connection connection() throws SQLException {
        ensureSchema();
        return dataSourceInstance.get().getConnection();
    }

    @Override
    public Map<Integer, HealthOutcomeRevision> revisions(String conversationId) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(REVISIONS)) {
            s.setString(1, conversationId);
            Map<Integer, HealthOutcomeRevision> found = new LinkedHashMap<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    found.put(r.getInt(1), new HealthOutcomeRevision(r.getLong(2), instant(r, "rating_mark_ms")));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the health outcome revisions of a conversation", e);
        }
    }

    /**
     * One transaction, holding a per-conversation advisory lock that every upsert
     * of the conversation takes: the observed sessions in one batch of conditional
     * updates, each update count telling whether its session was written. The new
     * sessions are inserted only when the conversation is still as observed — no
     * observed session lost, and no session stored that the evaluation did not
     * observe (another evaluation drew the boundaries since; then every session of
     * the conversation is made due, so the due pass judges them from what is
     * stored) — in session order, each at a fresh revision, stopping at the first
     * one a row stored meanwhile refuses (a writer that does not take the lock).
     * The losers are then made due in a last batch.
     */
    @Override
    public Set<Integer> upsert(Collection<HealthOutcome> rows, Map<Integer, HealthOutcomeRevision> observed) {
        if (rows == null || rows.isEmpty()) {
            return Set.of();
        }
        String conversationId = rows.iterator().next().conversationId();
        List<HealthOutcome> replaces = new ArrayList<>();
        List<HealthOutcome> inserts = new ArrayList<>();
        for (HealthOutcome row : rows) {
            if (!Objects.equals(conversationId, row.conversationId())) {
                throw new IllegalArgumentException("upsert takes the sessions of one conversation");
            }
            (observed != null && observed.containsKey(row.sessionNo()) ? replaces : inserts).add(row);
        }
        inserts.sort(Comparator.comparingInt(HealthOutcome::sessionNo));
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                Set<Integer> lost = upsertLocked(connection, conversationId, rows, replaces, inserts, observed);
                connection.commit();
                return lost;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not store health outcomes", e);
        }
    }

    /** The lock key of a conversation's upserts. */
    static String upsertLockKey(String conversationId) {
        return "eddi-health-outcomes|" + conversationId;
    }

    private Set<Integer> upsertLocked(Connection connection, String conversationId, Collection<HealthOutcome> rows, List<HealthOutcome> replaces,
                                      List<HealthOutcome> inserts, Map<Integer, HealthOutcomeRevision> observed)
            throws SQLException {
        Map<Integer, HealthOutcomeRevision> seen = observed == null ? Map.of() : observed;
        try (PreparedStatement s = connection.prepareStatement(CONVERSATION_LOCK)) {
            s.setString(1, upsertLockKey(conversationId));
            s.execute();
        }
        Set<Integer> lost = new TreeSet<>();
        if (!replaces.isEmpty()) {
            try (PreparedStatement s = connection.prepareStatement(REPLACE)) {
                for (HealthOutcome row : replaces) {
                    HealthOutcomeRevision revision = seen.get(row.sessionNo());
                    int i = bindValues(connection, s, row, 1);
                    s.setString(i++, row.conversationId());
                    s.setInt(i++, row.sessionNo());
                    s.setLong(i++, revision.number());
                    setLong(s, i, millis(revision.ratingMarkAt()));
                    s.addBatch();
                }
                collectLost(s.executeBatch(), replaces, lost);
            }
        }
        if (!inserts.isEmpty()) {
            boolean updateLost = !lost.isEmpty();
            boolean unobserved = !updateLost && !seen.keySet()
                    .containsAll(sessionNos(connection, conversationId));
            if (updateLost || unobserved) {
                inserts.forEach(row -> lost.add(row.sessionNo()));
                if (unobserved) {
                    try (PreparedStatement s = connection.prepareStatement(CONVERSATION_DUE)) {
                        s.setLong(1, earliestEvaluatedAt(rows).toEpochMilli());
                        s.setString(2, conversationId);
                        s.executeUpdate();
                    }
                }
            } else {
                try (PreparedStatement s = connection.prepareStatement(INSERT_NEW)) {
                    boolean refused = false;
                    for (HealthOutcome row : inserts) {
                        if (refused) {
                            lost.add(row.sessionNo());
                            continue;
                        }
                        bind(connection, s, row);
                        s.setLong(COLUMNS.size() + 1, HealthOutcomeRevision.firstOfNewRow());
                        if (s.executeUpdate() == 0) {
                            refused = true;
                            lost.add(row.sessionNo());
                        }
                    }
                }
            }
        }
        if (!lost.isEmpty()) {
            try (PreparedStatement s = connection.prepareStatement(DUE_AFTER_LOSS)) {
                for (HealthOutcome row : rows) {
                    if (lost.contains(row.sessionNo())) {
                        s.setLong(1, (row.evaluatedAt() == null ? Instant.now() : row.evaluatedAt()).toEpochMilli());
                        s.setString(2, row.conversationId());
                        s.setInt(3, row.sessionNo());
                        s.addBatch();
                    }
                }
                s.executeBatch();
            }
        }
        return lost;
    }

    /**
     * The sessions stored for a conversation, read inside the upsert's transaction.
     */
    private static Set<Integer> sessionNos(Connection connection, String conversationId) throws SQLException {
        Set<Integer> found = new HashSet<>();
        try (PreparedStatement s = connection.prepareStatement(SESSION_NOS)) {
            s.setString(1, conversationId);
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    found.add(r.getInt(1));
                }
            }
        }
        return found;
    }

    /** The earliest {@code evaluatedAt} of the rows (now, when none has one). */
    private static Instant earliestEvaluatedAt(Collection<HealthOutcome> rows) {
        return rows.stream().map(HealthOutcome::evaluatedAt).filter(Objects::nonNull).min(Comparator.naturalOrder()).orElseGet(Instant::now);
    }

    /** The sessions whose statement changed no row. */
    private static void collectLost(int[] counts, List<HealthOutcome> rows, Set<Integer> lost) {
        for (int i = 0; i < counts.length && i < rows.size(); i++) {
            // SUCCESS_NO_INFO (a driver that does not report counts) counts as written.
            if (counts[i] == 0) {
                lost.add(rows.get(i).sessionNo());
            }
        }
    }

    /** Binds the {@link #COLUMNS}. */
    static void bind(Connection connection, PreparedStatement s, HealthOutcome o) throws SQLException {
        s.setString(1, o.conversationId());
        s.setInt(2, o.sessionNo());
        bindValues(connection, s, o, 3);
    }

    /**
     * Binds the {@link #VALUE_COLUMNS} from {@code start}.
     *
     * @return the next index
     */
    static int bindValues(Connection connection, PreparedStatement s, HealthOutcome o, int start) throws SQLException {
        int i = start;
        s.setString(i++, o.agentId());
        setInteger(s, i++, o.agentVersion());
        s.setString(i++, o.userId());
        s.setString(i++, o.origin());
        s.setBoolean(i++, o.engaged());
        setLong(s, i++, millis(o.startedAt()));
        setLong(s, i++, millis(o.endedAt()));
        s.setInt(i++, o.turns());
        s.setDouble(i++, Double.isFinite(o.costUsd()) ? o.costUsd() : 0.0);
        s.setInt(i++, o.failures());
        s.setString(i++, o.outcome());
        s.setString(i++, o.evidence());
        s.setBoolean(i++, o.provisional());
        s.setObject(i++, o.day());
        setLong(s, i++, millis(o.dueAt()));
        setInteger(s, i++, o.firstOutputStep());
        s.setArray(i++, connection.createArrayOf("text", o.lastActions().toArray(new String[0])));
        setLong(s, i++, millis(o.evaluatedAt()));
        s.setArray(i++, connection.createArrayOf("text", o.refs().toArray(new String[0])));
        return i;
    }

    @Override
    public List<HealthOutcome> findByConversation(String conversationId) {
        return query(BY_CONVERSATION, "Could not read the health outcomes of a conversation", (c, s) -> s.setString(1, conversationId));
    }

    @Override
    public long deleteSessions(String conversationId, Collection<Integer> sessionNos) {
        if (conversationId == null || sessionNos == null || sessionNos.isEmpty()) {
            return 0L;
        }
        return update("DELETE FROM health_outcomes WHERE conversation_id = ? AND session_no = ANY(?)", "Could not delete health outcomes", (c, s) -> {
            s.setString(1, conversationId);
            s.setArray(2, c.createArrayOf("integer", new LinkedHashSet<>(sessionNos).toArray(new Integer[0])));
        });
    }

    @Override
    public long deleteObservedSessions(String conversationId, Collection<Integer> sessionNos, Map<Integer, HealthOutcomeRevision> observed) {
        if (conversationId == null || sessionNos == null || sessionNos.isEmpty() || observed == null || observed.isEmpty()) {
            return 0L;
        }
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(DELETE_OBSERVED)) {
            long deleted = 0;
            for (Integer sessionNo : new LinkedHashSet<>(sessionNos)) {
                HealthOutcomeRevision seen = sessionNo == null ? null : observed.get(sessionNo);
                if (seen == null) {
                    continue;
                }
                s.setString(1, conversationId);
                s.setInt(2, sessionNo);
                s.setLong(3, seen.number());
                if (seen.ratingMarkAt() == null) {
                    s.setNull(4, Types.BIGINT);
                } else {
                    s.setLong(4, seen.ratingMarkAt().toEpochMilli());
                }
                deleted += s.executeUpdate();
            }
            return deleted;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not delete health outcomes", e);
        }
    }

    @Override
    public List<HealthOutcome> findDue(Instant now, int limit) {
        return query(DUE, "Could not read the due health outcomes", (c, s) -> {
            s.setLong(1, now.toEpochMilli());
            s.setInt(2, Math.max(1, limit));
        });
    }

    @Override
    public long markDue(String conversationId, Collection<Integer> sessionNos, Instant at) {
        if (sessionNos != null && sessionNos.isEmpty()) {
            return 0L;
        }
        return update(sessionNos == null ? MARK_DUE : MARK_DUE_SESSIONS, "Could not mark health outcomes due", (c, s) -> {
            s.setLong(1, at.toEpochMilli());
            s.setLong(2, at.toEpochMilli());
            s.setString(3, conversationId);
            if (sessionNos != null) {
                s.setArray(4, c.createArrayOf("integer", new LinkedHashSet<>(sessionNos).toArray(new Integer[0])));
            }
        });
    }

    @Override
    public long scheduleDue(String conversationId, Collection<Integer> sessionNos, Instant at) {
        if (sessionNos != null && sessionNos.isEmpty()) {
            return 0L;
        }
        return update(sessionNos == null ? SCHEDULE_DUE : SCHEDULE_DUE_SESSIONS, "Could not schedule health outcomes", (c, s) -> {
            s.setLong(1, at.toEpochMilli());
            s.setString(2, conversationId);
            if (sessionNos != null) {
                s.setArray(3, c.createArrayOf("integer", new LinkedHashSet<>(sessionNos).toArray(new Integer[0])));
            }
        });
    }

    private static int bindScope(Connection connection, PreparedStatement s, HealthUsageQuery query, int start) throws SQLException {
        int i = start;
        s.setString(i++, query.agentId());
        s.setObject(i++, query.from());
        s.setObject(i++, query.to());
        s.setArray(i++, connection.createArrayOf("text", query.origins().toArray(new String[0])));
        if (query.version() != null) {
            s.setInt(i++, query.version());
        }
        return i;
    }

    @Override
    public List<HealthOutcomeCount> counts(HealthUsageQuery query, boolean perDay, String groupBy) {
        if (query.origins().isEmpty()) {
            return List.of();
        }
        try (Connection connection = connection();
                PreparedStatement s = connection.prepareStatement(countsSql(query.version() != null, perDay, groupBy))) {
            bindScope(connection, s, query, 1);
            List<HealthOutcomeCount> counts = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    counts.add(
                            new HealthOutcomeCount(r.getObject(5, LocalDate.class), r.getString(6), r.getString(1), r.getString(2), r.getBoolean(3),
                                    r.getBoolean(4), r.getLong(7), r.getLong(8)));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the health outcomes of an agent", e);
        }
    }

    static final String COUNTS_FOR_AGENTS = "SELECT agent_id, origin, outcome, evidence, engaged, provisional, COUNT(*), COALESCE(SUM(turns), 0) "
            + "FROM health_outcomes WHERE agent_id = ANY(?) AND day >= ? AND day <= ? AND origin = ANY(?) "
            + "GROUP BY agent_id, origin, outcome, evidence, engaged, provisional";

    @Override
    public Map<String, List<HealthOutcomeCount>> countsForAgents(Collection<String> agentIds, LocalDate from, LocalDate to,
                                                                 Collection<String> origins) {
        if (agentIds == null || agentIds.isEmpty() || origins == null || origins.isEmpty()) {
            return Map.of();
        }
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(COUNTS_FOR_AGENTS)) {
            s.setArray(1, connection.createArrayOf("text", agentIds.toArray(new String[0])));
            s.setObject(2, from);
            s.setObject(3, to);
            s.setArray(4, connection.createArrayOf("text", origins.toArray(new String[0])));
            Map<String, List<HealthOutcomeCount>> counts = new LinkedHashMap<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    counts.computeIfAbsent(r.getString(1), a -> new ArrayList<>()).add(new HealthOutcomeCount(null, r.getString(2), r.getString(3),
                            r.getString(4), r.getBoolean(5), r.getBoolean(6), r.getLong(7), r.getLong(8)));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the health outcomes of agents", e);
        }
    }

    @Override
    public List<HealthOutcome> sessions(HealthSessionQuery query) {
        if (query.origins().isEmpty() || query.versions().isEmpty()) {
            return List.of();
        }
        boolean withOutcomes = !query.outcomes().isEmpty();
        boolean withEvidence = !query.evidence().isEmpty();
        return query(sessionsSql(withOutcomes, withEvidence), "Could not read the health sessions of an agent", (c, s) -> {
            int i = 1;
            s.setString(i++, query.agentId());
            s.setObject(i++, query.from());
            s.setObject(i++, query.to());
            s.setArray(i++, c.createArrayOf("integer", query.versions().toArray(new Integer[0])));
            s.setArray(i++, c.createArrayOf("text", query.origins().toArray(new String[0])));
            if (withOutcomes) {
                s.setArray(i++, c.createArrayOf("text", query.outcomes().toArray(new String[0])));
            }
            if (withEvidence) {
                s.setArray(i++, c.createArrayOf("text", query.evidence().toArray(new String[0])));
            }
            s.setInt(i++, Math.max(0, query.offset()));
            s.setInt(i, Math.max(1, query.limit()));
        });
    }

    @Override
    public Map<String, Long> endingActions(HealthUsageQuery query) {
        if (query.origins().isEmpty()) {
            return Map.of();
        }
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(endingActionsSql(query.version() != null))) {
            bindScope(connection, s, query, 1);
            Map<String, Long> counts = new LinkedHashMap<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (r.getString(1) != null) {
                        counts.put(r.getString(1), r.getLong(2));
                    }
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not count the ending actions of an agent", e);
        }
    }

    @Override
    public Map<String, HealthPortfolioSessions> portfolioSessions(Collection<String> agentIds, LocalDate baselineFrom, LocalDate windowFrom,
                                                                  LocalDate to, Collection<String> interactive, Collection<String> origins) {
        if (agentIds == null || agentIds.isEmpty() || origins == null || origins.isEmpty()) {
            return Map.of();
        }
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(PORTFOLIO_SESSIONS)) {
            Array interactiveArray = connection.createArrayOf("text", (interactive == null ? List.<String>of() : interactive).toArray(new String[0]));
            s.setObject(1, windowFrom);
            s.setArray(2, interactiveArray);
            s.setObject(3, windowFrom);
            s.setObject(4, windowFrom);
            s.setArray(5, interactiveArray);
            s.setObject(6, windowFrom);
            s.setArray(7, connection.createArrayOf("text", agentIds.toArray(new String[0])));
            s.setObject(8, baselineFrom);
            s.setObject(9, to);
            s.setArray(10, connection.createArrayOf("text", origins.toArray(new String[0])));
            Map<String, HealthPortfolioSessions> sessions = new LinkedHashMap<>();
            try (ResultSet r = s.executeQuery()) {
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
    public List<HealthOutcome> findByRefs(String agentId, Collection<String> refs, Instant startedBy, int limit) {
        if (agentId == null || refs == null || refs.isEmpty()) {
            return List.of();
        }
        return query(BY_REFS, "Could not read the health sessions of a reference", (c, s) -> {
            s.setString(1, agentId);
            s.setArray(2, c.createArrayOf("text", new LinkedHashSet<>(refs).toArray(new String[0])));
            s.setLong(3, startedBy == null ? Long.MAX_VALUE : startedBy.toEpochMilli());
            s.setInt(4, Math.max(1, limit));
        });
    }

    @Override
    public List<HealthOutcome> findByUserId(String userId, int limit) {
        return query(BY_USER, "Could not read a user's health outcomes", (c, s) -> {
            s.setString(1, userId);
            s.setInt(2, Math.max(1, limit));
        });
    }

    @Override
    public long deleteByUserId(String userId) {
        return update("DELETE FROM health_outcomes WHERE user_id = ?", "Could not delete a user's health outcomes", (c, s) -> s.setString(1, userId));
    }

    @Override
    public long deleteByConversationId(String conversationId) {
        long deleted = update("DELETE FROM health_outcomes WHERE conversation_id = ?", "Could not delete a conversation's health outcomes",
                (c, s) -> s.setString(1, conversationId));
        update(DELETE_PENDING_OF_CONVERSATION, "Could not delete a conversation's pending health rating mark",
                (c, s) -> s.setString(1, conversationId));
        return deleted;
    }

    @Override
    public void savePendingMarks(Map<String, Instant> marks) {
        if (marks == null || marks.isEmpty()) {
            return;
        }
        batch(SAVE_PENDING, marks.entrySet(), "Could not keep the pending health rating marks", (s, mark) -> {
            s.setString(1, mark.getKey());
            s.setLong(2, mark.getValue().toEpochMilli());
            s.setString(3, UUID.randomUUID().toString());
        });
    }

    /**
     * One transaction: the timeouts, the lock ({@link #LOCK_PENDING}), the delete.
     * The lock wait is at most {@link #TRIM_LOCK_WAIT} and at most {@code budget};
     * with a budget the statements together run at most that long as well
     * ({@code statement_timeout} per statement, each bounded by what is left), so a
     * trim out of time fails — rolled back, nothing removed — and the next trim
     * tries again.
     */
    @Override
    public long trimPendingMarks(int max, Duration budget) {
        long deadline = budget == null ? 0 : System.nanoTime() + Math.max(0, budget.toNanos());
        if (budget != null && remainingMillis(deadline) <= 0) {
            return 0;
        }
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                // Bounded: a trim that cannot get the lock soon fails (the next trim
                // tries again) rather than queueing saves and replay deletes behind it.
                long lockWait = budget == null ? TRIM_LOCK_WAIT.toMillis() : Math.min(TRIM_LOCK_WAIT.toMillis(), remainingMillis(deadline));
                setTimeout(connection, TRIM_LOCK_TIMEOUT, lockWait);
                if (budget != null) {
                    setTimeout(connection, TRIM_STATEMENT_TIMEOUT, remainingMillis(deadline));
                }
                try (Statement lock = connection.createStatement()) {
                    lock.execute(LOCK_PENDING);
                }
                if (budget != null) {
                    // What the lock wait left, for the delete.
                    setTimeout(connection, TRIM_STATEMENT_TIMEOUT, remainingMillis(deadline));
                }
                long removed;
                try (PreparedStatement s = connection.prepareStatement(TRIM_PENDING)) {
                    s.setInt(1, Math.max(0, max));
                    removed = s.executeUpdate();
                }
                connection.commit();
                return removed;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not trim the pending health rating marks", e);
        }
    }

    /**
     * Sets one of the trim transaction's timeouts; a budget already spent (0 left)
     * fails the trim rather than setting 0, which would mean no limit.
     */
    private static void setTimeout(Connection connection, String sql, long millis) throws SQLException {
        if (millis <= 0) {
            throw new SQLException("The trim of the pending health rating marks ran out of time", "57014");
        }
        try (PreparedStatement s = connection.prepareStatement(sql)) {
            s.setString(1, millis + "ms");
            s.execute();
        }
    }

    /**
     * Milliseconds left until {@code deadline} ({@link System#nanoTime}), at least
     * 1 while any remain.
     */
    static long remainingMillis(long deadline) {
        long nanos = deadline - System.nanoTime();
        return nanos <= 0 ? 0 : Math.max(1, nanos / 1_000_000);
    }

    @Override
    public List<PendingMark> pendingMarks(int limit) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(READ_PENDING)) {
            s.setInt(1, Math.max(1, limit));
            List<PendingMark> found = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    found.add(new PendingMark(r.getString(1), Instant.ofEpochMilli(r.getLong(2)), r.getString(3)));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the pending health rating marks", e);
        }
    }

    @Override
    public void deletePendingMarks(Collection<PendingMark> marks) {
        if (marks == null || marks.isEmpty()) {
            return;
        }
        batch(DELETE_PENDING, marks, "Could not remove replayed health rating marks", (s, mark) -> {
            s.setString(1, mark.conversationId());
            s.setString(2, mark.revision());
            s.setLong(3, mark.at().toEpochMilli());
        });
    }

    /** Binds one row of a batch. */
    @FunctionalInterface
    private interface RowBinder<T> {
        void bind(PreparedStatement statement, T row) throws SQLException;
    }

    /** One batch binding each of {@code rows}. */
    private <T> void batch(String sql, Collection<T> rows, String failure, RowBinder<T> binder) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(sql)) {
            for (T row : rows) {
                binder.bind(s, row);
                s.addBatch();
            }
            s.executeBatch();
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    @Override
    public long countByUserId(String userId) {
        return count("SELECT COUNT(*) FROM health_outcomes WHERE user_id = ?", "Could not count a user's health outcomes",
                (c, s) -> s.setString(1, userId));
    }

    @Override
    public long countByConversationId(String conversationId) {
        return count(COUNT_CONVERSATION, "Could not count a conversation's health outcomes", (c, s) -> {
            s.setString(1, conversationId);
            s.setString(2, conversationId);
        });
    }

    private long count(String sql, String failure, Binder binder) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(sql)) {
            binder.bind(connection, s);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? r.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    @Override
    public void forEachConversationEvaluatedSince(Instant since, int limit, Consumer<String> consumer) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(EVALUATED_SINCE)) {
            s.setLong(1, since.toEpochMilli());
            s.setInt(2, Math.max(1, limit));
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    consumer.accept(r.getString(1));
                }
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the conversations of recent health outcomes", e);
        }
    }

    @Override
    public List<String> conversationsAfter(String afterConversationId, int limit) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(CONVERSATIONS_AFTER)) {
            // Every id sorts after the empty string.
            s.setString(1, afterConversationId == null ? "" : afterConversationId);
            s.setInt(2, Math.max(1, limit));
            List<String> found = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    found.add(r.getString(1));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the conversations of stored health outcomes", e);
        }
    }

    @Override
    public Optional<String> orphanScanPosition() {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(READ_SCAN_POSITION)) {
            s.setString(1, ORPHAN_SCAN);
            try (ResultSet r = s.executeQuery()) {
                return r.next() ? Optional.ofNullable(r.getString(1)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the health outcome orphan scan position", e);
        }
    }

    @Override
    public boolean advanceOrphanScanPosition(String expected, String next) {
        if (Objects.equals(expected, next)) {
            return false;
        }
        String failure = "Could not store the health outcome orphan scan position";
        long now = System.currentTimeMillis();
        if (expected == null) {
            return update(START_SCAN_POSITION, failure, (c, s) -> {
                s.setString(1, ORPHAN_SCAN);
                s.setLong(2, now);
                s.setString(3, next);
            }) > 0;
        }
        if (next == null) {
            return update(RESET_SCAN_POSITION, failure, (c, s) -> {
                s.setString(1, ORPHAN_SCAN);
                s.setString(2, expected);
            }) > 0;
        }
        return update(ADVANCE_SCAN_POSITION, failure, (c, s) -> {
            s.setString(1, next);
            s.setLong(2, now);
            s.setString(3, ORPHAN_SCAN);
            s.setString(4, expected);
        }) > 0;
    }

    @Override
    public long deleteOlderThan(LocalDate day) {
        return update("DELETE FROM health_outcomes WHERE day < ?", "Could not delete expired health outcomes", (c, s) -> s.setObject(1, day));
    }

    @Override
    public Optional<HealthFeedCursor> feedCursor() {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(READ_CURSOR)) {
            s.setString(1, WATERMARK);
            s.setString(2, REPLAY);
            Instant watermark = null;
            String afterId = null;
            Instant replayAt = null;
            String replayAfterId = null;
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    if (WATERMARK.equals(r.getString(1))) {
                        watermark = Instant.ofEpochMilli(r.getLong(2));
                        afterId = r.getString(3);
                    } else {
                        replayAt = Instant.ofEpochMilli(r.getLong(2));
                        replayAfterId = r.getString(3);
                    }
                }
            }
            return watermark == null ? Optional.empty() : Optional.of(new HealthFeedCursor(watermark, afterId, replayAt, replayAfterId));
        } catch (SQLException e) {
            throw new HealthStoreException("Could not read the health outcome feed cursor", e);
        }
    }

    /**
     * In one transaction: from none stored, the forward row inserted only where
     * none is; else the forward row locked and both rows compared with the expected
     * cursor; then both written.
     */
    @Override
    public boolean setFeedCursor(HealthFeedCursor expected, HealthFeedCursor cursor) {
        try (Connection connection = connection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                if (expected == null) {
                    try (PreparedStatement s = connection.prepareStatement(START_CURSOR)) {
                        s.setString(1, WATERMARK);
                        s.setLong(2, cursor.watermark().toEpochMilli());
                        s.setString(3, cursor.afterId());
                        if (s.executeUpdate() == 0) {
                            // Another pass stored a cursor first.
                            connection.rollback();
                            return false;
                        }
                    }
                } else {
                    if (!cursorRowIs(connection, LOCK_CURSOR, WATERMARK, expected.watermark(), expected.afterId())
                            || !cursorRowIs(connection, READ_CURSOR_ROW, REPLAY, expected.replayAt(), expected.replayAfterId())) {
                        connection.rollback();
                        return false;
                    }
                    try (PreparedStatement s = connection.prepareStatement(WRITE_CURSOR)) {
                        s.setString(1, WATERMARK);
                        s.setLong(2, cursor.watermark().toEpochMilli());
                        s.setString(3, cursor.afterId());
                        s.executeUpdate();
                    }
                }
                if (cursor.replayAt() == null) {
                    try (PreparedStatement s = connection.prepareStatement(DELETE_CURSOR)) {
                        s.setString(1, REPLAY);
                        s.executeUpdate();
                    }
                } else {
                    try (PreparedStatement s = connection.prepareStatement(WRITE_CURSOR)) {
                        s.setString(1, REPLAY);
                        s.setLong(2, cursor.replayAt().toEpochMilli());
                        s.setString(3, cursor.replayAfterId());
                        s.executeUpdate();
                    }
                }
                connection.commit();
                return true;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new HealthStoreException("Could not store the health outcome feed cursor", e);
        }
    }

    /**
     * Whether the cursor row {@code name} is as expected: absent for an expected
     * {@code null} time, else that time and reference.
     */
    private static boolean cursorRowIs(Connection connection, String sql, String name, Instant at, String ref) throws SQLException {
        try (PreparedStatement s = connection.prepareStatement(sql)) {
            s.setString(1, name);
            try (ResultSet r = s.executeQuery()) {
                if (!r.next()) {
                    return at == null;
                }
                return at != null && r.getLong(1) == at.toEpochMilli() && Objects.equals(r.getString(2), ref);
            }
        }
    }

    @FunctionalInterface
    private interface Binder {
        void bind(Connection connection, PreparedStatement statement) throws SQLException;
    }

    private List<HealthOutcome> query(String sql, String failure, Binder binder) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(sql)) {
            binder.bind(connection, s);
            List<HealthOutcome> found = new ArrayList<>();
            try (ResultSet r = s.executeQuery()) {
                while (r.next()) {
                    found.add(read(r));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    private long update(String sql, String failure, Binder binder) {
        try (Connection connection = connection(); PreparedStatement s = connection.prepareStatement(sql)) {
            binder.bind(connection, s);
            return s.executeUpdate();
        } catch (SQLException e) {
            throw new HealthStoreException(failure, e);
        }
    }

    static HealthOutcome read(ResultSet r) throws SQLException {
        List<String> actions = new ArrayList<>();
        Array array = r.getArray("last_actions");
        if (array != null && array.getArray() instanceof Object[] values) {
            for (Object value : values) {
                if (value != null) {
                    actions.add(String.valueOf(value));
                }
            }
        }
        return new HealthOutcome(r.getString("conversation_id"), r.getInt("session_no"), r.getString("agent_id"), integer(r, "agent_version"),
                r.getString("user_id"), r.getString("origin"), r.getBoolean("engaged"), instant(r, "started_at_ms"), instant(r, "ended_at_ms"),
                r.getInt("turns"), r.getDouble("cost_usd"), r.getInt("failures"), r.getString("outcome"), r.getString("evidence"),
                r.getBoolean("provisional"), r.getObject("day", LocalDate.class), instant(r, "due_at_ms"), integer(r, "first_output_step"), actions,
                instant(r, "evaluated_at_ms"), textArray(r, "refs"));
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

    private static Long millis(Instant instant) {
        return instant == null ? null : instant.toEpochMilli();
    }

    private static Instant instant(ResultSet r, String column) throws SQLException {
        long value = r.getLong(column);
        return r.wasNull() ? null : Instant.ofEpochMilli(value);
    }

    private static Integer integer(ResultSet r, String column) throws SQLException {
        int value = r.getInt(column);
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
}
