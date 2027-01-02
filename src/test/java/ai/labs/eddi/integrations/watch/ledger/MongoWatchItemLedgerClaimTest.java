/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.result.UpdateResult;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;

import static com.mongodb.MongoClientSettings.getDefaultCodecRegistry;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MongoWatchItemLedgerClaimTest {

    @SuppressWarnings("unchecked")
    @Test
    void aClaimThatFailsHalfWayGivesItsRowsBack() {
        MongoCollection<Document> rows = mock(MongoCollection.class);
        MongoCollection<Document> locks = mock(MongoCollection.class);
        var database = mock(MongoDatabase.class);
        when(database.getCollection(MongoWatchItemLedger.COLLECTION)).thenReturn(rows);
        when(database.getCollection(MongoWatchItemLedger.LOCKS)).thenReturn(locks);
        FindIterable<Document> due = mock(FindIterable.class, RETURNS_DEEP_STUBS);
        when(rows.find(any(Bson.class))).thenReturn(due);
        when(due.sort(any()).first()).thenReturn(new Document("deliveryId", "d1"));
        var failure = new IllegalStateException("connection lost");
        when(rows.updateMany(any(Bson.class), any(Bson.class))).thenThrow(failure).thenReturn(mock(UpdateResult.class));
        var ledger = new MongoWatchItemLedger(database);

        var thrown = assertThrows(IllegalStateException.class,
                () -> ledger.claim("int-1", 5, Instant.parse("2026-12-29T10:00:00Z"), Instant.parse("2026-12-29T10:05:00Z")));

        assertSame(failure, thrown);
        var updates = ArgumentCaptor.forClass(Bson.class);
        verify(rows, times(2)).updateMany(any(Bson.class), updates.capture());
        BsonDocument set = updates.getValue().toBsonDocument(BsonDocument.class, getDefaultCodecRegistry()).getDocument("$set");
        assertTrue(set.getString("state").getValue().equals("PENDING") && set.get("claimToken").isNull(), set.toJson());
        assertTrue(!set.containsKey("deliveryId"), "a retried group stays one group");
    }
}
