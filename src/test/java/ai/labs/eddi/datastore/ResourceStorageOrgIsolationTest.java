/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoResourceStorage;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorage;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The generic resource storage keeps each org's configuration to itself, on
 * MongoDB and PostgreSQL alike (organizations Phase 1, packages 7a and 7f).
 * <p>
 * Every call another org makes here carries the owner's real id, version and
 * field values, so only the org scope can refuse it. The owner's raw records,
 * live and archived, must be the same afterwards, and the identical call by the
 * owner must succeed: a call that fails for everybody proves nothing.
 */
@DisplayName("Resource storage: one org's configuration is out of another's reach (MongoDB and PostgreSQL)")
class ResourceStorageOrgIsolationTest extends MongoTestBase {

    private static final String COLLECTION = "org_isolation_resources";
    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");

    /** A typed configuration, as every production storage holds. */
    public static class Config {
        @JsonProperty
        public String name;
        @JsonProperty
        public String status;
        @JsonProperty
        public long counter;

        public Config() {
        }

        Config(String name) {
            this.name = name;
            this.status = "open";
            this.counter = 7;
        }
    }

    private static IResourceStorage<Config> mongo;
    private static IResourceStorage<Config> postgres;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStorages() {
        postgresDataSource = PostgresTestBase.createDataSourceInstance().get();
        mongo = new MongoResourceStorage<>(getDatabase(), COLLECTION, documentBuilder, Config.class);
        postgres = new PostgresResourceStorage<>(postgresDataSource, COLLECTION, jsonSerialization, Config.class);
    }

