/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.refs;

import ai.labs.eddi.datastore.postgres.PostgresSchemaTestSupport;
import ai.labs.eddi.integrations.teams.refs.ITeamsConversationReferenceStore.TeamsConversationReference;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.ReplaceOptions;
import com.mongodb.client.model.UpdateOptions;
import jakarta.enterprise.inject.Instance;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A reference update without a user (an activity that carries no Entra object
 * id) must keep the user link GDPR erasure and export find the reference by.
 */
class TeamsConversationReferenceStoreTest {
    private static final char NUL = 0;
    private static final char REPLACEMENT = 0xFFFD;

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

    @Test
    @DisplayName("Postgres: a NUL in a stored value is bound as U+FFFD, which PostgreSQL accepts")
    void postgresBindsStorableText() throws Exception {
        PostgresSchemaTestSupport.reset();
        DataSource dataSource = mock(DataSource.class);
        Connection connection = mock(Connection.class);
        PreparedStatement prepared = mock(PreparedStatement.class);
        ResultSet rows = mock(ResultSet.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(mock(Statement.class));
        when(connection.prepareStatement(anyString())).thenReturn(prepared);
        when(prepared.executeQuery()).thenReturn(rows);
        @SuppressWarnings("unchecked")
        Instance<DataSource> instance = mock(Instance.class);
        when(instance.get()).thenReturn(dataSource);

        new PostgresTeamsConversationReferenceStore(instance).upsert(new TeamsConversationReference("app", "a:personal", "personal",
                "https://smba.trafficmanager.net/emea/" + NUL, "tenant", "28:bot", "teams:t:u", Instant.parse("2026-11-29T10:00:00Z")));

        verify(prepared).setString(4, "https://smba.trafficmanager.net/emea/" + REPLACEMENT);
    }
}
