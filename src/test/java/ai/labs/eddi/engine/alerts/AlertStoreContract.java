/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.alerts;

import ai.labs.eddi.engine.alerts.model.AlertCondition;
import ai.labs.eddi.engine.alerts.model.AlertEvent;
import ai.labs.eddi.engine.alerts.model.AlertEvent.Delivery;
import ai.labs.eddi.engine.alerts.model.AlertEvent.DeliveryStatus;
import ai.labs.eddi.engine.alerts.model.AlertEventFilter;
import ai.labs.eddi.engine.alerts.model.AlertMatch;
import ai.labs.eddi.engine.alerts.model.AlertRule;
import ai.labs.eddi.engine.alerts.model.AlertScope;
import ai.labs.eddi.engine.alerts.model.AlertSource;
import ai.labs.eddi.engine.alerts.model.DeliveryTarget;
import ai.labs.eddi.engine.alerts.model.ErrorKind;
import ai.labs.eddi.engine.alerts.model.MatchOp;
import ai.labs.eddi.engine.alerts.model.WatchAlertEvent;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The behaviour both alert store pairs (MongoDB, PostgreSQL) must share — run
 * by an IT per database against a real one. The cluster guarantees live here:
 * the dedupe, the window counter, the version-conditional updates and the
 * delivery claim are each one conditional write in the database.
 */
public interface AlertStoreContract {

    IAlertRuleStore ruleStore();

    IAlertEventStore eventStore();

