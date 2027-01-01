/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.delegation.DelegationAllowance;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.MongoDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.PostgresDelegationAllowanceStore;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import com.mongodb.client.model.Filters;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** As {@link RatingBudgetOrgIsolationTest}, for delegation allowances. */
@DisplayName("Delegation allowances: one org's rows are invisible to another")
class DelegationAllowanceOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");
    private static final Instant EXPIRES = Instant.parse("2027-01-01T00:00:00Z");

    private static IDelegationAllowanceStore mongo;
    private static IDelegationAllowanceStore postgres;
    private static DataSource dataSource;

    @BeforeAll
    static void initStores() {
        var instance = PostgresTestBase.createDataSourceInstance();
        dataSource = instance.get();
        mongo = new MongoDelegationAllowanceStore(getDatabase());
        postgres = new PostgresDelegationAllowanceStore(instance);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("a row is stamped, and another org neither finds, changes nor deletes it")
    void rowsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongo : postgres;
        var row = new DelegationAllowance(UUID.randomUUID().toString(), "parent-" + UUID.randomUUID(), "caller-" + UUID.randomUUID(), 3,
                "callee-" + UUID.randomUUID(), 0.8, 0.1, false, null, null, EXPIRES);
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.add(row);
                return null;
            });
            assertEquals("acme", rawOrg(backend, row.id()));

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.find(row.id()).isEmpty(), "find");
                assertTrue(store.findByCaller(row.callerConversationId()).isEmpty(), "by caller");
                assertTrue(store.findByCallee(row.calleeConversationId()).isEmpty(), "by callee");
                assertTrue(store.findByParent(row.parentId()).isEmpty(), "by parent");
                store.attach(row.id(), "beta");
                store.letGo(row.id(), true, EXPIRES.plusSeconds(1));
                store.finish(row.id(), 0.0);
                store.forgetCallee(row.id());
                store.forgetCaller(row.id(), 0.0);
                store.settle(row.id(), 0.0);
                store.delete(row.id());
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals(Optional.of(row), store.find(row.id()), "another org changed nothing");
                assertEquals(List.of(row), store.findByCaller(row.callerConversationId()));
                assertEquals(List.of(row), store.findByCallee(row.calleeConversationId()));
                assertEquals(List.of(row), store.findByParent(row.parentId()));
                store.attach(row.id(), "callee-2");
                store.letGo(row.id(), true, EXPIRES.plusSeconds(1));
                store.finish(row.id(), 0.2);
                store.forgetCaller(row.id(), 0.05);
                assertEquals(Optional.of(new DelegationAllowance(row.id(), row.parentId(), null, 3, "callee-2", 0.8, 0.05, true, 0.2, null,
                        EXPIRES.plusSeconds(1))), store.find(row.id()), "the owner's changes apply");
                store.forgetCallee(row.id());
                store.settle(row.id(), 0.3);
                assertEquals(Optional.of(new DelegationAllowance(row.id(), row.parentId(), null, 3, null, 0.8, 0.05, true, 0.2, 0.3,
                        EXPIRES.plusSeconds(1))), store.find(row.id()));
                store.delete(row.id());
                assertTrue(store.find(row.id()).isEmpty(), "and its own org can delete it");
                return null;
            });
            return null;
        });
    }

    private static String rawOrg(String backend, String id) throws Exception {
        if (backend.equals("mongo")) {
            return getDatabase().getCollection("delegation_allowances").find(Filters.eq("_id", id)).first().getString("orgId");
        }
        try (var connection = dataSource.getConnection();
                var statement = connection.prepareStatement("SELECT org_id FROM delegation_allowances WHERE id = ?")) {
            statement.setString(1, id);
            try (var rows = statement.executeQuery()) {
                assertTrue(rows.next());
                return rows.getString(1);
            }
        }
    }
}
