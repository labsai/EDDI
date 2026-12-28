/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import org.junit.jupiter.api.BeforeAll;

import javax.sql.DataSource;

/** {@link WatchItemLedgerContract} against PostgreSQL (Testcontainers). */
class PostgresWatchItemLedgerIT extends PostgresTestBase implements WatchItemLedgerContract {

    private static PostgresWatchItemLedger store;
    private static DataSource dataSource;

    @BeforeAll
    static void createStore() {
        dataSource = createDataSource();
        store = new PostgresWatchItemLedger(createDataSourceInstance());
        store.countPending(); // creates the schema
    }

    @Override
    public IWatchItemLedger ledger() {
        return store;
    }

    @Override
    public IWatchItemLedger otherLedger() {
        return new PostgresWatchItemLedger(createDataSourceInstance());
    }

    @Override
    public void clear() throws Exception {
        truncateTables(dataSource, PostgresWatchItemLedger.TABLE);
    }
}
