/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgMarkerState;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.org.OrgTestRequests;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The org field of the generic resource storage against a real MongoDB (plan
 * §5.2, §8.1, §8.2): every write stamps it, no read surfaces it, and from the
 * marker on every read and write stays in the bound org.
 */
@DisplayName("MongoResourceStorage org stamping (Testcontainers)")
class MongoResourceStorageOrgStampTest extends MongoTestBase {

    private static final String COLLECTION = "org_stamp_resources";
    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");

    /** A typed configuration, as every production storage holds. */
    public static class Config {
        @JsonProperty
        public String name;

        public Config() {
        }

        Config(String name) {
            this.name = name;
        }
    }

    private MongoResourceStorage<Config> storage;
    private MongoCollection<Document> current;
    private MongoCollection<Document> history;

    @BeforeEach
    void setUp() {
        dropCollections(COLLECTION, COLLECTION + ".history");
        storage = new MongoResourceStorage<>(getDatabase(), COLLECTION, documentBuilder, Config.class);
        current = getDatabase().getCollection(COLLECTION);
        history = getDatabase().getCollection(COLLECTION + ".history");
    }

    @Test
    @DisplayName("a write stamps the bound org, and a typed read of the stamped document still works")
    void writesStampAndTypedReadsStillWork() throws Exception {
        String id = inDefault(() -> {
            var resource = storage.newResource(new Config("first"));
            storage.store(resource);
            return resource.getId();
        });

        assertEquals("default", rawCurrent(id).getString("orgId"));
        // the config type has no orgId property: the stamp must not break
        // deserialization
        assertEquals("first", inDefault(() -> storage.read(id, 1).getData()).name);
    }

    @Test
    @DisplayName("a document written before Phase 1 is stamped on its next write, and so is its history row")
    void aPrePhaseOneDocumentIsStampedWithItsHistoryRow() throws Exception {
        ObjectId id = new ObjectId();
        current.insertOne(new Document("_id", id).append("_version", 1).append("name", "legacy"));

        inDefault(() -> {
            var old = storage.read(id.toString(), 1);
            var historyRow = storage.newHistoryResourceFor(old, false);
            var next = storage.newResource(id.toString(), 2, new Config("updated"));
            storage.storeHistoryAndUpdate(historyRow, next, 1);
            return null;
        });

        assertEquals("default", rawCurrent(id.toString()).getString("orgId"));
        Document historyDoc = history.find(Filters.eq("_id._id", id)).first();
        assertNotNull(historyDoc);
        assertEquals("default", historyDoc.getString("orgId"), "the copy of an unstamped document is stamped where it is written");
    }

