/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Builds indexes that arrive after a table already holds rows with
 * {@code CREATE INDEX CONCURRENTLY}, which does not block writes, the way
 * {@code PostgresAuditStore} builds its late indexes. Used by the email ledger
 * and the Agent Health event store. Each build holds a session advisory lock,
 * so replicas starting together do not build the same index twice; an index an
 * interrupted build left INVALID is dropped and rebuilt, and a build that ends
 * INVALID is retried rather than trusted.
 */
public final class PostgresLateIndexes {

    private static final Logger LOGGER = Logger.getLogger(PostgresLateIndexes.class);

    /**
     * Delays before the first retries of a build that failed; later ones are
     * {@link #delayMillis slow}.
     */
    static final long[] RETRY_DELAYS_MILLIS = {30_000L, 120_000L, 600_000L};
    /** The first delay after {@link #RETRY_DELAYS_MILLIS}; it doubles from here. */
    static final long SLOW_RETRY_MILLIS = 1_800_000L;
    /** The longest delay between two retries: four attempts a day. */
    static final long MAX_RETRY_MILLIS = 21_600_000L;

    @FunctionalInterface
    public interface ConnectionSource {
        Connection get() throws SQLException;
    }

    /**
     * Waits before a retry; a test counts the waits instead of sitting them out.
     */
    @FunctionalInterface
    interface Pause {
        /** @return true when the application is stopping: no further attempt */
        boolean stoppedDuring(long millis) throws InterruptedException;
    }

    private PostgresLateIndexes() {
    }

    /**
     * Builds every {@code {name, "table (columns)"}} entry and keeps retrying until
     * it succeeds or {@code stop} opens: a few times soon, then ever more slowly,
     * at most every {@link #MAX_RETRY_MILLIS}. One WARN says that the build has
     * become slow to retry; each later failure is one INFO line, so an index that
     * cannot be built costs a handful of lines a day.
     *
     * @param stop
     *            opened when the application stops ({@code @PreDestroy})
     */
    public static void buildWithRetries(ConnectionSource connections, int lockClass, List<String[]> indexes, String what, String withoutThem,
                                        CountDownLatch stop) {
        buildWithRetries(connections, lockClass, indexes, what, withoutThem, millis -> stop.await(millis, TimeUnit.MILLISECONDS));
    }

    /**
     * How long to wait after the failed attempt with this index, counted from 0.
     */
    static long delayMillis(int attempt) {
        if (attempt < RETRY_DELAYS_MILLIS.length) {
            return RETRY_DELAYS_MILLIS[attempt];
        }
        // Capped before the shift, so no number of attempts can overflow it.
        int doublings = Math.min(attempt - RETRY_DELAYS_MILLIS.length, 10);
        return Math.min(SLOW_RETRY_MILLIS << doublings, MAX_RETRY_MILLIS);
    }

