/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.continuation.ConversationContinuations.Recovery;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Re-arms self-continuations that were decided and committed but never armed,
 * because the node stopped between the commit and the schedule write (#1180).
 * <p>
 * Every turn that decides to continue stores a {@code PendingContinuation}
 * outbox record in the same document write as its step (see
 * {@link ConversationContinuations}). This sweep reads the records older than
 * {@code eddi.continuation.recovery.grace-period} — by then the turn's own arm,
 * which runs milliseconds after its commit, has long happened or never will —
 * oldest first, at most {@code eddi.continuation.recovery.batch-size} per pass,
 * from an index that holds only the records. Each one is handed to
 * {@link ConversationContinuations#recover}, which writes the schedule only if
 * it is missing and then marks the record handled, which takes it out of the
 * index. A healthy job's record is marked by the first pass that finds its
 * schedule, so the index stays the size of the jobs in flight. A sweep never
 * removes the record of a job it may still arm: only a cancel, an end or a
 * newer turn does, which is how a sweep tells a stopped job from a faster
 * sweep. It removes only records nothing may arm any more — a conversation no
 * longer READY, one without a descriptor, or a decision a cancel withdrew.
 * <p>
 * <b>Cluster.</b> Correctness does not depend on one node sweeping: the
 * schedule id is derived from the continuation, so two nodes write one row
 * between them, and the record is marked conditionally on its number. The
 * {@code leader.continuation-recovery} lease only saves the other nodes the
 * reads; on a single node it is always granted.
 */
@ApplicationScoped
public class ContinuationRecoverySweep {

    private static final Logger LOGGER = Logger.getLogger(ContinuationRecoverySweep.class);
    static final String LEADER_KEY = IConversationLeaseManager.LEADER + "continuation-recovery";

    private final IConversationMemoryStore memoryStore;
    private final ConversationContinuations continuations;
    private final IConversationLeaseManager leases;
    private final boolean enabled;
    private final Duration gracePeriod;
    private final int batchSize;
    private final Clock clock;

    /** How long a candidate whose recovery failed is left out of the passes. */
    static final Duration FAILURE_BACKOFF = Duration.ofMinutes(10);
    /**
     * At most this many failed candidates are remembered at once; past it, further
     * failing ones are tried like candidates never tried before.
     */
    static final int MAX_BACKED_OFF = 1000;

    /**
     * Candidates whose recovery failed, by conversation and decision — and those
     * waiting for their conversation's descriptor
     * ({@link Recovery#AWAITING_DESCRIPTOR}), held back the same way. The read is
     * oldest first, so a record that fails on its own (a schedule insert one store
     * refuses for that row alone) would otherwise take a slot in every pass, and a
     * few of them would starve every record behind them. So a candidate that failed
     * before never takes a slot from one not tried yet: it waits out
     * {@link #FAILURE_BACKOFF}, and after that it is tried only with the slots the
     * untried ones leave, the longest waiting first. It stays remembered until it
     * recovers or leaves the index — not merely until its backoff ends, which with
     * a sweep interval longer than the backoff, or two failing records taking
     * turns, put it back at the head of every pass. Kept in memory on purpose: it
     * costs no write per failure, and a node that takes the lease over simply tries
     * them once more.
     */
    private final Map<String, Failure> failed = new ConcurrentHashMap<>();

    /**
     * A failed candidate: when it may be tried again, and its decision's time, by
     * which a read that went past it tells it left the index.
     */
    private record Failure(long retryAt, long decidedAt) {
    }

    @Inject
    public ContinuationRecoverySweep(IConversationMemoryStore memoryStore, ConversationContinuations continuations,
            IConversationLeaseManager leases,
            @ConfigProperty(name = "eddi.continuation.recovery.enabled", defaultValue = "true") boolean enabled,
            @ConfigProperty(name = "eddi.continuation.recovery.grace-period", defaultValue = "60s") Duration gracePeriod,
            @ConfigProperty(name = "eddi.continuation.recovery.batch-size", defaultValue = "100") int batchSize) {
        this(memoryStore, continuations, leases, enabled, gracePeriod, batchSize, Clock.systemUTC());
    }

    ContinuationRecoverySweep(IConversationMemoryStore memoryStore, ConversationContinuations continuations, IConversationLeaseManager leases,
            boolean enabled, Duration gracePeriod, int batchSize, Clock clock) {
        this.memoryStore = memoryStore;
        this.continuations = continuations;
        this.leases = leases;
        this.enabled = enabled;
        this.gracePeriod = gracePeriod != null && !gracePeriod.isNegative() ? gracePeriod : Duration.ofSeconds(60);
        this.batchSize = batchSize > 0 ? batchSize : 100;
        this.clock = clock;
    }

    @Scheduled(every = "${eddi.continuation.recovery.interval:60s}", delayed = "30s", identity = "continuation-recovery",
               concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSweep() {
        if (enabled) {
            sweep();
        }
    }

    /**
     * One pass. Never throws: a store that cannot be read is logged and the next
     * pass tries again; one candidate that fails does not stop the others.
     *
     * @return how many candidates ended in each outcome (empty when another node
     *         holds the lease or nothing was due)
     */
    public Map<Recovery, Integer> sweep() {
        Map<Recovery, Integer> outcomes = new EnumMap<>(Recovery.class);
        Optional<LeaseHandle> lease;
        try {
            lease = leases.tryAcquireKey(LEADER_KEY);
        } catch (RuntimeException e) {
            LOGGER.debugf("Continuation recovery skipped: the leader lease could not be read (%s)", e.getMessage());
            return outcomes;
        }
        if (lease.isEmpty()) {
            return outcomes;
        }
        try {
            long now = clock.millis();
            // Read past the remembered failures, so a full batch still reaches the
            // records behind them. In long: a batch size near Integer.MAX_VALUE must not
            // wrap to a negative limit, which the stores would read as 1.
            int readLimit = (int) Math.min((long) batchSize + failed.size(), Integer.MAX_VALUE);
            List<PendingContinuationCandidate> candidates = memoryStore.findPendingContinuations(now - gracePeriod.toMillis(), readLimit);
            forgetDeparted(candidates, readLimit);
            int tried = 0;
            for (PendingContinuationCandidate candidate : inTurn(candidates, now)) {
                if (tried >= batchSize) {
                    break;
                }
                tried++;
                String key = backoffKey(candidate);
                try {
                    Recovery outcome = continuations.recover(candidate);
                    outcomes.merge(outcome, 1, Integer::sum);
                    if (outcome == Recovery.AWAITING_DESCRIPTOR) {
                        // Left as it is, waiting for its start turn's descriptor. Read oldest
                        // first, it would otherwise take a slot in every pass; it waits out the
                        // backoff like a failure, without the warning.
                        holdBack(key, candidate);
                    } else {
                        failed.remove(key);
                    }
                } catch (Exception e) {
                    holdBack(key, candidate);
                    LOGGER.warnf("Could not recover the pending continuation of conversation %s (tried again in %d min at the "
                            + "earliest): %s", sanitize(candidate.conversationId()), FAILURE_BACKOFF.toMinutes(), e.toString());
                }
            }
            if (outcomes.containsKey(Recovery.RECOVERED)) {
                LOGGER.infof("Continuation recovery pass: %s", outcomes);
            }
            if (failed.size() >= MAX_BACKED_OFF) {
                // The cap bounds this node's memory and the read; past it, further
                // failing candidates count as untried in every pass and can fill the
                // batch, so records behind them may wait. Said once a pass, at WARN:
                // this many records failing each on their own is a fault to look at.
                LOGGER.warnf("Continuation recovery holds back %d failing candidates, its maximum; further failing ones are retried "
                        + "every pass and may delay the records behind them. See the per-conversation warnings for the cause.",
                        MAX_BACKED_OFF);
            }
        } catch (Exception e) {
            LOGGER.warnf("Continuation recovery pass failed: %s", e.toString());
        } finally {
            try {
                leases.release(lease.get());
            } catch (RuntimeException e) {
                LOGGER.debugf("Could not release the continuation recovery lease: %s", e.getMessage());
            }
        }
        return outcomes;
    }

    /**
     * Leaves a candidate out of the passes for {@link #FAILURE_BACKOFF}, and then
     * behind the untried ones — while fewer than {@link #MAX_BACKED_OFF} are held.
     */
    private void holdBack(String key, PendingContinuationCandidate candidate) {
        if (failed.containsKey(key) || failed.size() < MAX_BACKED_OFF) {
            // From the outcome, not the pass start: a slow pass would otherwise record a
            // retry time already in the past.
            failed.put(key, new Failure(clock.millis() + FAILURE_BACKOFF.toMillis(), decidedAt(candidate)));
        }
    }

    /**
     * The order this pass tries the candidates in: those that never failed first,
     * oldest first as read; then those whose backoff is over, the longest waiting
     * first. A candidate still inside its backoff is left out.
     */
    private List<PendingContinuationCandidate> inTurn(List<PendingContinuationCandidate> candidates, long now) {
        List<PendingContinuationCandidate> untried = new ArrayList<>(candidates.size());
        List<PendingContinuationCandidate> retries = new ArrayList<>();
        for (PendingContinuationCandidate candidate : candidates) {
            Failure failure = failed.get(backoffKey(candidate));
            if (failure == null) {
                untried.add(candidate);
            } else if (failure.retryAt() <= now) {
                retries.add(candidate);
            }
        }
        retries.sort(Comparator.comparingLong(candidate -> {
            Failure failure = failed.get(backoffKey(candidate));
            return failure != null ? failure.retryAt() : Long.MIN_VALUE;
        }));
        untried.addAll(retries);
        return untried;
    }

    /**
     * Forgets the failures the read shows are no longer in the index (recovered by
     * another node, withdrawn, ended). The read is oldest first, so a remembered
     * candidate it should have reached and did not is gone: every one when the read
     * came back short of its limit, else those decided before the last record it
     * returned.
     */
    private void forgetDeparted(List<PendingContinuationCandidate> candidates, int readLimit) {
        if (failed.isEmpty()) {
            return;
        }
        Set<String> read = new HashSet<>(candidates.size() * 2);
        for (PendingContinuationCandidate candidate : candidates) {
            read.add(backoffKey(candidate));
        }
        boolean exhaustive = candidates.size() < readLimit;
        long reachedUpTo = candidates.isEmpty() ? Long.MIN_VALUE : decidedAt(candidates.get(candidates.size() - 1));
        failed.entrySet().removeIf(entry -> !read.contains(entry.getKey()) && (exhaustive || entry.getValue().decidedAt() < reachedUpTo));
    }

    private static long decidedAt(PendingContinuationCandidate candidate) {
        Long decidedAt = candidate.pending().getDecidedAt();
        return decidedAt != null ? decidedAt : 0L;
    }

    private static String backoffKey(PendingContinuationCandidate candidate) {
        return candidate.conversationId() + ":" + candidate.pending().getNumber() + ":" + candidate.pending().getDecisionId();
    }
}
