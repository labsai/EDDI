/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import ai.labs.eddi.modules.ingestion.IngestionStateStoreContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestionStateStore;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The shared {@link IngestionStateStoreContract} against MongoDB.
 */
@DisplayName("MongoIngestionStateStore")
class MongoIngestionStateStoreTest extends MongoTestBase implements IngestionStateStoreContract {

    private MongoIngestionStateStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingestion_documents", "rag_ingestion_runs", "rag_ingestion_sources", "rag_ingestion_pending_cleanups");
        // Rebuilt per test: the constructor creates the indexes, including the
        // partial unique index that enforces one in-flight run per source, and
        // dropping the collections drops those with them.
        store = new MongoIngestionStateStore(getDatabase());
    }

    @Override
    public IIngestionStateStore store() {
        return store;
    }

    @Override
    public void forceDocumentOwner(String sourceId, String documentId, String runId) {
        getDatabase().getCollection("rag_ingestion_documents").updateOne(
                Filters.and(Filters.eq("sourceId", sourceId), Filters.eq("documentId", documentId)),
                Updates.set("fencingRunId", runId));
    }
    @Test
    @DisplayName("a generation purge takes run rows written before runs were numbered, and keeps the claim")
    void aGenerationPurgeTakesUnnumberedRunRows() {
        String legacy = store.startRun(SOURCE).orElseThrow();
        store.finishRun(new IngestionRun(legacy, SOURCE, IngestionRun.Status.COMPLETED, null, Instant.now(), 0, 0, 0, 0, 0, 0, 0.0, null));
        // A row from before claims carried a sequence number has no generation field.
        getDatabase().getCollection("rag_ingestion_runs").updateOne(Filters.eq("runId", legacy), Updates.unset("generation"));
        store.recordStateGeneration(SOURCE, new StateGeneration("gen-1", "sha256:a"));
        String claim = store.startRun(SOURCE).orElseThrow();

        assertEquals(IIngestionStateStore.PurgeOutcome.PURGED, store.purgeSourceGeneration(SOURCE, "gen-1", claim));

        assertEquals(List.of(claim), store.listRuns(SOURCE, 10).stream().map(IngestionRun::runId).toList(),
                "the unnumbered row goes; the claim stays");
    }
}
