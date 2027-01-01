/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * PostgreSQL implementation of {@link IIngestionBudgetStore}: one row per
 * budget window in {@code rag_ingestion_budgets}.
 *
 * <p>
 * {@link #reserve} is one {@code INSERT ... ON CONFLICT DO UPDATE ... WHERE
 * spent + amount <= limit RETURNING spent}. The conflict path takes the row
 * lock and re-evaluates the {@code WHERE} against the committed value, so two
 * reservers on two nodes cannot both take the last of a budget; no row comes
 * back when the reservation does not fit. A first reservation of a window races
 * only with another insert of the same key, which the primary key turns into
 * the conflict path.
 */
@ApplicationScoped
@DefaultBean
public class PostgresIngestionBudgetStore implements IIngestionBudgetStore {

    static final String TABLE = "rag_ingestion_budgets";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS rag_ingestion_budgets (
                budget_key TEXT PRIMARY KEY,
                spent BIGINT NOT NULL,
                expires_at TIMESTAMPTZ NOT NULL
            )
            """;

    /**
     * A table created before the column carried its zone: its times were written as
     * UTC wall-clock times, and are read back as such.
     */
    private static final String MIGRATE_EXPIRES_AT = """
            DO $$
            BEGIN
                -- to_regclass resolves the name as the ALTER below does, through the
                -- search path: a namesake in another schema is not this table.
                IF EXISTS (SELECT 1 FROM pg_attribute
                           WHERE attrelid = to_regclass('rag_ingestion_budgets') AND attname = 'expires_at'
                             AND atttypid = 'timestamp without time zone'::regtype) THEN
                    ALTER TABLE rag_ingestion_budgets
                        ALTER COLUMN expires_at TYPE TIMESTAMPTZ USING expires_at AT TIME ZONE 'UTC';
                END IF;
            END $$
            """;

    private static final String ZONELESS_EXPIRES_AT = "SELECT 1 FROM pg_attribute "
            + "WHERE attrelid = to_regclass('rag_ingestion_budgets') AND attname = 'expires_at' "
            + "AND atttypid = 'timestamp without time zone'::regtype";

    private static final String RESERVE = """
            INSERT INTO rag_ingestion_budgets (budget_key, spent, expires_at)
            VALUES (?, ?, ?)
            ON CONFLICT (budget_key) DO UPDATE SET spent = rag_ingestion_budgets.spent + EXCLUDED.spent,
                expires_at = GREATEST(rag_ingestion_budgets.expires_at, EXCLUDED.expires_at)
            WHERE rag_ingestion_budgets.spent + EXCLUDED.spent <= ?
            RETURNING spent
            """;

    private static final String RELEASE = "UPDATE rag_ingestion_budgets SET spent = GREATEST(0, spent - ?) WHERE budget_key = ?";

    private static final String READ = "SELECT spent FROM rag_ingestion_budgets WHERE budget_key = ?";

    private static final String SWEEP = "DELETE FROM rag_ingestion_budgets WHERE expires_at < ?";

    /** How often a reservation also removes windows that are over. */
    static final Duration SWEEP_INTERVAL = Duration.ofMinutes(10);

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;
    private volatile Instant nextSweep = Instant.MIN;

    @Inject
    public PostgresIngestionBudgetStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    /** Resolved lazily, so a MongoDB deployment never touches the datasource. */
    private Connection connection() throws SQLException {
        ensureSchema();
        return dataSourceInstance.get().getConnection();
    }

    void ensureSchema() {
        // Read without the lock once the schema is in place: every reservation passes
        // through here, and only the first must wait.
        if (schemaInitialized) {
            return;
        }
        createSchema();
    }

    private void createSchema() {
        try {
            PostgresSchema.runOnceOrUseExisting(dataSourceInstance.get(), TABLE, TABLE,
                    List.of("budget_key", "spent", "expires_at"), statement -> {
                        statement.execute(CREATE_TABLE);
                        statement.execute(MIGRATE_EXPIRES_AT);
                    });
            // A role without DDL rights gets this far on an existing table, migrated or
            // not: a zoneless column would shift every expiry by the session's zone.
            if (expiresAtIsZoneless()) {
                throw new IllegalStateException(TABLE + ".expires_at is a timestamp without a time zone and could not "
                        + "be migrated; run: ALTER TABLE " + TABLE + " ALTER COLUMN expires_at TYPE TIMESTAMPTZ "
                        + "USING expires_at AT TIME ZONE 'UTC'");
            }
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create the " + TABLE + " table", e);
        }
    }

    private boolean expiresAtIsZoneless() throws SQLException {
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(ZONELESS_EXPIRES_AT);
                ResultSet rows = statement.executeQuery()) {
            return rows.next();
        }
    }

    @Override
    public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
        if (amount <= 0) {
            return true;
        }
        if (amount > limit) {
            return false;
        }
        sweepIfDue();
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(RESERVE)) {
            statement.setString(1, budgetKey);
            statement.setLong(2, amount);
            statement.setObject(3, OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC));
            statement.setLong(4, limit);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to reserve ingestion budget", e);
        }
    }

    @Override
    public void release(String budgetKey, long amount) {
        if (amount <= 0) {
            return;
        }
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(RELEASE)) {
            statement.setLong(1, amount);
            statement.setString(2, budgetKey);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to release ingestion budget", e);
        }
    }

    @Override
    public long spent(String budgetKey) {
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(READ)) {
            statement.setString(1, budgetKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read ingestion budget", e);
        }
    }

    /**
     * Removes windows that are over, at most every {@link #SWEEP_INTERVAL}. The
     * window is part of the key, so a row past its window is never read again; this
     * only keeps the table from growing by one row per source and day.
     */
    private void sweepIfDue() {
        Instant now = Instant.now();
        if (now.isBefore(nextSweep)) {
            return;
        }
        nextSweep = now.plus(SWEEP_INTERVAL);
        try (Connection connection = connection(); PreparedStatement statement = connection.prepareStatement(SWEEP)) {
            statement.setObject(1, OffsetDateTime.ofInstant(now, ZoneOffset.UTC));
            statement.executeUpdate();
        } catch (SQLException | RuntimeException e) {
            // Housekeeping only.
        }
    }
}
