/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.sql.DataSource;
import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GDPR erasure pseudonymises the erased person on configuration descriptors —
 * current rows, historic versions and soft-deleted rows — against a real
 * MongoDB and a real PostgreSQL (rt681 security F5). Before, the change log
 * named the person by pseudonym while every descriptor still named them in
 * plain text.
 */
@DisplayName("Configuration ownership erasure — MongoDB and PostgreSQL alike")
class ConfigurationOwnershipErasureParityTest extends MongoTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final JsonSerialization SERIALIZATION = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());
    private static final String PRINCIPAL = "erased-editor-7f3a";
    private static final String PSEUDONYM = "gdpr-erased:k1:0123abcd";
    private static final String SECOND = "erased-grantee-9c2b";
    private static final String SECOND_PSEUDONYM = "gdpr-erased:k1:4567cdef";

    /**
     * A backend: a factory, a fresh id, and every stored row of the collection as
     * raw text.
     */
    record Backend(String name, IResourceStorageFactory factory, Supplier<String> newId, Function<String, List<String>> rawRows) {
        @Override
        public String toString() {
            return name;
        }
    }

    static Stream<Arguments> backends() {
        Backend mongo = new Backend("mongo", new MongoResourceStorageFactory(getDatabase()), () -> new ObjectId().toHexString(), collection -> {
            List<String> rows = new ArrayList<>();
            for (String name : List.of(collection, collection + ".history")) {
                for (Document doc : getDatabase().getCollection(name).find()) {
                    rows.add(doc.toJson());
                }
            }
            return rows;
        });
        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        Backend postgres = new Backend("postgres", new PostgresResourceStorageFactory(dataSourceInstance, SERIALIZATION),
                () -> UUID.randomUUID().toString(), collection -> postgresRows(dataSourceInstance.get(), collection));
        return Stream.of(Arguments.of(mongo), Arguments.of(postgres));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void everyRowNamingThePersonIsPseudonymised(Backend backend) throws Exception {
        String collection = "ownership" + SEQ.incrementAndGet();
        var store = new DescriptorStore<>(backend.factory(), new DocumentBuilder(SERIALIZATION), DocumentDescriptor.class, collection);

        // The person's own resource, edited once: v1 is history, v2 current.
        String own = backend.newId().get();
        store.createDescriptor(own, 1, descriptor(own, 1, PRINCIPAL, Subjects.personalSpace(PRINCIPAL), List.of()));
        store.updateDescriptor(own, 1, descriptor(own, 2, PRINCIPAL, Subjects.personalSpace(PRINCIPAL), List.of()));
        // A team resource the person owns.
        String team = backend.newId().get();
        store.createDescriptor(team, 1, descriptor(team, 1, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));
        // Someone else's resource shared with the person, then soft-deleted.
        String shared = backend.newId().get();
        store.createDescriptor(shared, 1, descriptor(shared, 1, "colleague", Subjects.personalSpace("colleague"),
                List.of(new ResourceGrant(Subjects.user(PRINCIPAL), "VIEW", "colleague", new Date()),
                        new ResourceGrant(Subjects.team("ops"), "USE", PRINCIPAL, new Date()))));
        store.deleteDescriptor(shared, 1);
        // Nothing to do with the person.
        String other = backend.newId().get();
        store.createDescriptor(other, 1, descriptor(other, 1, "colleague", Subjects.personalSpace("colleague"), List.of()));

        assertTrue(backend.rawRows().apply(collection).stream().anyMatch(row -> row.contains(PRINCIPAL)), "precondition");

        Map<String, List<String>> matches = Map.of(
                ConfigurationOwnershipGdprParticipant.FIELD_OWNER_ID, List.of(PRINCIPAL),
                ConfigurationOwnershipGdprParticipant.FIELD_SPACE_ID, List.of(Subjects.user(PRINCIPAL)),
                ConfigurationOwnershipGdprParticipant.FIELD_GRANT_SUBJECT, List.of(Subjects.user(PRINCIPAL)),
                ConfigurationOwnershipGdprParticipant.FIELD_GRANTED_BY, List.of(PRINCIPAL));
        long rewritten = store.rewriteMatching(matches, d -> ConfigurationOwnershipGdprParticipant.pseudonymize(d, PRINCIPAL, PSEUDONYM));

        // own v2 + own v1 (history) + team v1 + shared v1 (deleted history row)
        assertEquals(4, rewritten);
        for (String row : backend.rawRows().apply(collection)) {
            assertFalse(row.contains(PRINCIPAL), backend + ": a row still names the person: " + row);
        }

        DocumentDescriptor current = store.readDescriptor(own, 2);
        assertEquals(PSEUDONYM, current.getOwnerId());
        assertEquals(Subjects.user(PSEUDONYM), current.getSpaceId());
        assertEquals(DescriptorAccess.buildIndex(current), current.getAccessIndex());
        assertEquals(PSEUDONYM, store.readDescriptorWithHistory(own, 1).getOwnerId());

        DocumentDescriptor teamRow = store.readDescriptor(team, 1);
        assertEquals(PSEUDONYM, teamRow.getOwnerId());
        assertEquals(Subjects.teamSpace("ops"), teamRow.getSpaceId(), "a team resource stays in its team space");
        assertTrue(teamRow.getAccessIndex().contains(Subjects.SPACE_TOKEN_PREFIX + Subjects.encode(Subjects.teamSpace("ops"))));

        // The soft-deleted row was rewritten and is still deleted.
        IResourceStorage<DocumentDescriptor> raw = backend.factory().create(collection, new DocumentBuilder(SERIALIZATION), DocumentDescriptor.class);
        var deleted = raw.readHistory(shared, 1);
        assertTrue(deleted.isDeleted());
        assertEquals(Subjects.user(PSEUDONYM), deleted.getData().getGrants().get(0).getSubject());
        assertEquals(PSEUDONYM, deleted.getData().getGrants().get(1).getGrantedBy());
        assertEquals("colleague", deleted.getData().getOwnerId());

        assertEquals("colleague", store.readDescriptor(other, 1).getOwnerId());
    }

    /**
     * Two erasures of different people named on the same rows. The second runs to
     * completion between the first one's read of a row and its write, once for the
     * current row and once for a history row; neither changes the version or the
     * stamp. Neither person may be restored.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void concurrentErasuresDoNotRestoreEachOther(Backend backend) throws Exception {
        for (int readToInterrupt : List.of(1, 2)) {
            String collection = "ownership" + SEQ.incrementAndGet();
            var store = new DescriptorStore<>(backend.factory(), new DocumentBuilder(SERIALIZATION), DocumentDescriptor.class, collection);
            String id = backend.newId().get();
            List<ResourceGrant> grants = List.of(new ResourceGrant(Subjects.user(SECOND), "VIEW", PRINCIPAL, new Date()));
            store.createDescriptor(id, 1, descriptor(id, 1, PRINCIPAL, Subjects.teamSpace("ops"), grants));
            store.updateDescriptor(id, 1, descriptor(id, 2, PRINCIPAL, Subjects.teamSpace("ops"), grants));

            AtomicInteger reads = new AtomicInteger();
            store.rewriteMatching(matches(PRINCIPAL), d -> {
                if (reads.incrementAndGet() == readToInterrupt) {
                    try {
                        store.rewriteMatching(matches(SECOND),
                                other -> ConfigurationOwnershipGdprParticipant.pseudonymize(other, SECOND, SECOND_PSEUDONYM));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
                return ConfigurationOwnershipGdprParticipant.pseudonymize(d, PRINCIPAL, PSEUDONYM);
            });

            for (String row : backend.rawRows().apply(collection)) {
                assertFalse(row.contains(PRINCIPAL), backend + ": the first person is back: " + row);
                assertFalse(row.contains(SECOND), backend + ": the second person is back: " + row);
            }
            assertEquals(PSEUDONYM, store.readDescriptor(id, 2).getOwnerId());
            assertEquals(Subjects.user(SECOND_PSEUDONYM), store.readDescriptorWithHistory(id, 1).getGrants().get(0).getSubject());
        }
    }

    /**
     * The conditional history write refuses a row whose deleted flag changed since
     * the read, and a row that was removed, which it does not create again.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void conditionalHistoryReplaceNeitherOverwritesNorRecreates(Backend backend) throws Exception {
        String collection = "ownership" + SEQ.incrementAndGet();
        var builder = new DocumentBuilder(SERIALIZATION);
        var store = new DescriptorStore<>(backend.factory(), builder, DocumentDescriptor.class, collection);
        IResourceStorage<DocumentDescriptor> raw = backend.factory().create(collection, builder, DocumentDescriptor.class);
        String id = backend.newId().get();
        store.createDescriptor(id, 1, descriptor(id, 1, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));
        store.updateDescriptor(id, 1, descriptor(id, 2, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));
        var read = raw.readHistory(id, 1);
        var replacement = raw.newHistoryResourceFor(raw.newResource(id, 1, read.getData()), false);

        assertTrue(raw.replaceHistoryIfUnchanged(replacement, read), "an unchanged row is replaced");

        var beforeFlip = raw.readHistory(id, 1);
        assertTrue(raw.replaceHistory(raw.newHistoryResourceFor(raw.newResource(id, 1, beforeFlip.getData()), true)));
        assertFalse(raw.replaceHistoryIfUnchanged(replacement, beforeFlip), "the deleted flag changed since the read");
        assertTrue(raw.readHistory(id, 1).isDeleted());

        var beforeRemoval = raw.readHistory(id, 1);
        raw.removeAllPermanently(id);
        assertFalse(raw.replaceHistoryIfUnchanged(replacement, beforeRemoval));
        assertNull(raw.readHistory(id, 1), "a removed row is not created again");
    }

    /**
     * The documented limit (docs/gdpr-compliance.md, #1736): a versioned save and a
     * delete that read a row before the pass and write after it are accepted,
     * because they check the version only and the pass keeps it. Running the
     * erasure again removes what they brought back.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void aWriteReadBeforeThePassBringsTheNameBackUntilTheNextRun(Backend backend) throws Exception {
        String collection = "ownership" + SEQ.incrementAndGet();
        var builder = new DocumentBuilder(SERIALIZATION);
        var store = new DescriptorStore<>(backend.factory(), builder, DocumentDescriptor.class, collection);
        IResourceStorage<DocumentDescriptor> raw = backend.factory().create(collection, builder, DocumentDescriptor.class);
        UnaryOperator<DocumentDescriptor> erase = d -> ConfigurationOwnershipGdprParticipant.pseudonymize(d, PRINCIPAL, PSEUDONYM);
        String edited = backend.newId().get();
        store.createDescriptor(edited, 1, descriptor(edited, 1, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));
        String removed = backend.newId().get();
        store.createDescriptor(removed, 1, descriptor(removed, 1, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));

        var readForSave = raw.read(edited, 1);
        var archive = raw.newHistoryResourceFor(readForSave, false);
        var successor = raw.newResource(edited, 2, readForSave.getData());
        var tombstone = raw.newHistoryResourceFor(raw.read(removed, 1), true);
        assertEquals(2, store.rewriteMatching(matches(PRINCIPAL), erase));

        raw.storeHistoryAndUpdate(archive, successor, 1);
        raw.storeHistoryAndRemove(tombstone, removed, 1);

        assertEquals(PRINCIPAL, store.readDescriptor(edited, 2).getOwnerId(), "the new version carries the name");
        assertEquals(PRINCIPAL, raw.readHistory(edited, 1).getData().getOwnerId(), "so does the archive");
        assertEquals(PRINCIPAL, raw.readHistory(removed, 1).getData().getOwnerId(), "and the tombstone");

        assertEquals(3, store.rewriteMatching(matches(PRINCIPAL), erase));
        for (String row : backend.rawRows().apply(collection)) {
            assertFalse(row.contains(PRINCIPAL), backend + ": a row still names the person: " + row);
        }
    }

    private static Map<String, List<String>> matches(String principal) {
        return Map.of(
                ConfigurationOwnershipGdprParticipant.FIELD_OWNER_ID, List.of(principal),
                ConfigurationOwnershipGdprParticipant.FIELD_SPACE_ID, List.of(Subjects.user(principal)),
                ConfigurationOwnershipGdprParticipant.FIELD_GRANT_SUBJECT, List.of(Subjects.user(principal)),
                ConfigurationOwnershipGdprParticipant.FIELD_GRANTED_BY, List.of(principal));
    }

    private static DocumentDescriptor descriptor(String id, int version, String owner, String space, List<ResourceGrant> grants) {
        var descriptor = new DocumentDescriptor();
        descriptor.setResource(URI.create("eddi://ai.labs.llm/llmstore/llms/" + id + "?version=" + version));
        descriptor.setName("cfg " + id);
        descriptor.setOwnerId(owner);
        descriptor.setSpaceId(space);
        descriptor.setVisibility("space");
        descriptor.setGrants(new ArrayList<>(grants));
        descriptor.setAccessIndex(DescriptorAccess.buildIndex(descriptor));
        descriptor.setLastModifiedOn(new Date());
        return descriptor;
    }

    private static List<String> postgresRows(DataSource dataSource, String collection) {
        List<String> rows = new ArrayList<>();
        for (String table : List.of("resources", "resources_history")) {
            try (Connection conn = dataSource.getConnection();
                    PreparedStatement ps = conn.prepareStatement("SELECT data::text FROM " + table + " WHERE collection_name = ?")) {
                ps.setString(1, collection);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        rows.add(rs.getString(1));
                    }
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        return rows;
    }
}
