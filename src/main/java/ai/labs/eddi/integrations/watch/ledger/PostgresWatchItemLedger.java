/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * PostgreSQL implementation of {@link IWatchItemLedger}: table
 * {@code watch_items}, created on first use. Key columns collate byte-wise, so
 * claims and pages order as in MongoDB. Claims of one integration are
 * serialised by a transaction-scoped advisory lock.
 */
@ApplicationScoped
@DefaultBean
public class PostgresWatchItemLedger implements IWatchItemLedger {

    private static final Logger LOGGER = Logger.getLogger(PostgresWatchItemLedger.class);

    static final String TABLE = "watch_items";

    /** First half of the claim lock key (ASCII "wtch"). */
    private static final int CLAIM_LOCK_CLASS = 0x77746368;

    private static final String[] SCHEMA = {"""
            CREATE TABLE IF NOT EXISTS watch_items (
                integration_id VARCHAR(255) NOT NULL,
                source_id VARCHAR(64) COLLATE "C" NOT NULL,
                item_key VARCHAR(512) COLLATE "C" NOT NULL,
                content_hash VARCHAR(128),
                change_kind VARCHAR(16) NOT NULL,
                title TEXT,
                url TEXT,
                summary TEXT,
                published_at TIMESTAMPTZ,
                updated_at TIMESTAMPTZ,
                categories TEXT[],
                language VARCHAR(35),
                state VARCHAR(16) NOT NULL,
                delivery_id VARCHAR(64),
                claim_token VARCHAR(64),
                claim_deadline TIMESTAMPTZ,
                requeue BOOLEAN NOT NULL DEFAULT FALSE,
                conversation_id VARCHAR(255),
                group_conversation_id VARCHAR(255),
                task_id VARCHAR(255),
                group_id VARCHAR(255),
                attempts INTEGER NOT NULL DEFAULT 0,
                next_attempt_at TIMESTAMPTZ,
                last_error VARCHAR(512),
                first_seen_at TIMESTAMPTZ NOT NULL,
                last_seen_at TIMESTAMPTZ NOT NULL,
                PRIMARY KEY (integration_id, source_id, item_key)
            )
            """,
            "CREATE INDEX IF NOT EXISTS idx_watch_items_state ON watch_items (integration_id, state, first_seen_at, source_id, item_key)",
            "CREATE INDEX IF NOT EXISTS idx_watch_items_claim ON watch_items (integration_id, claim_token)",
            "CREATE INDEX IF NOT EXISTS idx_watch_items_delivery ON watch_items (integration_id, delivery_id)",
            "CREATE INDEX IF NOT EXISTS idx_watch_items_recent ON watch_items (integration_id, first_seen_at DESC, source_id DESC, item_key DESC)",
            "CREATE INDEX IF NOT EXISTS idx_watch_items_seen ON watch_items (integration_id, last_seen_at)",
            "CREATE INDEX IF NOT EXISTS idx_watch_items_pending ON watch_items (state) WHERE state = 'PENDING'"};

    private static final String COLUMNS = "integration_id, source_id, item_key, content_hash, change_kind, title, url, summary, published_at, "
            + "updated_at, categories, language, state, delivery_id, claim_token, claim_deadline, conversation_id, group_conversation_id, "
            + "task_id, group_id, attempts, next_attempt_at, last_error, first_seen_at, last_seen_at";

    private static final String SET_PAYLOAD = "title = ?, url = ?, summary = ?, published_at = ?, updated_at = ?, categories = ?, language = ?";

