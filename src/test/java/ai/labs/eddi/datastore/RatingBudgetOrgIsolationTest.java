/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import ai.labs.eddi.configs.agents.model.AgentConfiguration.RatingConfig.Scale;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PostgresConversationRatingStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.groups.budget.ITeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.ITeamBudgetStore.AdjustOutcome;
import ai.labs.eddi.engine.groups.budget.MongoTeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.PostgresTeamBudgetStore;
import ai.labs.eddi.engine.groups.budget.TeamBudgetMonth;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import ai.labs.eddi.engine.org.OrgTestLayout;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import ai.labs.eddi.engine.ratings.model.RatingFilter;
import ai.labs.eddi.engine.ratings.model.RatingGroupBy;
import ai.labs.eddi.engine.ratings.model.RatingSort;
import ai.labs.eddi.engine.ratings.model.ReviewStatus;
import ai.labs.eddi.engine.ratings.mongo.ConversationRatingStore;
import com.mongodb.client.model.Filters;
import org.bson.Document;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Conversation ratings and team budgets keep each org's records to itself
 * (organizations Phase 1, package 7f), on MongoDB and PostgreSQL alike, in
 * multi mode where the predicates are always strict. Each test writes as one
 * org, checks the stamp on the raw record, calls every method once from another
 * org, and then proves the owner's record is unchanged.
 * <p>
 * A rating is keyed by its conversation and step, a budget month by its group
 * and month. Conversation and group ids are globally unique, so another org
 * reaching the same key is an attack, not an accident; it is refused.
 */
@DisplayName("Conversation ratings and team budgets: one org's records are invisible to another")
class RatingBudgetOrgIsolationTest extends MongoTestBase {

    private static final OrgId ACME = OrgId.of("acme");
    private static final OrgId BETA = OrgId.of("beta");
    private static final String MONTH = "2026-12";

    private static IConversationRatingStore mongoRatings;
    private static IConversationRatingStore postgresRatings;
    private static ITeamBudgetStore mongoBudgets;
    private static ITeamBudgetStore postgresBudgets;
    private static DataSource postgresDataSource;

    @BeforeAll
    static void initStores() {
        var dataSourceInstance = PostgresTestBase.createDataSourceInstance();
        postgresDataSource = dataSourceInstance.get();
        mongoRatings = new ConversationRatingStore(getDatabase());
        postgresRatings = new PostgresConversationRatingStore(dataSourceInstance);
        mongoBudgets = new MongoTeamBudgetStore(getDatabase());
        postgresBudgets = new PostgresTeamBudgetStore(dataSourceInstance);
    }

