/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureMetrics;
import ai.labs.eddi.engine.gdpr.erasure.IErasureTombstoneStore.Kind;
import ai.labs.eddi.engine.gdpr.erasure.InMemoryErasureTombstoneStore;
import ai.labs.eddi.engine.health.IHealthOutcomeStore.PendingMark;
import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.ratings.ConversationRatingWithdrawn;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("HealthOutcomeEvaluator — rating marks a shutdown could not store are kept and replayed by the next pass")
class HealthOutcomeEvaluatorPendingMarksTest {

    private static final Instant NOW = Instant.parse("2026-11-10T12:00:00Z");

    private IHealthOutcomeStore outcomes;
    private HealthOutcomeEvaluator evaluator;
    private ThreadPoolExecutor executor;
    private SimpleMeterRegistry registry;
    private InMemoryErasureTombstoneStore tombstones;

    @BeforeEach
    void setUp() {
        outcomes = mock(IHealthOutcomeStore.class);
        when(outcomes.feedCursor()).thenReturn(Optional.of(HealthFeedCursor.at(NOW)));
        evaluator = evaluator(null);
    }

    /** An evaluator over {@link #outcomes}, with the erasure guard given. */
    private HealthOutcomeEvaluator evaluator(ErasureGuard guard) {
        registry = new SimpleMeterRegistry();
        HealthOutcomeEvaluator built = new HealthOutcomeEvaluator(mock(IHealthTurnStore.class), outcomes, mock(HealthConfigPolicy.class),
                mock(IConversationRatingStore.class), guard, HealthSettings.defaults(), new HealthMetrics(registry),
                Clock.fixed(NOW, ZoneOffset.UTC));
        if (executor != null) {
            executor.shutdownNow();
        }
        executor = HealthOutcomeEvaluator.newRatingExecutor(10);
        built.ownRatingExecutor(executor);
        built.shutdownGrace(Duration.ofMillis(100));
        return built;
    }

    /** An evaluator with an erasure guard over {@link #tombstones}. */
    private HealthOutcomeEvaluator guarded() {
        tombstones = new InMemoryErasureTombstoneStore();
        return evaluator(new ErasureGuard(tombstones, List.of(), new ErasureMetrics(new SimpleMeterRegistry()), Duration.ofDays(400),
                Duration.ofSeconds(1), Duration.ofMinutes(5), Clock.fixed(NOW, ZoneOffset.UTC)));
    }

    private double overflow(String result) {
        return registry.get(HealthMetrics.RATING_OVERFLOW).tag("result", result).counter().count();
    }

    @AfterEach
    void tearDown() {
        executor.shutdownNow();
    }

    /** Defers the conversations: the store refuses their marks. */
    private void deferWhileTheStoreIsDown(int count) {
        when(outcomes.markDue(anyString(), any(), any())).thenThrow(new HealthStoreException("down", null));
        for (int i = 0; i < count; i++) {
            evaluator.ratingChanged("c" + i, ConversationRating.CONVERSATION_STEP_INDEX, null);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Instant> kept() {
        ArgumentCaptor<Map<String, Instant>> marks = ArgumentCaptor.forClass(Map.class);
        verify(outcomes).savePendingMarks(marks.capture());
        return marks.getValue();
    }

    @Test
    @DisplayName("marks the shutdown could not store are kept in one bulk write, one entry per conversation")
    void shutdownKeepsWhatItCouldNotStore() {
        deferWhileTheStoreIsDown(2);
        evaluator.ratingChanged("c0", ConversationRating.CONVERSATION_STEP_INDEX, null);

        evaluator.stop();

        assertEquals(Map.of("c0", NOW, "c1", NOW), kept());
        // Kept: no longer deferred, so a later drain on this node does not mark them.
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes, never()).markDue(anyString(), any(), any());
    }

    @Test
    @DisplayName("a mark the worker took off the queue but has not started is deferred by a shutdown that cannot wait, and stored by its "
            + "drain")
    void markTakenButNotStartedIsNotLost() throws Exception {
        CountDownLatch taken = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        // The worker holds the mark between taking it from the queue and running it.
        ThreadPoolExecutor stalled = new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(10)) {
            @Override
            protected void beforeExecute(Thread thread, Runnable task) {
                taken.countDown();
                boolean interrupted = false;
                while (true) {
                    try {
                        if (release.await(10, TimeUnit.SECONDS)) {
                            break;
                        }
                    } catch (InterruptedException e) {
                        interrupted = true;
                        continue;
                    }
                    break;
                }
                if (interrupted) {
                    thread.interrupt();
                }
            }
        };
        executor.shutdownNow();
        executor = stalled;
        evaluator.ownRatingExecutor(stalled);
        try {
            evaluator.onRatingWithdrawn(new ConversationRatingWithdrawn("c1", ConversationRating.CONVERSATION_STEP_INDEX));
            assertTrue(taken.await(5, TimeUnit.SECONDS));
            verify(outcomes, never()).markDue(anyString(), any(), any());

            evaluator.stop();

            // Neither queued (shutdownNow returns nothing) nor running: still accounted
            // for.
            verify(outcomes).markDue("c1", null, NOW);
        } finally {
            release.countDown();
        }
    }

