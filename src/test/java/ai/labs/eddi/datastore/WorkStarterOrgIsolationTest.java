/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresAgentTriggerStore;
import ai.labs.eddi.datastore.postgres.PostgresHitlToolJournalStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.postgres.PostgresUserConversationStore;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.mongo.HitlToolJournalStore;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.triggermanagement.IAgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.engine.triggermanagement.model.AgentTriggerConfiguration;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import ai.labs.eddi.engine.triggermanagement.mongo.AgentTriggerStore;
import ai.labs.eddi.engine.triggermanagement.mongo.UserConversationStore;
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
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The agent trigger, user conversation and HITL tool journal stores keep each
 * org's records to itself (organizations Phase 1, package 7c), on MongoDB and
 * PostgreSQL alike. Each test writes as one org, checks the stamp on the raw
 * record, proves the owner's own call finds the record, then calls every method
 * once from another org, in multi mode where the predicates are always strict.
 */
@DisplayName("Triggers, user conversations and the HITL tool journal: one org's records are invisible to another")
class WorkStarterOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");

    private static IAgentTriggerStore mongoTriggers;
    private static IAgentTriggerStore postgresTriggers;
    private static IUserConversationStore mongoUserConversations;
    private static IUserConversationStore postgresUserConversations;
    private static IHitlToolJournalStore mongoJournal;
    private static IHitlToolJournalStore postgresJournal;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStores() {
        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        postgresDataSource = dataSourceInstance.get();
        mongoTriggers = new AgentTriggerStore(getDatabase(), jsonSerialization, documentBuilder);
        postgresTriggers = new PostgresAgentTriggerStore(dataSourceInstance, jsonSerialization);
        mongoUserConversations = new UserConversationStore(getDatabase(), jsonSerialization, documentBuilder);
        postgresUserConversations = new PostgresUserConversationStore(dataSourceInstance, jsonSerialization);
        mongoJournal = new HitlToolJournalStore(getDatabase(), Duration.ofDays(30));
        postgresJournal = new PostgresHitlToolJournalStore(dataSourceInstance, Duration.ofDays(30));
    }

    // ─── agent triggers ─────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("agent triggers are stamped, and another org finds, changes and deletes none of them")
    void agentTriggersStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoTriggers : postgresTriggers;
        String intent = "intent-" + UUID.randomUUID();
        var trigger = trigger(intent);
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                store.createAgentTrigger(trigger);
                assertEquals(intent, store.readAgentTrigger(intent).getIntent(), "the owner reads it");
                assertTrue(store.readAllAgentTriggers().stream().anyMatch(t -> intent.equals(t.getIntent())), "the owner lists it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "agenttriggers", "agent_triggers", "intent", intent));

            // the intent is the user's choice, so another org gets the answer an own
            // duplicate gets, word for word: it cannot tell that the intent exists
            // elsewhere
            String ownDuplicate = OrgContext.callAs(ACME, () -> assertThrows(IResourceStore.ResourceAlreadyExistsException.class,
                    () -> store.createAgentTrigger(trigger(intent)))).getMessage();
            var foreignDuplicate = OrgContext.callAs(BETA, () -> assertThrows(IResourceStore.ResourceAlreadyExistsException.class,
                    () -> store.createAgentTrigger(trigger(intent)), "create"));
            assertEquals(ownDuplicate, foreignDuplicate.getMessage());
            assertNull(foreignDuplicate.getCause(), "nor does the driver's text come along");
            assertEquals("acme", rawOrg(backend, "agenttriggers", "agent_triggers", "intent", intent), "a refused create changes nothing");

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.readAllAgentTriggers().stream().noneMatch(t -> intent.equals(t.getIntent())), "list");
                assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.readAgentTrigger(intent), "read");
                assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.updateAgentTrigger(intent, trigger(intent)),
                        "update");
                assertFalse(store.updateAgentTriggerIfUnchanged(intent, trigger, trigger(intent)), "conditional update");
                assertFalse(store.deleteAgentTriggerIfUnchanged(intent, trigger), "conditional delete");
                assertThrows(IResourceStore.ResourceNotFoundException.class, () -> store.deleteAgentTrigger(intent), "delete");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertNotNull(store.readAgentTrigger(intent), "still there for its own org");
                store.updateAgentTrigger(intent, trigger(intent));
                return null;
            });
            assertEquals("acme", rawOrg(backend, "agenttriggers", "agent_triggers", "intent", intent), "an update keeps the org");
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.updateAgentTriggerIfUnchanged(intent, trigger, trigger(intent)), "its own org can update it conditionally");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "agenttriggers", "agent_triggers", "intent", intent), "a conditional update keeps the org");
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.deleteAgentTriggerIfUnchanged(intent, trigger), "and its own org can delete it");
                return null;
            });
            return null;
        });
    }

    // ─── user conversations ─────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("user conversations are stamped, and another org finds and deletes none of them")
    void userConversationsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoUserConversations : postgresUserConversations;
        String intent = "intent-" + UUID.randomUUID();
        String userId = "user-" + UUID.randomUUID();
        String conversationId = UUID.randomUUID().toString();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                var created = new UserConversation(intent, userId, Deployment.Environment.production, "agent", conversationId);
                created.setSilentObserver(true);
                store.createUserConversation(created);
                assertNotNull(store.readUserConversation(intent, userId), "the owner reads it");
                assertNotNull(store.readUserConversationByConversationId(conversationId), "the owner finds it by conversation");
                assertEquals(1, store.getAllForUser(userId).size(), "the owner lists it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "userconversations", "user_conversations", "intent", intent));

            var another = new UserConversation(intent, userId, Deployment.Environment.production, "agent", UUID.randomUUID().toString());
            String ownDuplicate = OrgContext.callAs(ACME, () -> assertThrows(IResourceStore.ResourceAlreadyExistsException.class,
                    () -> store.createUserConversation(another))).getMessage();
            OrgContext.callAs(BETA, () -> {
                var refused = assertThrows(IResourceStore.ResourceAlreadyExistsException.class, () -> store.createUserConversation(another),
                        "create");
                assertEquals(ownDuplicate, refused.getMessage(), "the same answer as for an own duplicate");
                assertThrows(IResourceStore.ResourceStoreException.class, () -> store.createOrAdopt(another), "adopts none of acme's");
                assertNull(store.readUserConversation(intent, userId), "read");
                assertNull(store.readUserConversationFromPrimary(intent, userId), "read from the primary");
                assertNull(store.readUserConversationByConversationId(conversationId), "read by conversation");
                assertTrue(store.getAllForUser(userId).isEmpty(), "list for the user");
                assertFalse(store.deleteUserConversationIfMatches(intent, userId, conversationId), "conditional delete");
                assertFalse(store.confirmThreadParticipation(intent, userId), "confirm thread participation");
                store.deleteUserConversation(intent, userId);
                assertEquals(0, store.deleteAllForUser(userId), "delete all for the user");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                assertEquals(conversationId, store.readUserConversation(intent, userId).getConversationId(), "still there for its own org");
                assertEquals(conversationId, store.createOrAdopt(another).getConversationId(), "its own org adopts the stored mapping");
                assertTrue(store.confirmThreadParticipation(intent, userId), "still a silent observer, which its own org can clear");
                assertEquals(1, store.deleteAllForUser(userId), "and its own org can delete it");
                return null;
            });
            return null;
        });
    }

    // ─── HITL tool journal ──────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("journal entries are stamped, and another org finds, completes and deletes none of them")
    void journalEntriesStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoJournal : postgresJournal;
        String conversationId = UUID.randomUUID().toString();
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                assertTrue(store.tryClaim(conversationId, "epoch-1", "call-1", "tool", "approver"));
                assertTrue(store.find(conversationId, "epoch-1", "call-1").isPresent(), "the owner finds it");
                return null;
            });
            assertEquals("acme", rawOrg(backend, "hitltoolexecutionjournal", "hitl_tool_execution_journal", "conversationId", conversationId));

            OrgContext.callAs(BETA, () -> {
                // not "already claimed": no attempt of beta's ran, and false would say one did
                var refused = assertThrows(OrgCollisionException.class,
                        () -> store.tryClaim(conversationId, "epoch-1", "call-1", "beta's tool", "beta's approver"), "claim");
                assertFalse(refused.getMessage().contains(conversationId), "the caller learns nothing about the held key: " + refused.getMessage());
                assertTrue(store.find(conversationId, "epoch-1", "call-1").isEmpty(), "find");
                store.markExecuted(conversationId, "epoch-1", "call-1", "beta's result");
                store.releaseClaim(conversationId, "epoch-1", "call-1");
                store.startRetention(conversationId, "epoch-1");
                assertEquals(0, store.deleteByConversationId(conversationId), "delete by conversation");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var entry = store.find(conversationId, "epoch-1", "call-1").orElseThrow();
                assertEquals(IHitlToolJournalStore.Status.EXECUTING, entry.status(), "another org could not complete it");
                assertNull(entry.resultCapped());
                assertEquals("tool", entry.toolName(), "nor claim it over");
                assertFalse(store.tryClaim(conversationId, "epoch-1", "call-1", "tool", "approver"), "its own second claim is told it is taken");
                // the owner's own release and retention start do take effect
                store.startRetention(conversationId, "epoch-1");
                assertTrue(store.tryClaim(conversationId, "epoch-1", "call-2", "tool", "approver"));
                store.releaseClaim(conversationId, "epoch-1", "call-2");
                assertTrue(store.find(conversationId, "epoch-1", "call-2").isEmpty(), "a released claim is gone");
                assertEquals(1, store.deleteByConversationId(conversationId), "its own org can delete it");
                return null;
            });
            return null;
        });
    }

    // ─── fixtures ───────────────────────────────────────────────

    private static AgentTriggerConfiguration trigger(String intent) {
        var trigger = new AgentTriggerConfiguration();
        trigger.setIntent(intent);
        return trigger;
    }

    /**
     * The org on the raw record: the document's field on MongoDB, the column on
     * PostgreSQL. {@code mongoKey} names the document field the record is found by;
     * on PostgreSQL the same key is looked up in its column or in {@code data}.
     */
    private static String rawOrg(String backend, String collection, String table, String mongoKey, String value) throws Exception {
        if (backend.equals("mongo")) {
            Document raw = getDatabase().getCollection(collection).find(Filters.eq(mongoKey, value)).first();
            assertNotNull(raw, "no raw document with " + mongoKey + "=" + value);
            return raw.getString("orgId");
        }
        String column = switch (table) {
            case "agent_triggers" -> "intent";
            case "user_conversations" -> "intent";
            default -> "conversation_id";
        };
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