    String AGENT = "6aba70011a25f8be7920e055";
    String OTHER = "6aba70011a25f8be7920e099";
    Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);

    private static AlertRule rule(String name, AlertScope scope, boolean enabled) {
        return new AlertRule(null, name, enabled, scope, AlertSource.RATING, new AlertCondition(0.25, true, List.of("Too slow"), null),
                List.of(DeliveryTarget.slack("C0123ABC"), DeliveryTarget.webhook("https://hooks.example.com/x", "${vault:hook}")),
                new AlertRule.Throttle(30, 5), AlertRule.DigestMode.DAILY, "alice", NOW, "bob", NOW.plusSeconds(1));
    }

    private static AlertEvent event(String agentId, String dedupeKey, AlertEvent.State state, Instant firedAt, Instant nextAttemptAt) {
        return event("6aba70011a25f8be7920e0aa", agentId, dedupeKey, state, firedAt, nextAttemptAt);
    }

    private static AlertEvent event(String ruleId, String agentId, String dedupeKey, AlertEvent.State state, Instant firedAt,
                                    Instant nextAttemptAt) {
        DeliveryTarget slack = DeliveryTarget.slack("C0123ABC");
        return new AlertEvent(null, ruleId, "Unhappy users", AlertSource.RATING, AlertEvent.Kind.ALERT, agentId, 3,
                "6aba70011a25f8be7920e0cc", firedAt, "Unhappy users: conversation rating 1",
                new AlertMatch(List.of("comment"), null, "rating-1", -1, "FIVE_STAR", 1, 0.0, List.of("Too slow"), "It took forever"),
                List.of(Delivery.pending(slack)), state, nextAttemptAt, dedupeKey, 0, null, null, null, null, 0);
    }

    // ------------------------------------------------------------------ rules

    @Test
    default void ruleRoundTripsWithEveryField() {
        AlertRule created = ruleStore().create(rule("Unhappy users", AlertScope.agent(AGENT), true));
        assertNotNull(created.id());
        AlertRule read = ruleStore().read(created.id()).orElseThrow();
        assertEquals(created, read);
        assertEquals(AlertRule.DigestMode.DAILY, read.digest());
        assertEquals("${vault:hook}", read.delivery().get(1).signingSecret());

        AlertRule renamed = new AlertRule(read.id(), "Renamed", false, read.scope(), read.source(), read.condition(), List.of(), null, null,
                read.createdBy(), read.createdAt(), "carol", NOW.plusSeconds(5));
        assertEquals(1, read.version());
        assertEquals(renamed.withVersion(2), ruleStore().update(renamed, 1).orElseThrow());
        assertEquals(renamed.withVersion(2), ruleStore().read(read.id()).orElseThrow());
        assertTrue(ruleStore().delete(read.id()));
        assertTrue(ruleStore().read(read.id()).isEmpty());
        assertTrue(ruleStore().update(renamed, 2).isEmpty());
    }

    /** Takes the version out of a stored rule, as an older release left it. */
    void removeRuleVersion(String ruleId);

    @Test
    default void anUpdateFromAnOlderVersionIsRefused() {
        AlertRule opened = ruleStore().create(rule("watched", AlertScope.agent(AGENT), true));
        AlertRule off = new AlertRule(opened.id(), opened.name(), false, opened.scope(), opened.source(), opened.condition(), opened.delivery(),
                opened.throttle(), opened.digest(), opened.createdBy(), opened.createdAt(), "carol", NOW);
        assertTrue(ruleStore().update(off, 1).isPresent());

        assertTrue(ruleStore().update(opened, 1).isEmpty());

        AlertRule stored = ruleStore().read(opened.id()).orElseThrow();
        assertFalse(stored.enabled());
        assertEquals(2, stored.version());
    }

    @Test
    default void aRuleStoredWithoutAVersionLoadsAndSaves() {
        AlertRule created = ruleStore().create(rule("legacy", AlertScope.agent(AGENT), true));
        removeRuleVersion(created.id());

        AlertRule read = ruleStore().read(created.id()).orElseThrow();
        assertEquals(created.withVersion(0), read);
        assertEquals(List.of(0), ruleStore().findEnabledForAgent(AGENT).stream().map(AlertRule::version).toList());
        assertEquals(1, ruleStore().update(read, 0).orElseThrow().version());
        assertTrue(ruleStore().update(read, 0).isEmpty());
    }

    /** Eight editors save the version they all read; one of them wins. */
    @Test
    default void ofConcurrentUpdatesFromOneVersionOneWins() throws Exception {
        AlertRule opened = ruleStore().create(rule("raced", AlertScope.agent(AGENT), true));
        try (var editors = Executors.newFixedThreadPool(8)) {
            List<Callable<Boolean>> saves = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                saves.add(() -> ruleStore().update(opened, 1).isPresent());
            }
            int won = 0;
            for (var save : editors.invokeAll(saves)) {
                won += save.get() ? 1 : 0;
            }
            assertEquals(1, won);
        }
        assertEquals(2, ruleStore().read(opened.id()).orElseThrow().version());
    }

    @Test
    default void rulesWatchingAnAgentAndListing() {
        AlertRule mine = ruleStore().create(rule("mine", AlertScope.agent(AGENT), true));
        AlertRule both = ruleStore().create(rule("both", new AlertScope(false, List.of(AGENT, OTHER)), true));
        AlertRule all = ruleStore().create(rule("all", new AlertScope(true, List.of()), true));
        ruleStore().create(rule("off", AlertScope.agent(AGENT), false));
        ruleStore().create(rule("other", AlertScope.agent(OTHER), true));

        Set<String> watching = new HashSet<>();
        ruleStore().findEnabledForAgent(AGENT).forEach(r -> watching.add(r.name()));
        assertEquals(Set.of("mine", "both", "all"), watching);
        assertEquals(4, ruleStore().findEnabled().size());

        assertEquals(3, ruleStore().count(AGENT, false)); // mine, both, off
        assertEquals(2, ruleStore().count(AGENT, true)); // mine, off
        assertEquals(1, ruleStore().countAllAgents()); // all
        assertEquals(5, ruleStore().countBySource(AlertSource.CONVERSATION_ERROR)
                + ruleStore().countBySource(AlertSource.RATING));
        assertEquals(0, ruleStore().countBySource(AlertSource.WATCH));
        List<String> listed = ruleStore().list(AGENT, true, 0, 10).stream().map(AlertRule::name).toList();
        assertEquals(Set.of("mine", "off"), new HashSet<>(listed));
        assertEquals(5, ruleStore().count(null, false));
        assertEquals(2, ruleStore().list(null, false, 1, 2).size());
        assertNotNull(mine.id());
        assertNotNull(both.id());
        assertNotNull(all.id());
    }

    @Test
    default void gdprForgetsRuleAuthors() {
        AlertRule created = ruleStore().create(rule("x", AlertScope.agent(AGENT), true));
        assertEquals(2, ruleStore().clearAuthor("alice") + ruleStore().clearAuthor("bob"));
        AlertRule read = ruleStore().read(created.id()).orElseThrow();
        assertNull(read.createdBy());
        assertNull(read.updatedBy());

        assertTrue(ruleStore().update(created, created.version()).isEmpty(), "an update that read the rule before must not bring the names back");
    }

    @Test
    default void targetIdsArePersisted() {
        AlertRule withIds = rule("ids", AlertScope.agent(AGENT), true).withTargetIds();
        AlertRule read = ruleStore().read(ruleStore().create(withIds).id()).orElseThrow();
        assertEquals(withIds.delivery().stream().map(DeliveryTarget::targetId).toList(),
                read.delivery().stream().map(DeliveryTarget::targetId).toList());
        assertNull(ruleStore().read(ruleStore().create(rule("legacy", AlertScope.agent(AGENT), true)).id()).orElseThrow().delivery().get(0)
                .targetId(), "a rule saved without ids reads back without them; the REST layer derives them");
    }

    @Test
    default void gdprFindsRulesByAuthorOrLastEditor() {
        AlertRule byAlice = ruleStore().create(rule("alice wrote, bob edited", AlertScope.agent(AGENT), true));
        AlertRule byCarol = ruleStore()
                .create(rule("carol wrote and edited", AlertScope.agent(AGENT), true).withAudit("carol", NOW.plusSeconds(5), "carol",
                        NOW.plusSeconds(5)));
        AlertRule editedByAlice = ruleStore()
                .create(rule("dave wrote, alice edited", AlertScope.agent(OTHER), true).withAudit("dave", NOW.plusSeconds(10), "alice",
                        NOW.plusSeconds(11)));

        assertEquals(List.of(editedByAlice.id(), byAlice.id()), ruleStore().findByAuthor("alice", 10).stream().map(AlertRule::id).toList(),
                "authored or last edited, newest first");
        assertEquals(List.of(byAlice.id()), ruleStore().findByAuthor("bob", 10).stream().map(AlertRule::id).toList());
        assertEquals(List.of(byCarol.id()), ruleStore().findByAuthor("carol", 10).stream().map(AlertRule::id).toList());
        assertEquals(1, ruleStore().findByAuthor("alice", 1).size(), "capped");
        assertTrue(ruleStore().findByAuthor("nobody", 10).isEmpty());
    }

    // ------------------------------------------------------------------ events

    @Test
    default void outputValueSubjectIsInternalAndErasable() {
        AlertEvent template = event(AGENT, "s1", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent mine = eventStore().insert(withOutput(template, "s1", "call me at once", "owner-1")).orElseThrow();
        AlertEvent theirs = eventStore().insert(withOutput(template, "s2", "their value", "owner-2")).orElseThrow();
        AlertEvent noValue = eventStore().insert(withOutput(template, "s3", null, null)).orElseThrow();

        assertNull(eventStore().read(mine.id()).orElseThrow().subjectUserId(), "the subject is written, never read back");
        assertEquals("call me at once", eventStore().read(mine.id()).orElseThrow().match().value());
        assertEquals(List.of(mine.id()), eventStore().findOutputValuesBySubject("owner-1", 10).stream().map(AlertEvent::id).toList());
        assertTrue(eventStore().findOutputValuesBySubject("nobody", 10).isEmpty());

        assertEquals(1, eventStore().redactOutputValues("owner-1", Instant.now()));
        AlertEvent erased = eventStore().read(mine.id()).orElseThrow();
        assertNull(erased.match().value());
        assertEquals(List.of("properties.note exists"), erased.match().matched(), "only the value goes");
        assertTrue(eventStore().findOutputValuesBySubject("owner-1", 10).isEmpty(), "the subject goes with it");
        assertEquals(0, eventStore().redactOutputValues("owner-1", Instant.now()));
        assertEquals("their value", eventStore().read(theirs.id()).orElseThrow().match().value());
        assertNull(eventStore().read(noValue.id()).orElseThrow().match().value());
    }

    private static AlertEvent withOutput(AlertEvent t, String dedupeKey, String value, String subject) {
        return new AlertEvent(null, t.ruleId(), t.ruleName(), AlertSource.OUTPUT_MATCH, t.kind(), t.agentId(), t.agentVersion(),
                t.conversationId(), t.firedAt(), "Escalations", AlertMatch.output("properties.note exists", value), t.deliveries(), t.state(),
                t.nextAttemptAt(), dedupeKey, 0, null, null, null, null, 0, subject, null);
    }

    private static AlertEvent withOutputIn(AlertEvent t, String dedupeKey, String value, String subject, String conversationId) {
        return new AlertEvent(null, t.ruleId(), t.ruleName(), AlertSource.OUTPUT_MATCH, t.kind(), t.agentId(), t.agentVersion(), conversationId,
                t.firedAt(), "Escalations", AlertMatch.output("properties.note exists", value), t.deliveries(), t.state(), t.nextAttemptAt(),
                dedupeKey, 0, null, null, null, null, 0, subject, null);
    }

    /**
     * A conversation delete reaches a rating alert's comment excerpt too: it is
     * conversation content, carries the conversation id, and the write side already
     * refuses it for a tombstoned conversation. Its rater subject goes with it.
     */
    @Test
    default void aConversationDeleteAlsoBlanksRatingExcerptsAndTheirRater() {
        AlertEvent t = event(AGENT, "x", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent rated = eventStore()
                .insert(new AlertEvent(null, t.ruleId(), t.ruleName(), AlertSource.RATING, t.kind(), t.agentId(), t.agentVersion(), "conv-r",
                        t.firedAt(), "Unhappy users", t.match(), t.deliveries(), t.state(), t.nextAttemptAt(), "r1", 0, null, null, null, null, 0,
                        "k1:rater", null))
                .orElseThrow();
        AlertEvent elsewhere = eventStore().insert(event(AGENT, "r2", AlertEvent.State.INBOX_ONLY, NOW, null)).orElseThrow();
        assertEquals(1, eventStore().countConversationContent("conv-r"), "an excerpt counts as the conversation's content");

        assertEquals(1, eventStore().redactConversationContent("conv-r", Instant.now()));

        assertEquals(0, eventStore().countConversationContent("conv-r"));
        assertNull(eventStore().read(rated.id()).orElseThrow().match().commentExcerpt());
        assertFalse(eventStore().holdsPersonalContent(rated.id()), "the rater subject goes with the excerpt");
        assertEquals(List.of("Too slow"), eventStore().read(rated.id()).orElseThrow().match().tags(), "the alert itself stays");
        assertEquals("It took forever", eventStore().read(elsewhere.id()).orElseThrow().match().commentExcerpt(), "another conversation's stays");
        assertEquals(0, eventStore().countConversationContent("conv-without-alerts"));
        assertEquals(0, eventStore().redactConversationContent("conv-without-alerts", Instant.now()));
    }

    /**
     * A rating deleted first blanks its excerpt and leaves the rater subject; the
     * later conversation delete must still find, clear and count that subject — or
     * it reports a clean delete over a stored user identifier.
     */
    @Test
    default void aConversationDeleteClearsASubjectLeftAfterTheExcerptWasBlanked() {
        AlertEvent t = event(AGENT, "x", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent rated = eventStore()
                .insert(new AlertEvent(null, t.ruleId(), t.ruleName(), AlertSource.RATING, t.kind(), t.agentId(), t.agentVersion(), "conv-s",
                        t.firedAt(), "Unhappy users", t.match(), t.deliveries(), t.state(), t.nextAttemptAt(), "s1", 0, null, null, null, null, 0,
                        "k1:rater", null))
                .orElseThrow();
        assertEquals(1, eventStore().redactRatingComment(rated.id(), Instant.now()));
        assertNull(eventStore().read(rated.id()).orElseThrow().match().commentExcerpt());
        assertTrue(eventStore().holdsPersonalContent(rated.id()), "the subject is still stored");
        assertEquals(1, eventStore().countConversationContent("conv-s"), "the subject counts as the conversation's content");

        assertEquals(1, eventStore().redactConversationContent("conv-s", Instant.now()));

        assertEquals(0, eventStore().countConversationContent("conv-s"));
        assertFalse(eventStore().holdsPersonalContent(rated.id()), "no subject is left");
        assertEquals(0, eventStore().countOutputValues("k1:rater"));
    }

    /**
     * The erasure guarantee's removals: a conversation's values, and one event's
     * personal content.
     */
    @Test
    default void erasureGuaranteeRedactsAConversationsValuesAndOneEvent() {
        AlertEvent t = event(AGENT, "x", AlertEvent.State.INBOX_ONLY, NOW, null);
        eventStore().insert(withOutputIn(t, "g1", "v1", "owner-1", "conv-a")).orElseThrow();
        AlertEvent claimed = eventStore().insert(withOutputIn(t, "g2", "v2", "owner-1", "conv-a")).orElseThrow();
        AlertEvent other = eventStore().insert(withOutputIn(t, "g3", "v3", "owner-2", "conv-b")).orElseThrow();
        AlertEvent rated = eventStore().insert(event(AGENT, "g4", AlertEvent.State.PENDING, NOW, null)).orElseThrow();
        assertEquals(2, eventStore().countConversationContent("conv-a"));

        Instant now = Instant.now();
        assertTrue(eventStore().claimSend(claimed.id(), "A", now, now.plusSeconds(30)));
        assertEquals(1, eventStore().redactConversationContent("conv-a", now), "a live send claim is skipped");
        assertEquals(1, eventStore().countConversationContent("conv-a"));
        assertEquals(1, eventStore().redactConversationContent("conv-a", now.plusSeconds(30)));
        assertEquals(0, eventStore().countConversationContent("conv-a"));
        assertEquals(0, eventStore().countOutputValues("owner-1"), "the subject goes with the value");
        assertEquals(1, eventStore().countConversationContent("conv-b"), "another conversation is untouched");

        assertTrue(eventStore().claimSend(rated.id(), "B", now, now.plusSeconds(30)));
        eventStore().redactEventContent(rated.id(), now);
        assertEquals("It took forever", eventStore().read(rated.id()).orElseThrow().match().commentExcerpt(), "claimed: kept");
        assertTrue(eventStore().releaseSend(rated.id(), "B"));
        assertEquals(1, eventStore().redactEventContent(rated.id(), now));
        assertNull(eventStore().read(rated.id()).orElseThrow().match().commentExcerpt());
        assertTrue(eventStore().holdsPersonalContent(other.id()));
        assertEquals(1, eventStore().redactEventContent(other.id(), now));
        assertNull(eventStore().read(other.id()).orElseThrow().match().value());
        assertEquals(0, eventStore().countOutputValues("owner-2"));
        assertFalse(eventStore().holdsPersonalContent(other.id()), "the read-back sees the removal");
        assertFalse(eventStore().holdsPersonalContent("6aba70011a25f8be7920eeee"), "no such event holds nothing");
    }

    /**
     * A rating alert's excerpt carries the rater's keyed subject; the user's
     * erasure blanks it through that subject and counts it.
     */
    @Test
    default void ratingExcerptIsFoundAndBlankedByItsKeyedSubject() {
        AlertEvent t = event(AGENT, "ks", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent rated = eventStore().insert(t.withMatch(t.match(), "k1:rater-key")).orElseThrow();
        assertEquals(1, eventStore().countOutputValues("k1:rater-key"));
        assertEquals(1, eventStore().redactOutputValues("k1:rater-key", Instant.now()));
        assertNull(eventStore().read(rated.id()).orElseThrow().match().commentExcerpt());
        assertEquals(0, eventStore().countOutputValues("k1:rater-key"));
        assertFalse(eventStore().holdsPersonalContent(rated.id()));
    }

    @Test
    default void digestCoveredIdsRoundTripAndFindByDedupeKey() {
        AlertEvent t = event(AGENT, "x", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent digest = eventStore().insert(new AlertEvent(null, t.ruleId(), t.ruleName(), t.source(), AlertEvent.Kind.DIGEST, null,
                null, null, NOW, "2 held", null, List.of(), AlertEvent.State.INBOX_ONLY, null, "digest|r|h0", 0, 2, List.of("a", "b"), null,
                null, 0, null, List.of("h0", "h1"))).orElseThrow();
        AlertEvent found = eventStore().findByDedupeKey("digest|r|h0").orElseThrow();
        assertEquals(digest.id(), found.id());
        assertEquals(List.of("h0", "h1"), found.digestEventIds());
        assertTrue(eventStore().findByDedupeKey("digest|r|none").isEmpty());
        assertNull(eventStore().read(eventStore().insert(event(AGENT, "y", AlertEvent.State.INBOX_ONLY, NOW, null)).orElseThrow().id())
                .orElseThrow().digestEventIds());
    }

    @Test
    default void redactOneRatingComment() {
        AlertEvent a = eventStore().insert(event(AGENT, "ra", AlertEvent.State.INBOX_ONLY, NOW, null)).orElseThrow();
        AlertEvent b = eventStore().insert(event(AGENT, "rb", AlertEvent.State.INBOX_ONLY, NOW, null)).orElseThrow();
        assertEquals(1, eventStore().redactRatingComment(a.id(), Instant.now()));
        assertNull(eventStore().read(a.id()).orElseThrow().match().commentExcerpt());
        assertEquals(0.0, eventStore().read(a.id()).orElseThrow().match().normalizedScore());
        assertEquals("It took forever", eventStore().read(b.id()).orElseThrow().match().commentExcerpt());
        assertEquals(0, eventStore().redactRatingComment(a.id(), Instant.now()));
    }

    @Test
    default void sendClaimIsConditionalTokenCheckedAndExpires() {
        AlertEvent e = eventStore().insert(event(AGENT, "claim", AlertEvent.State.PENDING, NOW, null)).orElseThrow();
        Instant t0 = Instant.now();
        assertTrue(eventStore().claimSend(e.id(), "A", t0, t0.plusSeconds(30)));
        assertFalse(eventStore().claimSend(e.id(), "B", t0.plusSeconds(1), t0.plusSeconds(31)), "a live claim is not taken");
        assertFalse(eventStore().releaseSend(e.id(), "B"), "only the holder releases");
        assertTrue(eventStore().claimSend(e.id(), "C", t0.plusSeconds(30), t0.plusSeconds(60)), "an expired claim is taken over");
        assertFalse(eventStore().releaseSend(e.id(), "A"), "the old holder no longer releases");
        assertTrue(eventStore().releaseSend(e.id(), "C"));
        assertTrue(eventStore().claimSend(e.id(), "D", t0, t0.plusSeconds(30)), "free again after the release");
        assertFalse(eventStore().claimSend("6aba70011a25f8be7920eeee", "E", t0, t0.plusSeconds(30)), "no such event");
        assertEquals(e, eventStore().read(e.id()).orElseThrow().withVersion(e.version()), "the claim is never read into the event");
    }

    @Test
    default void redactionSkipsClaimedEventsUntilReleased() {
        AlertEvent rated = eventStore().insert(event(AGENT, "rc", AlertEvent.State.PENDING, NOW, null)).orElseThrow();
        AlertEvent t = event(AGENT, "x", AlertEvent.State.INBOX_ONLY, NOW, null);
        AlertEvent output = eventStore().insert(new AlertEvent(null, t.ruleId(), t.ruleName(), AlertSource.OUTPUT_MATCH, t.kind(), t.agentId(),
                t.agentVersion(), t.conversationId(), t.firedAt(), "Escalations", AlertMatch.output("properties.note exists", "secret"),
                t.deliveries(), t.state(), t.nextAttemptAt(), "oc", 0, null, null, null, null, 0, "owner-9", null)).orElseThrow();
        Instant now = Instant.now();
        assertTrue(eventStore().claimSend(rated.id(), "A", now, now.plusSeconds(30)));
        assertTrue(eventStore().claimSend(output.id(), "B", now, now.plusSeconds(30)));

        assertEquals(0, eventStore().redactRatingComments(List.of("rating-1"), now));
        assertEquals(0, eventStore().redactRatingComment(rated.id(), now));
        assertEquals(0, eventStore().redactOutputValues("owner-9", now));
        assertEquals(1, eventStore().countRatingComments(List.of("rating-1")));
        assertEquals(1, eventStore().countOutputValues("owner-9"));

        assertTrue(eventStore().releaseSend(rated.id(), "A"));
        assertEquals(1, eventStore().redactRatingComments(List.of("rating-1"), now));
        assertEquals(0, eventStore().countRatingComments(List.of("rating-1")));
        // An expired claim does not hold a redaction back either.
        assertEquals(1, eventStore().redactOutputValues("owner-9", now.plusSeconds(30)));
        assertEquals(0, eventStore().countOutputValues("owner-9"));
        assertNull(eventStore().read(output.id()).orElseThrow().match().value());
    }

    @Test
    default void gdprFindsEventsByAcknowledger() {
        AlertEvent a = eventStore().insert(event(AGENT, "ga", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        AlertEvent b = eventStore().insert(event(AGENT, "gb", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        AlertEvent c = eventStore().insert(event(OTHER, "gc", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        eventStore().insert(event(OTHER, "gd", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        eventStore().acknowledge(a.id(), "erin", NOW.plusSeconds(1));
        eventStore().acknowledge(c.id(), "erin", NOW.plusSeconds(3));
        eventStore().acknowledge(b.id(), "frank", NOW.plusSeconds(2));

        List<AlertEvent> erins = eventStore().findAcknowledgedBy("erin", 10);
        assertEquals(List.of(c.id(), a.id()), erins.stream().map(AlertEvent::id).toList(), "most recently acknowledged first");
        assertEquals(NOW.plusSeconds(3), erins.get(0).acknowledgedAt());
        assertEquals(List.of(b.id()), eventStore().findAcknowledgedBy("frank", 10).stream().map(AlertEvent::id).toList());
        assertEquals(1, eventStore().findAcknowledgedBy("erin", 1).size(), "capped");
        assertTrue(eventStore().findAcknowledgedBy("nobody", 10).isEmpty());
    }

    @Test
    default void eventRoundTripsWithDeliveriesAndMatch() {
        AlertEvent stored = eventStore().insert(event(AGENT, "k1", AlertEvent.State.PENDING, NOW, NOW.plusSeconds(120))).orElseThrow();
        AlertEvent read = eventStore().read(stored.id()).orElseThrow();
        assertEquals(stored, read);
        assertEquals("It took forever", read.match().commentExcerpt());
        assertEquals(DeliveryStatus.PENDING, read.deliveries().get(0).status());
    }

    @Test
    default void dedupeKeyIsUniqueAndCountsDuplicates() {
        assertTrue(eventStore().insert(event(AGENT, "same", AlertEvent.State.PENDING, NOW, null)).isPresent());
        assertTrue(eventStore().insert(event(AGENT, "same", AlertEvent.State.PENDING, NOW, null)).isEmpty());
        assertTrue(eventStore().insert(event(AGENT, "same", AlertEvent.State.PENDING, NOW, null)).isEmpty());
        assertEquals(2, eventStore().list(AlertEventFilter.all(), 0, 10).get(0).duplicates());
        // No key, no dedupe.
        assertTrue(eventStore().insert(event(AGENT, null, AlertEvent.State.INBOX_ONLY, NOW, null)).isPresent());
        assertTrue(eventStore().insert(event(AGENT, null, AlertEvent.State.INBOX_ONLY, NOW, null)).isPresent());
        assertEquals(3, eventStore().count(AlertEventFilter.all()));
    }

    @Test
    default void windowCounterIsAtomicUnderConcurrency() throws Exception {
        Instant window = NOW.truncatedTo(ChronoUnit.HOURS);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            List<Future<Long>> counts = new ArrayList<>();
            for (int i = 0; i < 40; i++) {
                counts.add(pool.submit(() -> eventStore().incrementWindow("rule-a", window, window.plus(Duration.ofHours(2)))));
            }
            List<Long> values = new ArrayList<>();
            for (Future<Long> count : counts) {
                values.add(count.get());
            }
            Collections.sort(values);
            List<Long> expected = new ArrayList<>();
            for (long i = 1; i <= 40; i++) {
                expected.add(i);
            }
            assertEquals(expected, values, "every increment must see a distinct count");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, eventStore().incrementWindow("rule-a", window.plus(Duration.ofHours(1)), window.plus(Duration.ofHours(3))));
        assertEquals(1, eventStore().incrementWindow("rule-b", window, window.plus(Duration.ofHours(2))));
    }

    @Test
    default void deliveryUpdatesAreConditionalOnTheVersion() {
        AlertEvent stored = eventStore().insert(event(AGENT, "v", AlertEvent.State.PENDING, NOW, NOW)).orElseThrow();
        AlertEvent delivered = stored.withDelivery(List.of(new Delivery(stored.deliveries().get(0).targetKey(), stored.deliveries().get(0).type(),
                "Slack C0123ABC", DeliveryStatus.DELIVERED, 1, NOW, null, null)), AlertEvent.State.DELIVERED, null);
        AlertEvent updated = eventStore().updateDelivery(delivered, stored.version()).orElseThrow();
        assertEquals(stored.version() + 1, updated.version());
        assertEquals(AlertEvent.State.DELIVERED, updated.state());
        assertNull(updated.nextAttemptAt());
        assertTrue(eventStore().updateDelivery(delivered, stored.version()).isEmpty(), "a stale version must not overwrite");
    }

    @Test
    default void dueEventsAreClaimedOnce() {
        AlertEvent due = eventStore().insert(event(AGENT, "due", AlertEvent.State.PENDING, NOW, NOW.minusSeconds(5))).orElseThrow();
        eventStore().insert(event(AGENT, "later", AlertEvent.State.PENDING, NOW, NOW.plusSeconds(600)));
        eventStore().insert(event(AGENT, "done", AlertEvent.State.DELIVERED, NOW, null));

        List<AlertEvent> claimed = eventStore().claimDue(NOW, NOW.plusSeconds(120), 10);
        assertEquals(List.of(due.id()), claimed.stream().map(AlertEvent::id).toList());
        assertEquals(NOW.plusSeconds(120), claimed.get(0).nextAttemptAt());
        assertEquals(due.version() + 1, claimed.get(0).version());
        assertTrue(eventStore().claimDue(NOW, NOW.plusSeconds(120), 10).isEmpty(), "a claimed event is not claimed again within its lease");
    }

    @Test
    default void listCountAndFilters() {
        eventStore().insert(event(AGENT, "a", AlertEvent.State.DELIVERED, NOW.minusSeconds(60), null));
        AlertEvent b = eventStore().insert(event(AGENT, "b", AlertEvent.State.FAILED, NOW, null)).orElseThrow();
        eventStore().insert(event(OTHER, "c", AlertEvent.State.DELIVERED, NOW, null));

        assertEquals(2, eventStore().count(AlertEventFilter.unacknowledged(AGENT)));
        assertEquals(b.id(), eventStore().list(AlertEventFilter.unacknowledged(AGENT), 0, 10).get(0).id(), "newest first");
        assertEquals(1, eventStore().count(new AlertEventFilter(AGENT, null, AlertSource.RATING, null, AlertEvent.State.FAILED, null, null,
                null)));
        assertEquals(2, eventStore().count(new AlertEventFilter(null, null, null, null, null, null, NOW.minusSeconds(30), NOW.plusSeconds(1))));
        assertEquals(0, eventStore().count(new AlertEventFilter(null, null, AlertSource.CONVERSATION_ERROR, null, null, null, null, null)));
    }

    @Test
    default void acknowledgement() {
        AlertEvent a = eventStore().insert(event(AGENT, "a", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        AlertEvent b = eventStore().insert(event(AGENT, "b", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        AlertEvent c = eventStore().insert(event(OTHER, "c", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();

        assertTrue(eventStore().acknowledge(a.id(), "erin", NOW));
        assertFalse(eventStore().acknowledge(a.id(), "frank", NOW), "acknowledging twice changes nothing");
        assertEquals("erin", eventStore().read(a.id()).orElseThrow().acknowledgedBy());
        assertEquals(1, eventStore().acknowledgeIds(List.of(a.id(), b.id()), "frank", NOW));
        assertEquals(1, eventStore().acknowledgeMatching(AlertEventFilter.unacknowledged(OTHER), "frank", NOW));
        assertEquals(0, eventStore().count(new AlertEventFilter(null, null, null, false, null, null, null, null)));
        assertEquals(2, eventStore().clearAcknowledger("frank"));
        assertNull(eventStore().read(c.id()).orElseThrow().acknowledgedBy());
        assertTrue(eventStore().read(c.id()).orElseThrow().acknowledged(), "forgetting who acknowledged does not reopen it");
    }

    @Test
    default void digestPendingAndMarkDigested() {
        AlertEvent older = eventStore().insert(event(AGENT, "o", AlertEvent.State.DIGEST_PENDING, NOW.minusSeconds(60), null)).orElseThrow();
        AlertEvent newer = eventStore().insert(event(AGENT, "n", AlertEvent.State.DIGEST_PENDING, NOW, null)).orElseThrow();
        AlertEvent delivered = eventStore().insert(event(AGENT, "d", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();

        List<AlertEvent> pending = eventStore().findDigestPending("6aba70011a25f8be7920e0aa", 10);
        assertEquals(List.of(older.id(), newer.id()), pending.stream().map(AlertEvent::id).toList());
        assertEquals(2, eventStore().markDigested(List.of(older.id(), newer.id(), delivered.id())));
        assertEquals(0, eventStore().markDigested(List.of(older.id())), "a second runner digests nothing");
        assertEquals(AlertEvent.State.DELIVERED, eventStore().read(delivered.id()).orElseThrow().state());
    }

    @Test
    default void digestPendingRuleIdsPageInAscendingOrderAcrossRules() {
        for (String ruleId : List.of("6aba70011a25f8be7920e0ac", "6aba70011a25f8be7920e0aa", "6aba70011a25f8be7920e0ab")) {
            eventStore().insert(event(ruleId, AGENT, "k-" + ruleId, AlertEvent.State.DIGEST_PENDING, NOW, null)).orElseThrow();
            eventStore().insert(event(ruleId, AGENT, "k2-" + ruleId, AlertEvent.State.DIGEST_PENDING, NOW, null)).orElseThrow();
        }

        List<String> first = eventStore().findDigestPendingRuleIds(null, 2);
        assertEquals(List.of("6aba70011a25f8be7920e0aa", "6aba70011a25f8be7920e0ab"), first, "distinct, ascending, bounded");
        List<String> second = eventStore().findDigestPendingRuleIds(first.get(first.size() - 1), 2);
        assertEquals(List.of("6aba70011a25f8be7920e0ac"), second, "the next page starts after the cursor");
        assertEquals(List.of(), eventStore().findDigestPendingRuleIds(second.get(0), 2));
    }

    @Test
    default void digestPendingRuleIdsAreDistinctAndOnlyHeldEvents() {
        eventStore().insert(event(AGENT, "a", AlertEvent.State.DIGEST_PENDING, NOW, null)).orElseThrow();
        eventStore().insert(event(AGENT, "b", AlertEvent.State.DIGEST_PENDING, NOW, null)).orElseThrow();
        eventStore().insert(event(AGENT, "c", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();

        assertEquals(List.of("6aba70011a25f8be7920e0aa"), eventStore().findDigestPendingRuleIds(10));
        assertEquals(List.of("6aba70011a25f8be7920e0aa"), eventStore().findDigestPendingRuleIds("", 10));
        assertEquals(List.of(), eventStore().findDigestPendingRuleIds("6aba70011a25f8be7920e0aa", 10),
                "a cursor at the last rule has nothing after it");
        assertEquals(2, eventStore().releaseDigestPending("6aba70011a25f8be7920e0aa"));
        assertEquals(List.of(), eventStore().findDigestPendingRuleIds(10), "a released event is no longer held");
    }

    @Test
    default void retentionAndGdprRedaction() {
        AlertEvent old = eventStore().insert(event(AGENT, "old", AlertEvent.State.DELIVERED, NOW.minus(Duration.ofDays(100)), null))
                .orElseThrow();
        AlertEvent recent = eventStore().insert(event(AGENT, "new", AlertEvent.State.DELIVERED, NOW, null)).orElseThrow();
        assertEquals(1, eventStore().deleteFiredBefore(NOW.minus(Duration.ofDays(90))));
        assertTrue(eventStore().read(old.id()).isEmpty());

        assertEquals(1, eventStore().redactRatingComments(List.of("rating-1"), Instant.now()));
        AlertEvent redacted = eventStore().read(recent.id()).orElseThrow();
        assertNull(redacted.match().commentExcerpt());
        assertEquals(List.of("Too slow"), redacted.match().tags());
        assertEquals(0, eventStore().redactRatingComments(List.of("rating-1"), Instant.now()));
        assertEquals(Optional.empty(), eventStore().read("6aba70011a25f8be7920effff"));
        assertEquals(ErrorKind.TURN_ERROR, AlertMatch.error(ErrorKind.TURN_ERROR).errorKind());
    }

    @Test
    default void watchRuleRoundTripsAndIsNotAnAgentsRule() {
        var condition = AlertCondition.watch(List.of("w1", "w2"), List.of(WatchAlertEvent.SOURCE_FAILING, WatchAlertEvent.ITEMS_FAILED));
        AlertRule created = ruleStore().create(new AlertRule(null, "watches", true, new AlertScope(false, List.of()), AlertSource.WATCH,
                condition, List.of(), null, null, "alice", NOW, "alice", NOW));

        AlertRule read = ruleStore().read(created.id()).orElseThrow();
        assertEquals(condition, read.condition());
        assertEquals(new AlertScope(false, List.of()), read.scope());
        assertEquals(1, ruleStore().countBySource(AlertSource.WATCH));
        assertEquals(List.of(created.id()), ruleStore().findEnabled().stream().map(AlertRule::id).toList());
        assertTrue(ruleStore().findEnabledForAgent(AGENT).isEmpty());
    }

    @Test
    default void watchEventKeepsItsWatchAndIsDeduplicated() {
        AlertMatch match = AlertMatch.watch(List.of("watch \"Wire\": source failed"), "w1", WatchAlertEvent.SOURCE_FAILING, "src", 3);
        var event = new AlertEvent(null, "6aba70011a25f8be7920e0aa", "watches", AlertSource.WATCH, AlertEvent.Kind.ALERT, null, null, null,
                NOW, "watches: watch \"Wire\": source failed", match, List.of(), AlertEvent.State.INBOX_ONLY, null, "watch-key", 0, null,
                null, null, null, 0);

        AlertEvent stored = eventStore().insert(event).orElseThrow();

        AlertEvent read = eventStore().read(stored.id()).orElseThrow();
        assertNull(read.agentId());
        assertEquals(AlertSource.WATCH, read.source());
        assertEquals(match, read.match());
        assertTrue(eventStore().insert(event).isEmpty());
    }

    @Test
    default void outputMatchRuleRoundTrips() {
        AlertRule rule = new AlertRule(null, "Angry", true, AlertScope.agent(AGENT), AlertSource.OUTPUT_MATCH,
                AlertCondition.outputMatch("output.json.sentiment", MatchOp.IN, List.of("angry", "frustrated"), true), List.of(), null, null,
                "alice", NOW, "alice", NOW);
        AlertRule read = ruleStore().read(ruleStore().create(rule).id()).orElseThrow();
        assertEquals(MatchOp.IN, read.condition().op());
        assertEquals(List.of("angry", "frustrated"), read.condition().value());
        assertEquals(Boolean.TRUE, read.condition().includeValue());
        AlertRule numeric = new AlertRule(null, "Score", true, AlertScope.agent(AGENT), AlertSource.OUTPUT_MATCH,
                AlertCondition.outputMatch("properties.score", MatchOp.GT, 3, null), List.of(), null, null, "alice", NOW, "alice", NOW);
        AlertRule readNumeric = ruleStore().read(ruleStore().create(numeric).id()).orElseThrow();
        assertEquals(3, ((Number) readNumeric.condition().value()).intValue());
        AlertEvent stored = eventStore().insert(new AlertEvent(null, "r", "Angry", AlertSource.OUTPUT_MATCH, AlertEvent.Kind.ALERT, AGENT, 1,
                "c", NOW, "s", AlertMatch.output("output.json.sentiment in [angry, frustrated]", "angry"), List.of(), AlertEvent.State.INBOX_ONLY,
                null, "om-1", 0, null, null, null, null, 0)).orElseThrow();
        assertEquals("angry", eventStore().read(stored.id()).orElseThrow().match().value());
    }
}