    @Test
    @DisplayName("every write path stamps the bound org: create, replace, history")
    void everyWritePathIsStamped() throws Exception {
        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            var created = storage.newResource(new Config("created"));
            storage.createNew(created);
            assertEquals("acme", rawCurrent(created.getId()).getString("orgId"));

            // a new document object for the same id carries no org until the write stamps
            // it
            storage.store(storage.newResource(created.getId(), 1, new Config("replaced")));
            assertEquals("acme", rawCurrent(created.getId()).getString("orgId"), "a replace stamps too");
            return null;
        }));
    }

    @Test
    @DisplayName("a history row copied from a document without an org is stamped where it is written")
    void aStoredHistoryRowIsStamped() throws Exception {
        ObjectId id = new ObjectId();
        current.insertOne(new Document("_id", id).append("_version", 1).append("name", "legacy"));

        inDefault(() -> {
            storage.store(storage.newHistoryResourceFor(storage.read(id.toString(), 1), false));
            return null;
        });

        assertEquals("default", history.find(Filters.eq("_id._id", id)).first().getString("orgId"));
    }

    @Test
    @DisplayName("the tombstone of a document without an org is stamped where it is written")
    void aTombstoneIsStamped() throws Exception {
        // Written before Phase 1: the document the tombstone is copied from has no org,
        // so only the stamp at the tombstone write can put one there.
        ObjectId id = new ObjectId();
        current.insertOne(new Document("_id", id).append("_version", 1).append("name", "doomed"));

        inDefault(() -> {
            storage.storeHistoryAndRemove(storage.newHistoryResourceFor(storage.read(id.toString(), 1), true), id.toString(), 1);
            return null;
        });

        assertNull(rawCurrent(id.toString()), "the live document is gone");
        Document tombstone = history.find(Filters.eq("_id._id", id)).first();
        assertNotNull(tombstone);
        assertTrue(tombstone.getBoolean("_deleted"));
        assertEquals("default", tombstone.getString("orgId"));
    }

    @Test
    @DisplayName("before the marker a read finds a document that has no org yet")
    void beforeTheMarkerUnstampedDocumentsStayVisible() throws Exception {
        ObjectId id = new ObjectId();
        current.insertOne(new Document("_id", id).append("_version", 1).append("name", "legacy"));

        assertNotNull(inDefault(() -> storage.read(id.toString(), 1)));
        assertEquals(1, inDefault(() -> storage.findResources(new IResourceFilter.QueryFilters[0], null, 0, 10)).size());
    }

    @Test
    @DisplayName("from the marker on, another org's document cannot be read, listed, changed or overwritten")
    void fromTheMarkerOnOrgsAreIsolated() throws Exception {
        OrgTestLayout.inMultiMode(() -> OrgTestLayout.withMarker(OrgMarkerState.ENABLED, () -> {
            String id = OrgContext.callAs(ACME, () -> {
                var resource = storage.newResource(new Config("acme's"));
                storage.store(resource);
                return resource.getId();
            });

            OrgContext.callAs(BETA, () -> {
                assertNull(storage.read(id, 1));
                assertEquals(-1, storage.getCurrentVersion(id));
                assertTrue(storage.findResources(new IResourceFilter.QueryFilters[0], null, 0, 10).isEmpty());
                assertFalse(storage.raiseNumberField(id, "lastModifiedOn", Long.MAX_VALUE));
                storage.remove(id);
                var forged = storage.newResource(id, 1, new Config("beta's"));
                assertThrows(OrgCollisionException.class, () -> storage.store(forged), "an upsert across orgs is refused");
                return null;
            });

            assertEquals("acme's", OrgContext.callAs(ACME, () -> storage.read(id, 1).getData().name));
            assertEquals("acme", rawCurrent(id).getString("orgId"));
            return null;
        }));
    }

    @Test
    @DisplayName("from the marker on, reference lookups, primary reads and the leftover-history clean-up stay in the bound org")
    void fromTheMarkerOnTheNewerReadsAreIsolated() throws Exception {
        OrgTestLayout.inMultiMode(() -> OrgTestLayout.withMarker(OrgMarkerState.ENABLED, () -> {
            String id = OrgContext.callAs(ACME, () -> {
                var resource = storage.newResource(new Config("acme's"));
                storage.store(resource);
                storage.store(storage.newHistoryResourceFor(resource, false));
                return resource.getId();
            });
            var names = List.of("acme's", "other");
            OrgContext.callAs(ACME, () -> {
                assertNotNull(storage.readFromPrimary(id, 1), "the owner reads it from the primary");
                assertEquals(1, storage.findResourceIdsContainingAny("name", names).size(), "the owner finds the current version");
                assertEquals(1, storage.findHistoryResourceIdsContainingAny("name", names).size(), "the owner finds the history version");
                return null;
            });

            OrgContext.callAs(BETA, () -> {
                assertNull(storage.readFromPrimary(id, 1), "read from the primary");
                assertNull(storage.primaryReads().read(id, 1), "read through the primary view");
                assertTrue(storage.findResourceIdsContainingAny("name", names).isEmpty(), "current versions containing a value");
                assertTrue(storage.findHistoryResourceIdsContainingAny("name", names).isEmpty(), "history versions containing a value");
                return null;
            });

            // acme's history with no current version left: beta's clean-up must not take it
            OrgContext.callAs(ACME, () -> {
                storage.remove(id);
                return null;
            });
            OrgContext.callAs(BETA, () -> {
                storage.removeHistoryIfNoCurrentVersion(id);
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertEquals(1, storage.findHistoryResourceIdsContainingAny("name", names).size(), "another org removed no history");
                assertTrue(storage.removeHistoryIfNoCurrentVersion(id), "its own org can");
                assertTrue(storage.findHistoryResourceIdsContainingAny("name", names).isEmpty());
                return null;
            });
            return null;
        }));
    }

    @Test
    @DisplayName("a caller-supplied org in the data never reaches the stored document")
    void aCallerSuppliedOrgIsOverwritten() throws Exception {
        @SuppressWarnings("unchecked")
        Class<Map<String, Object>> type = (Class<Map<String, Object>>) (Class<?>) Map.class;
        var raw = new MongoResourceStorage<>(getDatabase(), COLLECTION, documentBuilder, type);

        String id = OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            var resource = raw.newResource(Map.of("name", "x", "orgId", "beta"));
            raw.store(resource);
            return resource.getId();
        }));

        assertEquals("acme", rawCurrent(id).getString("orgId"));
    }

    @Test
    @DisplayName("a bound write is no fallback")
    void aBoundWriteIsNoFallback() {
        List<String> fallbacks = OrgTestRequests.fallbacksDuring(() -> OrgContext.runAs(OrgId.DEFAULT, () -> {
            try {
                storage.store(storage.newResource(new Config("bound")));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));

        assertTrue(fallbacks.isEmpty(), fallbacks.toString());
    }

    private Document rawCurrent(String id) {
        return current.find(Filters.eq("_id", new ObjectId(id))).first();
    }

    private static <T> T inDefault(Callable<T> work) throws Exception {
        return OrgContext.callAs(OrgId.DEFAULT, work);
    }
}
