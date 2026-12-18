/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.job;

import org.junit.jupiter.api.DisplayName;

/**
 * The in-memory double used by the unit tests honours the same contract as the
 * MongoDB and PostgreSQL stores ({@code MongoDocumentJobStoreIT},
 * {@code PostgresDocumentJobStoreIT}).
 */
@DisplayName("InMemoryDocumentJobStore")
class InMemoryDocumentJobStoreTest implements DocumentJobStoreContract {

    private final InMemoryDocumentJobStore store = new InMemoryDocumentJobStore();

    @Override
    public IDocumentJobStore store() {
        return store;
    }
}
