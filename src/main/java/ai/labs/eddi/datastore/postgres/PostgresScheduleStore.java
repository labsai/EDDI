/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.alerts.AlertSchedules;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointSchedules;
import ai.labs.eddi.engine.documents.job.DocumentJobSchedules;
import ai.labs.eddi.engine.documents.library.DocumentLibrarySchedules;
import ai.labs.eddi.engine.health.HealthSchedules;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.hitl.oversight.autonomy.HitlAutonomySchedules;
import ai.labs.eddi.engine.runtime.internal.TeamCadenceService;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.engine.schedule.ScheduleOwnerScope;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration;
import ai.labs.eddi.engine.schedule.model.ScheduleConfiguration.FireStatus;
import ai.labs.eddi.engine.schedule.model.ScheduleFireLog;
import ai.labs.eddi.engine.schedule.model.ScheduleTiming;
import ai.labs.eddi.engine.security.TurnOrigin;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL implementation of {@link IScheduleStore}.
 * <p>
 * Uses a conditional {@code UPDATE} for atomic CAS claiming, so exactly one
 * instance owns a schedule per claim. That is <em>not</em> exactly-once
 * delivery — see {@link IScheduleStore}: an expired lease may be stolen while
 * the original, wedged fire can still commit, so fire targets must be
 * idempotent.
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
public class PostgresScheduleStore implements IScheduleStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresScheduleStore.class);
    private static final ObjectMapper TEAMS_MAPPER = new ObjectMapper();

    private static final String CREATE_SCHEDULES_TABLE = """
            CREATE TABLE IF NOT EXISTS eddi_schedules (
                id VARCHAR(64) PRIMARY KEY,
                name TEXT,
                agent_id VARCHAR(255),
                agent_version INTEGER,
                environment VARCHAR(64),
                tenant_id VARCHAR(255),
                user_id VARCHAR(255),
                trigger_type VARCHAR(64),
                cron_expression VARCHAR(128),
                heartbeat_interval_seconds BIGINT,
                one_time_at VARCHAR(64),
                time_zone VARCHAR(64),
                message TEXT,
                conversation_strategy VARCHAR(64),
                persistent_conversation_id VARCHAR(255),
                max_cost_per_fire DOUBLE PRECISION,
                allow_self_scheduling BOOLEAN NOT NULL DEFAULT false,
                created_by VARCHAR(255),
                enabled BOOLEAN NOT NULL DEFAULT false,
                next_fire BIGINT,
                last_fired BIGINT,
                fire_status VARCHAR(32) NOT NULL DEFAULT 'PENDING',
                claimed_by VARCHAR(128),
                claimed_at BIGINT,
                fire_id VARCHAR(255),
                fail_count INTEGER NOT NULL DEFAULT 0,
                next_retry_at BIGINT,
                metadata JSONB,
                created_at BIGINT,
                updated_at BIGINT
            )
            """;

    /**
     * Adds the {@code metadata} column to schedule tables created before it
     * existed. Mongo persists the full document, so HITL timeout metadata
     * (hitlType/policy/surface/conversationId) has always survived there; this
     * keeps Postgres at parity — without it the HITL timeout fast-path never
     * triggers and the manual-fire security guard cannot recognize the schedule.
     */
    private static final String ADD_METADATA_COLUMN = "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS metadata JSONB";

    /**
     * Adds the {@code user_id} column to schedule tables created before it existed.
     * Mongo persists the whole document, so {@code userId} has always been stored
     * there; Postgres never had the column at all. The portable
     * {@code deleteSchedulesByUserId} scan therefore compared against a column that
     * did not exist, matched nothing, and reported a successful GDPR erasure while
     * the user's schedules kept firing. Without this upgrade an existing deployment
     * stays in that state.
     */
    private static final String ADD_USER_ID_COLUMN = "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS user_id VARCHAR(255)";

    /**
     * Adds the eight {@link ScheduleConfiguration} fields that never had a column
     * here at all, so a schedule created on PostgreSQL read back with them null.
     * Mongo serializes the whole document and has always kept them, which is why
     * the loss only ever showed up on a PostgreSQL deployment:
     * <ul>
     * <li>{@code message} — the text a CRON schedule sends to the agent. Null meant
     * the fire ran with no input at all (only HEARTBEAT has a default).</li>
     * <li>{@code time_zone} — dropping it silently re-evaluated every cron against
     * {@code eddi.schedule.default-timezone}, so a 09:00 Europe/Vienna job fired at
     * the wrong hour.</li>
     * <li>{@code environment} — {@code resolveEnvironment(null)} falls back to
     * production, so a schedule created against {@code test} fired against
     * production.</li>
     * <li>{@code persistent_conversation_id} — without it
     * {@code conversationStrategy=persistent} (the default for every HEARTBEAT)
     * could never work: each fire started a brand-new conversation.</li>
     * <li>{@code one_time_at}, {@code agent_version}, {@code created_by},
     * {@code allow_self_scheduling} — the remaining persisted fields.</li>
     * </ul>
     * Each statement is a separate idempotent {@code ADD COLUMN IF NOT EXISTS}, the
     * same upgrade pattern as {@link #ADD_METADATA_COLUMN} and
     * {@link #ADD_USER_ID_COLUMN}, so existing installs pick them up on the next
     * start. Values for rows written before the upgrade stay null — there is
     * nothing to backfill from. The array also carries the later
     * {@code disabled_reason}, {@code creator_teams} and {@code creator_admin}
     * columns.
     */
    private static final String[] ADD_PAYLOAD_COLUMNS = {
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS agent_version INTEGER",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS environment VARCHAR(64)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS one_time_at VARCHAR(64)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS time_zone VARCHAR(64)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS message TEXT",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS persistent_conversation_id VARCHAR(255)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS allow_self_scheduling BOOLEAN NOT NULL DEFAULT false",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS created_by VARCHAR(255)",
            // Why the system disabled a schedule (undeploy vs access revoked), and the
            // creator's access snapshot a fire re-checks USE against.
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS disabled_reason VARCHAR(64)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS creator_teams TEXT",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS creator_admin BOOLEAN NOT NULL DEFAULT false",
            // The conversation the first attempt of an occurrence started
            // (conversationStrategy=new), so its retries continue it. NULL on older rows
            // means "none" — see IScheduleStore#recordOccurrenceConversation.
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS occurrence_run_id VARCHAR(512)",
            "ALTER TABLE eddi_schedules ADD COLUMN IF NOT EXISTS occurrence_conversation_id VARCHAR(255)"};

    /**
     * Bulk delete by user, overriding the portable scan-and-delete default.
     * <p>
     * The default in {@link IScheduleStore} reads every schedule and filters in
     * Java, which is bounded by {@code ERASURE_SCAN_LIMIT}; a deployment with more
     * schedules than that would erase only part of the user's data. A single
     * indexed DELETE has no such ceiling and is what an erasure needs.
     *
     * @param userId
     *            the user whose schedules to erase
     * @return number of schedules deleted
     */
    @Override
    public int deleteSchedulesByUserId(String userId) throws IResourceStore.ResourceStoreException {
        if (userId == null || userId.isBlank()) {
            return 0;
        }
        // Every other public operation here initialises the schema first. An erasure
        // must too: if it is the first call after a cold start the table (or the
        // user_id column) may not exist yet, and an erasure that fails with a SQL
        // error is a compliance incident, not a retry.
        ensureSchema();
        // The fire logs go with them, in the same transaction: each carries a
        // conversationId of the user being erased, and once the schedule row is gone
        // nothing can find them again.
        int deleted = deleteWithCascade("user_id", userId, null, "Failed to delete schedules by userId");
        if (deleted > 0) {
            LOGGER.infof("GDPR erasure: deleted %d schedule(s)", deleted);
        }
        return deleted;
    }

    private static final String CREATE_FIRE_LOGS_TABLE = """
            CREATE TABLE IF NOT EXISTS eddi_schedule_fire_logs (
                id VARCHAR(255) PRIMARY KEY,
                schedule_id VARCHAR(64) NOT NULL,
                fire_id VARCHAR(255),
                fire_time BIGINT,
                started_at BIGINT,
                completed_at BIGINT,
                status VARCHAR(32),
                instance_id VARCHAR(128),
                conversation_id VARCHAR(255),
                error_message TEXT,
                attempt_number INTEGER NOT NULL DEFAULT 1,
                cost DOUBLE PRECISION
            )
            """;

    /**
     * Every statement is {@code IF NOT EXISTS} or {@code IF EXISTS}, so this
     * doubles as the idempotent schema upgrade for indexes added later —
     * {@code idx_fire_logs_started_at} is one such addition. It backs the retention
     * sweep ({@code deleteFireLogsOlderThan}), which filters on {@code started_at}
     * alone: neither compound fire-log index can serve that, because PostgreSQL
     * cannot use a compound index without its leading column, so the hourly prune
     * was a full scan of exactly the table it exists to keep bounded.
     * <p>
     * {@code name} is looked up by equality only, and a caller chooses it: a B-tree
     * entry is capped near 2.7 KB after compression, so a long, poorly compressible
     * name failed {@code createSchedule} on the old B-tree index, which is dropped
     * here and replaced by a hash index that holds a hash of the value.
     */
    private static final String CREATE_INDEXES = """
            CREATE INDEX IF NOT EXISTS idx_schedules_due ON eddi_schedules (enabled, next_fire, fire_status);
            CREATE INDEX IF NOT EXISTS idx_schedules_due_live ON eddi_schedules (next_fire, id) WHERE enabled = true AND fire_status <> 'DEAD_LETTERED';
            CREATE INDEX IF NOT EXISTS idx_schedules_agent ON eddi_schedules (agent_id);
            CREATE INDEX IF NOT EXISTS idx_schedules_tenant ON eddi_schedules (tenant_id);
            CREATE INDEX IF NOT EXISTS idx_schedules_user ON eddi_schedules (user_id);
            DROP INDEX IF EXISTS idx_schedules_name;
            CREATE INDEX IF NOT EXISTS idx_schedules_name_hash ON eddi_schedules USING HASH (name);
            CREATE INDEX IF NOT EXISTS idx_fire_logs_schedule ON eddi_schedule_fire_logs (schedule_id, started_at DESC);
            CREATE INDEX IF NOT EXISTS idx_fire_logs_status ON eddi_schedule_fire_logs (status, started_at DESC);
            CREATE INDEX IF NOT EXISTS idx_fire_logs_started_at ON eddi_schedule_fire_logs (started_at);
            """;

    /** The columns of {@code eddi_schedules} added after its first release. */
    private static final List<String> SCHEDULE_COLUMNS = scheduleColumns();

    private static List<String> scheduleColumns() {
        List<String> statements = new ArrayList<>(List.of(ADD_METADATA_COLUMN, ADD_USER_ID_COLUMN));
        statements.addAll(List.of(ADD_PAYLOAD_COLUMNS));
        return List.copyOf(PostgresSchema.addedColumns(statements.toArray(String[]::new)));
    }

    private final Instance<DataSource> dataSourceInstance;
    private final IJsonSerialization jsonSerialization;
    /**
     * Max schedules claimed per poll cycle — see MongoScheduleStore for parity
     * notes.
     */
    private final int pollBatchSize;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresScheduleStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization,
            @ConfigProperty(name = "eddi.schedule.poll-batch-size", defaultValue = "100") int pollBatchSize) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.jsonSerialization = jsonSerialization;
        this.pollBatchSize = pollBatchSize > 0 ? pollBatchSize : 100;
    }

    /**
     * Adding {@code user_id} to an existing table leaves every schedule created
     * before the upgrade with a NULL value, and nothing in the row can tell us who
     * owned it — the identity was simply never recorded. Those rows therefore
     * cannot be erased by user, and silently doing nothing about them is exactly
     * the failure mode this column was added to end. There is no data to backfill
     * from, so the honest response is to make the residue visible and let an
     * operator decide (attribute them, or delete them wholesale).
     */
    /**
     * The metadata markers of the deployment's own maintenance schedules. They
     * belong to no user by design, and only the server can set the markers (a
     * client schedule claiming one is refused by {@code RestScheduleStore}). A new
     * ownerless system schedule adds its marker here.
     */
    static final List<String> SYSTEM_SCHEDULE_MARKERS = List.of(AlertSchedules.METADATA_TYPE_KEY, HitlAutonomySchedules.METADATA_TYPE_KEY,
            HealthSchedules.METADATA_TYPE_KEY, DocumentJobSchedules.METADATA_TYPE_KEY, DocumentLibrarySchedules.METADATA_TYPE_KEY,
            AuditCheckpointSchedules.METADATA_TYPE_KEY);

    /**
     * Schedules without an owner, less the deployment's own maintenance schedules
     * ({@link #SYSTEM_SCHEDULE_MARKERS}): counting them warned on every restart of
     * every deployment about rows nobody has to attribute, and told the operator to
     * delete them.
     */
    static final String UNATTRIBUTABLE_SCHEDULES_QUERY = "SELECT COUNT(*) FROM eddi_schedules WHERE user_id IS NULL"
            + " AND (metadata IS NULL OR (" + SYSTEM_SCHEDULE_MARKERS.stream().map(marker -> "metadata->>'" + marker + "' IS NULL")
                    .collect(Collectors.joining(" AND "))
            + "))";

    private static void warnAboutUnattributableSchedules(Statement stmt) {
        // Purely diagnostic: schema initialisation must never fail because a count
        // could not be taken. (A real driver never returns a null ResultSet from
        // executeQuery, but this runs on the startup path, so it stays defensive.)
        try (var rs = stmt.executeQuery(UNATTRIBUTABLE_SCHEDULES_QUERY)) {
            if (rs != null && rs.next()) {
                long legacy = rs.getLong(1);
                if (legacy > 0) {
                    LOGGER.warnf("%d schedule(s) predate the user_id column and carry no owner. They cannot be removed by "
                            + "a GDPR erasure request; attribute or delete them manually.", legacy);
                }
            }
        } catch (SQLException | RuntimeException e) {
            LOGGER.warnf("Could not count unattributable schedules: %s", e.getMessage());
        }
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            // A runtime role that may read and write the provisioned tables but not run
            // DDL keeps working, as it did before the schema step was shared: the step's
            // failure is fatal only when a table or a column the statements need is
            // missing.
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), "PostgresScheduleStore", Map.of("eddi_schedules", SCHEDULE_COLUMNS,
                    "eddi_schedule_fire_logs", List.of()), stmt -> {
                        stmt.execute(CREATE_SCHEDULES_TABLE);
                        // the name is whatever the caller chose; a 600-character one answered 500 here
                        // and 201 on MongoDB
                        PostgresSchema.widenToText(stmt, "eddi_schedules", "name");
                        stmt.execute(ADD_METADATA_COLUMN); // idempotent upgrade for pre-existing tables
                        stmt.execute(ADD_USER_ID_COLUMN); // idempotent upgrade for pre-existing tables (GDPR erasure)
                        for (String addColumn : ADD_PAYLOAD_COLUMNS) {
                            stmt.execute(addColumn); // idempotent upgrade for pre-existing tables (schedule payload)
                        }
                        warnAboutUnattributableSchedules(stmt);
                        stmt.execute(CREATE_FIRE_LOGS_TABLE);
                        for (String idx : CREATE_INDEXES.split(";")) {
                            String trimmed = idx.trim();
                            if (!trimmed.isEmpty()) {
                                stmt.execute(trimmed);
                            }
                        }
                    });
            schemaInitialized = true;
            LOGGER.info("PostgresScheduleStore schema initialized");
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize schedule tables", e);
        }
    }

    // ========================= CRUD =========================

    @Override
    public String createSchedule(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        String id = UUID.randomUUID().toString();
        schedule.setId(id);
        insert(schedule, false);
        return id;
    }

    @Override
    public boolean createScheduleIfAbsent(ScheduleConfiguration schedule) throws IResourceStore.ResourceStoreException {
        if (schedule.getId() == null || schedule.getId().isBlank()) {
            throw new IllegalArgumentException("createScheduleIfAbsent needs a schedule id");
        }
        return insert(schedule, true);
    }

    /**
     * @param ifAbsent
     *            {@code ON CONFLICT (id) DO NOTHING} — the row is written only when
     *            no schedule carries the id yet
     * @return whether the row was written
     */
    private boolean insert(ScheduleConfiguration schedule, boolean ifAbsent) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String id = schedule.getId();
        Instant now = Instant.now();
        schedule.setCreatedAt(now);
        schedule.setUpdatedAt(now);

        // New columns are appended at the END of the list on purpose: the existing
        // parameter indices stay put, so the upgrade cannot silently re-bind a value
        // to the wrong column.
        String sql = """
                INSERT INTO eddi_schedules (id, name, agent_id, tenant_id, user_id, trigger_type, cron_expression,
                    heartbeat_interval_seconds, conversation_strategy, max_cost_per_fire,
                    enabled, next_fire, fire_status, fail_count, metadata, created_at, updated_at,
                    message, one_time_at, time_zone, environment, agent_version,
                    persistent_conversation_id, created_by, allow_self_scheduling, creator_teams, creator_admin, disabled_reason)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?::jsonb, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        if (ifAbsent) {
            sql = sql.stripTrailing() + " ON CONFLICT (id) DO NOTHING";
        }
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, id);
            ps.setString(2, schedule.getName());
            ps.setString(3, schedule.getAgentId());
            ps.setString(4, schedule.getTenantId());
            // Persisted so GDPR erasure can find this row. Without it
            // deleteSchedulesByUserId scans a column that is always null, matches
            // nothing, and reports success while the schedule keeps firing.
            ps.setString(5, schedule.getUserId());
            ps.setString(6, schedule.getTriggerType() != null ? schedule.getTriggerType().name() : null);
            ps.setString(7, schedule.getCronExpression());
            setNullableLong(ps, 8, schedule.getHeartbeatIntervalSeconds());
            ps.setString(9, schedule.getConversationStrategy());
            setNullableDouble(ps, 10, schedule.getMaxCostPerFire());
            ps.setBoolean(11, schedule.isEnabled());
            setNullableEpoch(ps, 12, schedule.getNextFire());
            ps.setString(13, FireStatus.PENDING.name());
            ps.setString(14, serializeMetadata(schedule.getMetadata()));
            setNullableEpoch(ps, 15, now);
            setNullableEpoch(ps, 16, now);
            // The eight fields that had no column before — see ADD_PAYLOAD_COLUMNS for
            // what each one silently did when it read back null.
            ps.setString(17, schedule.getMessage());
            ps.setString(18, schedule.getOneTimeAt());
            ps.setString(19, schedule.getTimeZone());
            ps.setString(20, schedule.getEnvironment());
            ps.setInt(21, schedule.getAgentVersion());
            ps.setString(22, schedule.getPersistentConversationId());
            ps.setString(23, schedule.getCreatedBy());
            ps.setBoolean(24, schedule.isAllowSelfScheduling());
            ps.setString(25, serializeTeams(schedule.getCreatorTeams()));
            ps.setBoolean(26, schedule.isCreatorAdmin());
            // MongoDB stores the whole object, reason included: a row written disabled
            // (a continuation's crash recovery arms one) must read back the same here.
            ps.setString(27, schedule.getDisabledReason());
            if (ps.executeUpdate() == 0) {
                return false;
            }
            LOGGER.infof("Created schedule '%s' (id=%s, type=%s) for Agent %s", sanitize(schedule.getName()), sanitize(id), schedule.getTriggerType(),
                    sanitize(schedule.getAgentId()));
            return true;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to create schedule", e);
        }
    }

    @Override
    public ScheduleConfiguration readSchedule(String scheduleId)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT * FROM eddi_schedules WHERE id = ?")) {
            ps.setString(1, scheduleId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return fromResultSet(rs);
                }
                throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedule " + scheduleId, e);
        }
    }

    @Override
    public void updateSchedule(String scheduleId, ScheduleConfiguration schedule)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        ensureSchema();
        schedule.setUpdatedAt(Instant.now());
        // created_at, created_by, last_fired, the claim columns (claimed_by/claimed_at/
        // fire_id/next_retry_at) and persistent_conversation_id are deliberately NOT in
        // this SET list: they are provenance or runtime state, owned by createSchedule,
        // the claim/completion methods and setPersistentConversationId respectively. A
        // PUT body that omits them must not be able to erase them.
        //
        // fire_status and fail_count are out for the same reason, and they are the
        // ones that bit. Writing them from the caller's object turned every PUT into
        // a read-modify-write over live lifecycle state: the REST layer read PENDING,
        // the poller claimed the row, and this UPDATE then wrote PENDING back over
        // the fresh CLAIMED — un-claiming a fire that was still running, so the next
        // poll fired it again into the same persistent conversation. Carrying the
        // values over in REST narrowed the window to milliseconds; taking the columns
        // out closes it, and covers non-REST callers too. next_fire STAYS, because an
        // edited cron or interval legitimately re-arms the schedule - but only a row
        // that is not on an unresolved run (FireStatus.holdsUnresolvedRun). A CLAIMED,
        // FAILED or DEAD_LETTERED row's next_fire is the due time that names its run,
        // and moving it gave that run's retries, a takeover of its claim and the reset
        // check another run id and another idempotency key, so the input could run a
        // second time. Decided in the same UPDATE, against the status the row has when
        // it is written, not the one the caller read.
        //
        // enabled is out too: it is a runtime switch owned by setScheduleEnabled (and
        // markCompleted, which disables a finished one-shot). Writing it from the
        // caller's object let an editor holding a copy read before another operator's
        // /disable re-enable the schedule just by saving — and the model defaults it
        // to true, so a body that omitted it did the same. Not naming the column keeps
        // the stored value inside this one atomic UPDATE.
        String sql = """
                UPDATE eddi_schedules SET name=?, agent_id=?, tenant_id=?, user_id=?, trigger_type=?, cron_expression=?,
                    heartbeat_interval_seconds=?, conversation_strategy=?, max_cost_per_fire=?,
                    next_fire=CASE WHEN fire_status IN ('CLAIMED', 'FAILED', 'DEAD_LETTERED') THEN next_fire ELSE ? END,
                    metadata=CASE WHEN metadata->'emailApprovalGate' IS NOT NULL
                        THEN COALESCE(CASE WHEN metadata->>'turnOrigin' ~* '^[\\x01-\\x20]*(email|feed)[\\x01-\\x20]*$'
                            THEN COALESCE(?::jsonb, '{}'::jsonb) || jsonb_build_object('turnOrigin', %1$s) ELSE ?::jsonb END, '{}'::jsonb)
                            || jsonb_build_object('emailApprovalGate', metadata->'emailApprovalGate')
                        ELSE CASE WHEN metadata->>'turnOrigin' ~* '^[\\x01-\\x20]*(email|feed)[\\x01-\\x20]*$'
                            THEN COALESCE(?::jsonb, '{}'::jsonb) || jsonb_build_object('turnOrigin', %1$s) ELSE ?::jsonb END END,
                    updated_at=?,
                    message=?, one_time_at=?, time_zone=?, environment=?, agent_version=?, allow_self_scheduling=?
                WHERE id=?
                """.formatted(stickyOrigin(TurnOrigin.fromMetadata(schedule.getMetadata())));
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, schedule.getName());
            ps.setString(2, schedule.getAgentId());
            ps.setString(3, schedule.getTenantId());
            ps.setString(4, schedule.getUserId());
            ps.setString(5, schedule.getTriggerType() != null ? schedule.getTriggerType().name() : null);
            ps.setString(6, schedule.getCronExpression());
            setNullableLong(ps, 7, schedule.getHeartbeatIntervalSeconds());
            ps.setString(8, schedule.getConversationStrategy());
            setNullableDouble(ps, 9, schedule.getMaxCostPerFire());
            setNullableEpoch(ps, 10, schedule.getNextFire());
            // Four times: the CASE above keeps a stored origin taint (email plan v3 §5.3)
            // and a stored email approval gate inside this one UPDATE, so a caller's
            // copy read before a tainted or gated write landed cannot write either away.
            String metadata = serializeMetadata(schedule.getMetadata());
            ps.setString(11, metadata);
            ps.setString(12, metadata);
            ps.setString(13, metadata);
            ps.setString(14, metadata);
            setNullableEpoch(ps, 15, schedule.getUpdatedAt());
            ps.setString(16, schedule.getMessage());
            ps.setString(17, schedule.getOneTimeAt());
            ps.setString(18, schedule.getTimeZone());
            ps.setString(19, schedule.getEnvironment());
            ps.setInt(20, schedule.getAgentVersion());
            ps.setBoolean(21, schedule.isAllowSelfScheduling());
            ps.setString(22, scheduleId);
            int rows = ps.executeUpdate();
            if (rows == 0) {
                throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to update schedule " + scheduleId, e);
        }
    }

    @Override
    public void setPersistentConversationId(String scheduleId, String conversationId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn
                        .prepareStatement("UPDATE eddi_schedules SET persistent_conversation_id=?, updated_at=? WHERE id=?")) {
            ps.setString(1, conversationId);
            ps.setLong(2, Instant.now().toEpochMilli());
            ps.setString(3, scheduleId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to set persistent conversation id for " + scheduleId, e);
        }
    }

    /**
     * One {@code UPDATE} of the {@code turnOrigin} key of {@code metadata} alone —
     * see {@link IScheduleStore#setTurnOrigin}.
     */
    @Override
    public void setTurnOrigin(String scheduleId, String origin)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (origin == null) {
            return;
        }
        ensureSchema();
        int rows;
        // Only an object is merged into: SQL NULL and a JSON null alike start from {},
        // since `'null'::jsonb || object` would build an array.
        String sql = """
                UPDATE eddi_schedules SET
                    metadata=(CASE WHEN jsonb_typeof(metadata) = 'object' THEN metadata ELSE '{}'::jsonb END)
                        || jsonb_build_object('turnOrigin', %s),
                    updated_at=?
                WHERE id=?
                """.formatted(raisedOrigin(origin));
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, origin);
            ps.setLong(2, Instant.now().toEpochMilli());
            ps.setString(3, scheduleId);
            rows = ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to set the origin of schedule " + scheduleId, e);
        }
        if (rows == 0) {
            throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
        }
    }

    /**
     * One column, fenced to the attempt's claim — see
     * {@link IScheduleStore#recordPersistentConversation}.
     */
    @Override
    public boolean recordPersistentConversation(String scheduleId, String conversationId, String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "UPDATE eddi_schedules SET persistent_conversation_id=?, updated_at=? WHERE id=?" + fenceOn(expectedFireId))) {
            ps.setString(1, conversationId);
            ps.setLong(2, Instant.now().toEpochMilli());
            ps.setString(3, scheduleId);
            bindFence(ps, 4, expectedFireId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to record the persistent conversation of " + scheduleId, e);
        }
    }

    /**
     * Conditional one-column clear — see
     * {@link IScheduleStore#clearPersistentConversation}.
     */
    @Override
    public boolean clearPersistentConversation(String scheduleId, String expectedConversationId, FireStatus expectedFireStatus,
                                               String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("UPDATE eddi_schedules SET persistent_conversation_id=NULL, updated_at=? "
                        + "WHERE id=? AND persistent_conversation_id=? AND fire_status IS NOT DISTINCT FROM ? "
                        + "AND fire_id IS NOT DISTINCT FROM ?")) {
            ps.setLong(1, Instant.now().toEpochMilli());
            ps.setString(2, scheduleId);
            ps.setString(3, expectedConversationId);
            ps.setString(4, expectedFireStatus == null ? null : expectedFireStatus.name());
            ps.setString(5, expectedFireId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to clear the persistent conversation of " + scheduleId, e);
        }
    }

    /**
     * Two columns, conditional in the WHERE clause — see
     * {@link IScheduleStore#recordOccurrenceConversation}. {@code IS DISTINCT FROM}
     * treats a NULL column (a row written before it existed) as "not this run".
     */
    @Override
    public boolean recordOccurrenceConversation(String scheduleId, String runId, String conversationId, String replacedConversationId,
                                                String expectedFireId)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("""
                        UPDATE eddi_schedules SET occurrence_run_id=?, occurrence_conversation_id=?, updated_at=?
                        WHERE id=? AND (occurrence_run_id IS DISTINCT FROM ? OR occurrence_conversation_id IS NOT DISTINCT FROM ?)"""
                        + fenceOn(expectedFireId))) {
            ps.setString(1, runId);
            ps.setString(2, conversationId);
            ps.setLong(3, Instant.now().toEpochMilli());
            ps.setString(4, scheduleId);
            ps.setString(5, runId);
            ps.setString(6, replacedConversationId);
            bindFence(ps, 7, expectedFireId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to record the occurrence conversation of " + scheduleId, e);
        }
    }

    @Override
    public void setScheduleEnabled(String scheduleId, boolean enabled, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (!writeEnabled(scheduleId, enabled, nextFire, disabledReason, null, null, false)) {
            throw new IResourceStore.ResourceNotFoundException("Schedule with id=" + scheduleId + " not found");
        }
    }

    @Override
    public boolean enableIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        return writeEnabled(scheduleId, true, nextFire, null, Objects.requireNonNull(expectedTiming), turnOrigin, true);
    }

    /**
     * The column list that adds the origin taint to the same UPDATE as the rest of
     * the write, or nothing for an untainted write. Only an object is merged into
     * (SQL NULL and a JSON null alike start from {}), and the taint is only ever
     * added, never cleared.
     */
    private static String originClause(String turnOrigin) {
        return turnOrigin == null
                ? ""
                : ", metadata=(CASE WHEN jsonb_typeof(metadata) = 'object' THEN metadata ELSE '{}'::jsonb END)"
                        + " || jsonb_build_object('turnOrigin', " + raisedOrigin(turnOrigin) + ")";
    }

    /** SQL that is true when the stored origin is the mail taint. */
    private static final String STORED_ORIGIN_IS_EMAIL = "metadata->>'turnOrigin' ~* '^[\\x01-\\x20]*email[\\x01-\\x20]*$'";

    /**
     * The SQL for the {@code turnOrigin} a write of {@code origin} stores, with one
     * bind parameter only where the caller already binds the origin: a stored
     * {@link TurnOrigin#EMAIL} is never lowered.
     */
    private static String raisedOrigin(String origin) {
        return TurnOrigin.isEmail(origin) ? "?::text" : "CASE WHEN " + STORED_ORIGIN_IS_EMAIL + " THEN 'email' ELSE ?::text END";
    }

    /**
     * The SQL for the {@code turnOrigin} an edit keeps on a tainted row: the
     * stronger of the stored one and {@code incoming}, the edit's own.
     */
    private static String stickyOrigin(String incoming) {
        return TurnOrigin.isEmail(incoming) ? "'email'::text" : "CASE WHEN " + STORED_ORIGIN_IS_EMAIL + " THEN 'email' ELSE 'feed' END";
    }

    /**
     * @param releaseClaim
     *            {@code true} for the operator's {@code /enable}: a CLAIMED row is
     *            reset like any other (see
     *            {@link IScheduleStore#enableIfTimingUnchanged}); {@code false} for
     *            the deploy hook, which leaves a running fire's claim alone
     */
    private boolean writeEnabled(String scheduleId, boolean enabled, Instant nextFire, String disabledReason, ScheduleTiming expectedTiming,
                                 String turnOrigin, boolean releaseClaim)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Re-enabling always clears the failure state. Doing it only when a nextFire
        // was supplied left a one-shot schedule enabled but stuck in FAILED/
        // DEAD_LETTERED with a non-zero failCount, so it could never be claimed again.
        //
        // On the deploy hook's enable (releaseClaim false), a row a fire holds right
        // now (CLAIMED) keeps its fire state: putting it back to PENDING makes it
        // claimable while the fire is still running, and the second fire's new fire_id
        // then shuts the first one out of its own markCompleted. The running fire
        // settles the row when it ends; a claim whose holder died is taken over by the
        // poller once its lease is up. The occurrence ids are part of that fire state:
        // the running fire's retries still need them. Every SET expression reads the
        // row as it was before the statement. The operator's /enable (releaseClaim
        // true) releases a claim, so it resets every row.
        String resetFireState = resetUnlessKept("fire_status", "?", releaseClaim) + ", " + resetUnlessKept("fail_count", "0", releaseClaim)
                + ", " + resetUnlessKept("next_retry_at", "NULL", releaseClaim) + ", "
                + resetUnlessKept("occurrence_run_id", "NULL", releaseClaim) + ", "
                + resetUnlessKept("occurrence_conversation_id", "NULL", releaseClaim);
        String sql = enabled
                ? (nextFire != null
                        ? "UPDATE eddi_schedules SET enabled=?, " + resetUnlessKept("next_fire", "?", releaseClaim) + ", " + resetFireState
                                + ", disabled_reason=NULL, updated_at=? WHERE id=?"
                        : "UPDATE eddi_schedules SET enabled=?, " + resetFireState + ", disabled_reason=NULL, updated_at=? WHERE id=?")
                : "UPDATE eddi_schedules SET enabled=?, disabled_reason=?, updated_at=? WHERE id=?";
        if (turnOrigin != null) {
            sql = sql.replace(" WHERE id=?", originClause(turnOrigin) + " WHERE id=?");
        }
        sql += timingIs(expectedTiming);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            long now = Instant.now().toEpochMilli();
            int i = 1;
            if (enabled && nextFire != null) {
                ps.setBoolean(i++, true);
                ps.setLong(i++, nextFire.toEpochMilli());
                ps.setString(i++, FireStatus.PENDING.name());
            } else if (enabled) {
                ps.setBoolean(i++, true);
                ps.setString(i++, FireStatus.PENDING.name());
            } else {
                ps.setBoolean(i++, enabled);
                ps.setString(i++, disabledReason);
            }
            ps.setLong(i++, now);
            if (turnOrigin != null) {
                ps.setString(i++, turnOrigin);
            }
            ps.setString(i++, scheduleId);
            bindTiming(ps, i, expectedTiming);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to set enabled for " + scheduleId, e);
        }
    }

    /**
     * {@code column=value}, or, when a claim is kept, the same assignment for every
     * row but a CLAIMED one, which keeps its stored value.
     */
    private static String resetUnlessKept(String column, String value, boolean releaseClaim) {
        return releaseClaim
                ? column + "=" + value
                : column + "=CASE WHEN fire_status='" + FireStatus.CLAIMED.name() + "' THEN " + column + " ELSE " + value + " END";
    }

    @Override
    public boolean transitionDisabledSchedule(String scheduleId, String expectedReason, String newReason)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // The precondition is in the WHERE, so the transition and the check are one
        // atomic UPDATE.
        String sql = "UPDATE eddi_schedules SET enabled=?, disabled_reason=?, updated_at=? WHERE id=? AND enabled=false AND disabled_reason=?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setBoolean(1, newReason == null);
            ps.setString(2, newReason);
            ps.setLong(3, Instant.now().toEpochMilli());
            ps.setString(4, scheduleId);
            ps.setString(5, expectedReason);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to change the disabled reason of schedule " + scheduleId, e);
        }
    }

    @Override
    public boolean armIfUnarmed(String scheduleId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // next_fire IS NULL in the predicate, not read-then-write: every node's repair
        // sweep touches this row at the same moment, and the UPDATE is what decides
        // which of them wins. A row that already has a fire time is left exactly as it
        // is, including its fire_status — re-arming a CLAIMED row would steal it from
        // the node currently running it.
        String sql = "UPDATE eddi_schedules SET next_fire=?, fire_status=?, updated_at=? "
                + "WHERE id=? AND next_fire IS NULL AND enabled=true";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextFire.toEpochMilli());
            ps.setString(2, FireStatus.PENDING.name());
            ps.setLong(3, Instant.now().toEpochMilli());
            ps.setString(4, scheduleId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to arm schedule " + scheduleId, e);
        }
    }

    @Override
    public void deleteSchedule(String scheduleId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Fire logs first: a schedule's logs are unreachable once the schedule is gone,
        // and each one carries a conversationId — leaving them behind orphans personal
        // data that no erasure path can find.
        deleteWithCascade("id", scheduleId, List.of(scheduleId), "Failed to delete schedule " + scheduleId);
        LOGGER.infof("Deleted schedule id=%s", sanitize(scheduleId));
    }

    @Override
    public int deleteSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        int count = deleteWithCascade("agent_id", agentId, null, "Failed to delete schedules for Agent " + agentId);
        if (count > 0) {
            LOGGER.infof("Cascade-deleted %d schedule(s) for Agent %s", count, sanitize(agentId));
        }
        return count;
    }

    @Override
    public Optional<ScheduleConfiguration> readScheduleByName(String name) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT * FROM eddi_schedules WHERE name = ? LIMIT 1")) {
            ps.setString(1, name);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(fromResultSet(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedule by name: " + name, e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByName(String name, int limit) throws IResourceStore.ResourceStoreException {
        if (limit <= 0) {
            return new ArrayList<>(); // at most `limit` rows; PostgreSQL rejects a negative LIMIT
        }
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT * FROM eddi_schedules WHERE name = ? LIMIT ?")) {
            int rawLimit = (int) Math.min((long) limit + UNDECODABLE_ALLOWANCE, Integer.MAX_VALUE);
            ps.setString(1, name);
            ps.setInt(2, rawLimit);
            List<ScheduleConfiguration> result = new ArrayList<>();
            int scanned = 0;
            try (ResultSet rs = ps.executeQuery()) {
                while (result.size() < limit && rs.next()) {
                    scanned++;
                    try {
                        result.add(fromResultSet(rs));
                    } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                        // One undecodable row (unreadable metadata, say) must not hide its
                        // readable siblings (see the interface): it is left in place, and
                        // named so it can be removed.
                        LOGGER.warnf("Schedule %s named '%s' cannot be decoded — skipped: %s", sanitize(rs.getString("id")),
                                sanitize(name), sanitize(e.getMessage()));
                    }
                }
            }
            if (result.size() < limit && scanned >= rawLimit) {
                // Fewer than `limit` decodable rows, but the scan stopped at its cap: rows
                // may remain unseen, so a short result would falsely look complete.
                throw new IResourceStore.ResourceStoreException("Too many undecodable schedules under one name to read them completely");
            }
            return result;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules by name: " + name, e);
        }
    }

    /**
     * How many undecodable rows {@link #readSchedulesByName} reads past before it
     * gives up: it keeps reading until it has {@code limit} decodable rows, so a
     * result shorter than {@code limit} is complete, and fails beyond this.
     */
    private static final int UNDECODABLE_ALLOWANCE = 100;

    @Override
    public int countPendingSchedulesByName(String name) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT COUNT(*) FROM eddi_schedules WHERE name = ? AND (enabled = true OR disabled_reason = ?)")) {
            ps.setString(1, name);
            ps.setString(2, ScheduleConfiguration.DISABLED_BY_UNDEPLOY);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to count pending schedules by name: " + name, e);
        }
    }

    @Override
    public int countEnabledSchedulesCreatedBy(String createdBy) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = createdBy != null
                ? "SELECT COUNT(*) FROM eddi_schedules WHERE enabled = true AND created_by = ?"
                : "SELECT COUNT(*) FROM eddi_schedules WHERE enabled = true AND created_by IS NOT NULL";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            if (createdBy != null) {
                ps.setString(1, createdBy);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to count enabled schedules", e);
        }
    }

    @Override
    public int deleteSchedulesByName(String name) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        int count = deleteWithCascade("name", name, null, "Failed to delete schedules by name: " + name);
        if (count > 0) {
            LOGGER.infof("Deleted %d schedule(s) with name '%s'", count, sanitize(name));
        }
        return count;
    }

    /**
     * Exactly what {@link #markCompleted} leaves behind for a one-shot: disabled,
     * PENDING, no next fire, fired, unclaimed and with no disabled reason. A
     * pending, claimed, failed, dead-lettered, undeploy-disabled or hand-disabled
     * row (which keeps its next_fire) does not match.
     */
    private static final String USED_UP_ONE_SHOT = " AND enabled = false AND fire_status = 'PENDING' AND next_fire IS NULL"
            + " AND last_fired IS NOT NULL AND disabled_reason IS NULL AND claimed_by IS NULL";

    @Override
    public int deleteUsedUpOneShotsByName(String name) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        int count = deleteWithCascade("name", name, USED_UP_ONE_SHOT, null, "Failed to prune used-up schedules by name: " + name);
        if (count > 0) {
            LOGGER.infof("Pruned %d used-up one-shot schedule(s) with name '%s'", count, sanitize(name));
        }
        return count;
    }

    /**
     * Delete the fire logs and then the schedules they belong to, as ONE
     * transaction on ONE connection, then sweep once more for the logs an in-flight
     * fire wrote while that transaction was open.
     * <p>
     * The cascade and the delete were two autocommit statements on two connections.
     * The cascade fixes the orphan that matters (a fire log carrying a
     * conversationId whose schedule is gone, which no erasure path can then find),
     * but running it unbunched created the opposite orphan: if the second statement
     * failed — connection loss, lock timeout — the fire history was already gone
     * while the schedule survived and kept firing. One transaction makes the pair
     * all-or-nothing.
     * <p>
     * The transaction alone still leaves the case an erasure is most likely to hit:
     * a fire that is running <em>right now</em> on one of these schedules commits
     * its log after the cascade statement, so the erasure reports success over a
     * log it did not remove. Hence the second pass in
     * {@link #sweepFireLogsOf(List, String)}, over the ids resolved inside the
     * transaction — one indexed delete that catches every log written up to that
     * point. It matches {@code MongoScheduleStore}, which has no cross-collection
     * transaction to offer and reaches the same guarantee the same way.
     * <p>
     * A fire that commits after even THAT would still orphan its log, which is why
     * the window is closed at the write side instead: {@link #logFire} makes the
     * insert conditional on the schedule still existing, so a log for a deleted
     * schedule cannot be committed at all. The two passes here remain the
     * belt-and-braces for logs already written before the delete — including by a
     * replica that had not yet observed it.
     *
     * @param column
     *            the schedule column to match on. A compile-time literal supplied
     *            by this class only — never caller input — so interpolating it
     *            cannot carry SQL injection; {@code value} is always bound.
     * @param knownIds
     *            the ids being deleted when the caller already knows them (the
     *            single-schedule path), which skips resolving them; {@code null}
     *            for a bulk delete, which resolves them inside the transaction
     * @return the number of schedule rows deleted
     */
    private int deleteWithCascade(String column, String value, List<String> knownIds, String failureContext)
            throws IResourceStore.ResourceStoreException {
        return deleteWithCascade(column, value, "", knownIds, failureContext);
    }

    /**
     * {@link #deleteWithCascade(String, String, List, String)} narrowed by a
     * further condition. {@code andCondition} is a constant SQL fragment starting
     * with {@code " AND "} (or empty), never built from input: it binds no
     * parameters.
     */
    private int deleteWithCascade(String column, String value, String andCondition, List<String> knownIds, String failureContext)
            throws IResourceStore.ResourceStoreException {
        String matching = " FROM eddi_schedules WHERE " + column + " = ?" + andCondition;
        List<String> ids = knownIds != null ? knownIds : new ArrayList<>();
        int deleted;
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            boolean previousAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement cascade = conn
                    .prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id IN (SELECT id" + matching + ")");
                    PreparedStatement schedules = conn.prepareStatement("DELETE" + matching)) {
                if (knownIds == null) {
                    resolveIds(conn, "SELECT id" + matching, value, ids);
                }
                cascade.setString(1, value);
                cascade.executeUpdate();
                schedules.setString(1, value);
                deleted = schedules.executeUpdate();
                conn.commit();
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException rollbackFailure) {
                    e.addSuppressed(rollbackFailure);
                }
                throw e;
            } finally {
                conn.setAutoCommit(previousAutoCommit);
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(failureContext, e);
        }
        sweepFireLogsOf(ids, failureContext);
        return deleted;
    }

    /**
     * The ids about to be deleted, read inside the deleting transaction — the only
     * place they can still be resolved. After the schedules are gone the sweep has
     * nothing to match a fire log against, because the log carries only its
     * scheduleId.
     */
    private static void resolveIds(Connection conn, String selectSql, String value, List<String> ids) throws SQLException {
        try (PreparedStatement select = conn.prepareStatement(selectSql)) {
            select.setString(1, value);
            try (ResultSet rs = select.executeQuery()) {
                while (rs != null && rs.next()) {
                    String id = rs.getString(1);
                    if (id != null) {
                        ids.add(id);
                    }
                }
            }
        }
    }

    /**
     * Second cascade pass, run AFTER the schedules are gone, over the ids the first
     * pass covered — see {@link #deleteWithCascade} for why one pass is not enough.
     * One batched indexed delete; a failure here is a failed erasure and is
     * reported as such rather than swallowed.
     */
    private void sweepFireLogsOf(List<String> ids, String failureContext) throws IResourceStore.ResourceStoreException {
        if (ids.isEmpty()) {
            return;
        }
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id = ?")) {
            for (String id : ids) {
                ps.setString(1, id);
                ps.addBatch();
            }
            ps.executeBatch();
        } catch (SQLException e) {
            // Named distinctly from the transaction's own failure: the schedules ARE
            // gone by now, so a caller (a GDPR erasure above all) has to be able to tell
            // "nothing was deleted" from "the schedules went but their fire logs may not
            // have".
            throw new IResourceStore.ResourceStoreException(failureContext + " — post-delete fire-log sweep failed", e);
        }
    }

    @Override
    public int deleteFireLogsByScheduleId(String scheduleId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE schedule_id = ?")) {
            ps.setString(1, scheduleId);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to delete fire logs for schedule " + scheduleId, e);
        }
    }

    @Override
    public int deleteFireLogsOlderThan(Instant cutoff) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM eddi_schedule_fire_logs WHERE started_at < ?")) {
            ps.setLong(1, cutoff.toEpochMilli());
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to prune fire logs", e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readAllSchedules(int limit) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT * FROM eddi_schedules ORDER BY created_at DESC LIMIT ?")) {
            ps.setInt(1, limit);
            return readScheduleList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read all schedules", e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readAllSchedules(int limit, int offset, boolean excludeHitlTimeouts, ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // id is the tie-breaker: created_at alone is not unique (bulk-created HITL
        // timeout or cadence schedules share a millisecond), and a non-deterministic
        // order makes paging skip and repeat rows.
        String hitl = hitlRedactionClause(excludeHitlTimeouts, " WHERE ");
        String owner = ownerScopeClause(ownerScope, hitl.isEmpty() ? " WHERE " : " AND ");
        String sql = "SELECT * FROM eddi_schedules" + hitl + owner
                + " ORDER BY created_at DESC NULLS LAST, id DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = bindOwnerScope(ps, 1, ownerScope);
            ps.setInt(i++, limit);
            ps.setInt(i, Math.max(0, offset));
            return readScheduleList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read all schedules", e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByAgentId(String agentId) throws IResourceStore.ResourceStoreException {
        // Every row, not a page: see the interface.
        ensureSchema();
        String sql = "SELECT * FROM eddi_schedules WHERE agent_id = ? ORDER BY created_at DESC NULLS LAST, id DESC";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, agentId);
            return readScheduleList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules for agent " + agentId, e);
        }
    }

    @Override
    public List<ScheduleConfiguration> readSchedulesByAgentId(String agentId, int limit, int offset, boolean excludeHitlTimeouts,
                                                              ScheduleOwnerScope ownerScope)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM eddi_schedules WHERE agent_id = ?" + hitlRedactionClause(excludeHitlTimeouts, " AND ")
                + ownerScopeClause(ownerScope, " AND ")
                + " ORDER BY created_at DESC NULLS LAST, id DESC LIMIT ? OFFSET ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, agentId);
            int i = bindOwnerScope(ps, 2, ownerScope);
            ps.setInt(i++, limit);
            ps.setInt(i, Math.max(0, offset));
            return readScheduleList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read schedules for agent " + agentId, e);
        }
    }

    /**
     * The owner restriction of {@code ownerScope} as a SQL fragment introduced by
     * {@code keyword}, or an empty string for an unrestricted scope. Pushed into
     * the query, like {@link #hitlRedactionClause}, so limit/offset count only the
     * rows the caller may see: shared schedules (no owner, blank owner, the system
     * placeholder) plus, when the caller has an id, the caller's own, the same set
     * as {@link ScheduleOwnerScope#admits(String, String, java.util.Map)}, with its
     * creator and team-cadence refinements. Values are bound by
     * {@link #bindOwnerScope}; no caller input is concatenated.
     */
    static String ownerScopeClause(ScheduleOwnerScope ownerScope, String keyword) {
        if (ownerScope == null || ownerScope.unrestricted()) {
            return "";
        }
        String shared = "user_id IS NULL OR user_id ~ '^\\s*$' OR user_id = ?";
        List<String> visible = new ArrayList<>();
        if (!ownerScope.sharedCreatedByCallerOnly()) {
            visible.add(shared);
        } else if (ownerScope.callerId() != null) {
            visible.add("((" + shared + ") AND created_by = ?)");
        }
        if (ownerScope.callerId() != null) {
            visible.add("user_id = ?");
        }
        if (ownerScope.includeTeamCadences()) {
            visible.add("metadata->>'" + TeamCadenceService.METADATA_TYPE_KEY + "' = '"
                    + TeamCadenceService.METADATA_TYPE_CADENCE + "'");
        }
        return keyword + (visible.isEmpty() ? "FALSE" : "(" + String.join(" OR ", visible) + ")");
    }

    /**
     * Binds the parameters of {@link #ownerScopeClause} starting at {@code index};
     * returns the next free parameter index.
     */
    private static int bindOwnerScope(PreparedStatement ps, int index, ScheduleOwnerScope ownerScope) throws SQLException {
        if (ownerScope == null || ownerScope.unrestricted()) {
            return index;
        }
        if (!ownerScope.sharedCreatedByCallerOnly()) {
            ps.setString(index++, ScheduleOwnerScope.SHARED_OWNER);
        } else if (ownerScope.callerId() != null) {
            ps.setString(index++, ScheduleOwnerScope.SHARED_OWNER);
            ps.setString(index++, ownerScope.callerId());
        }
        if (ownerScope.callerId() != null) {
            ps.setString(index++, ownerScope.callerId());
        }
        return index;
    }

    /**
     * The HITL approval-timeout exclusion as a SQL fragment introduced by
     * {@code keyword} ({@code " WHERE "} or {@code " AND "}), or an empty string
     * when the caller may see those schedules. Built entirely from compile-time
     * literals — no caller input reaches it — and pushed into the query rather than
     * applied to the returned page, so {@code limit}/{@code offset} count the rows
     * the caller can actually see; see
     * {@link IScheduleStore#readAllSchedules(int, int, boolean)}.
     * <p>
     * {@code IS DISTINCT FROM} rather than {@code <>}: a schedule with no metadata,
     * or none carrying {@code hitlType}, yields SQL NULL there, and {@code <>}
     * would drop every one of those rows — which is every ordinary schedule.
     */
    private static String hitlRedactionClause(boolean excludeHitlTimeouts, String keyword) {
        if (!excludeHitlTimeouts) {
            return "";
        }
        return keyword + "metadata->>'" + HitlSchedules.METADATA_TYPE_KEY + "' IS DISTINCT FROM '"
                + HitlSchedules.METADATA_TYPE_TIMEOUT + "'";
    }

    // ========================= Polling & Claiming =========================

    /**
     * The database's clock in epoch milliseconds, the unit {@code claimed_at} is
     * stored in. A claim writes {@code claimed_at} with it and every lease check
     * compares against it, so the instances' own clocks never meet in one
     * comparison — see {@link IScheduleStore#tryClaim}.
     */
    private static final String DB_NOW_MS = "(EXTRACT(EPOCH FROM CURRENT_TIMESTAMP) * 1000)::bigint";

    @Override
    public List<ScheduleConfiguration> findDueSchedules(Instant now, Duration lease, int maxRetries)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Most overdue first (id breaks ties): an unordered LIMIT returns an
        // arbitrary subset once more rows are due than one poll batch holds.
        long nowMs = now.toEpochMilli();

        String sql = """
                SELECT * FROM eddi_schedules
                WHERE enabled = true AND fire_status <> 'DEAD_LETTERED' AND next_fire <= ?
                AND (
                    fire_status = 'PENDING'
                    OR (fire_status = 'CLAIMED' AND claimed_at <= %s - ?)
                    OR (fire_status = 'FAILED' AND next_retry_at <= ? AND fail_count < ?)
                )
                ORDER BY next_fire ASC, id ASC
                LIMIT ?
                """.formatted(DB_NOW_MS);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            ps.setLong(2, lease.toMillis());
            ps.setLong(3, nowMs);
            ps.setInt(4, maxRetries);
            int rawLimit = (int) Math.min((long) pollBatchSize + UNDECODABLE_ALLOWANCE, Integer.MAX_VALUE);
            ps.setInt(5, rawLimit);
            return readDueScheduleList(ps, pollBatchSize, rawLimit);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to find due schedules", e);
        }
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, true, null);
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaim(String scheduleId, String instanceId, Instant now, Duration lease, Instant expectedNextFire)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, true, expectedNextFire);
    }

    @Override
    public Optional<ScheduleConfiguration> tryClaimAnyTime(String scheduleId, String instanceId, Instant now, Duration lease)
            throws IResourceStore.ResourceStoreException {
        return claim(scheduleId, instanceId, now, lease, false, null);
    }

    /**
     * The CAS claim behind {@link #tryClaim} ({@code dueOnly}) and
     * {@link #tryClaimAnyTime}, returning the claimed row as it stood before the
     * claim (see {@link IScheduleStore#tryClaim}).
     * <p>
     * {@code RETURNING} sees the updated row, so the four claim columns the update
     * overwrites are read by the {@code pre} sub-select, which locks the row
     * ({@code FOR UPDATE}) so that what it reads is the version the update then
     * matches. No other column is written by the claim, so the rest comes back as
     * it was.
     */
    private Optional<ScheduleConfiguration> claim(String scheduleId, String instanceId, Instant now, Duration lease, boolean dueOnly,
                                                  Instant expectedNextFire)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = now.toEpochMilli();
        String fireId = IScheduleStore.fireIdOf(scheduleId, now);

        // The CLAIMED+lease-expired clause steals a crashed/wedged instance's claim
        // and MUST mirror findDueSchedules, else expired CLAIMED rows are returned
        // every poll but never re-fired. The due term re-checks what the poll read:
        // a row another instance fired and re-armed since then must not fire again.
        String sql = """
                UPDATE eddi_schedules s
                SET fire_status = 'CLAIMED', claimed_by = ?, claimed_at = %1$s, fire_id = ?, updated_at = ?
                FROM (SELECT id AS before_id, fire_status AS before_fire_status, claimed_by AS before_claimed_by,
                             claimed_at AS before_claimed_at, fire_id AS before_fire_id
                      FROM eddi_schedules WHERE id = ? FOR UPDATE) pre
                WHERE s.id = pre.before_id AND s.enabled = TRUE AND (s.fire_status = 'PENDING'
                    OR (s.fire_status = 'FAILED' AND s.next_retry_at <= ?)
                    OR (s.fire_status = 'CLAIMED' AND s.claimed_at <= %1$s - ?))
                """.formatted(DB_NOW_MS) + (dueOnly ? " AND s.next_fire <= ?" : "")
        // The due time the caller read, which the fire's run id derives from.
                + (expectedNextFire != null ? " AND s.next_fire = ?" : "")
                + " RETURNING s.*, pre.before_fire_status, pre.before_claimed_by, pre.before_claimed_at, pre.before_fire_id";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, instanceId);
            ps.setString(2, fireId);
            ps.setLong(3, nowMs);
            ps.setString(4, scheduleId);
            ps.setLong(5, nowMs);
            ps.setLong(6, lease.toMillis());
            int index = 7;
            if (dueOnly) {
                ps.setLong(index++, nowMs);
            }
            if (expectedNextFire != null) {
                ps.setLong(index, expectedNextFire.toEpochMilli());
            }
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                ScheduleConfiguration before = fromResultSet(rs);
                String beforeStatus = rs.getString("before_fire_status");
                before.setFireStatus(beforeStatus != null ? FireStatus.valueOf(beforeStatus) : null);
                before.setClaimedBy(rs.getString("before_claimed_by"));
                before.setClaimedAt(instantFromEpoch(rs, "before_claimed_at"));
                before.setFireId(rs.getString("before_fire_id"));
                LOGGER.debugf("Claimed schedule %s on instance %s", scheduleId, instanceId);
                return Optional.of(before);
            }
        } catch (SQLException | IllegalArgumentException e) {
            throw new IResourceStore.ResourceStoreException("Failed to claim schedule " + scheduleId, e);
        }
    }

    /**
     * The extra WHERE term that fences an outcome write to the claim that produced
     * it.
     * <p>
     * {@code id} alone is not enough once a lease can be stolen: a fire that
     * overran its lease, and whose row has since been re-claimed by a replacement
     * fire, would otherwise release or fail the REPLACEMENT's claim on its way out
     * — putting the row back to PENDING while a fire is still running, so the next
     * poll starts a third copy. Adding {@code fire_id} makes the late UPDATE match
     * zero rows, which is exactly right: the row no longer belongs to that fire.
     * <p>
     * The row must also still be {@code CLAIMED}: {@code /enable} and
     * {@code /retry} release a claim without clearing its {@code fire_id}, and a
     * fire still running at that moment must not undo the release with its late
     * outcome (a completed one-shot disabled the schedule {@code /enable} had just
     * re-armed). The status is a literal, so the bind index is unchanged. See
     * {@link IScheduleStore#markCompleted(String, String, Instant)}.
     */
    private static String fenceOn(String expectedFireId) {
        return expectedFireId == null ? "" : " AND fire_id=? AND fire_status='CLAIMED'";
    }

    /** Binds {@link #fenceOn}'s parameter, which is always the last one. */
    private static void bindFence(PreparedStatement ps, int index, String expectedFireId) throws SQLException {
        if (expectedFireId != null) {
            ps.setString(index, expectedFireId);
        }
    }

    /**
     * The condition of a resolution that re-arms from the stored timing: the timing
     * columns still hold what the deadline was computed from (see
     * {@link IScheduleStore#completeIfTimingUnchanged}). A row without a trigger
     * type reads back as {@code CRON}, the model's default, so an expected
     * {@code CRON} matches it too. Empty when {@code timing} is null.
     */
    private static String timingIs(ScheduleTiming timing) {
        return timing == null
                ? ""
                : " AND (trigger_type IS NOT DISTINCT FROM ? OR (? = 'CRON' AND trigger_type IS NULL))"
                        + " AND cron_expression IS NOT DISTINCT FROM ? AND heartbeat_interval_seconds IS NOT DISTINCT FROM ?"
                        + " AND time_zone IS NOT DISTINCT FROM ? AND one_time_at IS NOT DISTINCT FROM ?";
    }

    /**
     * Binds {@link #timingIs}'s parameters from {@code index}.
     *
     * @return the next free index
     */
    private static int bindTiming(PreparedStatement ps, int index, ScheduleTiming timing) throws SQLException {
        if (timing == null) {
            return index;
        }
        String type = timing.triggerType() != null ? timing.triggerType().name() : null;
        ps.setString(index++, type);
        ps.setString(index++, type);
        ps.setString(index++, timing.cronExpression());
        setNullableLong(ps, index++, timing.heartbeatIntervalSeconds());
        ps.setString(index++, timing.timeZone());
        ps.setString(index++, timing.oneTimeAt());
        return index;
    }

    @Override
    public void markCompleted(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason)
            throws IResourceStore.ResourceStoreException {
        complete(scheduleId, expectedFireId, nextFire, disabledReason, null);
    }

    @Override
    public boolean completeIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason,
                                             ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return complete(scheduleId, expectedFireId, nextFire, disabledReason, Objects.requireNonNull(expectedTiming));
    }

    private boolean complete(String scheduleId, String expectedFireId, Instant nextFire, String disabledReason, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        // A disable reason goes into the same fenced statement (see
        // IScheduleStore#markCompleted), never into a second write by id.
        boolean withReason = nextFire == null && disabledReason != null;
        String sql = (nextFire != null ? """
                UPDATE eddi_schedules SET fire_status='PENDING', last_fired=?, fail_count=0,
                    claimed_by=NULL, claimed_at=NULL, fire_id=NULL, next_retry_at=NULL,
                    occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    next_fire=?, updated_at=? WHERE id=?""" : """
                UPDATE eddi_schedules SET fire_status='PENDING', last_fired=?, fail_count=0,
                    claimed_by=NULL, claimed_at=NULL, fire_id=NULL, next_retry_at=NULL,
                    occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    enabled=false, next_fire=NULL, %supdated_at=? WHERE id=?""".formatted(withReason ? "disabled_reason=?, " : ""))
                + fenceOn(expectedFireId) + timingIs(expectedTiming);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            if (nextFire != null) {
                ps.setLong(2, nextFire.toEpochMilli());
                ps.setLong(3, nowMs);
                ps.setString(4, scheduleId);
                bindFence(ps, 5, expectedFireId);
                bindTiming(ps, expectedFireId != null ? 6 : 5, expectedTiming);
            } else {
                int index = 2;
                if (withReason) {
                    ps.setString(index++, disabledReason);
                }
                ps.setLong(index++, nowMs);
                ps.setString(index++, scheduleId);
                bindFence(ps, index, expectedFireId);
                bindTiming(ps, expectedFireId != null ? index + 1 : index, expectedTiming);
            }
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark completed: " + scheduleId, e);
        }
    }

    /**
     * Note what the statement does NOT touch: {@code fail_count} (neither reset nor
     * incremented), {@code last_fired} and {@code next_retry_at}. A skipped turn
     * never ran, so it is neither a success nor a failure — see
     * {@link IScheduleStore#markSkipped}.
     */
    @Override
    public void markSkipped(String scheduleId, String expectedFireId, Instant nextFire) throws IResourceStore.ResourceStoreException {
        skip(scheduleId, expectedFireId, nextFire, null);
    }

    @Override
    public boolean skipIfTimingUnchanged(String scheduleId, String expectedFireId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        return skip(scheduleId, expectedFireId, nextFire, Objects.requireNonNull(expectedTiming));
    }

    private boolean skip(String scheduleId, String expectedFireId, Instant nextFire, ScheduleTiming expectedTiming)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        String sql = """
                UPDATE eddi_schedules SET fire_status='PENDING', claimed_by=NULL, claimed_at=NULL,
                    fire_id=NULL, occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    next_fire=?, updated_at=? WHERE id=?""" + fenceOn(expectedFireId) + timingIs(expectedTiming);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextFire.toEpochMilli());
            ps.setLong(2, nowMs);
            ps.setString(3, scheduleId);
            bindFence(ps, 4, expectedFireId);
            bindTiming(ps, expectedFireId != null ? 5 : 4, expectedTiming);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark skipped: " + scheduleId, e);
        }
    }

    @Override
    public void markFailed(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        String sql = """
                UPDATE eddi_schedules SET fire_status='FAILED', next_retry_at=?,
                    claimed_by=NULL, claimed_at=NULL, fail_count=fail_count+1, updated_at=?
                WHERE id=?""" + fenceOn(expectedFireId);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextRetryAt.toEpochMilli());
            ps.setLong(2, nowMs);
            ps.setString(3, scheduleId);
            bindFence(ps, 4, expectedFireId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to mark failed: " + scheduleId, e);
        }
    }

    @Override
    public void releaseClaim(String scheduleId, String expectedFireId, Instant nextRetryAt) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        String sql = """
                UPDATE eddi_schedules SET fire_status='FAILED', next_retry_at=?,
                    claimed_by=NULL, claimed_at=NULL, updated_at=?
                WHERE id=?""" + fenceOn(expectedFireId);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nextRetryAt.toEpochMilli());
            ps.setLong(2, nowMs);
            ps.setString(3, scheduleId);
            bindFence(ps, 4, expectedFireId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to release claim: " + scheduleId, e);
        }
    }

    @Override
    public void markDeadLettered(String scheduleId, String expectedFireId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        String sql = """
                UPDATE eddi_schedules SET fire_status='DEAD_LETTERED',
                    claimed_by=NULL, claimed_at=NULL, updated_at=?
                WHERE id=?""" + fenceOn(expectedFireId);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            ps.setString(2, scheduleId);
            bindFence(ps, 3, expectedFireId);
            ps.executeUpdate();
            LOGGER.warnf("Schedule %s dead-lettered after max retries", scheduleId);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to dead-letter: " + scheduleId, e);
        }
    }

    @Override
    public void requeueDeadLetter(String scheduleId) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        String sql = """
                UPDATE eddi_schedules SET fire_status='PENDING', fail_count=0, next_retry_at=NULL,
                    claimed_by=NULL, claimed_at=NULL, occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    next_fire=?, updated_at=?
                WHERE id=? AND fire_status='DEAD_LETTERED'
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, nowMs);
            ps.setLong(2, nowMs);
            ps.setString(3, scheduleId);
            int rows = ps.executeUpdate();
            if (rows == 0) {
                throw new IResourceStore.ResourceNotFoundException("Schedule " + scheduleId + " not found or not in DEAD_LETTERED state");
            }
            LOGGER.infof("Requeued dead-lettered schedule %s", sanitize(scheduleId));
        } catch (IResourceStore.ResourceNotFoundException e) {
            throw e;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to requeue: " + scheduleId, e);
        }
    }

    @Override
    public void dismissDeadLetter(String scheduleId, Instant nextFire)
            throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        if (!dismiss(scheduleId, nextFire, null, null)) {
            throw new IResourceStore.ResourceNotFoundException("Schedule " + scheduleId + " not found or not in DEAD_LETTERED state");
        }
        LOGGER.infof("Dismissed dead-lettered schedule %s", sanitize(scheduleId));
    }

    @Override
    public boolean dismissDeadLetterIfTimingUnchanged(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        boolean dismissed = dismiss(scheduleId, nextFire, Objects.requireNonNull(expectedTiming), turnOrigin);
        if (dismissed) {
            LOGGER.infof("Dismissed dead-lettered schedule %s", sanitize(scheduleId));
        }
        return dismissed;
    }

    private boolean dismiss(String scheduleId, Instant nextFire, ScheduleTiming expectedTiming, String turnOrigin)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        long nowMs = Instant.now().toEpochMilli();
        // Conditional on DEAD_LETTERED — see IScheduleStore#dismissDeadLetter.
        String sql = nextFire != null ? """
                UPDATE eddi_schedules SET fire_status='PENDING', fail_count=0, claimed_by=NULL, claimed_at=NULL,
                    fire_id=NULL, next_retry_at=NULL, occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    next_fire=?, updated_at=?
                WHERE id=? AND fire_status='DEAD_LETTERED'""" : """
                UPDATE eddi_schedules SET fire_status='PENDING', fail_count=0, claimed_by=NULL, claimed_at=NULL,
                    fire_id=NULL, next_retry_at=NULL, occurrence_run_id=NULL, occurrence_conversation_id=NULL,
                    enabled=false, next_fire=NULL, updated_at=?
                WHERE id=? AND fire_status='DEAD_LETTERED'""";
        if (turnOrigin != null) {
            String where = "WHERE id=? AND fire_status='DEAD_LETTERED'";
            sql = sql.replace(where, originClause(turnOrigin) + " " + where);
        }
        sql += timingIs(expectedTiming);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int i = 1;
            if (nextFire != null) {
                ps.setLong(i++, nextFire.toEpochMilli());
            }
            ps.setLong(i++, nowMs);
            if (turnOrigin != null) {
                ps.setString(i++, turnOrigin);
            }
            ps.setString(i++, scheduleId);
            bindTiming(ps, i, expectedTiming);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to dismiss dead letter: " + scheduleId, e);
        }
    }

    // ========================= Fire Log =========================

    /**
     * The insert is guarded on the schedule still existing, so a fire log can never
     * be committed for a schedule that has already been deleted.
     * <p>
     * This is the write-side half of the erasure guarantee, and the half that
     * actually closes the window. {@link #deleteWithCascade} removes the logs that
     * exist when it runs and {@link #sweepFireLogsOf} catches those committed
     * before the sweep, but neither can stop a fire that is mid-flight at that
     * moment from inserting its log afterwards — and an erasure is exactly when a
     * schedule is most likely to be mid-fire. That late row would carry the erased
     * user's conversationId with no schedule left to find it by.
     * <p>
     * {@code INSERT ... SELECT ... WHERE EXISTS} makes the row conditional on the
     * schedule being visible to this statement, and PostgreSQL evaluates the
     * subquery under the same snapshot that writes the row: either the schedule row
     * is still there and the log is written, or it is gone and nothing is. A
     * concurrent cascade DELETE takes a row lock the guarded INSERT's EXISTS probe
     * serializes against, so the two cannot both "win". Zero rows written is the
     * correct, expected outcome here, not an error — the fire's own result is
     * returned to the caller regardless.
     * <p>
     * The alternative — a real foreign key with {@code ON DELETE CASCADE} — was not
     * taken: existing deployments already hold fire logs whose schedule is gone
     * (that is the bug being fixed), so {@code ADD CONSTRAINT} would fail on
     * exactly the installs that need it, and it would turn a benign race into a
     * thrown {@code SQLException} on the fire path. The guarded insert needs no
     * schema change and degrades to "no row" instead of "no fire".
     * <p>
     * The post-commit sweep stays: it is still what catches a log written by a
     * replica that had not yet observed the delete.
     */
    @Override
    public void logFire(ScheduleFireLog fireLog) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Casts are explicit so the server can resolve every parameter's type in the
        // SELECT list without help from the target column list, and are the same
        // pattern as the ?::jsonb bindings above.
        String sql = """
                INSERT INTO eddi_schedule_fire_logs (id, schedule_id, fire_id, fire_time, started_at, completed_at,
                    status, instance_id, conversation_id, error_message, attempt_number, cost)
                SELECT ?::varchar, ?::varchar, ?::varchar, ?::bigint, ?::bigint, ?::bigint,
                    ?::varchar, ?::varchar, ?::varchar, ?::text, ?::integer, ?::double precision
                WHERE EXISTS (SELECT 1 FROM eddi_schedules WHERE id = ?)
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, fireLog.id());
            ps.setString(2, fireLog.scheduleId());
            ps.setString(3, fireLog.fireId());
            setNullableEpoch(ps, 4, fireLog.fireTime());
            setNullableEpoch(ps, 5, fireLog.startedAt());
            setNullableEpoch(ps, 6, fireLog.completedAt());
            ps.setString(7, fireLog.status());
            ps.setString(8, fireLog.instanceId());
            ps.setString(9, fireLog.conversationId());
            ps.setString(10, fireLog.errorMessage());
            ps.setInt(11, fireLog.attemptNumber());
            setNullableDouble(ps, 12, fireLog.cost());
            // The guard, bound last so the twelve column parameters keep their indices.
            ps.setString(13, fireLog.scheduleId());
            if (ps.executeUpdate() == 0) {
                LOGGER.debugf("Dropped fire log for schedule %s: the schedule was deleted while it was firing",
                        sanitize(fireLog.scheduleId()));
            }
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to log fire", e);
        }
    }

    @Override
    public List<ScheduleFireLog> readFireLogs(String scheduleId, int limit) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = "SELECT * FROM eddi_schedule_fire_logs WHERE schedule_id = ? ORDER BY started_at DESC LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, scheduleId);
            ps.setInt(2, limit);
            return readFireLogList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read fire logs", e);
        }
    }

    @Override
    public List<ScheduleFireLog> readFailedFireLogs(int limit) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        String sql = """
                SELECT * FROM eddi_schedule_fire_logs
                WHERE status IN ('FAILED', 'DEAD_LETTERED')
                ORDER BY started_at DESC LIMIT ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setInt(1, limit);
            return readFireLogList(ps);
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException("Failed to read failed fire logs", e);
        }
    }

    // ========================= Helpers =========================

    /**
     * Like {@link #readScheduleList}, but one undecodable row is skipped (and
     * named) instead of failing the read: the poll must not be starved of its
     * readable rows — a HITL timeout among them — by a row it could not fire
     * anyway. A failing query still fails the read. A skipped row stays due and
     * keeps its place at the head of the poll order, so the query fetches
     * {@code rawLimit} rows ({@link #UNDECODABLE_ALLOWANCE} beyond the batch) and
     * this stops at {@code batchSize} decoded ones: undecodable rows cannot fill
     * every poll's batch and starve the readable rows behind them.
     */
    private List<ScheduleConfiguration> readDueScheduleList(PreparedStatement ps, int batchSize, int rawLimit) throws SQLException {
        List<ScheduleConfiguration> result = new ArrayList<>();
        int scanned = 0;
        try (ResultSet rs = ps.executeQuery()) {
            while (result.size() < batchSize && rs.next()) {
                scanned++;
                try {
                    result.add(fromResultSet(rs));
                } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
                    LOGGER.warnf("Due schedule %s cannot be decoded — skipped: %s", sanitize(rs.getString("id")),
                            sanitize(e.getMessage()));
                }
            }
        }
        if (result.size() < batchSize && scanned >= rawLimit) {
            LOGGER.errorf("%d undecodable due schedules at the head of the poll order — due rows behind them wait until "
                    + "they are removed", scanned - result.size());
        }
        return result;
    }

    private List<ScheduleConfiguration> readScheduleList(PreparedStatement ps) throws SQLException, IResourceStore.ResourceStoreException {
        List<ScheduleConfiguration> result = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(fromResultSet(rs));
            }
        }
        return result;
    }

    /**
     * The creator's team subjects as a JSON array. {@code null} stays SQL NULL —
     * "no access snapshot was taken" — and is kept distinct from {@code []} ("the
     * creator was in no team"), because the fire-time USE re-check skips rows
     * without one.
     */
    private String serializeTeams(List<String> teams) throws IResourceStore.ResourceStoreException {
        if (teams == null) {
            return null;
        }
        try {
            return TEAMS_MAPPER.writeValueAsString(teams);
        } catch (JsonProcessingException e) {
            throw new IResourceStore.ResourceStoreException("Failed to serialize creator teams", e);
        }
    }

    private List<String> deserializeTeams(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            List<String> teams = TEAMS_MAPPER.readValue(json, new TypeReference<List<String>>() {
            });
            // The JSON literal null parses successfully — to a Java null, which reads as
            // "no snapshot" and would skip the USE re-check. serializeTeams never writes
            // it (no snapshot is SQL NULL), so it can only come from outside; treat it
            // like any other unusable value.
            return teams == null ? List.of() : teams;
        } catch (JsonProcessingException e) {
            // Fail closed, but for this row only. null would mean "no snapshot" and
            // skip the fire-time USE re-check entirely (fail open); throwing, as
            // deserializeMetadata does, would make every listing and the poller's due
            // query fail on one corrupt row. An empty list keeps the check and judges
            // the creator without team shares — the strictest reading of the row.
            LOGGER.warnf("Unreadable creator_teams value on a schedule row — re-checking its creator without team shares: %s",
                    e.getMessage());
            return List.of();
        }
    }

    private ScheduleConfiguration fromResultSet(ResultSet rs) throws SQLException, IResourceStore.ResourceStoreException {
        ScheduleConfiguration config = new ScheduleConfiguration();
        config.setId(rs.getString("id"));
        config.setName(rs.getString("name"));
        config.setAgentId(rs.getString("agent_id"));
        config.setTenantId(rs.getString("tenant_id"));
        config.setUserId(rs.getString("user_id"));

        String triggerType = rs.getString("trigger_type");
        if (triggerType != null) {
            try {
                config.setTriggerType(ScheduleConfiguration.TriggerType.valueOf(triggerType));
            } catch (IllegalArgumentException ignored) {
            }
        }

        config.setCronExpression(rs.getString("cron_expression"));
        long intervalSeconds = rs.getLong("heartbeat_interval_seconds");
        config.setHeartbeatIntervalSeconds(rs.wasNull() ? null : intervalSeconds);
        config.setOneTimeAt(rs.getString("one_time_at"));
        config.setTimeZone(rs.getString("time_zone"));
        config.setMessage(rs.getString("message"));
        config.setEnvironment(rs.getString("environment"));
        config.setAgentVersion(rs.getInt("agent_version"));
        config.setConversationStrategy(rs.getString("conversation_strategy"));
        config.setPersistentConversationId(rs.getString("persistent_conversation_id"));
        config.setOccurrenceRunId(rs.getString("occurrence_run_id"));
        config.setOccurrenceConversationId(rs.getString("occurrence_conversation_id"));
        config.setCreatedBy(rs.getString("created_by"));
        config.setDisabledReason(rs.getString("disabled_reason"));
        config.setCreatorTeams(deserializeTeams(rs.getString("creator_teams")));
        config.setCreatorAdmin(rs.getBoolean("creator_admin"));
        config.setAllowSelfScheduling(rs.getBoolean("allow_self_scheduling"));
        config.setMaxCostPerFire(rs.getDouble("max_cost_per_fire"));
        config.setEnabled(rs.getBoolean("enabled"));
        config.setNextFire(instantFromEpoch(rs, "next_fire"));
        config.setLastFired(instantFromEpoch(rs, "last_fired"));

        String fireStatus = rs.getString("fire_status");
        if (fireStatus != null) {
            try {
                config.setFireStatus(FireStatus.valueOf(fireStatus));
            } catch (IllegalArgumentException ignored) {
            }
        }

        config.setClaimedBy(rs.getString("claimed_by"));
        config.setClaimedAt(instantFromEpoch(rs, "claimed_at"));
        config.setFireId(rs.getString("fire_id"));
        config.setFailCount(rs.getInt("fail_count"));
        config.setNextRetryAt(instantFromEpoch(rs, "next_retry_at"));
        config.setMetadata(deserializeMetadata(rs.getString("metadata")));
        config.setCreatedAt(instantFromEpoch(rs, "created_at"));
        config.setUpdatedAt(instantFromEpoch(rs, "updated_at"));

        return config;
    }

    private String serializeMetadata(Map<String, Object> metadata) throws IResourceStore.ResourceStoreException {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        try {
            return jsonSerialization.serialize(metadata);
        } catch (Exception e) {
            // Fail closed: the metadata carries the HITL contract (hitlType/policy/
            // surface/conversationId). Silently storing null would persist a HITL
            // timeout schedule the poller no longer recognizes and the manual-fire
            // guard no longer protects — worse than failing the write.
            throw new IResourceStore.ResourceStoreException("Failed to serialize schedule metadata", e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> deserializeMetadata(String json) throws IResourceStore.ResourceStoreException {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return jsonSerialization.deserialize(json, Map.class);
        } catch (Exception e) {
            // Fail closed (see serializeMetadata): loading a HITL schedule without its
            // metadata would make it fire wrong / bypass the manual-fire guard.
            throw new IResourceStore.ResourceStoreException("Failed to deserialize schedule metadata", e);
        }
    }

    private List<ScheduleFireLog> readFireLogList(PreparedStatement ps) throws SQLException {
        List<ScheduleFireLog> result = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                result.add(new ScheduleFireLog(rs.getString("id"), rs.getString("schedule_id"), rs.getString("fire_id"),
                        instantFromEpoch(rs, "fire_time"), instantFromEpoch(rs, "started_at"), instantFromEpoch(rs, "completed_at"),
                        rs.getString("status"), rs.getString("instance_id"), rs.getString("conversation_id"), rs.getString("error_message"),
                        rs.getInt("attempt_number"), rs.getDouble("cost")));
            }
        }
        return result;
    }

    private static Instant instantFromEpoch(ResultSet rs, String column) throws SQLException {
        long val = rs.getLong(column);
        return rs.wasNull() ? null : Instant.ofEpochMilli(val);
    }

    private static void setNullableEpoch(PreparedStatement ps, int index, Instant instant) throws SQLException {
        if (instant != null) {
            ps.setLong(index, instant.toEpochMilli());
        } else {
            ps.setNull(index, Types.BIGINT);
        }
    }

    private static void setNullableLong(PreparedStatement ps, int index, Long value) throws SQLException {
        if (value != null) {
            ps.setLong(index, value);
        } else {
            ps.setNull(index, Types.BIGINT);
        }
    }

    private static void setNullableDouble(PreparedStatement ps, int index, double value) throws SQLException {
        if (value != 0.0) {
            ps.setDouble(index, value);
        } else {
            ps.setNull(index, Types.DOUBLE);
        }
    }
}