    // ─── ratings ────────────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("ratings are stamped, and another org neither finds, counts, summarizes, reviews, overwrites nor deletes them")
    void ratingsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoRatings : postgresRatings;
        String conversation = "conv-" + UUID.randomUUID();
        String agent = "agent-" + UUID.randomUUID();
        String user = "user-" + UUID.randomUUID();
        String reviewer = "reviewer-" + UUID.randomUUID();
        RatingFilter ofAgent = RatingFilter.ofAgent(agent);
        OrgTestLayout.inMultiMode(() -> {
            String id = OrgContext.callAs(ACME, () -> {
                var stored = store.upsert(rating(conversation, 0, agent, user, 0, "acme"));
                assertEquals(1, store.count(ofAgent), "the owner counts it");
                // left NEW: the only rating another org's bulk triage could mark
                store.upsert(rating(conversation, 1, agent, user, 1, "acme-new"));
                // the reviewer the other org will try to clear
                assertTrue(store.updateReview(stored.id(), stored.updatedAt(), ReviewStatus.REVIEWED, reviewer, Instant.now(), "seen")
                        .isPresent());
                return stored.id();
            });
            assertEquals("acme", rawOrg(backend, "conversationratings", "conversation_ratings", "conversation_id", conversation));
            var owners = OrgContext.callAs(ACME, () -> store.readById(id).orElseThrow());

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.readByConversation(conversation).isEmpty(), "read by conversation");
                assertTrue(store.readByConversationCommitted(conversation).isEmpty(), "committed read by conversation");
                assertTrue(store.query(ofAgent, RatingSort.NEWEST, 0, 10).isEmpty(), "query");
                assertEquals(0, store.count(ofAgent), "count");
                assertEquals(0, store.count(RatingFilter.all()), "count all: the other org has no ratings of its own");
                List<ConversationRating> streamed = new ArrayList<>();
                store.stream(ofAgent, 10, streamed::add);
                assertTrue(streamed.isEmpty(), "stream");
                var summaries = store.summarize(ofAgent, RatingGroupBy.NONE);
                assertEquals(0, summaries.stream().mapToLong(s -> s.count()).sum(), "summarize");
                assertTrue(summaries.stream().allMatch(s -> s.topTags().isEmpty()), "summarize the tags");
                assertTrue(store.readByUserId(user, 10).isEmpty(), "read by user");
                assertTrue(store.readById(id).isEmpty(), "read by id");
                assertTrue(store.updateReview(id, owners.updatedAt(), ReviewStatus.NEW, "beta", Instant.now(), "beta").isEmpty(), "review");
                assertEquals(0, store.markReviewed(ofAgent, "beta", Instant.now()), "mark reviewed");
                assertEquals(0, store.clearReviewer(reviewer), "clear a reviewer");
                assertRefusedWrite(() -> store.upsert(rating(conversation, 0, agent, user, 1, "beta")), "a rating of the same step");
                assertFalse(store.delete(conversation, 0), "delete");
                assertEquals(0, store.deleteByUserId(user), "delete by user");
                return null;
            });

            // With ratings of its own, an unfiltered summary has a bucket for the owner's
            // tags to leak into: on MongoDB an empty $group has none.
            String betaConversation = "conv-" + UUID.randomUUID();
            OrgContext.callAs(BETA, () -> {
                store.upsert(new ConversationRating(null, betaConversation, 0, "agent-" + UUID.randomUUID(), 1, "production", "web", user,
                        Scale.THUMBS, 1, 1, List.of("beta-tag"), null, Instant.now(), Instant.now()));
                var tags = store.summarize(RatingFilter.all(), RatingGroupBy.NONE).stream().flatMap(s -> s.topTags().stream())
                        .map(t -> t.tag()).toList();
                assertEquals(List.of("beta-tag"), tags, "the other org's summary holds its own tags only");
                assertTrue(store.delete(betaConversation, 0));
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var kept = store.readById(id).orElseThrow();
                assertEquals("acme", kept.comment(), "another org overwrote nothing");
                assertEquals(ReviewStatus.REVIEWED, kept.reviewStatus(), "another org reviewed nothing");
                assertEquals(reviewer, kept.reviewedBy(), "another org cleared no reviewer");
                var untriaged = store.readByConversation(conversation).stream().filter(r -> r.stepIndex() == 1).findFirst().orElseThrow();
                assertEquals(ReviewStatus.NEW, untriaged.reviewStatus(), "another org's bulk triage marked nothing");
                assertEquals(2, store.deleteByUserId(user), "and its own org can delete them");
                return null;
            });
            return null;
        });
    }

    // ─── team budgets ───────────────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"mongo", "postgres"})
    @DisplayName("budget months are stamped, and another org neither reads, charges nor adjusts them")
    void budgetsStayWithTheirOrg(String backend) throws Exception {
        var store = backend.equals("mongo") ? mongoBudgets : postgresBudgets;
        String group = "group-" + UUID.randomUUID();
        String adjustedFirst = "group-" + UUID.randomUUID();
        Instant expires = Instant.now().plus(90, ChronoUnit.DAYS);
        OrgTestLayout.inMultiMode(() -> {
            OrgContext.callAs(ACME, () -> {
                assertEquals(5.0, store.addSpend(group, MONTH, 5.0, expires), 1e-9);
                assertEquals(AdjustOutcome.APPLIED, store.applyAdjustment(group, MONTH, 10.0, 20.0, entry("acme"), "t-acme", expires));
                // the month an adjustment, not a spend, creates
                assertEquals(AdjustOutcome.APPLIED, store.applyAdjustment(adjustedFirst, MONTH, 1.0, 20.0, entry("acme"), null, expires));
                return null;
            });
            assertEquals("acme", rawOrg(backend, "team_budget_months", "team_budget_months", "group_id", group));
            assertEquals("acme", rawOrg(backend, "team_budget_months", "team_budget_months", "group_id", adjustedFirst),
                    "a month created by an adjustment is stamped too");

            OrgContext.callAs(BETA, () -> {
                assertTrue(store.read(group, MONTH).isEmpty(), "read");
                assertTrue(store.readMany(List.of(group), MONTH).isEmpty(), "read many");
                assertTrue(store.history(group, 12).isEmpty(), "history");
                assertRefusedWrite(() -> store.addSpend(group, MONTH, 100.0, expires), "a charge on the same month");
                // Both would pass the cap check, and the expected adjustment is the owner's:
                // only the org scope can refuse them. MongoDB answers REFUSED, PostgreSQL's
                // row lock throws; either way nothing is applied.
                assertRefused(() -> store.applyAdjustment(group, MONTH, -1.0, 20.0, entry("beta"), "t-beta", expires), "adjust");
                assertRefused(() -> store.setAdjustment(group, MONTH, 10.0, 50.0, 20.0, entry("beta"), expires), "set the adjustment");
                // The owner's transfer id and a stale expectation: read unscoped, the owner's
                // month would answer DUPLICATE and CONFLICT, telling this org it exists.
                assertRefused(() -> store.applyAdjustment(group, MONTH, 1.0, 20.0, entry("beta"), "t-acme", expires), "replay a transfer");
                assertRefused(() -> store.setAdjustment(group, MONTH, 99.0, 50.0, 20.0, entry("beta"), expires), "set a stale adjustment");
                return null;
            });

            OrgContext.callAs(ACME, () -> {
                var kept = store.read(group, MONTH).orElseThrow();
                assertEquals(5.0, kept.spentUsd(), 1e-9, "another org charged nothing");
                assertEquals(10.0, kept.adjustmentUsd(), 1e-9, "another org adjusted nothing");
                assertEquals(List.of("t-acme"), kept.appliedTransferIds());
                assertEquals(1, store.history(group, 12).size(), "the owner sees its history");
                return null;
            });
            return null;
        });
    }

    // ─── fixtures ───────────────────────────────────────────────

    /**
     * REFUSED, or the failure of a month that cannot be locked: never an answer
     * that depends on the owner's month, and never one that says it is another
     * org's.
     */
    private static void assertRefused(Supplier<AdjustOutcome> adjustment, String what) {
        try {
            assertEquals(AdjustOutcome.REFUSED, adjustment.get(), what);
        } catch (RuntimeException refused) {
            assertTrue(says(refused, "no readable row"), what + ": " + refused);
            assertFalse(says(refused, "another org"), what + ": " + refused);
        }
    }

    /**
     * Refused because the key is another org's: PostgreSQL's conflict guard fails
     * it as a collision, MongoDB's scoped upsert runs into the unique key. Any
     * other failure, a broken statement say, does not count.
     */
    private static void assertRefusedWrite(Executable write, String what) {
        Throwable refused = assertThrows(RuntimeException.class, write, what);
        assertTrue(refused instanceof OrgCollisionException || says(refused, "E11000"), what + ": " + refused);
    }

    /** Whether any exception in the chain carries {@code text} in its message. */
    private static boolean says(Throwable thrown, String text) {
        for (Throwable t = thrown; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains(text)) {
                return true;
            }
        }
        return false;
    }

    private static ConversationRating rating(String conversation, int step, String agent, String user, int score, String comment) {
        Instant now = Instant.now();
        return new ConversationRating(null, conversation, step, agent, 1, "production", "web", user, Scale.THUMBS, score, score, List.of("tag"),
                comment, now, now);
    }

    private static TeamBudgetMonth.Adjustment entry(String actor) {
        return new TeamBudgetMonth.Adjustment(Instant.now(), actor, "GRANT", 1.0, 30.0, "test", null, null);
    }

    /**
     * The org on the raw record: the document's field on MongoDB, the column on
     * PostgreSQL.
     */
    private static String rawOrg(String backend, String collection, String table, String column, String value) throws Exception {
        if (backend.equals("mongo")) {
            String field = column.equals("conversation_id") ? "conversationId" : "groupId";
            Document raw = getDatabase().getCollection(collection).find(Filters.eq(field, value)).first();
            assertNotNull(raw, "no raw document with " + field + "=" + value);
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
