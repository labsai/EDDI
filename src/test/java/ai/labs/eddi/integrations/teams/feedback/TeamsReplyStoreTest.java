/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.integrations.teams.feedback.ITeamsReplyStore.TeamsReply;
import com.mongodb.MongoClientSettings;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.ReplaceOptions;
import org.bson.BsonDocument;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An expired row must never answer a feedback click, whether or not the TTL
 * monitor (Mongo) or the sweep (Postgres) has removed it yet.
 */
@SuppressWarnings("unchecked")
class TeamsReplyStoreTest {

    private static String render(Bson bson) {
        BsonDocument document = bson.toBsonDocument(BsonDocument.class, MongoClientSettings.getDefaultCodecRegistry());
        return document.toJson();
    }

    @Test
    @DisplayName("Mongo: find asks only for rows that have not expired")
    void mongoFindSkipsExpired() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> collection = mock(MongoCollection.class);
        when(database.getCollection(MongoTeamsReplyStore.COLLECTION)).thenReturn(collection);
        FindIterable<Document> found = mock(FindIterable.class);
        when(collection.find(any(Bson.class))).thenReturn(found);

        new MongoTeamsReplyStore(database).find("app", "19:c@thread.tacv2", "m1");

        ArgumentCaptor<Bson> filter = ArgumentCaptor.forClass(Bson.class);
        verify(collection).find(filter.capture());
        String json = render(filter.getValue());
        assertTrue(json.contains("\"expiresAt\": {\"$gt\""), json);
        assertTrue(json.contains("\"messageId\": \"m1\""), json);
    }

    @Test
    @DisplayName("Postgres: find asks only for rows that have not expired")
    void postgresFindSkipsExpired() {
        assertTrue(PostgresTeamsReplyStore.FIND.endsWith("AND expires_at > ?"), PostgresTeamsReplyStore.FIND);
    }

    @Test
    @DisplayName("Mongo: put replaces the row of its message, upserting")
    void mongoPut() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> collection = mock(MongoCollection.class);
        when(database.getCollection(MongoTeamsReplyStore.COLLECTION)).thenReturn(collection);

        new MongoTeamsReplyStore(database).put(new TeamsReply("app", "c", "m1", "conv", 2, "teams:t:u", Instant.parse("2026-12-05T00:00:00Z")));

        ArgumentCaptor<Document> document = ArgumentCaptor.forClass(Document.class);
        ArgumentCaptor<ReplaceOptions> options = ArgumentCaptor.forClass(ReplaceOptions.class);
        verify(collection).replaceOne(any(Bson.class), document.capture(), options.capture());
        assertEquals(2, document.getValue().get("stepIndex"));
        assertEquals("teams:t:u", document.getValue().get("userId"));
        assertTrue(options.getValue().isUpsert());
    }
}
