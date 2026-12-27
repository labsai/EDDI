/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.NameClaim;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Reliance;
import ai.labs.eddi.configs.connections.names.IConnectionNameClaimStore.Withdrawal;
import ai.labs.eddi.configs.connections.names.MongoConnectionNameClaimStore;
import ai.labs.eddi.configs.connections.names.PostgresConnectionNameClaimStore;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.grants.MongoConnectionGrantStore;
import ai.labs.eddi.connections.grants.PostgresConnectionGrantStore;
import ai.labs.eddi.connections.settings.ConnectionSettings;
import ai.labs.eddi.connections.settings.IConnectionSettingsStore;
import ai.labs.eddi.connections.settings.IConnectionSettingsStore.StoredConnectionSettings;
import ai.labs.eddi.connections.settings.MongoConnectionSettingsStore;
import ai.labs.eddi.connections.settings.PostgresConnectionSettingsStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Connection grants, connection name claims and connection settings keep each
 * org's records to itself (organizations Phase 1, package 7d), on MongoDB and
 * PostgreSQL alike, in multi mode where the predicates are always strict. Each
 * test writes as one org, checks the stamp on the raw record, calls every
 * method once from another org, and then proves the owner's record is
 * unchanged.
 * <p>
 * The keys are still global (plan B.2), so another org writing the same key is
 * refused rather than given a record of its own: it must never overwrite the
 * owner's.
 */
