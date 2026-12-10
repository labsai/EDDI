/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr.mongo;

import com.mongodb.ReadConcern;
import com.mongodb.ReadPreference;
import com.mongodb.WriteConcern;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The erased-subject record is read from the primary with majority read
 * concern, not through the client's {@code nearest()} default: a write's
 * after-append erasure check runs right after an erasure may have recorded the
 * person, and a lagging secondary would answer "not erased" for a record
 * already committed.
 */
class MongoErasedSubjectStoreTest {

    @Test
    @SuppressWarnings("unchecked")
    void erasedAt_readsThePrimaryWithMajorityReadConcern_notTheNearestMember() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> nearestView = mock(MongoCollection.class);
        MongoCollection<Document> primaryView = mock(MongoCollection.class);
        MongoCollection<Document> majorityReadView = mock(MongoCollection.class);
        MongoCollection<Document> majorityView = mock(MongoCollection.class);
        when(database.getCollection(MongoErasedSubjectStore.COLLECTION)).thenReturn(nearestView);
        when(nearestView.withReadPreference(ReadPreference.primary())).thenReturn(primaryView);
        when(primaryView.withReadConcern(ReadConcern.MAJORITY)).thenReturn(majorityReadView);
        when(majorityReadView.withWriteConcern(WriteConcern.MAJORITY)).thenReturn(majorityView);

        // A lagging secondary has not applied the erasure record; the primary holds it.
        FindIterable<Document> stale = findReturning(List.of());
        when(nearestView.find(any(Bson.class))).thenReturn(stale);
        Instant erasedAt = Instant.parse("2026-12-08T10:15:30.123Z");
        FindIterable<Document> fresh = findReturning(List.of(new Document(MongoErasedSubjectStore.ID, "token")
                .append(MongoErasedSubjectStore.ERASED_AT, erasedAt.toEpochMilli())));
        when(majorityView.find(any(Bson.class))).thenReturn(fresh);

        Optional<Instant> answer = new MongoErasedSubjectStore(database).erasedAt(List.of("token"));

        assertEquals(Optional.of(erasedAt), answer);
        verify(nearestView, never()).find(any(Bson.class));
    }

    @SuppressWarnings("unchecked")
    private static FindIterable<Document> findReturning(List<Document> documents) {
        FindIterable<Document> iterable = mock(FindIterable.class);
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        var iterator = documents.iterator();
        when(cursor.hasNext()).thenAnswer(invocation -> iterator.hasNext());
        when(cursor.next()).thenAnswer(invocation -> iterator.next());
        when(iterable.iterator()).thenReturn(cursor);
        return iterable;
    }
}
