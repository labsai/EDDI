/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.IngestionBudgetStoreContract;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shared {@link IngestionBudgetStoreContract} against PostgreSQL. */
@DisplayName("PostgresIngestionBudgetStore")
class PostgresIngestionBudgetStoreTest extends PostgresTestBase implements IngestionBudgetStoreContract {

    private static PostgresIngestionBudgetStore store;
    private static DataSource dataSource;

    @BeforeAll
    static void init() {
        dataSource = createDataSource();
        store = new PostgresIngestionBudgetStore(createDataSourceInstance());
        store.ensureSchema();
    }

    @BeforeEach
    void clean() throws Exception {
        truncateTables(dataSource, "rag_ingestion_budgets");
    }

    @Override
    public IIngestionBudgetStore budgetStore() {
        return store;
    }

    @Test
    @DisplayName("a table created with a zoneless expires_at is migrated to TIMESTAMPTZ, its counters kept")
    void migratesAZonelessExpiresAt() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS rag_ingestion_budgets");
            statement.execute("CREATE TABLE rag_ingestion_budgets (budget_key TEXT PRIMARY KEY, spent BIGINT NOT NULL, "
                    + "expires_at TIMESTAMP NOT NULL)");
            statement.execute("INSERT INTO rag_ingestion_budgets VALUES ('legacy', 700, '2099-01-01 00:00:00')");
        }
        // Schema creation runs once per JVM and database: forget that it did.
        PostgresSchema.resetForTests();
        try {
            PostgresIngestionBudgetStore migrated = new PostgresIngestionBudgetStore(createDataSourceInstance());
            migrated.ensureSchema();

            try (Connection connection = dataSource.getConnection();
                    Statement statement = connection.createStatement();
                    ResultSet type = statement.executeQuery("SELECT data_type FROM information_schema.columns "
                            + "WHERE table_name = 'rag_ingestion_budgets' AND column_name = 'expires_at'")) {
                assertTrue(type.next());
                assertEquals("timestamp with time zone", type.getString(1));
            }
            assertEquals(700L, migrated.spent("legacy"), "the existing counter survives");
            assertTrue(migrated.reserve("legacy", 300, 1_000, Instant.now().plusSeconds(60)));
            assertEquals(1_000L, migrated.spent("legacy"));
        } finally {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("DROP TABLE IF EXISTS rag_ingestion_budgets");
            }
            PostgresSchema.resetForTests();
            new PostgresIngestionBudgetStore(createDataSourceInstance()).ensureSchema();
        }
    }

    @Test
    @DisplayName("a zoneless table of the same name in another schema does not get the store's table rewritten")
    void anotherSchemasTableIsNotMigrated() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA IF NOT EXISTS elsewhere");
            statement.execute("CREATE TABLE elsewhere.rag_ingestion_budgets (budget_key TEXT, expires_at TIMESTAMP)");
        }
        try {
            long before = tableFile();
            PostgresSchema.resetForTests();

            new PostgresIngestionBudgetStore(createDataSourceInstance()).ensureSchema();

            assertEquals(before, tableFile(), "an ALTER COLUMN TYPE rewrites the table");
        } finally {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA elsewhere CASCADE");
            }
        }
    }

    @Test
    @DisplayName("a role that may not run DDL uses the provisioned table")
    void aRoleWithoutDdlRightsUsesTheProvisionedTable() throws Exception {
        withRoleWithoutDdl(restricted -> {
            restricted.ensureSchema();
            assertTrue(restricted.reserve("dml-only", 1, 10, Instant.now().plusSeconds(60)));
        });
    }

    @Test
    @DisplayName("a zoneless expires_at that a role without DDL cannot migrate is refused, not used")
    void aZonelessColumnIsNotSilentlyAccepted() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE rag_ingestion_budgets ALTER COLUMN expires_at TYPE TIMESTAMP");
        }
        try {
            withRoleWithoutDdl(restricted -> {
                var refused = assertThrows(IllegalStateException.class, restricted::ensureSchema);
                assertTrue(refused.getMessage().contains("without a time zone"), refused.getMessage());
            });
        } finally {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE rag_ingestion_budgets ALTER COLUMN expires_at TYPE TIMESTAMPTZ");
            }
        }
    }

    /** Runs {@code body} on a store whose role may read and write, and no more. */
    private static void withRoleWithoutDdl(Consumer<PostgresIngestionBudgetStore> body) throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE ROLE dml_only LOGIN PASSWORD 'dml_only'");
            statement.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON rag_ingestion_budgets TO dml_only");
        }
        PostgresSchema.resetForTests();
        try {
            PGSimpleDataSource restricted = (PGSimpleDataSource) createDataSource();
            restricted.setUser("dml_only");
            restricted.setPassword("dml_only");
            body.accept(new PostgresIngestionBudgetStore(instanceOf(restricted)));
        } finally {
            try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
                statement.execute("DROP OWNED BY dml_only");
                statement.execute("DROP ROLE dml_only");
            }
            PostgresSchema.resetForTests();
        }
    }

    private static long tableFile() throws Exception {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT pg_relation_filenode('rag_ingestion_budgets'::regclass)")) {
            assertTrue(rows.next());
            return rows.getLong(1);
        }
    }

    @Test
    @DisplayName("every reservation extends a counter's life, so a long run chain keeps what it spent")
    void reservationsExtendTheExpiry() throws Exception {
        Instant sooner = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.SECONDS);
        Instant later = sooner.plusSeconds(86_400);
        budgetStore().reserve("chain", 1, 10, sooner);
        budgetStore().reserve("chain", 1, 10, later);
        budgetStore().reserve("chain", 1, 10, sooner);

        try (var connection = dataSource.getConnection();
                var statement = connection.createStatement();
                var rows = statement.executeQuery("SELECT expires_at FROM rag_ingestion_budgets")) {
            assertTrue(rows.next());
            assertEquals(later, rows.getObject(1, OffsetDateTime.class).toInstant());
        }
    }
}
