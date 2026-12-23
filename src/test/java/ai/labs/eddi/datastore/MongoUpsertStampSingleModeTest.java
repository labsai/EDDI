/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig.Scale;
import ai.labs.eddi.configs.connections.names.MongoConnectionNameClaimStore;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.MongoConnectionGrantStore;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.engine.groups.budget.ITeamBudgetStore.AdjustOutcome;
import ai.labs.eddi.engine.groups.budget.MongoTeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.TeamBudgetMonth;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgMarkerState;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.engine.ratings.mongo.ConversationRatingStore;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Before the marker, every MongoDB upsert still stamps the org (plan §5.2).
 * <p>
 * After the marker, an upsert that inserts copies {@code orgId} from its scoped
 * filter, so a missing {@code stampUpdate} goes unnoticed there. Before it, the
 * filter is unchanged and {@code stampUpdate} is the only thing that writes
 * {@code orgId}: the isolation tests, which run in multi mode, cannot see it
 * dropped. This test runs each upsert that inserts in single mode, with the
 * marker absent, and reads the stamp off the raw document.
 */
@DisplayName("MongoDB upserts stamp the org before the marker too")
class MongoUpsertStampSingleModeTest extends MongoTestBase {

    private static String inSingleMode(Runnable write) throws Exception {
        return OrgTestLayout.withMarker(OrgMarkerState.ABSENT, () -> OrgContext.callAs(OrgId.DEFAULT, () -> {
            write.run();
            return null;
        }));
    }

    private static String rawOrg(String collection, String field, Object value) {
        Document raw = getDatabase().getCollection(collection).find(Filters.eq(field, value)).first();
        assertNotNull(raw, "no raw document with " + field + "=" + value + " in " + collection);
        return raw.getString("orgId");
    }

    @Test
    @DisplayName("the connection grant upsert")
    void grantUpsert() throws Exception {
        var store = new MongoConnectionGrantStore(getDatabase());
        String principal = "user-" + UUID.randomUUID();
        inSingleMode(() -> {
            var grant = new ConnectionGrant();
            grant.setTenantId("default");
            grant.setConnectionName("crm");
            grant.setPrincipal(principal);
            grant.setEncryptedAccessToken("token");
            grant.setAccessTokenIv("iv");
            grant.setScopes(List.of("read"));
            grant.setStatus(ConnectionGrant.Status.ACTIVE);
            grant.setExpiresAt(Instant.now().plusSeconds(3600));
            store.upsert(grant);
        });
        assertEquals("default", rawOrg("connection_grants", "principal", principal));
    }

    @Test
    @DisplayName("the connection name claim upsert")
    void nameClaimUpsert() throws Exception {
        var store = new MongoConnectionNameClaimStore(getDatabase());
        String name = "conn-" + UUID.randomUUID();
        inSingleMode(() -> assertTrue(store.claim("default", name, "token")));
        assertEquals("default", rawOrg("connection_name_claims", "name", name));
    }

    @Test
    @DisplayName("the conversation rating upsert")
    void ratingUpsert() throws Exception {
        var store = new ConversationRatingStore(getDatabase());
        String conversation = "conv-" + UUID.randomUUID();
        inSingleMode(() -> store.upsert(new ConversationRating(null, conversation, 0, "agent", 1, "production", "web", "user", Scale.THUMBS,
                1, 1, List.of(), null, Instant.now(), Instant.now())));
        assertEquals("default", rawOrg("conversationratings", "conversationId", conversation));
    }

    @Test
    @DisplayName("the team budget spend upsert, and the month an adjustment creates")
    void budgetUpserts() throws Exception {
        var store = new MongoTeamBudgetStore(getDatabase());
        String spent = "group-" + UUID.randomUUID();
        String adjusted = "group-" + UUID.randomUUID();
        Instant expires = Instant.now().plus(90, ChronoUnit.DAYS);
        inSingleMode(() -> {
            store.addSpend(spent, "2026-12", 1.0, expires);
            assertEquals(AdjustOutcome.APPLIED, store.applyAdjustment(adjusted, "2026-12", 1.0, 10.0,
                    new TeamBudgetMonth.Adjustment(Instant.now(), "admin", "GRANT", 1.0, 11.0, "test", null, null), null, expires));
        });
        assertEquals("default", rawOrg("team_budget_months", "groupId", spent), "the spend upsert");
        assertEquals("default", rawOrg("team_budget_months", "groupId", adjusted), "the month an adjustment creates");
    }
}