    static void buildWithRetries(ConnectionSource connections, int lockClass, List<String[]> indexes, String what, String withoutThem,
                                 Pause pause) {
        for (int attempt = 0;; attempt++) {
            try {
                build(connections, lockClass, indexes);
                if (attempt > RETRY_DELAYS_MILLIS.length) {
                    LOGGER.infof("Built the %s indexes at attempt %d", what, attempt + 1);
                }
                return;
            } catch (SQLException | RuntimeException e) {
                long delay = delayMillis(attempt);
                String state = e instanceof SQLException sql ? sql.getSQLState() : null;
                try {
                    // Asked before the failure is logged: a build cut off by the shutdown is no
                    // failure worth a line.
                    if (pause.stoppedDuring(0)) {
                        return;
                    }
                    if (attempt == RETRY_DELAYS_MILLIS.length) {
                        LOGGER.warnf("Could not build the %s indexes %s (%s, SQLState %s). %s; retrying in %d minutes, then up to every %d hours.",
                                what, indexes.stream().map(index -> index[0]).toList(), e.getMessage(), state, withoutThem,
                                TimeUnit.MILLISECONDS.toMinutes(delay), TimeUnit.MILLISECONDS.toHours(MAX_RETRY_MILLIS));
                    } else {
                        LOGGER.infof("%s index build failed (%s, SQLState %s); retrying in %d s", what, e.getMessage(), state, delay / 1000);
                    }
                    if (pause.stoppedDuring(delay)) {
                        return;
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    public static void build(ConnectionSource connections, int lockClass, List<String[]> indexes) throws SQLException {
        try (Connection conn = connections.get()) {
            conn.setAutoCommit(true); // CREATE INDEX CONCURRENTLY refuses to run inside a transaction
            for (String[] index : indexes) {
                String name = index[0];
                // The index's own table, resolved like the CREATE below resolves it: the
                // validity check and the repair DROP stay on that table's index, never a
                // same-named one of another schema.
                String table = index[1].substring(0, index[1].indexOf(' '));
                int key = name.hashCode();
                if (!tryLock(conn, lockClass, key)) {
                    throw new SQLException("another instance is building " + name, "55P03");
                }
                try (Statement stmt = conn.createStatement()) {
                    if (Boolean.FALSE.equals(isValid(conn, table, name))) {
                        LOGGER.infof("Rebuilding index %s, left invalid by an interrupted build", name);
                        stmt.execute("DROP INDEX CONCURRENTLY IF EXISTS " + quoted(schemaOf(conn, table)) + "." + name);
                    }
                    stmt.execute("CREATE INDEX CONCURRENTLY IF NOT EXISTS " + name + " ON " + index[1]);
                    if (!Boolean.TRUE.equals(isValid(conn, table, name))) {
                        throw new SQLException("index " + name + " is not valid after its build", "55000");
                    }
                } finally {
                    unlock(conn, lockClass, key);
                }
            }
        }
    }

    /**
     * Whether a relation (table or index) of that name exists in the search path.
     */
    public static boolean exists(Connection conn, String relation) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT to_regclass(?) IS NOT NULL")) {
            ps.setString(1, relation);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    /**
     * Whether {@code table} (resolved through the search path) has a live column
     * named {@code column}.
     */
    static boolean hasColumn(Connection conn, String table, String column) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass(?) AND attname = ? AND attnum > 0 AND NOT attisdropped")) {
            ps.setString(1, table);
            ps.setString(2, column);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * Whether {@code table} (resolved through the search path) has an index named
     * {@code indexName}. Not {@code to_regclass(indexName)}: that also finds a
     * same-named index of another schema's table.
     */
    public static boolean hasIndex(Connection conn, String table, String indexName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE i.indrelid = to_regclass(?) AND c.relname = ?")) {
            ps.setString(1, table);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    /**
     * {@code pg_index.indisvalid} of {@code table}'s index named {@code indexName},
     * or null when that table has none.
     */
    public static Boolean isValid(Connection conn, String table, String indexName) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT i.indisvalid FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid WHERE i.indrelid = to_regclass(?) AND c.relname = ?")) {
            ps.setString(1, table);
            ps.setString(2, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? rs.getBoolean(1) : null;
            }
        }
    }

    /** The schema {@code table} resolves to through the search path. */
    static String schemaOf(Connection conn, String table) throws SQLException {
        try (PreparedStatement ps = conn
                .prepareStatement("SELECT n.nspname FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace WHERE c.oid = to_regclass(?)")) {
            ps.setString(1, table);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new SQLException("table " + table + " does not exist", "42P01");
                }
                return rs.getString(1);
            }
        }
    }

    private static String quoted(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    private static boolean tryLock(Connection conn, int lockClass, int key) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_try_advisory_lock(?, ?)")) {
            ps.setInt(1, lockClass);
            ps.setInt(2, key);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getBoolean(1);
            }
        }
    }

    private static void unlock(Connection conn, int lockClass, int key) {
        try (PreparedStatement ps = conn.prepareStatement("SELECT pg_advisory_unlock(?, ?)")) {
            ps.setInt(1, lockClass);
            ps.setInt(2, key);
            ps.execute();
        } catch (SQLException e) {
            LOGGER.warnf("Could not release the index build lock: %s", e.getMessage());
        }
    }
}
