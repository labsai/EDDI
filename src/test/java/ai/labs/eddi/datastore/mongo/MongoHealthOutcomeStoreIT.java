/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.health.HealthOutcomeStoreContract;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.mongo.MongoHealthOutcomeStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.mongodb.client.MongoCollection;
import org.bson.Document;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MongoHealthOutcomeStore} against a real MongoDB (Testcontainers): the
 * shared {@link HealthOutcomeStoreContract} plus the indexes, created again
 * without complaint.
 */
@DisplayName("MongoHealthOutcomeStore (MongoDB)")
class MongoHealthOutcomeStoreIT extends MongoTestBase implements HealthOutcomeStoreContract {

    private static final String COLLECTION = "healthoutcomes";

    private IHealthOutcomeStore store;

    @BeforeEach
    void setUp() {
        dropCollections(COLLECTION, "healthrollupstate", "healthpendingmarks");
        store = new MongoHealthOutcomeStore(getDatabase());
    }

    @Override
    public IHealthOutcomeStore store() {
        return store;
    }

    @Test
    void createsTheQueryIndexesIdempotently() {
        new MongoHealthOutcomeStore(getDatabase());
        List<String> names = getDatabase().getCollection(COLLECTION).listIndexes().into(new ArrayList<>()).stream()
                .map(index -> index.getString("name")).toList();
        assertTrue(names.containsAll(List.of("idx_health_outcomes_agent_day", "idx_health_outcomes_conversation", "idx_health_outcomes_user",
                "idx_health_outcomes_day", "idx_health_outcomes_due", "idx_health_outcomes_evaluated")), names.toString());
        List<String> pending = getDatabase().getCollection("healthpendingmarks").listIndexes().into(new ArrayList<>()).stream()
                .map(index -> index.getString("name")).toList();
        assertTrue(pending.contains("idx_health_pending_marks_at"), pending.toString());
    }

    @Test
    @DisplayName("a pending mark an older node wrote has no revision: it reads as null, an unchanged replay removes it, and one kept again "
            + "since by this version stays")
    void pendingMarkWithoutRevision() {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        MongoCollection<Document> pending = getDatabase().getCollection("healthpendingmarks");
        pending.insertMany(List.of(new Document("_id", "old").append("at", Date.from(at)),
                new Document("_id", "resaved").append("at", Date.from(at))));

        List<IHealthOutcomeStore.PendingMark> read = store.pendingMarks(10);
        assertEquals(List.of(new IHealthOutcomeStore.PendingMark("old", at, null), new IHealthOutcomeStore.PendingMark("resaved", at, null)),
                read);

        // Kept again by a node of this version, with a clock behind: same time, a
        // revision now.
        store.savePendingMarks(Map.of("resaved", at.minusSeconds(5)));
        store.deletePendingMarks(read);

        List<IHealthOutcomeStore.PendingMark> left = store.pendingMarks(10);
        assertEquals(1, left.size());
        assertEquals("resaved", left.getFirst().conversationId());
        assertEquals(at, left.getFirst().at());
        assertNotNull(left.getFirst().revision());
    }

    @Test
    @DisplayName("the trim removes the surplus marks of an older node too, which have no revision")
    void trimRemovesMarksWithoutRevision() {
        Instant at = Instant.parse("2026-11-10T10:00:00Z");
        getDatabase().getCollection("healthpendingmarks").insertMany(List.of(new Document("_id", "old1").append("at", Date.from(at)),
                new Document("_id", "old2").append("at", Date.from(at.plusSeconds(1)))));
        store.savePendingMarks(Map.of("new", at.plusSeconds(2)));

        assertEquals(2, store.trimPendingMarks(1));
        assertEquals(List.of("new"), store.pendingMarks(10).stream().map(IHealthOutcomeStore.PendingMark::conversationId).toList());
    }
}