    // ─── reads ──────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("no read finds another org's versions, live or archived")
    void readsFindNothing(String backend) throws Exception {
        var storage = storage(backend);
        String name = "name-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, name);
            var live = List.of(resourceId(id, 2));

            OrgContext.callAs(BETA, () -> {
                assertTrue(storage.readMany(live).isEmpty(), "read many");
                assertNull(storage.readHistory(id, 1), "read an archived version");
                assertNull(storage.readHistoryLatest(id), "read the latest archived version");
                assertTrue(storage.findResourceIdsContaining("name", name).isEmpty(), "live versions containing a value");
                assertTrue(storage.findHistoryResourceIdsContaining("name", name).isEmpty(), "archived versions containing a value");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals(1, storage.readMany(live).size(), "the owner reads many");
                assertNotNull(storage.readHistory(id, 1), "the owner reads the archived version");
                assertNotNull(storage.readHistoryLatest(id), "the owner reads the latest archived version");
                assertEquals(1, storage.findResourceIdsContaining("name", name).size(), "the owner finds the live version");
                assertEquals(1, storage.findHistoryResourceIdsContaining("name", name).size(), "the owner finds the archived version");
                return null;
            });
            return null;
        });
    }

    // ─── conditional writes ─────────────────────────────────────

    /** One conditional write on a resource whose live version is 2. */
    @FunctionalInterface
    private interface Write {
        void run(IResourceStorage<Config> storage, String id, Config next) throws Exception;
    }

    private static IResourceStorage.IResource<Config> next(IResourceStorage<Config> storage, String id, Config config) throws Exception {
        return storage.newResource(id, 3, config);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("no conditional write reaches another org's resource, though every condition holds")
    void conditionalWritesAreRefused(String backend) throws Exception {
        Map<String, Write> writes = new LinkedHashMap<>();
        writes.put("storeIfFieldEquals", (s, id, config) -> s.storeIfFieldEquals(next(s, id, config), "status", "open"));
        writes.put("storeIfFieldEquals(long)", (s, id, config) -> s.storeIfFieldEquals(next(s, id, config), "counter", 7L));
        writes.put("storeIfFieldEqualsOrMissing, equal", (s, id, config) -> s.storeIfFieldEqualsOrMissing(next(s, id, config), "status", "open"));
        writes.put("storeIfFieldEqualsOrMissing, missing", (s, id, config) -> s.storeIfFieldEqualsOrMissing(next(s, id, config), "absent", "x"));
        writes.put("storeIfFieldsEqual", (s, id, config) -> s.storeIfFieldsEqual(next(s, id, config), Map.of("status", "open")));
        OrgTestLayout.inMultiMode(() -> {
            for (var write : writes.entrySet()) {
                refusedToBetaThenDoneByAcme(backend, write.getKey(), IResourceStore.ResourceNotFoundException.class, write.getValue());
            }
            refusedToBetaThenDoneByAcme(backend, "storeIfCurrentVersion", IResourceStore.ResourceModifiedException.class,
                    (s, id, config) -> s.storeIfCurrentVersion(next(s, id, config), 2));
            return null;
        });
    }

    private static void refusedToBetaThenDoneByAcme(String backend, String call, Class<? extends Exception> refusal, Write write) throws Exception {
        var storage = storage(backend);
        String id = createWithHistory(storage, "acme's");
        var before = rawRows(backend, id);

        OrgContext.callAs(BETA, () -> assertThrows(refusal, () -> write.run(storage, id, new Config("beta's")), call));
        assertEquals(before, rawRows(backend, id), call + " changed nothing of acme's");

        OrgContext.callAs(ACME, () -> {
            write.run(storage, id, new Config("acme's next"));
            assertEquals("acme's next", storage.read(id, 3).getData().name, call + " works for the owner");
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("another org sets no field, replaces no archived version and removes nothing for good")
    void inPlaceWritesAndRemovalsAreRefused(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, "acme's");
            var before = rawRows(backend, id);

            OrgContext.callAs(BETA, () -> {
                assertFalse(storage.setFieldsIf(id, Map.of("name", "beta's"), "status", List.of("open")), "guarded set");
                assertFalse(storage.setFieldsIf(id, Map.of("name", "beta's"), null, null), "unguarded set");
                assertFalse(storage.replaceHistory(history(storage, id, 1, "beta's")), "replace an archived version");
                assertFalse(storage.removeIfFieldsEqual(id, Map.of("status", "open")), "guarded removal");
                storage.removeAllPermanently(id);
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing of acme's changed");

            OrgContext.callAs(ACME, () -> {
                assertTrue(storage.setFieldsIf(id, Map.of("name", "set"), "status", List.of("open")), "the owner sets a field");
                assertEquals("set", storage.read(id, 2).getData().name);
                assertTrue(storage.replaceHistory(history(storage, id, 1, "replaced")), "the owner replaces an archived version");
                assertEquals("replaced", storage.readHistory(id, 1).getData().name);
                storage.removeAllPermanently(id);
                return null;
            });
            assertEquals(List.of(), rawRows(backend, id), "the owner removes everything");
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("a guarded removal needs a field to compare, and removes the row only when it matches")
    void guardedRemovalNeedsAField(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, "acme's");
            OrgContext.callAs(ACME, () -> {
                assertThrows(IllegalArgumentException.class, () -> storage.removeIfFieldsEqual(id, Map.of()));
                assertThrows(IllegalArgumentException.class, () -> storage.removeIfFieldsEqual(id, null));
                assertFalse(storage.removeIfFieldsEqual(id, Map.of("status", "closed")));
                assertNotNull(storage.read(id, 2));
                assertTrue(storage.removeIfFieldsEqual(id, Map.of("status", "open")));
                assertNull(storage.read(id, 2));
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("another org that holds the exact rows still replaces neither the live row nor the archived one")
    void replacingAnUnchangedRowIsRefused(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, "acme's");
            var live = OrgContext.callAs(ACME, () -> storage.read(id, 2));
            var archived = OrgContext.callAs(ACME, () -> storage.readHistory(id, 1));
            var before = rawRows(backend, id);

            OrgContext.callAs(BETA, () -> {
                assertFalse(storage.replaceIfUnchanged(storage.newResource(id, 2, new Config("beta's")), live), "live row");
                assertFalse(storage.replaceHistoryIfUnchanged(history(storage, id, 1, "beta's"), archived), "archived row");
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing of acme's changed");

            OrgContext.callAs(ACME, () -> {
                assertTrue(storage.replaceIfUnchanged(storage.newResource(id, 2, new Config("rewritten")), live), "the owner's live row");
                assertTrue(storage.replaceHistoryIfUnchanged(history(storage, id, 1, "rewritten"), archived), "the owner's archived row");
                assertEquals("rewritten", storage.read(id, 2).getData().name, "still the owner's after the rewrite");
                assertEquals("rewritten", storage.readHistory(id, 1).getData().name, "still the owner's after the rewrite");
                assertFalse(storage.replaceIfUnchanged(storage.newResource(id, 2, new Config("late")), live), "changed since it was read");
                return null;
            });
            return null;
        });
    }

    // ─── conditional update and archive-on-delete ───────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("another org's archive-and-update-if-unchanged does nothing, though it holds the exact row")
    void conditionalArchivingUpdateIsRefused(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            var read = OrgContext.callAs(ACME, () -> {
                var resource = storage.newResource(new Config("acme's"));
                storage.store(resource);
                return storage.read(resource.getId(), 1);
            });
            String id = read.getId();
            var before = rawRows(backend, id);

            OrgContext.callAs(BETA, () -> {
                assertFalse(storage.storeHistoryAndUpdateIfUnchanged(storage.newResource(id, 2, new Config("beta's")), read));
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing changed and no archived row of beta's was left");

            OrgContext.callAs(ACME, () -> {
                assertTrue(storage.storeHistoryAndUpdateIfUnchanged(storage.newResource(id, 2, new Config("second")), read), "the owner updates");
                assertEquals("second", storage.read(id, 2).getData().name);
                assertEquals("acme's", storage.readHistory(id, 1).getData().name, "and the version read is archived");
                return null;
            });
            assertEquals("acme", archivedOrg(backend, id, 1), "the archived row is stamped");
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("the delete archives the row it removed, stamped, and another org's delete changes nothing")
    void theRemovedRowIsArchivedForItsOrgOnly(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, "acme's");
            var stale = OrgContext.callAs(ACME, () -> {
                var read = storage.read(id, 2);
                var tombstone = storage.newHistoryResourceFor(read, true);
                // rewritten in place after the caller read it, as a GDPR erasure does
                assertTrue(storage.replaceIfUnchanged(storage.newResource(id, 2, new Config("rewritten")), read));
                return tombstone;
            });
            var before = rawRows(backend, id);

            OrgContext.callAs(BETA, () -> {
                storage.storeHistoryAndRemove(stale, id, 2);
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing changed and nothing was added");

            OrgContext.callAs(ACME, () -> {
                storage.storeHistoryAndRemove(stale, id, 2);
                assertNull(storage.read(id, 2));
                assertEquals("rewritten", storage.readHistory(id, 2).getData().name, "what was removed, not what was read");
                assertTrue(storage.readHistory(id, 2).isDeleted());
                return null;
            });
            assertEquals("acme", archivedOrg(backend, id, 2), "the archived row is stamped");
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("a row from before organizations is still updated if unchanged and archived on delete, with stamped history")
    void aRowWithoutAnOrgIsStillUnchanged(String backend) throws Exception {
        var storage = storage(backend);
        inDefault(() -> {
            var resource = storage.newResource(new Config("old"));
            storage.store(resource);
            String id = resource.getId();
            dropOrg(backend, id);

            var read = storage.read(id, 1);
            assertTrue(storage.storeHistoryAndUpdateIfUnchanged(storage.newResource(id, 2, new Config("next")), read), "unchanged");
            assertEquals("default", archivedOrg(backend, id, 1));

            dropOrg(backend, id);
            var tombstone = storage.newHistoryResourceFor(storage.read(id, 2), true);
            storage.storeHistoryAndRemove(tombstone, id, 2);
            assertNull(storage.read(id, 2));
            assertTrue(storage.readHistory(id, 2).isDeleted());
            assertEquals("default", archivedOrg(backend, id, 2));
            return null;
        });
    }

    // ─── creates and archives ───────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("an id another org uses cannot be created or stored over, and the refusal names nothing")
    void aTakenIdIsRefused(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = createWithHistory(storage, "acme's");
            var before = rawRows(backend, id);

            OrgContext.callAs(BETA, () -> {
                assertRefusedAsCollision(() -> storage.createNew(storage.newResource(id, 2, new Config("beta's"))));
                assertRefusedAsCollision(() -> storage.store(storage.newResource(id, 2, new Config("beta's"))));
                assertRefusedAsCollision(() -> storage.store(history(storage, id, 1, "beta's")));
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing of acme's changed");

            OrgContext.callAs(ACME, () -> {
                // the owner's own duplicate is an ordinary failure, not a collision between
                // orgs
                var duplicate = assertThrows(RuntimeException.class, () -> storage.createNew(storage.newResource(id, 2, new Config("again"))));
                assertFalse(duplicate instanceof OrgCollisionException, "its own id: " + duplicate);
                storage.store(history(storage, id, 1, "archived again"));
                assertEquals("acme's", storage.readHistory(id, 1).getData().name, "its own archived version is accepted and kept as it is");
                storage.store(storage.newResource(id, 2, new Config("stored")));
                assertEquals("stored", storage.read(id, 2).getData().name, "the owner stores over its own");
                var created = storage.newResource(new Config("created"));
                storage.createNew(created);
                assertNotNull(storage.read(created.getId(), created.getVersion()), "the owner creates");
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("another org's archive-and-update and archive-and-delete change nothing and leave no row of its own behind")
    void archivingWritesAreRefused(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> {
                var resource = storage.newResource(new Config("acme's"));
                storage.store(resource);
                return resource.getId();
            });
            var before = rawRows(backend, id);
            assertEquals(1, before.size(), "no archived version yet: a row beta left would take the key acme needs");

            OrgContext.callAs(BETA, () -> {
                assertThrowsExactly(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndUpdate(
                        history(storage, id, 1, "beta's"), storage.newResource(id, 2, new Config("beta's")), 1), "archive and update");
                storage.storeHistoryAndRemove(tombstone(storage, id, 1), id, 1);
                return null;
            });
            assertEquals(before, rawRows(backend, id), "nothing changed and nothing was added");

            OrgContext.callAs(ACME, () -> {
                storage.storeHistoryAndUpdate(history(storage, id, 1, "acme's"), storage.newResource(id, 2, new Config("second")), 1);
                assertEquals("second", storage.read(id, 2).getData().name, "the owner updates");
                assertEquals("acme's", storage.readHistory(id, 1).getData().name, "and its version is archived");
                return null;
            });

            // now that the archived version exists, a second try would meet the owner's
            // row;
            // it is answered like the first one, and like a missing id
            var updated = rawRows(backend, id);
            OrgContext.callAs(BETA, () -> {
                assertThrowsExactly(IResourceStore.ResourceModifiedException.class, () -> storage.storeHistoryAndUpdate(
                        history(storage, id, 1, "beta's"), storage.newResource(id, 3, new Config("beta's")), 2));
                storage.storeHistoryAndRemove(tombstone(storage, id, 2), id, 2);
                return null;
            });
            assertEquals(updated, rawRows(backend, id));

            OrgContext.callAs(ACME, () -> {
                storage.storeHistoryAndRemove(tombstone(storage, id, 2), id, 2);
                assertNull(storage.read(id, 2), "the owner deletes");
                assertTrue(storage.readHistory(id, 2).isDeleted(), "and its tombstone is written");
                return null;
            });
            return null;
        });
    }

    // ─── an archive key another org holds (review finding S2) ───

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("a history key another org holds fails the whole write: nothing is lost and nothing is deleted")
    void aHeldHistoryKeyFailsTheWholeWrite(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String id = betaLiveWithHistoryRowOf(storage, ACME);
            var before = rawRows(backend, id);
            assertEquals(2, before.size());

            OrgContext.callAs(BETA, () -> {
                assertRefusedAsCollision(() -> storage.storeHistoryAndUpdate(
                        history(storage, id, 1, "beta's"), storage.newResource(id, 2, new Config("beta's next")), 1));
                assertEquals(before, rawRows(backend, id), "the update was not applied without its archive");
                var read = storage.read(id, 1);
                assertRefusedAsCollision(() -> storage.storeHistoryAndUpdateIfUnchanged(storage.newResource(id, 2, new Config("beta's next")), read));
                assertEquals(before, rawRows(backend, id), "nor the conditional update");
                assertRefusedAsCollision(() -> storage.storeHistoryAndRemove(tombstone(storage, id, 1), id, 1));
                assertEquals(before, rawRows(backend, id), "the live resource was not deleted without its tombstone");
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("an archived version the same org already wrote is still accepted")
    void theSameOrgsArchivedVersionIsAccepted(String backend) throws Exception {
        var storage = storage(backend);
        OrgTestLayout.inMultiMode(() -> {
            String updated = betaLiveWithHistoryRowOf(storage, BETA);
            String deleted = betaLiveWithHistoryRowOf(storage, BETA);
            OrgContext.callAs(BETA, () -> {
                storage.storeHistoryAndUpdate(history(storage, updated, 1, "beta's"), storage.newResource(updated, 2, new Config("next")), 1);
                assertEquals("next", storage.read(updated, 2).getData().name);
                storage.storeHistoryAndRemove(tombstone(storage, deleted, 1), deleted, 1);
                assertNull(storage.read(deleted, 1));
                assertTrue(storage.readHistory(deleted, 1).isDeleted());
                return null;
            });
            return null;
        });
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("before the marker a taken history key is accepted as it always was, whatever org is on the row")
    void beforeTheMarkerNothingChanges(String backend) throws Exception {
        var storage = storage(backend);
        String updated = inSingleModeWithForeignHistoryRow(storage);
        String deleted = inSingleModeWithForeignHistoryRow(storage);
        inDefault(() -> {
            storage.store(history(storage, updated, 1, "again"));
            storage.storeHistoryAndUpdate(history(storage, updated, 1, "default's"), storage.newResource(updated, 2, new Config("next")), 1);
            assertEquals("next", storage.read(updated, 2).getData().name);
            storage.storeHistoryAndRemove(tombstone(storage, deleted, 1), deleted, 1);
            assertNull(storage.read(deleted, 1));
            assertTrue(storage.readHistory(deleted, 1).isDeleted());
            return null;
        });
    }

    // ─── fixtures ───────────────────────────────────────────────

    private static IResourceStorage<Config> storage(String backend) {
        return backend.equals("mongo") ? mongo : postgres;
    }

    /** acme's resource: version 1 archived, version 2 live, both named alike. */
    private static String createWithHistory(IResourceStorage<Config> storage, String name) throws Exception {
        return OrgContext.callAs(ACME, () -> {
            var first = storage.newResource(new Config(name));
            storage.store(first);
            storage.storeHistoryAndUpdate(storage.newHistoryResourceFor(first, false),
                    storage.newResource(first.getId(), 2, new Config(name)), 1);
            return first.getId();
        });
    }

    /** beta's live version 1, whose history key a row of {@code holder} takes. */
    private static String betaLiveWithHistoryRowOf(IResourceStorage<Config> storage, OrgId holder) throws Exception {
        String id = OrgContext.callAs(BETA, () -> {
            var resource = storage.newResource(new Config("beta's"));
            storage.store(resource);
            return resource.getId();
        });
        OrgContext.callAs(holder, () -> {
            storage.store(history(storage, id, 1, "archived by " + holder.value()));
            return null;
        });
        return id;
    }

    private static String inSingleModeWithForeignHistoryRow(IResourceStorage<Config> storage) throws Exception {
        String id = inDefault(() -> {
            var resource = storage.newResource(new Config("default's"));
            storage.store(resource);
            return resource.getId();
        });
        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            storage.store(history(storage, id, 1, "acme's"));
            return null;
        }));
        return id;
    }

    private static IResourceStorage.IHistoryResource<Config> history(IResourceStorage<Config> storage, String id, int version, String name)
            throws Exception {
        return storage.newHistoryResourceFor(storage.newResource(id, version, new Config(name)), false);
    }

    private static IResourceStorage.IHistoryResource<Config> tombstone(IResourceStorage<Config> storage, String id, int version) throws Exception {
        return storage.newHistoryResourceFor(storage.newResource(id, version, new Config("deleted")), true);
    }

    private static void assertRefusedAsCollision(Executable write) {
        var refused = assertThrows(OrgCollisionException.class, write);
        assertEquals("the record could not be written", refused.getMessage(), "the caller learns nothing about the other org's record");
        assertNull(refused.getCause(), "nor from a cause");
    }

    private static IResourceStore.IResourceId resourceId(String id, int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    /**
     * Every raw record of the resource, the live one and the archived ones, org and
     * deletion flag included.
     */
    private static List<String> rawRows(String backend, String id) throws Exception {
        List<String> rows = new ArrayList<>();
        if (backend.equals("mongo")) {
            getDatabase().getCollection(COLLECTION).find(Filters.eq("_id", new ObjectId(id)))
                    .forEach(document -> rows.add("live " + document.toJson()));
            getDatabase().getCollection(COLLECTION + ".history").find(Filters.eq("_id._id", new ObjectId(id))).sort(new Document("_id._version", 1))
                    .forEach(document -> rows.add("history " + document.toJson()));
            return rows;
        }
        try (Connection conn = postgresDataSource.getConnection()) {
            for (String table : List.of("resources", "resources_history")) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "SELECT t::text FROM " + table + " t WHERE id = ?::uuid AND collection_name = ? ORDER BY version")) {
                    ps.setString(1, id);
                    ps.setString(2, COLLECTION);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            rows.add(table + " " + rs.getString(1));
                        }
                    }
                }
            }
        }
        return rows;
    }

    private static String archivedOrg(String backend, String id, int version) throws Exception {
        if (backend.equals("mongo")) {
            return getDatabase().getCollection(COLLECTION + ".history")
                    .find(Filters.and(Filters.eq("_id._id", new ObjectId(id)), Filters.eq("_id._version", version))).first().getString("orgId");
        }
        try (Connection conn = postgresDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT org_id FROM resources_history WHERE id = ?::uuid AND collection_name = ? AND version = ?")) {
            ps.setString(1, id);
            ps.setString(2, COLLECTION);
            ps.setInt(3, version);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no archived row");
                return rs.getString(1);
            }
        }
    }

    /**
     * Makes the live MongoDB row one written before organizations. A PostgreSQL row
     * of that age already reads as the default org, through the column default.
     */
    private static void dropOrg(String backend, String id) {
        if (backend.equals("mongo")) {
            getDatabase().getCollection(COLLECTION).updateOne(Filters.eq("_id", new ObjectId(id)), Updates.unset("orgId"));
        }
    }

    private static <T> T inDefault(Callable<T> work) throws Exception {
        return OrgContext.callAs(OrgId.DEFAULT, work);
    }
}
