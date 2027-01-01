/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.ClaimPlaces;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob.Progress;
import ai.labs.eddi.engine.documents.job.DocumentJob.Stage;
import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreException;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.bson.types.ObjectId;
import org.jboss.logging.Logger;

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
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * PostgreSQL {@link IDocumentJobStore}: one row per job in
 * {@code document_jobs}.
 * <p>
 * The idempotency key is a {@code UNIQUE (owner_key, root_ref, stages,
 * config_hash)} constraint; {@link #create} is one
 * {@code INSERT … ON CONFLICT DO NOTHING RETURNING}, answered with the stored
 * row when the key exists. Every state change is one {@code UPDATE … WHERE}
 * carrying the state it moves from (and, for a runner's writes,
 * {@code claimed_by} and the never-reset claim counter {@code claims}):
 * PostgreSQL re-evaluates the condition on the latest row version after a
 * concurrent update commits, so two claimers never both win. A claim also takes
 * a place among its user's and its team's running jobs, which partial unique
 * indexes give out once ({@link ClaimPlaces}). The schema is created on first
 * use (the datasource bean is inactive on a MongoDB deployment, so nothing
 * touches it at construction).
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresDocumentJobStore implements IDocumentJobStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresDocumentJobStore.class);

    static final String TABLE = "document_jobs";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS document_jobs (
                id VARCHAR(64) PRIMARY KEY,
                owner_scope VARCHAR(16) NOT NULL,
                owner_key TEXT NOT NULL,
                root_ref VARCHAR(255) NOT NULL,
                stages VARCHAR(255) NOT NULL,
                config_hash VARCHAR(128) NOT NULL,
                state VARCHAR(16) NOT NULL,
                acting_user_id TEXT,
                acting_teams TEXT[],
                acting_tenant_id TEXT,
                requested_by TEXT,
                claimed_by TEXT,
                heartbeat_at TIMESTAMPTZ,
                attempts INTEGER NOT NULL DEFAULT 0,
                claims INTEGER NOT NULL DEFAULT 0,
                reopens INTEGER NOT NULL DEFAULT 0,
                windows_done INTEGER NOT NULL DEFAULT 0,
                failed_windows TEXT[],
                pages_done INTEGER NOT NULL DEFAULT 0,
                pages_total INTEGER,
                cost_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                reason TEXT,
                created_at TIMESTAMPTZ NOT NULL,
                updated_at TIMESTAMPTZ NOT NULL,
                user_place TEXT,
                team_place TEXT,
                CONSTRAINT uq_document_jobs_key UNIQUE (owner_key, root_ref, stages, config_hash)
            )
            """;

    private static final String[] CREATE_INDEXES = {
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_state_created ON document_jobs (state, created_at)",
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_running ON document_jobs (heartbeat_at) WHERE state = 'RUNNING'",
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_claimed ON document_jobs (claimed_by) WHERE state = 'RUNNING'",
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_root ON document_jobs (root_ref)",
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_user ON document_jobs (acting_user_id, state)",
            "CREATE INDEX IF NOT EXISTS idx_document_jobs_requester ON document_jobs (requested_by)",
            // One running job at a time has a place (ClaimPlaces).
            "CREATE UNIQUE INDEX IF NOT EXISTS uq_document_jobs_user_place ON document_jobs (user_place) WHERE state = 'RUNNING'",
            "CREATE UNIQUE INDEX IF NOT EXISTS uq_document_jobs_team_place ON document_jobs (team_place) WHERE state = 'RUNNING'"};

    static final String PAGES_TABLE = "document_job_pages";

    private static final String CREATE_PAGES_TABLE = """
            CREATE TABLE IF NOT EXISTS document_job_pages (
                user_id TEXT NOT NULL,
                day DATE NOT NULL,
                pages BIGINT NOT NULL,
                PRIMARY KEY (user_id, day)
            )
            """;

    /**
     * The jobs of an owner scope this release knows: the sweep neither starts nor
     * fails the others, which a later release wrote.
     */
    private static final String KNOWN_SCOPE = Stream.of(OwnerScope.values()).map(scope -> "'" + scope.name() + "'")
            .collect(Collectors.joining(", ", "owner_scope IN ('', ", ")"));

    /** The jobs of a state this release knows. */
    private static final String KNOWN_STATE = Stream.of(State.values()).map(state -> "'" + state.name() + "'")
            .collect(Collectors.joining(", ", "state IN (", ")"));

    private static final String COLUMNS = "id, owner_scope, owner_key, root_ref, stages, config_hash, state, acting_user_id, acting_teams, "
            + "acting_tenant_id, requested_by, claimed_by, heartbeat_at, attempts, windows_done, failed_windows, pages_done, pages_total, "
            + "cost_usd, reason, created_at, updated_at, claims, reopens";

    /**
     * Part of every write that takes a job out of RUNNING. An older instance, in a
     * rolling upgrade or a rollback, moves a job to RUNNING without writing places,
     * so one left on the row would collide with the job that holds it since.
     */
    private static final String NO_PLACES = "user_place = NULL, team_place = NULL, ";

    private static final String ACTIVE = "state IN ('QUEUED', 'RUNNING')";
    private static final String OF_USER = "(acting_user_id = ? OR requested_by = ?)";
    private static final String CLAIM_HELD = "id = ? AND state = 'RUNNING' AND claimed_by = ? AND claims = ?";
    /** The claim is held, or {@link #failStale} ended the job under it. */
    private static final String CLAIM_HELD_OR_FAILED_STALE = "id = ? AND claimed_by = ? AND claims = ? "
            + "AND (state = 'RUNNING' OR (state = 'FAILED' AND reason = ?))";
    private static final String UNIQUE_VIOLATION = "23505";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresDocumentJobStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private void ensureSchema() {
        if (!schemaInitialized) {
            createSchema();
        }
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try (Connection connection = dataSourceInstance.get().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
            statement.execute("ALTER TABLE document_jobs ADD COLUMN IF NOT EXISTS reopens INTEGER NOT NULL DEFAULT 0");
            statement.execute("ALTER TABLE document_jobs ADD COLUMN IF NOT EXISTS user_place TEXT");
            statement.execute("ALTER TABLE document_jobs ADD COLUMN IF NOT EXISTS team_place TEXT");
            for (String index : CREATE_INDEXES) {
                statement.execute(index);
            }
            statement.execute(CREATE_PAGES_TABLE);
            statement.execute("CREATE INDEX IF NOT EXISTS idx_document_job_pages_day ON document_job_pages (day)");
            schemaInitialized = true;
        } catch (SQLException e) {
            // schemaInitialized stays false, so the next call retries the DDL.
            throw new DocumentJobStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    @Override
    public DocumentJob create(DocumentJob job) {
        ensureSchema();
        String sql = "INSERT INTO document_jobs (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (owner_key, root_ref, stages, config_hash) DO NOTHING";
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            for (int attempt = 0; attempt < 3; attempt++) {
                DocumentJob stored = job.withId(new ObjectId().toHexString());
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    bindAll(connection, ps, stored);
                    if (ps.executeUpdate() > 0) {
                        return stored;
                    }
                }
                // Read on the same connection: a second one from the pool could wait on this
                // one.
                try (PreparedStatement ps = connection.prepareStatement(
                        "SELECT " + COLUMNS + " FROM document_jobs WHERE owner_key = ? AND root_ref = ? AND stages = ? AND config_hash = ?")) {
                    bind(ps, job.ownerKey(), job.rootRef(), job.stagesKey(), job.configHash());
                    Optional<DocumentJob> existing = single(ps);
                    if (existing.isPresent()) {
                        return existing.get();
                    }
                }
                // The job with this key was deleted between the insert and the read: try again.
            }
            throw new DocumentJobStoreException("Could not store a document job: its key kept changing");
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not store a document job", e);
        }
    }

    private static void bindAll(Connection connection, PreparedStatement ps, DocumentJob job) throws SQLException {
        Progress p = job.progress();
        ps.setString(1, job.id());
        ps.setString(2, job.ownerScope().name());
        ps.setString(3, job.ownerKey());
        ps.setString(4, job.rootRef());
        ps.setString(5, job.stagesKey());
        ps.setString(6, job.configHash());
        ps.setString(7, job.state().name());
        ps.setString(8, job.actingAs().userId());
        ps.setArray(9, connection.createArrayOf("text", job.actingAs().teams().toArray(new String[0])));
        ps.setString(10, job.actingAs().tenantId());
        ps.setString(11, job.requestedBy());
        ps.setString(12, job.claimedBy());
        ps.setObject(13, timestamp(job.heartbeatAt()));
        ps.setInt(14, job.attempts());
        ps.setInt(15, p.windowsDone());
        ps.setArray(16, connection.createArrayOf("text", p.failedWindows().toArray(new String[0])));
        ps.setInt(17, p.pagesDone());
        setNullableInt(ps, 18, p.pagesTotal());
        ps.setDouble(19, p.costUsd());
        ps.setString(20, job.reason());
        ps.setObject(21, timestamp(job.createdAt()));
        ps.setObject(22, timestamp(job.updatedAt()));
        ps.setInt(23, job.claims());
        ps.setInt(24, job.reopens());
    }

    @Override
    public Optional<DocumentJob> read(String jobId) {
        return queryOne("SELECT " + COLUMNS + " FROM document_jobs WHERE id = ?", jobId);
    }

    @Override
    public Optional<DocumentJob> findByKey(String ownerKey, String rootRef, Collection<Stage> stages, String configHash) {
        return queryOne("SELECT " + COLUMNS + " FROM document_jobs WHERE owner_key = ? AND root_ref = ? AND stages = ? AND config_hash = ?",
                ownerKey, rootRef, DocumentJob.stagesKey(stages), configHash);
    }

    @Override
    public Optional<DocumentJob> reopen(String jobId, ActingAs actingAs, String requestedBy, Instant now, DocumentJob judged) {
        ActingAs acting = actingAs == null ? ActingAs.NOBODY : actingAs;
        ensureSchema();
        String sql = "UPDATE document_jobs SET " + NO_PLACES
                + "state = 'QUEUED', attempts = 0, claimed_by = NULL, heartbeat_at = NULL, reason = NULL, "
                + "acting_user_id = ?, acting_teams = ?, acting_tenant_id = ?, requested_by = ?, windows_done = 0, failed_windows = '{}', "
                + "pages_done = 0, pages_total = NULL, reopens = reopens + 1, updated_at = ? WHERE id = ? AND state IN ('FAILED', 'CANCELLED') "
                + (judged == null ? "" : "AND state = ? AND claims = ? AND reopens = ? AND reason IS NOT DISTINCT FROM ? ") + "RETURNING " + COLUMNS;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, acting.userId());
            ps.setArray(2, connection.createArrayOf("text", acting.teams().toArray(new String[0])));
            ps.setString(3, acting.tenantId());
            ps.setString(4, requestedBy);
            ps.setObject(5, timestamp(now));
            ps.setString(6, jobId);
            if (judged != null) {
                ps.setString(7, judged.state().name());
                ps.setInt(8, judged.claims());
                ps.setInt(9, judged.reopens());
                ps.setString(10, judged.reason());
            }
            return single(ps);
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not re-queue a document job", e);
        }
    }

    @Override
    public Optional<DocumentJob> claim(String jobId, String instanceId, Instant now, int maxPerUser, int maxPerTeam) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            for (int i = 0; i < ClaimPlaces.TRIES; i++) {
                Optional<DocumentJob> job;
                try (PreparedStatement ps = connection
                        .prepareStatement("SELECT " + COLUMNS + " FROM document_jobs WHERE id = ? AND state = 'QUEUED'")) {
                    ps.setString(1, jobId);
                    job = single(ps);
                }
                if (job.isEmpty()) {
                    return Optional.empty();
                }
                Optional<ClaimPlaces> places = ClaimPlaces.free(job.get(), running(connection), maxPerUser, maxPerTeam);
                if (places.isEmpty()) {
                    return Optional.empty();
                }
                try {
                    Optional<DocumentJob> claimed = claim(connection, job.get(), instanceId, now, places.get());
                    if (claimed.isPresent()) {
                        return claimed;
                    }
                } catch (SQLException e) {
                    if (!UNIQUE_VIOLATION.equals(e.getSQLState())) {
                        throw e;
                    }
                }
                // Another claim took the place, or the job changed: look again.
            }
            return Optional.empty();
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not claim a document job", e);
        }
    }

    /** What the running jobs of every node take. */
    private static List<ClaimPlaces.Running> running(Connection connection) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement(
                "SELECT acting_user_id, owner_scope, owner_key, user_place, team_place FROM document_jobs WHERE state = 'RUNNING'");
                ResultSet rs = ps.executeQuery()) {
            List<ClaimPlaces.Running> running = new ArrayList<>();
            while (rs.next()) {
                running.add(new ClaimPlaces.Running(rs.getString(1), rs.getString(2), rs.getString(3),
                        new ClaimPlaces(rs.getString(4), rs.getString(5))));
            }
            return running;
        }
    }

    /** The claimed job; empty when it is no longer what was read. */
    private static Optional<DocumentJob> claim(Connection connection, DocumentJob job, String instanceId, Instant now, ClaimPlaces places)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("UPDATE document_jobs SET state = 'RUNNING', claimed_by = ?, heartbeat_at = ?, "
                + "updated_at = ?, reason = NULL, attempts = attempts + 1, claims = claims + 1, user_place = ?, team_place = ? "
                + "WHERE id = ? AND state = 'QUEUED' AND acting_user_id IS NOT DISTINCT FROM ? AND owner_key = ? RETURNING " + COLUMNS)) {
            ps.setString(1, instanceId);
            ps.setObject(2, timestamp(now));
            ps.setObject(3, timestamp(now));
            ps.setString(4, places.user());
            ps.setString(5, places.team());
            ps.setString(6, job.id());
            ps.setString(7, job.actingAs().userId());
            ps.setString(8, job.ownerKey());
            return single(ps);
        }
    }

    @Override
    public boolean heartbeat(String jobId, String instanceId, int claim, Progress progress, Instant now) {
        Progress p = progress == null ? Progress.NONE : progress;
        ensureSchema();
        String sql = "UPDATE document_jobs SET windows_done = ?, failed_windows = ?, pages_done = ?, pages_total = ?, cost_usd = ?, "
                + "heartbeat_at = ?, updated_at = ? WHERE " + CLAIM_HELD;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            int i = bindProgress(connection, ps, p, 1);
            ps.setObject(i++, timestamp(now));
            ps.setObject(i++, timestamp(now));
            bindClaim(ps, i, jobId, instanceId, claim);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not record a document job's heartbeat", e);
        }
    }

    @Override
    public boolean finish(String jobId, String instanceId, int claim, State terminal, Progress progress, String reason) {
        if (terminal != State.READY && terminal != State.PARTIAL && terminal != State.FAILED) {
            throw new IllegalArgumentException("A job finishes READY, PARTIAL or FAILED, not " + terminal);
        }
        Progress p = progress == null ? Progress.NONE : progress;
        ensureSchema();
        String sql = "UPDATE document_jobs SET " + NO_PLACES
                + "state = ?, windows_done = ?, failed_windows = ?, pages_done = ?, pages_total = ?, cost_usd = ?, "
                + "reason = ?, updated_at = ? WHERE " + CLAIM_HELD_OR_FAILED_STALE;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, terminal.name());
            int i = bindProgress(connection, ps, p, 2);
            ps.setString(i++, reason);
            ps.setObject(i++, timestamp(Instant.now()));
            bindClaim(ps, i, jobId, instanceId, claim);
            ps.setString(i + 3, DocumentJob.REASON_ATTEMPTS_EXHAUSTED);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not finish a document job", e);
        }
    }

    @Override
    public boolean cancel(String jobId, String reason) {
        return update("UPDATE document_jobs SET " + NO_PLACES + "state = 'CANCELLED', reason = ?, updated_at = ? WHERE id = ? AND " + ACTIVE, reason,
                now(),
                jobId) > 0;
    }

    @Override
    public boolean cancelQueued(String jobId, Instant updatedAt, String reason) {
        return update(
                "UPDATE document_jobs SET " + NO_PLACES
                        + "state = 'CANCELLED', reason = ?, updated_at = ? WHERE id = ? AND state = 'QUEUED' AND date_trunc('milliseconds', updated_at) = ?",
                reason, now(), jobId, timestamp(updatedAt)) > 0;
    }

    @Override
    public boolean cancelClaimed(String jobId, String instanceId, int claim, String reason) {
        ensureSchema();
        String sql = "UPDATE document_jobs SET " + NO_PLACES + "state = 'CANCELLED', reason = ?, updated_at = ? WHERE " + CLAIM_HELD;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, reason);
            ps.setObject(2, now());
            bindClaim(ps, 3, jobId, instanceId, claim);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not cancel a document job", e);
        }
    }

    @Override
    public int requeueStale(Instant staleBefore, int maxAttempts) {
        return update("UPDATE document_jobs SET " + NO_PLACES + "state = 'QUEUED', claimed_by = NULL, reason = ?, updated_at = ? "
                + "WHERE state = 'RUNNING' AND " + KNOWN_SCOPE + " AND heartbeat_at < ? AND attempts < ?", DocumentJob.REASON_INTERRUPTED, now(),
                timestamp(staleBefore),
                maxAttempts);
    }

    @Override
    public int failStale(Instant staleBefore, int maxAttempts) {
        return update("UPDATE document_jobs SET " + NO_PLACES + "state = 'FAILED', reason = ?, updated_at = ? "
                + "WHERE state = 'RUNNING' AND " + KNOWN_SCOPE + " AND heartbeat_at < ? AND attempts >= ?", DocumentJob.REASON_ATTEMPTS_EXHAUSTED,
                now(),
                timestamp(staleBefore), maxAttempts);
    }

    @Override
    public List<DocumentJob> queuedRoundRobin(int limit) {
        if (limit <= 0) {
            return List.of();
        }
        List<DocumentJob> oldestFirst = queryReadable(
                "SELECT " + COLUMNS + " FROM document_jobs WHERE state = 'QUEUED' AND " + KNOWN_SCOPE + " ORDER BY created_at, id LIMIT ?",
                QUEUE_SCAN);
        return IDocumentJobStore.roundRobin(oldestFirst, limit);
    }

    @Override
    public int cancelByRoot(String rootRef) {
        return update("UPDATE document_jobs SET " + NO_PLACES + "state = 'CANCELLED', reason = ?, updated_at = ? WHERE root_ref = ? AND " + ACTIVE,
                DocumentJob.REASON_ROOT_DELETED, now(), rootRef);
    }

    @Override
    public long deleteByRoot(String rootRef) {
        return update("DELETE FROM document_jobs WHERE root_ref = ?", rootRef);
    }

    @Override
    public long deleteReadableByRoot(String rootRef) {
        return update("DELETE FROM document_jobs WHERE root_ref = ? AND " + KNOWN_SCOPE + " AND " + KNOWN_STATE, rootRef);
    }

    @Override
    public int cancelByUser(String userId) {
        if (userId == null) {
            return 0;
        }
        return update("UPDATE document_jobs SET " + NO_PLACES + "state = 'CANCELLED', reason = ?, updated_at = ? WHERE " + OF_USER + " AND " + ACTIVE,
                DocumentJob.REASON_USER_ERASED, now(), userId, userId);
    }

    @Override
    public long deleteByUser(String userId) {
        if (userId == null) {
            return 0L;
        }
        return update("DELETE FROM document_jobs WHERE " + OF_USER, userId, userId)
                + (long) update("DELETE FROM document_job_pages WHERE user_id = ?", userId);
    }

    @Override
    public int rekeyOwner(String rootRef, String newOwnerKey, OwnerScope newScope) {
        OwnerScope scope = newScope == null ? OwnerScope.CONVERSATION : newScope;
        ensureSchema();
        Map<String, String> observed = new LinkedHashMap<>();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            try (PreparedStatement ps = connection
                    .prepareStatement("SELECT id, owner_key FROM document_jobs WHERE root_ref = ? AND owner_key <> ?")) {
                ps.setString(1, rootRef);
                ps.setString(2, newOwnerKey);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        observed.put(rs.getString(1), rs.getString(2));
                    }
                }
            }
            int moved = 0;
            for (Map.Entry<String, String> entry : observed.entrySet()) {
                // Only move the job if it still has the owner this read saw: a concurrent owner
                // change must not be undone.
                if (rekeyJob(connection, entry.getKey(), entry.getValue(), newOwnerKey, scope)) {
                    moved++;
                }
            }
            return moved;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not move the document jobs of a root to its new owner", e);
        }
    }

    @Override
    public boolean rekeyJob(String jobId, String expectedOwnerKey, String newOwnerKey, OwnerScope newScope) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            return rekeyJob(connection, jobId, expectedOwnerKey, newOwnerKey, newScope);
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not move a document job to its root's owner", e);
        }
    }

    private static boolean rekeyJob(Connection connection, String jobId, String expectedOwnerKey, String newOwnerKey, OwnerScope newScope)
            throws SQLException {
        // The place in a team is the earlier owner's.
        try (PreparedStatement ps = connection.prepareStatement(
                "UPDATE document_jobs SET owner_key = ?, owner_scope = ?, updated_at = ?, team_place = NULL WHERE id = ? AND owner_key = ?")) {
            ps.setString(1, newOwnerKey);
            ps.setString(2, newScope.name());
            ps.setObject(3, now());
            ps.setString(4, jobId);
            ps.setString(5, expectedOwnerKey);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            if (!UNIQUE_VIOLATION.equals(e.getSQLState())) {
                throw e;
            }
        }
        // The new owner already has this work queued or done: that job covers it.
        try (PreparedStatement delete = connection.prepareStatement("DELETE FROM document_jobs WHERE id = ? AND owner_key = ?")) {
            delete.setString(1, jobId);
            delete.setString(2, expectedOwnerKey);
            delete.executeUpdate();
            return false;
        }
    }

    @Override
    public JobPage page(String afterJobIdOrNull, int limit) {
        if (limit <= 0) {
            return new JobPage(List.of(), null);
        }
        ensureSchema();
        List<DocumentJob> found = new ArrayList<>();
        int rows = 0;
        String last = null;
        String after = afterJobIdOrNull == null ? "" : " WHERE id > ?";
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement ps = connection
                        .prepareStatement("SELECT " + COLUMNS + " FROM document_jobs" + after + " ORDER BY id LIMIT ?")) {
            if (afterJobIdOrNull == null) {
                bind(ps, limit);
            } else {
                bind(ps, afterJobIdOrNull, limit);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    rows++;
                    last = rs.getString("id");
                    addReadable(found, rs);
                }
            }
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not read document jobs", e);
        }
        return new JobPage(found, rows < limit ? null : last);
    }

    @Override
    public List<DocumentJob> findByRoot(String rootRef, int max) {
        if (max <= 0) {
            return List.of();
        }
        return queryReadable("SELECT " + COLUMNS + " FROM document_jobs WHERE root_ref = ? ORDER BY created_at DESC, id DESC LIMIT ?", rootRef, max);
    }

    @Override
    public List<DocumentJob> findByRootWithout(String rootRef, Set<Stage> excluded, int max) {
        if (max <= 0) {
            return List.of();
        }
        // The stages are stored as their names joined; no name is part of another, and
        // a
        // name is an enum constant, never input.
        String without = excluded.stream().map(stage -> " AND stages NOT LIKE '%" + stage.name() + "%'").collect(Collectors.joining());
        return queryReadable("SELECT " + COLUMNS + " FROM document_jobs WHERE root_ref = ?" + without + " ORDER BY created_at DESC, id DESC LIMIT ?",
                rootRef, max);
    }

    @Override
    public List<DocumentJob> findByUser(String userId, int max) {
        if (userId == null || max <= 0) {
            return List.of();
        }
        return query("SELECT " + COLUMNS + " FROM document_jobs WHERE " + OF_USER + " ORDER BY created_at DESC, id DESC LIMIT ?", userId,
                userId, max);
    }

    @Override
    public long count(State state) {
        return count("SELECT COUNT(*) FROM document_jobs WHERE state = ?", state.name());
    }

    @Override
    public long countRunningOn(String instanceId) {
        return count("SELECT COUNT(*) FROM document_jobs WHERE state = 'RUNNING' AND claimed_by = ?", instanceId);
    }

    @Override
    public long countForUser(String userId, State state) {
        return userId == null ? 0L : count("SELECT COUNT(*) FROM document_jobs WHERE acting_user_id = ? AND state = ?", userId, state.name());
    }

    @Override
    public long countWaitingPlaces(String userId, String exceptRoot) {
        if (userId == null) {
            return 0L;
        }
        String summary = "stages LIKE '%" + Stage.SUMMARY.name() + "%'";
        return count("SELECT COUNT(*) FILTER (WHERE " + summary + ") + COUNT(DISTINCT root_ref) FILTER (WHERE NOT (" + summary
                + ") AND root_ref IS DISTINCT FROM CAST(? AS TEXT)) FROM document_jobs WHERE acting_user_id = ? AND state = 'QUEUED'", exceptRoot,
                userId);
    }

    @Override
    public long countForTeam(String teamOwnerKey, State state) {
        return teamOwnerKey == null
                ? 0L
                : count("SELECT COUNT(*) FROM document_jobs WHERE owner_key = ? AND owner_scope = 'TEAM' AND state = ?", teamOwnerKey,
                        state.name());
    }

    // --- WP-4.3b ---

    @Override
    public boolean postpone(String jobId, String instanceId, int claim, Progress progress, boolean countsAsAttempt,
                            String reason) {
        Progress p = progress == null ? Progress.NONE : progress;
        ensureSchema();
        String sql = "UPDATE document_jobs SET " + NO_PLACES
                + "state = 'QUEUED', claimed_by = NULL, windows_done = ?, failed_windows = ?, pages_done = ?, "
                + "pages_total = ?, cost_usd = ?, reason = ?, updated_at = ?" + (countsAsAttempt ? "" : ", attempts = GREATEST(attempts - 1, 0)")
                + " WHERE " + CLAIM_HELD_OR_FAILED_STALE;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            int i = bindProgress(connection, ps, p, 1);
            ps.setString(i++, reason);
            ps.setObject(i++, now());
            bindClaim(ps, i, jobId, instanceId, claim);
            ps.setString(i + 3, DocumentJob.REASON_ATTEMPTS_EXHAUSTED);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not put a document job back in the queue", e);
        }
    }

    @Override
    public boolean chargePages(String userId, LocalDate day, int pages, long limit) {
        if (userId == null || day == null || pages <= 0) {
            return true;
        }
        ensureSchema();
        String sql = "INSERT INTO document_job_pages (user_id, day, pages) VALUES (?, ?, ?) ON CONFLICT (user_id, day) "
                + "DO UPDATE SET pages = document_job_pages.pages + EXCLUDED.pages WHERE document_job_pages.pages < ?";
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, userId);
            ps.setObject(2, day);
            ps.setLong(3, pages);
            ps.setLong(4, limit);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not count a user's document pages", e);
        }
    }

    @Override
    public void refundPages(String userId, LocalDate day, int pages) {
        if (userId == null || day == null || pages <= 0) {
            return;
        }
        // Plain UPDATE, never an insert: a row an erasure deleted stays deleted.
        update("UPDATE document_job_pages SET pages = pages - ? WHERE user_id = ? AND day = ?", (long) pages, userId, day);
        update("DELETE FROM document_job_pages WHERE user_id = ? AND day = ? AND pages <= 0", userId, day);
    }

    @Override
    public long pagesCharged(String userId, LocalDate day) {
        if (userId == null || day == null) {
            return 0L;
        }
        return count("SELECT COALESCE(SUM(pages), 0) FROM document_job_pages WHERE user_id = ? AND day = ?", userId, day);
    }

    @Override
    public long prunePageCounts(LocalDate before) {
        return before == null ? 0L : update("DELETE FROM document_job_pages WHERE day < ?", before);
    }

    @Override
    public Map<LocalDate, Long> pageCountsOfUser(String userId) {
        if (userId == null) {
            return Map.of();
        }
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement ps = connection.prepareStatement("SELECT day, pages FROM document_job_pages WHERE user_id = ? ORDER BY day")) {
            ps.setString(1, userId);
            Map<LocalDate, Long> counts = new LinkedHashMap<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    counts.put(rs.getObject(1, LocalDate.class), rs.getLong(2));
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not read a user's document page counts", e);
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int bindProgress(Connection connection, PreparedStatement ps, Progress p, int from) throws SQLException {
        int i = from;
        ps.setInt(i++, p.windowsDone());
        ps.setArray(i++, connection.createArrayOf("text", p.failedWindows().toArray(new String[0])));
        ps.setInt(i++, p.pagesDone());
        setNullableInt(ps, i++, p.pagesTotal());
        ps.setDouble(i++, p.costUsd());
        return i;
    }

    private static void bindClaim(PreparedStatement ps, int from, String jobId, String instanceId, int claim) throws SQLException {
        ps.setString(from, jobId);
        ps.setString(from + 1, instanceId);
        ps.setInt(from + 2, claim);
    }

    private int update(String sql, Object... params) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, params);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not update document jobs", e);
        }
    }

    private long count(String sql, Object... params) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, params);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not count document jobs", e);
        }
    }

    private Optional<DocumentJob> queryOne(String sql, Object... params) {
        List<DocumentJob> found = query(sql, params);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    /** Takes one row into the result. */
    private interface RowReader {
        void add(List<DocumentJob> jobs, ResultSet rs) throws SQLException;
    }

    /** Adds the job, or passes over one this release cannot read. */
    private static void addReadable(List<DocumentJob> jobs, ResultSet rs) throws SQLException {
        try {
            jobs.add(fromRow(rs));
        } catch (RuntimeException e) {
            LOGGER.debugf("Document job %s is left out: this release cannot read it (%s)", rs.getString("id"), e.getClass().getSimpleName());
        }
    }

    /** As {@link #query}, without the jobs this release cannot read. */
    private List<DocumentJob> queryReadable(String sql, Object... params) {
        return query(PostgresDocumentJobStore::addReadable, sql, params);
    }

    private List<DocumentJob> query(String sql, Object... params) {
        return query((found, rs) -> found.add(fromRow(rs)), sql, params);
    }

    private List<DocumentJob> query(RowReader reader, String sql, Object... params) {
        ensureSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement ps = connection.prepareStatement(sql)) {
            bind(ps, params);
            List<DocumentJob> found = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    reader.add(found, rs);
                }
            }
            return found;
        } catch (SQLException e) {
            throw new DocumentJobStoreException("Could not read document jobs", e);
        }
    }

    private static Optional<DocumentJob> single(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(fromRow(rs)) : Optional.empty();
        }
    }

    private static void bind(PreparedStatement ps, Object... params) throws SQLException {
        for (int i = 0; i < params.length; i++) {
            Object param = params[i];
            if (param instanceof Integer number) {
                ps.setInt(i + 1, number);
            } else if (param == null) {
                ps.setNull(i + 1, Types.VARCHAR);
            } else {
                ps.setObject(i + 1, param);
            }
        }
    }

    private static DocumentJob fromRow(ResultSet rs) throws SQLException {
        Progress progress = new Progress(rs.getInt("windows_done"), strings(rs.getArray("failed_windows")), rs.getInt("pages_done"),
                nullableInt(rs, "pages_total"), rs.getDouble("cost_usd"));
        return new DocumentJob(rs.getString("id"), OwnerScope.fromStored(rs.getString("owner_scope")), rs.getString("owner_key"),
                rs.getString("root_ref"), DocumentJob.parseStages(rs.getString("stages")), rs.getString("config_hash"),
                State.valueOf(rs.getString("state")),
                new ActingAs(rs.getString("acting_user_id"), strings(rs.getArray("acting_teams")), rs.getString("acting_tenant_id")),
                rs.getString("requested_by"), rs.getString("claimed_by"), instant(rs, "heartbeat_at"), rs.getInt("attempts"), rs.getInt("claims"),
                rs.getInt("reopens"), progress,
                rs.getString("reason"), instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static List<String> strings(Array array) throws SQLException {
        if (array == null) {
            return List.of();
        }
        return Arrays.asList((String[]) array.getArray());
    }

    private static Integer nullableInt(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }

    private static void setNullableInt(PreparedStatement ps, int index, Integer value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.INTEGER);
        } else {
            ps.setInt(index, value);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        // DocumentJob keeps its times at millisecond precision (as MongoDB stores
        // them),
        // so every time written here is truncated the same way: what the column holds
        // then equals what a read returns, and an exact compare such as cancelQueued's
        // matches the updatedAt the caller read.
        return instant == null ? null : OffsetDateTime.ofInstant(instant.truncatedTo(ChronoUnit.MILLIS), ZoneOffset.UTC);
    }

    private static OffsetDateTime now() {
        return timestamp(Instant.now());
    }
}
