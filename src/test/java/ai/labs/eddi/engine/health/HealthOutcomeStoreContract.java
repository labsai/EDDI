/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeCount;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthPortfolioSessions;
import ai.labs.eddi.engine.health.model.HealthSessionQuery;
import ai.labs.eddi.engine.health.model.HealthUsageQuery;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link IHealthOutcomeStore} contract, run against a real database by each
 * implementation's {@code *IT}. Each implementing class must hand out a store
 * over an empty collection/table (and no watermark) per test.
 */
public interface HealthOutcomeStoreContract {

    /** A store over an empty collection/table. */
    IHealthOutcomeStore store();

    Instant T0 = Instant.parse("2026-11-10T10:00:00Z");

    static HealthOutcome session(String conversation, int sessionNo, String agent, String user, Instant endedAt, String origin, boolean engaged,
                                 String outcome, String evidence, boolean provisional, Instant dueAt) {
        return new HealthOutcome(conversation, sessionNo, agent, 2, user, origin, engaged, endedAt.minusSeconds(600), endedAt, 4, 0.25, 1, outcome,
                evidence, provisional, LocalDate.ofInstant(endedAt, ZoneOffset.UTC), dueAt, 0, List.of("order_confirmed", "$weird"), T0);
    }

    static HealthOutcome closed(String conversation, int sessionNo, Instant endedAt, String outcome, String evidence) {
        return session(conversation, sessionNo, "agent", "user", endedAt, "api", true, outcome, evidence, false, null);
    }

    /**
     * Upserts the rows as an evaluation that observed each conversation right
     * before its write: nothing changed in between, so every row is written.
     */
    default void upsert(List<HealthOutcome> rows) {
        Map<String, List<HealthOutcome>> byConversation = new LinkedHashMap<>();
        rows.forEach(row -> byConversation.computeIfAbsent(row.conversationId(), k -> new ArrayList<>()).add(row));
        byConversation.forEach((conversation, sessions) -> assertEquals(Set.of(), store().upsert(sessions, store().revisions(conversation))));
    }

    /**
     * A judged (closed) version of session 0 of {@code c1}, evaluated at
     * {@code evaluatedAt}.
     */
    private static HealthOutcome judged(Instant evaluatedAt) {
        return new HealthOutcome("c1", 0, "agent", 2, "u", "api", true, T0, T0, 4, 0.25, 1, "ASSUMED_RESOLVED", "silence", false,
                LocalDate.ofInstant(T0, ZoneOffset.UTC), null, 0, List.of(), evaluatedAt);
    }

    /** An open session 0 of {@code c1}, its window closing in a day. */
    private static HealthOutcome openSession() {
        return session("c1", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(86_400));
    }

    private static HealthUsageQuery query(LocalDate from, LocalDate to, Integer version, String... origins) {
        return new HealthUsageQuery("agent", from, to, version, List.of(origins));
    }

    @Test
    @DisplayName("upsert inserts, then replaces by (conversation, session) — every field round-trips")
    default void upsertReplaces() {
        HealthOutcome open = session("c1", 0, "agent", "user", T0, "api", true, HealthOutcomes.OPEN, null, true, T0.plusSeconds(86_400));
        upsert(List.of(open));
        assertEquals(List.of(open), store().findByConversation("c1"));

        HealthOutcome resolved = closed("c1", 0, T0, HealthOutcomes.ASSUMED_RESOLVED, HealthOutcomes.EVIDENCE_SILENCE);
        upsert(List.of(resolved));
        assertEquals(List.of(resolved), store().findByConversation("c1"), "replaced, not added");
    }

    @Test
    @DisplayName("deleteObservedSessions removes a session only while it is as observed: one marked or rewritten since, or never observed, "
            + "stays")
    default void observedDeleteIsFenced() {
        store().upsert(List.of(closed("c1", 0, T0, "SUCCEEDED", "structural"), closed("c1", 1, T0, "SUCCEEDED", "structural"),
                closed("c1", 2, T0, "SUCCEEDED", "structural")), Map.of());
        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        // After the observation: session 1 is marked by a rating, session 2 rewritten
        // by another evaluation.
        store().markDue("c1", List.of(1), T0.plusSeconds(5));
        store().upsert(List.of(closed("c1", 2, T0, "FAILED", "structural")), Map.of(2, observed.get(2)));
        // And session 3, which the observation did not see, is stored by another node.
        assertEquals(Set.of(), store().upsert(List.of(closed("c1", 3, T0, "SUCCEEDED", "structural")), store().revisions("c1")));

        assertEquals(1, store().deleteObservedSessions("c1", List.of(0, 1, 2, 3), observed));
        assertEquals(List.of(1, 2, 3), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList(),
                "an existing session that was not observed is not deleted");
        assertEquals(0, store().deleteObservedSessions("c1", List.of(1, 2), Map.of()), "nothing observed: nothing deleted");
    }

    @Test
    @DisplayName("a conversation's sessions come oldest first; deleteSessions removes only the named ones")
    default void conversationSessions() {
        upsert(List.of(closed("c1", 7, T0.plusSeconds(100_000), "FAILED", "structural"), closed("c1", 0, T0, "ABANDONED", "inferred"),
                closed("c2", 7, T0, "ABANDONED", "inferred")));
        assertEquals(List.of(0, 7), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList());
        assertEquals(1, store().deleteSessions("c1", List.of(7, 99)));
        assertEquals(List.of(0), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList());
        assertEquals(List.of(7), store().findByConversation("c2").stream().map(HealthOutcome::sessionNo).toList(),
                "another conversation's session 7 namesake is not touched");
        assertEquals(0, store().deleteSessions("c1", List.of()));
    }

