/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.audit.AuditStore;
import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.checkpoint.AuditCheckpointStoreContract;
import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.MongoAuditCheckpointStore;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The audit checkpoint store and the ledger reads behind it against a real
 * MongoDB (Testcontainers): the shared {@link AuditCheckpointStoreContract}
 * plus the indexes the store creates.
 */
@DisplayName("Audit checkpoints (MongoDB)")
class MongoAuditCheckpointStoreIT extends MongoTestBase implements AuditCheckpointStoreContract {

    private AuditStore auditStore;
    private MongoAuditCheckpointStore checkpointStore;

    @BeforeEach
    void setUp() {
        dropCollections("audit_ledger", "audit_checkpoints", "audit_checkpoint_leaves");
        auditStore = new AuditStore(getDatabase());
        checkpointStore = new MongoAuditCheckpointStore(getDatabase());
    }

    @Override
    public IAuditStore auditStore() {
        return auditStore;
    }

    @Override
    public IAuditCheckpointStore checkpointStore() {
        return checkpointStore;
    }

    @Override
    public void overwriteHmac(String entryId, String hmac) {
        assertEquals(1, getDatabase().getCollection("audit_ledger").updateOne(Filters.eq("_id", entryId), Updates.set("hmac", hmac))
                .getModifiedCount());
    }

    @Override
    public void deleteEntry(String entryId) {
        assertEquals(1, getDatabase().getCollection("audit_ledger").deleteOne(Filters.eq("_id", entryId)).getDeletedCount());
    }

    @Test
    void theStoreCreatesItsIndexes_andTheCheckpointNumberIsTheDocumentId() {
        List<String> checkpointIndexes = new ArrayList<>();
        getDatabase().getCollection("audit_checkpoints").listIndexes().forEach(index -> checkpointIndexes.add(index.getString("name")));
        List<String> leafIndexes = new ArrayList<>();
        getDatabase().getCollection("audit_checkpoint_leaves").listIndexes().forEach(index -> leafIndexes.add(index.getString("name")));

        assertTrue(checkpointIndexes.contains("idx_checkpoint_id"), checkpointIndexes.toString());
        assertTrue(leafIndexes.containsAll(List.of("idx_leaf_checkpoint_index", "idx_leaf_entry")), leafIndexes.toString());

        aCheckpointRoundTrips_withEveryField();
        Document stored = getDatabase().getCollection("audit_checkpoints").find().first();
        assertEquals(0L, ((Number) stored.get("_id")).longValue());
    }
}
