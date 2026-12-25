/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.engine.attachments.OwnerScope;
import ai.labs.eddi.engine.documents.job.DocumentJob.ActingAs;
import ai.labs.eddi.engine.documents.job.DocumentJob;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreContract;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
    @DisplayName("a job back in the queue has no place among the running ones")
    void queuedJobsHoldNoPlace() throws Exception {
        DocumentJobStoreContract.queuedJobsHoldNoPlace(store, MongoDocumentJobStoreIT::writeRaw);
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
