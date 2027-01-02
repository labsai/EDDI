/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.BeforeAll;

import javax.sql.DataSource;

/** {@link WatchStateStoreContract} against PostgreSQL (Testcontainers). */
class PostgresWatchStateStoreIT extends PostgresTestBase implements WatchStateStoreContract {

    private static PostgresWatchStateStore store;
    private static DataSource dataSource;

    @BeforeAll
    static void createStore() {
        dataSource = createDataSource();
        store = new PostgresWatchStateStore(createDataSourceInstance());
        store.listSources("schema"); // creates the schema
    }

    @Override
    public IWatchStateStore store() {
        return store;
    }

    @Override
    public IWatchStateStore otherStore() {
        return new PostgresWatchStateStore(createDataSourceInstance());
    }

    @Override
    public void clear() throws Exception {
        truncateTables(dataSource, PostgresWatchStateStore.SOURCES, PostgresWatchStateStore.USAGE, PostgresWatchStateStore.NOTICES,
                PostgresWatchStateStore.COSTS);
    }
}
