/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.ConnectionGrantCredentialBindingContract;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.grants.PostgresConnectionGrantStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresConnectionGrantStore}'s credential binding against a real
 * PostgreSQL, including the migration of a table an earlier release created
 * without the {@code credential_binding} column.
 */
@DisplayName("Connection grant credential binding (PostgreSQL)")
class PostgresConnectionGrantStoreIT extends PostgresTestBase implements ConnectionGrantCredentialBindingContract {

    /** The table as the release before #1179's credential binding created it. */
    private static final String PREVIOUS_RELEASE_TABLE = """
            CREATE TABLE connection_grants (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                tenant_id VARCHAR(255) NOT NULL,
                connection_name VARCHAR(255) NOT NULL,
                principal VARCHAR(255) NOT NULL,
                encrypted_access_token TEXT,
                access_token_iv VARCHAR(255),
                encrypted_refresh_token TEXT,
                refresh_token_iv VARCHAR(255),
                dek_id VARCHAR(255),
                expires_at TIMESTAMP,
                scopes JSONB,
                status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
                created_at TIMESTAMP DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                updated_at TIMESTAMP DEFAULT (CURRENT_TIMESTAMP AT TIME ZONE 'UTC'),
                last_refresh_at TIMESTAMP,
                version BIGINT NOT NULL DEFAULT 0,
                refresh_in_progress VARCHAR(128),
                refresh_lease_expires_at TIMESTAMP,
                UNIQUE (tenant_id, connection_name, principal)
            )
            """;

    private IConnectionGrantStore store;

    @BeforeEach
    void setUp() throws SQLException {
        store = new PostgresConnectionGrantStore(createDataSourceInstance());
        store.countByConnection(TENANT, CONNECTION); // creates the schema
        truncateTables(createDataSource(), "connection_grants");
    }

    @Override
    public IConnectionGrantStore grants() {
        return store;
    }

    @Test
    @DisplayName("a table created by an earlier release gains the column, and its rows read as unbound until they are renewed")
    void migratesAnEarlierReleasesTable() throws SQLException {
        // A schema of its own, so the table is the earlier release's and the schema
        // step
        // (remembered per data source) runs again.
        String schema = "legacy_grants_" + UUID.randomUUID().toString().replace("-", "");
        DataSource legacy = dataSourceOn(schema);
        try (Connection connection = createDataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        try (Connection connection = legacy.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(PREVIOUS_RELEASE_TABLE);
            statement.execute("INSERT INTO connection_grants (tenant_id, connection_name, principal, encrypted_access_token, access_token_iv, "
                    + "status, version) VALUES ('" + TENANT + "', '" + CONNECTION + "', '" + PRINCIPAL + "', 'cipher-legacy', 'iv-legacy', "
                    + "'ACTIVE', 3)");
        }
        var migrated = new PostgresConnectionGrantStore(createDataSourceInstance(legacy));

        ConnectionGrant legacyRow = migrated.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow();
        assertNull(legacyRow.getCredentialBinding());
        assertEquals("cipher-legacy", legacyRow.getEncryptedAccessToken());

        assertTrue(migrated.claimRefresh(TENANT, CONNECTION, PRINCIPAL, "claim-1", Duration.ofSeconds(60)));
        long claimed = migrated.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow().getVersion();
        assertTrue(migrated.completeRefresh(ConnectionGrantCredentialBindingContract.grant("renewed", "v1:binding-renewed"), claimed, "iv-legacy",
                "claim-1"));
        assertEquals("v1:binding-renewed", migrated.find(TENANT, CONNECTION, PRINCIPAL).orElseThrow().getCredentialBinding());

        try (Connection connection = createDataSource().getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP SCHEMA " + schema + " CASCADE");
        }
    }

    private static DataSource dataSourceOn(String schema) {
        var source = (PGSimpleDataSource) createDataSource();
        source.setCurrentSchema(schema);
        return source;
    }
}
