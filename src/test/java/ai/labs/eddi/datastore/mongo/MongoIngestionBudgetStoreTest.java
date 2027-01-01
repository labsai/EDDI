/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.time.temporal.ChronoUnit;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import ai.labs.eddi.modules.ingestion.IIngestionBudgetStore;
import ai.labs.eddi.modules.ingestion.IngestionBudgetStoreContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionBudgetStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;

/** The shared {@link IngestionBudgetStoreContract} against MongoDB. */
@DisplayName("MongoIngestionBudgetStore")
class MongoIngestionBudgetStoreTest extends MongoTestBase implements IngestionBudgetStoreContract {

    private MongoIngestionBudgetStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingestion_budgets");
        store = new MongoIngestionBudgetStore(getDatabase());
    }

    @Override
    public IIngestionBudgetStore budgetStore() {
        return store;
    }

    @Test
    @DisplayName("every reservation extends a counter's life, so a long run chain keeps what it spent")
    void reservationsExtendTheExpiry() throws Exception {
        Instant sooner = Instant.now().plusSeconds(3_600).truncatedTo(ChronoUnit.SECONDS);
        Instant later = sooner.plusSeconds(86_400);
        budgetStore().reserve("chain", 1, 10, sooner);
        budgetStore().reserve("chain", 1, 10, later);
        budgetStore().reserve("chain", 1, 10, sooner);

        var document = getDatabase().getCollection("rag_ingestion_budgets").find().first();
        assertEquals(later, document.getDate("expiresAt").toInstant());
    }
}