    @Test
    @DisplayName("nothing is kept when the drain stored every mark")
    void nothingKeptWhenAllStored() {
        evaluator.stop();
        verify(outcomes, never()).savePendingMarks(anyMap());
    }

    @Test
    @DisplayName("a failed keep leaves the marks deferred, and never throws")
    void failedKeepLeavesThemDeferred() {
        deferWhileTheStoreIsDown(1);
        doThrow(new HealthStoreException("down", null)).when(outcomes).savePendingMarks(anyMap());

        evaluator.stop();

        assertEquals(1.0, overflow(HealthMetrics.RESULT_DROPPED), "lost with the process: counted");
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes).markDue(eq("c0"), isNull(), eq(NOW));
    }

    @Test
    @DisplayName("a drain whose store call blocks during the shutdown is given up after the grace: the shutdown returns in time and keeps "
            + "every mark for the next pass")
    void blockingDrainIsBounded() throws Exception {
        deferWhileTheStoreIsDown(2);
        CountDownLatch release = new CountDownLatch(1);
        // The store hangs now (a socket timeout far beyond the grace).
        doAnswer(inv -> release.await(10, TimeUnit.SECONDS) ? 1L : 0L).when(outcomes).markDue(anyString(), any(), any());
        try {
            long start = System.nanoTime();
            evaluator.stop();
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0, "bounded by the grace");
        } finally {
            release.countDown();
        }

        assertEquals(Map.of("c0", NOW, "c1", NOW), kept());
    }

    @Test
    @DisplayName("GDPR: no mark of a conversation with a tombstone is kept, and it leaves the deferred set: its conversation is gone")
    void tombstonedConversationIsNotKept() {
        evaluator = guarded();
        deferWhileTheStoreIsDown(2);
        tombstones.putTombstones(Kind.CONVERSATION, List.of("c1"), NOW, NOW.plus(Duration.ofDays(400)));

        evaluator.keepDeferredRatings();

        assertEquals(Map.of("c0", NOW), kept());
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes, never()).markDue(anyString(), any(), any());
    }

    @Test
    @DisplayName("GDPR: tombstones that cannot be read keep nothing (fail closed); the marks stay deferred")
    void unreadableTombstonesKeepNothing() {
        evaluator = guarded();
        deferWhileTheStoreIsDown(1);
        tombstones.failReads = true;

        evaluator.keepDeferredRatings();

        verify(outcomes, never()).savePendingMarks(anyMap());
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes).markDue(eq("c0"), isNull(), eq(NOW));
    }

    @Test
    @DisplayName("GDPR: the keep-write is tracked by the drain barrier, so an erasure that starts meanwhile waits for it — even once the "
            + "shutdown stopped waiting")
    void keepIsTrackedByTheDrainBarrier() throws Exception {
        deferWhileTheStoreIsDown(1);
        CountDownLatch writing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> {
            writing.countDown();
            return release.await(10, TimeUnit.SECONDS);
        }).when(outcomes).savePendingMarks(anyMap());
        try {
            evaluator.keepDeferredRatings();
            assertTrue(writing.await(5, TimeUnit.SECONDS));
            assertFalse(evaluator.awaitDrained(Duration.ofMillis(50)), "the keep-write is in flight");
        } finally {
            release.countDown();
        }
        assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
    }

    @Test
    @DisplayName("after the keep, the stored marks are trimmed to their bound across shutdowns; what is trimmed is counted")
    void keptMarksAreTrimmed() throws Exception {
        // A grace long enough that scheduling delay after the keep cannot leave the
        // worker without time for the trim (hangingTrimIsBounded keeps the short one).
        Duration grace = Duration.ofSeconds(5);
        evaluator.shutdownGrace(grace);
        deferWhileTheStoreIsDown(1);
        when(outcomes.trimPendingMarks(eq(HealthOutcomeEvaluator.MAX_PENDING_MARKS_TOTAL), any())).thenReturn(7L);

        evaluator.keepDeferredRatings();

        // The trim runs after the keep was reported; the barrier waits for it.
        assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
        InOrder order = inOrder(outcomes);
        order.verify(outcomes).savePendingMarks(anyMap());
        ArgumentCaptor<Duration> budget = ArgumentCaptor.forClass(Duration.class);
        order.verify(outcomes).trimPendingMarks(eq(HealthOutcomeEvaluator.MAX_PENDING_MARKS_TOTAL), budget.capture());
        assertTrue(budget.getValue().compareTo(Duration.ZERO) > 0, "what is left of the grace: " + budget.getValue());
        assertTrue(budget.getValue().compareTo(grace) <= 0, "never more than the grace: " + budget.getValue());
        assertEquals(7.0, overflow(HealthMetrics.RESULT_TRIMMED));
        assertEquals(Map.of("c0", NOW), kept());
    }

    @Test
    @DisplayName("the shutdown waits for the trim too, within the same grace as the keep")
    void shutdownWaitsForTheTrim() {
        evaluator.shutdownGrace(Duration.ofSeconds(5));
        deferWhileTheStoreIsDown(1);
        AtomicBoolean trimmed = new AtomicBoolean();
        when(outcomes.trimPendingMarks(anyInt(), any())).thenAnswer(inv -> {
            Thread.sleep(200);
            trimmed.set(true);
            return 0L;
        });

        evaluator.keepDeferredRatings();

        assertTrue(trimmed.get(), "returned only once the trim finished");
    }

    @Test
    @DisplayName("a trim that hangs is given up within the keep's grace: one deadline for the write and the trim")
    void hangingTrimIsBounded() throws Exception {
        // Long enough for the worker to reach the trim, short enough to show the bound.
        evaluator.shutdownGrace(Duration.ofSeconds(1));
        deferWhileTheStoreIsDown(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(outcomes.trimPendingMarks(anyInt(), any())).thenAnswer(inv -> {
            entered.countDown();
            return release.await(10, TimeUnit.SECONDS) ? 0L : 0L;
        });
        try {
            long start = System.nanoTime();
            evaluator.keepDeferredRatings();
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0, "bounded by the grace");
            assertEquals(0, entered.getCount(), "the trim was reached");
            assertEquals(1, release.getCount(), "and the shutdown returned while it was still blocked");
        } finally {
            release.countDown();
        }
        assertEquals(Map.of("c0", NOW), kept());
    }

    @Test
    @DisplayName("a pass that finds more than a page of kept marks trims them after its own removals, so the bound does not wait for the "
            + "next shutdown")
    void replayTrimsAFullTable() {
        List<PendingMark> pending = new ArrayList<>();
        for (int i = 0; i <= HealthOutcomeEvaluator.PENDING_MARK_PAGE; i++) {
            pending.add(mark("c" + i, NOW.minusSeconds(10_000 - i)));
        }
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);
        when(outcomes.trimPendingMarks(anyInt(), any())).thenReturn(3L);

        evaluator.replayPendingMarks(null);

        InOrder order = inOrder(outcomes);
        order.verify(outcomes).deletePendingMarks(anyCollection());
        order.verify(outcomes).trimPendingMarks(HealthOutcomeEvaluator.MAX_PENDING_MARKS_TOTAL, HealthOutcomeEvaluator.TRIM_BUDGET);
        assertEquals(3.0, overflow(HealthMetrics.RESULT_TRIMMED));
    }

    @Test
    @DisplayName("the trim of a pass runs within what is left of the pass's deadline")
    void replayTrimRespectsTheDeadline() {
        when(outcomes.pendingMarks(anyInt())).thenReturn(fullPage());
        when(outcomes.trimPendingMarks(anyInt(), any())).thenReturn(0L);

        evaluator.replayPendingMarks(NOW.plusSeconds(7));

        verify(outcomes).trimPendingMarks(HealthOutcomeEvaluator.MAX_PENDING_MARKS_TOTAL, Duration.ofSeconds(7));
    }

    @Test
    @DisplayName("a pass whose deadline has passed does not trim: the next pass, or the next shutdown, does")
    void replayPastItsDeadlineDoesNotTrim() {
        when(outcomes.pendingMarks(anyInt())).thenReturn(fullPage());

        evaluator.replayPendingMarks(NOW);

        verify(outcomes, never()).trimPendingMarks(anyInt(), any());
    }

    private static List<PendingMark> fullPage() {
        List<PendingMark> pending = new ArrayList<>();
        for (int i = 0; i <= HealthOutcomeEvaluator.PENDING_MARK_PAGE; i++) {
            pending.add(mark("c" + i, NOW.minusSeconds(10_000 - i)));
        }
        return pending;
    }

    @Test
    @DisplayName("a pass that finds at most a page of kept marks does not trim: the bound cannot be exceeded")
    void replayDoesNotTrimASmallTable() {
        when(outcomes.pendingMarks(anyInt())).thenReturn(List.of(mark("a", NOW.minusSeconds(60))));

        evaluator.replayPendingMarks(null);

        verify(outcomes, never()).trimPendingMarks(anyInt(), any());
    }

    @Test
    @DisplayName("a trim that fails does not undo the keep")
    void failedTrimKeepsTheMarks() throws Exception {
        // Time enough for the worker to reach the trim after the keep.
        evaluator.shutdownGrace(Duration.ofSeconds(5));
        deferWhileTheStoreIsDown(1);
        when(outcomes.trimPendingMarks(anyInt(), any())).thenThrow(new HealthStoreException("down", null));

        evaluator.keepDeferredRatings();

        assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
        verify(outcomes).trimPendingMarks(anyInt(), any());
        assertEquals(Map.of("c0", NOW), kept());
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes, never()).markDue(anyString(), any(), any());
    }

    @Test
    @DisplayName("a keep that hangs is given up after the shutdown grace: the shutdown goes on; a write that lands later still keeps the "
            + "marks and takes them off the deferred set")
    void hangingKeepIsBounded() throws Exception {
        deferWhileTheStoreIsDown(1);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(inv -> release.await(10, TimeUnit.SECONDS)).when(outcomes).savePendingMarks(anyMap());
        try {
            long start = System.nanoTime();
            evaluator.keepDeferredRatings();
            assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0, "bounded by the grace");
        } finally {
            release.countDown();
        }

        // The late write finishes (the drain barrier tracks it).
        assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
        assertEquals(Map.of("c0", NOW), kept());
        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes, never()).markDue(anyString(), any(), any());
    }

    @Test
    @DisplayName("a shutdown keeps at most the deferred set's bound")
    void keepIsBounded() throws Exception {
        assertEquals(HealthOutcomeEvaluator.MAX_DEFERRED_RATINGS, HealthOutcomeEvaluator.MAX_PENDING_MARKS);
        // This is about the bound, not the grace: give the write thread of a slow
        // runner time to be scheduled.
        evaluator.shutdownGrace(Duration.ofSeconds(5));
        deferWhileTheStoreIsDown(HealthOutcomeEvaluator.MAX_PENDING_MARKS + 5);

        evaluator.keepDeferredRatings();

        assertTrue(evaluator.awaitDrained(Duration.ofSeconds(5)));
        assertEquals(HealthOutcomeEvaluator.MAX_PENDING_MARKS, kept().size());
    }

    @Test
    @DisplayName("the next pass replays the kept marks — every session of each conversation, at the replay's time — and removes them")
    void passReplaysKeptMarks() {
        List<PendingMark> pending = List.of(mark("a", NOW.minusSeconds(60)), mark("b", NOW.minusSeconds(30)));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).markDue("a", null, NOW);
        verify(outcomes).markDue("b", null, NOW);
        verify(outcomes).deletePendingMarks(pending);
    }

    @Test
    @DisplayName("GDPR: the replay drops the kept marks of a tombstoned conversation without marking it")
    void replayDropsTombstonedMarks() {
        evaluator = guarded();
        tombstones.putTombstones(Kind.CONVERSATION, List.of("a"), NOW, NOW.plus(Duration.ofDays(400)));
        List<PendingMark> pending = List.of(mark("a", NOW.minusSeconds(60)), mark("b", NOW.minusSeconds(30)));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);

        evaluator.replayPendingMarks(null);

        verify(outcomes, never()).markDue(eq("a"), any(), any());
        verify(outcomes).markDue("b", null, NOW);
        verify(outcomes).deletePendingMarks(pending);
    }

    @Test
    @DisplayName("GDPR: kept marks whose tombstones cannot be read are not replayed this pass, and stay for the next")
    void replayWaitsForReadableTombstones() {
        evaluator = guarded();
        tombstones.failReads = true;
        when(outcomes.pendingMarks(anyInt())).thenReturn(List.of(mark("a", NOW.minusSeconds(60))));

        evaluator.replayPendingMarks(null);

        verify(outcomes, never()).markDue(anyString(), any(), any());
        verify(outcomes, never()).deletePendingMarks(anyCollection());
    }

    @Test
    @DisplayName("a replay that fails stops there; what it did not replay is kept for the next pass")
    void replayFailureKeepsTheRest() {
        List<PendingMark> pending = List.of(mark("a", NOW.minusSeconds(60)), mark("b", NOW.minusSeconds(30)), mark("c", NOW.minusSeconds(10)));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);
        when(outcomes.markDue(eq("b"), any(), any())).thenThrow(new HealthStoreException("down", null));

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).deletePendingMarks(List.of(pending.get(0)));
        verify(outcomes, never()).markDue(eq("c"), any(), any());
    }

    @Test
    @DisplayName("one pass replays at most a page; the rest wait for the next pass")
    @SuppressWarnings("unchecked")
    void replayIsBounded() {
        List<PendingMark> pending = new ArrayList<>();
        for (int i = 0; i <= HealthOutcomeEvaluator.PENDING_MARK_PAGE; i++) {
            pending.add(mark("c" + i, NOW.minusSeconds(10_000 - i)));
        }
        when(outcomes.pendingMarks(HealthOutcomeEvaluator.PENDING_MARK_PAGE + 1)).thenReturn(pending);

        evaluator.replayPendingMarks(null);

        verify(outcomes, times(HealthOutcomeEvaluator.PENDING_MARK_PAGE)).markDue(anyString(), isNull(), eq(NOW));
        verify(outcomes, never()).markDue(eq("c" + HealthOutcomeEvaluator.PENDING_MARK_PAGE), any(), any());
        ArgumentCaptor<Collection<PendingMark>> removed = ArgumentCaptor.forClass(Collection.class);
        verify(outcomes).deletePendingMarks(removed.capture());
        assertEquals(HealthOutcomeEvaluator.PENDING_MARK_PAGE, removed.getValue().size());
    }

    @Test
    @DisplayName("the replay removes the entries it read with their revisions, so the store can keep one that was kept again meanwhile")
    void replayRemovesTheRevisionsItRead() {
        List<PendingMark> pending = List.of(new PendingMark("a", NOW.minusSeconds(60), "r1"), new PendingMark("b", NOW.minusSeconds(30), null));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);

        evaluator.replayPendingMarks(null);

        verify(outcomes).deletePendingMarks(pending);
    }

    @Test
    @DisplayName("kept marks that cannot be read leave the pass to go on with the due sessions")
    void unreadableKeptMarksDoNotStopThePass() {
        when(outcomes.pendingMarks(anyInt())).thenThrow(new HealthStoreException("down", null));

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).findDue(any(), anyInt());
        verify(outcomes, never()).deletePendingMarks(anyCollection());
    }

    private static PendingMark mark(String conversationId, Instant at) {
        return new PendingMark(conversationId, at, "rev-" + conversationId);
    }
}
