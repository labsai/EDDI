/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code org_id} column of a PostgreSQL org table (plan §5.2, §8.1, §8.3).
 * <p>
 * <b>Writes.</b> Every {@code INSERT} into an org table names {@code org_id}
 * and binds {@link #stampValue()}. The column's {@code DEFAULT 'default'} only
 * serves old nodes during a rolling upgrade; the enablement drops it (plan
 * §5.3), so an insert that relies on it would then fail.
 * <p>
 * <b>Reads.</b> Every statement on an org table appends {@link Predicate#sql()}
 * to its {@code WHERE} clause and binds it with {@link Predicate#bind}. Take
 * one {@link #predicate()} per statement: it captures the marker state once, so
 * the fragment and its bind always agree. Before the marker the fragment is
 * empty and binds nothing, so every statement is exactly what it was; from the
 * marker on it is {@code AND org_id = ?}.
 * <p>
 * Both read the binding with {@link OrgContext#require()}: an unbound caller is
 * counted and named as a fallback in single mode and refused in multi mode,
 * whether or not a predicate is added.
 * <p>
 * The connection-epoch assertion and the org-including conflict targets of plan
 * §8.3 come with row-level security and the marker switch (Phase 3).
 */
public final class OrgSql {

    private static final Logger LOGGER = Logger.getLogger(OrgSql.class);

    /** The org column of every org table. */
    public static final String ORG_ID_COLUMN = "org_id";

    /** The column definition {@link #ensureOrgColumn} adds. */
    static final String COLUMN_DEFINITION = ORG_ID_COLUMN + " TEXT NOT NULL DEFAULT '" + OrgId.DEFAULT.value() + "'";

    /**
     * The {@code lock_timeout} of one attempt to add the column (plan §5.2). While
     * an attempt waits for its {@code ACCESS EXCLUSIVE} lock, every later query on
     * the table queues behind it, so an attempt is short.
     */
    static final int LOCK_TIMEOUT_SECONDS = 1;
    static final String LOCK_TIMEOUT = LOCK_TIMEOUT_SECONDS + "s";
    static final int MAX_ADD_COLUMN_ATTEMPTS = 4;
    /**
     * The first pause after a lock timeout; each further one doubles it, plus up to
     * half again of jitter. The pauses let the queries queued behind the attempt
     * drain, and the jitter keeps nodes that start together from retrying in
     * lockstep.
     * <p>
     * The worst case for one table is about 7 seconds, however many columns it is
     * missing, and a schema step adds columns to at most two tables, so a node that
     * gives up holds the step's advisory lock for about 13 seconds. The nodes that
     * start with it take the lock one after another, and each waits for it at most
     * {@code PostgresSchema.LOCK_TIMEOUT_SECONDS} (60). While a table stays locked,
     * four nodes can give up in turn before a fifth stops waiting: up to five
     * replicas that start together each get to try. A sixth may fail on the
     * advisory lock instead. Once one node has added the column, the others find it
     * and do not wait at all.
     */
    static final long FIRST_RETRY_PAUSE_MILLIS = 250;
    /** SQLSTATE {@code lock_not_available}: the lock timeout expired. */
    static final String LOCK_NOT_AVAILABLE = "55P03";
    /** SQLSTATE {@code insufficient_privilege}: the role may not run the DDL. */
    public static final String INSUFFICIENT_PRIVILEGE = "42501";
    /** How {@link #ensureOrgColumn} pauses; tests replace it. */
    static LongConsumer pause = OrgSql::sleep;

    private static final Pattern TABLE_NAME = Pattern.compile("[a-z_][a-z0-9_]*");
    private static final Pattern ADD_COLUMN = Pattern
            .compile("ALTER TABLE ([a-z_][a-z0-9_]*) ADD COLUMN IF NOT EXISTS (([a-z_][a-z0-9_]*) [^,;]+)");

    private static final Predicate NONE = new Predicate(null);

    private OrgSql() {
    }

    /** The org to bind for {@code org_id} in an {@code INSERT}. */
    public static String stampValue() {
        return OrgContext.require().value();
    }

    /**
     * The org predicate of one statement, captured now.
     *
     * @see Predicate
     */
    public static Predicate predicate() {
        OrgId org = OrgContext.require();
        return OrgLayout.predicatesActive() ? new Predicate(org.value()) : NONE;
    }

    /**
     * The {@code org_id} predicate of one statement: an empty fragment that binds
     * nothing before the marker, {@code AND org_id = ?} after it.
     */
    public static final class Predicate {

        private final String org;

        private Predicate(String org) {
            this.org = org;
        }

        /**
         * True from the marker on, when {@link #sql()} is not empty. For the clauses
         * that are not a {@code WHERE} condition, such as an upsert's
         * {@code ON CONFLICT ... DO UPDATE ... WHERE}.
         */
        public boolean active() {
            return org != null;
        }

        /** Appended to a {@code WHERE} clause that already has a condition. */
        public String sql() {
            return org == null ? "" : " AND " + ORG_ID_COLUMN + " = ?";
        }

        /**
         * {@link #sql()} for a statement with a join or an {@code UPDATE ... FROM},
         * where an unqualified {@code org_id} would be ambiguous once the predicate is
         * active.
         *
         * @param alias
         *            a plain table name or alias
         */
        public String sql(String alias) {
            if (alias == null || !TABLE_NAME.matcher(alias).matches()) {
                throw new IllegalArgumentException("not a plain alias: " + alias);
            }
            return org == null ? "" : " AND " + alias + "." + ORG_ID_COLUMN + " = ?";
        }

        /**
         * For a statement that has no {@code WHERE} clause: empty before the marker, so
         * the statement stays exactly what it was, and {@code WHERE org_id = ?} after
         * it. Only for a statement that adds no condition of its own.
         */
        public String where() {
            return org == null ? "" : " WHERE " + ORG_ID_COLUMN + " = ?";
        }

        /**
         * The condition on an {@code ON CONFLICT ... DO UPDATE SET ...} clause,
         * appended after its last assignment. Empty before the marker. After it, a
         * conflict with another org's row updates nothing instead of overwriting it:
         * the key is still global until the org-including unique keys (plan B.2), so
         * the row it collides with may belong to anyone. The statement then reports
         * zero rows, which the caller turns into an error.
         *
         * @param table
         *            the table the statement inserts into, as named in its
         *            {@code INSERT INTO}
         */
        public String conflictGuard(String table) {
            if (table == null || !TABLE_NAME.matcher(table).matches()) {
                throw new IllegalArgumentException("not a plain table name: " + table);
            }
            return org == null ? "" : " WHERE " + table + "." + ORG_ID_COLUMN + " = EXCLUDED." + ORG_ID_COLUMN;
        }

        /**
         * Binds the predicate at {@code index}.
         *
         * @return the next free parameter index: {@code index} itself when nothing was
         *         bound
         */
        public int bind(PreparedStatement statement, int index) throws SQLException {
            if (org == null) {
                return index;
            }
            statement.setString(index, org);
            return index + 1;
        }
    }

    /**
     * Adds {@code org_id TEXT NOT NULL DEFAULT 'default'} to {@code table} unless
     * it is there (plan §5.2).
     * <p>
     * The catalog is read first, because {@code ADD COLUMN IF NOT EXISTS} takes the
     * {@code ACCESS EXCLUSIVE} lock even when the column exists. On PostgreSQL 11
     * and later the change is metadata-only: it rewrites nothing and holds the lock
     * only briefly. Each attempt runs in its own transaction with
     * {@code SET LOCAL lock_timeout}, so the timeout does not stay on the pooled
     * connection. An attempt that times out on the lock is retried after a growing
     * pause, in which the queries that queued behind it run. An interrupted thread
     * does not retry.
     * <p>
     * Any other failure, and running out of attempts, is thrown: every insert names
     * the column, so starting without it would only fail every write later. A role
     * that may not alter the table is told what its owner has to run.
     *
     * @throws SQLException
     *             when the column could not be added
     */
    public static void ensureOrgColumn(Connection connection, String table) throws SQLException {
        ensureOrgColumn(connection, table, new String[0]);
    }

    /**
     * {@link #ensureOrgColumn(Connection, String)} for a table that got other
     * columns since its first release as well: whatever is missing is added in one
     * {@code ALTER TABLE}, so the table is locked once, and not at all when nothing
     * is missing.
     *
     * @param addColumnStatements
     *            the other columns, each as
     *            {@code ALTER TABLE <table> ADD COLUMN IF NOT EXISTS <name> <type>}
     */
    public static void ensureOrgColumn(Connection connection, String table, String... addColumnStatements) throws SQLException {
        Objects.requireNonNull(connection, "connection");
        if (table == null || !TABLE_NAME.matcher(table).matches()) {
            throw new IllegalArgumentException("not a plain table name: " + table);
        }
        List<String> missing = new ArrayList<>();
        List<String> definitions = new ArrayList<>();
        List<String> statements = new ArrayList<>();
        for (String statement : addColumnStatements) {
            Matcher column = ADD_COLUMN.matcher(statement);
            if (!column.matches() || !table.equals(column.group(1))) {
                throw new IllegalArgumentException("not a plain ADD COLUMN IF NOT EXISTS for " + table + ": " + statement);
            }
            if (!hasColumn(connection, table, column.group(3))) {
                missing.add(column.group(3));
                definitions.add(column.group(2));
                statements.add(statement);
            }
        }
        if (!hasColumn(connection, table, ORG_ID_COLUMN)) {
            missing.add(ORG_ID_COLUMN);
            definitions.add(COLUMN_DEFINITION);
            statements.add(addColumnStatement(table));
        }
        if (missing.isEmpty()) {
            return;
        }
        String columns = String.join(", ", missing);
        String addColumns = "ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS " + String.join(", ADD COLUMN IF NOT EXISTS ", definitions);
        boolean autoCommit = connection.getAutoCommit();
        SQLException failure = null;
        try {
            connection.setAutoCommit(false);
            for (int attempt = 1;; attempt++) {
                try (Statement statement = connection.createStatement()) {
                    statement.execute("SET LOCAL lock_timeout = '" + LOCK_TIMEOUT + "'");
                    statement.execute(addColumns);
                    connection.commit();
                    LOGGER.infof("Added to %s: %s", table, columns);
                    return;
                } catch (SQLException e) {
                    rollbackKeeping(connection, e);
                    if (INSUFFICIENT_PRIVILEGE.equals(e.getSQLState())) {
                        failure = notPermitted(table, missing, statements, e);
                        throw failure;
                    }
                    if (!LOCK_NOT_AVAILABLE.equals(e.getSQLState()) || attempt >= MAX_ADD_COLUMN_ATTEMPTS) {
                        failure = e;
                        throw e;
                    }
                    long pauseMillis = retryPauseMillis(attempt);
                    LOGGER.warnf("Adding %s to %s timed out waiting for its lock (attempt %d of %d), retrying in %d ms",
                            columns, table, attempt, MAX_ADD_COLUMN_ATTEMPTS, pauseMillis);
                    pause.accept(pauseMillis);
                    if (Thread.currentThread().isInterrupted()) {
                        // the thread is asked to stop, and the pauses would no longer pause
                        failure = e;
                        throw e;
                    }
                }
            }
        } finally {
            restoreAutoCommit(connection, autoCommit, failure);
        }
    }

    /**
     * The pause after the {@code attempt}-th lock timeout: doubling, with jitter.
     */
    static long retryPauseMillis(int attempt) {
        long base = FIRST_RETRY_PAUSE_MILLIS << Math.min(attempt - 1, 4);
        return base + ThreadLocalRandom.current().nextLong(base / 2 + 1);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The statement that adds the column, as an operator can run it. */
    public static String addColumnStatement(String table) {
        return "ALTER TABLE " + table + " ADD COLUMN IF NOT EXISTS " + COLUMN_DEFINITION;
    }

    /**
     * The role may read and write the table but not alter it: a column cannot be
     * added from here. Says what to run, as the owner, instead of passing on the
     * driver's bare refusal. Keeps the SQLSTATE and the refusal as the cause.
     */
    static SQLException notPermitted(String table, List<String> columns, List<String> statements, SQLException refusal) {
        String what = columns.size() == 1
                ? "The " + columns.getFirst() + " column is missing from table " + table + " and this database role may not add it ("
                : "The columns " + String.join(", ", columns) + " are missing from table " + table + " and this database role may not add them (";
        return new SQLException(what + refusal.getMessage() + "). As the table's owner, run: " + String.join("; ", statements), refusal.getSQLState(),
                refusal);
    }

    /**
     * Rolls the failed attempt back. A rollback that fails too is attached to the
     * failure that caused it rather than replacing it: the cause is what the
     * operator needs to see.
     */
    private static void rollbackKeeping(Connection connection, SQLException cause) {
        try {
            connection.rollback();
        } catch (SQLException rollbackFailure) {
            cause.addSuppressed(rollbackFailure);
        }
    }

    /** As {@link #rollbackKeeping}, for the restore after a failure. */
    private static void restoreAutoCommit(Connection connection, boolean autoCommit, SQLException failure) throws SQLException {
        try {
            connection.setAutoCommit(autoCommit);
        } catch (SQLException restoreFailure) {
            if (failure == null) {
                throw restoreFailure;
            }
            failure.addSuppressed(restoreFailure);
        }
    }

    /**
     * Resolves the table through {@code to_regclass}, that is through the
     * {@code search_path}, exactly as the {@code ALTER TABLE} does. A probe of
     * {@code current_schema()} alone would miss a table found in a later
     * {@code search_path} schema, and every startup would then queue for the
     * {@code ACCESS EXCLUSIVE} lock it exists to avoid.
     */
    private static boolean hasColumn(Connection connection, String table, String column) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM pg_attribute WHERE attrelid = to_regclass(?) AND attname = ? AND NOT attisdropped")) {
            statement.setString(1, table);
            statement.setString(2, column);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }
}
