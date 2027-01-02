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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IWatchStateStore}: tables
 * {@code watch_source_state}, {@code watch_usage}, {@code watch_costs} and
 * {@code watch_notices}, created on first use.
 */
@ApplicationScoped
@DefaultBean
public class PostgresWatchStateStore implements IWatchStateStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresWatchStateStore.class);

    static final String SOURCES = "watch_source_state";
    static final String USAGE = "watch_usage";
    static final String NOTICES = "watch_notices";
    static final String COSTS = "watch_costs";

    private static final String[] SCHEMA = {"""
            CREATE TABLE IF NOT EXISTS watch_source_state (
                integration_id VARCHAR(255) NOT NULL,
                source_id VARCHAR(64) NOT NULL,
                source_url TEXT,
                etag TEXT,
                last_modified VARCHAR(128),
                baselined_at TIMESTAMPTZ,
                last_listed_at TIMESTAMPTZ,
                last_polled_at TIMESTAMPTZ,
                failures INTEGER NOT NULL DEFAULT 0,
                backoff_until TIMESTAMPTZ,
                last_error VARCHAR(512),
                stopped BOOLEAN NOT NULL DEFAULT FALSE,
                possible_gap_at TIMESTAMPTZ,
                tdm_reservation TEXT,
                new_address BOOLEAN NOT NULL DEFAULT FALSE,
                PRIMARY KEY (integration_id, source_id)
            )
            """, """
            CREATE TABLE IF NOT EXISTS watch_usage (
                integration_id VARCHAR(255) PRIMARY KEY,
                budget_day VARCHAR(10) NOT NULL,
                deliveries INTEGER NOT NULL DEFAULT 0
            )
            """, """
            CREATE TABLE IF NOT EXISTS watch_notices (
                integration_id VARCHAR(255) NOT NULL,
                notice_key VARCHAR(255) NOT NULL,
                created_at TIMESTAMPTZ NOT NULL,
                PRIMARY KEY (integration_id, notice_key)
            )
            """, """
            CREATE TABLE IF NOT EXISTS watch_costs (
                integration_id VARCHAR(255) NOT NULL,
                ref_id VARCHAR(255) NOT NULL,
                kind VARCHAR(8) NOT NULL,
                started_at TIMESTAMPTZ NOT NULL,
                counted_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                spend_day VARCHAR(10),
                day_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                checked_at TIMESTAMPTZ,
                closed BOOLEAN NOT NULL DEFAULT FALSE,
                PRIMARY KEY (integration_id, ref_id)
            )
            """, "CREATE INDEX IF NOT EXISTS idx_watch_costs_open ON watch_costs (integration_id, closed, checked_at)",
            "CREATE INDEX IF NOT EXISTS idx_watch_costs_started ON watch_costs (started_at)"};

    private static final String COLUMNS = "integration_id, source_id, source_url, etag, last_modified, baselined_at, last_listed_at, "
            + "last_polled_at, failures, backoff_until, last_error, stopped, possible_gap_at, tdm_reservation, "
            + "new_address";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresWatchStateStore(Instance<DataSource> dataSourceInstance) {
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
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresWatchStateStore", statement -> {
                for (String sql : SCHEMA) {
                    statement.execute(sql);
                }
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            LOGGER.errorf(e, "Failed to create the %s schema", SOURCES);
            throw e;
        }
    }

    @Override
    public Optional<SourceState> readSource(String integrationId, String sourceId) {
        List<SourceState> found = sources("SELECT " + COLUMNS + " FROM " + SOURCES + " WHERE integration_id = ? AND source_id = ?",
                integrationId, sourceId);
        return found.isEmpty() ? Optional.empty() : Optional.of(found.get(0));
    }

    @Override
    public List<SourceState> listSources(String integrationId) {
        return sources("SELECT " + COLUMNS + " FROM " + SOURCES + " WHERE integration_id = ? ORDER BY source_id COLLATE \"C\"", integrationId);
    }

    private List<SourceState> sources(String sql, String... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            List<SourceState> result = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(new SourceState(rows.getString("integration_id"), rows.getString("source_id"), rows.getString("source_url"),
                            rows.getString("etag"), rows.getString("last_modified"), instant(rows.getTimestamp("baselined_at")),
                            instant(rows.getTimestamp("last_listed_at")), instant(rows.getTimestamp("last_polled_at")), rows.getInt("failures"),
                            instant(rows.getTimestamp("backoff_until")), rows.getString("last_error"), rows.getBoolean("stopped"),
                            instant(rows.getTimestamp("possible_gap_at")), rows.getString("tdm_reservation"), rows.getBoolean("new_address")));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the watch source state", e);
        }
    }

    @Override
    public void saveSource(SourceState state) {
        String sql = "INSERT INTO " + SOURCES + " (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) "
                + "ON CONFLICT (integration_id, source_id) DO UPDATE SET source_url = EXCLUDED.source_url, etag = EXCLUDED.etag, "
                + "last_modified = EXCLUDED.last_modified, baselined_at = EXCLUDED.baselined_at, last_listed_at = EXCLUDED.last_listed_at, "
                + "last_polled_at = EXCLUDED.last_polled_at, failures = EXCLUDED.failures, backoff_until = EXCLUDED.backoff_until, "
                + "last_error = EXCLUDED.last_error, stopped = EXCLUDED.stopped, possible_gap_at = EXCLUDED.possible_gap_at, "
                + "tdm_reservation = EXCLUDED.tdm_reservation, new_address = EXCLUDED.new_address";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, state.integrationId());
            statement.setString(2, state.sourceId());
            statement.setString(3, state.sourceUrl());
            statement.setString(4, state.etag());
            statement.setString(5, state.lastModified());
            statement.setTimestamp(6, timestamp(state.baselinedAt()));
            statement.setTimestamp(7, timestamp(state.lastListedAt()));
            statement.setTimestamp(8, timestamp(state.lastPolledAt()));
            statement.setInt(9, state.failures());
            statement.setTimestamp(10, timestamp(state.backoffUntil()));
            statement.setString(11, state.lastError());
            statement.setBoolean(12, state.stopped());
            statement.setTimestamp(13, timestamp(state.possibleGapAt()));
            statement.setString(14, state.tdmReservation());
            statement.setBoolean(15, state.newAddress());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to write the watch source state", e);
        }
    }

    @Override
    public Optional<DailyUsage> readUsage(String integrationId) {
        String sql = "SELECT budget_day, deliveries FROM " + USAGE + " WHERE integration_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next()
                        ? Optional.of(new DailyUsage(LocalDate.parse(rows.getString(1)), rows.getInt(2)))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the watch usage", e);
        }
    }

    @Override
    public boolean tryReserveDelivery(String integrationId, LocalDate day, int dailyCap) {
        if (dailyCap <= 0) {
            return false;
        }
        String sql = "INSERT INTO " + USAGE + " AS u (integration_id, budget_day, deliveries) VALUES (?, ?, 1) "
                + "ON CONFLICT (integration_id) DO UPDATE SET budget_day = EXCLUDED.budget_day, "
                + "deliveries = CASE WHEN u.budget_day = EXCLUDED.budget_day THEN u.deliveries + 1 ELSE 1 END "
                + "WHERE u.budget_day < EXCLUDED.budget_day OR (u.budget_day = EXCLUDED.budget_day AND u.deliveries < ?) RETURNING deliveries";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, day.toString());
            statement.setInt(3, dailyCap);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to reserve a watch delivery", e);
        }
    }

    @Override
    public void releaseDelivery(String integrationId, LocalDate day) {
        update("Failed to give back a watch delivery",
                "UPDATE " + USAGE + " SET deliveries = deliveries - 1 WHERE integration_id = ? AND budget_day = ? AND deliveries > 0",
                integrationId, day.toString());
    }

    private static final String COST_COLUMNS = "integration_id, ref_id, kind, started_at, counted_usd, spend_day, day_usd, checked_at, closed";

    @Override
    public void trackCost(String integrationId, String refId, CostKind kind, Instant startedAt) {
        try (Connection connection = connection();
                PreparedStatement statement = connection.prepareStatement(
                        "INSERT INTO " + COSTS + " (integration_id, ref_id, kind, started_at) VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING")) {
            statement.setString(1, integrationId);
            statement.setString(2, refId);
            statement.setString(3, kind.name());
            statement.setTimestamp(4, timestamp(WatchText.millis(startedAt)));
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to track a watch cost", e);
        }
    }

    @Override
    public Optional<TrackedCost> readCost(String integrationId, String refId) {
        String sql = "SELECT " + COST_COLUMNS + " FROM " + COSTS + " WHERE integration_id = ? AND ref_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, refId);
            return costs(statement).stream().findFirst();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read a watch cost", e);
        }
    }

    @Override
    public List<TrackedCost> openCosts(String integrationId, int limit) {
        String sql = "SELECT " + COST_COLUMNS + " FROM " + COSTS + " WHERE integration_id = ? AND closed = FALSE "
                + "ORDER BY checked_at ASC NULLS FIRST, ref_id COLLATE \"C\" LIMIT ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setInt(2, limit);
            return costs(statement);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to list watch costs", e);
        }
    }

    private static List<TrackedCost> costs(PreparedStatement statement) throws SQLException {
        List<TrackedCost> result = new ArrayList<>();
        try (ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                String day = rows.getString("spend_day");
                result.add(new TrackedCost(rows.getString("integration_id"), rows.getString("ref_id"), CostKind.valueOf(rows.getString("kind")),
                        instant(rows.getTimestamp("started_at")), rows.getDouble("counted_usd"), day == null ? null : LocalDate.parse(day),
                        rows.getDouble("day_usd"), instant(rows.getTimestamp("checked_at")), rows.getBoolean("closed")));
            }
        }
        return result;
    }

    @Override
    public boolean bookCost(String integrationId, String refId, double countedUsd, double totalUsd, LocalDate day) {
        String sql = "UPDATE " + COSTS + " SET counted_usd = ?, "
                + "day_usd = CASE WHEN spend_day IS NULL OR spend_day < ? THEN ? ELSE day_usd + ? END, "
                + "spend_day = CASE WHEN spend_day IS NULL OR spend_day < ? THEN ? ELSE spend_day END "
                + "WHERE integration_id = ? AND ref_id = ? AND counted_usd = ?";
        double delta = totalUsd - countedUsd;
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setDouble(1, totalUsd);
            statement.setString(2, day.toString());
            statement.setDouble(3, delta);
            statement.setDouble(4, delta);
            statement.setString(5, day.toString());
            statement.setString(6, day.toString());
            statement.setString(7, integrationId);
            statement.setString(8, refId);
            statement.setDouble(9, countedUsd);
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to book a watch cost", e);
        }
    }

    @Override
    public void markCostChecked(String integrationId, String refId, Instant now, boolean closed) {
        String sql = "UPDATE " + COSTS + " SET checked_at = ?, closed = ? WHERE integration_id = ? AND ref_id = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setTimestamp(1, timestamp(WatchText.millis(now)));
            statement.setBoolean(2, closed);
            statement.setString(3, integrationId);
            statement.setString(4, refId);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to mark a watch cost", e);
        }
    }

    @Override
    public double spentOn(String integrationId, LocalDate day) {
        String sql = "SELECT COALESCE(SUM(day_usd), 0) FROM " + COSTS + " WHERE integration_id = ? AND spend_day = ?";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, day.toString());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getDouble(1) : 0.0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the watch spend", e);
        }
    }

    @Override
    public void deleteClosedCosts(String integrationId, LocalDate today) {
        update("Failed to delete closed watch costs",
                "DELETE FROM " + COSTS + " WHERE integration_id = ? AND closed = TRUE AND (spend_day IS NULL OR spend_day < ?)",
                integrationId, today.toString());
    }

    @Override
    public void purgeCosts(Instant startedBefore, LocalDate today) {
        try (Connection connection = connection();
                PreparedStatement statement = connection
                        .prepareStatement("DELETE FROM " + COSTS + " WHERE started_at < ? AND (spend_day IS NULL OR spend_day < ?)")) {
            statement.setTimestamp(1, timestamp(startedBefore));
            statement.setString(2, today.toString());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to purge watch costs", e);
        }
    }

    @Override
    public boolean claimNotice(String integrationId, String noticeKey, Instant now) {
        String sql = "INSERT INTO " + NOTICES + " (integration_id, notice_key, created_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING";
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, integrationId);
            statement.setString(2, noticeKey);
            statement.setTimestamp(3, timestamp(WatchText.millis(now)));
            return statement.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to claim a watch notice", e);
        }
    }

    @Override
    public void deleteSource(String integrationId, String sourceId) {
        update("Failed to delete a watch source state", "DELETE FROM " + SOURCES + " WHERE integration_id = ? AND source_id = ?",
                integrationId, sourceId);
    }

    @Override
    public void delete(String integrationId) {
        for (String table : new String[]{SOURCES, USAGE, NOTICES, COSTS}) {
            update("Failed to delete the watch state", "DELETE FROM " + table + " WHERE integration_id = ?", integrationId);
        }
    }

    private void update(String failure, String sql, String... parameters) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException(failure, e);
        }
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
