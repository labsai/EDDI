/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security.spaces;

import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.changes.ChangeKind;
import ai.labs.eddi.configs.changes.ConfigChangeRecorder;
import ai.labs.eddi.configs.descriptors.ConfigResourceTypes;
import ai.labs.eddi.configs.descriptors.model.DocumentDescriptor;
import ai.labs.eddi.configs.descriptors.model.ResourceGrant;
import ai.labs.eddi.configs.descriptors.mongo.DocumentDescriptorStore;
import ai.labs.eddi.datastore.DescriptorStore;
import ai.labs.eddi.datastore.IResourceStorage;
import ai.labs.eddi.datastore.IResourceStorageFactory;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.mongo.MongoResourceStorageFactory;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.DocumentBuilder;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.engine.security.spaces.directory.UserDirectory;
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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
     * A rename, a versioned save and a delete that each read the row, and let the
     * erasure run to completion before they write (#1736). None may put the name
     * back, on the row it writes or on the history it leaves.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void aWriteReadBeforeThePassDoesNotBringTheNameBack(Backend backend) throws Exception {
        String collection = "ownership" + SEQ.incrementAndGet();
        var builder = new DocumentBuilder(SERIALIZATION);
        var store = new DescriptorStore<>(backend.factory(), builder, DocumentDescriptor.class, collection);
        IResourceStorage<DocumentDescriptor> raw = backend.factory().create(collection, builder, DocumentDescriptor.class);
        UnaryOperator<DocumentDescriptor> erase = d -> ConfigurationOwnershipGdprParticipant.pseudonymize(d, PRINCIPAL, PSEUDONYM);
        Runnable pass = () -> {
            try {
                store.rewriteMatching(matches(PRINCIPAL), erase);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        };
        // Looked at after every step: the next step's pass would clean up behind it.
        List<String> leaks = new ArrayList<>();
        String saved = namingThePerson(store, backend);
        store.updateDescriptor(saved, 1, afterFirstRead(pass, d -> named(d, "saved")));
        noteLeak(leaks, "save", backend, collection);
        String renamed = namingThePerson(store, backend);
        store.modifyDescriptor(renamed, 1, afterFirstRead(pass, d -> named(d, "renamed")));
        noteLeak(leaks, "rename", backend, collection);
        String old = namingThePerson(store, backend);
        store.updateDescriptor(old, 1, d -> d);
        store.rewriteDescriptor(old, 1, afterFirstRead(pass, d -> named(d, "history")));
        noteLeak(leaks, "history", backend, collection);
        String removed = namingThePerson(store, backend);
        var tombstone = raw.newHistoryResourceFor(raw.read(removed, 1), true);
        pass.run();
        raw.storeHistoryAndRemove(tombstone, removed, 1);
        noteLeak(leaks, "delete", backend, collection);

        assertEquals(List.of(), leaks, backend + ": these writes brought the name back");
        assertEquals("saved", store.readDescriptor(saved, 2).getName());
        assertEquals("renamed", store.readDescriptor(renamed, 1).getName());
        assertEquals("history", store.readDescriptorWithHistory(old, 1).getName());
        assertTrue(raw.readHistory(removed, 1).isDeleted());
        assertNull(raw.read(removed, 1));
    }

    private static void noteLeak(List<String> leaks, String step, Backend backend, String collection) throws Exception {
        if (backend.rawRows().apply(collection).stream().anyMatch(row -> row.contains(PRINCIPAL))) {
            leaks.add(step);
        }
    }

    private static String namingThePerson(DescriptorStore<DocumentDescriptor> store, Backend backend) throws Exception {
        String id = backend.newId().get();
        store.createDescriptor(id, 1, descriptor(id, 1, PRINCIPAL, Subjects.teamSpace("ops"), List.of()));
        return id;
    }

    private static DocumentDescriptor named(DocumentDescriptor descriptor, String name) {
        descriptor.setName(name);
        return descriptor;
    }

    /**
     * {@code change}, with {@code interruption} run between the row being read for
     * the first attempt and that attempt's write.
     */
    private static UnaryOperator<DocumentDescriptor> afterFirstRead(Runnable interruption, UnaryOperator<DocumentDescriptor> change) {
        AtomicBoolean interrupted = new AtomicBoolean();
        return stored -> {
            if (interrupted.compareAndSet(false, true)) {
                interruption.run();
            }
            return change.apply(stored);
        };
    }

    /**
     * A revoke through the sharing service landing between another writer's read
     * and its write stays revoked, whichever writer it is: a second sharing change
     * on the same resource, a save that carries the descriptor read before the
     * revoke forward, an in-place write of that copy, and one addressed at the
     * version the save superseded.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("backends")
    void aRevokeSurvivesEveryConcurrentWriter(Backend backend) throws Exception {
        var store = new DocumentDescriptorStore(backend.factory(), new DocumentBuilder(SERIALIZATION), mock(ConfigChangeRecorder.class));
        ResourceAccessGuard guard = mock(ResourceAccessGuard.class);
        when(guard.mayManageSharing(any())).thenReturn(true);
        when(guard.stampModification(any())).thenAnswer(i -> DescriptorAccess.rebuildIndex(i.getArgument(0)));
        var sharing = new ResourceSharingService(store, guard, mock(ConfigGraphResolver.class), mock(UserDirectory.class), null, null,
                ConfigResourceTypes.of("llm", "ai.labs.llm"));
        String bob = Subjects.user("bob");
        String carol = Subjects.user("carol");

        String id = backend.newId().get();
        store.createDescriptor(id, 1, descriptor(id, 1, "alice", Subjects.teamSpace("ops"),
                List.of(new ResourceGrant(bob, "VIEW", "alice", new Date()))), ChangeKind.NONE);

        // Two sharing changes: Bob is revoked while Carol is being added.
        AtomicBoolean revoking = new AtomicBoolean();
        when(guard.stampModification(any())).thenAnswer(i -> {
            if (revoking.compareAndSet(false, true)) {
                assertEquals(List.of(id), sharing.revoke(id, bob, false).updatedIds());
            }
            return DescriptorAccess.rebuildIndex(i.getArgument(0));
        });
        assertEquals(List.of(id), sharing.share(id, carol, AccessLevel.VIEW, false).updatedIds());
        assertEquals(List.of(carol), subjects(store.readDescriptor(id, 1)));

        // In place, from a copy read before the revoke.
        DocumentDescriptor stale = store.readDescriptor(id, 1);
        sharing.revoke(id, carol, false);
        store.setDescriptor(id, 1, named(stale, "synced"), ChangeKind.SYNC);
        assertEquals(List.of(), subjects(store.readDescriptor(id, 1)));
        assertEquals("synced", store.readDescriptor(id, 1).getName());

        // A save, from a copy read before the revoke.
        sharing.share(id, bob, AccessLevel.VIEW, false);
        stale = store.readDescriptor(id, 1);
        sharing.revoke(id, bob, false);
        store.updateDescriptor(id, 1, named(stale, "saved"), ChangeKind.UPDATE);
        DocumentDescriptor current = store.readDescriptor(id, 2);
        assertEquals(List.of(), subjects(current));
        assertEquals("saved", current.getName());
        assertEquals(DescriptorAccess.buildIndex(current), current.getAccessIndex());
        assertEquals(List.of(), subjects(store.readDescriptorWithHistory(id, 1)));

        // In place on the version the save superseded.
        stale.setGrants(List.of(new ResourceGrant(bob, "VIEW", "alice", new Date())));
        store.setDescriptor(id, 1, stale, ChangeKind.SYNC);
        assertEquals(List.of(), subjects(store.readDescriptorWithHistory(id, 1)));

        // The current version only: nothing is written into history.
        assertThrows(IResourceStore.ResourceModifiedException.class,
                () -> store.modifyDescriptor(id, 1, d -> named(d, "late"), ChangeKind.RENAME));
        assertEquals("saved", store.readDescriptorWithHistory(id, 1).getName());
    }

    private static List<String> subjects(DocumentDescriptor descriptor) {
        return descriptor.getGrants().stream().map(ResourceGrant::getSubject).toList();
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
