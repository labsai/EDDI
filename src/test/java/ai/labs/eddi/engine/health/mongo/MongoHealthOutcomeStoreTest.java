/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("MongoHealthOutcomeStore — which reads go to what has committed")
class MongoHealthOutcomeStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a conversation's sessions — what a rating mark targets and an evaluation starts from — are read from the primary at "
            + "majority, never the client default")
    void conversationSessionsAreCommitted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        FindIterable<Document> found = mock(FindIterable.class);
        MongoCursor<Document> rows = mock(MongoCursor.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.sort(any())).thenReturn(found);
        when(found.skip(anyInt())).thenReturn(found);
        when(found.iterator()).thenReturn(rows);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertTrue(store.findByConversation("c1").isEmpty());

        verify(committed).find(any(Bson.class));
        verify(collection, never()).find(any(Bson.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the revisions an evaluation fences its write on are read from the primary at majority: a lagging secondary would hand "
            + "out an older revision, and the write would lose for nothing")
    void revisionsAreCommitted() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> committed = mock(MongoCollection.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(committed);
        FindIterable<Document> found = mock(FindIterable.class);
        MongoCursor<Document> rows = mock(MongoCursor.class);
        when(committed.find(any(Bson.class))).thenReturn(found);
        when(found.projection(any())).thenReturn(found);
        when(found.iterator()).thenReturn(rows);
        MongoHealthOutcomeStore store = new MongoHealthOutcomeStore(collection, mock(MongoCollection.class), mock(MongoCollection.class));

        assertTrue(store.revisions("c1").isEmpty());

        verify(committed).find(any(Bson.class));
        verify(collection, never()).find(any(Bson.class));
    }
}
