/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.health.HealthConfigPolicy.Resolved;
import ai.labs.eddi.engine.health.model.ConversationActivity;
import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthTurn;
import ai.labs.eddi.engine.ratings.ConversationRatingSaved;
import ai.labs.eddi.engine.ratings.ConversationRatingWithdrawn;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthOutcomeEvaluator — the feed, due sessions, ranges, the erasure guard and ratings")
class HealthOutcomeEvaluatorTest {

    private static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");
    private static final int LIMIT = HealthOutcomeEvaluator.MAX_RANGE_TURNS + 1;

    private IHealthTurnStore turns;
    private IHealthOutcomeStore outcomes;
    private HealthConfigPolicy policy;
    private IConversationRatingStore ratings;
    private InMemoryErasureTombstoneStore tombstones;
    private ErasureGuard fence;
    private SimpleMeterRegistry registry;
    private HealthOutcomeEvaluator evaluator;
    /** What the store holds as the feed cursor. */
    private HealthFeedCursor cursor;
    /** Every cursor stored, in order. */
    private List<HealthFeedCursor> cursors;

    @BeforeEach
    void setUp() {
        turns = mock(IHealthTurnStore.class);
        outcomes = mock(IHealthOutcomeStore.class);
        policy = mock(HealthConfigPolicy.class);
        ratings = mock(IConversationRatingStore.class);
        tombstones = new InMemoryErasureTombstoneStore();
        fence = new ErasureGuard(tombstones, List.of(), new ErasureMetrics(new SimpleMeterRegistry()), Duration.ofDays(400), Duration.ofSeconds(1),
                Duration.ofMinutes(5), Clock.fixed(NOW, ZoneOffset.UTC));
        registry = new SimpleMeterRegistry();
        when(policy.require(anyString(), any())).thenReturn(Resolved.DEFAULTS);
        when(policy.windowOf(anyString(), any())).thenReturn(Duration.ofHours(24));
        when(outcomes.watermark()).thenReturn(Optional.empty());
        // The feed cursor round-trips as a store would keep it.
        cursor = null;
        cursors = new ArrayList<>();
        when(outcomes.feedCursor()).thenAnswer(inv -> Optional.ofNullable(cursor));
        doAnswer(inv -> {
            cursor = inv.getArgument(1);
            cursors.add(cursor);
            return true;
        }).when(outcomes).setFeedCursor(any(), any());
        evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                Clock.fixed(NOW, ZoneOffset.UTC));
    }

    static HealthTurn turn(String conversation, int step, Instant at, boolean input, boolean question, String user) {
        return turn(conversation, step, at, input, question, user, 1);
    }

    static HealthTurn turn(String conversation, int step, Instant at, boolean input, boolean question, String user, int version) {
        return new HealthTurn(conversation, step, "e" + step, "agent", version, null, user, "api", LocalDate.ofInstant(at, ZoneOffset.UTC), at, at,
                0.01, null, null, null, null, 100L, null, false, List.of(), false, 0, 0, 0, 0, input, true, question, List.of("act"), false);
    }

    static HealthTurn discarded(String conversation, int step, Instant at) {
        return turn(conversation, step, at, true, false, "user").asDiscarded();
    }

    /** A greeting and an answered question, two days ago: closed, silence. */
    static List<HealthTurn> closedConversation(String conversation) {
        Instant at = NOW.minus(Duration.ofDays(2));
        return List.of(turn(conversation, 0, at, false, false, "user"), turn(conversation, 1, at.plusSeconds(60), true, false, "user"));
    }

    static HealthOutcome stored(String conversation, int sessionNo, Instant startedAt) {
        return new HealthOutcome(conversation, sessionNo, "agent", 1, "user", "api", true, startedAt, startedAt.plusSeconds(600), 1, 0.01, 0,
                "ASSUMED_RESOLVED", "silence", false, LocalDate.ofInstant(startedAt, ZoneOffset.UTC), null, 0, List.of(), startedAt);
    }

    @SuppressWarnings("unchecked")
    private List<HealthOutcome> upserted() {
        ArgumentCaptor<Collection<HealthOutcome>> rows = ArgumentCaptor.forClass(Collection.class);
        verify(outcomes, atLeastOnce()).upsert(rows.capture(), any());
        List<HealthOutcome> all = new ArrayList<>();
        rows.getAllValues().forEach(all::addAll);
        return all;
    }

    @SuppressWarnings("unchecked")
    private Set<Integer> deleted() {
        ArgumentCaptor<Collection<Integer>> keys = ArgumentCaptor.forClass(Collection.class);
        verify(outcomes, atLeastOnce()).deleteObservedSessions(eq("c1"), keys.capture(), any());
        Set<Integer> all = new HashSet<>();
        keys.getAllValues().forEach(all::addAll);
        return all;
    }

    /** A clock the test moves. */
    static final class MovableClock extends Clock {
        volatile Instant now = NOW;

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Nested
    @DisplayName("the feed")
    class Feed {

        @Test
        @DisplayName("the first pass reads the feed from the retention on, one window per query, judges each conversation and moves the "
                + "watermark to a minute ago")
        void firstPassBackfills() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt()))
                    .thenReturn(List.of(new ConversationActivity("c1", NOW.minus(Duration.ofDays(2)))));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));

            HealthOutcomeEvaluator.Result result = evaluator.run(NOW.plusSeconds(60));

            Instant oldest = NOW.minus(Duration.ofDays(90));
            verify(turns).conversationsUpdatedBetween(oldest, null, oldest.plus(HealthOutcomeEvaluator.BACKFILL_WINDOW),
                    HealthOutcomeEvaluator.FEED_PAGE);
            HealthOutcome s = upserted().get(0);
            assertEquals(HealthOutcomes.ASSUMED_RESOLVED, s.outcome());
            assertEquals(HealthOutcomes.EVIDENCE_SILENCE, s.evidence());
            assertTrue(s.engaged());
            assertEquals(NOW, s.evaluatedAt(), "the evaluation's start: a losing write makes the session due from it");
            assertEquals(HealthFeedCursor.at(NOW.minus(HealthOutcomeEvaluator.GRACE)), cursor);
            assertEquals(1, result.conversations());
            assertEquals(1, result.sessions());
            assertEquals(1.0, registry.get(HealthMetrics.OUTCOME_SESSIONS).counter().count());
        }

        @Test
        @DisplayName("a feed far behind reads one backfill window per query, window after window within the pass, and the replay no "
                + "further than the watermark — never everything up to now in one query")
        void backfillIsReadWindowByWindow() {
            Instant watermark = NOW.minus(Duration.ofDays(10));
            cursor = HealthFeedCursor.at(watermark);
            Instant until = NOW.minus(HealthOutcomeEvaluator.GRACE);
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());

            evaluator.run(NOW.plusSeconds(60));

            verify(turns).conversationsUpdatedBetween(watermark.minus(Duration.ofMinutes(15)), null, watermark.plusMillis(1),
                    HealthOutcomeEvaluator.FEED_PAGE);
            Instant window = watermark;
            for (int i = 0; i < 10; i++) {
                Instant to = window.plus(HealthOutcomeEvaluator.BACKFILL_WINDOW);
                verify(turns).conversationsUpdatedBetween(window, null, to.isBefore(until) ? to : until, HealthOutcomeEvaluator.FEED_PAGE);
                window = to;
            }
            verify(turns, never()).conversationsUpdatedBetween(eq(watermark), isNull(), eq(until), anyInt());
            assertEquals(HealthFeedCursor.at(until), cursor, "an empty history is crossed in one pass");
        }

        @Test
        @DisplayName("the cursor is written only over the one the pass read — none on the first pass — and a pass that lost the "
                + "compare-and-set leaves the newer cursor and does not fail")
        void cursorIsCompareAndSet() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());

            evaluator.run(NOW.plusSeconds(60));
            HealthFeedCursor first = HealthFeedCursor.at(NOW.minus(HealthOutcomeEvaluator.GRACE));
            verify(outcomes).setFeedCursor(isNull(), eq(first));

            // Another pass moves the cursor while this one runs.
            doReturn(false).when(outcomes).setFeedCursor(any(), any());
            HealthOutcomeEvaluator.Result result = evaluator.run(NOW.plusSeconds(60));
            verify(outcomes, atLeastOnce()).setFeedCursor(eq(first), any());
            assertEquals(0, result.failed());
        }

        @Test
        @DisplayName("M2: every pass re-reads the overlap behind the watermark, so a row that reached the store late is judged")
        void overlapCatchesLateRows() {
            Instant watermark = NOW.minus(Duration.ofMinutes(10));
            cursor = HealthFeedCursor.at(watermark);
            // Captured before the watermark, written after it moved past.
            Instant lateCapture = watermark.minus(Duration.ofMinutes(5));
            when(turns.conversationsUpdatedBetween(eq(watermark.minus(Duration.ofMinutes(15))), isNull(), any(), anyInt()))
                    .thenReturn(List.of(new ConversationActivity("c1", lateCapture)));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));

            evaluator.run(NOW.plusSeconds(60));

            assertEquals(1, upserted().size());
            assertEquals(HealthFeedCursor.at(NOW.minus(HealthOutcomeEvaluator.GRACE)), cursor);
        }

        @Test
        @DisplayName("M2: the watermark never moves back past what was stored")
        void watermarkMonotonic() {
            cursor = HealthFeedCursor.at(NOW.minus(Duration.ofMinutes(2)));
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());
            evaluator.run(NOW.plusSeconds(60));
            assertEquals(HealthFeedCursor.at(NOW.minus(HealthOutcomeEvaluator.GRACE)), cursor);
        }

        @Test
        @DisplayName("M2: a failed evaluation sets the replay back to its capture, so the next pass retries it")
        void failureIsReplayed() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of(
                    new ConversationActivity("bad", NOW.minusSeconds(300)), new ConversationActivity("c1", NOW.minusSeconds(120))));
            when(outcomes.findByConversation("bad")).thenThrow(new HealthStoreException("down", null));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));

            HealthOutcomeEvaluator.Result result = evaluator.run(NOW.plusSeconds(60));

            assertEquals(1, result.failed());
            assertEquals(new HealthFeedCursor(NOW.minus(HealthOutcomeEvaluator.GRACE), null, NOW.minusSeconds(300), null), cursor);
            evaluator.run(NOW.plusSeconds(60));
            verify(outcomes, times(2)).findByConversation("bad");
        }

        @Test
        @DisplayName("M2: a failure is retried for the retry limit from its first failure, however old its capture — then it is given up")
        void failureRetriedFromFirstFailure() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            // A turn of the backfill, captured two days ago.
            Instant captured = NOW.minus(Duration.ofDays(2));
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of(new ConversationActivity("bad", captured)));
            when(outcomes.findByConversation("bad")).thenThrow(new HealthStoreException("down", null));

            evaluator.run(NOW.plusSeconds(60));
            // The forward feed is kept within one overlap of the retry.
            assertEquals(new HealthFeedCursor(captured.plus(Duration.ofMinutes(15)), null, captured, null), cursor);

            clock.now = NOW.plus(HealthOutcomeEvaluator.MAX_RETRY);
            evaluator.run(clock.now.plusSeconds(60));
            verify(outcomes, times(2)).findByConversation("bad");
            assertEquals(HealthFeedCursor.at(clock.now.minus(HealthOutcomeEvaluator.GRACE)), cursor);

            // Given up: a later re-read does not start the limit again.
            cursor = HealthFeedCursor.at(captured);
            evaluator.run(clock.now.plusSeconds(60));
            assertEquals(HealthFeedCursor.at(clock.now.minus(HealthOutcomeEvaluator.GRACE)), cursor);
        }

        @Test
        @DisplayName("M2: re-reading the overlap takes at most half of the pass, so a busy overlap cannot keep the feed from moving past the "
                + "watermark — and the replay resumes next pass where it stopped")
        void overlapCannotStallTheFeed() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant watermark = NOW.minus(Duration.ofMinutes(10));
            cursor = HealthFeedCursor.at(watermark);
            ConversationActivity beyond = new ConversationActivity("n1", watermark.plusSeconds(60));
            when(turns.conversationsUpdatedBetween(eq(watermark.minus(Duration.ofMinutes(15))), isNull(), any(), anyInt())).thenReturn(List
                    .of(new ConversationActivity("o1", watermark.minusSeconds(120)), new ConversationActivity("o2", watermark.minusSeconds(60)),
                            beyond));
            when(turns.conversationsUpdatedBetween(eq(watermark), isNull(), any(), anyInt())).thenReturn(List.of(beyond));
            // The overlap is slow: o1 takes past half of the pass, o2 would take the rest.
            when(outcomes.findByConversation("o1")).thenAnswer(inv -> {
                clock.now = NOW.plusSeconds(40);
                return List.of();
            });
            when(outcomes.findByConversation("o2")).thenAnswer(inv -> {
                clock.now = NOW.plusSeconds(70);
                return List.of();
            });
            when(turns.findByConversationSteps(anyString(), anyInt(), any(), anyInt())).thenReturn(List.of());

            evaluator.run(NOW.plusSeconds(60));

            verify(outcomes, never()).findByConversation("o2");
            verify(outcomes).findByConversation("n1");
            assertEquals(new HealthFeedCursor(NOW.minus(HealthOutcomeEvaluator.GRACE), null, watermark.minusSeconds(120), "o1"), cursor);
        }

        @Test
        @DisplayName("a full page continues after its last conversation's (newest capture, id) pair — no gap, no repeat")
        void pagesWithoutGap() {
            Instant watermark = NOW.minus(Duration.ofHours(1));
            Instant since = watermark.minus(Duration.ofMinutes(15));
            cursor = HealthFeedCursor.at(watermark);
            List<ConversationActivity> full = new ArrayList<>();
            for (int i = 0; i < HealthOutcomeEvaluator.FEED_PAGE; i++) {
                full.add(new ConversationActivity("c" + i, since.plusSeconds(i)));
            }
            Instant last = since.plusSeconds(HealthOutcomeEvaluator.FEED_PAGE - 1L);
            when(turns.conversationsUpdatedBetween(eq(since), isNull(), any(), anyInt())).thenReturn(full);
            String lastId = "c" + (HealthOutcomeEvaluator.FEED_PAGE - 1);
            when(turns.conversationsUpdatedBetween(eq(last), eq(lastId), any(), anyInt())).thenReturn(List.of());
            when(turns.findByConversationSteps(anyString(), anyInt(), any(), anyInt())).thenReturn(List.of());

            evaluator.run(NOW.plusSeconds(60));

            verify(turns).conversationsUpdatedBetween(eq(last), eq(lastId), any(), anyInt());
            assertEquals(HealthFeedCursor.at(NOW.minus(HealthOutcomeEvaluator.GRACE)), cursor);
        }

        @Test
        @DisplayName("a pass that runs out of time resumes right after the last conversation it read")
        void stopsAtTheDeadline() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(
                    List.of(new ConversationActivity("c1", NOW.minusSeconds(600)), new ConversationActivity("c2", NOW.minusSeconds(500))));
            when(outcomes.findByConversation("c1")).thenAnswer(inv -> {
                clock.now = NOW.plusSeconds(120);
                return List.of();
            });
            when(turns.findByConversationSteps(anyString(), anyInt(), any(), anyInt())).thenReturn(List.of());

            evaluator.run(NOW.plusSeconds(60));

            assertEquals(new HealthFeedCursor(NOW.minusSeconds(600), "c1", null, null), cursor);
            verify(outcomes, never()).findByConversation("c2");
        }

        @Test
        @DisplayName("a pass whose time is already up reads nothing and leaves the cursor")
        void nothingPastTheDeadline() {
            HealthOutcomeEvaluator.Result result = evaluator.run(NOW);
            verify(turns, never()).conversationsUpdatedBetween(any(), any(), any(), anyInt());
            verify(outcomes, never()).setFeedCursor(any(), any());
            assertTrue(result.isEmpty());
        }

        /**
         * The feed as the turn store serves it, over {@code feed}: [since, until),
         * strictly after (since, after), by capture then id, at most a page. Records
         * each conversation evaluated; the ones in {@code failing} fail.
         */
        private void fakeFeed(List<ConversationActivity> feed, List<String> evaluated, Set<String> failing) {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenAnswer(inv -> {
                Instant since = inv.getArgument(0);
                String after = inv.getArgument(1);
                Instant until = inv.getArgument(2);
                int limit = inv.getArgument(3);
                return feed.stream().filter(a -> !a.lastUpdatedAt().isBefore(since) && a.lastUpdatedAt().isBefore(until))
                        .filter(a -> after == null || a.lastUpdatedAt().isAfter(since) || a.conversationId().compareTo(after) > 0)
                        .sorted(Comparator.comparing(ConversationActivity::lastUpdatedAt).thenComparing(ConversationActivity::conversationId))
                        .limit(limit).toList();
            });
            when(outcomes.findByConversation(anyString())).thenAnswer(inv -> {
                String id = inv.getArgument(0);
                evaluated.add(id);
                if (failing.contains(id)) {
                    throw new HealthStoreException("down", null);
                }
                return List.of();
            });
            when(turns.findByConversationSteps(anyString(), anyInt(), any(), anyInt())).thenReturn(List.of());
        }

        @Test
        @DisplayName("more than a pass of conversations sharing one capture time are all judged, pass after pass — the cursor keeps the "
                + "conversation, not just the time")
        void sharedCaptureTimeAcrossPasses() {
            Instant shared = NOW.minus(Duration.ofMinutes(30));
            List<ConversationActivity> feed = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                feed.add(new ConversationActivity("g" + i, shared));
            }
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of());
            evaluator.feedPage(2);
            evaluator.maxConversations(2);

            for (int pass = 0; pass < 5 && !Set.copyOf(evaluated).containsAll(List.of("g0", "g1", "g2", "g3", "g4")); pass++) {
                evaluator.run(NOW.plusSeconds(60));
            }

            assertEquals(Set.of("g0", "g1", "g2", "g3", "g4"), Set.copyOf(evaluated));
        }

        @Test
        @DisplayName("an overlap whose share is used up resumes next pass where it stopped, so a late row behind the watermark is judged even "
                + "after the forward feed moved on by more than the overlap")
        void exhaustedOverlapResumes() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            evaluator.maxConversations(4);
            Instant watermark = NOW.minus(Duration.ofMinutes(10));
            cursor = HealthFeedCursor.at(watermark);
            List<ConversationActivity> feed = new ArrayList<>();
            for (int i = 1; i <= 4; i++) {
                feed.add(new ConversationActivity("o" + i, NOW.minus(Duration.ofMinutes(15)).plusSeconds(i)));
            }
            // Far ahead: the forward feed reaches it in the next pass.
            feed.add(new ConversationActivity("n1", NOW.plus(Duration.ofMinutes(20))));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of());

            evaluator.run(NOW.plusSeconds(60));
            assertEquals(List.of("o1", "o2"), evaluated, "half of the pass's conversations for the overlap");
            assertEquals(NOW.minus(Duration.ofMinutes(15)).plusSeconds(2), cursor.replayAt());

            // Captured behind the watermark, written only now.
            feed.add(new ConversationActivity("late", NOW.minus(Duration.ofMinutes(1)).minusSeconds(30)));
            clock.now = NOW.plus(Duration.ofMinutes(30));
            evaluator.run(clock.now.plusSeconds(60));
            assertTrue(evaluated.contains("n1"), "the forward feed moved on past the overlap");
            for (int pass = 0; pass < 3 && !evaluated.contains("late"); pass++) {
                clock.now = clock.now.plus(Duration.ofMinutes(10));
                evaluator.run(clock.now.plusSeconds(60));
            }

            assertTrue(evaluated.contains("late"), "the late row behind the watermark is judged: " + evaluated);
            assertTrue(evaluated.containsAll(List.of("o3", "o4")));
        }

        @Test
        @DisplayName("a failure inside the overlap is retried every pass until the retry limit, even when the overlap's share runs out before "
                + "the replay would reach it")
        void overlapFailureRetriedUntilTheLimit() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant watermark = NOW.minus(Duration.ofMinutes(10));
            cursor = HealthFeedCursor.at(watermark);
            List<ConversationActivity> feed = new ArrayList<>();
            for (int i = 1; i <= 4; i++) {
                feed.add(new ConversationActivity("o" + i, NOW.minus(Duration.ofMinutes(15)).plusSeconds(i)));
            }
            Instant badCapture = NOW.minus(Duration.ofMinutes(12));
            feed.add(new ConversationActivity("bad", badCapture));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("bad"));

            evaluator.run(NOW.plusSeconds(60));
            assertEquals(1, evaluated.stream().filter("bad"::equals).count());
            assertEquals(badCapture, cursor.replayAt());

            // From now on the overlap's share is two conversations — fewer than stand
            // before the failure in the overlap — and new turns keep moving the feed.
            evaluator.maxConversations(4);
            int passes = 1;
            while (clock.now.isBefore(NOW.plus(HealthOutcomeEvaluator.MAX_RETRY))) {
                clock.now = clock.now.plus(Duration.ofMinutes(10));
                feed.add(new ConversationActivity("n" + passes, clock.now.minus(Duration.ofMinutes(2))));
                evaluator.run(clock.now.plusSeconds(60));
                passes++;
                assertEquals(passes, evaluated.stream().filter("bad"::equals).count(), "retried on pass " + passes);
            }

            // Given up at the limit: the replay moves on, and so does the feed.
            assertTrue(cursor.replayAt() == null || cursor.replayAt().isAfter(badCapture), String.valueOf(cursor));
            clock.now = clock.now.plus(Duration.ofMinutes(10));
            evaluator.run(clock.now.plusSeconds(60));
            assertEquals(passes, evaluated.stream().filter("bad"::equals).count());
        }

        @Test
        @DisplayName("a later failure is retried every pass on this node, even while the replay, restarted at an earlier failure, runs out "
                + "of its share before reaching it")
        void laterFailureRetriedBehindAnEarlierOne() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant a = NOW.minus(Duration.ofMinutes(40));
            List<ConversationActivity> feed = new ArrayList<>();
            feed.add(new ConversationActivity("a", a));
            for (int i = 1; i <= 4; i++) {
                feed.add(new ConversationActivity("s" + i, a.plus(Duration.ofMinutes(i))));
                feed.add(new ConversationActivity("n" + i, a.plus(Duration.ofMinutes(15 + i))));
            }
            feed.add(new ConversationActivity("b", a.plus(Duration.ofMinutes(20))));
            cursor = HealthFeedCursor.at(a.minusSeconds(60));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("a", "b"));

            evaluator.run(NOW.plusSeconds(60));
            assertEquals(1, evaluated.stream().filter("b"::equals).count());
            assertEquals(a, cursor.replayAt(), "the replay restarts at the earliest failure");

            // From now on the replay's share (two) is used up before it gets past the
            // conversations after a, and the forward feed, kept within one overlap of
            // the replay, is used up before it reaches b.
            evaluator.maxConversations(4);
            for (int pass = 2; pass <= 5; pass++) {
                clock.now = clock.now.plus(Duration.ofMinutes(10));
                evaluator.run(clock.now.plusSeconds(60));
                assertEquals(pass, evaluated.stream().filter("b"::equals).count(), "b retried on pass " + pass + ": " + evaluated);
            }
        }

        @Test
        @DisplayName("the direct retries rotate: an earlier failure whose retry uses up the share every pass does not keep a later one "
                + "from its turn")
        void retriesRotateAcrossPasses() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant a = NOW.minus(Duration.ofMinutes(40));
            List<ConversationActivity> feed = new ArrayList<>(List.of(new ConversationActivity("a", a),
                    new ConversationActivity("b", a.plus(Duration.ofMinutes(5)))));
            cursor = HealthFeedCursor.at(a.minusSeconds(60));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("a", "b"));

            evaluator.run(NOW.plusSeconds(60));
            assertEquals(1, evaluated.stream().filter("b"::equals).count());

            // From now on a's retry takes longer than the replay's share of the pass, so
            // once a is retried nothing after it is; and b is behind the watermark, so
            // neither the replay (restarted at a) nor the forward feed reaches it.
            when(outcomes.findByConversation(anyString())).thenAnswer(inv -> {
                String id = inv.getArgument(0);
                evaluated.add(id);
                if ("a".equals(id)) {
                    clock.now = clock.now.plusSeconds(31);
                }
                throw new HealthStoreException("down", null);
            });
            for (int pass = 2; pass <= 5; pass++) {
                clock.now = clock.now.plus(Duration.ofMinutes(1));
                evaluator.run(clock.now.plusSeconds(60));
            }
            assertTrue(evaluated.stream().filter("b"::equals).count() >= 3, "b took its turn: " + evaluated);
            assertTrue(evaluated.stream().filter("a"::equals).count() >= 3, "a kept its turn: " + evaluated);
        }

        @Test
        @DisplayName("a conversation given up at the retry limit starts a new retry window with a later capture that fails")
        void laterCaptureAfterGivingUpIsRetried() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant first = NOW.minus(Duration.ofMinutes(30));
            List<ConversationActivity> feed = new ArrayList<>(List.of(new ConversationActivity("bad", first)));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("bad"));
            cursor = HealthFeedCursor.at(first.minusSeconds(60));

            evaluator.run(NOW.plusSeconds(60));
            assertEquals(first, cursor.replayAt());
            clock.now = NOW.plus(HealthOutcomeEvaluator.MAX_RETRY);
            evaluator.run(clock.now.plusSeconds(60));
            assertTrue(cursor.replayAt() == null || cursor.replayAt().isAfter(first), "given up at the limit: " + cursor);

            // The conversation changes again, and that capture fails too.
            Instant later = clock.now.minus(Duration.ofMinutes(5));
            feed.set(0, new ConversationActivity("bad", later));
            cursor = HealthFeedCursor.at(later.minusSeconds(60));
            evaluator.run(clock.now.plusSeconds(60));

            assertEquals(later, cursor.replayAt(), "the later capture is retried: " + cursor);
        }

        @Test
        @DisplayName("a newer capture the forward feed reads in the pass whose direct retry gave the conversation up still starts a new "
                + "retry window")
        void newerCaptureInTheGivingUpPass() {
            MovableClock clock = new MovableClock();
            evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(registry),
                    clock);
            Instant first = NOW.minus(Duration.ofMinutes(30));
            List<ConversationActivity> feed = new ArrayList<>(List.of(new ConversationActivity("bad", first)));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("bad"));
            cursor = HealthFeedCursor.at(first.minusSeconds(60));
            evaluator.run(NOW.plusSeconds(60));
            assertEquals(first, cursor.replayAt());

            // At the retry limit the conversation changes again: the direct retry of the
            // old capture gives it up, and the forward feed reads the new one, which fails.
            clock.now = NOW.plus(HealthOutcomeEvaluator.MAX_RETRY);
            Instant later = clock.now.minus(Duration.ofMinutes(5));
            feed.set(0, new ConversationActivity("bad", later));
            evaluated.clear();
            evaluator.run(clock.now.plusSeconds(60));

            assertEquals(2, evaluated.stream().filter("bad"::equals).count(), "the retry and the newer capture: " + evaluated);
            assertEquals(later, cursor.replayAt(), "the newer capture is retried: " + cursor);
        }

        @Test
        @DisplayName("a capture the replay failed on does not hide a newer capture of the same conversation the forward feed reads in the "
                + "same pass")
        void newerCaptureAfterAFailedReplay() {
            Instant watermark = NOW.minus(Duration.ofMinutes(10));
            cursor = HealthFeedCursor.at(watermark);
            List<ConversationActivity> feed = new ArrayList<>(List.of(new ConversationActivity("bad", watermark.minus(Duration.ofMinutes(5)))));
            List<String> evaluated = new ArrayList<>();
            fakeFeed(feed, evaluated, Set.of("bad"));
            // While the replay evaluates it, the conversation gets a newer turn, which
            // the forward feed then reads past the watermark.
            Instant newer = watermark.plus(Duration.ofMinutes(2));
            doAnswer(inv -> {
                evaluated.add("bad");
                feed.set(0, new ConversationActivity("bad", newer));
                throw new HealthStoreException("down", null);
            }).when(outcomes).findByConversation("bad");

            evaluator.run(NOW.plusSeconds(60));

            assertEquals(2, evaluated.stream().filter("bad"::equals).count(), "the replay's capture and the newer one: " + evaluated);
            assertEquals(watermark.minus(Duration.ofMinutes(5)), cursor.replayAt(), "retried from its first failed capture: " + cursor);
        }

        @Test
        @DisplayName("M4: due sessions are judged before the feed, so a backfill cannot starve them")
        void dueFirst() {
            HealthOutcome due = stored("c1", 0, NOW.minus(Duration.ofDays(2)));
            when(outcomes.findDue(any(), anyInt())).thenReturn(List.of(due));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(due));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            List<String> order = new ArrayList<>();
            doAnswer(inv -> {
                order.add("due");
                return List.of(due);
            }).when(outcomes).findDue(any(), anyInt());
            doAnswer(inv -> {
                order.add("feed");
                return List.of();
            }).when(turns).conversationsUpdatedBetween(any(), any(), any(), anyInt());
            evaluator.run(NOW.plusSeconds(60));
            assertEquals("due", order.get(0));
            assertTrue(order.size() > 1 && order.subList(1, order.size()).stream().allMatch("feed"::equals), order.toString());
        }
    }

    @Nested
    @DisplayName("ranges and keys")
    class Ranges {

        /** 10 sessions of 150 turns, two days apart: steps 0..1499. */
        List<HealthTurn> longConversation() {
            List<HealthTurn> rows = new ArrayList<>();
            Instant start = NOW.minus(Duration.ofDays(30));
            for (int session = 0; session < 10; session++) {
                Instant at = start.plus(Duration.ofDays(2L * session));
                for (int i = 0; i < 150; i++) {
                    rows.add(turn("c1", session * 150 + i, at.plusSeconds(60L * i), i > 0, false, "user"));
                }
            }
            return rows;
        }

        void serve(List<HealthTurn> rows) {
            when(turns.findByConversationSteps(eq("c1"), anyInt(), any(), anyInt())).thenAnswer(inv -> {
                int from = inv.getArgument(1);
                Integer to = inv.getArgument(2);
                int limit = inv.getArgument(3);
                return rows.stream().filter(t -> t.stepIndex() >= from && (to == null || t.stepIndex() < to)).limit(limit).toList();
            });
        }

        List<HealthOutcome> storedSessions(List<HealthTurn> rows) {
            List<HealthOutcome> sessions = new ArrayList<>();
            for (int session = 0; session < 10; session++) {
                sessions.add(stored("c1", session * 150, rows.get(session * 150).timestamp()));
            }
            return sessions;
        }

        @Test
        @DisplayName("M3: a rating on a 1,500-turn conversation re-judges only its own session; every other session stays")
        void ratingOnLongConversation() {
            List<HealthTurn> rows = longConversation();
            serve(rows);
            List<HealthOutcome> sessions = storedSessions(rows);
            when(outcomes.findByConversation("c1")).thenReturn(sessions);

            // A thumbs-down on step 760, in the session starting at 750.
            evaluator.ratingChanged("c1", 760, NOW);
            verify(outcomes).markDue("c1", List.of(750), NOW);

            HealthOutcome due = sessions.get(5);
            when(outcomes.findDue(any(), anyInt())).thenReturn(List.of(due));
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());
            evaluator.run(NOW.plusSeconds(60));

            verify(turns).findByConversationSteps("c1", 750, 900, LIMIT);
            assertEquals(List.of(750), upserted().stream().map(HealthOutcome::sessionNo).toList());
            assertEquals(150, upserted().get(0).turns());
            assertTrue(deleted().isEmpty(), "no other session is touched");
        }

        @Test
        @DisplayName("M3: more turns since the last stored session than one read takes: complete sessions keyed by their first step, the "
                + "cut one left alone")
        void incrementalPastTheCap() {
            List<HealthTurn> rows = longConversation();
            serve(rows);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 0, rows.get(0).timestamp())));
            evaluator.maxRangeTurns(1_000);

            evaluator.evaluate("c1", null);

            verify(turns).findByConversationSteps("c1", 0, null, 1_001);
            assertEquals(List.of(0, 150, 300, 450, 600, 750), upserted().stream().map(HealthOutcome::sessionNo).toList(),
                    "the session at 900 runs past the 1,000 rows read");
            assertTrue(upserted().stream().allMatch(s -> s.turns() == 150));
            assertTrue(deleted().isEmpty());
        }

        @Test
        @DisplayName("a due session longer than the cap writes nothing and is put back, so it does not head every due page")
        void overlongDueSessionIsPutBack() {
            List<HealthTurn> rows = new ArrayList<>();
            Instant start = NOW.minus(Duration.ofDays(3));
            for (int i = 0; i < 1_200; i++) {
                rows.add(turn("c1", i, start.plusSeconds(60L * i), i > 0, false, "user"));
            }
            serve(rows);
            Instant due = NOW.minus(Duration.ofHours(1));
            HealthOutcome stored = new HealthOutcome("c1", 0, "agent", 1, "user", "api", true, start, start.plusSeconds(600), 1, 0.01, 0, "OPEN",
                    null, true, LocalDate.ofInstant(start, ZoneOffset.UTC), due, 0, List.of(), start);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored));
            evaluator.maxRangeTurns(1_000);

            assertEquals(0, evaluator.evaluate("c1", 0));

            verify(outcomes).scheduleDue("c1", List.of(0), NOW.plus(HealthOutcomeEvaluator.DUE_RETRY_MAX));
            assertTrue(upserted().isEmpty(), "nothing is written for the cut session");
            assertTrue(deleted().isEmpty(), "the stored row stays");
        }

        @Test
        @DisplayName("an over-long session that is not due is left alone")
        void overlongSessionNotDueIsLeftAlone() {
            List<HealthTurn> rows = new ArrayList<>();
            Instant start = NOW.minus(Duration.ofDays(3));
            for (int i = 0; i < 1_200; i++) {
                rows.add(turn("c1", i, start.plusSeconds(60L * i), i > 0, false, "user"));
            }
            serve(rows);
            HealthOutcome stored = new HealthOutcome("c1", 0, "agent", 1, "user", "api", true, start, start.plusSeconds(600), 1, 0.01, 0, "OPEN",
                    null, true, LocalDate.ofInstant(start, ZoneOffset.UTC), NOW.plus(Duration.ofHours(1)), 0, List.of(), start);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored));
            evaluator.maxRangeTurns(1_000);

            evaluator.evaluate("c1", null);

            verify(outcomes, never()).scheduleDue(eq("c1"), eq(List.of(0)), any());
        }

        @Test
        @DisplayName("a conversation is read from its latest stored session on; a session whose first turn was undone is re-keyed and its old "
                + "row deleted")
        void incrementalFromLatestSession() {
            Instant earlier = NOW.minus(Duration.ofDays(5));
            HealthOutcome first = new HealthOutcome("c1", 0, "agent", 1, "user", "email", true, earlier, earlier, 2, 0.02, 0, "ABANDONED",
                    "inferred", false, LocalDate.ofInstant(earlier, ZoneOffset.UTC), null, 0, List.of(), earlier);
            HealthOutcome latest = new HealthOutcome("c1", 4, "agent", 1, "user", "email", true, earlier, earlier, 1, 0.01, 0, "OPEN", null, true,
                    LocalDate.ofInstant(earlier, ZoneOffset.UTC), earlier, 0, List.of(), earlier);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(first, latest));
            Instant at = NOW.minus(Duration.ofDays(2));
            when(turns.findByConversationSteps("c1", 4, null, LIMIT))
                    .thenReturn(List.of(discarded("c1", 4, at.minusSeconds(60)), turn("c1", 5, at, true, true, "user")));

            assertEquals(1, evaluator.evaluate("c1", null));

            HealthOutcome s = upserted().get(0);
            assertEquals(5, s.sessionNo());
            assertEquals("email", s.origin(), "the origin earlier sessions found");
            assertTrue(s.engaged(), "the first output was at step 0, in session 0");
            assertEquals(HealthOutcomes.ABANDONED, s.outcome());
            assertEquals(Set.of(4), deleted());
            verify(policy, atLeastOnce()).windowOf(eq("email"), any());
        }

        @Test
        @DisplayName("a re-keyed session whose old row could not be deleted is made due first, so the due pass deletes it while the new key "
                + "stays — the feed's retry, starting from the new key, never would")
        void failedStaleDeleteIsLeftToTheDuePass() {
            Instant at = NOW.minus(Duration.ofDays(2));
            serve(List.of(discarded("c1", 10, at.minusSeconds(60)), turn("c1", 11, at, true, true, "user")));
            HealthOutcome old = stored("c1", 10, at.minusSeconds(60));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(old));
            when(outcomes.deleteObservedSessions(eq("c1"), eq(Set.of(10)), any())).thenThrow(new HealthStoreException("down", null));

            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));

            InOrder order = inOrder(outcomes);
            order.verify(outcomes).scheduleDue("c1", Set.of(10), NOW);
            order.verify(outcomes).upsert(any(), any());
            order.verify(outcomes).deleteObservedSessions(eq("c1"), eq(Set.of(10)), any());
            HealthOutcome rekeyed = upserted().get(0);
            assertEquals(11, rekeyed.sessionNo());

            // The due pass judges session 10's own range, up to 11: only the undone turn.
            when(outcomes.findByConversation("c1")).thenReturn(List.of(old, rekeyed));
            doReturn(1L).when(outcomes).deleteObservedSessions(eq("c1"), any(), any());
            evaluator.evaluate("c1", 10);

            verify(turns).findByConversationSteps("c1", 10, 11, LIMIT);
            verify(outcomes, times(2)).deleteObservedSessions(eq("c1"), eq(Set.of(10)), any());
            assertEquals(Set.of(10), deleted(), "session 11 stays");
            verify(outcomes, times(1)).upsert(any(), any());
        }

        @Test
        @DisplayName("the write is fenced on the revisions observed before anything was read; when a session loses, the stale rows are "
                + "left to the due pass instead of being deleted from an outdated view")
        void lostWriteLeavesStaleRowsToTheDuePass() {
            Instant at = NOW.minus(Duration.ofDays(2));
            serve(List.of(discarded("c1", 10, at.minusSeconds(60)), turn("c1", 11, at, true, true, "user")));
            HealthOutcome old = stored("c1", 10, at.minusSeconds(60));
            Map<Integer, HealthOutcomeRevision> observed = Map.of(10, new HealthOutcomeRevision(3, null));
            when(outcomes.revisions("c1")).thenReturn(observed);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(old));
            // Another node inserted session 11 meanwhile.
            when(outcomes.upsert(any(), eq(observed))).thenReturn(Set.of(11));

            assertEquals(0, evaluator.evaluate("c1", null), "nothing written");

            InOrder order = inOrder(outcomes, turns);
            order.verify(outcomes).revisions("c1");
            order.verify(outcomes).findByConversation("c1");
            order.verify(turns).findByConversationSteps(eq("c1"), anyInt(), any(), anyInt());
            order.verify(outcomes).scheduleDue("c1", Set.of(10), NOW);
            order.verify(outcomes).upsert(any(), eq(observed));
            verify(outcomes, never()).deleteSessions(any(), any());
            verify(outcomes, never()).deleteObservedSessions(any(), any(), any());
        }

        @Test
        @DisplayName("the deletes are fenced like the write: the stale delete and the delete of an emptied range carry the revisions "
                + "observed before anything was read")
        void deletesCarryTheObservedRevisions() {
            Map<Integer, HealthOutcomeRevision> observed = Map.of(3, new HealthOutcomeRevision(7, null));
            when(outcomes.revisions("c1")).thenReturn(observed);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 3, NOW)));
            when(turns.findByConversationSteps("c1", 3, null, LIMIT)).thenReturn(List.of());

            assertEquals(0, evaluator.evaluate("c1", null));

            verify(outcomes).deleteObservedSessions("c1", Set.of(3), observed);
            verify(outcomes, never()).deleteSessions(any(), any());
        }

        @Test
        @DisplayName("m2: a stored session whose first turns the retention removed keeps its key")
        void retentionKeepsKey() {
            HealthOutcome latest = stored("c1", 4, NOW.minus(Duration.ofDays(89)));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(latest));
            Instant at = NOW.minus(Duration.ofDays(2));
            when(turns.findByConversationSteps("c1", 4, null, LIMIT)).thenReturn(List.of(turn("c1", 6, at, true, false, "user")));
            evaluator.evaluate("c1", null);
            assertEquals(4, upserted().get(0).sessionNo());
            assertTrue(upserted().get(0).engaged(), "its stored first output (step 0) counts, though its rows are gone");
            assertTrue(deleted().isEmpty());
        }

        @Test
        @DisplayName("m1: every turn of the latest session undone: it is deleted and the previous session judged again")
        void undoIntoEarlierSession() {
            Instant at = NOW.minus(Duration.ofDays(2));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 0, at), stored("c1", 5, at.plusSeconds(600))));
            when(turns.findByConversationSteps("c1", 5, null, LIMIT)).thenReturn(List.of(discarded("c1", 5, at.plusSeconds(600))));
            List<HealthTurn> all = new ArrayList<>(closedConversation("c1"));
            all.add(discarded("c1", 5, at.plusSeconds(600)));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(all);

            evaluator.evaluate("c1", null);

            assertTrue(deleted().contains(5));
            assertEquals(List.of(0), upserted().stream().map(HealthOutcome::sessionNo).toList());
        }

        @Test
        @DisplayName("an undone due session is deleted only once the previous session's evaluation is stored: a failure before that keeps "
                + "its row, and with it the due time that brings it back")
        void undoneDueSessionKeptUntilItsFallbackIsStored() {
            Instant at = NOW.minus(Duration.ofDays(2));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 0, at), stored("c1", 5, at.plusSeconds(600))));
            when(turns.findByConversationSteps("c1", 5, null, LIMIT)).thenReturn(List.of(discarded("c1", 5, at.plusSeconds(600))));
            List<HealthTurn> all = new ArrayList<>(closedConversation("c1"));
            all.add(discarded("c1", 5, at.plusSeconds(600)));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(all);
            // The previous session cannot be judged: its healthConfig is unavailable.
            when(policy.require(anyString(), any())).thenThrow(new HealthStoreException("down", null));

            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", 5));

            verify(outcomes, never()).deleteObservedSessions(anyString(), any(), any());
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("every turn from the only session on undone: its sessions are deleted, nothing written")
        void everythingUndone() {
            HealthOutcome latest = stored("c1", 3, NOW);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(latest));
            when(turns.findByConversationSteps("c1", 3, null, LIMIT)).thenReturn(List.of());
            assertEquals(0, evaluator.evaluate("c1", null));
            verify(outcomes).deleteObservedSessions(eq("c1"), eq(Set.of(3)), any());
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("a healthConfig that cannot be read fails the evaluation: nothing is written under defaults, it is retried")
        void configUnavailable() {
            when(policy.require(anyString(), any())).thenThrow(new HealthStoreException("down", null));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("m2: each session is judged by its own version's healthConfig")
        void ownVersionConfig() {
            Resolved v1 = new Resolved(Map.of(), false, Map.of(), false);
            when(policy.require("agent", 1)).thenReturn(v1);
            when(policy.require("agent", 2)).thenReturn(Resolved.DEFAULTS);
            // Two closed sessions, two days apart: the first on version 1, the second on
            // version 2 — an evaluator using one version for both gets one of them wrong.
            Instant first = NOW.minus(Duration.ofDays(4));
            Instant second = NOW.minus(Duration.ofDays(2));
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(List.of(turn("c1", 0, first, false, false, "user", 1),
                    turn("c1", 1, first.plusSeconds(60), true, false, "user", 1), turn("c1", 2, second, false, false, "user", 2),
                    turn("c1", 3, second.plusSeconds(60), true, false, "user", 2)));
            evaluator.evaluate("c1", null);
            List<HealthOutcome> sessions = upserted();
            assertEquals(List.of(0, 2), sessions.stream().map(HealthOutcome::sessionNo).toList());
            assertEquals(HealthOutcomes.ENDED_QUIETLY, sessions.get(0).outcome(), "v1 turned the silence assumption off");
            assertEquals(HealthOutcomes.ASSUMED_RESOLVED, sessions.get(1).outcome(), "v2 keeps the default silence assumption");
        }
    }

    @Nested
    @DisplayName("the erasure guard and ratings")
    class FencesAndRatings {

        @Test
        @DisplayName("nothing is written for an erased user's turns captured before the erasure — a failure, retried")
        void erasedUser() {
            fence.tombstoneUser("user", List.of());
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("a turn's capture is taken as the recorder admitted it: a turn resumed after the user's erasure is not refused")
        void resumedTurnCapturedAfterTheErasure() {
            fence.tombstoneUser("user", List.of());
            Instant first = NOW.minus(Duration.ofDays(2));
            Instant resumed = NOW.plus(Duration.ofHours(1));
            HealthTurn turn = new HealthTurn("c1", 0, "e0", "agent", 1, null, "user", "api", LocalDate.ofInstant(first, ZoneOffset.UTC), first,
                    resumed, 0.01, null, null, null, null, 100L, null, false, List.of(), false, 0, 0, 0, 0, true, true, false, List.of("act"), false);
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(List.of(turn));
            evaluator.evaluate("c1", null);
            verify(outcomes).upsert(any(), any());
        }

        @Test
        @DisplayName("nothing is written for a tombstoned conversation")
        void erasedConversation() {
            fence.tombstoneConversation("c1");
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            int[] done = {0, 0, 0};
            assertFalse(evaluator.evaluateSafely("c1", null, done));
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("tombstones that cannot be read refuse the write (fail closed)")
        void unreadableTombstones() {
            tombstones.failReads = true;
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));
            verify(outcomes, never()).upsert(any(), any());
        }

        @Test
        @DisplayName("an erasure started while the conversation was evaluated removes each session just written")
        void erasedMeanwhile() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            doAnswer(inv -> {
                fence.tombstoneUser("user", List.of("c1"));
                return null;
            }).when(outcomes).upsert(any(), any());
            assertEquals(0, evaluator.evaluate("c1", null));
            List<HealthOutcome> written = upserted();
            assertFalse(written.isEmpty());
            for (HealthOutcome session : written) {
                verify(outcomes).deleteSessions("c1", List.of(session.sessionNo()));
            }
        }

        @Test
        @DisplayName("a session that cannot be removed again is recorded as a pending removal of the writer")
        void removalFailsIsRecorded() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            doAnswer(inv -> {
                fence.tombstoneConversation("c1");
                return null;
            }).when(outcomes).upsert(any(), any());
            when(outcomes.deleteSessions(eq("c1"), eq(List.of(0)))).thenThrow(new HealthStoreException("down", null));
            assertEquals(0, evaluator.evaluate("c1", null));
            assertEquals(1, tombstones.pendingCount());
        }

        @Test
        @DisplayName("a write that fails part-way is still checked: what landed is removed")
        void failedWriteIsChecked() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            doAnswer(inv -> {
                fence.tombstoneConversation("c1");
                throw new HealthStoreException("partial", null);
            }).when(outcomes).upsert(any(), any());
            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));
            verify(outcomes, atLeastOnce()).deleteSessions(eq("c1"), eq(List.of(0)));
            // Withheld: the conversation is erased, so no rating mark is deferred for it.
            evaluator.drainDeferredRatings();
            verify(outcomes, never()).markDue(anyString(), any(), any());
        }

        @Test
        @DisplayName("the drain barrier waits for an evaluation in flight")
        void drainWaitsForEvaluation() throws Exception {
            CountDownLatch inUpsert = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            doAnswer(inv -> {
                inUpsert.countDown();
                release.await(5, TimeUnit.SECONDS);
                return null;
            }).when(outcomes).upsert(any(), any());
            Thread worker = new Thread(() -> evaluator.evaluate("c1", null));
            worker.start();
            assertTrue(inUpsert.await(5, TimeUnit.SECONDS));
            assertFalse(evaluator.awaitDrained(Duration.ofMillis(50)), "an evaluation is in flight");
            release.countDown();
            assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
            worker.join(5_000);
        }

        @Test
        @DisplayName("due sessions are judged in their own range; a failing conversation does not stop the others")
        void dueSessions() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());
            HealthOutcome b = stored("c1", 2, NOW.minus(Duration.ofDays(2)));
            HealthOutcome a = stored("c1", 6, NOW.minus(Duration.ofDays(1)));
            HealthOutcome broken = stored("c2", 0, NOW);
            when(outcomes.findDue(any(), anyInt())).thenReturn(List.of(b, broken));
            when(outcomes.findByConversation("c1")).thenReturn(List.of(b, a));
            when(outcomes.findByConversation("c2")).thenThrow(new HealthStoreException("down", null));
            when(turns.findByConversationSteps("c1", 2, 6, LIMIT)).thenReturn(closedConversation("c1"));

            HealthOutcomeEvaluator.Result result = evaluator.run(NOW.plusSeconds(60));

            verify(turns).findByConversationSteps("c1", 2, 6, LIMIT);
            assertEquals(1, result.failed());
            assertEquals(1, result.conversations());
            assertEquals(1.0, registry.get(HealthMetrics.OUTCOME_FAILURES).counter().count());
        }

        @Test
        @DisplayName("a due session whose evaluation fails is made due again later — longer the longer ago it was last judged — so failing "
                + "sessions leave the head of the due order")
        void failedDueSessionBacksOff() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());
            HealthOutcome old = stored("old", 0, NOW.minus(Duration.ofDays(2)));
            HealthOutcome recent = stored("recent", 3, NOW.minus(Duration.ofMinutes(1)));
            HealthOutcome middle = stored("middle", 0, NOW.minus(Duration.ofHours(1)));
            when(outcomes.findDue(any(), anyInt())).thenReturn(List.of(old, recent, middle));
            when(outcomes.findByConversation(anyString())).thenThrow(new HealthStoreException("down", null));

            HealthOutcomeEvaluator.Result result = evaluator.run(NOW.plusSeconds(60));

            assertEquals(3, result.failed());
            verify(outcomes).scheduleDue("old", List.of(0), NOW.plus(HealthOutcomeEvaluator.DUE_RETRY_MAX));
            verify(outcomes).scheduleDue("recent", List.of(3), NOW.plus(HealthOutcomeEvaluator.DUE_RETRY_MIN));
            verify(outcomes).scheduleDue("middle", List.of(0), NOW.plus(Duration.ofHours(1)));
            verify(outcomes, never()).markDue(anyString(), any(), any());
        }

        @Test
        @DisplayName("a rating saved while a session's first evaluation ran, after it read the ratings, makes the new final row due: no "
                + "session existed yet to take the mark")
        void ratingDuringFirstEvaluation() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            ConversationRating negative = new ConversationRating("r", "c1", 1, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(),
                    null, NOW, NOW);
            when(ratings.readByConversationCommitted("c1")).thenReturn(List.of()).thenReturn(List.of(negative));

            evaluator.evaluate("c1", null);

            verify(ratings, times(2)).readByConversationCommitted("c1");
            verify(outcomes).markDue("c1", List.of(0), NOW);
        }

        @Test
        @DisplayName("a recheck mark the store fails to take is deferred, not lost: the evaluation succeeds and the next drain marks the "
                + "conversation")
        void recheckMarkFailureIsDeferred() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            ConversationRating negative = new ConversationRating("r", "c1", 1, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(),
                    null, NOW, NOW);
            when(ratings.readByConversationCommitted("c1")).thenReturn(List.of()).thenReturn(List.of(negative));
            when(outcomes.markDue(eq("c1"), anyCollection(), any())).thenThrow(new HealthStoreException("down", null));

            assertEquals(1, evaluator.evaluate("c1", null));

            verify(outcomes).markDue("c1", List.of(0), NOW);
            evaluator.drainDeferredRatings();
            verify(outcomes).markDue(eq("c1"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("a write that fails part-way after the ratings were read defers a mark of the whole conversation: a new final row may "
                + "have landed, a rating changed meanwhile marked no session, and no recheck runs")
        void failedWriteAfterReadingRatingsDefersAMark() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            when(ratings.readByConversationCommitted("c1")).thenReturn(List.of());
            doThrow(new HealthStoreException("partial", null)).when(outcomes).upsert(any(), any());

            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));

            assertEquals(1.0, registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DEFERRED).counter().count());
            evaluator.drainDeferredRatings();
            verify(outcomes).markDue(eq("c1"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("a write that fails before the ratings were read defers nothing: no session was judged from them")
        void failedWriteWithoutRatingsDefersNothing() {
            // An open session: its window has not closed, so the ratings are not read.
            Instant at = NOW.minusSeconds(60);
            when(turns.findByConversationSteps("c1", 0, null, LIMIT))
                    .thenReturn(List.of(turn("c1", 0, at, false, false, "user"), turn("c1", 1, at.plusSeconds(10), true, true, "user")));
            doThrow(new HealthStoreException("partial", null)).when(outcomes).upsert(any(), any());

            assertThrows(HealthStoreException.class, () -> evaluator.evaluate("c1", null));

            verify(ratings, never()).readByConversationCommitted(anyString());
            evaluator.drainDeferredRatings();
            verify(outcomes, never()).markDue(anyString(), any(), any());
        }

        @Test
        @DisplayName("ratings unchanged during the evaluation, or a session that existed before (its mark moves its revision, so the write loses and leaves it due): no extra mark")
        void ratingsUnchangedNoMark() {
            when(turns.findByConversationSteps("c1", 0, null, LIMIT)).thenReturn(closedConversation("c1"));
            when(ratings.readByConversationCommitted("c1")).thenReturn(List.of());
            evaluator.evaluate("c1", null);
            verify(outcomes, never()).markDue(anyString(), any(), any());

            when(outcomes.findByConversation("c2")).thenReturn(List.of(stored("c2", 0, NOW.minus(Duration.ofDays(2)))));
            when(turns.findByConversationSteps("c2", 0, null, LIMIT)).thenReturn(closedConversation("c2"));
            when(ratings.readByConversationCommitted("c2")).thenReturn(List.of());
            evaluator.evaluate("c2", null);
            verify(ratings, times(1)).readByConversationCommitted("c2");
            verify(outcomes, never()).markDue(anyString(), any(), any());
        }

        @Test
        @DisplayName("a rating mark the store fails to take is deferred like one the full queue refuses, and marks every session once the "
                + "store takes it")
        void storeFailureDefersTheMark() {
            when(outcomes.findByConversation("failed")).thenReturn(List.of(stored("failed", 0, NOW)));
            when(outcomes.markDue(eq("failed"), anyCollection(), any())).thenThrow(new HealthStoreException("down", null));

            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("failed", 2));

            assertEquals(1.0, registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DEFERRED).counter().count());
            // Drained right after the failed mark, by the hand-off itself.
            verify(outcomes).markDue(eq("failed"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("a deferred mark leaves the set only once it is stored: a store failure keeps it, and the next pass stores it")
        void drainKeepsWhatTheStoreRefuses() {
            when(turns.conversationsUpdatedBetween(any(), any(), any(), anyInt())).thenReturn(List.of());
            evaluator.ratingExecutor(task -> {
                throw new RejectedExecutionException("full");
            });
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("queued", 4));
            when(outcomes.markDue(eq("queued"), isNull(), any())).thenThrow(new HealthStoreException("down", null)).thenReturn(1L);

            evaluator.drainDeferredRatings();
            verify(outcomes, times(1)).markDue(eq("queued"), isNull(), eq(NOW));

            evaluator.run(NOW.plusSeconds(60));
            verify(outcomes, times(2)).markDue(eq("queued"), isNull(), eq(NOW));

            // Stored: neither the next drain nor the next pass marks it again.
            evaluator.drainDeferredRatings();
            evaluator.run(NOW.plusSeconds(60));
            verify(outcomes, times(2)).markDue(eq("queued"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("a rating deferred again while the drain stores the previous mark keeps its entry for the next drain")
        void drainKeepsARatingDeferredDuringTheMark() {
            evaluator.ratingExecutor(task -> {
                throw new RejectedExecutionException("full");
            });
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("queued", 4));
            // While the first mark is being stored, a pass judges the session and clears
            // it, and a new rating arrives with the queue still full: it is deferred again.
            when(outcomes.markDue(eq("queued"), isNull(), any())).thenAnswer(invocation -> {
                evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("queued", 5));
                return 1L;
            }).thenReturn(1L);

            evaluator.drainDeferredRatings();
            verify(outcomes, times(1)).markDue(eq("queued"), isNull(), eq(NOW));

            // The newer deferral was not removed with the mark that preceded it.
            evaluator.drainDeferredRatings();
            verify(outcomes, times(2)).markDue(eq("queued"), isNull(), eq(NOW));

            evaluator.drainDeferredRatings();
            verify(outcomes, times(2)).markDue(eq("queued"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("m3/m4: a saved conversation rating marks the session it was given in — handed off, never on the request thread")
        void ratingSaved() {
            List<Runnable> queued = new ArrayList<>();
            evaluator.ratingExecutor(queued::add);
            Instant at = NOW.minus(Duration.ofDays(1));
            when(outcomes.findByConversation("c1"))
                    .thenReturn(List.of(stored("c1", 0, at.minus(Duration.ofDays(3))), stored("c1", 9, at.minusSeconds(60)), stored("c1", 20, NOW)));
            ConversationRating rating = new ConversationRating("r", "c1", -1, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(), null,
                    at, at);
            evaluator.onRatingSaved(new ConversationRatingSaved(rating));
            verify(outcomes, never()).markDue(anyString(), any(), any());
            assertEquals(1, queued.size());
            queued.get(0).run();
            verify(outcomes).markDue("c1", List.of(9), NOW);
        }

        @Test
        @DisplayName("a changed conversation rating marks every session: the one it was in before is not known")
        void ratingChangedMarksAll() {
            Instant created = NOW.minus(Duration.ofDays(3));
            when(outcomes.findByConversation("c1"))
                    .thenReturn(List.of(stored("c1", 0, created.minusSeconds(60)), stored("c1", 9, NOW.minusSeconds(60))));
            ConversationRating rating = new ConversationRating("r", "c1", -1, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(), null,
                    created, NOW);
            evaluator.onRatingSaved(new ConversationRatingSaved(rating));
            verify(outcomes).markDue(eq("c1"), isNull(), eq(NOW));

            ConversationRating reply = new ConversationRating("r2", "c1", 3, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(), null,
                    created, NOW);
            evaluator.onRatingSaved(new ConversationRatingSaved(reply));
            verify(outcomes).markDue("c1", List.of(0), NOW);
        }

        @Test
        @DisplayName("m3: a withdrawn conversation rating marks every session; a withdrawn reply rating its own; failures are swallowed")
        void ratingWithdrawn() {
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 0, NOW), stored("c1", 9, NOW)));
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", -1));
            verify(outcomes).markDue(eq("c1"), isNull(), eq(NOW));
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", 12));
            verify(outcomes).markDue("c1", List.of(9), NOW);
            when(outcomes.markDue(anyString(), anyCollection(), any())).thenThrow(new HealthStoreException("down", null));
            evaluator.ratingChanged("c1", 3, NOW);
            evaluator.ratingChanged(" ", 3, NOW);
            verify(outcomes, times(1)).markDue("c1", List.of(0), NOW);
        }

        @Test
        @DisplayName("a full hand-off queue defers the mark, counted, and the next mark that runs marks the deferred conversation too")
        void fullQueueDefersTheMark() {
            when(outcomes.findByConversation(anyString())).thenReturn(List.of(stored("c1", 0, NOW)));
            List<Runnable> queued = new ArrayList<>();
            evaluator.ratingExecutor(task -> {
                throw new RejectedExecutionException("full");
            });
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", 3));
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", 4));
            verify(outcomes, never()).markDue(anyString(), any(), any());
            assertEquals(2.0, registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DEFERRED).counter().count());

            // The queue has room again: the next mark it runs also marks c1 — every
            // session, since the deferred rating's own one is not kept — and only once.
            evaluator.ratingExecutor(queued::add);
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c2", 3));
            queued.get(0).run();
            verify(outcomes).markDue(eq("c1"), isNull(), eq(NOW));
            verify(outcomes).markDue("c2", List.of(0), NOW);
            evaluator.drainDeferredRatings();
            verify(outcomes, times(1)).markDue(eq("c1"), isNull(), eq(NOW));
            assertEquals(0.0, registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DROPPED).counter().count());
        }

        @Test
        @DisplayName("beyond the deferred set's bound a mark is lost, and counted as dropped")
        void deferredSetIsBounded() {
            evaluator.ratingExecutor(task -> {
                throw new RejectedExecutionException("full");
            });
            for (int i = 0; i < HealthOutcomeEvaluator.MAX_DEFERRED_RATINGS + 2; i++) {
                evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c" + i, -1));
            }
            assertEquals(HealthOutcomeEvaluator.MAX_DEFERRED_RATINGS,
                    registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DEFERRED).counter().count());
            assertEquals(2.0, registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", HealthMetrics.RESULT_DROPPED).counter().count());
        }

        @Test
        @DisplayName("a graceful shutdown stores the rating marks it accepted: the queued one, and the one it had to interrupt")
        void shutdownKeepsAcceptedMarks() throws Exception {
            ThreadPoolExecutor executor = HealthOutcomeEvaluator.newRatingExecutor(10);
            evaluator.ownRatingExecutor(executor);
            evaluator.shutdownGrace(Duration.ofMillis(200));
            CountDownLatch started = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            when(outcomes.findByConversation("busy")).thenAnswer(inv -> {
                started.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    // Interrupted by the shutdown: as if the store call was cut off.
                    throw new HealthStoreException("interrupted", e);
                }
                return List.of(stored("busy", 0, NOW));
            });
            when(outcomes.findByConversation("queued")).thenReturn(List.of(stored("queued", 0, NOW)));
            try {
                evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("busy", 3));
                assertTrue(started.await(10, TimeUnit.SECONDS));
                // Accepted while the thread is busy: queued, not deferred.
                evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("queued", 3));
                verify(outcomes, never()).markDue(eq("queued"), any(), any());

                evaluator.stop();

                assertTrue(executor.isShutdown());
                verify(outcomes, atLeastOnce()).markDue(eq("queued"), isNull(), eq(NOW));
                verify(outcomes, atLeastOnce()).markDue(eq("busy"), isNull(), eq(NOW));
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }

        @Test
        @DisplayName("a graceful shutdown lets the queue run out first, and a rating arriving after it began is still stored")
        void shutdownRunsTheQueueOut() {
            ThreadPoolExecutor executor = HealthOutcomeEvaluator.newRatingExecutor(10);
            evaluator.ownRatingExecutor(executor);
            when(outcomes.findByConversation("c1")).thenReturn(List.of(stored("c1", 0, NOW)));
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", 3));
            evaluator.stop();
            verify(outcomes).markDue("c1", List.of(0), NOW);
            assertTrue(executor.isTerminated());

            // Refused by the stopped queue: deferred, and stored by the next drain.
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("late", 3));
            evaluator.drainDeferredRatings();
            verify(outcomes).markDue(eq("late"), isNull(), eq(NOW));
        }

        @Test
        @DisplayName("the production hand-off refuses a task when its queue is full, rather than discarding it unseen")
        void productionExecutorRefusesWhenFull() throws Exception {
            ThreadPoolExecutor executor = HealthOutcomeEvaluator.newRatingExecutor(1);
            CountDownLatch release = new CountDownLatch(1);
            CountDownLatch started = new CountDownLatch(1);
            try {
                executor.execute(() -> {
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
                assertTrue(started.await(10, TimeUnit.SECONDS));
                executor.execute(() -> {
                });
                assertThrows(RejectedExecutionException.class, () -> executor.execute(() -> {
                }), "a discarding policy loses the mark without the caller ever knowing");
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
        }

        @Test
        @DisplayName("ratings: a negative conversation rating in the session's span, or a negative reply rating on its steps, is negative")
        void lazyRatings() {
            Instant from = NOW.minus(Duration.ofDays(2));
            Instant until = from.plus(Duration.ofDays(1));
            ConversationRating conversation = new ConversationRating("r1", "c1", -1, "agent", 1, "production", "api", "user", null, 1, 0.2,
                    List.of(), null, from.plusSeconds(10), from.plusSeconds(10));
            ConversationRating reply = new ConversationRating("r2", "c1", 7, "agent", 1, "production", "api", "user", null, 0, 0.0, List.of(), null,
                    NOW, NOW);
            ConversationRating positive = new ConversationRating("r3", "c1", 3, "agent", 1, "production", "api", "user", null, 1, 1.0, List.of(),
                    null, NOW, NOW);
            when(ratings.readByConversationCommitted("c1")).thenReturn(List.of(conversation, reply, positive));
            HealthSessionEvaluator.Ratings lazy = evaluator.new LazyRatings("c1");
            assertTrue(lazy.negative(0, 2, from, until), "the conversation rating fell into this session");
            assertFalse(lazy.negative(3, 5, until, until.plusSeconds(60)), "positive reply, conversation rating elsewhere");
            assertTrue(lazy.negative(6, 8, until, until.plusSeconds(60)), "the thumbs-down on step 7");
            verify(ratings, times(1)).readByConversationCommitted("c1");

            when(ratings.readByConversationCommitted("c2")).thenThrow(new RuntimeException("down"));
            assertThrows(HealthStoreException.class, () -> evaluator.new LazyRatings("c2").negative(0, 9, from, until),
                    "unknown is not \"not negative\": the evaluation fails and is retried");
        }

        @Test
        @DisplayName("origin: the first stored non-api origin up to the session read, else the rows' first non-api origin")
        void originOfConversation() {
            HealthOutcome storedOrigin = new HealthOutcome("c1", 0, "agent", 1, "user", "schedule", false, NOW, NOW, 1, 0, 0, null, null, false,
                    null, null, 0, List.of(), NOW);
            assertEquals("schedule", HealthOutcomeEvaluator.origin(List.of(storedOrigin), 3, List.of()));
            HealthTurn api = turn("c1", 0, NOW, false, false, "u");
            assertEquals("api", HealthOutcomeEvaluator.origin(List.of(), 0, List.of(api)));
        }
    }

    @Test
    @DisplayName("M4: the lag gauge reads how far the watermark is behind")
    void lagGauge() {
        when(outcomes.watermark()).thenReturn(Optional.of(NOW.minusSeconds(90)));
        SimpleMeterRegistry fresh = new SimpleMeterRegistry();
        new HealthOutcomeEvaluator(turns, outcomes, policy, ratings, fence, HealthSettings.defaults(), new HealthMetrics(fresh),
                Clock.fixed(NOW, ZoneOffset.UTC));
        assertEquals(90.0, fresh.get(HealthMetrics.OUTCOME_LAG).gauge().value());
    }
}
