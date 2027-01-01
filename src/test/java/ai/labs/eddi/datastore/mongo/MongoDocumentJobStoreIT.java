/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreContract;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreException;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.Indexes;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link MongoDocumentJobStore} against a real MongoDB (Testcontainers): the
 * shared {@link DocumentJobStoreContract} (idempotent create, a claim won by
 * exactly one of concurrent claimers, fenced heartbeats, stale recovery,
 * erasure) plus the indexes.
 */
@DisplayName("MongoDocumentJobStore")
class MongoDocumentJobStoreIT extends MongoTestBase implements DocumentJobStoreContract {

    private IDocumentJobStore store;

    @BeforeEach
    void setUp() {
        store = new MongoDocumentJobStore(getDatabase());
    }

    @Override
    public IDocumentJobStore store() {
        return store;
    }

    @Test
    void createsTheUniqueKeyAndTheLookupIndexes() {
        store.create(DocumentJobStoreContract.queued("index-probe-owner", DocumentJobStoreContract.fresh("root-"), "u"));
        List<Document> indexes = getDatabase().getCollection(MongoDocumentJobStore.COLLECTION).listIndexes().into(new ArrayList<>());
        List<String> names = indexes.stream().map(index -> index.getString("name")).toList();
        assertTrue(names.containsAll(List.of("idx_document_jobs_key", "idx_document_jobs_state_created", "idx_document_jobs_state_heartbeat",
                "idx_document_jobs_state_claimed", "idx_document_jobs_root", "idx_document_jobs_user", "idx_document_jobs_requester",
                "idx_document_jobs_userPlace", "idx_document_jobs_teamPlace")),
                names.toString());
        Document key = indexes.stream().filter(index -> "idx_document_jobs_key".equals(index.getString("name"))).findFirst().orElseThrow();
        assertEquals(Boolean.TRUE, key.getBoolean("unique"));
    }

    @Test
    @DisplayName("a job this release cannot read is passed over by a page, which still leads to the next one")
    void pagesOverUnreadableJobs() throws Exception {
        DocumentJobStoreContract.pagesOverUnreadableJobs(store, "ownerScope", MongoDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("a sweep passes over jobs this release cannot read and leaves them as they are")
    void sweepsPastUnreadableJobs() throws Exception {
        DocumentJobStoreContract.sweepsPastUnreadableJobs(store, "ownerScope", MongoDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("the cleanup of a deleted root leaves the jobs this release cannot read")
    void deletesOnlyReadableJobs() throws Exception {
        DocumentJobStoreContract.deletesOnlyReadableJobs(store, "ownerScope", MongoDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("a job that leaves RUNNING gives up its places, so an older instance can run it again")
    void leavingRunningGivesUpThePlaces() throws Exception {
        DocumentJobStoreContract.leavingRunningGivesUpThePlaces(store, MongoDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("without the place indexes jobs are created and claimed, and only counted; the indexes are built by a later try")
    void placeIndexesMissing() {
        MongoDatabase own = mongoClient.getDatabase("eddi_test_no_places");
        MongoCollection<Document> jobs = own.getCollection(MongoDocumentJobStore.COLLECTION);
        block(jobs, "idx_document_jobs_teamPlace");
        var now = new AtomicLong(1_000_000);
        var blocked = new MongoDocumentJobStore(own, now::get);
        try {
            List<DocumentJob> waiting = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                waiting.add(blocked.create(DocumentJobStoreContract.queued("conv-" + i, "root-" + i, "u")));
            }
            for (int i = 0; i < 2; i++) {
                blocked.claim(waiting.get(i).id(), "node-a", Instant.now(), 2, 2).orElseThrow();
                Document claimed = jobs.find(Filters.eq("_id", waiting.get(i).id())).first();
                assertNull(claimed.getString(MongoDocumentJobStore.F_USER_PLACE), "a number without the index could be given out twice");
            }
            assertTrue(blocked.claim(waiting.get(2).id(), "node-a", Instant.now(), 2, 2).isEmpty(), "counted all the same");

            jobs.dropIndex("idx_document_jobs_teamPlace");
            assertTrue(blocked.claim(waiting.get(2).id(), "node-a", Instant.now(), 3, 3).isPresent());
            assertFalse(names(jobs).contains("idx_document_jobs_teamPlace"), "not tried again on every call");
            now.addAndGet(MongoDocumentJobStore.INDEX_RETRY_MILLIS);
            blocked.claim(waiting.get(3).id(), "node-a", Instant.now(), 4, 4).orElseThrow();

            assertTrue(names(jobs).containsAll(List.of("idx_document_jobs_userPlace", "idx_document_jobs_teamPlace")));
            assertEquals("0:u", jobs.find(Filters.eq("_id", waiting.get(3).id())).first().getString(MongoDocumentJobStore.F_USER_PLACE));
        } finally {
            own.drop();
        }
    }

    @Test
    @DisplayName("without the index of the key a new job is refused")
    void keyIndexMissing() {
        MongoDatabase own = mongoClient.getDatabase("eddi_test_no_key");
        block(own.getCollection(MongoDocumentJobStore.COLLECTION), "idx_document_jobs_key");
        try {
            var blocked = new MongoDocumentJobStore(own);
            DocumentJob job = DocumentJobStoreContract.queued("conv-1", "root-1", "u");
            assertThrows(DocumentJobStoreException.class, () -> blocked.create(job));
        } finally {
            own.drop();
        }
    }

    /** Another index has the name, so the store cannot create its own. */
    private static void block(MongoCollection<Document> jobs, String name) {
        jobs.createIndex(Indexes.ascending("other"), new IndexOptions().name(name));
    }

    private static List<String> names(MongoCollection<Document> jobs) {
        return jobs.listIndexes().map(index -> index.getString("name")).into(new ArrayList<>());
    }

    @Test
    @DisplayName("a job written before the counts existed can be re-opened by who judged it")
    void reopensAJobWithoutTheCount() {
        DocumentJob job = store().create(DocumentJob.queued(OwnerScope.CONVERSATION, DocumentJobStoreContract.fresh("conv-"),
                DocumentJobStoreContract.fresh("root-"), DocumentJobStoreContract.BOTH, "cfg-1", ActingAs.NOBODY, null, Instant.now()));
        store().cancel(job.id(), "no");
        assertEquals(1, getDatabase().getCollection(MongoDocumentJobStore.COLLECTION)
                .updateOne(Filters.eq("_id", job.id()), Updates.combine(Updates.unset("reopens"), Updates.unset("claims"))).getModifiedCount());

        assertEquals(1, store().reopen(job.id(), ActingAs.NOBODY, null, Instant.now(), store().read(job.id()).orElseThrow()).orElseThrow().reopens());
    }

    private static void writeRaw(String id, String field, String value) {
        assertEquals(1, getDatabase().getCollection(MongoDocumentJobStore.COLLECTION).updateOne(Filters.eq("_id", id), Updates.set(field, value))
                .getModifiedCount());
    }
}
