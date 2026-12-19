/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.mongo;

import ai.labs.eddi.modules.ingestion.IIngestionStateStore.PurgeOutcome;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.StateGeneration;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The reads that decide a claim, an owed generation or an owed removal come
 * from the primary: the client's default read preference is {@code nearest},
 * and a secondary that has not applied a write yet would answer with older
 * state.
 */
@DisplayName("MongoIngestionStateStore — reads that decide ownership and owed work use the primary")
class MongoIngestionStatePrimaryReadsTest {

    private MongoCollection<Document> runs;
    private MongoCollection<Document> sources;
    private MongoCollection<Document> pendingCleanups;
    private MongoCollection<Document> runsPrimary;
    private MongoCollection<Document> sourcesPrimary;
    private MongoCollection<Document> pendingPrimary;
    private MongoIngestionStateStore store;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        MongoDatabase database = mock(MongoDatabase.class);
        runs = mock(MongoCollection.class);
        sources = mock(MongoCollection.class);
        pendingCleanups = mock(MongoCollection.class);
        runsPrimary = mock(MongoCollection.class);
        sourcesPrimary = mock(MongoCollection.class);
        pendingPrimary = mock(MongoCollection.class);
        when(database.getCollection("rag_ingestion_runs")).thenReturn(runs);
        when(database.getCollection("rag_ingestion_documents")).thenReturn(mock(MongoCollection.class));
        when(database.getCollection("rag_ingestion_sources")).thenReturn(sources);
        when(database.getCollection("rag_ingestion_pending_cleanups")).thenReturn(pendingCleanups);
        when(database.getCollection("rag_ingestion_spend")).thenReturn(mock(MongoCollection.class));
        when(runs.withReadPreference(ReadPreference.primary())).thenReturn(runsPrimary);
        when(sources.withReadPreference(ReadPreference.primary())).thenReturn(sourcesPrimary);
        when(pendingCleanups.withReadPreference(ReadPreference.primary())).thenReturn(pendingPrimary);
        store = new MongoIngestionStateStore(database);
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> emptyFind(MongoCollection<Document> collection) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(iterable);
        when(iterable.sort(any(Bson.class))).thenReturn(iterable);
        when(iterable.limit(anyInt())).thenReturn(iterable);
        when(iterable.first()).thenReturn(null);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(cursor.hasNext()).thenReturn(false);
        when(iterable.iterator()).thenReturn(cursor);
        return iterable;
    }

    @Test
    @DisplayName("the claim check reads the run from the primary, not a secondary that may not have the insert yet")
    void claimCheckReadsThePrimary() {
        emptyFind(runsPrimary);

        assertFalse(store.recordStateGeneration("src", new StateGeneration("g", "d"), "run-1"));

        verify(runsPrimary).find(any(Bson.class));
        verify(runs, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("the ownership read (activeRun) comes from the primary, so a lagging secondary cannot show a superseded run as running")
    void activeRunReadsThePrimary() {
        emptyFind(runsPrimary);

        assertTrue(store.activeRun("src").isEmpty());

        verify(runsPrimary).find(any(Bson.class));
        verify(runs, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("the owed generation is read from the primary, for the cleanup decision and for the purge")
    void generationReadsThePrimary() {
        emptyFind(sourcesPrimary);

        assertTrue(store.stateGeneration("src").isEmpty());

        verify(sourcesPrimary).find(any(Bson.class));
        verify(sources, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("the purge reads the row from the primary")
    void purgeReadsThePrimary() {
        Document claim = new Document("runId", "claim");
        FindIterable<Document> claimFind = emptyFind(runsPrimary);
        when(claimFind.first()).thenReturn(claim);
        emptyFind(sourcesPrimary);

        PurgeOutcome outcome = store.purgeSourceGeneration("src", "g1", "claim");

        assertEquals(PurgeOutcome.NOT_CURRENT, outcome);
        verify(sourcesPrimary).find(any(Bson.class));
        verify(sources, never()).find(any(Bson.class));
    }

    @Test
    @DisplayName("owed removals are listed from the primary, so a source cannot be admitted over one a lagging secondary has not seen")
    void pendingCleanupsReadThePrimary() {
        emptyFind(pendingPrimary);

        assertTrue(store.pendingCleanups("kb").isEmpty());

        verify(pendingPrimary).find(any(Bson.class));
        verify(pendingCleanups, never()).find(any(Bson.class));
    }
}
