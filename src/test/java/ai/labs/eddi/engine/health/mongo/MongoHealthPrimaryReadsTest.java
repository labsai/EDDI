/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("Mongo health stores — revocation- and recount-sensitive reads go to the primary")
class MongoHealthPrimaryReadsTest {

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a report link's token lookup reads the primary, not a lagging secondary")
    void tokenLookupReadsPrimary() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        FindIterable<Document> found = mock(FindIterable.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.find(any(Bson.class))).thenReturn(found);
        when(found.first()).thenReturn(null);

        assertTrue(new MongoHealthReportLinkStore(collection).findByTokenHash("hash").isEmpty());

        verify(collection).withReadPreference(ReadPreference.primary());
        verify(collection, never()).find(any(Bson.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("the rollup's profile read (readFromPrimary) reads the primary with majority concern")
    void profileReadFromPrimary() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        MongoCollection<Document> majority = mock(MongoCollection.class);
        FindIterable<Document> found = mock(FindIterable.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.withReadConcern(ReadConcern.MAJORITY)).thenReturn(majority);
        when(majority.find(any(Bson.class))).thenReturn(found);
        when(found.first()).thenReturn(null);

        assertTrue(new MongoHealthProfileStore(collection).readFromPrimary("agent").isEmpty());

        verify(collection, never()).find(any(Bson.class));
    }
}