    @Test
    @DisplayName("findDue returns sessions due at or before now, earliest first; markDue makes the named sessions due at the mark")
    default void dueSessions() {
        upsert(List.of(session("c1", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(60)),
                session("c2", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(30)),
                session("c3", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(3_600)),
                closed("c4", 0, T0, "FAILED", "structural")));
        assertEquals(List.of("c2", "c1"), store().findDue(T0.plusSeconds(120), 10).stream().map(HealthOutcome::conversationId).toList());
        assertEquals(List.of("c2"), store().findDue(T0.plusSeconds(120), 1).stream().map(HealthOutcome::conversationId).toList());

        assertEquals(1, store().markDue("c4", null, T0.plusSeconds(10)));
        assertEquals(1, store().markDue("c3", List.of(0), T0.plusSeconds(10)), "an earlier due time wins");
        assertEquals(1, store().markDue("c2", null, T0.plusSeconds(50)), "an already-due session keeps its earlier due time");
        assertEquals(0, store().markDue("c1", List.of(5), T0.plusSeconds(1)), "only the named sessions");
        assertEquals(0, store().markDue("c1", List.of(), T0.plusSeconds(1)));
        List<String> due = store().findDue(T0.plusSeconds(120), 10).stream().map(HealthOutcome::conversationId).toList();
        assertEquals(4, due.size(), due.toString());
        assertEquals(Set.of("c3", "c4"), Set.copyOf(due.subList(0, 2)), "both due at T0+10s");
        assertEquals(List.of("c2", "c1"), due.subList(2, 4));
    }

    @Test
    @DisplayName("a rating mark moves the revision: an evaluation that observed the row before it loses its write, the row keeps its "
            + "outcome and is due")
    default void markDuringEvaluationMakesTheWriteLose() {
        upsert(List.of(openSession()));
        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        assertEquals(Set.of(0), observed.keySet());
        Instant evaluatedAt = T0.plusSeconds(100);
        // A rating arrives while the evaluation runs.
        assertEquals(1, store().markDue("c1", null, evaluatedAt.plusSeconds(5)));
        assertTrue(store().revisions("c1").get(0).number() > observed.get(0).number(), "the mark moved the revision");

        assertEquals(Set.of(0), store().upsert(List.of(judged(evaluatedAt)), observed));
        HealthOutcome stored = store().findByConversation("c1").get(0);
        assertEquals("OPEN", stored.outcome(), "not replaced");
        assertEquals(evaluatedAt, stored.dueAt(), "due at the earlier of its due time and the losing evaluation's start");
        assertEquals(List.of("c1"), store().findDue(evaluatedAt, 10).stream().map(HealthOutcome::conversationId).toList());
    }

    @Test
    @DisplayName("a rating mark from a node whose clock runs slow — earlier than the evaluation's start — still makes its write lose")
    default void slowClockMarkIsNotCleared() {
        upsert(List.of(openSession()));
        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        Instant evaluatedAt = T0.plusSeconds(100);
        // Saved a second after the evaluation read the ratings, by a node two seconds
        // slow.
        Instant slowMark = evaluatedAt.minusSeconds(1);
        store().markDue("c1", null, slowMark);

        assertEquals(Set.of(0), store().upsert(List.of(judged(evaluatedAt)), observed));
        assertEquals(slowMark, store().findByConversation("c1").get(0).dueAt(), "the mark and its due time are kept");
        assertEquals(slowMark, store().revisions("c1").get(0).ratingMarkAt());
    }

    @Test
    @DisplayName("an evaluation that observed the mark clears it: the row is replaced, no longer due, and its revision moves on")
    default void observedMarkIsCleared() {
        upsert(List.of(openSession()));
        Instant mark = T0.plusSeconds(100);
        store().markDue("c1", null, mark);
        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        assertEquals(mark, observed.get(0).ratingMarkAt());

        assertEquals(Set.of(), store().upsert(List.of(judged(mark.plusSeconds(1))), observed));
        HealthOutcome stored = store().findByConversation("c1").get(0);
        assertEquals("ASSUMED_RESOLVED", stored.outcome());
        assertNull(stored.dueAt());
        assertTrue(store().findDue(T0.plus(Duration.ofDays(9)), 10).isEmpty());
        HealthOutcomeRevision after = store().revisions("c1").get(0);
        assertNull(after.ratingMarkAt(), "the observed mark is consumed");
        assertTrue(after.number() > observed.get(0).number(), "a write moves the revision");
    }

    @Test
    @DisplayName("a stale evaluation cannot overwrite a newer one: the later write of an older observation loses and leaves the row due")
    default void staleRevisionDoesNotReplace() {
        upsert(List.of(openSession()));
        Map<Integer, HealthOutcomeRevision> stale = store().revisions("c1");
        // Another node evaluates and writes meanwhile.
        HealthOutcome newer = new HealthOutcome("c1", 0, "agent", 2, "u", "api", true, T0, T0, 4, 0.25, 1, "FAILED", "structural", false,
                LocalDate.ofInstant(T0, ZoneOffset.UTC), null, 0, List.of(), T0.plusSeconds(200));
        assertEquals(Set.of(), store().upsert(List.of(newer), store().revisions("c1")));

        // The first one resumes and writes what it read before.
        assertEquals(Set.of(0), store().upsert(List.of(judged(T0.plusSeconds(100))), stale));
        HealthOutcome stored = store().findByConversation("c1").get(0);
        assertEquals("FAILED", stored.outcome(), "the newer result stays");
        assertEquals(T0.plusSeconds(100), stored.dueAt(), "and is judged again");
    }

