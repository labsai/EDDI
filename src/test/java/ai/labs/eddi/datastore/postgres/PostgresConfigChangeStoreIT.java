/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.configs.changes.ConfigChangeStoreContract;
import ai.labs.eddi.configs.changes.IConfigChangeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

import javax.sql.DataSource;

@DisplayName("Config change store (PostgreSQL)")
class PostgresConfigChangeStoreIT extends PostgresTestBase implements ConfigChangeStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private PostgresConfigChangeStore store;

    @BeforeEach
    void setUp() throws Exception {
        store = new PostgresConfigChangeStore(createDataSourceInstance());
        // The first call creates the schema; then start from an empty table.
        store.history("schema", 0, 1);
        truncateTables(DATA_SOURCE, "config_changes");
    }

    @Override
    public IConfigChangeStore changeStore() {
        return store;
    }
}
