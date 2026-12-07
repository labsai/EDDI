/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.llm.impl.pendingdelete.IPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.MongoPendingSubAgentDeleteStore;
import ai.labs.eddi.modules.llm.impl.pendingdelete.PendingSubAgentDeleteStoreContract;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MongoPendingSubAgentDeleteStore} against a real MongoDB
 * (Testcontainers): the shared contract, plus the due index.
 */
@DisplayName("MongoPendingSubAgentDeleteStore")
class MongoPendingSubAgentDeleteStoreIT extends MongoTestBase implements PendingSubAgentDeleteStoreContract {

    private static final String COLLECTION = "subagentpendingdeletes";

    private IPendingSubAgentDeleteStore store;

    @BeforeEach
    void setUp() {
        getDatabase().getCollection(COLLECTION).deleteMany(new Document());
        store = new MongoPendingSubAgentDeleteStore(getDatabase());
    }

    @Override
    public IPendingSubAgentDeleteStore store() {
        return store;
    }

    @Test
    void createsTheDueIndex() {
        List<String> names = getDatabase().getCollection(COLLECTION).listIndexes().into(new ArrayList<>()).stream()
                .map(index -> index.getString("name")).toList();
        assertTrue(names.contains("idx_subagent_pending_due"), names.toString());
    }
}
