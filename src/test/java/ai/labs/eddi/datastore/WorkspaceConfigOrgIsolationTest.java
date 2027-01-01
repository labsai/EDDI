/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.branding.IBrandingStore;
import ai.labs.eddi.configs.branding.model.BrandAsset;
import ai.labs.eddi.configs.branding.model.BrandAssetSlot;
import ai.labs.eddi.configs.branding.model.BrandDocument;
import ai.labs.eddi.configs.branding.mongo.BrandingStore;
import ai.labs.eddi.configs.variables.IGlobalVariableStore;
import ai.labs.eddi.configs.variables.model.GlobalVariable;
import ai.labs.eddi.configs.variables.mongo.GlobalVariableStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresBrandingStore;
import ai.labs.eddi.datastore.postgres.PostgresGlobalVariableStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.security.spaces.settings.IWorkspaceSettingsStore;
import ai.labs.eddi.engine.security.spaces.settings.IWorkspaceSettingsStore.StoredWorkspaceSettings;
import ai.labs.eddi.engine.security.spaces.settings.MongoWorkspaceSettingsStore;
import ai.labs.eddi.engine.security.spaces.settings.PostgresWorkspaceSettingsStore;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Workspace settings, branding and global variables keep each org's records to
 * itself (organizations Phase 1, package 7e), on MongoDB and PostgreSQL alike,
 * in multi mode where the predicates are always strict. Each test writes as one
 * org, checks the stamp on the raw record, calls every method once from another
 * org, and then proves the owner's record is unchanged.
 * <p>
 * The keys are still global (plan B.2): the brand is one record under a fixed
 * id, each brand image one record per slot. Another org writing the same key is
 * refused rather than given a record of its own: it must never overwrite the
 * owner's.
 */
