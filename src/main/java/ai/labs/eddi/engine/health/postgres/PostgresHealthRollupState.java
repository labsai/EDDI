/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import ai.labs.eddi.datastore.postgres.PostgresSchema;

import javax.sql.DataSource;
import java.sql.SQLException;

/**
 * The schema of {@code health_rollup_state}, the rollup's state table, which
 * two stores use: the dirty-day store (the self-heal watermark) and the outcome
 * store (the feed cursor and the orphan scan position). Both create it through
 * {@link #ensure}, one {@link PostgresSchema#runOnce} step: the schema lock is
 * one advisory lock per step name, so creating the table under each store's own
 * step would let two first uses on a fresh database race on the same
 * {@code CREATE TABLE IF NOT EXISTS} (which can fail with a duplicate key on
 * {@code pg_type}).
 */
final class PostgresHealthRollupState {

    static final String TABLE = "health_rollup_state";
    /** The step of {@link PostgresSchema#runOnce} for the table. */
    static final String SCHEMA_STEP = "PostgresHealthRollupState";

    static final String CREATE_TABLE = "CREATE TABLE IF NOT EXISTS health_rollup_state (name VARCHAR(64) PRIMARY KEY, at_ms BIGINT NOT NULL)";
    /**
     * The conversation a feed position was read up to, sized like
     * {@code conversation_id}; nullable, so the dirty-day store's rows, which never
     * set it, are unaffected.
     */
    static final String ADD_REF_COLUMN = "ALTER TABLE health_rollup_state ADD COLUMN IF NOT EXISTS ref VARCHAR(255)";

    private PostgresHealthRollupState() {
    }

    /** Creates the table and its columns, once per JVM, under the schema lock. */
    static void ensure(DataSource dataSource) throws SQLException {
        PostgresSchema.runOnce(dataSource, SCHEMA_STEP, statement -> {
            statement.execute(CREATE_TABLE);
            // An ALTER TABLE locks the table even when it changes nothing.
            if (PostgresSchema.columnMissing(statement, TABLE, "ref")) {
                statement.execute(ADD_REF_COLUMN);
            }
        });
    }
}