    @Test
    @DisplayName("a new session is inserted only where none is stored; an observed session deleted meanwhile is not written back")
    default void newAndDeletedSessions() {
        Map<Integer, HealthOutcomeRevision> none = store().revisions("c1");
        assertTrue(none.isEmpty());
        assertEquals(Set.of(), store().upsert(List.of(openSession()), none));
        // A second evaluation that also saw no session.
        assertEquals(Set.of(0), store().upsert(List.of(judged(T0.plusSeconds(100))), none));
        assertEquals("OPEN", store().findByConversation("c1").get(0).outcome());
        assertEquals(T0.plusSeconds(100), store().findByConversation("c1").get(0).dueAt(), "the earlier due time: the loser's start");

        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        store().deleteSessions("c1", List.of(0));
        assertEquals(Set.of(0), store().upsert(List.of(judged(T0.plusSeconds(300))), observed));
        assertTrue(store().findByConversation("c1").isEmpty(), "the delete is newer than the observation");
    }

    @Test
    @DisplayName("a session key deleted and inserted again starts at a fresh revision: an evaluation that observed the deleted row can "
            + "neither replace nor delete the new one")
    default void recreatedKeyDoesNotReuseTheRevision() {
        upsert(List.of(closed("c1", 0, T0, "SUCCEEDED", "structural")));
        Map<Integer, HealthOutcomeRevision> stale = store().revisions("c1");
        store().deleteSessions("c1", List.of(0));
        assertEquals(Set.of(), store().upsert(List.of(closed("c1", 0, T0, "FAILED", "structural")), Map.of()));
        assertNotEquals(stale.get(0).number(), store().revisions("c1").get(0).number());

        assertEquals(Set.of(0), store().upsert(List.of(closed("c1", 0, T0, "ABANDONED", "inferred")), stale), "a stale replace loses");
        assertEquals(0, store().deleteObservedSessions("c1", List.of(0), stale), "a stale delete deletes nothing");
        assertEquals("FAILED", store().findByConversation("c1").get(0).outcome());
    }

    @Test
    @DisplayName("an evaluation whose observed session lost inserts none of its new sessions: they were drawn from an outdated view")
    default void lostUpdateWithholdsTheInserts() {
        upsert(List.of(closed("c1", 0, T0, "SUCCEEDED", "structural")));
        Map<Integer, HealthOutcomeRevision> observedByA = store().revisions("c1");
        // B rewinds and stores session 0 again and a new session at step 8.
        assertEquals(Set.of(), store().upsert(List.of(closed("c1", 0, T0, "FAILED", "structural"), closed("c1", 8, T0, "OPEN", "none")),
                store().revisions("c1")));

        // A resumes with its view: session 0 and a session at step 10.
        assertEquals(Set.of(0, 10),
                store().upsert(List.of(closed("c1", 0, T0, "ABANDONED", "inferred"), closed("c1", 10, T0, "OPEN", "none")), observedByA));
        assertEquals(List.of(0, 8), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList());
    }

    @Test
    @DisplayName("a session stored meanwhile that the evaluation did not observe withholds its inserts and makes the conversation due; "
            + "an uncontended evaluation still inserts")
    default void unobservedSessionWithholdsTheInserts() {
        Map<Integer, HealthOutcomeRevision> none = store().revisions("c1");
        // Another evaluation stores sessions 0 and 8.
        assertEquals(Set.of(), store().upsert(List.of(closed("c1", 0, T0, "FAILED", "structural"), closed("c1", 8, T0, "OPEN", "none")), none));

        Instant evaluatedAt = T0.plusSeconds(100);
        assertEquals(Set.of(10), store().upsert(List.of(new HealthOutcome("c1", 10, "agent", 1, "u", "api", true, T0, T0, 1, 0.0, 0, "OPEN",
                "none", true, LocalDate.ofInstant(T0, ZoneOffset.UTC), null, 0, List.of(), evaluatedAt)), none));
        assertEquals(List.of(0, 8), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList());
        assertTrue(store().findByConversation("c1").stream().allMatch(o -> o.dueAt() != null && !o.dueAt().isAfter(evaluatedAt)),
                "every stored session is due by the withheld evaluation's start");

        assertEquals(Set.of(), store().upsert(List.of(closed("c1", 10, T0, "OPEN", "none")), store().revisions("c1")),
                "observed as it is now: inserted");
        assertEquals(List.of(0, 8, 10), store().findByConversation("c1").stream().map(HealthOutcome::sessionNo).toList());
    }

