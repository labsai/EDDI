/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthFailure;
import ai.labs.eddi.engine.health.model.HealthTurn;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@link IHealthTurnStore} contract, run against a real database by each
 * implementation's {@code *IT}. Each implementing class must hand out a store
 * over an empty collection/table per test.
 */
public interface HealthTurnStoreContract {

    /** A store over an empty collection/table. */
    IHealthTurnStore store();

    LocalDate DAY = LocalDate.of(2026, 11, 10);
    Instant T0 = Instant.parse("2026-11-10T10:00:00Z");

    static HealthTurn row(String conversation, int step, String exec, String agent, String user, LocalDate day, Instant at, Double cost,
                          boolean paused) {
        return new HealthTurn(conversation, step, exec, agent, 1, null, user, "api", day, at, at, cost, null, 10L, 5L, 15L, 100L, null, paused,
                List.of(new HealthFailure("TIMEOUT", "m", "retry")), false, 2, 1, 0, 0, true, true, paused, List.of("greet", "$weird"), false);
    }

    static HealthTurn row(String conversation, int step, String exec, Instant at, Double cost, boolean paused) {
        return row(conversation, step, exec, "agent", "user", LocalDate.ofInstant(at, ZoneOffset.UTC), at, cost, paused);
    }

    private HealthTurn only(String conversation) {
        List<HealthTurn> rows = store().findByConversation(conversation, 10);
        assertEquals(1, rows.size(), rows.toString());
        return rows.get(0);
    }

    @Test
    @DisplayName("upsert inserts, then replaces the same execution's row — no second row, no increment, every field round-trips")
    default void upsertReplaces() {
        HealthTurn first = row("c1", 1, "e1", T0, 0.10, true);
        store().upsert(first);
        assertEquals(first, only("c1"));

        HealthTurn finished = row("c1", 1, "e1", T0.plusSeconds(30), 0.25, false);
        store().upsert(finished);
        HealthTurn stored = only("c1");
        assertEquals(0.25, stored.costUsd(), "replaced, not added");
        assertFalse(stored.paused());
        assertEquals(List.of("greet", "$weird"), stored.actions());
    }

    @Test
    @DisplayName("a HITL pause on day D resumed on D+1 stays on D, with its first timestamp")
    default void dayIsFirstRecorded() {
        Instant paused = Instant.parse("2026-11-10T23:59:00Z");
        store().upsert(row("c1", 1, "e1", paused, 0.10, true));
        store().upsert(row("c1", 1, "e1", Instant.parse("2026-11-11T08:00:00Z"), 0.30, false));

        HealthTurn stored = only("c1");
        assertEquals(DAY, stored.day());
        assertEquals(paused, stored.timestamp());
        assertEquals(Instant.parse("2026-11-11T08:00:00Z"), stored.updatedAt());
        assertEquals(0.30, stored.costUsd());
    }

    @Test
    @DisplayName("a stale write (older updatedAt) does not overwrite a newer row")
    default void staleWriteIgnored() {
        store().upsert(row("c1", 1, "e1", T0.plusSeconds(60), 0.40, false));
        store().upsert(row("c1", 1, "e1", T0, 0.10, true));

        HealthTurn stored = only("c1");
        assertEquals(0.40, stored.costUsd());
        assertFalse(stored.paused());
    }

