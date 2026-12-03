/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import java.util.Locale;

/**
 * The value of {@code eddi.datastore.type}, read the one way every reader in
 * EDDI reads it.
 * <p>
 * Each reader used to compare the raw string with
 * {@code "postgres".equals(...)}, so {@code Postgres}, {@code postgresql} or a
 * typo selected MongoDB, silently, against the built-in default connection
 * string. Now anything that is not a known name is an error that stops the
 * startup with a message naming the accepted values:
 * <ul>
 * <li>{@code mongodb} - MongoDB (the default; also what an unset or blank value
 * means). Trimmed and not case-sensitive: every such spelling selected MongoDB
 * before as well.</li>
 * <li>{@code postgres}, exactly - PostgreSQL. Other spellings of it
 * ({@code Postgres}, {@code postgresql}, a padded value) are refused rather
 * than accepted: they selected MongoDB in every earlier release, so a
 * deployment running with one keeps its data in MongoDB. Accepting them would
 * switch that deployment to PostgreSQL on upgrade, with the old and the new
 * version writing to different databases during a rolling update and a rollback
 * that does not bring the writes back. No configuration that started before
 * selects a different store now; it either selects the same one or does not
 * start.</li>
 * </ul>
 * The Helm chart renders only the two lower-case names, which both pass.
 */
public enum DatastoreType {
    MONGODB, POSTGRES;

    /**
     * @param raw
     *            the configured value; {@code null} or blank means the default,
     *            {@link #MONGODB}
     * @throws IllegalArgumentException
     *             for any value that is not a known name
     */
    public static DatastoreType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return MONGODB;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "mongodb" -> MONGODB;
            case "postgres", "postgresql" -> exactPostgres(raw);
            default -> throw new IllegalArgumentException("Unknown eddi.datastore.type '" + raw
                    + "'. Use 'mongodb' or exactly 'postgres'. EDDI refuses to start rather than guess, because an "
                    + "unrecognised value used to select MongoDB against the default connection string.");
        };
    }

    /**
     * {@link #POSTGRES} for the exact name; any other spelling of it selected
     * MongoDB before, see the class comment, and is refused.
     */
    private static DatastoreType exactPostgres(String raw) {
        if (POSTGRES_NAME.equals(raw)) {
            return POSTGRES;
        }
        throw new IllegalArgumentException("eddi.datastore.type '" + raw + "' is not accepted. Earlier releases selected MongoDB for every "
                + "value but exactly 'postgres', so a deployment configured with it has been running on MongoDB. Set 'mongodb' to keep "
                + "that, or exactly 'postgres' once the data has been moved to PostgreSQL. Starting on PostgreSQL with this value would "
                + "let old and new instances write to different databases during a rolling update, and a rollback would not move the "
                + "writes back.");
    }

    private static final String POSTGRES_NAME = "postgres";

    /**
     * {@code true} for PostgreSQL; throws like {@link #parse} for an unknown value.
     */
    public static boolean isPostgres(String raw) {
        return parse(raw) == POSTGRES;
    }
}