    @Test
    @DisplayName("upsert takes the sessions of one conversation")
    default void upsertIsPerConversation() {
        try {
            store().upsert(List.of(closed("c1", 0, T0, "FAILED", "structural"), closed("c2", 0, T0, "FAILED", "structural")), Map.of());
            throw new AssertionError("expected an IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            assertTrue(store().findByConversation("c1").isEmpty());
        }
    }

    @Test
    @DisplayName("scheduleDue moves only the due time, either way — a back-off never removes a pending rating mark")
    default void scheduleDueKeepsTheRatingMark() {
        HealthOutcome open = session("c1", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(86_400));
        upsert(List.of(open, closed("c1", 5, T0, "FAILED", "structural")));
        Instant mark = T0.plusSeconds(100);
        store().markDue("c1", List.of(0), mark);
        // The evaluation of the marked session failed: backed off.
        Instant later = mark.plus(Duration.ofHours(6));
        assertEquals(1, store().scheduleDue("c1", List.of(0), later));
        assertEquals(later, store().findByConversation("c1").get(0).dueAt());
        assertTrue(store().findDue(mark.plusSeconds(60), 10).isEmpty(), "backed off");
        assertEquals(0, store().scheduleDue("c1", List.of(), mark));
        assertEquals(2, store().scheduleDue("c1", null, T0.plusSeconds(1)), "earlier too, every session");
        assertEquals(T0.plusSeconds(1), store().findByConversation("c1").get(1).dueAt());

        // A back-off moves neither the mark nor the revision: an evaluation that
        // observed the row before it still writes, and consumes the mark it observed.
        Map<Integer, HealthOutcomeRevision> observed = store().revisions("c1");
        assertEquals(mark, observed.get(0).ratingMarkAt(), "the rating mark outlived the back-off");
        assertEquals(1, store().scheduleDue("c1", List.of(0), later));
        assertEquals(observed, store().revisions("c1"));
        assertEquals(Set.of(), store().upsert(List.of(judged(mark.plusSeconds(10))), observed));
        assertNull(store().findByConversation("c1").get(0).dueAt());
    }

    @Test
    @DisplayName("counts group by outcome, evidence, engaged and provisional, per day and per group when asked, within the scope")
    default void counts() {
        Instant day1 = Instant.parse("2026-11-09T12:00:00Z");
        Instant day2 = Instant.parse("2026-11-10T12:00:00Z");
        upsert(List.of(closed("c1", 0, day1, "ASSUMED_RESOLVED", "silence"), closed("c2", 0, day2, "ASSUMED_RESOLVED", "silence"),
                closed("c3", 0, day2, "ESCALATED", "agent_action"),
                session("c4", 0, "agent", "u", day2, "email", false, "OPEN", null, true, day2.plusSeconds(3_600)),
                session("c5", 0, "agent", "u", day2, "schedule", false, null, null, false, null),
                session("c6", 0, "other", "u", day2, "api", true, "FAILED", "structural", false, null)));
        List<HealthOutcomeCount> all = store().counts(query(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), null, "api", "email"), false,
                "none");
        assertEquals(4, all.stream().mapToLong(HealthOutcomeCount::sessions).sum(), all.toString());
        assertEquals(16, all.stream().mapToLong(HealthOutcomeCount::turns).sum());
        HealthOutcomeCount silence = all.stream().filter(c -> "silence".equals(c.evidence())).findFirst().orElseThrow();
        assertEquals(2, silence.sessions());
        assertTrue(silence.engaged());
        assertNull(silence.day());
        HealthOutcomeCount open = all.stream().filter(c -> "OPEN".equals(c.outcome())).findFirst().orElseThrow();
        assertTrue(open.provisional());

        List<HealthOutcomeCount> perDay = store().counts(query(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), null, "api"), true,
                "origin");
        assertEquals(1, perDay.stream().filter(c -> LocalDate.of(2026, 11, 9).equals(c.day())).mapToLong(HealthOutcomeCount::sessions).sum());
        assertTrue(perDay.stream().allMatch(c -> "api".equals(c.group())));

