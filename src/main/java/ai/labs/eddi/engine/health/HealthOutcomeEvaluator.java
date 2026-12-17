/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health;

import ai.labs.eddi.engine.gdpr.erasure.DrainBarrier;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.Admission;
import ai.labs.eddi.engine.health.HealthConfigPolicy.Resolved;
import ai.labs.eddi.engine.health.IHealthOutcomeStore.PendingMark;
import ai.labs.eddi.engine.health.model.ConversationActivity;
import ai.labs.eddi.engine.health.model.HealthEvent;
import ai.labs.eddi.engine.health.model.HealthFeedCursor;
import ai.labs.eddi.engine.health.model.HealthOutcome;
import ai.labs.eddi.engine.health.model.HealthOutcomeRevision;
import ai.labs.eddi.engine.health.model.HealthTurn;
import ai.labs.eddi.engine.ratings.ConversationRatingSaved;
import ai.labs.eddi.engine.ratings.ConversationRatingWithdrawn;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import ai.labs.eddi.engine.ratings.model.ConversationRating;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The outcome evaluation — the first step of every {@code health-rollup} pass
 * ({@link HealthRollupService}), run under the same schedule claim, so one node
 * evaluates at a time and no second system job, claim or lease is needed. It
 * reads only turn rows and ratings, never conversation memory, and writes
 * {@link IHealthOutcomeStore} rows through {@link HealthSessionEvaluator}.
 * <p>
 * Per pass, in this order:
 * <ol>
 * <li><b>due sessions</b> — sessions whose window has closed since they were
 * judged ({@code dueAt}), and those a rating (saved or withdrawn) made due — at
 * most half of the pass's time, so they are never starved by a backfill. A due
 * session whose evaluation fails is made due again later
 * ({@link #DUE_RETRY_MIN} up to {@link #DUE_RETRY_MAX}, growing with the time
 * since it was last judged), so failing sessions cannot fill every pass's page.
 * Rating marks that could not be stored on arrival are stored first, then those
 * a shutdown kept for this pass ({@link #replayPendingMarks});</li>
 * <li><b>the incremental feed</b> — conversations with turn rows captured up to
 * one minute ago, paged by each conversation's newest capture (then its id),
 * oldest first. Where it stands is a persisted {@link HealthFeedCursor} of two
 * such (capture, conversation) pairs, so a pass can stop anywhere — even inside
 * a run of conversations sharing one capture time — and the next resumes right
 * after the last conversation read, without a gap or a restart:
 * <ul>
 * <li>the <b>replay</b> re-reads what the forward feed already read, from
 * {@code eddi.health.outcome-feed-overlap} (15 minutes) behind its watermark.
 * Rows are ordered by their <em>capture</em> time, set on the turn's node
 * before the row waits on that node's health queue, so a row can reach the
 * store after the watermark passed its capture time; the replay catches a row
 * that late (the evaluation is idempotent). A row later than that carries the
 * turn store's late-write stamp and is ordered by when it was written instead
 * ({@link IHealthTurnStore#conversationsUpdatedBetween}), so the forward feed
 * still reaches it. It gets at most half of the pass's time and conversations;
 * what it does not reach it resumes next pass from its own position, instead of
 * being skipped;</li>
 * <li>the <b>forward feed</b> then reads on from the watermark. While a replay
 * is pending, the stored watermark is kept within one overlap of it, so the
 * replay never trails it by more than that — and since the replay's own
 * position only moves on, the feed keeps moving too.</li>
 * </ul>
 * The first pass starts at the turn-row retention, so turns recorded before
 * outcomes existed are judged too, a bounded batch per pass: each forward query
 * reads at most {@link #BACKFILL_WINDOW} past where it starts, so no page
 * groups more than that window's rows however far behind the cursor is.</li>
 * </ol>
 * A conversation whose evaluation fails, in either part, sets the replay's
 * position back to its capture time, so the next passes retry it however far
 * the forward feed has got — for at most {@link #MAX_RETRY} from its first
 * failure, then it is given up (a WARN; its next change or due time evaluates
 * it again). The node that saw a failure also retries it directly at the start
 * of the replay, so a later failure is retried even while the replay, restarted
 * at the earliest one, does not reach it. A failure is any store that cannot be
 * read — turn rows, outcomes, the agent's {@code healthConfig}, the ratings —
 * so no session is judged on what was merely unavailable.
 * <p>
 * Per conversation it reads the turn rows of a <em>range of steps</em>, oldest
 * first: from the latest stored session on (the feed), or one stored session's
 * own range up to the next stored session (a due session). Earlier sessions are
 * closed and keep their rows. Sessions are keyed by the step they genuinely
 * start at; a stored session whose first turns the retention removed keeps its
 * key. At most {@link #MAX_RANGE_TURNS} rows are read; when a range is longer,
 * its last (incomplete) session is left as stored. When that session is the
 * whole range (one session of more than {@link #MAX_RANGE_TURNS} rows), it is
 * not rewritten from a partial read, and a due one is put
 * {@link #DUE_RETRY_MAX} back ({@link #holdOverlong}). Sessions no longer found
 * in the range read (an undo removed a session's first turn) are deleted —
 * never one outside it. When every turn of the range was undone, the previous
 * stored session is judged again instead.
 * <p>
 * GDPR: the evaluation is part of Agent Health's async writer of the erasure
 * guarantee ({@link HealthErasureWriter}). Every evaluation runs through a
 * {@link DrainBarrier} ({@link #awaitDrained}), so an erasure or a permanent
 * conversation delete waits for the ones in flight; before writing it asks
 * {@link ErasureGuard#beforeWrite} and writes nothing of a tombstoned
 * conversation, or of an erased user's turns captured before the erasure; right
 * after the write (also a failed one) it calls {@link ErasureGuard#afterWrite}
 * for each session written, which removes it again — or records a durable
 * pending removal — when an erasure started meanwhile. The shutdown's write of
 * the rating marks it keeps for the next pass ({@link #keepDeferredRatings}) is
 * fenced the same way: tracked by the barrier, and it keeps no mark of a
 * tombstoned conversation; the replay drops such marks too.
 */
@ApplicationScoped
public class HealthOutcomeEvaluator {

    private static final Logger LOGGER = Logger.getLogger(HealthOutcomeEvaluator.class);

    /** Rows younger than this are left for the next pass. */
    static final Duration GRACE = Duration.ofMinutes(1);
    /**
     * How long, from its first failure, a failed conversation is retried by the
     * feed's replay.
     */
    static final Duration MAX_RETRY = Duration.ofHours(1);
    /** Conversations read per page of the feed. */
    static final int FEED_PAGE = 500;
    /**
     * How far one forward feed query reads past where it starts: the bound of a
     * backfill page, however far behind the cursor is (see {@code feed}).
     */
    static final Duration BACKFILL_WINDOW = Duration.ofDays(1);
    /** Due sessions read per pass. */
    static final int DUE_PAGE = 1_000;
    /** The most conversations one pass evaluates. */
    static final int MAX_CONVERSATIONS = 5_000;
    /** The most turn rows read for one range of a conversation. */
    static final int MAX_RANGE_TURNS = 10_000;
    /** A rating below this normalised score is negative. */
    static final double NEGATIVE_RATING_BELOW = 0.5;
    /**
     * The shortest wait before a due session whose evaluation failed is looked at
     * again; the wait grows with the time since its last successful evaluation, up
     * to {@link #DUE_RETRY_MAX}.
     */
    static final Duration DUE_RETRY_MIN = Duration.ofMinutes(15);
    /** The longest wait before a failed due session is looked at again. */
    static final Duration DUE_RETRY_MAX = Duration.ofHours(6);

    /** What one pass did. */
    public record Result(int conversations, int sessions, int failed) {
        public boolean isEmpty() {
            return conversations == 0 && failed == 0;
        }
    }

    private final IHealthTurnStore turnStore;
    private final IHealthOutcomeStore outcomeStore;
    private final HealthConfigPolicy configPolicy;
    private final IConversationRatingStore ratingStore;
    /** The erasure guarantee; null only in tests (everything is allowed). */
    private final ErasureGuard erasureGuard;
    /**
     * Every evaluation runs through it: the drain barrier of
     * {@link HealthErasureWriter}.
     */
    private final DrainBarrier barrier = new DrainBarrier();
    private final HealthSettings settings;
    private final HealthMetrics metrics;
    private final Clock clock;

    /** Rating marks waiting on the hand-off thread. */
    static final int RATING_QUEUE = 1_000;
    /** The most conversations a full hand-off queue defers. */
    static final int MAX_DEFERRED_RATINGS = 10_000;
    /** At most one WARN about lost rating marks per this long. */
    static final Duration RATING_WARN_INTERVAL = Duration.ofMinutes(1);
    /**
     * How long a graceful shutdown waits for the hand-off queue to run out, and
     * then for the marks it could not run to be stored.
     */
    static final Duration SHUTDOWN_GRACE = Duration.ofSeconds(5);
    /**
     * The most rating marks a shutdown keeps in the store for the next pass — the
     * size of {@link #deferredRatings}, so it is never what drops one.
     */
    static final int MAX_PENDING_MARKS = MAX_DEFERRED_RATINGS;
    /** The most kept rating marks one pass replays; the rest wait for the next. */
    static final int PENDING_MARK_PAGE = 1_000;
    /**
     * The most rating marks kept in the store across shutdowns: each shutdown keeps
     * at most {@link #MAX_PENDING_MARKS}, and then trims the stored ones to this
     * bound, the oldest first ({@link IHealthOutcomeStore#trimPendingMarks}), so
     * repeated shutdowns while no pass replays them cannot grow the table without
     * bound. Five shutdowns' worth; a trimmed mark is counted
     * ({@code eddi.health.outcomes.rating.overflow{result=trimmed}}) and its
     * session keeps its outcome until it is judged again.
     */
    static final int MAX_PENDING_MARKS_TOTAL = 50_000;
    /**
     * The longest a trim of the kept rating marks may take when nothing else bounds
     * it (a replay without a deadline); otherwise what is left of the pass's, or
     * the shutdown's, time.
     */
    static final Duration TRIM_BUDGET = Duration.ofSeconds(30);

    /**
     * Where rating events are handed off: the rating request must never wait for
     * Agent Health. One thread, a bounded queue. A mark the full queue refuses, or
     * the store fails to take, is not dropped: its conversation is deferred
     * ({@link #deferredRatings}) and marked — every session, as a withdrawal is —
     * by the hand-off thread once it catches up, or by the next pass on this node.
     * A closed session has no next change to be judged again with, so a dropped
     * mark would have left a rating out of its outcome for good.
     */
    private Executor ratingExecutor;
    /**
     * Conversations whose rating mark the full queue refused, coalesced and bounded
     * ({@link #MAX_DEFERRED_RATINGS}); only beyond that is a mark lost — counted
     * and logged. Each deferral stamps the entry with a new generation, and the
     * drain removes an entry only while it still holds the generation the drain
     * read before marking: a rating deferred again while the mark was being stored
     * (after a pass had already judged and cleared it) keeps its entry.
     */
    private final Map<String, Long> deferredRatings = new ConcurrentHashMap<>();
    private final AtomicLong deferredRatingGeneration = new AtomicLong();
    private final AtomicLong ratingsLostSinceWarn = new AtomicLong();
    private final AtomicReference<Instant> lastRatingWarn = new AtomicReference<>();
    private ExecutorService ownedExecutor;
    /**
     * Every rating mark the hand-off accepted and has not yet stored or deferred —
     * queued, taken off the queue but not started, or running. Added before the
     * mark is handed to the executor, removed once its task returned (the store
     * took it, or it deferred itself): a shutdown that cannot wait defers what is
     * still here, so no step of the hand-off leaves a window where a mark is
     * nowhere.
     */
    private final Set<RatingMark> acceptedMarks = ConcurrentHashMap.newKeySet();
    /** {@link #SHUTDOWN_GRACE}, shortened by tests. */
    private Duration shutdownGrace = SHUTDOWN_GRACE;
    /**
     * The matched business events (H5) — they decide outcomes above everything
     * else. Field-injected and null-checked: tests build this class by hand.
     */
    @Inject
    Instance<IHealthEventStore> eventStore;
    /**
     * The failure the direct retries took last, where the next pass's retries start
     * after.
     */
    private volatile String lastRetried;
    /**
     * When the feed first failed to evaluate a conversation, by this node's clock:
     * the retry limit runs from then, not from the turn's capture, so a backfilled
     * turn captured days ago is retried as long as a fresh one. Bounded and per
     * node — on another node the limit starts again, which only retries longer.
     */
    private final Cache<String, FeedFailure> feedFailures = Caffeine.newBuilder().maximumSize(10_000).expireAfterWrite(MAX_RETRY.multipliedBy(2))
            .build();
    /**
     * Over-long sessions already warned about, so the WARN is daily, not per pass.
     */
    private final Cache<String, Boolean> overlongWarned = Caffeine.newBuilder().maximumSize(1_000).expireAfterWrite(Duration.ofDays(1)).build();
    /** {@link #MAX_RANGE_TURNS}, lowered by tests. */
    private int maxRangeTurns = MAX_RANGE_TURNS;
    /** {@link #FEED_PAGE}, lowered by tests. */
    private int feedPage = FEED_PAGE;
    /** {@link #MAX_CONVERSATIONS} for the feed, lowered by tests. */
    private int maxConversations = MAX_CONVERSATIONS;

    @Inject
    public HealthOutcomeEvaluator(IHealthTurnStore turnStore, IHealthOutcomeStore outcomeStore, HealthConfigPolicy configPolicy,
            IConversationRatingStore ratingStore, ErasureGuard erasureGuard, HealthSettings settings, HealthMetrics metrics) {
        this(turnStore, outcomeStore, configPolicy, ratingStore, erasureGuard, settings, metrics, Clock.systemUTC());
        ThreadPoolExecutor executor = newRatingExecutor(RATING_QUEUE);
        this.ownedExecutor = executor;
        this.ratingExecutor = executor;
    }

    /**
     * The rating hand-off: one thread and a bounded queue that <em>refuses</em> a
     * task when full ({@code AbortPolicy}, the default) — {@link #handOff} defers
     * what it refuses, where a discarding policy lost it without a trace.
     */
    static ThreadPoolExecutor newRatingExecutor(int queueSize) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queueSize), r -> {
            Thread thread = new Thread(r, "health-outcome-ratings");
            thread.setDaemon(true);
            return thread;
        });
    }

    HealthOutcomeEvaluator(IHealthTurnStore turnStore, IHealthOutcomeStore outcomeStore, HealthConfigPolicy configPolicy,
            IConversationRatingStore ratingStore, ErasureGuard erasureGuard, HealthSettings settings, HealthMetrics metrics, Clock clock) {
        this.turnStore = turnStore;
        this.outcomeStore = outcomeStore;
        this.configPolicy = configPolicy;
        this.ratingStore = ratingStore;
        this.erasureGuard = erasureGuard;
        this.settings = settings;
        this.metrics = metrics;
        this.clock = clock;
        this.ratingExecutor = Runnable::run;
        metrics.registerOutcomeLag(outcomeStore, clock);
    }

    /** For tests: where rating events are handed off. */
    void ratingExecutor(Executor executor) {
        this.ratingExecutor = executor;
    }

    /** For tests: a hand-off executor this evaluator owns, and stops. */
    void ownRatingExecutor(ExecutorService executor) {
        this.ownedExecutor = executor;
        this.ratingExecutor = executor;
    }

    /** For tests: how long a graceful shutdown waits. */
    void shutdownGrace(Duration grace) {
        this.shutdownGrace = grace;
    }

    /** For tests: the most turn rows read for one range. */
    void maxRangeTurns(int max) {
        this.maxRangeTurns = max;
    }

    /** For tests: conversations read per page of the feed. */
    void feedPage(int size) {
        this.feedPage = size;
    }

    /** For tests: the most conversations one pass evaluates. */
    void maxConversations(int max) {
        this.maxConversations = max;
    }

    /**
     * A graceful shutdown keeps the rating marks it accepted: a mark still queued
     * is not in {@link #deferredRatings}, and a final session it would have marked
     * has no due time to be judged again by. The queue gets {@link #SHUTDOWN_GRACE}
     * to run out; every accepted mark it could not finish ({@link #acceptedMarks}:
     * still queued, taken but not started, or interrupted) is deferred, and every
     * deferred mark is then stored — on a thread of its own, waited for at most
     * another {@link #SHUTDOWN_GRACE}, stopping at the first store failure: one
     * store call that blocks (a driver timeout far beyond the grace) cannot hold
     * the shutdown up. What is still deferred then is kept in the store in one bulk
     * write ({@link IHealthOutcomeStore#savePendingMarks}, at most
     * {@link #MAX_PENDING_MARKS}, waited for at most another
     * {@link #SHUTDOWN_GRACE}), and the next outcome pass on any node replays it.
     * The drain may still run while the keep writes: each removes a mark only while
     * it holds the generation it read, and a mark both stored and kept is merely
     * replayed once more (a mark is idempotent). Only a mark that this write too
     * could not store is lost with the process (counted as {@code dropped}, with a
     * WARN): the session keeps its outcome until it is judged again.
     */
    @PreDestroy
    void stop() {
        if (ownedExecutor == null) {
            return;
        }
        boolean interrupted = false;
        ownedExecutor.shutdown();
        boolean drained = false;
        try {
            drained = ownedExecutor.awaitTermination(shutdownGrace.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (!drained) {
            ownedExecutor.shutdownNow();
            // Not only what shutdownNow returns: a mark the worker took off the queue but
            // has not started is in neither that list nor running yet.
            for (RatingMark mark : List.copyOf(acceptedMarks)) {
                deferRating(mark.conversationId());
            }
        }
        // Bounded by the wall clock, not by the deadline the drain checks between
        // marks: a markDue that blocks never gets back to that check.
        Thread drain = daemon("health-drain-rating-marks", () -> drainDeferredRatings(clock.instant().plus(shutdownGrace)));
        try {
            drain.join(shutdownGrace.toMillis());
        } catch (InterruptedException e) {
            interrupted = true;
        }
        if (drain.isAlive()) {
            LOGGER.warnf("Agent Health could not store the deferred rating marks within %s; they are kept for the next pass", shutdownGrace);
        }
        keepDeferredRatings();
        int lost = deferredRatings.size();
        if (lost > 0) {
            metrics.ratingMarkOverflow(HealthMetrics.RESULT_DROPPED, lost);
            LOGGER.warnf("Agent Health stopped with %d rating mark(s) it could not store; those sessions keep their outcome until they are "
                    + "judged again", lost);
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /** Starts {@code task} on a new daemon thread. */
    private static Thread daemon(String name, Runnable task) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /**
     * Keeps the deferred rating marks in the store for the next pass, in one bulk
     * write, and removes those it kept from {@link #deferredRatings} (each only
     * while it holds the generation read here). At most {@link #MAX_PENDING_MARKS};
     * more are left deferred, and lost with the process. The write gets at most the
     * shutdown grace; a store failure or a write that does not finish in time
     * leaves them deferred. Never throws.
     * <p>
     * GDPR: the write is a task of the evaluator's {@link DrainBarrier}, so an
     * erasure or a permanent conversation delete that starts meanwhile waits for it
     * before it deletes (and so deletes the marks it wrote, which its verification
     * counts). Inside that task, before writing, it reads the conversation
     * tombstones of all the marks in one batch
     * ({@link ErasureGuard#erasedConversations}) and keeps none of a tombstoned
     * conversation — those leave the deferred set: their conversation is gone. A
     * tombstone read that fails keeps nothing (fail closed, as
     * {@link ErasureGuard#beforeWrite}). Once the marks are stored, the stored ones
     * are trimmed to {@link #MAX_PENDING_MARKS_TOTAL}, within the same grace as the
     * write (one deadline for both); a trim that fails or is late does not undo the
     * keep, and the next pass that finds more than a page of kept marks trims them
     * again ({@link #replayPendingMarks}).
     */
    void keepDeferredRatings() {
        if (deferredRatings.isEmpty()) {
            return;
        }
        Instant now = clock.instant();
        Map<String, Long> kept = new LinkedHashMap<>();
        for (Map.Entry<String, Long> deferred : deferredRatings.entrySet()) {
            if (kept.size() >= MAX_PENDING_MARKS) {
                break;
            }
            kept.put(deferred.getKey(), deferred.getValue());
        }
        // Bounded like the drain: a store that hangs must not hold the shutdown up for
        // the driver's own timeout. A write that finishes after the wait still keeps
        // its marks, and takes them off the deferred set. The write and the trim after
        // it share one deadline.
        long deadline = System.nanoTime() + shutdownGrace.toNanos();
        CompletableFuture<Integer> saved = new CompletableFuture<>();
        CompletableFuture<Long> trimmed = new CompletableFuture<>();
        try {
            barrier.execute(runnable -> daemon("health-keep-rating-marks", runnable), () -> keepTracked(kept, now, deadline, saved, trimmed));
        } catch (RuntimeException e) {
            LOGGER.warnf("Agent Health could not keep %d rating mark(s) for the next pass: %s", kept.size(), sanitize(e.getMessage()));
            return;
        }
        int written;
        try {
            written = saved.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            LOGGER.warnf("Agent Health could not keep %d rating mark(s) for the next pass: %s", kept.size(), sanitize(cause.getMessage()));
            return;
        } catch (TimeoutException e) {
            LOGGER.warnf("Agent Health could not keep %d rating mark(s) for the next pass within %s", kept.size(), shutdownGrace);
            return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warnf("Agent Health was interrupted keeping %d rating mark(s) for the next pass", kept.size());
            return;
        }
        if (written > 0) {
            LOGGER.infof("Agent Health kept %d rating mark(s) it could not store before stopping; the next outcome pass replays them", written);
        }
        try {
            trimmed.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            LOGGER.warnf("Agent Health could not trim the kept rating marks within %s; the next pass that finds more than %d trims them",
                    shutdownGrace, PENDING_MARK_PAGE);
        } catch (ExecutionException e) {
            // Not thrown: the trim logs its own failure.
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * The body of {@link #keepDeferredRatings}, a task of the drain barrier: the
     * tombstone check, the write, then the trim. Completes {@code saved} with the
     * number of marks written — before the trim — or exceptionally when it kept
     * nothing; completes {@code trimmed} with the number trimmed once the trim
     * returned (0 when it failed, or did not run because nothing was kept).
     */
    private void keepTracked(Map<String, Long> kept, Instant now, long deadline, CompletableFuture<Integer> saved, CompletableFuture<Long> trimmed) {
        try {
            Set<String> erased;
            try {
                erased = erasureGuard == null ? Set.of() : erasureGuard.erasedConversations(kept.keySet());
            } catch (RuntimeException e) {
                // Fail closed: the mark of a conversation deleted meanwhile must not be
                // written back after its delete.
                throw new HealthStoreException("The erasure tombstones of the rating marks could not be read", e);
            }
            Map<String, Instant> marks = new LinkedHashMap<>();
            kept.forEach((conversationId, generation) -> {
                if (erased.contains(conversationId)) {
                    // Erased or deleted: nothing of the conversation is kept.
                    deferredRatings.remove(conversationId, generation);
                } else {
                    marks.put(conversationId, now);
                }
            });
            if (!marks.isEmpty()) {
                outcomeStore.savePendingMarks(marks);
            }
            marks.keySet().forEach(conversationId -> deferredRatings.remove(conversationId, kept.get(conversationId)));
            saved.complete(marks.size());
        } catch (RuntimeException e) {
            saved.completeExceptionally(e);
            trimmed.complete(0L);
            return;
        }
        long removed = 0;
        try {
            // Within what is left of the shutdown's grace: the waiter gives up then, and
            // a trim still running after it would only hold the store up.
            removed = trimPendingMarks(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
        } finally {
            trimmed.complete(removed);
        }
    }

    /**
     * Trims the stored rating marks to {@link #MAX_PENDING_MARKS_TOTAL} within
     * {@code budget}, counting and logging what it removed. A budget already spent
     * skips the trim. Never throws.
     *
     * @return how many were removed (0 when the trim failed or was skipped)
     */
    private long trimPendingMarks(Duration budget) {
        if (budget.isZero() || budget.isNegative()) {
            LOGGER.debugf("No time was left to trim the rating marks kept for the next pass; the next pass that finds more than %d, or the "
                    + "next shutdown, trims them", PENDING_MARK_PAGE);
            return 0;
        }
        try {
            long trimmed = outcomeStore.trimPendingMarks(MAX_PENDING_MARKS_TOTAL, budget);
            if (trimmed > 0) {
                metrics.ratingMarkOverflow(HealthMetrics.RESULT_TRIMMED, trimmed);
                LOGGER.warnf("Agent Health removed the %d oldest rating mark(s) kept by earlier shutdowns: at most %d are kept; those sessions "
                        + "keep their outcome until they are judged again", trimmed, MAX_PENDING_MARKS_TOTAL);
            }
            return trimmed;
        } catch (RuntimeException e) {
            LOGGER.warnf("Agent Health could not trim the rating marks kept for the next pass; the next pass that finds more than %d, or the "
                    + "next shutdown, tries again: %s", PENDING_MARK_PAGE, sanitize(e.getMessage()));
            return 0;
        }
    }

    /**
     * Replays the rating marks a shutdown kept ({@link #keepDeferredRatings}), on
     * whichever node runs the pass: each marks every session of its conversation
     * for another look, as a deferred mark does, at the time of the replay — after
     * the rating was stored, so an evaluation that started before it cannot clear
     * it. At most {@link #PENDING_MARK_PAGE} per pass, oldest first; the rest wait
     * for the next pass. The replayed ones are removed — only while each is still
     * the entry read (its revision, and a time not after the one read: see
     * {@link IHealthOutcomeStore#deletePendingMarks}), so one kept again meanwhile,
     * even by a node whose clock is behind, is replayed again. A mark whose
     * conversation is gone matches no session and is just removed. A mark whose
     * conversation has a tombstone (erased or permanently deleted — read for the
     * whole page at once) is removed without a mark; when the tombstones cannot be
     * read the replay waits for the next pass. At the first store failure the
     * replay stops; what it did not remove is replayed again (a mark is
     * idempotent). When it found more than a page, it then trims the kept marks to
     * {@link #MAX_PENDING_MARKS_TOTAL} — after its own removals, so the oldest it
     * just replayed are not what the trim takes — so the bound holds even when the
     * shutdown's trim failed or was late; below a page the bound cannot be exceeded
     * and no trim runs. The trim runs within what is left of {@code deadline} (at
     * most {@link #TRIM_BUDGET}); when none is left, it waits for the next pass.
     * Never throws.
     */
    void replayPendingMarks(Instant deadline) {
        List<PendingMark> pending;
        try {
            pending = outcomeStore.pendingMarks(PENDING_MARK_PAGE + 1);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the kept Agent Health rating marks; the next pass retries: %s", sanitize(e.getMessage()));
            return;
        }
        if (pending.isEmpty()) {
            return;
        }
        Set<String> erased;
        try {
            erased = erasureGuard == null
                    ? Set.of()
                    : erasureGuard.erasedConversations(pending.stream().map(PendingMark::conversationId).collect(Collectors.toSet()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not check the kept Agent Health rating marks against the erasure tombstones; the next pass retries: %s",
                    sanitize(e.getMessage()));
            return;
        }
        boolean more = pending.size() > PENDING_MARK_PAGE;
        List<PendingMark> replayed = new ArrayList<>();
        for (PendingMark mark : pending) {
            if (replayed.size() >= PENDING_MARK_PAGE || deadline != null && !clock.instant().isBefore(deadline)) {
                more = true;
                break;
            }
            if (erased.contains(mark.conversationId())) {
                // Its conversation was erased or deleted: dropped, never marked.
                replayed.add(mark);
                continue;
            }
            try {
                outcomeStore.markDue(mark.conversationId(), null, clock.instant());
            } catch (RuntimeException e) {
                more = true;
                LOGGER.debugf("Could not replay the kept Agent Health rating marks; the next pass retries: %s", sanitize(e.getMessage()));
                break;
            }
            replayed.add(mark);
        }
        try {
            outcomeStore.deletePendingMarks(replayed);
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not remove the replayed Agent Health rating marks; they are replayed again: %s", sanitize(e.getMessage()));
        }
        if (!replayed.isEmpty()) {
            LOGGER.infof("Agent Health replayed %d rating mark(s) kept by a shutdown%s", replayed.size(),
                    more ? "; more are left for the next pass" : "");
        }
        if (pending.size() > PENDING_MARK_PAGE) {
            // Within the replay's deadline, like the replay itself: the pass's other
            // stages share what is left.
            trimPendingMarks(deadline == null ? TRIM_BUDGET : min(TRIM_BUDGET, Duration.between(clock.instant(), deadline)));
        }
    }

    private static Duration min(Duration a, Duration b) {
        return a.compareTo(b) <= 0 ? a : b;
    }

    /**
     * An accepted rating mark, with the conversation it marks: what a shutdown that
     * cannot wait for it defers. Equal only to itself — two marks of one
     * conversation are tracked apart.
     */
    private final class RatingMark implements Runnable {
        private final String conversationId;
        private final Runnable task;

        RatingMark(String conversationId, Runnable task) {
            this.conversationId = conversationId;
            this.task = task;
        }

        String conversationId() {
            return conversationId;
        }

        @Override
        public void run() {
            try {
                task.run();
            } finally {
                // Stored, or deferred by the task itself.
                acceptedMarks.remove(this);
            }
            drainDeferredRatings();
        }
    }

    /** One pass, stopping at {@code deadline}. Never throws. */
    public Result run(Instant deadline) {
        int[] done = {0, 0, 0};
        Instant start = clock.instant();
        // Due sessions first, within half of the time: windows close and ratings are
        // re-checked even while a backfill fills the feed.
        Instant dueDeadline = start.plus(Duration.between(start, deadline).dividedBy(2));
        drainDeferredRatings(dueDeadline);
        replayPendingMarks(dueDeadline);
        try {
            due(dueDeadline, done);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read the due Agent Health sessions; the next pass retries: %s", sanitize(e.getMessage()));
        }
        try {
            feed(deadline, done);
        } catch (RuntimeException e) {
            LOGGER.warnf("The Agent Health outcome feed failed; the next pass resumes from the same cursor: %s", sanitize(e.getMessage()));
        }
        metrics.outcomesEvaluated(done[1], done[2]);
        return new Result(done[0], done[1], done[2]);
    }

    private void feed(Instant deadline, int[] done) {
        Instant now = clock.instant();
        Instant until = now.minus(GRACE);
        Instant oldest = now.minus(settings.factsRetention());
        Duration overlap = settings.outcomeFeedOverlap();
        // The cursor as stored (none before the first pass): the write at the end is
        // conditional on it, so a pass that outlived its schedule claim cannot set back
        // a cursor another node's pass has since moved on.
        HealthFeedCursor storedCursor = outcomeStore.feedCursor().orElse(null);
        HealthFeedCursor cursor = storedCursor != null ? storedCursor : HealthFeedCursor.at(oldest);
        Instant watermark = cursor.watermark();
        String afterId = cursor.afterId();
        // The replay of the overlap: resumed where the last pass left it, else afresh.
        Instant replayAt = cursor.replayAt() != null ? cursor.replayAt() : watermark.minus(overlap);
        String replayAfter = cursor.replayAt() != null ? cursor.replayAfterId() : null;
        if (replayAt.isBefore(oldest)) {
            replayAt = oldest;
            replayAfter = null;
        }
        // Each feed page groups every row between its start and its end: the replay
        // reads no further than the watermark (it stops there anyway), and each forward
        // query no further than BACKFILL_WINDOW past where it starts, so a cursor far
        // behind (the first pass's backfill from the retention, a long outage) costs
        // each page one window of rows instead of everything up to now. A window read
        // to its end is followed by the next one while the pass has time and room, so
        // an empty history is still crossed in one pass.
        Instant replayUntil = min(until, watermark.plusMillis(1));
        Instant forwardUntil = min(until, watermark.plus(BACKFILL_WINDOW));
        Set<String> seen = new HashSet<>();
        // A failed direct retry, by the capture it tried: see firstInPass.
        Map<String, Instant> retriedCaptures = new HashMap<>();
        Instant failedAt = null;
        boolean read = false;

        // 1. The replay: what the forward feed already read once, from the overlap
        // behind it — at most half of what is left of the pass, so it can never keep
        // the feed from moving on; what it does not reach, it resumes next pass.
        Instant replayDeadline = now.plus(Duration.between(now, deadline).dividedBy(2));
        int replayLimit = done[0] + Math.max(0, maxConversations - done[0]) / 2;
        boolean replayDone = !replayAt.isBefore(watermark) && (afterId == null || replayAt.isAfter(watermark));

        // First, the conversations this node failed to evaluate, directly, oldest
        // capture
        // first, within the replay's share: the replay below restarts at the earliest
        // failure, so a later one might never be reached by it before its limit.
        List<Map.Entry<String, FeedFailure>> retries = new ArrayList<>(feedFailures.asMap().entrySet());
        retries.removeIf(e -> e.getValue().givenUp());
        retries.sort(Map.Entry.comparingByValue(Comparator.comparing(FeedFailure::capturedAt)));
        // Rotated: this pass starts after the failure the last pass retried last, so
        // one whose retry uses up the share every time cannot keep the later ones from
        // their turn until they reach the limit and are given up.
        String rotation = lastRetried;
        for (int i = 0; rotation != null && i < retries.size(); i++) {
            if (retries.get(i).getKey().equals(rotation)) {
                Collections.rotate(retries, -(i + 1));
                break;
            }
        }
        for (Map.Entry<String, FeedFailure> retry : retries) {
            if (!clock.instant().isBefore(replayDeadline) || done[0] >= replayLimit) {
                break;
            }
            lastRetried = retry.getKey();
            if (seen.add(retry.getKey())) {
                failedAt = evaluateInFeed(new ConversationActivity(retry.getKey(), retry.getValue().capturedAt()), done, failedAt);
                if (feedFailures.asMap().containsKey(retry.getKey())) {
                    // Still failing, or given up: a newer capture the replay or the forward
                    // feed reads in this pass must still reach evaluateInFeed, which starts
                    // a new retry window for it. The same capture is not tried twice.
                    retriedCaptures.put(retry.getKey(), retry.getValue().capturedAt());
                }
            }
        }

        replay : while (!replayDone) {
            if (!replayAt.isBefore(replayUntil)) {
                replayDone = true;
                break;
            }
            if (!clock.instant().isBefore(replayDeadline) || done[0] >= replayLimit) {
                break;
            }
            List<ConversationActivity> page = turnStore.conversationsUpdatedBetween(replayAt, replayAfter, replayUntil, feedPage);
            read = true;
            for (ConversationActivity activity : page) {
                if (!behind(activity, watermark, afterId)) {
                    // Where the forward feed has not been yet: the replay is done.
                    replayDone = true;
                    break replay;
                }
                if (!clock.instant().isBefore(replayDeadline) || done[0] >= replayLimit) {
                    break replay;
                }
                if (firstInPass(activity, seen, retriedCaptures)) {
                    failedAt = evaluateInFeed(activity, done, failedAt);
                    rememberFailedCapture(activity, retriedCaptures);
                }
                replayAt = activity.lastUpdatedAt();
                replayAfter = activity.conversationId();
                if (activity.lastUpdatedAt().equals(watermark) && activity.conversationId().equals(afterId)) {
                    // The forward feed's last conversation: everything behind it is re-read.
                    replayDone = true;
                    break replay;
                }
            }
            if (page.size() < feedPage) {
                replayDone = true;
            }
        }

        // 2. The forward feed: strictly after (watermark, afterId), up to a minute ago.
        Instant forwardAt = watermark;
        String forwardAfter = afterId;
        forward : while (forwardAt.isBefore(until)) {
            if (!clock.instant().isBefore(deadline) || done[0] >= maxConversations) {
                break;
            }
            if (!forwardAt.isBefore(forwardUntil)) {
                // The window is read: the next one, while the pass has time and room.
                forwardUntil = min(until, forwardAt.plus(BACKFILL_WINDOW));
            }
            List<ConversationActivity> page = turnStore.conversationsUpdatedBetween(forwardAt, forwardAfter, forwardUntil, feedPage);
            read = true;
            for (ConversationActivity activity : page) {
                if (!clock.instant().isBefore(deadline) || done[0] >= maxConversations) {
                    // Resumed right after the last conversation read.
                    break forward;
                }
                if (firstInPass(activity, seen, retriedCaptures)) {
                    failedAt = evaluateInFeed(activity, done, failedAt);
                    rememberFailedCapture(activity, retriedCaptures);
                }
                forwardAt = activity.lastUpdatedAt();
                forwardAfter = activity.conversationId();
            }
            if (page.size() < feedPage) {
                forwardAt = forwardUntil;
                forwardAfter = null;
            }
        }
        if (!read) {
            return;
        }

        Instant nextReplayAt = replayDone ? null : replayAt;
        String nextReplayAfter = replayDone ? null : replayAfter;
        if (failedAt != null && (nextReplayAt == null || !failedAt.isAfter(nextReplayAt))) {
            // Retried by the next pass's replay, which starts there — wherever the
            // forward feed has got to — until the retry limit gives it up.
            nextReplayAt = failedAt;
            nextReplayAfter = null;
        }
        if (nextReplayAt != null && forwardAt.isAfter(nextReplayAt.plus(overlap))) {
            // The forward feed stays within one overlap of a pending replay, so the
            // replay never trails it by more than the overlap it exists for.
            forwardAt = nextReplayAt.plus(overlap);
            forwardAfter = null;
        }
        if (!outcomeStore.setFeedCursor(storedCursor, new HealthFeedCursor(forwardAt, forwardAfter, nextReplayAt, nextReplayAfter))) {
            // Another pass moved the cursor while this one ran: what this pass read again
            // is harmless, and the newer cursor stays.
            LOGGER.info("The Agent Health outcome feed cursor was moved by another pass while this one ran; it is left where that pass put it");
        }
    }

    /**
     * Whether a feed entry is one the forward feed, at ({@code watermark},
     * {@code afterId}), has already read: older than the watermark, or at it while
     * the forward feed is part-way through that capture time — the replay stops at
     * {@code afterId} itself, so conversation ids are only ever ordered by the
     * database, in its collation, never here.
     */
    private static boolean behind(ConversationActivity activity, Instant watermark, String afterId) {
        return activity.lastUpdatedAt().isBefore(watermark) || (afterId != null && activity.lastUpdatedAt().equals(watermark));
    }

    /**
     * Evaluates one conversation of the feed.
     *
     * @return the capture the next pass retries from — the earlier of
     *         {@code failedAt} and this conversation's, when it failed for less
     *         than {@link #MAX_RETRY} since its first failure
     */
    private Instant evaluateInFeed(ConversationActivity activity, int[] done, Instant failedAt) {
        String conversationId = activity.conversationId();
        if (evaluateSafely(conversationId, null, done)) {
            feedFailures.invalidate(conversationId);
            return failedAt;
        }
        Instant now = clock.instant();
        FeedFailure failure = feedFailures.get(conversationId, k -> new FeedFailure(now, false, activity.lastUpdatedAt()));
        if (activity.lastUpdatedAt().isAfter(failure.capturedAt())) {
            // A later change of the conversation: kept as its capture, and for a
            // conversation that was given up the start of a new retry window — a
            // re-read of the same capture does not start one.
            failure = new FeedFailure(failure.givenUp() ? now : failure.first(), false, activity.lastUpdatedAt());
            feedFailures.put(conversationId, failure);
        }
        if (failure.givenUp()) {
            return failedAt;
        }
        if (Duration.between(failure.first(), now).compareTo(MAX_RETRY) >= 0) {
            // Kept as given up, so a later re-read of it does not start the limit again.
            feedFailures.put(conversationId, new FeedFailure(failure.first(), true, failure.capturedAt()));
            LOGGER.warnf("Agent Health outcome evaluation kept failing for conversation %s (captured at %s) since %s; it is evaluated again "
                    + "with its next change or due time", sanitize(conversationId), activity.lastUpdatedAt(), failure.first());
            return failedAt;
        }
        return failedAt == null || activity.lastUpdatedAt().isBefore(failedAt) ? activity.lastUpdatedAt() : failedAt;
    }

    /**
     * A conversation the feed failed to evaluate: since when, whether it was given
     * up, and the capture it was read at (the order of the direct retries).
     */
    /**
     * Whether this pass has not evaluated the conversation yet, or only tried an
     * older capture of it in a failed direct retry, so that a newer one read by the
     * replay or the forward feed still reaches {@link #evaluateInFeed}.
     */
    private static boolean firstInPass(ConversationActivity activity, Set<String> seen, Map<String, Instant> retriedCaptures) {
        if (seen.add(activity.conversationId())) {
            return true;
        }
        Instant retried = retriedCaptures.get(activity.conversationId());
        if (retried != null && activity.lastUpdatedAt() != null && activity.lastUpdatedAt().isAfter(retried)) {
            retriedCaptures.remove(activity.conversationId());
            return true;
        }
        return false;
    }

    /**
     * A capture the feed just failed to evaluate (or gave up on) is recorded as
     * tried, as the direct retries record theirs: a strictly newer capture of the
     * same conversation read later in the pass — by the forward feed after the
     * replay — still reaches {@link #evaluateInFeed}, instead of being skipped as
     * seen while the cursor moves past it.
     */
    private void rememberFailedCapture(ConversationActivity activity, Map<String, Instant> retriedCaptures) {
        if (feedFailures.asMap().containsKey(activity.conversationId())) {
            retriedCaptures.put(activity.conversationId(), activity.lastUpdatedAt());
        }
    }

    private record FeedFailure(Instant first, boolean givenUp, Instant capturedAt) {
    }

    private void due(Instant deadline, int[] done) {
        if (!clock.instant().isBefore(deadline)) {
            return;
        }
        Map<String, TreeMap<Integer, HealthOutcome>> bySession = new LinkedHashMap<>();
        for (HealthOutcome due : outcomeStore.findDue(clock.instant(), DUE_PAGE)) {
            bySession.computeIfAbsent(due.conversationId(), k -> new TreeMap<>()).put(due.sessionNo(), due);
        }
        for (Map.Entry<String, TreeMap<Integer, HealthOutcome>> entry : bySession.entrySet()) {
            for (HealthOutcome session : entry.getValue().values()) {
                if (!clock.instant().isBefore(deadline) || done[0] >= maxConversations) {
                    return;
                }
                if (!evaluateSafely(entry.getKey(), session.sessionNo(), done)) {
                    backOff(session);
                }
            }
        }
    }

    /**
     * A due session whose evaluation failed is made due again later — as long after
     * now as its last successful evaluation is before it, between
     * {@link #DUE_RETRY_MIN} and {@link #DUE_RETRY_MAX} — so failing sessions leave
     * the head of the due order to the others instead of filling every pass's page.
     * The back-off moves only the due time
     * ({@link IHealthOutcomeStore#scheduleDue}): a rating mark the session holds
     * stays until an evaluation that observed it is stored. Never throws: a session
     * this cannot move is simply due as before.
     */
    private void backOff(HealthOutcome session) {
        Instant now = clock.instant();
        Duration wait = session.evaluatedAt() == null ? DUE_RETRY_MAX : Duration.between(session.evaluatedAt(), now);
        if (wait.compareTo(DUE_RETRY_MIN) < 0) {
            wait = DUE_RETRY_MIN;
        } else if (wait.compareTo(DUE_RETRY_MAX) > 0) {
            wait = DUE_RETRY_MAX;
        }
        try {
            outcomeStore.scheduleDue(session.conversationId(), List.of(session.sessionNo()), now.plus(wait));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not put back failed Agent Health session %s of conversation %s: %s", session.sessionNo(),
                    sanitize(session.conversationId()), sanitize(e.getMessage()));
        }
    }

    /**
     * Evaluates one conversation from {@code fromSession} ({@code null}: from its
     * latest stored session on). Never throws.
     *
     * @return whether it succeeded
     */
    boolean evaluateSafely(String conversationId, Integer fromSession, int[] done) {
        try {
            int written = evaluate(conversationId, fromSession);
            done[0]++;
            done[1] += written;
            return true;
        } catch (RuntimeException e) {
            done[2]++;
            LOGGER.debugf("Could not evaluate the sessions of conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Waits until every evaluation started before the call has finished — the
     * evaluation's part of the drain barrier of {@link HealthErasureWriter}.
     *
     * @return {@code false} on timeout
     */
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        return barrier.awaitDrained(timeout);
    }

    /**
     * Judges one range of a conversation: one stored session's own steps (up to the
     * next stored session) when {@code fromSession} names it, else every step from
     * the latest stored session on. Runs on the caller's thread, tracked by the
     * drain barrier.
     *
     * @return the session rows written
     */
    int evaluate(String conversationId, Integer fromSession) {
        int[] written = {0};
        barrier.execute(Runnable::run, () -> written[0] = evaluateTracked(conversationId, fromSession));
        return written[0];
    }

    private int evaluateTracked(String conversationId, Integer fromSession) {
        Instant evaluatedAt = clock.instant();
        // Observed before anything is read: the write below is fenced on these
        // revisions, so a rating mark or another node's write that lands after this
        // point makes it lose (and leaves the session due) instead of being overwritten
        // with what this evaluation read before it.
        Map<Integer, HealthOutcomeRevision> observed = outcomeStore.revisions(conversationId);
        TreeMap<Integer, HealthOutcome> stored = new TreeMap<>();
        for (HealthOutcome o : outcomeStore.findByConversation(conversationId)) {
            stored.put(o.sessionNo(), o);
        }
        int from = fromSession != null ? fromSession : stored.isEmpty() ? 0 : stored.lastKey();
        Integer to = fromSession != null ? stored.higherKey(fromSession) : null;
        List<HealthTurn> rows = turnStore.findByConversationSteps(conversationId, from, to, maxRangeTurns + 1);
        // Every turn of the range undone: judge the previous session again, which may
        // now be the last one (an undo back into it). The undone sessions are deleted
        // only once that evaluation is stored: deleted first, a failure later on would
        // leave the previous session unjudged and the due mark that brought the undone
        // one here gone with its row.
        Set<Integer> undone = new HashSet<>();
        while (HealthSessionEvaluator.turnsOf(rows).isEmpty() && stored.lowerKey(from) != null) {
            undone.addAll(stored.subMap(from, true, to == null ? Integer.MAX_VALUE : to, false).keySet());
            from = stored.lowerKey(from);
            rows = turnStore.findByConversationSteps(conversationId, from, to, maxRangeTurns + 1);
        }
        boolean truncated = rows.size() > maxRangeTurns;
        if (truncated) {
            rows = rows.subList(0, maxRangeTurns);
        }
        Set<Integer> inRange = new HashSet<>(stored.subMap(from, true, to == null ? Integer.MAX_VALUE : to, false).keySet());
        List<HealthTurn> live = HealthSessionEvaluator.turnsOf(rows);
        if (live.isEmpty()) {
            // Nothing left of the conversation from here (an undo, an erasure, the
            // retention): neither are its sessions — those still as observed; one written
            // or marked since stays for the evaluation that changed it.
            outcomeStore.deleteObservedSessions(conversationId, inRange, observed);
            return 0;
        }
        HealthTurn newest = live.get(live.size() - 1);
        String userId = newest.userId();
        Admission admission = admit(conversationId, userId, live);
        if (admission != null && !admission.allowed()) {
            // The user or the conversation was erased — or the tombstones could not be
            // read (fail closed): nothing of it is written. A failure, so it is retried:
            // by the feed for at most MAX_RETRY (then given up with a WARN), by the due
            // pass with a back-off. Once the erasure deleted the turn rows a retry finds
            // none and leaves nothing behind. After a tombstone-store outage longer than
            // MAX_RETRY the sessions are written only with the conversation's next change
            // or due time.
            throw new HealthStoreException("The erasure guard refused the sessions of a conversation", null);
        }
        String origin = origin(stored.values(), from, live);
        String agentId = newest.agentId();
        Map<Integer, Resolved> configs = new HashMap<>();
        // A stored session whose first rows the retention removed (no row at all at
        // its first step, not even an undone one) keeps its key.
        int firstRead = rows.isEmpty() ? from : rows.get(0).stepIndex();
        // The first output as earlier evaluations saw it: every earlier session's, and
        // the re-read session's own when the step it names is no longer read (the
        // retention removed it) — a step that is read is judged from its row again.
        Integer knownFirstOutput = null;
        for (HealthOutcome o : stored.headMap(from, true).values()) {
            Integer step = o.firstOutputStep();
            if (step != null && (o.sessionNo() < from || step < firstRead) && (knownFirstOutput == null || step < knownFirstOutput)) {
                knownFirstOutput = step;
            }
        }
        Integer firstSessionNo = stored.containsKey(from) && firstRead > from ? Integer.valueOf(from) : null;
        LazyRatings ratings = new LazyRatings(conversationId);
        List<HealthOutcome> sessions = new ArrayList<>(HealthSessionEvaluator.evaluate(new HealthSessionEvaluator.Input(conversationId, live,
                origin, version -> configPolicy.windowOf(origin, configOf(configs, agentId, version)), version -> configOf(configs, agentId, version),
                knownFirstOutput, firstSessionNo, ratings, evaluatedAt, events(conversationId, from, to))));
        int deleteBefore = to == null ? Integer.MAX_VALUE : to;
        if (truncated && !sessions.isEmpty()) {
            // The last session read may go on past the rows read: leave it as stored.
            HealthOutcome partial = sessions.remove(sessions.size() - 1);
            deleteBefore = partial.sessionNo();
            if (sessions.isEmpty()) {
                holdOverlong(conversationId, stored.get(partial.sessionNo()), evaluatedAt);
            }
        }
        Set<Integer> stale = stale(inRange, deleteBefore, undone, sessions);
        if (!stale.isEmpty()) {
            // Made due before anything is written: if the write lands and the delete
            // below fails, a retry of the feed starts from the newest key just written
            // and would never reach a stale row behind it — the due pass judges the
            // stale row's own range, finds it empty and deletes it.
            outcomeStore.scheduleDue(conversationId, stale, evaluatedAt);
        }
        Set<Integer> lost;
        try {
            lost = outcomeStore.upsert(sessions, observed);
        } catch (RuntimeException e) {
            // Part of the bulk write may have landed.
            boolean withheld = guardWritten(conversationId, sessions, admission);
            if (!withheld && ratings.wasRead() && !newFinal(stored.keySet(), sessions).isEmpty()) {
                // A new final row may have landed, judged from ratings read during this
                // evaluation, and recheckRatings does not run: a rating changed meanwhile
                // marked no session (the row did not exist yet), and the retry starts at the
                // newest key stored, past an earlier new row. Deferred, so every session of
                // the conversation is marked for another look.
                deferRating(conversationId);
            }
            throw e;
        }
        if (guardWritten(conversationId, sessions, admission)) {
            // An erasure started while this conversation was evaluated.
            return 0;
        }
        if (lost != null && !lost.isEmpty()) {
            // The conversation changed since it was observed (a rating, another node's
            // evaluation): the sessions that lost are due again, and so are the stale ones
            // (made due above) — the next due pass judges them from what is stored now,
            // rather than this evaluation deleting them from an outdated view.
            LOGGER.debugf("Sessions %s of conversation %s changed while they were evaluated; they are judged again", lost,
                    sanitize(conversationId));
            List<HealthOutcome> written = sessions.stream().filter(s -> !lost.contains(s.sessionNo())).toList();
            recheckRatings(conversationId, stored.keySet(), written, ratings);
            return written.size();
        }
        recheckRatings(conversationId, stored.keySet(), sessions, ratings);
        // Fenced like the write: a stale row another node rewrote or a rating marked
        // since it was observed stays (it was made due above).
        outcomeStore.deleteObservedSessions(conversationId, stale, observed);
        return sessions.size();
    }

    /**
     * A single session longer than {@link #MAX_RANGE_TURNS} rows: the range read
     * holds nothing but its first rows, so nothing is written and the stored row is
     * left as it is: its turns, end, day and outcome stay those it had when it was
     * last written. When that row is due, its due time is moved
     * {@link #DUE_RETRY_MAX} on ({@link IHealthOutcomeStore#scheduleDue}, which
     * leaves a rating mark in place), so it does not head every pass's due page and
     * is not read again in full every pass. A WARN, at most daily per conversation,
     * names it. Never throws.
     */
    private void holdOverlong(String conversationId, HealthOutcome stored, Instant now) {
        if (stored == null) {
            return;
        }
        if (overlongWarned.asMap().putIfAbsent(conversationId, Boolean.TRUE) == null) {
            LOGGER.warnf("Agent Health session %d of conversation %s has more than %d turn rows and is no longer re-evaluated; its "
                    + "stored figures are those of its first rows", stored.sessionNo(), sanitize(conversationId), maxRangeTurns);
        }
        if (stored.dueAt() == null || stored.dueAt().isAfter(now)) {
            return;
        }
        try {
            outcomeStore.scheduleDue(conversationId, List.of(stored.sessionNo()), now.plus(DUE_RETRY_MAX));
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not put back over-long Agent Health session %s of conversation %s: %s", stored.sessionNo(),
                    sanitize(conversationId), sanitize(e.getMessage()));
        }
    }

    /**
     * The stored sessions an evaluation replaces: those of the range read that it
     * no longer finds (before a session it left as stored, when the read was cut
     * off), and the undone ones it fell back past — whatever it wrote stays.
     */
    private static Set<Integer> stale(Set<Integer> inRange, int deleteBefore, Set<Integer> undone, List<HealthOutcome> written) {
        Set<Integer> stale = new HashSet<>(undone);
        for (Integer sessionNo : inRange) {
            if (sessionNo < deleteBefore) {
                stale.add(sessionNo);
            }
        }
        for (HealthOutcome s : written) {
            stale.remove(s.sessionNo());
        }
        return stale;
    }

    /**
     * The guard's admission of the sessions about to be written; {@code null}
     * without a guard (everything allowed). Captured at the <em>earliest</em> of
     * the turns they are derived from, each turn's capture taken as the recorder
     * admitted its row ({@code updatedAt}, else {@code timestamp}): a session
     * holding anything of a turn captured before the user's erasure is refused (the
     * user's later conversations, all captured after it, are not), and a resumed
     * turn the recorder admitted does not make its sessions refused.
     */
    private Admission admit(String conversationId, String userId, List<HealthTurn> live) {
        if (erasureGuard == null) {
            return null;
        }
        Instant capturedAt = null;
        for (HealthTurn turn : live) {
            Instant at = turn.updatedAt() != null ? turn.updatedAt() : turn.timestamp();
            if (at != null && (capturedAt == null || at.isBefore(capturedAt))) {
                capturedAt = at;
            }
        }
        return erasureGuard.beforeWrite(userId, conversationId, capturedAt);
    }

    /**
     * The post-write check of every session just written: one an erasure started on
     * meanwhile is removed again, or its removal recorded as pending.
     *
     * @return whether any was withheld
     */
    private boolean guardWritten(String conversationId, List<HealthOutcome> sessions, Admission admission) {
        if (admission == null) {
            return false;
        }
        boolean withheld = false;
        for (HealthOutcome session : sessions) {
            int sessionNo = session.sessionNo();
            withheld |= erasureGuard.afterWrite(HealthErasureWriter.NAME, HealthErasureWriter.sessionRowId(conversationId, sessionNo), admission,
                    () -> outcomeStore.deleteSessions(conversationId, List.of(sessionNo)));
        }
        return withheld;
    }

    /**
     * A rating saved or withdrawn while this evaluation ran is marked on the
     * sessions that existed then, which moves their revision so this evaluation's
     * write of them loses and leaves them due — but a session this evaluation
     * inserted did not exist yet, so its mark went nowhere. When such a new row was
     * written as final (no due time that would read the ratings again) from ratings
     * read during the evaluation, they are read once more; if they changed, the new
     * final rows are made due now.
     */
    private void recheckRatings(String conversationId, Set<Integer> storedBefore, List<HealthOutcome> written, LazyRatings ratings) {
        if (!ratings.wasRead()) {
            return;
        }
        List<Integer> newFinal = newFinal(storedBefore, written);
        if (newFinal.isEmpty()) {
            return;
        }
        List<ConversationRating> again;
        try {
            again = readRatings(conversationId);
        } catch (HealthStoreException e) {
            // Cannot tell whether they changed: look again rather than keep a guess.
            again = null;
        }
        if (again == null || !again.equals(ratings.read)) {
            try {
                outcomeStore.markDue(conversationId, newFinal, clock.instant());
            } catch (RuntimeException e) {
                // The rows are written: failing the evaluation now would retry it with
                // these sessions already stored, so no recheck would run and the new final
                // rows would never be judged again. Deferred, as a rating hand-off is.
                LOGGER.debugf("Could not mark the new sessions of conversation %s for another look; it is deferred: %s",
                        sanitize(conversationId), sanitize(e.getMessage()));
                deferRating(conversationId);
            }
        }
    }

    /**
     * The sessions written that did not exist before, written final (with no due
     * time that would read the ratings again).
     */
    private static List<Integer> newFinal(Set<Integer> storedBefore, List<HealthOutcome> written) {
        List<Integer> newFinal = new ArrayList<>();
        for (HealthOutcome s : written) {
            if (s.dueAt() == null && !storedBefore.contains(s.sessionNo())) {
                newFinal.add(s.sessionNo());
            }
        }
        return newFinal;
    }

    private List<ConversationRating> readRatings(String conversationId) {
        try {
            // Committed: a rating saved just before its mark is never missed on a lagging
            // secondary, which would judge the session as silence and clear the mark.
            return ratingStore == null ? List.of() : new ArrayList<>(ratingStore.readByConversationCommitted(conversationId));
        } catch (RuntimeException e) {
            throw new HealthStoreException("Could not read the ratings of a conversation", e);
        }
    }

    /**
     * The business events matched into the range {@code from} (inclusive) to
     * {@code to} (exclusive, {@code null} for open) — read only when an event store
     * exists. A read failure fails the evaluation (it is retried): judging without
     * them would let a weaker source overwrite an external outcome.
     */
    List<HealthEvent> events(String conversationId, int from, Integer to) {
        if (eventStore == null || !eventStore.isResolvable()) {
            return List.of();
        }
        List<HealthEvent> events = new ArrayList<>();
        for (HealthEvent e : eventStore.get().findMatchedByConversation(conversationId)) {
            if (e.matchedStep() != null && e.matchedStep() >= from && (to == null || e.matchedStep() < to)) {
                events.add(e);
            }
        }
        return events;
    }

    private Resolved configOf(Map<Integer, Resolved> configs, String agentId, Integer version) {
        return configs.computeIfAbsent(version == null ? -1 : version, v -> configPolicy.require(agentId, version));
    }

    /**
     * The conversation's origin: its first turn row that is not {@code api} — the
     * stored one when an earlier session already found it, since the rows read now
     * may start later. Sessions stored before a later non-{@code api} row appeared
     * keep the origin they were judged with.
     */
    static String origin(Iterable<HealthOutcome> stored, int from, List<HealthTurn> live) {
        for (HealthOutcome o : stored) {
            if (o.sessionNo() <= from && o.origin() != null && !HealthOrigins.API.equals(o.origin())) {
                return o.origin();
            }
        }
        for (HealthTurn t : live) {
            if (t.origin() != null && !HealthOrigins.API.equals(t.origin())) {
                return t.origin();
            }
        }
        return HealthOrigins.API;
    }

    void onRatingSaved(@Observes ConversationRatingSaved saved) {
        if (saved != null && saved.rating() != null) {
            ConversationRating rating = saved.rating();
            // A changed conversation rating moves to the session of its new time; the
            // event does not say which session it was in before: mark them all, as a
            // withdrawal does.
            Instant at = rating.isConversationRating() && changed(rating) ? null : ratingTime(rating);
            handOff(rating.conversationId(), () -> ratingChanged(rating.conversationId(), rating.stepIndex(), at));
        }
    }

    void onRatingWithdrawn(@Observes ConversationRatingWithdrawn withdrawn) {
        if (withdrawn != null) {
            // A withdrawn conversation rating has no time left to place it by.
            handOff(withdrawn.conversationId(), () -> ratingChanged(withdrawn.conversationId(), withdrawn.stepIndex(), null));
        }
    }

    private void handOff(String conversationId, Runnable task) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        RatingMark mark = new RatingMark(conversationId, task);
        // Tracked before the executor can hand it to the worker.
        acceptedMarks.add(mark);
        try {
            ratingExecutor.execute(mark);
        } catch (RejectedExecutionException e) {
            acceptedMarks.remove(mark);
            // The queue is full — or the application stops, and the shutdown stores
            // what is deferred before it ends.
            deferRating(conversationId);
        }
    }

    /**
     * The queue is full, or the store failed to take the mark: the conversation
     * waits in {@link #deferredRatings}, drained by the hand-off thread after every
     * mark it runs and by every outcome pass on this node, before the due sessions
     * are read.
     */
    private void deferRating(String conversationId) {
        long generation = deferredRatingGeneration.incrementAndGet();
        if (deferredRatings.computeIfPresent(conversationId, (id, previous) -> generation) != null
                || deferredRatings.size() < MAX_DEFERRED_RATINGS
                        && deferredRatings.merge(conversationId, generation, (previous, next) -> next) != null) {
            metrics.ratingMarkOverflow(HealthMetrics.RESULT_DEFERRED);
            return;
        }
        metrics.ratingMarkOverflow(HealthMetrics.RESULT_DROPPED);
        long lost = ratingsLostSinceWarn.incrementAndGet();
        Instant now = clock.instant();
        Instant last = lastRatingWarn.get();
        if ((last == null || !now.isBefore(last.plus(RATING_WARN_INTERVAL))) && lastRatingWarn.compareAndSet(last, now)) {
            ratingsLostSinceWarn.addAndGet(-lost);
            LOGGER.warnf("Agent Health could not keep up with rating changes: %d rating mark(s) lost (conversation %s among them); "
                    + "those sessions keep their outcome until they are judged again", lost, sanitize(conversationId));
        }
    }

    /**
     * Marks every session of each deferred conversation for another look — what a
     * withdrawal does, since the deferred rating's own session is no longer known.
     * A conversation leaves the set only once its mark is stored: at the first
     * store failure the drain stops and the rest wait for the next drain (after the
     * next hand-off, or the next pass on this node). Never throws.
     */
    void drainDeferredRatings() {
        drainDeferredRatings(null);
    }

    /**
     * As {@link #drainDeferredRatings()}, stopping at {@code deadline} if given.
     */
    void drainDeferredRatings(Instant deadline) {
        for (Map.Entry<String, Long> deferred : List.copyOf(deferredRatings.entrySet())) {
            if (deadline != null && !clock.instant().isBefore(deadline)) {
                return;
            }
            String conversationId = deferred.getKey();
            try {
                outcomeStore.markDue(conversationId, null, clock.instant());
                // Only the generation this mark covers: a later deferral stays for the next
                // drain.
                deferredRatings.remove(conversationId, deferred.getValue());
            } catch (RuntimeException e) {
                LOGGER.debugf("Could not store the deferred Agent Health rating marks; they are retried: %s", sanitize(e.getMessage()));
                return;
            }
        }
    }

    /** Whether the rating was saved before, and this save changed it. */
    private static boolean changed(ConversationRating rating) {
        return rating.createdAt() != null && rating.updatedAt() != null && rating.updatedAt().isAfter(rating.createdAt());
    }

    private static Instant min(Instant a, Instant b) {
        return a.isBefore(b) ? a : b;
    }

    private static Instant ratingTime(ConversationRating rating) {
        return rating.updatedAt() != null ? rating.updatedAt() : rating.createdAt();
    }

    /**
     * A rating was saved or withdrawn: the session(s) it can change are judged
     * again at the next pass — a reply rating's session (by step), a conversation
     * rating's session (the last one started at or before its time; all of them
     * when withdrawn or changed, {@code at} {@code null}). Never throws.
     */
    void ratingChanged(String conversationId, int stepIndex, Instant at) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            Instant now = clock.instant();
            List<HealthOutcome> sessions = outcomeStore.findByConversation(conversationId);
            Integer target = null;
            if (stepIndex == ConversationRating.CONVERSATION_STEP_INDEX) {
                if (at == null) {
                    outcomeStore.markDue(conversationId, null, now);
                    return;
                }
                for (HealthOutcome s : sessions) {
                    if (target == null || s.startedAt() == null || !s.startedAt().isAfter(at)) {
                        target = s.sessionNo();
                    }
                }
            } else {
                for (HealthOutcome s : sessions) {
                    if (s.sessionNo() <= stepIndex) {
                        target = s.sessionNo();
                    }
                }
            }
            if (target != null) {
                outcomeStore.markDue(conversationId, List.of(target), now);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Could not mark the sessions of conversation %s for another look; it is deferred: %s", sanitize(conversationId),
                    sanitize(e.getMessage()));
            deferRating(conversationId);
        }
    }

    /**
     * The conversation's ratings, read once and only if a session needs them. A
     * reply rating counts for the session it rated; the conversation rating for the
     * session it was given in (its start to its window's close).
     */
    final class LazyRatings implements HealthSessionEvaluator.Ratings {
        private final String conversationId;
        /** The ratings as read, or {@code null} while no session needed them. */
        private List<ConversationRating> read;

        LazyRatings(String conversationId) {
            this.conversationId = conversationId;
        }

        boolean wasRead() {
            return read != null;
        }

        @Override
        public boolean negative(int fromStep, int toStep, Instant from, Instant until) {
            if (read == null) {
                // Unknown is not "not negative": a failed read fails the evaluation, so
                // nothing is written and the session is retried rather than stored as
                // silence.
                read = readRatings(conversationId);
            }
            for (ConversationRating r : read) {
                if (r.normalizedScore() >= NEGATIVE_RATING_BELOW) {
                    continue;
                }
                if (r.isConversationRating()) {
                    Instant at = ratingTime(r);
                    if (at != null && !at.isBefore(from) && at.isBefore(until)) {
                        return true;
                    }
                } else if (r.stepIndex() >= fromStep && r.stepIndex() <= toStep) {
                    return true;
                }
            }
            return false;
        }
    }
}
