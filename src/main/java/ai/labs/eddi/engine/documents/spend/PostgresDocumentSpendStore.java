/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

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
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL {@link IDocumentSpendStore}: one row per (kind, subject, day).
 * <p>
 * A charge is one {@code INSERT … ON CONFLICT DO UPDATE SET spent_usd =
 * spent_usd + EXCLUDED.spent_usd … RETURNING}: the conflict path takes the row
 * lock and adds to the committed value, so concurrent charges on any node add
 * up exactly. The schema is created on first use (the datasource bean is
 * inactive on a MongoDB deployment, so nothing touches it at construction).
 */
@ApplicationScoped
@DefaultBean
public class PostgresDocumentSpendStore implements IDocumentSpendStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresDocumentSpendStore.class);

    static final String TABLE = "document_spend_days";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS document_spend_days (
                subject_kind VARCHAR(16) NOT NULL,
                subject TEXT NOT NULL,
                day BIGINT NOT NULL,
                spent_usd DOUBLE PRECISION NOT NULL DEFAULT 0,
                calls BIGINT NOT NULL DEFAULT 0,
                PRIMARY KEY (subject_kind, subject, day)
            )
            """;

    /** The charges a bucket took; deleted with the bucket. */
    private static final String CREATE_CHARGES_TABLE = """
            CREATE TABLE IF NOT EXISTS document_spend_charges (
                charge_id TEXT NOT NULL,
                subject_kind VARCHAR(16) NOT NULL,
                subject TEXT NOT NULL,
                day BIGINT NOT NULL,
                PRIMARY KEY (subject_kind, subject, day, charge_id),
                FOREIGN KEY (subject_kind, subject, day) REFERENCES document_spend_days ON DELETE CASCADE
            )
            """;

    private static final String REMEMBER_CHARGE = """
            INSERT INTO document_spend_charges (charge_id, subject_kind, subject, day) VALUES (?, ?, ?, ?)
            ON CONFLICT DO NOTHING
            """;

    private static final String TAKE_BACK = """
            WITH taken AS (
                DELETE FROM document_spend_charges WHERE subject_kind = 'USER' AND day = ? AND charge_id = ?
                RETURNING subject_kind, subject, day
            )
            UPDATE document_spend_days d SET spent_usd = d.spent_usd - ?, calls = d.calls - 1
            FROM taken t WHERE d.subject_kind = t.subject_kind AND d.subject = t.subject AND d.day = t.day
            RETURNING d.subject
            """;

    private static final String CREATE_DAY_INDEX = "CREATE INDEX IF NOT EXISTS idx_document_spend_day ON document_spend_days (day)";

    private static final String ADD = """
            INSERT INTO document_spend_days (subject_kind, subject, day, spent_usd, calls)
            VALUES (?, ?, ?, ?, 1)
            ON CONFLICT (subject_kind, subject, day)
            DO UPDATE SET spent_usd = document_spend_days.spent_usd + EXCLUDED.spent_usd,
                          calls = document_spend_days.calls + 1
            RETURNING spent_usd, calls
            """;

    private static final String DELETE_SUBJECT_EXPIRED = "DELETE FROM document_spend_days WHERE subject_kind = ? AND subject = ? AND day < ?";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;
    private final AtomicLong nextSweepAtMillis = new AtomicLong();

    @Inject
    public PostgresDocumentSpendStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private void createSchema() {
        if (!schemaInitialized) {
            createSchemaLocked();
        }
    }

    private synchronized void createSchemaLocked() {
        if (schemaInitialized) {
            return;
        }
        try (Connection connection = dataSourceInstance.get().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(CREATE_TABLE);
            statement.execute(CREATE_DAY_INDEX);
            statement.execute(CREATE_CHARGES_TABLE);
            schemaInitialized = true;
        } catch (SQLException e) {
            // schemaInitialized stays false, so the next call retries the DDL.
            throw new DocumentSpendStoreException("Could not create the " + TABLE + " schema", e);
        }
    }

    /**
     * The increment and the charge's id in one transaction. The increment comes
     * first (it creates the bucket the id refers to and takes its row lock) and is
     * rolled back when the id turns out to be there already.
     */
    @Override
    public DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
        createSchema();
        double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
        DaySpend after;
        boolean added;
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                after = increment(connection, kind, subject, epochDay, amount);
                added = chargeId == null || remember(connection, chargeId, kind, subject, epochDay);
                if (added) {
                    connection.commit();
                } else {
                    connection.rollback();
                    after = new DaySpend(kind, subject, epochDay, after.spentUsd() - amount, after.calls() - 1);
                }
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
            deleteExpired(connection, kind, subject, oldestRetainedDay);
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not record document spend", e);
        }
        sweepIfDue(oldestRetainedDay);
        return new DayPosting(after, added);
    }

    private static DaySpend increment(Connection connection, SubjectKind kind, String subject, long epochDay, double amount)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(ADD)) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            statement.setLong(3, epochDay);
            statement.setDouble(4, amount);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return new DaySpend(kind, subject, epochDay, rows.getDouble(1), rows.getLong(2));
            }
        }
    }

    private static boolean remember(Connection connection, String chargeId, SubjectKind kind, String subject, long epochDay)
            throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(REMEMBER_CHARGE)) {
            statement.setString(1, chargeId);
            statement.setString(2, kind.name());
            statement.setString(3, subject);
            statement.setLong(4, epochDay);
            return statement.executeUpdate() > 0;
        }
    }

    /**
     * The subject's expired buckets, after the increment has committed: a failure
     * is logged, never thrown, so a caller is not told the charge was lost.
     */
    private static void deleteExpired(Connection connection, SubjectKind kind, String subject, long oldestRetainedDay) {
        try (PreparedStatement statement = connection.prepareStatement(DELETE_SUBJECT_EXPIRED)) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            statement.setLong(3, oldestRetainedDay);
            statement.executeUpdate();
        } catch (SQLException e) {
            LOGGER.debugf("Could not delete expired document spend buckets; retried on a later write: %s", sanitize(e.getMessage()));
        }
    }

    private void sweepIfDue(long oldestRetainedDay) {
        long now = System.currentTimeMillis();
        long due = nextSweepAtMillis.get();
        if (now >= due && nextSweepAtMillis.compareAndSet(due, now + SWEEP_INTERVAL_MILLIS)) {
            try {
                deleteBefore(oldestRetainedDay);
            } catch (DocumentSpendStoreException e) {
                LOGGER.debugf("Document spend sweep failed; retried later: %s", sanitize(e.getMessage()));
            }
        }
    }

    @Override
    public void removeUserCharge(String chargeId, long epochDay, double usd) {
        createSchema();
        double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
        // One transaction: a retry after a failure starts from the charge again.
        try (Connection connection = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                takeBack(connection, chargeId, epochDay, amount);
                connection.commit();
            } catch (SQLException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not take back document spend", e);
        }
    }

    private static void takeBack(Connection connection, String chargeId, long epochDay, double amount) throws SQLException {
        try (PreparedStatement takeBack = connection.prepareStatement(TAKE_BACK);
                PreparedStatement deleteEmpty = connection
                        .prepareStatement("DELETE FROM document_spend_days WHERE subject_kind = 'USER' AND subject = ? AND day = ? AND calls <= 0")) {
            takeBack.setLong(1, epochDay);
            takeBack.setString(2, chargeId);
            takeBack.setDouble(3, amount);
            try (ResultSet rows = takeBack.executeQuery()) {
                if (rows.next()) {
                    deleteEmpty.setString(1, rows.getString(1));
                    deleteEmpty.setLong(2, epochDay);
                    deleteEmpty.executeUpdate();
                }
            }
        }
    }

    @Override
    public double spent(SubjectKind kind, String subject, long epochDay) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection
                        .prepareStatement("SELECT spent_usd FROM document_spend_days WHERE subject_kind = ? AND subject = ? AND day = ?")) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            statement.setLong(3, epochDay);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getDouble(1) : 0.0;
            }
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not read document spend", e);
        }
    }

    @Override
    public void removeCall(SubjectKind kind, String subject, long epochDay) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "UPDATE document_spend_days SET calls = calls - 1 WHERE subject_kind = ? AND subject = ? AND day = ? AND calls > 0")) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            statement.setLong(3, epochDay);
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not give back a counted call", e);
        }
    }

    @Override
    public long deleteBySubject(SubjectKind kind, String subject) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM document_spend_days WHERE subject_kind = ? AND subject = ?")) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not delete document spend", e);
        }
    }

    @Override
    public List<DaySpend> findBySubject(SubjectKind kind, String subject, int max) {
        if (max <= 0) {
            return List.of();
        }
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT day, spent_usd, calls FROM document_spend_days "
                        + "WHERE subject_kind = ? AND subject = ? ORDER BY day DESC LIMIT ?")) {
            statement.setString(1, kind.name());
            statement.setString(2, subject);
            statement.setInt(3, max);
            List<DaySpend> found = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    found.add(new DaySpend(kind, subject, rows.getLong(1), rows.getDouble(2), rows.getLong(3)));
                }
            }
            return found;
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not read document spend", e);
        }
    }

    @Override
    public long deleteBefore(long oldestRetainedDay) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM document_spend_days WHERE day < ?")) {
            statement.setLong(1, oldestRetainedDay);
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new DocumentSpendStoreException("Could not delete expired document spend", e);
        }
    }
}
