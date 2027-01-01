/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.datastore.IResourceFilter;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgMarkerState;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.org.OrgTestRequests;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code org_id} column of the generic resource storage against a real
 * PostgreSQL (plan §5.2, §8.1, §8.2).
 */
@DisplayName("PostgresResourceStorage org stamping (Testcontainers)")
class PostgresResourceStorageOrgStampTest extends PostgresTestBase {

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

    private static DataSource ds;
    private static JsonSerialization json;
    private PostgresResourceStorage<Config> storage;

    @BeforeAll
    static void initDs() {
        ds = createDataSource();
        json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
    }

    @BeforeEach
    void initStorage() throws SQLException {
        storage = new PostgresResourceStorage<>(ds, COLLECTION, json, Config.class);
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM resources WHERE collection_name = '" + COLLECTION + "'");
            stmt.execute("DELETE FROM resources_history WHERE collection_name = '" + COLLECTION + "'");
        }
    }

    @Test
    @DisplayName("every write names the bound org, and the data itself carries none")
    void writesStampTheColumnNotTheData() throws Exception {
        String id = inDefault(() -> {
            var resource = storage.newResource(new Config("first"));
            storage.store(resource);
            var next = storage.newResource(resource.getId(), 2, new Config("second"));
            storage.storeHistoryAndUpdate(storage.newHistoryResourceFor(resource, false), next, 1);
            return resource.getId();
        });

        assertEquals("default", column("resources", id, "org_id"));
        assertEquals("default", column("resources_history", id, "org_id"));
        String data = column("resources", id, "data");
        assertFalse(data.contains("org"), "the org lives in the column, not in data: " + data);
        assertEquals("second", inDefault(() -> storage.read(id, 2).getData().name));
    }

    @Test
    @DisplayName("every write path names the bound org: create, history, tombstone")
    void everyWritePathIsStamped() throws Exception {
        OrgTestLayout.inMultiMode(() -> OrgContext.callAs(ACME, () -> {
            var resource = storage.newResource(new Config("doomed"));
            storage.createNew(resource);
            assertEquals("acme", column("resources", resource.getId(), "org_id"));
            storage.store(storage.newHistoryResourceFor(resource, false));
            assertEquals("acme", column("resources_history", resource.getId(), "org_id"));
            truncateHistory();
            storage.storeHistoryAndRemove(storage.newHistoryResourceFor(resource, true), resource.getId(), 1);
            assertEquals("acme", column("resources_history", resource.getId(), "org_id"));
            return null;
        }));
    }

    @Test
    @DisplayName("from the marker on, another org's row cannot be read, listed, changed or overwritten")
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
            assertEquals(1, OrgContext.callAs(ACME, () -> storage.findResources(new IResourceFilter.QueryFilters[0], null, 0, 10)).size());
            assertEquals("acme", column("resources", id, "org_id"));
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

    @Test
    @DisplayName("a table from before Phase 1 gets the column, and its rows read as the default org")
    void aPrePhaseOneTableGetsTheColumn() throws Exception {
        PGSimpleDataSource legacy = (PGSimpleDataSource) createDataSource();
        try (Connection conn = legacy.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DROP SCHEMA IF EXISTS org_legacy CASCADE");
            stmt.execute("CREATE SCHEMA org_legacy");
            stmt.execute("CREATE TABLE org_legacy.resources (id UUID NOT NULL, collection_name TEXT NOT NULL, "
                    + "version INTEGER NOT NULL DEFAULT 1, data JSONB NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT NOW(), "
                    + "PRIMARY KEY (collection_name, id))");
            stmt.execute("CREATE TABLE org_legacy.resources_history (id UUID NOT NULL, collection_name TEXT NOT NULL, "
                    + "version INTEGER NOT NULL, data JSONB NOT NULL, deleted BOOLEAN NOT NULL DEFAULT FALSE, "
                    + "created_at TIMESTAMP NOT NULL DEFAULT NOW(), PRIMARY KEY (id, collection_name, version))");
        }
        String id = UUID.randomUUID().toString();
        try (Connection conn = legacy.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "INSERT INTO org_legacy.resources (id, collection_name, version, data) VALUES (?::uuid, ?, 1, '{\"name\":\"old\"}'::jsonb)")) {
            ps.setString(1, id);
            ps.setString(2, COLLECTION);
            ps.executeUpdate();
        }
        legacy.setCurrentSchema("org_legacy");

        var upgraded = new PostgresResourceStorage<>(legacy, COLLECTION, json, Config.class);
        new PostgresResourceStorage<>(legacy, "second_collection", json, Config.class);

        try (Connection conn = legacy.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT org_id FROM resources WHERE id = ?::uuid")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("default", rs.getString(1));
            }
        }
        assertEquals("old", inDefault(() -> upgraded.read(id, 1).getData().name));
        String created = inDefault(() -> {
            var resource = upgraded.newResource(new Config("new"));
            upgraded.createNew(resource);
            return resource.getId();
        });
        assertNotNull(inDefault(() -> upgraded.read(created, 1)));
    }

    private static String column(String table, String id, String column) throws SQLException {
        try (Connection conn = ds.getConnection();
                PreparedStatement ps = conn.prepareStatement(
                        "SELECT " + column + "::text FROM " + table + " WHERE id = ?::uuid AND collection_name = ? ORDER BY version DESC LIMIT 1")) {
            ps.setString(1, id);
            ps.setString(2, COLLECTION);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no row in " + table);
                return rs.getString(1);
            }
        }
    }

    private static void truncateHistory() throws SQLException {
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM resources_history WHERE collection_name = '" + COLLECTION + "'");
        }
    }

    private static <T> T inDefault(Callable<T> work) throws Exception {
        return OrgContext.callAs(OrgId.DEFAULT, work);
    }
}