        assertEquals(0, store().counts(query(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), 7, "api"), false, "none").size(),
                "another version");
        assertEquals(1, store().counts(query(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), null, "schedule"), false, "version").size());
        assertEquals("2", store().counts(query(LocalDate.of(2026, 11, 9), LocalDate.of(2026, 11, 10), null, "schedule"), false, "version").get(0)
                .group());
    }

    @Test
    @DisplayName("sessions pages newest first and filters by version, origin, outcome and evidence")
    default void drillDown() {
        List<HealthOutcome> rows = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            rows.add(closed("c" + i, 0, T0.plusSeconds(i * 60L), i % 2 == 0 ? "ASSUMED_RESOLVED" : "ABANDONED", i % 2 == 0 ? "silence" : "inferred"));
        }
        rows.add(session("e1", 0, "agent", "u", T0.plusSeconds(999), "email", true, "RESOLVED", "agent_action", false, null));
        upsert(rows);
        LocalDate day = LocalDate.ofInstant(T0, ZoneOffset.UTC);
        List<HealthOutcome> page = store().sessions(new HealthSessionQuery("agent", day, day, Set.of(2), List.of("api"), List.of(), List.of(), 0, 2));
        assertEquals(List.of("c4", "c3"), page.stream().map(HealthOutcome::conversationId).toList());
        List<HealthOutcome> next = store().sessions(new HealthSessionQuery("agent", day, day, Set.of(2), List.of("api"), List.of(), List.of(), 2, 2));
        assertEquals(List.of("c2", "c1"), next.stream().map(HealthOutcome::conversationId).toList());
        assertEquals(List.of("c3", "c1"), store().sessions(new HealthSessionQuery("agent", day, day, Set.of(2), List.of("api"),
                List.of("ABANDONED"), List.of(), 0, 10)).stream().map(HealthOutcome::conversationId).toList());
        assertEquals(List.of("e1"), store().sessions(new HealthSessionQuery("agent", day, day, Set.of(2), List.of("api", "email"), List.of(),
                List.of("agent_action"), 0, 10)).stream().map(HealthOutcome::conversationId).toList());
        assertTrue(store().sessions(new HealthSessionQuery("agent", day, day, Set.of(1), List.of("api"), List.of(), List.of(), 0, 10)).isEmpty(),
                "a version the caller may not review");
    }

    @Test
    @DisplayName("endingActions counts each closed, engaged, judged session's last actions once")
    default void endingActions() {
        upsert(List.of(closed("c1", 0, T0, "ASSUMED_RESOLVED", "silence"), closed("c2", 0, T0, "ABANDONED", "inferred"),
                session("c3", 0, "agent", "u", T0, "api", true, "OPEN", null, true, T0.plusSeconds(60)),
                session("c4", 0, "agent", "u", T0, "api", false, "ASSUMED_RESOLVED", "silence", false, null)));
        LocalDate day = LocalDate.ofInstant(T0, ZoneOffset.UTC);
        Map<String, Long> ending = store().endingActions(query(day, day, null, "api"));
        assertEquals(Map.of("order_confirmed", 2L, "$weird", 2L), ending);
    }

    @Test
    @DisplayName("portfolioSessions splits window and baseline, interactive and all")
    default void portfolio() {
        upsert(List.of(closed("c1", 0, Instant.parse("2026-11-01T10:00:00Z"), "FAILED", "structural"),
                closed("c2", 0, Instant.parse("2026-11-08T10:00:00Z"), "FAILED", "structural"),
                session("c3", 0, "agent", "u", Instant.parse("2026-11-09T10:00:00Z"), "schedule", false, null, null, false, null)));
        Map<String, HealthPortfolioSessions> sessions = store().portfolioSessions(List.of("agent", "none"), LocalDate.of(2026, 10, 31),
                LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13), List.of("api"), List.of("api", "schedule"));
        assertEquals(Set.of("agent"), sessions.keySet());
        assertEquals(new HealthPortfolioSessions(1, 2, 1, 1), sessions.get("agent"));
    }

    @Test
    @DisplayName("countsForAgents counts per agent and origin, within the days and origins (H4 portfolio)")
    default void countsForAgents() {
        upsert(List.of(closed("c1", 0, Instant.parse("2026-11-08T10:00:00Z"), "FAILED", "structural"),
                closed("c2", 0, Instant.parse("2026-11-09T10:00:00Z"), "FAILED", "structural"),
                closed("c3", 0, Instant.parse("2026-11-01T10:00:00Z"), "FAILED", "structural"),
                session("c4", 0, "agent", "u", Instant.parse("2026-11-09T10:00:00Z"), "schedule", false, null, null, false, null),
                session("c5", 0, "other", "u", Instant.parse("2026-11-09T10:00:00Z"), "email", true, "RESOLVED", "agent_action", false, null),
                session("c6", 0, "third", "u", Instant.parse("2026-11-09T10:00:00Z"), "agent-test", true, "RESOLVED", "agent_action", false,
                        null),
                // Not asked for, in an allowed origin: the agent filter must drop it.
                session("c7", 0, "unasked", "u", Instant.parse("2026-11-09T10:00:00Z"), "api", true, "RESOLVED", "agent_action", false, null),
                // Asked for, after the last day: the upper date bound must drop it.
                closed("c8", 0, Instant.parse("2026-11-14T00:30:00Z"), "FAILED", "structural"),
                // On the first and the last day: both bounds are inclusive.
                session("c9", 0, "other", "u", Instant.parse("2026-11-07T00:30:00Z"), "email", true, "RESOLVED", "agent_action", false, null),
                session("c10", 0, "other", "u", Instant.parse("2026-11-13T23:30:00Z"), "email", true, "RESOLVED", "agent_action", false, null)));
        Map<String, List<HealthOutcomeCount>> counts = store().countsForAgents(List.of("agent", "other", "third", "none"),
                LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13), List.of("api", "email", "schedule"));
        assertEquals(Set.of("agent", "other"), counts.keySet(), "an agent not asked for is absent");
        List<HealthOutcomeCount> agent = counts.get("agent");
        HealthOutcomeCount api = agent.stream().filter(c -> "api".equals(c.group())).findFirst().orElseThrow();
        assertEquals(2, api.sessions());
        assertEquals(8, api.turns());
        assertEquals("FAILED", api.outcome());
        assertTrue(api.engaged());
        assertNull(api.day());
        HealthOutcomeCount schedule = agent.stream().filter(c -> "schedule".equals(c.group())).findFirst().orElseThrow();
        assertNull(schedule.outcome());
        assertEquals(1, schedule.sessions());
        assertEquals("RESOLVED", counts.get("other").get(0).outcome());
        assertEquals("email", counts.get("other").get(0).group());
        assertEquals(1, counts.get("other").size());
        assertEquals(3, counts.get("other").get(0).sessions(), "the 7th, 9th and 13th: both bounds inclusive");
        assertTrue(store().countsForAgents(List.of(), LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13), List.of("api")).isEmpty());
        assertTrue(store().countsForAgents(List.of("agent"), LocalDate.of(2026, 11, 7), LocalDate.of(2026, 11, 13), List.of()).isEmpty());
    }

    @Test
    @DisplayName("GDPR: by user found newest first, counted and deleted; by conversation counted and deleted")
    default void gdpr() {
        upsert(List.of(session("c1", 0, "agent", "alice", T0, "api", true, "FAILED", "structural", false, null),
                session("c1", 9, "agent", "alice", T0.plusSeconds(90_000), "api", true, "FAILED", "structural", false, null),
                session("c2", 0, "agent", "bob", T0, "api", true, "FAILED", "structural", false, null)));
        assertEquals(List.of(9, 0), store().findByUserId("alice", 10).stream().map(HealthOutcome::sessionNo).toList());
        assertEquals(1, store().findByUserId("alice", 1).size());
        assertEquals(2, store().countByUserId("alice"));
        assertEquals(2, store().countByConversationId("c1"));
        assertEquals(2, store().deleteByUserId("alice"));
        assertTrue(store().findByUserId("alice", 10).isEmpty());
        assertEquals(0, store().countByUserId("alice"));
        assertEquals(0, store().countByConversationId("c1"));
        assertEquals(1, store().countByConversationId("c2"));
        assertEquals(1, store().deleteByConversationId("c2"));
        assertTrue(store().findByConversation("c2").isEmpty());
        assertEquals(0, store().countByConversationId("c2"));
    }

    @Test
    @DisplayName("retention deletes sessions that ended before the day; the orphan sweep reads recently evaluated conversations")
    default void retentionAndSweep() {
        upsert(List.of(closed("old", 0, Instant.parse("2026-08-01T10:00:00Z"), "FAILED", "structural"), closed("new", 0, T0, "FAILED",
                "structural")));
        List<String> evaluated = new ArrayList<>();
        store().forEachConversationEvaluatedSince(T0.minusSeconds(1), 10, evaluated::add);
        assertEquals(Set.of("old", "new"), Set.copyOf(evaluated));
        List<String> none = new ArrayList<>();
        store().forEachConversationEvaluatedSince(T0.plusSeconds(1), 10, none::add);
        assertTrue(none.isEmpty());
        assertEquals(1, store().deleteOlderThan(LocalDate.of(2026, 9, 1)));
        assertTrue(store().findByConversation("old").isEmpty());
        assertEquals(1, store().findByConversation("new").size());
    }

    @Test
    @DisplayName("the feed cursor is absent until set, then read back whole — every position, with and without its conversation, and a "
            + "replay that is no longer pending")
    default void feedCursor() {
        assertTrue(store().feedCursor().isEmpty());
        assertTrue(store().watermark().isEmpty());

        assertTrue(store().setFeedCursor(null, HealthFeedCursor.at(T0)));
        assertEquals(HealthFeedCursor.at(T0), store().feedCursor().orElseThrow());
        assertEquals(T0, store().watermark().orElseThrow());

        String longId = "c".repeat(200);
        HealthFeedCursor both = new HealthFeedCursor(T0.plusSeconds(5), longId, T0.minusSeconds(60), "r1");
        assertTrue(store().setFeedCursor(HealthFeedCursor.at(T0), both));
        assertEquals(both, store().feedCursor().orElseThrow());
        assertEquals(T0.plusSeconds(5), store().watermark().orElseThrow());

        HealthFeedCursor replayFromStart = new HealthFeedCursor(T0.plusSeconds(6), null, T0.minusSeconds(30), null);
        assertTrue(store().setFeedCursor(both, replayFromStart));
        assertEquals(replayFromStart, store().feedCursor().orElseThrow());

        HealthFeedCursor replayDone = new HealthFeedCursor(T0.plusSeconds(7), "a1", null, null);
        assertTrue(store().setFeedCursor(replayFromStart, replayDone));
        assertEquals(replayDone, store().feedCursor().orElseThrow());
    }

    @Test
    @DisplayName("findByRefs finds an agent's conversations carrying any of the references, newest start first (H5)")
    default void findByRefs() {
        HealthOutcome a = withRefs(closed("c1", 0, T0, "RESOLVED", "agent_action"), List.of("orderId=A-1"));
        HealthOutcome b = withRefs(closed("c2", 0, T0.plusSeconds(3_600), "RESOLVED", "agent_action"), List.of("orderId#ff", "ticketId=9"));
        HealthOutcome other = withRefs(session("c3", 0, "other", "user", T0, "api", true, "RESOLVED", "agent_action", false, null),
                List.of("orderId=A-1"));
        store().upsert(List.of(a, b, other, closed("c4", 0, T0, "RESOLVED", "agent_action")));
        assertEquals(List.of("orderId=A-1"), store().findByConversation("c1").get(0).refs(), "round-trips");
        assertTrue(store().findByConversation("c4").get(0).refs().isEmpty());
        assertEquals(List.of("c2", "c1"),
                store().findByRefs("agent", List.of("orderId=A-1", "orderId#ff"), null, 10).stream().map(HealthOutcome::conversationId).toList());
        assertEquals(List.of("c2"),
                store().findByRefs("agent", List.of("ticketId=9"), null, 10).stream().map(HealthOutcome::conversationId).toList());
        assertTrue(store().findByRefs("agent", List.of("orderId=nope"), null, 10).isEmpty());
        assertTrue(store().findByRefs("agent", List.of(), null, 10).isEmpty());
        // A re-evaluation without refs removes them.
        store().upsert(List.of(closed("c1", 0, T0, "RESOLVED", "agent_action")));
        assertTrue(store().findByRefs("agent", List.of("orderId=A-1"), null, 10).isEmpty());
    }

    @Test
    @DisplayName("findByRefs returns each conversation's earliest carrying session — the one that set it — whatever the cap, bounded by start")
    default void findByRefsKeepsTheSettingSession() {
        List<HealthOutcome> rows = new ArrayList<>();
        // c1 set the reference in session 0 and carried it into five later ones.
        for (int i = 0; i < 6; i++) {
            rows.add(withRefs(closed("c1", i * 10, T0.plusSeconds(i * 3_600L), "RESOLVED", "agent_action"), List.of("orderId=A-1")));
        }
        rows.add(withRefs(closed("c2", 0, T0.plusSeconds(1_800), "RESOLVED", "agent_action"), List.of("orderId=A-1")));
        store().upsert(rows);
        List<HealthOutcome> found = store().findByRefs("agent", List.of("orderId=A-1"), null, 2);
        assertEquals(List.of("c2:0", "c1:0"), found.stream().map(o -> o.conversationId() + ":" + o.sessionNo()).toList(),
                "one row per conversation, its first carrying session, newest start first");
        assertEquals(List.of("c2:0"), store().findByRefs("agent", List.of("orderId=A-1"), null, 1).stream()
                .map(o -> o.conversationId() + ":" + o.sessionNo()).toList(), "the cap counts conversations, newest first");
        assertEquals(List.of("c1:0"), store().findByRefs("agent", List.of("orderId=A-1"), T0.plusSeconds(60), 10).stream()
                .map(o -> o.conversationId() + ":" + o.sessionNo()).toList(), "c2 started after the bound");
        assertTrue(store().findByRefs("agent", List.of("orderId=A-1"), T0.minusSeconds(601), 10).isEmpty());
    }

    private static HealthOutcome withRefs(HealthOutcome o, List<String> refs) {
        return new HealthOutcome(o.conversationId(), o.sessionNo(), o.agentId(), o.agentVersion(), o.userId(), o.origin(), o.engaged(), o.startedAt(),
                o.endedAt(), o.turns(), o.costUsd(), o.failures(), o.outcome(), o.evidence(), o.provisional(), o.day(), o.dueAt(),
                o.firstOutputStep(),
                o.lastActions(), o.evaluatedAt(), refs);
    }

    @Test
    @DisplayName("the feed cursor is a compare-and-set: a pass that read an older cursor cannot set it back, nor a first cursor replace "
            + "one stored meanwhile")
    default void feedCursorIsCompareAndSet() {
        HealthFeedCursor first = new HealthFeedCursor(T0, "a", T0.minusSeconds(60), "r");
        assertTrue(store().setFeedCursor(null, first));
        assertFalse(store().setFeedCursor(null, HealthFeedCursor.at(T0.minusSeconds(600))), "a cursor is stored already");

        HealthFeedCursor moved = new HealthFeedCursor(T0.plusSeconds(60), "b", null, null);
        assertTrue(store().setFeedCursor(first, moved));
        // A pass that read `first`, outlived its claim and writes now.
        assertFalse(store().setFeedCursor(first, new HealthFeedCursor(T0.plusSeconds(10), "a2", T0, null)));
        assertEquals(moved, store().feedCursor().orElseThrow(), "the newer cursor stays");
        // Expected positions that differ in one field only.
        assertFalse(store().setFeedCursor(new HealthFeedCursor(T0.plusSeconds(60), "c", null, null), first));
        assertFalse(store().setFeedCursor(new HealthFeedCursor(T0.plusSeconds(60), "b", T0, null), first));
        assertEquals(moved, store().feedCursor().orElseThrow());
    }

    @Test
    @DisplayName("pending rating marks: one per conversation keeping the later time, read oldest first up to the limit, removed only while "
            + "not kept again later, and removed with their conversation")
    default void pendingMarks() {
        assertTrue(store().pendingMarks(10).isEmpty());
        store().savePendingMarks(Map.of());

        String longId = "c".repeat(200);
        store().savePendingMarks(Map.of("b", T0.plusSeconds(20), "a", T0.plusSeconds(10), longId, T0.plusSeconds(30)));
        // Another node keeps an older and a newer mark for the same conversations.
        store().savePendingMarks(Map.of("a", T0, "b", T0.plusSeconds(40)));

        Map<String, Instant> all = pendingTimes(10);
        assertEquals(List.of("a", longId, "b"), List.copyOf(all.keySet()), "oldest first");
        assertEquals(T0.plusSeconds(10), all.get("a"), "the later time is kept");
        assertEquals(T0.plusSeconds(40), all.get("b"));
        assertEquals(List.of("a"), List.copyOf(pendingTimes(1).keySet()));

        // Replayed as read, but "b" was kept again later meanwhile.
        List<IHealthOutcomeStore.PendingMark> read = store().pendingMarks(10);
        store().savePendingMarks(Map.of("b", T0.plusSeconds(50)));
        store().deletePendingMarks(read.stream().filter(m -> !m.conversationId().equals(longId)).toList());
        assertEquals(Map.of(longId, T0.plusSeconds(30), "b", T0.plusSeconds(50)), pendingTimes(10));
        store().deletePendingMarks(List.of());

        // A permanent conversation delete removes its pending mark, with or without
        // sessions.
        upsert(List.of(closed("b", 0, T0, "FAILED", "structural")));
        assertEquals(1, store().deleteByConversationId("b"));
        assertEquals(0, store().deleteByConversationId(longId));
        assertTrue(store().pendingMarks(10).isEmpty());
    }

    @Test
    @DisplayName("every save of a pending rating mark sets a new revision, even when an older clock leaves the time; a replay's delete "
            + "removes only the revision it read, and only while the time is not later than read")
    default void pendingMarkDeleteIsGuardedByTheRevision() {
        store().savePendingMarks(Map.of("a", T0.plusSeconds(10)));
        IHealthOutcomeStore.PendingMark first = store().pendingMarks(10).getFirst();
        assertNotNull(first.revision(), "a save sets a revision");

        // Another node keeps it again with a clock behind: the time stays, the revision
        // changes — the replay that read the first one must not remove it.
        store().savePendingMarks(Map.of("a", T0));
        IHealthOutcomeStore.PendingMark second = store().pendingMarks(10).getFirst();
        assertEquals(T0.plusSeconds(10), second.at(), "the later time is kept");
        assertNotEquals(first.revision(), second.revision(), "a save with an older clock still changes the revision");
        store().deletePendingMarks(List.of(first));
        assertEquals(List.of(second), store().pendingMarks(10), "kept again meanwhile: it stays");

        // The right revision, but a time earlier than stored (an older node raised the
        // time and left the revision): it stays as well.
        store().deletePendingMarks(List.of(new IHealthOutcomeStore.PendingMark("a", T0, second.revision())));
        assertEquals(List.of(second), store().pendingMarks(10));

        store().deletePendingMarks(List.of(second));
        assertTrue(store().pendingMarks(10).isEmpty(), "unchanged since read: removed");
    }

    @Test
    @DisplayName("the verification count of a permanent conversation delete counts its pending rating mark too, so a mark left behind fails "
            + "it")
    default void conversationCountIncludesThePendingMark() {
        upsert(List.of(closed("c1", 0, T0, "FAILED", "structural"), closed("c1", 1, T0, "FAILED", "structural")));
        store().savePendingMarks(Map.of("c1", T0, "c2", T0));
        assertEquals(3, store().countByConversationId("c1"), "two sessions and the mark");
        assertEquals(1, store().countByConversationId("c2"), "a mark without sessions");
        assertEquals(0, store().countByConversationId("c3"));
        store().deleteByConversationId("c1");
        store().deleteByConversationId("c2");
        assertEquals(0, store().countByConversationId("c1"));
        assertEquals(0, store().countByConversationId("c2"));
    }

    @Test
    @DisplayName("trimPendingMarks keeps the newest marks up to the bound — by time, then by conversation id — and removes the rest")
    default void pendingMarksAreTrimmed() {
        assertEquals(0, store().trimPendingMarks(10, null), "nothing to trim");
        Map<String, Instant> marks = new LinkedHashMap<>();
        for (int i = 0; i < 6; i++) {
            marks.put("c" + i, T0.plusSeconds(i));
        }
        // Two at the same, newest time: the larger id is the newer.
        marks.put("d1", T0.plusSeconds(10));
        marks.put("d2", T0.plusSeconds(10));
        store().savePendingMarks(marks);
        assertEquals(0, store().trimPendingMarks(8, null), "at the bound");

        assertEquals(5, store().trimPendingMarks(3, null));
        assertEquals(List.of("c5", "d1", "d2"), List.copyOf(pendingTimes(10).keySet()));
        assertEquals(1, store().trimPendingMarks(2, null));
        assertEquals(List.of("d1", "d2"), List.copyOf(pendingTimes(10).keySet()));
        assertEquals(1, store().trimPendingMarks(1, null));
        assertEquals(List.of("d2"), List.copyOf(pendingTimes(10).keySet()));
        assertEquals(1, store().trimPendingMarks(0, null));
        assertTrue(store().pendingMarks(10).isEmpty());
    }

    @Test
    @DisplayName("trimPendingMarks ranks by the stored time: a mark kept again with a later time is among the newest and stays; one kept "
            + "again with an older clock keeps its time and its rank")
    default void pendingMarksAreTrimmedByRank() {
        Map<String, Instant> marks = new LinkedHashMap<>();
        for (int i = 0; i < 5; i++) {
            marks.put("c" + i, T0.plusSeconds(i));
        }
        store().savePendingMarks(marks);
        // c0 kept again later: now the newest. c1 kept again with a clock behind: still
        // the oldest.
        store().savePendingMarks(Map.of("c0", T0.plusSeconds(100), "c1", T0));

        assertEquals(2, store().trimPendingMarks(3, null));
        assertEquals(List.of("c3", "c4", "c0"), List.copyOf(pendingTimes(10).keySet()));
    }

    @Test
    @DisplayName("trimPendingMarks with a budget already spent removes nothing; within a budget it trims as without one")
    default void pendingMarkTrimRespectsItsBudget() {
        Map<String, Instant> marks = new LinkedHashMap<>();
        for (int i = 0; i < 5; i++) {
            marks.put("c" + i, T0.plusSeconds(i));
        }
        store().savePendingMarks(marks);

        assertEquals(0, store().trimPendingMarks(2, Duration.ZERO));
        assertEquals(5, store().pendingMarks(10).size());
        assertEquals(3, store().trimPendingMarks(2, Duration.ofSeconds(30)));
        assertEquals(List.of("c3", "c4"), List.copyOf(pendingTimes(10).keySet()));
    }

    /** The pending marks, oldest first, as conversation id to time. */
    private Map<String, Instant> pendingTimes(int limit) {
        Map<String, Instant> times = new LinkedHashMap<>();
        store().pendingMarks(limit).forEach(mark -> times.put(mark.conversationId(), mark.at()));
        return times;
    }

    @Test
    @DisplayName("the orphan scan pages the distinct conversations in id order after a position, which is stored, read back and reset")
    default void orphanScan() {
        assertTrue(store().conversationsAfter(null, 10).isEmpty());
        String longId = "d".repeat(200);
        upsert(List.of(closed("c", 0, T0, "FAILED", "structural"), closed("c", 1, T0, "FAILED", "structural"),
                closed("a", 0, T0, "FAILED", "structural"), closed("b", 0, T0, "FAILED", "structural"),
                closed("b", 2, T0, "FAILED", "structural"), closed(longId, 0, T0, "FAILED", "structural")));

        assertEquals(List.of("a", "b"), store().conversationsAfter(null, 2));
        assertEquals(List.of("c", longId), store().conversationsAfter("b", 2));
        assertEquals(List.of(longId), store().conversationsAfter("c", 10));
        assertTrue(store().conversationsAfter(longId, 10).isEmpty());

        assertTrue(store().orphanScanPosition().isEmpty());
        assertTrue(store().advanceOrphanScanPosition(null, longId));
        assertEquals(longId, store().orphanScanPosition().orElseThrow());
        assertTrue(store().advanceOrphanScanPosition(longId, "b"));
        assertEquals("b", store().orphanScanPosition().orElseThrow());
        // The feed cursor shares the state table and is not touched.
        assertTrue(store().setFeedCursor(null, HealthFeedCursor.at(T0)));
        assertEquals("b", store().orphanScanPosition().orElseThrow());
        assertTrue(store().advanceOrphanScanPosition("b", null));
        assertTrue(store().orphanScanPosition().isEmpty());
        assertEquals(HealthFeedCursor.at(T0), store().feedCursor().orElseThrow());
    }

    @Test
    @DisplayName("the orphan scan position moves only from the position expected: a node that read an older one cannot set it back, start "
            + "it over or reset it")
    default void orphanScanPositionIsCompareAndSet() {
        assertTrue(store().advanceOrphanScanPosition(null, "m"));
        // A second node that read "no position" too: its first write loses.
        assertFalse(store().advanceOrphanScanPosition(null, "c"));
        assertEquals("m", store().orphanScanPosition().orElseThrow());

        // Both nodes read "m"; one advances to "t", the other's later write of "p"
        // loses.
        assertTrue(store().advanceOrphanScanPosition("m", "t"));
        assertFalse(store().advanceOrphanScanPosition("m", "p"));
        assertFalse(store().advanceOrphanScanPosition("m", null), "a stale end-of-scan reset loses too");
        assertEquals("t", store().orphanScanPosition().orElseThrow());

        assertFalse(store().advanceOrphanScanPosition("t", "t"), "nothing to move");
        assertTrue(store().advanceOrphanScanPosition("t", null));
        assertFalse(store().advanceOrphanScanPosition("t", null), "already reset");
        assertTrue(store().orphanScanPosition().isEmpty());
        assertTrue(store().advanceOrphanScanPosition(null, "a"), "a new scan starts from none stored");
        assertEquals("a", store().orphanScanPosition().orElseThrow());
    }
}