@DisplayName("Connection grants, name claims and settings: one org's records are invisible to another")
class ConnectionOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");

    private static IConnectionGrantStore mongoGrants;
    private static IConnectionGrantStore postgresGrants;
    private static IConnectionNameClaimStore mongoClaims;
    private static IConnectionNameClaimStore postgresClaims;
    private static IConnectionSettingsStore mongoSettings;
    private static IConnectionSettingsStore postgresSettings;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStores() {
        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        postgresDataSource = dataSourceInstance.get();
        mongoGrants = new MongoConnectionGrantStore(getDatabase());
        postgresGrants = new PostgresConnectionGrantStore(dataSourceInstance);
        mongoClaims = new MongoConnectionNameClaimStore(getDatabase());
        postgresClaims = new PostgresConnectionNameClaimStore(dataSourceInstance);
        mongoSettings = new MongoConnectionSettingsStore(getDatabase());
        postgresSettings = new PostgresConnectionSettingsStore(dataSourceInstance);
    }

    // ─── grants ─────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("grants are stamped, and another org finds, refreshes, overwrites and deletes none of them")
    void grantsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoGrants : postgresGrants;
        String tenant = "tenant-" + UUID.randomUUID();
        String principal = "user-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.upsert(grant(tenant, principal, "acme-token", "acme-iv"));
                assertTrue(store.find(tenant, "crm", principal).isPresent(), "the owner finds it");
                assertEquals(1, store.findAllByPrincipal(principal).size(), "the owner lists it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "connection_grants", "principal", "principal", principal));

            // No lease is held yet, so only the org scope can refuse this claim.
            OrgContext.callAs(BETA, () -> {
                assertFalse(store.claimRefresh(tenant, "crm", principal, "beta-claimant", Duration.ofMinutes(1)), "claim a free refresh");
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.claimRefresh(tenant, "crm", principal, "acme-claimant", Duration.ofMinutes(1)), "the owner claims a refresh");
                return null;
            });
            // The claim advanced the version, so the conditional writes below carry the
            // version, token and claimant that would match if they were not scoped.
            long version = OrgContext.callAs(ACME, () -> store.find(tenant, "crm", principal).orElseThrow().getVersion());
            OrgContext.callAs(BETA, () -> {
                assertTrue(store.find(tenant, "crm", principal).isEmpty(), "find");
                assertTrue(store.findByPrincipal(tenant, principal).isEmpty(), "find by principal");
                assertTrue(store.findAllByPrincipal(principal).isEmpty(), "find all by principal");
                assertTrue(store.findByTenant(tenant).isEmpty(), "find by tenant");
                assertEquals(0, store.countByStatus(tenant, ConnectionGrant.Status.ACTIVE), "count by status");
                assertEquals(0, store.countByConnection(tenant, "crm"), "count by connection");
                assertFalse(store.claimRefresh(tenant, "crm", principal, "beta-claimant", Duration.ofMinutes(1)), "claim a refresh");
                store.releaseRefresh(tenant, "crm", principal, "acme-claimant");
                var stolen = grant(tenant, principal, "beta-token", "beta-iv");
                assertFalse(store.completeRefresh(stolen, version, "acme-iv", "acme-claimant"), "complete a refresh");
                assertFalse(store.updateSealedTokens(stolen, version, "acme-iv"), "re-seal");
                assertFalse(store.renewRefreshClaim(tenant, "crm", principal, "acme-claimant", version, Duration.ofMinutes(1)), "renew the claim");
                assertFalse(store.storeRefreshedHoldingClaim(stolen, version, "acme-claimant", Duration.ofMinutes(1)), "store refreshed tokens");
                assertFalse(store.deleteIfClaimed(tenant, "crm", principal, "acme-claimant", version, "acme-iv"), "delete if claimed");
                assertThrows(RuntimeException.class, () -> store.upsert(stolen), "an upsert on the same key is refused");
                assertFalse(store.deleteIfSealedWith(tenant, "crm", principal, "acme-iv"), "delete if sealed with");
                assertFalse(store.delete(tenant, "crm", principal), "delete");
                assertEquals(0, store.deleteByConnection(tenant, "crm"), "delete by connection");
                assertEquals(0, store.deleteAllByPrincipal(principal), "delete all by principal");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var kept = store.find(tenant, "crm", principal).orElseThrow();
                assertEquals("acme-token", kept.getEncryptedAccessToken(), "another org overwrote nothing");
                assertEquals("acme-claimant", kept.getRefreshInProgress(), "another org released nothing");
                assertTrue(store.renewRefreshClaim(tenant, "crm", principal, "acme-claimant", version, Duration.ofMinutes(1)),
                        "its own org renews the claim");
                var refreshed = grant(tenant, principal, "acme-token-2", "acme-iv-2");
                assertTrue(store.storeRefreshedHoldingClaim(refreshed, version, "acme-claimant", Duration.ofMinutes(1)),
                        "its own org stores the refreshed tokens");
                long next = store.find(tenant, "crm", principal).orElseThrow().getVersion();
                assertTrue(store.deleteIfClaimed(tenant, "crm", principal, "acme-claimant", next, "acme-iv-2"), "and its own org can delete it");
                return null;
            });
            return null;
        });
    }

    // ─── name claims ────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("name claims are stamped, and another org finds, takes over, records and releases none of them")
    void nameClaimsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoClaims : postgresClaims;
        String tenant = "tenant-" + UUID.randomUUID();
        String name = "conn-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.claim(tenant, name, "acme-token"));
                assertTrue(store.find(tenant, name).isPresent(), "the owner finds it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "connection_name_claims", "name", "connection_name", name));

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.find(tenant, name).isEmpty(), "find");
                // the same token would match the owner's claim if the filter were not scoped
                assertFalse(store.claim(tenant, name, "acme-token"), "claim with the owner's token");
                assertFalse(store.takeOver(new NameClaim(tenant, name, "acme-token", null), "beta-token", Duration.ZERO), "take over");
                assertFalse(store.recordConnection(tenant, name, "acme-token", "beta-connection"), "record a connection");
                assertFalse(store.release(tenant, name, "acme-token"), "release");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertTrue(store.recordConnection(tenant, name, "acme-token", "acme-connection"), "its own org records the connection");
                return null;
            });
            OrgContext.callAs(BETA, () -> {
                assertFalse(store.takeOver(new NameClaim(tenant, name, "acme-token", "acme-connection"), "beta-token", Duration.ZERO),
                        "take over a recorded claim");
                assertFalse(store.releaseConnection(tenant, name, "acme-connection"), "release by connection");
                assertEquals(Reliance.NO_CLAIM, store.markReliedOn(tenant, name, "acme-connection", "beta-import"), "mark as relied on");
                assertFalse(store.confirmReliance(tenant, name, "acme-connection", "beta-import"), "confirm a reliance");
                assertEquals(Withdrawal.REFUSED, store.withdraw(tenant, name, "acme-connection"), "withdraw");
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertEquals(Reliance.MARKED, store.markReliedOn(tenant, name, "acme-connection", "acme-import"), "its own org relies on it");
                return null;
            });
            OrgContext.callAs(BETA, () -> {
                // the owner's own reliance token would match if the filter were not scoped
                store.releaseReliance(tenant, name, "acme-connection", "acme-import");
                assertFalse(store.confirmReliance(tenant, name, "acme-connection", "acme-import"), "confirm the owner's reliance");
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                var relied = store.find(tenant, name).orElseThrow();
                assertTrue(relied.reliedOn(), "another org took no reliance back");
                assertFalse(relied.permanentlyReliedOn(), "and confirmed none");
                store.releaseReliance(tenant, name, "acme-connection", "acme-import");
                assertFalse(store.find(tenant, name).orElseThrow().reliedOn(), "its own org takes it back");
                assertEquals(Withdrawal.WITHDRAWN, store.withdraw(tenant, name, "acme-connection"), "its own org withdraws it");
                return null;
            });
            OrgContext.callAs(BETA, () -> {
                assertFalse(store.cancelWithdrawal(tenant, name, "acme-connection"), "cancel the withdrawal");
                return null;
            });
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.find(tenant, name).orElseThrow().withdrawing(), "another org cancelled nothing");
                assertTrue(store.cancelWithdrawal(tenant, name, "acme-connection"), "its own org cancels it");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var kept = store.find(tenant, name).orElseThrow();
                assertEquals("acme-token", kept.token(), "another org took nothing over");
                assertEquals("acme-connection", kept.connectionId());
                assertTrue(store.releaseConnection(tenant, name, "acme-connection"), "and its own org can release it");
                return null;
            });
            return null;
        });
    }

    // ─── settings ───────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("settings are stamped, and another org neither reads nor overwrites them")
    void settingsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoSettings : postgresSettings;
        String tenant = "tenant-" + UUID.randomUUID();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.write(tenant, settings("https://acme.example"));
                assertEquals("https://acme.example", store.read(tenant).orElseThrow().settings().getPublicBaseUrl(), "the owner reads them");
                store.write(tenant, settings("https://acme.example/v2"));
                return null;
            });
            assertEquals("acme", rawOrg(backend, "connection_settings", "_id", "tenant_id", tenant), "a rewrite keeps the org");

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.read(tenant).isEmpty(), "read");
                assertThrows(RuntimeException.class, () -> store.write(tenant, settings("https://beta.example")),
                        "a write on the same tenant is refused");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals("https://acme.example/v2", store.read(tenant).orElseThrow().settings().getPublicBaseUrl(),
                        "another org overwrote nothing");
                return null;
            });
            return null;
        });
    }

    // ─── fixtures ───────────────────────────────────────────────

    private static ConnectionGrant grant(String tenant, String principal, String token, String iv) {
        var grant = new ConnectionGrant();
        grant.setTenantId(tenant);
        grant.setConnectionName("crm");
        grant.setPrincipal(principal);
        grant.setEncryptedAccessToken(token);
        grant.setAccessTokenIv(iv);
        grant.setScopes(List.of("read"));
        grant.setStatus(ConnectionGrant.Status.ACTIVE);
        grant.setExpiresAt(Instant.now().plusSeconds(3600));
        return grant;
    }

    private static StoredConnectionSettings settings(String publicBaseUrl) {
        return new StoredConnectionSettings(new ConnectionSettings(true, publicBaseUrl, null, null), Instant.now(), "admin");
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