    /**
     * A row that becomes a delivery of its own again; one parameter, when due.
     */
    private static final String SET_FRESH = "state = 'PENDING', attempts = 0, next_attempt_at = ?, delivery_id = NULL, claim_token = NULL, "
            + "claim_deadline = NULL, requeue = FALSE, last_error = NULL";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresWatchItemLedger(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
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
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresWatchItemLedger", statement -> {
                for (String sql : SCHEMA) {
                    statement.execute(sql);
                }
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            LOGGER.errorf(e, "Failed to create the %s schema", TABLE);
            throw e;
        }
    }

    @Override
    public List<WatchItem> insertIfAbsent(List<WatchItem> items) {
        if (items.isEmpty()) {
            return List.of();
        }
        String sql = "INSERT INTO " + TABLE + " (" + COLUMNS
                + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
        List<WatchItem> written = new ArrayList<>();
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (WatchItem item : items) {
                statement.setString(1, item.integrationId());
                statement.setString(2, item.sourceId());
                statement.setString(3, item.itemKey());
                statement.setString(4, item.contentHash());
                statement.setString(5, item.change().name());
                bindPayload(connection, statement, 6, item.payload());
                statement.setString(13, item.state().name());
                statement.setString(14, item.deliveryId());
                statement.setString(15, item.claimToken());
                statement.setTimestamp(16, timestamp(item.claimDeadline()));
                statement.setString(17, item.conversationId());
                statement.setString(18, item.groupConversationId());
                statement.setString(19, item.taskId());
                statement.setString(20, item.groupId());
                statement.setInt(21, item.attempts());
                statement.setTimestamp(22, timestamp(item.nextAttemptAt()));
                statement.setString(23, item.lastError());
                statement.setTimestamp(24, timestamp(item.firstSeenAt()));
                statement.setTimestamp(25, timestamp(item.lastSeenAt()));
                if (statement.executeUpdate() == 1) {
                    written.add(item);
                }
            }
            return written;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write watch items", e);
        }
    }

    /** Binds the seven payload parameters from {@code first} on. */
    private static void bindPayload(Connection connection, PreparedStatement statement, int first, Payload payload) throws SQLException {
        statement.setString(first, payload.title());
        statement.setString(first + 1, payload.url());
        statement.setString(first + 2, payload.summary());
        statement.setTimestamp(first + 3, timestamp(payload.publishedAt()));
        statement.setTimestamp(first + 4, timestamp(payload.updatedAt()));
        // A text[] element cannot hold NUL, and the sanitizing wrapper does not see
        // array elements.
        statement.setArray(first + 5,
                connection.createArrayOf("text", payload.categories().stream().map(c -> c.replace("\u0000", "")).toArray()));
        statement.setString(first + 6, payload.language());
    }

    @Override
    public Map<String, WatchItem> findKnown(String integrationId, String sourceId, Collection<String> itemKeys) {
        Map<String, String> requested = new LinkedHashMap<>();
        itemKeys.forEach(key -> requested.put(IWatchItemLedger.itemKey(key), key));
        Map<String, WatchItem> found = new LinkedHashMap<>();
        if (requested.isEmpty()) {
            return found;
        }
        String sql = "SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ? AND source_id = ? AND item_key = ANY (?)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, sourceId);
            statement.setArray(3, textArray(connection, requested.keySet()));
            for (WatchItem item : read(statement)) {
                found.put(requested.get(item.itemKey()), item);
            }
            return found;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read watch items", e);
        }
    }

    @Override
    public MarkResult acceptChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                   Instant now) {
        return accept(integrationId, sourceId, itemKey, expectedHash, newHash, payload, now, false);
    }

    @Override
    public MarkResult excludeChange(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                    Instant now) {
        return accept(integrationId, sourceId, itemKey, expectedHash, newHash, payload, now, true);
    }

    private MarkResult accept(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                              Instant now, boolean excluded) {
        String where = " WHERE integration_id = ? AND source_id = ? AND item_key = ?";
        String key = IWatchItemLedger.itemKey(itemKey);
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection
                    .prepareStatement("SELECT state, content_hash FROM " + TABLE + where + " FOR UPDATE")) {
                lock.setString(1, integrationId);
                lock.setString(2, sourceId);
                lock.setString(3, key);
                State state;
                try (ResultSet rows = lock.executeQuery()) {
                    if (!rows.next()) {
                        connection.rollback();
                        return MarkResult.NOT_FOUND;
                    }
                    state = State.valueOf(rows.getString(1));
                    if (!Objects.equals(rows.getString(2), WatchText.cap(expectedHash, MAX_HASH))) {
                        connection.rollback();
                        return MarkResult.STALE;
                    }
                }
                if (excluded && state == State.CLAIMED) {
                    connection.rollback();
                    return MarkResult.BUSY;
                }
                boolean leaves = excluded && state == State.PENDING;
                Payload kept = leaves || state == State.BASELINE || state == State.FILTERED ? payload.stripped() : payload;
                String sql = "UPDATE " + TABLE + " SET content_hash = ?, " + SET_PAYLOAD + ", last_seen_at = GREATEST(last_seen_at, ?)"
                        + (leaves ? ", state = 'FILTERED', delivery_id = NULL, next_attempt_at = NULL, last_error = NULL" : "") + where;
                try (PreparedStatement update = connection.prepareStatement(sql)) {
                    int i = 1;
                    update.setString(i++, WatchText.cap(newHash, MAX_HASH));
                    bindPayload(connection, update, i, kept);
                    i += 7;
                    update.setTimestamp(i++, timestamp(now));
                    update.setString(i++, integrationId);
                    update.setString(i++, sourceId);
                    update.setString(i, key);
                    update.executeUpdate();
                }
                connection.commit();
                return MarkResult.UPDATED;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to accept a watch item change", e);
        }
    }

    @Override
    public MarkResult markChanged(String integrationId, String sourceId, String itemKey, String expectedHash, String newHash, Payload payload,
                                  Instant now) {
        String where = " WHERE integration_id = ? AND source_id = ? AND item_key = ?";
        String key = IWatchItemLedger.itemKey(itemKey);
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection
                    .prepareStatement("SELECT state, content_hash FROM " + TABLE + where + " FOR UPDATE")) {
                lock.setString(1, integrationId);
                lock.setString(2, sourceId);
                lock.setString(3, key);
                State state;
                try (ResultSet rows = lock.executeQuery()) {
                    if (!rows.next()) {
                        connection.rollback();
                        return MarkResult.NOT_FOUND;
                    }
                    state = State.valueOf(rows.getString(1));
                    if (!Objects.equals(rows.getString(2), WatchText.cap(expectedHash, MAX_HASH))) {
                        connection.rollback();
                        return MarkResult.STALE;
                    }
                }
                boolean fresh = state != State.CLAIMED && state != State.PENDING;
                StringBuilder sql = new StringBuilder("UPDATE " + TABLE + " SET content_hash = ?, " + SET_PAYLOAD
                        + ", last_seen_at = GREATEST(last_seen_at, ?)");
                if (state == State.CLAIMED) {
                    sql.append(", requeue = TRUE");
                }
                if (fresh) {
                    sql.append(", ").append(SET_FRESH);
                    // A failed item was never delivered, so it stays NEW.
                    if (state != State.FAILED) {
                        sql.append(", change_kind = 'CHANGED'");
                    }
                }
                try (PreparedStatement update = connection.prepareStatement(sql.append(where).toString())) {
                    int i = 1;
                    update.setString(i++, WatchText.cap(newHash, MAX_HASH));
                    bindPayload(connection, update, i, payload);
                    i += 7;
                    update.setTimestamp(i++, timestamp(now));
                    if (fresh) {
                        update.setTimestamp(i++, timestamp(now));
                    }
                    update.setString(i++, integrationId);
                    update.setString(i++, sourceId);
                    update.setString(i, key);
                    update.executeUpdate();
                }
                connection.commit();
                return state == State.CLAIMED ? MarkResult.QUEUED_AFTER_DELIVERY : MarkResult.UPDATED;
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change a watch item", e);
        }
    }

    @Override
    public long touch(String integrationId, String sourceId, Collection<String> itemKeys, Instant seenAt) {
        if (itemKeys.isEmpty()) {
            return 0;
        }
        String sql = "UPDATE " + TABLE + " SET last_seen_at = GREATEST(last_seen_at, ?) "
                + "WHERE integration_id = ? AND source_id = ? AND item_key = ANY (?)";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(seenAt));
            statement.setString(2, integrationId);
            statement.setString(3, sourceId);
            statement.setArray(4, textArray(connection, itemKeys.stream().map(IWatchItemLedger::itemKey).distinct().toList()));
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to touch watch items", e);
        }
    }

    @Override
    public Optional<Delivery> claim(String integrationId, int maxItems, Instant now, Instant claimDeadline) {
        if (maxItems <= 0) {
            return Optional.empty();
        }
        String token = UUID.randomUUID().toString();
        try (Connection connection = connection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement("SELECT pg_advisory_xact_lock(?, ?)")) {
                    lock.setInt(1, CLAIM_LOCK_CLASS);
                    lock.setInt(2, integrationId.hashCode());
                    lock.execute();
                }
                String deliveryId;
                try (PreparedStatement head = connection.prepareStatement("SELECT delivery_id FROM " + TABLE
                        + " WHERE integration_id = ? AND state = 'PENDING' AND next_attempt_at <= ? "
                        + "ORDER BY first_seen_at, source_id, item_key LIMIT 1")) {
                    head.setString(1, integrationId);
                    head.setTimestamp(2, timestamp(now));
                    try (ResultSet rows = head.executeQuery()) {
                        if (!rows.next()) {
                            connection.rollback();
                            return Optional.empty();
                        }
                        deliveryId = rows.getString(1);
                    }
                }
                boolean retry = deliveryId != null;
                if (!retry) {
                    deliveryId = UUID.randomUUID().toString();
                }
                String selection = retry
                        ? "delivery_id = ? AND state = 'PENDING'"
                        : "(source_id, item_key) IN (SELECT source_id, item_key FROM " + TABLE
                                + " WHERE integration_id = ? AND state = 'PENDING' AND delivery_id IS NULL AND next_attempt_at <= ? "
                                + "ORDER BY first_seen_at, source_id, item_key LIMIT ?) AND state = 'PENDING' AND delivery_id IS NULL";
                String sql = "UPDATE " + TABLE + " SET state = 'CLAIMED', claim_token = ?, claim_deadline = ?, requeue = FALSE, "
                        + "delivery_id = ? WHERE integration_id = ? AND " + selection;
                try (PreparedStatement update = connection.prepareStatement(sql)) {
                    update.setString(1, token);
                    update.setTimestamp(2, timestamp(claimDeadline));
                    update.setString(3, deliveryId);
                    update.setString(4, integrationId);
                    if (retry) {
                        update.setString(5, deliveryId);
                    } else {
                        update.setString(5, integrationId);
                        update.setTimestamp(6, timestamp(now));
                        update.setInt(7, maxItems);
                    }
                    update.executeUpdate();
                }
                List<WatchItem> items;
                try (PreparedStatement select = connection.prepareStatement("SELECT " + COLUMNS + " FROM " + TABLE
                        + " WHERE integration_id = ? AND claim_token = ? ORDER BY first_seen_at, source_id, item_key")) {
                    select.setString(1, integrationId);
                    select.setString(2, token);
                    items = read(select);
                }
                connection.commit();
                return items.isEmpty() ? Optional.empty() : Optional.of(new Delivery(deliveryId, token, items));
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(true);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim watch items", e);
        }
    }

    @Override
    public int complete(String integrationId, String claimToken, DeliveryResult result, Instant now) {
        return update(completeSql(""), result.conversationId(), result.groupConversationId(), result.taskId(), result.groupId(), timestamp(now),
                integrationId, claimToken);
    }

    @Override
    public int completeItem(String integrationId, String claimToken, String sourceId, String itemKey, DeliveryResult result, Instant now) {
        return update(completeSql(" AND source_id = ? AND item_key = ?"), result.conversationId(), result.groupConversationId(),
                result.taskId(), result.groupId(), timestamp(now), integrationId, claimToken, sourceId, IWatchItemLedger.itemKey(itemKey));
    }

    /**
     * One statement: each row decides by its own requeue mark, as it is when the
     * row is locked.
     */
    private static String completeSql(String narrowedTo) {
        return "UPDATE " + TABLE + " SET conversation_id = ?, group_conversation_id = ?, task_id = ?, group_id = ?, "
                + "state = CASE WHEN requeue THEN 'PENDING' ELSE 'DELIVERED' END, "
                + "change_kind = CASE WHEN requeue THEN 'CHANGED' ELSE change_kind END, "
                + "attempts = CASE WHEN requeue THEN 0 ELSE attempts END, "
                + "next_attempt_at = CASE WHEN requeue THEN ? ELSE next_attempt_at END, "
                + "delivery_id = CASE WHEN requeue THEN NULL ELSE delivery_id END, "
                + "claim_token = NULL, claim_deadline = NULL, requeue = FALSE, last_error = NULL "
                + "WHERE integration_id = ? AND claim_token = ? AND state = 'CLAIMED'" + narrowedTo;
    }

    @Override
    public int release(String integrationId, String claimToken, Instant nextAttemptAt, String reason) {
        String sql = "UPDATE " + TABLE + " SET state = 'PENDING', claim_token = NULL, claim_deadline = NULL, requeue = FALSE, "
                + "next_attempt_at = ?, last_error = ?, delivery_id = CASE WHEN attempts > 0 THEN delivery_id ELSE NULL END "
                + "WHERE integration_id = ? AND claim_token = ? AND state = 'CLAIMED'";
        return update(sql, timestamp(nextAttemptAt), WatchText.cap(reason, MAX_ERROR), integrationId, claimToken);
    }

    @Override
    public int reschedule(String integrationId, String claimToken, Instant nextAttemptAt, String lastError) {
        String sql = "UPDATE " + TABLE + " SET state = 'PENDING', claim_token = NULL, claim_deadline = NULL, requeue = FALSE, "
                + "next_attempt_at = ?, last_error = ?, attempts = attempts + 1 "
                + "WHERE integration_id = ? AND claim_token = ? AND state = 'CLAIMED'";
        return update(sql, timestamp(nextAttemptAt), WatchText.cap(lastError, MAX_ERROR), integrationId, claimToken);
    }

    @Override
    public int fail(String integrationId, String claimToken, String lastError, Instant now) {
        return update(failSql(""), timestamp(now), WatchText.cap(lastError, MAX_ERROR), integrationId, claimToken);
    }

    @Override
    public int failItem(String integrationId, String claimToken, String sourceId, String itemKey, String lastError, Instant now) {
        return update(failSql(" AND source_id = ? AND item_key = ?"), timestamp(now), WatchText.cap(lastError, MAX_ERROR), integrationId,
                claimToken, sourceId, IWatchItemLedger.itemKey(itemKey));
    }

    private static String failSql(String narrowedTo) {
        return "UPDATE " + TABLE + " SET state = CASE WHEN requeue THEN 'PENDING' ELSE 'FAILED' END, "
                + "attempts = CASE WHEN requeue THEN 0 ELSE attempts + 1 END, "
                + "next_attempt_at = CASE WHEN requeue THEN ? ELSE next_attempt_at END, "
                + "delivery_id = CASE WHEN requeue THEN NULL ELSE delivery_id END, "
                + "last_error = CASE WHEN requeue THEN NULL ELSE ? END, claim_token = NULL, claim_deadline = NULL, requeue = FALSE "
                + "WHERE integration_id = ? AND claim_token = ? AND state = 'CLAIMED'" + narrowedTo;
    }

    @Override
    public int recoverExpired(String integrationId, Instant now, Instant nextAttemptAt, int maxAttempts) {
        // fresh: the row changed while claimed and has used its last attempt.
        // spent: it used its last attempt. Otherwise it waits for a retry.
        String fresh = "(requeue AND attempts + 1 >= ?)";
        String spent = "(NOT requeue AND attempts + 1 >= ?)";
        String sql = "UPDATE " + TABLE + " SET state = CASE WHEN " + spent + " THEN 'FAILED' ELSE 'PENDING' END, "
                + "attempts = CASE WHEN " + fresh + " THEN 0 ELSE attempts + 1 END, "
                + "next_attempt_at = CASE WHEN " + fresh + " THEN CAST(? AS timestamptz) ELSE CAST(? AS timestamptz) END, "
                + "delivery_id = CASE WHEN " + fresh + " THEN NULL ELSE delivery_id END, "
                + "last_error = CASE WHEN " + fresh + " THEN NULL ELSE ? END, claim_token = NULL, claim_deadline = NULL, requeue = FALSE "
                + "WHERE integration_id = ? AND state = 'CLAIMED' AND claim_deadline <= ?";
        return update(sql, maxAttempts, maxAttempts, maxAttempts, timestamp(now), timestamp(nextAttemptAt), maxAttempts, maxAttempts,
                CLAIM_EXPIRED, integrationId, timestamp(now));
    }

    @Override
    public boolean redeliver(String integrationId, String sourceId, String itemKey, Instant now) {
        String sql = "UPDATE " + TABLE + " SET " + SET_FRESH
                + " WHERE integration_id = ? AND source_id = ? AND item_key = ? AND state <> 'CLAIMED'";
        return update(sql, timestamp(now), integrationId, sourceId, IWatchItemLedger.itemKey(itemKey)) == 1;
    }

    @Override
    public int dropPending(String integrationId, String sourceId) {
        return update("UPDATE " + TABLE + " SET state = 'BASELINE', summary = NULL, updated_at = NULL, categories = NULL, language = NULL, "
                + "delivery_id = NULL, next_attempt_at = NULL, last_error = NULL WHERE integration_id = ? AND source_id = ? AND state = 'PENDING'",
                integrationId, sourceId);
    }

    @Override
    public long countPending(String integrationId) {
        return count("SELECT COUNT(*) FROM " + TABLE + " WHERE integration_id = ? AND state = 'PENDING'", integrationId);
    }

    @Override
    public long countPending() {
        return count("SELECT COUNT(*) FROM " + TABLE + " WHERE state = 'PENDING'");
    }

    @Override
    public int failOverflow(String integrationId, int cap) {
        String sql = "UPDATE " + TABLE + " SET state = 'FAILED', last_error = ? WHERE integration_id = ? AND state = 'PENDING' "
                + "AND (source_id, item_key) IN (SELECT source_id, item_key FROM " + TABLE + " WHERE integration_id = ? AND state = 'PENDING' "
                + "ORDER BY first_seen_at DESC, source_id DESC, item_key DESC OFFSET ?)";
        return update(sql, BACKLOG_OVERFLOW, integrationId, integrationId, Math.max(0, cap));
    }

    @Override
    public ItemPage page(String integrationId, ItemQuery query) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM " + TABLE + " WHERE integration_id = ?");
        List<Object> parameters = new ArrayList<>();
        parameters.add(integrationId);
        if (query.sourceId() != null) {
            sql.append(" AND source_id = ?");
            parameters.add(query.sourceId());
        }
        if (query.state() != null) {
            sql.append(" AND state = ?");
            parameters.add(query.state().name());
        }
        if (query.after() != null) {
            sql.append(" AND (first_seen_at, source_id, item_key) < (?, ?, ?)");
            parameters.add(timestamp(query.after().firstSeenAt()));
            parameters.add(query.after().sourceId());
            parameters.add(query.after().itemKey());
        }
        sql.append(" ORDER BY first_seen_at DESC, source_id DESC, item_key DESC LIMIT ?");
        parameters.add(query.limit() + 1);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql.toString())) {
            bind(statement, parameters.toArray());
            return ItemPage.of(read(statement), query.limit());
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list watch items", e);
        }
    }

    @Override
    public long deleteExpired(String integrationId, Instant cutoff, Map<String, Instant> lastListedBySource) {
        Instant limit = WatchText.millis(cutoff);
        String base = "DELETE FROM " + TABLE + " WHERE integration_id = ? AND state <> 'CLAIMED' AND last_seen_at < ?";
        long removed = 0;
        try (Connection connection = connection()) {
            try (PreparedStatement removedSources = connection.prepareStatement(base + " AND NOT (source_id = ANY (?))")) {
                removedSources.setString(1, integrationId);
                removedSources.setTimestamp(2, timestamp(limit));
                removedSources.setArray(3, textArray(connection, lastListedBySource.keySet()));
                removed += removedSources.executeUpdate();
            }
            try (PreparedStatement live = connection.prepareStatement(base + " AND source_id = ?")) {
                for (Map.Entry<String, Instant> source : lastListedBySource.entrySet()) {
                    Instant listed = WatchText.millis(source.getValue());
                    if (listed != null) {
                        live.setString(1, integrationId);
                        live.setTimestamp(2, timestamp(listed.isBefore(limit) ? listed : limit));
                        live.setString(3, source.getKey());
                        removed += live.executeUpdate();
                    }
                }
            }
            return removed;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to delete expired watch items", e);
        }
    }

    @Override
    public void delete(String integrationId) {
        update("DELETE FROM " + TABLE + " WHERE integration_id = ?", integrationId);
    }

    private int update(String sql, Object... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to change watch items", e);
        }
    }

    private long count(String sql, Object... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            bind(statement, parameters);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count watch items", e);
        }
    }

    private static void bind(PreparedStatement statement, Object[] parameters) throws SQLException {
        for (int i = 0; i < parameters.length; i++) {
            Object value = parameters[i];
            if (value instanceof String text) {
                statement.setString(i + 1, text);
            } else if (value instanceof Timestamp at) {
                statement.setTimestamp(i + 1, at);
            } else {
                statement.setObject(i + 1, value);
            }
        }
    }

    private static Array textArray(Connection connection, Collection<String> values) throws SQLException {
        return connection.createArrayOf("text", values.stream().map(v -> v.replace("\u0000", "")).toArray());
    }

    private static List<WatchItem> read(PreparedStatement statement) throws SQLException {
        List<WatchItem> result = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                Array categories = rows.getArray("categories");
                Payload payload = new Payload(rows.getString("title"), rows.getString("url"), rows.getString("summary"),
                        instant(rows.getTimestamp("published_at")), instant(rows.getTimestamp("updated_at")),
                        categories == null ? null : List.of((String[]) categories.getArray()), rows.getString("language"));
                result.add(new WatchItem(rows.getString("integration_id"), rows.getString("source_id"), rows.getString("item_key"),
                        rows.getString("content_hash"), Change.valueOf(rows.getString("change_kind")), payload,
                        State.valueOf(rows.getString("state")), rows.getString("delivery_id"), rows.getString("claim_token"),
                        instant(rows.getTimestamp("claim_deadline")), rows.getString("conversation_id"),
                        rows.getString("group_conversation_id"), rows.getString("task_id"), rows.getString("group_id"), rows.getInt("attempts"),
                        instant(rows.getTimestamp("next_attempt_at")), rows.getString("last_error"), instant(rows.getTimestamp("first_seen_at")),
                        instant(rows.getTimestamp("last_seen_at"))));
            }
        }
        return result;
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(WatchText.millis(instant));
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
