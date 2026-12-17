/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.mongo;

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

class MongoHealthReportLinkStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    @DisplayName("a token lookup reads the primary: a miss is cached by the endpoint, so a lagging secondary must not answer it")
    void tokenLookupReadsThePrimary() {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        MongoCollection<Document> primary = mock(MongoCollection.class);
        FindIterable<Document> found = mock(FindIterable.class);
        when(collection.withReadPreference(ReadPreference.primary())).thenReturn(primary);
        when(primary.find(any(Bson.class))).thenReturn(found);

        assertTrue(new MongoHealthReportLinkStore(collection).findByTokenHash("hash").isEmpty());

        verify(primary).find(any(Bson.class));
        verify(collection, never()).find(any(Bson.class));
    }
}
