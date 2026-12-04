/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.refs;

import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A reference update without a user (an activity that carries no Entra object
 * id) must keep the user link GDPR erasure and export find the reference by.
 */
class TeamsConversationReferenceStoreTest {

    private static TeamsConversationReference reference(String userId) {
        return new TeamsConversationReference("app", "a:personal", "personal", "https://smba.trafficmanager.net/emea/", "tenant", "28:bot",
                userId, Instant.parse("2026-11-29T10:00:00Z"));
    }

    @SuppressWarnings("unchecked")
    private static MongoCollection<Document> collection(MongoDatabase database) {
        MongoCollection<Document> collection = mock(MongoCollection.class);
        when(database.getCollection(MongoTeamsConversationReferenceStore.COLLECTION)).thenReturn(collection);
        return collection;
    }

    @Test
    @DisplayName("Mongo: an update without a user sets the other fields and leaves the stored user alone")
    void mongoKeepsTheUser() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> collection = collection(database);
        var store = new MongoTeamsConversationReferenceStore(database);

        store.upsert(reference(null));

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        ArgumentCaptor<UpdateOptions> options = ArgumentCaptor.forClass(UpdateOptions.class);
        verify(collection).updateOne(any(Bson.class), update.capture(), options.capture());
        verify(collection, never()).replaceOne(any(Bson.class), any(Document.class), any(ReplaceOptions.class));
        Document set = (Document) ((Document) update.getValue()).get("$set");
        assertFalse(set.containsKey("userId"), "the update must not touch the user field");
        assertFalse(((Document) update.getValue()).containsKey("$unset"));
        assertEquals("https://smba.trafficmanager.net/emea/", set.get("serviceUrl"));
        assertTrue(options.getValue().isUpsert());
    }

    @Test
    @DisplayName("Mongo: an update with a user sets it")
    void mongoSetsTheUser() {
        MongoDatabase database = mock(MongoDatabase.class);
        MongoCollection<Document> collection = collection(database);
        new MongoTeamsConversationReferenceStore(database).upsert(reference("teams:t:u"));

        ArgumentCaptor<Bson> update = ArgumentCaptor.forClass(Bson.class);
        verify(collection).updateOne(any(Bson.class), update.capture(), any(UpdateOptions.class));
        assertEquals("teams:t:u", ((Document) ((Document) update.getValue()).get("$set")).get("userId"));
    }

    @Test
    @DisplayName("Postgres: the upsert keeps the stored user when the new row has none")
    void postgresKeepsTheUser() {
        String sql = PostgresTeamsConversationReferenceStore.UPSERT.replaceAll("\\s+", " ");
        assertTrue(sql.contains("user_id = COALESCE(EXCLUDED.user_id, teams_conversation_references.user_id)"), sql);
    }
}