    @Test
    @DisplayName("concurrent first writes of one row: the newest write wins, whichever insert got there first")
    default void concurrentFirstWritesKeepNewest() throws Exception {
        int writers = 8;
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            for (int round = 0; round < 10; round++) {
                String conversation = "race-" + round;
                CountDownLatch start = new CountDownLatch(1);
                List<Future<?>> writes = new ArrayList<>();
                for (int w = 0; w < writers; w++) {
                    HealthTurn turn = row(conversation, 1, "e1", T0.plusSeconds(w), 0.01 * (w + 1), false);
                    writes.add(pool.submit(() -> {
                        start.await();
                        store().upsert(turn);
                        return null;
                    }));
                }
                start.countDown();
                for (Future<?> write : writes) {
                    write.get(30, TimeUnit.SECONDS);
                }
                HealthTurn stored = only(conversation);
                assertEquals(T0.plusSeconds(writers - 1), stored.updatedAt(), "round " + round);
                assertEquals(0.01 * writers, stored.costUsd(), 1e-9, "round " + round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    @DisplayName("insertIfAbsent never replaces an existing row")
    default void insertIfAbsent() {
        store().upsert(row("c1", 1, "e1", T0, 0.40, false));
        store().insertIfAbsent(row("c1", 1, "e1", T0.plusSeconds(60), 0.99, true));
        assertEquals(0.40, only("c1").costUsd());

        store().insertIfAbsent(row("c2", 1, "e2", T0, 0.05, false));
        assertEquals(0.05, only("c2").costUsd());
    }

    @Test
    @DisplayName("discard is sticky: a later replace keeps it, and a mark before the row arrives survives the row's insert")
    default void discardSticky() {
        store().upsert(row("c1", 1, "e1", T0, 0.10, false));
        assertEquals(1L, store().markDiscarded(row("c1", 1, "e2", T0.plusSeconds(5), 0.2, false), List.of("e1")));
        store().upsert(row("c1", 1, "e1", T0.plusSeconds(10), 0.10, false));
        assertTrue(only("c1").discarded());

        // The mark lands first (another node's queue held the row back).
        store().markDiscarded(row("c2", 2, "e9", T0, 0.2, false), List.of("late"));
        assertTrue(store().findByConversation("c2", 10).isEmpty(), "a marker is not a row");
        store().upsert(row("c2", 1, "late", T0, 0.10, false));
        HealthTurn late = only("c2");
        assertTrue(late.discarded());
        assertEquals(DAY, late.day());
        assertEquals(1, late.stepIndex());
    }

    @Test
    @DisplayName("a late write is found by the self-heal at the time of its write, not its capture; an on-time rewrite drops the stamp")
    default void lateWriteStamp() {
        Instant written = T0.plusSeconds(3_600);
        store().upsert(row("c1", 0, "a", "agent-late", "u", DAY, T0, 0.1, false), written);
        store().insertIfAbsent(row("c4", 0, "e", "agent-unsettled", "u", DAY, T0, 0.1, false), written);
        store().upsert(row("c2", 0, "b", "agent-undo", "u", DAY.minusDays(1), T0.minusSeconds(86_400), 0.1, false));
        store().markDiscarded(row("c2", 1, "c", "agent-undo", "u", DAY, T0, 0.1, false), List.of("b"), written);
        store().upsert(row("c3", 0, "d", "agent-on-time", "u", DAY, T0, 0.1, false));

        Set<String> pairs = new HashSet<>();
        store().forEachAgentDayUpdatedSince(written, written.plusSeconds(1), 10, (agent, day) -> pairs.add(agent + "|" + day));
        assertEquals(Set.of("agent-late|" + DAY, "agent-unsettled|" + DAY, "agent-undo|" + DAY.minusDays(1)), pairs);

        store().upsert(row("c1", 0, "a", "agent-late", "u", DAY, T0.plusSeconds(10), 0.2, false));
        pairs.clear();
        store().forEachAgentDayUpdatedSince(written, written.plusSeconds(1), 10, (agent, day) -> pairs.add(agent + "|" + day));
        assertEquals(Set.of("agent-unsettled|" + DAY, "agent-undo|" + DAY.minusDays(1)), pairs);
    }

    @Test
    @DisplayName("streaming by agent and day returns that day's rows only, without markers")
    default void streamsAgentDay() {
        store().upsert(row("c1", 0, "a", "agent-1", "u", DAY, T0, 0.1, false));
        store().upsert(row("c1", 1, "b", "agent-1", "u", DAY, T0.plusSeconds(1), 0.1, false));
        store().upsert(row("c2", 0, "c", "agent-1", "u", DAY.minusDays(1), T0.minusSeconds(86_400), 0.1, false));
        store().upsert(row("c3", 0, "d", "agent-2", "u", DAY, T0, 0.1, false));
        store().markDiscarded(row("c1", 2, "x", "agent-1", "u", DAY, T0, 0.1, false), List.of("ghost"));

        List<HealthTurn> streamed = new ArrayList<>();
        store().forEachByAgentAndDay("agent-1", DAY, streamed::add);

        assertEquals(2, streamed.size(), streamed.toString());
        assertEquals(3, store().findByAgentAndDayRange("agent-1", DAY.minusDays(1), DAY, 10).size());
        assertEquals(DAY.minusDays(1), store().findByAgentAndDayRange("agent-1", DAY.minusDays(1), DAY, 10).get(0).day());
    }

    @Test
    @DisplayName("deletes: by user (markers included), by conversation, and by day for retention")
    default void deletes() {
        store().upsert(row("c1", 0, "a", "agent", "alice", DAY, T0, 0.1, false));
        store().upsert(row("c2", 0, "b", "agent", "bob", DAY, T0, 0.1, false));
        store().upsert(row("c3", 0, "c", "agent", "bob", DAY.minusDays(100), T0.minusSeconds(100L * 86_400), 0.1, false));
        store().markDiscarded(row("c1", 1, "d", "agent", "alice", DAY, T0, 0.1, false), List.of("gone"));

        assertEquals(2L, store().deleteByUserId("alice"), "the row and the marker");
        assertTrue(store().findByUserId("alice", 10).isEmpty());

        assertEquals(1L, store().deleteOlderThan(DAY.minusDays(90)));
        assertEquals(1, store().findByUserId("bob", 10).size());

        assertEquals(1L, store().deleteByConversationId("c2"));
        assertTrue(store().findByUserId("bob", 10).isEmpty());
    }

    @Test
    @DisplayName("erasure guard: one row or marker deleted by key, idempotently; counts include markers")
    default void deleteRowAndCounts() {
        store().upsert(row("c1", 0, "a", "agent", "alice", DAY, T0, 0.1, false));
        store().upsert(row("c1", 1, "b", "agent", "alice", DAY, T0.plusSeconds(1), 0.1, false));
        store().upsert(row("c2", 0, "c", "agent", "bob", DAY, T0, 0.1, false));
        store().markDiscarded(row("c1", 2, "d", "agent", "alice", DAY, T0.plusSeconds(2), 0.1, false), List.of("gone"));

        assertEquals(3L, store().countByUserId("alice"), "two rows and the marker");
        assertEquals(3L, store().countByConversationId("c1"));
        assertEquals(1L, store().countByConversationId("c2"));

        assertEquals(1L, store().deleteRow("c1", "a"));
        assertEquals(0L, store().deleteRow("c1", "a"), "a row already gone is a success");
        assertEquals(1L, store().deleteRow("c1", "gone"), "a marker is a row too");
        assertEquals(1L, store().countByUserId("alice"));
        assertEquals(1L, store().countByConversationId("c1"));
        assertEquals(1L, store().countByUserId("bob"), "another conversation's rows are untouched");
        assertEquals(0L, store().countByUserId("nobody"));
    }

    @Test
    @DisplayName("retention also removes markers whose row never arrived")
    default void retentionTakesOldMarkers() {
        store().markDiscarded(row("c1", 1, "x", "agent", "u", DAY, DAY.minusDays(200).atStartOfDay(ZoneOffset.UTC).toInstant(), 0.1, false),
                List.of("orphan"));
        assertEquals(1L, store().deleteOlderThan(DAY.minusDays(90)));
    }

    @Test
    @DisplayName("a user's rows come newest first and respect the limit")
    default void findByUser() {
        store().upsert(row("c1", 0, "a", "agent", "u", DAY, T0, 0.1, false));
        store().upsert(row("c1", 1, "b", "agent", "u", DAY, T0.plusSeconds(60), 0.1, false));
        List<HealthTurn> rows = store().findByUserId("u", 1);
        assertEquals(1, rows.size());
        assertEquals("b", rows.get(0).executionId());
    }

    @Test
    @DisplayName("the orphan sweep reads each conversation written since the instant once — rows and markers — and respects the limit")
    default void conversationsUpdatedSince() {
        Instant since = T0.minusSeconds(3_600);
        store().upsert(row("recent", 0, "a", T0, 0.1, false));
        store().upsert(row("recent", 1, "b", T0.plusSeconds(1), 0.1, false));
        store().upsert(row("old", 0, "c", since.minusSeconds(1), 0.1, false));
        store().upsert(row("edge", 0, "d", since, 0.1, false));
        // A marker whose row never arrived, written after the instant.
        store().markDiscarded(row("marked", 1, "e", T0, 0.1, false), List.of("ghost"));
        // An old row re-written after the instant counts by its new updatedAt.
        store().upsert(row("resumed", 0, "f", since.minusSeconds(86_400), 0.1, true));
        store().upsert(row("resumed", 0, "f", T0, 0.2, false));

        List<String> ids = new ArrayList<>();
        store().forEachConversationUpdatedSince(since, 100, ids::add);
        assertEquals(Set.of("recent", "edge", "marked", "resumed"), new HashSet<>(ids));
        assertEquals(4, ids.size(), "distinct: " + ids);

        List<String> limited = new ArrayList<>();
        store().forEachConversationUpdatedSince(since, 2, limited::add);
        assertEquals(2, limited.size(), limited.toString());

        List<String> none = new ArrayList<>();
        store().forEachConversationUpdatedSince(T0.plusSeconds(3_600), 100, none::add);
        assertTrue(none.isEmpty(), none.toString());
    }

    @Test
    @DisplayName("H3: a self-reported outcome round-trips; rows of a step range come oldest first, the first ones when capped, markers excluded")
    default void rowsFromStep() {
        HealthTurn reported = row("c1", 2, "e2", T0.plusSeconds(20), 0.1, false);
        reported = new HealthTurn(reported.conversationId(), reported.stepIndex(), reported.executionId(), reported.agentId(),
                reported.agentVersion(), reported.previousAgentVersion(), reported.userId(), reported.origin(), reported.day(),
                reported.timestamp(), reported.updatedAt(), reported.costUsd(), reported.discardedCostUsd(), reported.inputTokens(),
                reported.outputTokens(), reported.totalTokens(), reported.durationMs(), reported.errorKind(), reported.paused(),
                reported.failures(), reported.fallbackServed(), reported.toolCalls(), reported.toolFailures(), reported.toolRefusals(),
                reported.guardrailTrips(), reported.userInput(), reported.agentOutput(), reported.lastOutputWasQuestion(), reported.actions(),
                false, "RESOLVED");
        store().upsert(row("c1", 0, "e0", T0, 0.1, false));
        store().upsert(row("c1", 1, "e1", T0.plusSeconds(10), 0.1, false));
        store().upsert(reported);
        store().upsert(row("c1", 3, "e3", T0.plusSeconds(30), 0.1, false));
        store().markDiscarded(row("c1", 4, "e4", T0.plusSeconds(40), 0.1, false), List.of("ghost"));

        List<HealthTurn> fromOne = store().findByConversationSteps("c1", 1, null, 10);
        assertEquals(List.of(1, 2, 3), fromOne.stream().map(HealthTurn::stepIndex).toList());
        assertEquals("RESOLVED", fromOne.get(1).selfReportedOutcome());
        assertEquals(null, fromOne.get(0).selfReportedOutcome());
        assertEquals(List.of(0, 1), store().findByConversationSteps("c1", 0, null, 2).stream().map(HealthTurn::stepIndex).toList(),
                "capped: the first rows, oldest first");
        assertEquals(List.of(1, 2), store().findByConversationSteps("c1", 1, 3, 10).stream().map(HealthTurn::stepIndex).toList(),
                "the end step is exclusive");
    }

    @Test
    @DisplayName("H3: conversationsUpdatedBetween orders conversations by their newest write in the range and respects the limit")
    default void conversationsUpdatedBetween() {
        store().upsert(row("a", 0, "a0", T0, 0.1, false));
        store().upsert(row("a", 1, "a1", T0.plusSeconds(30), 0.1, false));
        store().upsert(row("b", 0, "b0", T0.plusSeconds(10), 0.1, false));
        store().upsert(row("c", 0, "c0", T0.plusSeconds(20), 0.1, false));
        store().upsert(row("late", 0, "l0", T0.plusSeconds(100), 0.1, false));
        store().markDiscarded(row("m", 1, "m1", T0.plusSeconds(5), 0.1, false), List.of("ghost"));

        var page = store().conversationsUpdatedBetween(T0, null, T0.plusSeconds(60), 10);
        assertEquals(List.of("b", "c", "a"), page.stream().map(a -> a.conversationId()).toList(), "markers have no rows to judge");
        assertEquals(T0.plusSeconds(30), page.get(2).lastUpdatedAt());
        assertEquals(List.of("b", "c"), store().conversationsUpdatedBetween(T0, null, T0.plusSeconds(60), 2).stream().map(a -> a.conversationId())
                .toList());
        assertEquals(List.of("c", "a"), store().conversationsUpdatedBetween(T0.plusSeconds(20), null, T0.plusSeconds(60), 10).stream()
                .map(a -> a.conversationId()).toList(), "the since bound is inclusive");
    }

    @Test
    @DisplayName("business references round-trip and are replaced with the row (H5)")
    default void refsRoundTrip() {
        HealthTurn first = row("c1", 1, "e1", T0, 0.10, false).withRefs(List.of("orderId=A-1", "ticketId#ab12"));
        store().upsert(first);
        assertEquals(List.of("orderId=A-1", "ticketId#ab12"), only("c1").refs());
        store().upsert(row("c1", 1, "e1", T0.plusSeconds(5), 0.10, false));
        assertTrue(only("c1").refs().isEmpty(), "replaced by the newer capture");
    }

    @Test
    @DisplayName("a row written late is fed by when it was written, after the cursor passed its capture time")
    default void conversationsUpdatedBetweenFindsLateWrites() {
        Instant written = T0.plusSeconds(3_600);
        store().upsert(row("late", 0, "l0", T0, 0.1, false), written);
        store().upsert(row("on-time", 0, "o0", written.plusSeconds(10), 0.1, false));

        var page = store().conversationsUpdatedBetween(written.minusSeconds(60), null, written.plusSeconds(60), 10);
        assertEquals(List.of("late", "on-time"), page.stream().map(a -> a.conversationId()).toList());
        assertEquals(written, page.get(0).lastUpdatedAt(), "ordered by the write, not the capture");
        assertEquals(List.of(), store().conversationsUpdatedBetween(T0, null, T0.plusSeconds(60), 10), "not twice: no longer by its capture time");
        assertEquals(List.of("on-time"), store().conversationsUpdatedBetween(written, "late", written.plusSeconds(60), 10).stream()
                .map(a -> a.conversationId()).toList(), "the page continues after it");
    }

    @Test
    @DisplayName("H3: a full page of conversations sharing one newest write continues after the (time, conversation) pair — no repeat, no gap")
    default void conversationsUpdatedBetweenSameInstant() {
        for (String c : List.of("d", "a", "c", "b", "e")) {
            store().upsert(row(c, 0, c + "0", T0.plusSeconds(10), 0.1, false));
        }
        store().upsert(row("f", 0, "f0", T0.plusSeconds(20), 0.1, false));
        Instant until = T0.plusSeconds(60);

        var first = store().conversationsUpdatedBetween(T0, null, until, 2);
        assertEquals(List.of("a", "b"), first.stream().map(a -> a.conversationId()).toList());
        var second = store().conversationsUpdatedBetween(first.get(1).lastUpdatedAt(), "b", until, 2);
        assertEquals(List.of("c", "d"), second.stream().map(a -> a.conversationId()).toList(), "after b at the same instant");
        var third = store().conversationsUpdatedBetween(second.get(1).lastUpdatedAt(), "d", until, 2);
        assertEquals(List.of("e", "f"), third.stream().map(a -> a.conversationId()).toList(), "then the later instant");
        assertEquals(List.of(), store().conversationsUpdatedBetween(T0.plusSeconds(20), "f", until, 2));
    }
}
