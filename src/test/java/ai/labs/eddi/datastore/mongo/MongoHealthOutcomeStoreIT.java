/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.health.HealthOutcomeStoreContract;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.mongo.MongoHealthOutcomeStore;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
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
import java.util.Set;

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

        assertEquals(2, store.trimPendingMarks(1, null));
        assertEquals(List.of("new"), store.pendingMarks(10).stream().map(IHealthOutcomeStore.PendingMark::conversationId).toList());
    }

    @Test
    @DisplayName("a session stored before revisions existed reads revision 0 and is replaced on that observation; a rating mark of a node "
            + "that predates revisions still makes an observed write lose; markDue moves the revision of such a row")
    void rowsWithoutARevision() {
        MongoCollection<Document> raw = getDatabase().getCollection(COLLECTION);
        raw.insertOne(legacy("c1"));
        raw.insertOne(legacy("c2"));
        Map<Integer, HealthOutcomeRevision> observed = store.revisions("c1");
        assertEquals(new HealthOutcomeRevision(0, null), observed.get(0));

        // An older node marks the session: the mark moves, the revision does not.
        Instant mark = HealthOutcomeStoreContract.T0.plusSeconds(5);
        raw.updateOne(Filters.eq("_id", "c1|0"), Updates.set("ratingMarkAt", Date.from(mark)));
        HealthOutcome judged = HealthOutcomeStoreContract.closed("c1", 0, HealthOutcomeStoreContract.T0, "FAILED", "structural");
        assertEquals(Set.of(0), store.upsert(List.of(judged), observed), "the older node's mark is caught");
        assertEquals("OPEN", store.findByConversation("c1").get(0).outcome());

        observed = store.revisions("c1");
        assertEquals(new HealthOutcomeRevision(0, mark), observed.get(0));
        assertEquals(Set.of(), store.upsert(List.of(judged), observed), "observed as it is: written");
        assertEquals(new HealthOutcomeRevision(1, null), store.revisions("c1").get(0));
        assertEquals("FAILED", store.findByConversation("c1").get(0).outcome());

        assertEquals(1, store.markDue("c2", null, mark));
        assertEquals(1, store.revisions("c2").get(0).number(), "a mark moves a missing revision to 1");
    }

    /** A session document as a node that predates revisions wrote it. */
    private static Document legacy(String conversationId) {
        return new Document("_id", conversationId + "|0").append("conversationId", conversationId).append("sessionNo", 0)
                .append("agentId", "agent").append("agentVersion", 2).append("origin", "api").append("outcome", "OPEN")
                .append("provisional", true).append("day", "2026-11-10").append("lastActions", List.of())
                .append("evaluatedAt", Date.from(HealthOutcomeStoreContract.T0));
    }
}