@DisplayName("Workspace settings, branding and global variables: one org's records are invisible to another")
class WorkspaceConfigOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");
    private static final BrandAssetSlot SLOT = BrandAssetSlot.OG_IMAGE;

    private static IWorkspaceSettingsStore mongoWorkspace;
    private static IWorkspaceSettingsStore postgresWorkspace;
    private static IBrandingStore mongoBranding;
    private static IBrandingStore postgresBranding;
    private static IGlobalVariableStore mongoVariables;
    private static IGlobalVariableStore postgresVariables;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStores() {
        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        postgresDataSource = dataSourceInstance.get();
        mongoWorkspace = new MongoWorkspaceSettingsStore(getDatabase());
        postgresWorkspace = new PostgresWorkspaceSettingsStore(dataSourceInstance);
        mongoBranding = new BrandingStore(getDatabase());
        postgresBranding = new PostgresBrandingStore(dataSourceInstance);
        mongoVariables = new GlobalVariableStore(getDatabase());
        postgresVariables = new PostgresGlobalVariableStore(dataSourceInstance);
    }

    // ─── workspace settings ─────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("workspace settings are stamped, and another org neither reads nor overwrites them")
    void workspaceSettingsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoWorkspace : postgresWorkspace;
        String tenant = "tenant-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.write(tenant, workspace("team:acme"));
                assertEquals("team:acme", store.read(tenant).orElseThrow().defaultSpace(), "the owner reads them");
                store.write(tenant, workspace("team:acme/v2"));
                return null;
            });
            assertEquals("acme", rawOrg(backend, "workspace_settings", "_id", "tenant_id", tenant), "a rewrite keeps the org");

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.read(tenant).isEmpty(), "read");
                assertThrows(RuntimeException.class, () -> store.write(tenant, workspace("team:beta")), "a write on the same tenant is refused");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals("team:acme/v2", store.read(tenant).orElseThrow().defaultSpace(), "another org overwrote nothing");
                return null;
            });
            return null;
        });
    }

    // ─── branding ───────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("the brand and its images are stamped, and another org neither reads, replaces nor deletes them")
    void brandingStaysWithItsOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoBranding : postgresBranding;
        OrgTestLayout.inMultiMode(() -> {
            // The brand and each image sit under fixed ids, so start from none of them.
            OrgContext.callAs(ACME, () -> store.read());
            clearBranding(backend);
            try {
                OrgContext.callAs(ACME, () -> {
                    assertTrue(store.compareAndSet(0, brand(1, "Acme")), "the owner writes the first brand");
                    assertTrue(store.compareAndSet(1, brand(2, "Acme 2")), "and replaces it");
                    store.writeAsset(asset("acme"));
                    assertEquals("Acme 2", store.read().orElseThrow().productName(), "the owner reads it");
                    return null;
                });
                assertEquals("acme", rawOrg(backend, "branding", "_id", "id", "brand"), "a replacement keeps the org");
                assertEquals("acme", rawOrg(backend, backend.equals("mongo") ? "brandingassets" : "branding_assets", "_id", "slot", SLOT.id()));

                OrgContext.callAs(BETA, () -> {
                    assertTrue(store.read().isEmpty(), "read");
                    assertTrue(store.readAsset(SLOT).isEmpty(), "read an image");
                    assertFalse(store.compareAndSet(0, brand(1, "Beta")), "a first brand on the same id is refused");
                    // the owner's revision: only the org scope can refuse this replacement
                    assertFalse(store.compareAndSet(2, brand(3, "Beta")), "replace");
                    assertThrows(RuntimeException.class, () -> store.writeAsset(asset("beta")), "an image on the same slot is refused");
                    store.deleteAsset(SLOT);
                    return null;
                });

                OrgContext.callAs(ACME, () -> {
                    var kept = store.read().orElseThrow();
                    assertEquals("Acme 2", kept.productName(), "another org replaced nothing");
                    assertEquals(2, kept.revision());
                    assertEquals("sha256:acme", store.readAsset(SLOT).orElseThrow().hash(), "another org overwrote and deleted no image");
                    return null;
                });
            } finally {
                clearBranding(backend);
            }
            return null;
        });
    }

    // ─── global variables ───────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("global variables are stamped, and another org neither lists, reads, overwrites nor deletes them")
    void globalVariablesStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoVariables : postgresVariables;
        String tenant = "tenant-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.upsert(variable(tenant, "acme-model"));
                assertEquals("acme-model", store.get(tenant, "model").value(), "the owner reads it");
                assertEquals(1, store.listAll(tenant).size(), "the owner lists it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, backend.equals("mongo") ? "globalvariables" : "global_variables",
                    backend.equals("mongo") ? "tenantId" : "tenant_id", "tenant_id", tenant));

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.getAll(tenant).isEmpty(), "get all");
                assertNull(store.get(tenant, "model"), "get");
                assertTrue(store.listAll(tenant).isEmpty(), "list all");
                assertThrows(RuntimeException.class, () -> store.upsert(variable(tenant, "beta-model")), "an upsert on the same key is refused");
                store.delete(tenant, "model");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals("acme-model", store.get(tenant, "model").value(), "another org overwrote and deleted nothing");
                store.delete(tenant, "model");
                assertNull(store.get(tenant, "model"), "and its own org can delete it");
                return null;
            });
            return null;
        });
    }

    // ─── fixtures ───────────────────────────────────────────────

    private static StoredWorkspaceSettings workspace(String defaultSpace) {
        return new StoredWorkspaceSettings(defaultSpace, null, Instant.now(), "admin");
    }

    private static BrandDocument brand(long revision, String productName) {
        return new BrandDocument(revision, productName, null, null, null, null, null, null, null, null);
    }

    private static BrandAsset asset(String org) {
        return new BrandAsset(SLOT, "sha256:" + org, "image/png", org.getBytes(StandardCharsets.UTF_8));
    }

    private static GlobalVariable variable(String tenant, String value) {
        return new GlobalVariable(tenant, "model", value, null, true);
    }

    private static void clearBranding(String backend) throws Exception {
        if (backend.equals("mongo")) {
            getDatabase().getCollection("branding").deleteMany(new Document());
            getDatabase().getCollection("brandingassets").deleteMany(new Document());
            return;
        }
        try (Connection conn = postgresDataSource.getConnection(); var statement = conn.createStatement()) {
            statement.execute("DELETE FROM branding");
            statement.execute("DELETE FROM branding_assets");
        }
    }

    /**
     * The org on the raw record: the document's field on MongoDB, the column on
     * PostgreSQL.
     */
    private static String rawOrg(String backend, String table, String mongoField, String column, String value) throws Exception {
        if (backend.equals("mongo")) {
            Document raw = getDatabase().getCollection(table).find(Filters.eq(mongoField, value)).first();
            assertNotNull(raw, "no raw document with " + mongoField + "=" + value);
            return raw.getString("orgId");
        }
        try (Connection conn = postgresDataSource.getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT org_id FROM " + table + " WHERE " + column + " = ?")) {
            ps.setString(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "no row in " + table + " with " + column + "=" + value);
                return rs.getString("org_id");
            }
        }
    }
}
