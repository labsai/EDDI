/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import java.util.HashSet;
import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * PostgreSQL implementation of {@link IEmailMessageLedger}.
 * <p>
 * {@link #insertIfAbsent} is {@code INSERT … ON CONFLICT DO NOTHING} against
 * the two unique constraints. {@link #claimDue} is one {@code UPDATE} over a
 * {@code FOR UPDATE SKIP LOCKED} selection of due rows, re-checking the state
 * and due time in its own {@code WHERE}: a second sweeper skips the rows the
 * first has locked, and finds them no longer due once it commits.
 * <p>
 * Reply recipients live in {@value #RECIPIENTS_TABLE}, keyed by
 * {@code (row_id, address)}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresEmailMessageLedger implements IEmailMessageLedger {

    private static final Logger LOGGER = Logger.getLogger(PostgresEmailMessageLedger.class);

    static final String TABLE = "email_message_ledger";
    static final String RECIPIENTS_TABLE = "email_reply_recipients";

    /** SQLSTATE of a violated unique constraint. */
    private static final String UNIQUE_VIOLATION = "23505";

    private static final String CREATE_RECIPIENTS_TABLE = """
            CREATE TABLE IF NOT EXISTS email_reply_recipients (
                row_id VARCHAR(64) NOT NULL,
                integration_id VARCHAR(255) NOT NULL,
                conversation_id VARCHAR(255),
                address VARCHAR(320) NOT NULL,
                role VARCHAR(8) NOT NULL,
                position INTEGER NOT NULL DEFAULT 0,
                created_at TIMESTAMP NOT NULL,
                expires_at TIMESTAMP NOT NULL,
                pending_bounce VARCHAR(16),
                PRIMARY KEY (row_id, address)
            )
            """;

    private static final String COLUMNS = "id, integration_id, kind, direction, message_id, conversation_id, source_ref, idempotency_key, "
            + "recipient, state, attempts, next_attempt_at, claim_token, provider_id, last_error, created_at, updated_at, expires_at, "
            + "thread_key, approval_state, content_hash, signed, auth_verdict, review_state, held_at, requester, "
            + "submitted_at, claimed_message_id, notice";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS email_message_ledger (
                id VARCHAR(64) PRIMARY KEY,
                integration_id VARCHAR(255) NOT NULL,
                kind VARCHAR(16) NOT NULL,
                direction VARCHAR(8) NOT NULL,
                message_id VARCHAR(512) NOT NULL,
                conversation_id VARCHAR(255),
                source_ref VARCHAR(255),
                idempotency_key VARCHAR(255) NOT NULL,
                recipient VARCHAR(320),
                state VARCHAR(32) NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                next_attempt_at TIMESTAMP,
                claim_token VARCHAR(64),
                provider_id VARCHAR(255),
                last_error VARCHAR(512),
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP,
                expires_at TIMESTAMP NOT NULL,
                thread_key VARCHAR(64),
                approval_state VARCHAR(64),
                content_hash VARCHAR(64),
                signed BOOLEAN,
                auth_verdict VARCHAR(32),
                review_state VARCHAR(128),
                held_at TIMESTAMP,
                requester VARCHAR(320),
                submitted_at TIMESTAMP,
                claimed_message_id VARCHAR(512),
                notice VARCHAR(128),
                CONSTRAINT uq_email_ledger_idempotency UNIQUE (idempotency_key),
                CONSTRAINT uq_email_ledger_message UNIQUE (integration_id, direction, message_id)
            )
            """;

    /**
     * Columns added after the table first shipped: {@code CREATE TABLE IF NOT
     * EXISTS} leaves an existing table as it is, so each is added here, before the
     * indexes that read it. {@code thread_key}: the thread an OUT row belongs to,
     * for the per-thread reply cap. {@code signed}: whether an OUT row's message
     * left S/MIME-signed (v3 phase C2); null when not known. Each is
     * {@code {column, ddl}}: the DDL runs only when the column is missing, since
     * ALTER TABLE takes its lock before it reads IF NOT EXISTS (see
     * {@link #createSchema}).
     */
    private static final String[][] ADDED_COLUMNS = {
            {"thread_key", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS thread_key VARCHAR(64)"},
            {"approval_state", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS approval_state VARCHAR(64)"},
            {"content_hash", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS content_hash VARCHAR(64)"},
            {"signed", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS signed BOOLEAN"},
            // Held mail (v3 phase C3): the verdict it was held with, and its review.
            {"auth_verdict", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS auth_verdict VARCHAR(32)"},
            {"review_state", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS review_state VARCHAR(128)"},
            {"held_at", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS held_at TIMESTAMP"},
            {"requester", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS requester VARCHAR(320)"},
            {"submitted_at", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS submitted_at TIMESTAMP"},
            {"claimed_message_id", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS claimed_message_id VARCHAR(512)"},
            {"notice", "ALTER TABLE email_message_ledger ADD COLUMN IF NOT EXISTS notice VARCHAR(128)"}};

    /** The same for the recipients table. */
    private static final String[][] ADDED_RECIPIENT_COLUMNS = {
            {"pending_bounce", "ALTER TABLE email_reply_recipients ADD COLUMN IF NOT EXISTS pending_bounce VARCHAR(16)"}};

    private static final String[] INDEXES = {"CREATE INDEX IF NOT EXISTS idx_email_ledger_due ON email_message_ledger (state, next_attempt_at)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_recipient ON email_message_ledger (recipient)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_rate ON email_message_ledger (recipient, kind, created_at)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_expires ON email_message_ledger (expires_at)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_message_id ON email_message_ledger (message_id)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_inbound_sender ON email_message_ledger (integration_id, recipient, kind, created_at)",
            "CREATE INDEX IF NOT EXISTS idx_email_ledger_conversation ON email_message_ledger (conversation_id, kind, created_at)"};

    /**
     * Indexes added after ledgers already held rows: built {@code CONCURRENTLY} in
     * the background ({@link PostgresLateIndexes}), so the build never blocks
     * ledger writes — and with them mail processing — for the length of a plain
     * {@code CREATE INDEX}. Until one exists the query it serves scans: the
     * per-thread reply cap ({@link #countByThreadSince}) and the mail log
     * ({@link #findByIntegration}). A node of an earlier version still runs its DDL
     * unconditionally on first use, which waits for the build and queues writes
     * behind it: docs/email-integration.md (Operations) says not to overlap that
     * with a build.
     */
    static final List<String[]> LATE_INDEXES = List.<String[]>of(
            new String[]{"idx_email_ledger_thread", "email_message_ledger (integration_id, thread_key, kind, created_at)"},
            new String[]{"idx_email_ledger_integration_created", "email_message_ledger (integration_id, created_at DESC, id COLLATE \"C\" DESC)"},
            new String[]{"idx_email_ledger_approval", "email_message_ledger (approval_state, next_attempt_at) WHERE approval_state IS NOT NULL"},
            // Held mail (v3 phase C3): the held queue and the daily caps, by hold time
            new String[]{"idx_email_ledger_held", "email_message_ledger (integration_id, state, created_at)"},
            new String[]{"idx_email_ledger_held_at", "email_message_ledger (integration_id, held_at) WHERE held_at IS NOT NULL"},
            // Send-out (v3 phase C6): rows found by their requester for export and erasure
            new String[]{"idx_email_ledger_requester", "email_message_ledger (requester) WHERE requester IS NOT NULL"},
            // The integration-wide daily turn limit
            new String[]{"idx_email_ledger_submitted", "email_message_ledger (integration_id, submitted_at) WHERE submitted_at IS NOT NULL"},
            // Rows found by the Message-ID their mail names
            new String[]{"idx_email_ledger_claimed_id",
                    "email_message_ledger (claimed_message_id, integration_id) WHERE claimed_message_id IS NOT NULL"});

    /**
     * First half of the advisory-lock key of a late index build (ASCII "emle"). The
     * second half is the index name's hash, so two replicas never build the same
     * index at once.
     */
    private static final int INDEX_LOCK_CLASS = 0x656d6c65;

    /**
     * The recipients table is new with the thread audience, so its indexes are
     * built with it, not in the background; each only when missing.
     */
    private static final String[] RECIPIENT_INDEXES = {
            "CREATE INDEX IF NOT EXISTS idx_email_reply_recipients_conversation ON email_reply_recipients (conversation_id, address)",
            "CREATE INDEX IF NOT EXISTS idx_email_reply_recipients_address ON email_reply_recipients (address)",
            "CREATE INDEX IF NOT EXISTS idx_email_reply_recipients_expires ON email_reply_recipients (expires_at)"};

    /**
     * Resolved lazily: on a MongoDB deployment the datasource bean is inactive, and
     * resolving it at construction aborts the boot (see
     * {@code PostgresOAuthStateStore}).
     */
    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;
    private final AtomicBoolean lateIndexBuildStarted = new AtomicBoolean();
    /** Opened on shutdown: a late index build waiting for its next retry ends. */
    private final CountDownLatch stopping = new CountDownLatch(1);

    /**
     * Where the late index build runs: a virtual thread in production. A test swaps
     * it for a no-op to see the ledger work before the index exists.
     */
    Consumer<Runnable> indexBuildLauncher = task -> Thread.ofVirtual().name("pg-email-ledger-index-build").start(task);

    @Inject
    public PostgresEmailMessageLedger(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    @PreDestroy
    void stopLateIndexBuild() {
        stopping.countDown();
    }

    private Connection connection() throws SQLException {
        createSchema();
        return dataSourceInstance.get().getConnection();
    }

    private synchronized void createSchema() throws SQLException {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresEmailMessageLedger", statement -> {
                Connection connection = statement.getConnection();
                // Only what is missing: even CREATE INDEX IF NOT EXISTS asks for a SHARE lock
                // before it finds the index, and that request queues behind another
                // replica's concurrent late build — and ledger writes queue behind it.
                if (!PostgresLateIndexes.exists(connection, TABLE)) {
                    statement.execute(CREATE_TABLE);
                }
                if (!PostgresLateIndexes.exists(connection, RECIPIENTS_TABLE)) {
                    statement.execute(CREATE_RECIPIENTS_TABLE);
                }
                for (String[] column : ADDED_RECIPIENT_COLUMNS) {
                    if (!PostgresLateIndexes.hasColumn(connection, RECIPIENTS_TABLE, column[0])) {
                        statement.execute(column[1]);
                    }
                }
                for (String index : RECIPIENT_INDEXES) {
                    if (!PostgresLateIndexes.hasIndex(connection, RECIPIENTS_TABLE, indexName(index))) {
                        statement.execute(index);
                    }
                }
                for (String[] column : ADDED_COLUMNS) {
                    if (!PostgresLateIndexes.hasColumn(connection, TABLE, column[0])) {
                        statement.execute(column[1]);
                    }
                }
                for (String index : INDEXES) {
                    if (!PostgresLateIndexes.hasIndex(connection, TABLE, indexName(index))) {
                        statement.execute(index);
                    }
                }
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            LOGGER.errorf(e, "Failed to create the %s schema", TABLE);
            throw e;
        }
        if (lateIndexBuildStarted.compareAndSet(false, true)) {
            DataSource dataSource = dataSourceInstance.get();
            indexBuildLauncher.accept(() -> PostgresLateIndexes.buildWithRetries(dataSource::getConnection, INDEX_LOCK_CLASS, LATE_INDEXES,
                    "email ledger", "Thread reply caps and the mail log scan an integration's rows until then", stopping));
        }
    }

    /**
     * Builds every {@link #LATE_INDEXES} entry once, without the retries (see
     * {@link PostgresLateIndexes#build}).
     */
    void buildLateIndexes() throws SQLException {
        DataSource dataSource = dataSourceInstance.get();
        PostgresLateIndexes.build(dataSource::getConnection, INDEX_LOCK_CLASS, LATE_INDEXES);
    }

    /**
     * {@code pg_index.indisvalid} of a ledger index, or null when it does not
     * exist.
     */
    static Boolean isIndexValid(Connection connection, String indexName) throws SQLException {
        return PostgresLateIndexes.isValid(connection, TABLE, indexName);
    }

    /**
     * The index name in a {@code CREATE INDEX IF NOT EXISTS <name> ON ...}
     * statement.
     */
    static String indexName(String createIndex) {
        String rest = createIndex.substring(createIndex.indexOf("IF NOT EXISTS ") + "IF NOT EXISTS ".length());
        return rest.substring(0, rest.indexOf(' '));
    }

    /**
     * The smallest microsecond at or after {@code instant}: PostgreSQL stores
     * microseconds, and the driver rounds a finer bind value to the nearest one,
     * which would move a bound across a row stored at that microsecond.
     */
    static Instant ceilToMicros(Instant instant) {
        Instant truncated = instant.truncatedTo(ChronoUnit.MICROS);
        return truncated.equals(instant) ? instant : truncated.plus(1, ChronoUnit.MICROS);
    }

    @Override
    public boolean insertIfAbsent(LedgerEntry entry) {
        String sql = "INSERT INTO " + TABLE + " (" + COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            int i = 1;
            statement.setString(i++, entry.id());
            statement.setString(i++, entry.integrationId());
            statement.setString(i++, entry.storedKind());
            statement.setString(i++, entry.direction().name());
            statement.setString(i++, entry.messageId());
            statement.setString(i++, entry.conversationId());
            statement.setString(i++, entry.sourceRef());
            statement.setString(i++, entry.idempotencyKey());
            statement.setString(i++, entry.recipient());
            statement.setString(i++, entry.state().name());
            statement.setInt(i++, entry.attempts());
            statement.setTimestamp(i++, timestamp(entry.nextAttemptAt()));
            statement.setString(i++, entry.claimToken());
            statement.setString(i++, IEmailMessageLedger.cap(entry.providerId(), MAX_PROVIDER_ID));
            statement.setString(i++, IEmailMessageLedger.cap(entry.lastError(), MAX_LAST_ERROR));
            statement.setTimestamp(i++, timestamp(entry.createdAt()));
            statement.setTimestamp(i++, timestamp(entry.updatedAt()));
            statement.setTimestamp(i++, timestamp(entry.expiresAt()));
            statement.setString(i++, entry.threadKey());
            statement.setString(i++, IEmailMessageLedger.cap(entry.approvalState(), MAX_APPROVAL_STATE));
            statement.setString(i++, entry.contentHash());
            setBoolean(statement, i++, entry.signed());
            statement.setString(i++, IEmailMessageLedger.cap(entry.authVerdict(), MAX_AUTH_VERDICT));
            statement.setString(i++, IEmailMessageLedger.cap(entry.review(), MAX_REVIEW));
            statement.setTimestamp(i++, timestamp(entry.heldAt()));
            statement.setString(i++, entry.requester());
            statement.setTimestamp(i++, timestamp(entry.submittedAt()));
            statement.setString(i++, entry.claimedMessageId());
            statement.setString(i, IEmailMessageLedger.cap(entry.notice(), MAX_NOTICE));
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write an email ledger row", e);
        }
    }

    @Override
    public Optional<LedgerEntry> findById(String id) {
        return findOne("id", id);
    }

    @Override
    public Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey) {
        return findOne("idempotency_key", idempotencyKey);
    }

    private Optional<LedgerEntry> findOne(String column, String value) {
        List<LedgerEntry> found = query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE " + column + " = ?", value);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    @Override
    public List<LedgerEntry> claimDue(Kind kind, Instant now, Instant leaseUntil, int limit) {
        String sql = "UPDATE " + TABLE + " SET claim_token = ?, next_attempt_at = ?, attempts = attempts + 1, updated_at = ? " //
                + "WHERE id IN (SELECT id FROM " + TABLE + " WHERE state = 'PENDING' AND kind = ? AND next_attempt_at <= ? " //
                + "ORDER BY next_attempt_at LIMIT ? FOR UPDATE SKIP LOCKED) " //
                + "AND state = 'PENDING' AND next_attempt_at <= ? RETURNING " + COLUMNS;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, UUID.randomUUID().toString());
            statement.setTimestamp(2, timestamp(leaseUntil));
            statement.setTimestamp(3, timestamp(now));
            statement.setString(4, kind.name());
            statement.setTimestamp(5, timestamp(now));
            statement.setInt(6, limit);
            statement.setTimestamp(7, timestamp(now));
            List<LedgerEntry> claimed = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    claimed.add(toEntry(rows));
                }
            }
            return claimed;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim due email ledger rows", e);
        }
    }

    @Override
    public boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Instant now) {
        return complete(id, claimToken, terminal, providerId, lastError, null, now);
    }

    @Override
    public boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Boolean signed, Instant now) {
        if (!terminal.isTerminal()) {
            throw new IllegalArgumentException("complete() needs a terminal state, not " + terminal);
        }
        // COALESCE keeps a known value when this call does not know one.
        String sql = "UPDATE " + TABLE + " SET state = ?, provider_id = ?, last_error = ?, claim_token = NULL, updated_at = ?, "
                + "signed = COALESCE(?, signed) WHERE id = ? AND state = 'PENDING' AND claim_token = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, terminal.name());
            statement.setString(2, IEmailMessageLedger.cap(providerId, MAX_PROVIDER_ID));
            statement.setString(3, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR));
            statement.setTimestamp(4, timestamp(now));
            setBoolean(statement, 5, signed);
            statement.setString(6, id);
            statement.setString(7, claimToken);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to complete an email ledger row", e);
        }
    }

    @Override
    public boolean beginSend(String id, String claimToken, Instant leaseUntil, String note, Instant now) {
        String sql = "UPDATE " + TABLE + " SET next_attempt_at = ?, last_error = ?, updated_at = ? "
                + "WHERE id = ? AND state = 'PENDING' AND claim_token = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(leaseUntil));
            statement.setString(2, IEmailMessageLedger.cap(note, MAX_LAST_ERROR));
            statement.setTimestamp(3, timestamp(now));
            statement.setString(4, id);
            statement.setString(5, claimToken);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to begin the send of an email ledger row", e);
        }
    }

    @Override
    public boolean hold(String id, String claimToken, Instant nextAttemptAt, String reason, Instant now) {
        String sql = "UPDATE " + TABLE + " SET next_attempt_at = ?, last_error = ?, claim_token = NULL, attempts = GREATEST(attempts - 1, 0), "
                + "updated_at = ? WHERE id = ? AND state = 'PENDING' AND claim_token = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(nextAttemptAt));
            statement.setString(2, IEmailMessageLedger.cap(reason, MAX_LAST_ERROR));
            statement.setTimestamp(3, timestamp(now));
            statement.setString(4, id);
            statement.setString(5, claimToken);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to hold an email ledger row", e);
        }
    }

    private static void setBoolean(PreparedStatement statement, int index, Boolean value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.BOOLEAN);
        } else {
            statement.setBoolean(index, value);
        }
    }

    @Override
    public boolean reschedule(String id, String claimToken, Instant nextAttemptAt, String lastError, Instant now) {
        String sql = "UPDATE " + TABLE + " SET next_attempt_at = ?, last_error = ?, claim_token = NULL, updated_at = ? "
                + "WHERE id = ? AND state = 'PENDING' AND claim_token = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(nextAttemptAt));
            statement.setString(2, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR));
            statement.setTimestamp(3, timestamp(now));
            statement.setString(4, id);
            statement.setString(5, claimToken);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to reschedule an email ledger row", e);
        }
    }

    @Override
    public long countCreatedSince(String recipient, Kind kind, Instant since) {
        String sql = "SELECT COUNT(*) FROM " + TABLE + " WHERE recipient = ? AND kind = ? AND created_at >= ? AND state <> 'SUPPRESSED'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, recipient);
            statement.setString(2, kind.name());
            statement.setTimestamp(3, timestamp(since));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count email ledger rows", e);
        }
    }

    @Override
    public long countPending() {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM " + TABLE + " WHERE state = 'PENDING'");
                ResultSet rows = statement.executeQuery()) {
            return rows.next() ? rows.getLong(1) : 0;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count pending email ledger rows", e);
        }
    }

    @Override
    public long deleteExpired(Instant now) {
        try (Connection connection = connection();
                PreparedStatement children = connection.prepareStatement("DELETE FROM " + RECIPIENTS_TABLE + " WHERE expires_at <= ?");
                PreparedStatement statement = connection.prepareStatement("DELETE FROM " + TABLE + " WHERE expires_at <= ?")) {
            children.setTimestamp(1, timestamp(now));
            children.executeUpdate();
            statement.setTimestamp(1, timestamp(now));
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete expired email ledger rows", e);
        }
    }

    @Override
    public Optional<LedgerEntry> findByMessage(String integrationId, Direction direction, String messageId) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ? AND direction = ? AND message_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, direction.name());
            statement.setString(3, messageId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(toEntry(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger", e);
        }
    }

    @Override
    public List<LedgerEntry> findByClaimedMessageId(String integrationId, String messageId, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE
                + " WHERE claimed_message_id = ? AND integration_id = ? AND direction = 'IN' ORDER BY created_at DESC, id DESC LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            statement.setString(2, integrationId);
            statement.setInt(3, limit);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger", e);
        }
    }

    @Override
    public boolean hasAcceptedMail(String integrationId, String messageId) {
        String sql = "SELECT 1 FROM " + TABLE + " WHERE claimed_message_id = ? AND integration_id = ? AND direction = 'IN' "
                + "AND (state IN ('DONE', 'TURN_SUBMITTED') OR last_error = ?) LIMIT 1";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            statement.setString(2, integrationId);
            statement.setString(3, REASON_NOT_ADDRESSED);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger", e);
        }
    }

    @Override
    public boolean rekeyMessage(String id, String messageId, Instant now) {
        String sql = "UPDATE " + TABLE + " SET message_id = ?, updated_at = ? WHERE id = ? AND state = 'RECEIVED' AND direction = 'IN' "
                + "AND review_state IS NULL AND approval_state IS NULL";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, messageId);
            statement.setTimestamp(2, timestamp(now));
            statement.setString(3, id);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                return false;
            }
            throw new IllegalStateException("Failed to change an email ledger row", e);
        }
    }

    @Override
    public void setNotice(String id, String notice, Instant now) {
        String sql = "UPDATE " + TABLE + " SET notice = ?, updated_at = ? WHERE id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, IEmailMessageLedger.cap(notice, MAX_NOTICE));
            statement.setTimestamp(2, timestamp(now));
            statement.setString(3, id);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change an email ledger row", e);
        }
    }

    @Override
    public Optional<LedgerEntry> findOutboundByMessageId(String messageId) {
        List<LedgerEntry> found = query("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE message_id = ? AND direction = 'OUT' LIMIT 1", messageId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    @Override
    public boolean transition(String id, State from, State to, String conversationId, Instant nextAttemptAt, String lastError, boolean countAttempt,
                              Instant now) {
        String sql = "UPDATE " + TABLE + " SET state = ?, next_attempt_at = ?, last_error = ?, updated_at = ?, "
                + "conversation_id = COALESCE(?, conversation_id), attempts = attempts + ?, submitted_at = COALESCE(?, submitted_at) "
                + "WHERE id = ? AND state = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, to.name());
            statement.setTimestamp(2, timestamp(nextAttemptAt));
            statement.setString(3, lastError);
            statement.setTimestamp(4, timestamp(now));
            statement.setString(5, conversationId);
            statement.setInt(6, countAttempt ? 1 : 0);
            statement.setTimestamp(7, to == State.TURN_SUBMITTED && from != State.TURN_SUBMITTED ? timestamp(now) : null);
            statement.setString(8, id);
            statement.setString(9, from.name());
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change an email ledger row", e);
        }
    }

    @Override
    public List<LedgerEntry> findDue(Kind kind, State state, Instant now, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE
                + " WHERE state = ? AND kind = ? AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, state.name());
            statement.setString(2, kind.name());
            statement.setTimestamp(3, timestamp(now));
            statement.setInt(4, limit);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read due email ledger rows", e);
        }
    }

    @Override
    public List<LedgerEntry> findDueResubmissions(String integrationId, Instant now, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ? AND state = 'RECEIVED' AND kind = 'TRIGGER' "
                + "AND (conversation_id IS NOT NULL OR review_state LIKE 'released:%') AND next_attempt_at <= ? ORDER BY next_attempt_at LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setTimestamp(2, timestamp(now));
            statement.setInt(3, limit);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger rows due for resubmission", e);
        }
    }

    @Override
    public boolean postponeSearch(LedgerEntry row, Instant now) {
        String sql = "UPDATE " + TABLE + " SET next_attempt_at = ?, updated_at = ? WHERE id = ? AND state = 'RECEIVED' AND next_attempt_at = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(IEmailMessageLedger.nextSearch(row, now)));
            statement.setTimestamp(2, timestamp(now));
            statement.setString(3, row.id());
            statement.setTimestamp(4, timestamp(row.nextAttemptAt()));
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to postpone an email ledger row", e);
        }
    }

    @Override
    public boolean transitionReview(String id, State from, State to, String review, String authVerdict, String contentHash, Instant nextAttemptAt,
                                    String lastError, Instant expiresAt, Instant now) {
        String sql = "UPDATE " + TABLE + " SET state = ?, review_state = ?, next_attempt_at = ?, last_error = ?, updated_at = ?, "
                + "auth_verdict = COALESCE(?, auth_verdict), content_hash = COALESCE(?, content_hash), "
                + "held_at = CASE WHEN ? THEN ? ELSE held_at END, expires_at = GREATEST(expires_at, COALESCE(?, expires_at)) "
                + "WHERE id = ? AND state = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, to.name());
            statement.setString(2, IEmailMessageLedger.cap(review, MAX_REVIEW));
            statement.setTimestamp(3, timestamp(nextAttemptAt));
            statement.setString(4, IEmailMessageLedger.cap(lastError, MAX_LAST_ERROR));
            statement.setTimestamp(5, timestamp(now));
            statement.setString(6, IEmailMessageLedger.cap(authVerdict, MAX_AUTH_VERDICT));
            statement.setString(7, contentHash);
            statement.setBoolean(8, to == State.HELD);
            statement.setTimestamp(9, timestamp(now));
            statement.setTimestamp(10, timestamp(expiresAt));
            statement.setString(11, id);
            statement.setString(12, from.name());
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change the review of an email ledger row", e);
        }
    }

    @Override
    public List<LedgerEntry> findHeld(String integrationId, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ? AND state = 'HELD' AND kind = 'TRIGGER' "
                + "ORDER BY created_at, id LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setInt(2, limit);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the held email ledger rows", e);
        }
    }

    @Override
    public long countHeldSince(String integrationId, String senderDomain, Boolean aligned, Instant since) {
        boolean byDomain = Boolean.TRUE.equals(aligned) && senderDomain != null;
        String sql = "SELECT COUNT(*) FROM " + TABLE + " WHERE integration_id = ? AND kind = 'TRIGGER' AND held_at >= ?"
                + (Boolean.TRUE.equals(aligned) ? " AND auth_verdict = 'aligned-pass'" : "")
                + (Boolean.FALSE.equals(aligned) ? " AND (auth_verdict IS NULL OR auth_verdict <> 'aligned-pass')" : "")
                + (byDomain ? " AND recipient LIKE ? ESCAPE '\\'" : "");
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setTimestamp(2, timestamp(since));
            if (byDomain) {
                statement.setString(3, "%@" + senderDomain.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_"));
            }
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count held email ledger rows", e);
        }
    }

    @Override
    public boolean transitionApproval(String id, String from, String to, String contentHash, Instant now) {
        String sql = "UPDATE " + TABLE + " SET approval_state = ?, content_hash = COALESCE(?, content_hash), updated_at = ? WHERE id = ? AND "
                + (from == null ? "approval_state IS NULL" : "approval_state = ?");
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, IEmailMessageLedger.cap(to, MAX_APPROVAL_STATE));
            statement.setString(2, contentHash);
            statement.setTimestamp(3, timestamp(now));
            statement.setString(4, id);
            if (from != null) {
                statement.setString(5, from);
            }
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change the approval of an email ledger row", e);
        }
    }

    @Override
    public List<LedgerEntry> findByApprovalState(String approvalState, Instant now, int limit) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE approval_state = ? AND kind = 'TRIGGER' "
                + "AND (next_attempt_at IS NULL OR next_attempt_at <= ?) ORDER BY next_attempt_at NULLS FIRST LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, approvalState);
            statement.setTimestamp(2, timestamp(now));
            statement.setInt(3, limit);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the held email ledger rows", e);
        }
    }

    @Override
    public long countInboundTurns(String integrationId, String sender, Instant since) {
        String sql = "SELECT COUNT(*) FROM " + TABLE + " WHERE integration_id = ? AND kind = 'TRIGGER' "
                + "AND (submitted_at >= ? OR submitted_at IS NULL AND created_at >= ?) AND state IN ('TURN_SUBMITTED', 'DONE')"
                + (sender == null ? "" : " AND recipient = ?");
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setTimestamp(2, timestamp(since));
            statement.setTimestamp(3, timestamp(since));
            if (sender != null) {
                statement.setString(4, sender);
            }
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count inbound email ledger rows", e);
        }
    }

    @Override
    public Optional<LedgerEntry> findInboundTurn(String conversationId, boolean latest) {
        String order = latest ? "created_at DESC, id DESC" : "created_at, id";
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE conversation_id = ? AND kind = 'TRIGGER' AND direction = 'IN' "
                + "AND state IN ('TURN_SUBMITTED', 'DONE') ORDER BY " + order + " LIMIT 1";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, conversationId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(toEntry(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the inbound email ledger row of a conversation", e);
        }
    }

    @Override
    public boolean hasSentReply(String conversationId, String recipient) {
        String sql = "SELECT 1 FROM " + TABLE + " l WHERE l.conversation_id = ? AND l.kind = 'REPLY' AND l.direction = 'OUT' "
                + "AND l.state = 'SENT' AND COALESCE(l.source_ref, '') !~ '^[^|]*[|]pause[|]' AND (l.recipient = ? OR EXISTS (SELECT 1 FROM "
                + RECIPIENTS_TABLE
                + " r WHERE r.row_id = l.id AND r.address = ? AND r.role = 'CC')) LIMIT 1";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, conversationId);
            statement.setString(2, recipient);
            statement.setString(3, recipient);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger replies of a conversation", e);
        }
    }

    @Override
    public long countSentReplies(String conversationId) {
        return count("SELECT COUNT(*) FROM " + TABLE + " WHERE conversation_id = ? AND kind = 'REPLY' AND direction = 'OUT' AND state = 'SENT' "
                + "AND COALESCE(source_ref, '') !~ '^[^|]*[|]pause[|]'",
                conversationId);
    }

    @Override
    public long countSentRepliesTo(String conversationId, String recipient) {
        return count("SELECT COUNT(*) FROM " + TABLE + " l WHERE l.conversation_id = ? AND l.kind = 'REPLY' AND l.direction = 'OUT' "
                + "AND l.state = 'SENT' AND COALESCE(l.source_ref, '') !~ '^[^|]*[|]pause[|]' AND (l.recipient = ? OR EXISTS (SELECT 1 FROM "
                + RECIPIENTS_TABLE
                + " r WHERE r.row_id = l.id AND r.address = ? AND r.role = 'CC'))", conversationId, recipient, recipient);
    }

    @Override
    public Set<String> turnMailIds(String conversationId) {
        return strings("SELECT id FROM " + TABLE + " WHERE conversation_id = ? AND kind = 'TRIGGER' AND direction = 'IN' "
                + "AND state IN ('TURN_SUBMITTED', 'DONE')", false, conversationId);
    }

    @Override
    public Set<String> answeredMailIdsSentTo(String conversationId, String recipient) {
        return strings("SELECT l.source_ref FROM " + TABLE + " l WHERE l.conversation_id = ? AND l.kind = 'REPLY' AND l.direction = 'OUT' "
                + "AND l.state = 'SENT' AND COALESCE(l.source_ref, '') !~ '^[^|]*[|]pause[|]' AND (l.recipient = ? OR EXISTS (SELECT 1 FROM "
                + RECIPIENTS_TABLE
                + " r WHERE r.row_id = l.id AND r.address = ? AND r.role = 'CC'))", true, conversationId, recipient, recipient);
    }

    private Set<String> strings(String sql, boolean sourceRefs, String... parameters) {
        Set<String> found = new LinkedHashSet<>();
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    String value = rows.getString(1);
                    found.add(sourceRefs ? IEmailMessageLedger.inboundIdOf(value) : value);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger turns of a conversation", e);
        }
        return found;
    }

    private long count(String sql, String... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count the email ledger replies of a conversation", e);
        }
    }

    @Override
    public void addReplyRecipients(List<ReplyRecipient> entries) {
        if (entries == null || entries.isEmpty()) {
            return;
        }
        String sql = "INSERT INTO " + RECIPIENTS_TABLE + " (row_id, integration_id, conversation_id, address, role, position, created_at, "
                + "expires_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < entries.size(); i++) {
                ReplyRecipient entry = entries.get(i);
                statement.setString(1, entry.rowId());
                statement.setString(2, entry.integrationId());
                statement.setString(3, entry.conversationId());
                statement.setString(4, entry.address());
                statement.setString(5, entry.role().name());
                statement.setInt(6, i);
                statement.setTimestamp(7, timestamp(entry.createdAt()));
                statement.setTimestamp(8, timestamp(entry.expiresAt()));
                statement.addBatch();
            }
            statement.executeBatch();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write the recipients of an email reply", e);
        }
    }

    @Override
    public List<ReplyRecipient> findReplyRecipients(String rowId) {
        return queryRecipients(
                "SELECT row_id, integration_id, conversation_id, address, role, created_at, expires_at, pending_bounce FROM " + RECIPIENTS_TABLE
                        + " WHERE row_id = ? ORDER BY CASE role WHEN 'TO' THEN 0 ELSE 1 END, position",
                rowId);
    }

    @Override
    public long removeReplyRecipients(String rowId, Collection<String> addresses) {
        if (addresses == null || addresses.isEmpty()) {
            return 0;
        }
        String sql = "DELETE FROM " + RECIPIENTS_TABLE + " WHERE row_id = ? AND address = ?";
        long removed = 0;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (String address : addresses) {
                statement.setString(1, rowId);
                statement.setString(2, address);
                removed += statement.executeUpdate();
            }
            return removed;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to remove recipients of an email reply", e);
        }
    }

    @Override
    public long markReplyRecipientBounced(String rowId, String address) {
        String sql = "UPDATE " + RECIPIENTS_TABLE + " SET role = 'BOUNCED' WHERE row_id = ? AND address = ? AND role = 'CC'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, rowId);
            statement.setString(2, address);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark a recipient of an email reply as bounced", e);
        }
    }

    @Override
    public boolean notePendingBounce(String rowId, String address, String status) {
        String sql = "UPDATE " + RECIPIENTS_TABLE + " SET pending_bounce = ? WHERE row_id = ? AND address = ? AND pending_bounce IS NULL";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, IEmailMessageLedger.cap(status, MAX_PENDING_BOUNCE));
            statement.setString(2, rowId);
            statement.setString(3, address);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to note a report on a recipient of an email reply", e);
        }
    }

    @Override
    public boolean clearPendingBounce(String rowId, String address) {
        String sql = "UPDATE " + RECIPIENTS_TABLE + " SET pending_bounce = NULL WHERE row_id = ? AND address = ? AND pending_bounce IS NOT NULL";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, rowId);
            statement.setString(2, address);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to clear a report on a recipient of an email reply", e);
        }
    }

    @Override
    public List<ReplyRecipient> findPendingBounces(Collection<String> rowIds) {
        if (rowIds == null || rowIds.isEmpty()) {
            return List.of();
        }
        String sql = "SELECT row_id, integration_id, conversation_id, address, role, created_at, expires_at, pending_bounce FROM "
                + RECIPIENTS_TABLE + " WHERE row_id = ANY (?) AND pending_bounce IS NOT NULL ORDER BY row_id, position";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setArray(1, connection.createArrayOf("varchar", rowIds.toArray()));
            return readRecipients(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the recipients of email replies", e);
        }
    }

    @Override
    public List<ReplyRecipient> findReplyRecipientsByAddress(String address) {
        return queryRecipients(
                "SELECT row_id, integration_id, conversation_id, address, role, created_at, expires_at, pending_bounce FROM " + RECIPIENTS_TABLE
                        + " WHERE address = ? ORDER BY created_at, row_id",
                address);
    }

    private List<ReplyRecipient> queryRecipients(String sql, String parameter) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            return readRecipients(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the recipients of email replies", e);
        }
    }

    private static List<ReplyRecipient> readRecipients(PreparedStatement statement) throws SQLException {
        List<ReplyRecipient> result = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                result.add(new ReplyRecipient(rows.getString("row_id"), rows.getString("integration_id"), rows.getString("conversation_id"),
                        rows.getString("address"), RecipientRole.valueOf(rows.getString("role")), instant(rows.getTimestamp("created_at")),
                        instant(rows.getTimestamp("expires_at")), rows.getString("pending_bounce")));
            }
        }
        return result;
    }

    @Override
    public boolean hasSentOut(String integrationId, String recipient) {
        String sql = "SELECT 1 FROM " + TABLE + " WHERE integration_id = ? AND kind = 'SENDOUT' AND direction = 'OUT' AND state = 'SENT' "
                + "AND recipient = ? LIMIT 1";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, recipient);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger send-outs of an integration", e);
        }
    }

    @Override
    public long countByConversationSince(String conversationId, Kind kind, Instant since) {
        String sql = "SELECT COUNT(*) FROM " + TABLE + " WHERE conversation_id = ? AND kind = ? AND created_at >= ? AND state <> 'SUPPRESSED'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, conversationId);
            statement.setString(2, kind.name());
            statement.setTimestamp(3, timestamp(since));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count the email ledger rows of a conversation", e);
        }
    }

    @Override
    public long countByThreadSince(String integrationId, String threadKey, Kind kind, Instant since) {
        if (threadKey == null) {
            return 0;
        }
        String sql = "SELECT COUNT(*) FROM " + TABLE
                + " WHERE integration_id = ? AND thread_key = ? AND kind = ? AND created_at >= ? AND state <> 'SUPPRESSED'";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, threadKey);
            statement.setString(3, kind.name());
            statement.setTimestamp(4, timestamp(since));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count the email ledger rows of a thread", e);
        }
    }

    @Override
    public List<LedgerEntry> findByRecipient(String recipient) {
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE recipient = ? OR requester = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, recipient);
            statement.setString(2, recipient);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read email ledger rows", e);
        }
    }

    @Override
    public boolean hasErasedSendOut(String integrationId, String callDigest) {
        String sql = "SELECT 1 FROM " + TABLE
                + " WHERE integration_id = ? AND thread_key = 'sendout' AND starts_with(idempotency_key, ?) LIMIT 1";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, ERASED_SENDOUT_KEY + callDigest + ":");
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read email ledger rows", e);
        }
    }

    @Override
    public Set<String> sendOutRunsOtherThan(String integrationId, String mailRowId, String run, String recipient) {
        String mail = IEmailMessageLedger.sendOutMail(mailRowId);
        String sql = "SELECT DISTINCT source_ref FROM " + TABLE + " WHERE integration_id = ? AND thread_key = 'sendout' AND kind = 'SENDOUT' "
                + "AND position(? in source_ref) > 0 AND position(? in source_ref) = 0 AND state <> 'SUPPRESSED' "
                + "AND (recipient = ? OR recipient IS NULL)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, mail);
            statement.setString(3, mail + run);
            statement.setString(4, recipient);
            Set<String> runs = new HashSet<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    runs.add(IEmailMessageLedger.sendOutRunOf(rows.getString(1)));
                }
            }
            return runs;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read email ledger rows", e);
        }
    }

    @Override
    public boolean noteSendOutUnconfirmed(String id, String note, Instant now) {
        String sql = "UPDATE " + TABLE + " SET next_attempt_at = NULL, last_error = ?, updated_at = ? "
                + "WHERE id = ? AND kind = 'SENDOUT' AND state = 'PENDING' AND next_attempt_at IS NOT NULL";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, note);
            statement.setTimestamp(2, timestamp(now));
            statement.setString(3, id);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change an email ledger row", e);
        }
    }

    @Override
    public long deleteByRecipient(String recipient) {
        String named = "(recipient = ? OR requester = ?)";
        // Send-out rows are stripped, never removed: see the interface.
        try (Connection connection = connection();
                PreparedStatement strip = connection.prepareStatement("UPDATE " + TABLE
                        + " SET recipient = NULL, requester = NULL, provider_id = NULL, last_error = split_part(last_error, ':', 1), "
                        + "claim_token = ?, idempotency_key = ? || split_part(idempotency_key, ':', 2) || ':' || id WHERE " + named
                        + " AND kind = 'SENDOUT'");
                PreparedStatement children = connection.prepareStatement("DELETE FROM " + RECIPIENTS_TABLE + " WHERE address = ? OR row_id IN "
                        + "(SELECT id FROM " + TABLE + " WHERE " + named + " AND kind <> 'SENDOUT')");
                PreparedStatement statement = connection
                        .prepareStatement("DELETE FROM " + TABLE + " WHERE " + named + " AND kind <> 'SENDOUT'")) {
            strip.setString(1, ERASED_CLAIM);
            strip.setString(2, ERASED_SENDOUT_KEY);
            strip.setString(3, recipient);
            strip.setString(4, recipient);
            int stripped = strip.executeUpdate();
            children.setString(1, recipient);
            children.setString(2, recipient);
            children.setString(3, recipient);
            children.executeUpdate();
            statement.setString(1, recipient);
            statement.setString(2, recipient);
            return stripped + statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete email ledger rows", e);
        }
    }

    @Override
    public LedgerPage findByIntegration(String integrationId, LedgerQuery query) {
        // Ids compare byte-wise (COLLATE "C"), as in MongoDB and the in-memory fake:
        // a locale collation that ignores hyphens would order ties differently.
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ?");
        List<Object> parameters = new ArrayList<>();
        parameters.add(integrationId);
        if (query.direction() != null) {
            sql.append(" AND direction = ?");
            parameters.add(query.direction().name());
        }
        if (query.kind() != null) {
            sql.append(" AND kind = ?");
            parameters.add(query.kind().name());
        }
        if (query.state() != null) {
            sql.append(" AND state = ?");
            parameters.add(query.state().name());
        }
        if (query.reasonCategory() != null) {
            // The whole category (LedgerQuery#inCategory), never a prefix of the text.
            // starts_with, not LIKE: reasons contain '_', which LIKE reads as a wildcard
            // (and not LEFT(n), which counts characters where Java counts UTF-16 units).
            sql.append(" AND (last_error = ? OR starts_with(last_error, ?) OR notice = ?)");
            parameters.add(query.reasonCategory());
            parameters.add(query.reasonCategory() + ":");
            parameters.add(query.reasonCategory());
        }
        if (query.since() != null) {
            sql.append(" AND created_at >= ?");
            parameters.add(timestamp(ceilToMicros(query.since())));
        }
        if (query.until() != null) {
            sql.append(" AND created_at < ?");
            parameters.add(timestamp(ceilToMicros(query.until())));
        }
        if (!query.includeMarkers()) {
            sql.append(" AND (last_error IS NULL OR last_error <> ?)");
            parameters.add(MARKER_REASON);
            sql.append(" AND (kind <> 'SELF_TEST' OR source_ref IS NULL OR source_ref <> ?)");
            parameters.add(SELF_TEST_SLOT_SOURCE);
        }
        if (query.after() != null) {
            sql.append(" AND (created_at < ? OR (created_at = ? AND id COLLATE \"C\" < ?))");
            Timestamp at = timestamp(query.after().createdAt());
            parameters.add(at);
            parameters.add(at);
            parameters.add(query.after().id());
        }
        sql.append(" ORDER BY created_at DESC, id COLLATE \"C\" DESC LIMIT ?");
        parameters.add(query.limit() + 1);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            for (int i = 0; i < parameters.size(); i++) {
                statement.setObject(i + 1, parameters.get(i));
            }
            List<LedgerEntry> readAhead = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    readAhead.add(toEntry(rows));
                }
            }
            return LedgerPage.of(readAhead, query.limit());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list email ledger rows", e);
        }
    }

    @Override
    public Map<String, Long> countInboundByOutcome(String integrationId, Instant since, Instant until) {
        String sql = "SELECT state, last_error, COUNT(*) FROM " + TABLE + " WHERE integration_id = ? AND kind = 'TRIGGER' AND created_at >= ? "
                + "AND created_at < ? AND (last_error IS NULL OR last_error <> ?) GROUP BY state, last_error";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setTimestamp(2, timestamp(ceilToMicros(since)));
            statement.setTimestamp(3, timestamp(ceilToMicros(until)));
            statement.setString(4, MARKER_REASON);
            Map<String, Long> counts = new TreeMap<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    counts.merge(IEmailMessageLedger.outcomeKey(State.valueOf(rows.getString(1)), rows.getString(2)), rows.getLong(3), Long::sum);
                }
            }
            return counts;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count email ledger rows", e);
        }
    }

    private List<LedgerEntry> query(String sql, String parameter) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            List<LedgerEntry> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toEntry(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the email ledger", e);
        }
    }

    private static LedgerEntry toEntry(ResultSet rows) throws SQLException {
        return new LedgerEntry(rows.getString("id"), rows.getString("integration_id"), Kind.of(rows.getString("kind")),
                Direction.valueOf(rows.getString("direction")), rows.getString("message_id"), rows.getString("conversation_id"),
                rows.getString("source_ref"), rows.getString("idempotency_key"), rows.getString("recipient"), State.valueOf(rows.getString("state")),
                rows.getInt("attempts"), instant(rows.getTimestamp("next_attempt_at")), rows.getString("claim_token"), rows.getString("provider_id"),
                rows.getString("last_error"), instant(rows.getTimestamp("created_at")), instant(rows.getTimestamp("updated_at")),
                instant(rows.getTimestamp("expires_at")), rows.getString("thread_key"), rows.getString("approval_state"),
                rows.getString("content_hash"), (Boolean) rows.getObject("signed"), rows.getString("auth_verdict"), rows.getString("review_state"),
                instant(rows.getTimestamp("held_at")), rows.getString("requester"), instant(rows.getTimestamp("submitted_at")),
                rows.getString("claimed_message_id"), rows.getString("notice"));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
