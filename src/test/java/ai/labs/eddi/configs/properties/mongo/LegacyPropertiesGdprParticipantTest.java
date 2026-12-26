/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.properties.mongo;

import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgContext;
import org.bson.types.ObjectId;
import ai.labs.eddi.configs.properties.IUserMemoryStore;
import ai.labs.eddi.engine.gdpr.IGdprParticipant.Operation;
import ai.labs.eddi.secrets.sanitize.SecretScrubber;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.MongoCursor;
import com.mongodb.client.MongoDatabase;
import com.mongodb.client.model.Filters;
import com.mongodb.client.result.DeleteResult;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@SuppressWarnings("unchecked")
class LegacyPropertiesGdprParticipantTest {

    private static final Bson OF_USER = Filters.eq("userId", "user-1");

    private MongoDatabase database;
    private MongoCollection<Document> properties;
    private MongoCollection<Document> backup;

    @BeforeEach
    void setUp() {
        database = mock(MongoDatabase.class);
        properties = mock(MongoCollection.class);
        backup = mock(MongoCollection.class);
        when(database.getCollection("properties")).thenReturn(properties);
        when(database.getCollection("properties_migrated_v6")).thenReturn(backup);
    }

    private LegacyPropertiesGdprParticipant participant(String datastore) {
        var migration = new PropertiesMigrationService(database, mock(IUserMemoryStore.class), datastore,
                new SecretScrubber(new ObjectMapper()), List.of("userInfo"));
        return new LegacyPropertiesGdprParticipant(database, migration, datastore);
    }

    private static void holds(MongoCollection<Document> collection, Document... documents) {
        FindIterable<Document> found = mock(FindIterable.class);
        Iterator<Document> rows = List.of(documents).iterator();
        MongoCursor<Document> cursor = mock(MongoCursor.class);
        when(cursor.hasNext()).thenAnswer(call -> rows.hasNext());
        when(cursor.next()).thenAnswer(call -> rows.next());
        when(found.iterator()).thenReturn(cursor);
        when(collection.find(any(Bson.class))).thenReturn(found);
    }

    @Test
    @DisplayName("an erasure removes the person's documents from both collections and counts them")
    void erasesBoth() {
        when(properties.deleteMany(OF_USER)).thenReturn(DeleteResult.acknowledged(1));
        when(backup.deleteMany(OF_USER)).thenReturn(DeleteResult.acknowledged(2));

        assertEquals(3, participant("mongodb").erase("user-1"));
    }

    @Test
    @DisplayName("an export carries the person's values and names the credentials it leaves out")
    void exportsWithoutCredentials() {
        holds(properties);
        holds(backup, new Document("_id", "x").append("userId", "user-1").append("city", "Vienna").append("userInfo",
                new Document("name", "Ada").append("token", "fixture-token-value")).append("apiKey", "fixture-api-key-value"));

        var section = (List<Map<String, Object>>) participant("mongodb").export("user-1");

        assertEquals(1, section.size());
        assertEquals(Map.of("city", "Vienna", "userInfo", Map.of("name", "Ada")), section.getFirst().get("properties"));
        assertEquals(List.of("userInfo.token", "apiKey"), section.getFirst().get("withheldCredentials"));
    }

    @Test
    @DisplayName("a reference to another document is exported as text and takes nothing beside it away")
    void exportsObjectIds() {
        String id = "0123456789abcdef01234567";
        holds(backup);
        holds(properties, new Document("userId", "user-1").append("reference", new ObjectId(id))
                .append("profile", new Document("name", "Ada").append("reference", new ObjectId(id)))
                .append("visited", List.of(new ObjectId(id), new Document("place", new ObjectId(id)))));

        var section = (List<Map<String, Object>>) participant("mongodb").export("user-1");

        assertEquals(Map.of("reference", id, "profile", Map.of("name", "Ada", "reference", id), "visited", List.of(id, Map.of("place", id))),
                section.getFirst().get("properties"));
        assertNull(section.getFirst().get("withheldCredentials"));
    }

    @Test
    @DisplayName("a person without version 5 data gets no section")
    void nothingHeld() {
        holds(properties);
        holds(backup);

        assertNull(participant("mongodb").export("user-1"));
    }

    @Test
    @DisplayName("documents that name no user are reported, because no request can reach them")
    void ownerlessDocuments() {
        when(backup.countDocuments(any(Bson.class))).thenReturn(4L);

        List<String> notices = participant("mongodb").notices("user-1", Operation.ERASURE);

        assertEquals(1, notices.size());
        assertTrue(notices.getFirst().startsWith("4 document(s)"), notices.getFirst());
    }

    @Test
    @DisplayName("once organisations are told apart, a request reaches the caller's organisation only")
    void otherOrganisations() throws Exception {
        Bson ofUserInOrg = Filters.and(Filters.eq("orgId", "acme"), OF_USER);
        when(properties.deleteMany(any())).thenReturn(DeleteResult.acknowledged(0));
        when(backup.deleteMany(any())).thenReturn(DeleteResult.acknowledged(0));
        when(backup.countDocuments(Filters.eq("orgId", null))).thenReturn(2L);
        holds(properties);
        holds(backup, new Document("userId", "user-1").append("orgId", "acme").append("city", "Vienna"));

        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(new OrgId("acme"), () -> {
            var participant = participant("mongodb");
            participant.erase("user-1");
            var section = (List<Map<String, Object>>) participant.export("user-1");
            assertEquals(Map.of("city", "Vienna"), section.getFirst().get("properties"));
            List<String> notices = participant.notices("user-1", Operation.ERASURE);
            assertEquals(1, notices.size());
            assertTrue(notices.getFirst().startsWith("2 document(s)") && notices.getFirst().contains("no organisation"), notices.getFirst());
            return null;
        }));

        verify(properties).deleteMany(ofUserInOrg);
        verify(backup).deleteMany(ofUserInOrg);
        verify(properties).find(ofUserInOrg);
        verify(backup).find(ofUserInOrg);
    }

    @Test
    @DisplayName("PostgreSQL never held version 5 data, so nothing is asked")
    void postgres() {
        var participant = participant("postgres");

        assertEquals(0, participant.erase("user-1"));
        assertNull(participant.export("user-1"));
        assertEquals(List.of(), participant.notices("user-1", Operation.EXPORT));
        verifyNoInteractions(database);
    }
}
