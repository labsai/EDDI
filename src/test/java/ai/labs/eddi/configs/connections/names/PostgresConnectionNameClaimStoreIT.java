/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.connections.names;

import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresConnectionNameClaimStore} against a real PostgreSQL: the
 * {@link ConnectionNameClaimStoreContract}, plus the upgrade of a table of the
 * first release, which has no mark columns.
 */
@DisplayName("PostgresConnectionNameClaimStore — reliance and withdrawal")
class PostgresConnectionNameClaimStoreIT extends PostgresTestBase implements ConnectionNameClaimStoreContract {

    private PostgresConnectionNameClaimStore store;

    @BeforeEach
    void setUp() {
        store = new PostgresConnectionNameClaimStore(createDataSourceInstance());
    }

    @Override
    public IConnectionNameClaimStore store() {
        return store;
    }

    @Test
    @DisplayName("a table of the first release gains the mark columns on first use, and its claims read as unmarked")
    void upgradesATableOfTheFirstRelease() throws SQLException {
        DataSource dataSource = createDataSource();
        try (var connection = dataSource.getConnection(); var statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS connection_name_claims");
            statement.execute(PostgresConnectionNameClaimStore.CREATE_TABLE);
            statement.execute("INSERT INTO connection_name_claims (tenant_id, connection_name, claim_token, connection_id) "
                    + "VALUES ('legacy-pg', 'jira', 't', 'c1'), ('legacy-pg', 'confluence', 't', 'c2')");
        }
        // A data source this store has not seen yet, so its schema step runs on the old
        // table.
        var upgraded = new PostgresConnectionNameClaimStore(createDataSourceInstance(createDataSource()));

        var claim = upgraded.find("legacy-pg", "jira").orElseThrow();
        assertTrue(!claim.reliedOn() && !claim.withdrawing() && !claim.abandoned() && claim.reliants().isEmpty());
        assertEquals(Reliance.MARKED, upgraded.markReliedOn("legacy-pg", "jira", "c1", "import-a"));
        assertEquals(IConnectionNameClaimStore.Withdrawal.LEFT_TO_RELIERS, upgraded.withdraw("legacy-pg", "jira", "c1"));
        assertTrue(upgraded.releaseReliance("legacy-pg", "jira", "c1", "import-a"), "the last reliance taken back withdraws it");
        assertEquals(IConnectionNameClaimStore.Withdrawal.WITHDRAWN, upgraded.withdraw("legacy-pg", "confluence", "c2"));
    }
}
