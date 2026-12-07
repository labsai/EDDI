/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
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

    @BeforeEach
    void setUp() {
        IHealthTurnStore turns = mock(IHealthTurnStore.class);
        outcomes = mock(IHealthOutcomeStore.class);
        HealthConfigPolicy policy = mock(HealthConfigPolicy.class);
        when(outcomes.feedCursor()).thenReturn(Optional.of(HealthFeedCursor.at(NOW)));
        evaluator = new HealthOutcomeEvaluator(turns, outcomes, policy, mock(IConversationRatingStore.class), null, HealthSettings.defaults(),
                new HealthMetrics(new SimpleMeterRegistry()), Clock.fixed(NOW, ZoneOffset.UTC));
        executor = HealthOutcomeEvaluator.newRatingExecutor(10);
        evaluator.ownRatingExecutor(executor);
        evaluator.shutdownGrace(Duration.ofMillis(100));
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

        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes).markDue(eq("c0"), isNull(), eq(NOW));
    }

    @Test
    @DisplayName("a keep that hangs is given up after the shutdown grace: the shutdown goes on and the marks stay deferred")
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

        reset(outcomes);
        evaluator.drainDeferredRatings();
        verify(outcomes).markDue(eq("c0"), isNull(), eq(NOW));
    }

    @Test
    @DisplayName("a shutdown keeps at most the deferred set's bound")
    void keepIsBounded() {
        assertEquals(HealthOutcomeEvaluator.MAX_DEFERRED_RATINGS, HealthOutcomeEvaluator.MAX_PENDING_MARKS);
        deferWhileTheStoreIsDown(HealthOutcomeEvaluator.MAX_PENDING_MARKS + 5);

        evaluator.keepDeferredRatings();

        assertEquals(HealthOutcomeEvaluator.MAX_PENDING_MARKS, kept().size());
    }

    @Test
    @DisplayName("the next pass replays the kept marks — every session of each conversation, at the replay's time — and removes them")
    void passReplaysKeptMarks() {
        Map<String, Instant> pending = new LinkedHashMap<>();
        pending.put("a", NOW.minusSeconds(60));
        pending.put("b", NOW.minusSeconds(30));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).markDue("a", null, NOW);
        verify(outcomes).markDue("b", null, NOW);
        verify(outcomes).deletePendingMarks(pending);
    }

    @Test
    @DisplayName("a replay that fails stops there; what it did not replay is kept for the next pass")
    void replayFailureKeepsTheRest() {
        Map<String, Instant> pending = new LinkedHashMap<>();
        pending.put("a", NOW.minusSeconds(60));
        pending.put("b", NOW.minusSeconds(30));
        pending.put("c", NOW.minusSeconds(10));
        when(outcomes.pendingMarks(anyInt())).thenReturn(pending);
        when(outcomes.markDue(eq("b"), any(), any())).thenThrow(new HealthStoreException("down", null));

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).deletePendingMarks(Map.of("a", NOW.minusSeconds(60)));
        verify(outcomes, never()).markDue(eq("c"), any(), any());
    }

    @Test
    @DisplayName("one pass replays at most a page; the rest wait for the next pass")
    @SuppressWarnings("unchecked")
    void replayIsBounded() {
        Map<String, Instant> pending = new LinkedHashMap<>();
        for (int i = 0; i <= HealthOutcomeEvaluator.PENDING_MARK_PAGE; i++) {
            pending.put("c" + i, NOW.minusSeconds(10_000 - i));
        }
        when(outcomes.pendingMarks(HealthOutcomeEvaluator.PENDING_MARK_PAGE + 1)).thenReturn(pending);

        evaluator.replayPendingMarks(null);

        verify(outcomes, times(HealthOutcomeEvaluator.PENDING_MARK_PAGE)).markDue(anyString(), isNull(), eq(NOW));
        verify(outcomes, never()).markDue(eq("c" + HealthOutcomeEvaluator.PENDING_MARK_PAGE), any(), any());
        ArgumentCaptor<Map<String, Instant>> removed = ArgumentCaptor.forClass(Map.class);
        verify(outcomes).deletePendingMarks(removed.capture());
        assertEquals(HealthOutcomeEvaluator.PENDING_MARK_PAGE, removed.getValue().size());
    }

    @Test
    @DisplayName("kept marks that cannot be read leave the pass to go on with the due sessions")
    void unreadableKeptMarksDoNotStopThePass() {
        when(outcomes.pendingMarks(anyInt())).thenThrow(new HealthStoreException("down", null));

        evaluator.run(NOW.plusSeconds(60));

        verify(outcomes).findDue(any(), anyInt());
        verify(outcomes, never()).deletePendingMarks(anyMap());
    }
}
