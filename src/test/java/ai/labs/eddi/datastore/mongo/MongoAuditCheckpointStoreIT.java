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
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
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

    /**
     * MongoDB takes any type as {@code _id} and sorts a string above every number.
     * A hand-written row with a text id must not be read as the newest checkpoint:
     * the next number would then be computed from it, and every run would lose its
     * commit to the real checkpoint of that number.
     */
    @Test
    void aRowWhoseIdIsNotANumber_isNotPartOfTheChain_andIsCounted() {
        aCheckpointRoundTrips_withEveryField();
        getDatabase().getCollection("audit_checkpoints")
                .insertOne(new Document("_id", "zzz").append("checkpointId", "planted").append("leafCount", 5L).append("keyVersion", 2)
                        .append("previousHash", "ab".repeat(32)).append("merkleRoot", "cd".repeat(32)).append("keyId", "ef".repeat(32))
                        .append("fromInclusive", 0L).append("toExclusive", Long.MAX_VALUE).append("createdAt", Long.MAX_VALUE)
                        .append("algorithm", "ML-DSA-87").append("signature", "c2ln").append("format", "eddi-audit-checkpoint-v1"));
        getDatabase().getCollection("audit_checkpoint_leaves").insertOne(new Document("_id", "planted:0").append("checkpointId", "planted")
                .append("index", 0L).append("entryId", "hidden").append("leafHash", "aa".repeat(32)));

        assertEquals(0, checkpointStore.latest().orElseThrow().number(), "the newest checkpoint is still the real one");
        assertEquals(List.of(0L), checkpointStore.range(0, 10).stream().map(c -> c.number()).toList());
        assertEquals(List.of(0L), checkpointStore.list(0, 10).stream().map(c -> c.number()).toList());
        assertEquals(1, checkpointStore.count());
        assertEquals(1, checkpointStore.countOutsideChain());
        assertTrue(checkpointStore.coveringCheckpoints(List.of("hidden")).isEmpty());
        assertEquals(0, checkpointStore.anySignedWithKeyVersion(2).orElseThrow().number());
        // And a real writer still gets the next number.
        assertTrue(checkpointStore.commit(new AuditCheckpoint("next", 1, "ab".repeat(32), 1, 2, 0,
                "cd".repeat(32), 3, 2, "ef".repeat(32), "ML-DSA-87", "c2ln", "eddi-audit-checkpoint-v1")));
        assertEquals(1, checkpointStore.latest().orElseThrow().number());
    }
}
