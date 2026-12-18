/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.continuation;

import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.cluster.lease.IConversationLeaseManager;
import ai.labs.eddi.engine.cluster.lease.LeaseHandle;
import ai.labs.eddi.engine.continuation.ConversationContinuations.Recovery;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.PendingContinuation;
import ai.labs.eddi.engine.memory.model.PendingContinuationCandidate;
import io.quarkus.scheduler.Scheduled;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Re-arms self-continuations that were decided and committed but never armed,
 * because the node stopped between the commit and the schedule write (#1180).
 * <p>
 * Every turn that decides to continue stores a {@code PendingContinuation}
 * outbox record in the same document write as its step (see
 * {@link ConversationContinuations}). The records form a queue, ordered by
 * their {@link PendingContinuation#getSweepAt() sweepAt} — the decision time
 * when the turn stores them. This sweep reads the records whose place is older
 * than {@code eddi.continuation.recovery.grace-period} — by then the turn's own
 * arm, which runs milliseconds after its commit, has long happened or never
 * will — lowest first, at most {@code eddi.continuation.recovery.batch-size}
 * per pass, from an index that holds only the records. Each one is handed to
 * {@link ConversationContinuations#recover}, which writes the schedule only if
 * it is missing and then marks the record handled, which takes it out of the
 * index. A healthy job's record is marked by the first pass that finds its
 * schedule, so the index stays the size of the jobs in flight. A sweep never
 * removes the record of a job it may still arm: only a cancel, an end or a
 * newer turn does, which is how a sweep tells a stopped job from a faster
 * sweep. It removes only records nothing may arm any more — a conversation no
 * longer READY, one without a descriptor, or a decision a cancel withdrew.
 * <p>
 * <b>Progress.</b> A record the sweep cannot settle — its recovery failed, its
 * conversation has no descriptor yet, or it cannot be read — is moved to the
 * back of the queue in the store
 * ({@link IConversationMemoryStore#deferPendingContinuation}): its
 * {@code sweepAt} becomes the time it may be tried again, which is after every
 * record already waiting, and the wait doubles with each attempt
 * ({@link #backoff}). Nothing about it is kept in memory, so there is no table
 * to fill and no cap past which the order breaks: whatever fails, however many
 * records fail and whoever owns them, a record is reached after at most
 * {@code ceil(records ahead of it / batch-size)} passes, and a record tried
 * once is not ahead of it again until its backoff is over. A move that itself
 * fails leaves the record where it was, to be tried again in the next pass;
 * that is a store that accepts reads and refuses a one-field update, and is
 * logged at WARN.
 * <p>
 * <b>Cluster.</b> Correctness does not depend on one node sweeping: the
 * schedule id is derived from the continuation, so two nodes write one row
 * between them, and the record is marked and moved conditionally on its number
 * and its place. The {@code leader.continuation-recovery} lease only saves the
 * other nodes the reads; on a single node it is always granted. Liveness does
 * depend on it: while the cluster store is unreachable the lease is refused (or
 * cannot be read) on every node and no node sweeps, which this class reports at
 * WARN after {@link #SKIPPED_PASSES_WARN} passes in a row.
 */
@ApplicationScoped
public class ContinuationRecoverySweep {

    private static final Logger LOGGER = Logger.getLogger(ContinuationRecoverySweep.class);
    static final String LEADER_KEY = IConversationLeaseManager.LEADER + "continuation-recovery";

    /** The wait after a record's first attempt that did not settle it. */
    static final Duration FIRST_BACKOFF = Duration.ofMinutes(1);
    /** The longest wait between two attempts at one record. */
    static final Duration MAX_BACKOFF = Duration.ofHours(1);

    private final IConversationMemoryStore memoryStore;
    private final ConversationContinuations continuations;
    private final IConversationLeaseManager leases;
    private final boolean enabled;
    private final Duration gracePeriod;
    private final int batchSize;
    private final Clock clock;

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
        OrgJobs.run("job:ContinuationRecoverySweep.scheduledSweep", () -> scheduledSweepBound());
    }

    private void scheduledSweepBound() {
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
            noteSkippedPass();
            return outcomes;
        }
        if (lease.isEmpty()) {
            noteSkippedPass();
            return outcomes;
        }
        if (skippedPasses > 0) {
            if (stallReported) {
                LOGGER.infof("Continuation recovery runs again on this node after %d passes without the leader lease", skippedPasses);
            }
            skippedPasses = 0;
            stallReported = false;
        }
        try {
            long now = clock.millis();
            List<PendingContinuationCandidate> candidates = memoryStore.findPendingContinuations(now - gracePeriod.toMillis(), batchSize);
            for (PendingContinuationCandidate candidate : candidates) {
                if (candidate.pending().getNumber() == null) {
                    // A record the store could not read: nothing to arm from, but it must not
                    // keep its place at the head of the queue.
                    long retryAt = defer(candidate);
                    LOGGER.warnf("The pending continuation of conversation %s cannot be read; it is moved back in the recovery "
                            + "queue and tried again from %s", sanitize(candidate.conversationId()), Instant.ofEpochMilli(retryAt));
                    continue;
                }
                try {
                    Recovery outcome = continuations.recover(candidate);
                    outcomes.merge(outcome, 1, Integer::sum);
                    if (outcome == Recovery.AWAITING_DESCRIPTOR) {
                        // Left as it is, waiting for its start turn's descriptor: to the back of
                        // the queue, without the warning.
                        defer(candidate);
                    }
                } catch (Exception e) {
                    long retryAt = defer(candidate);
                    LOGGER.warnf("Could not recover the pending continuation of conversation %s (tried again from %s): %s",
                            sanitize(candidate.conversationId()), Instant.ofEpochMilli(retryAt), e.toString());
                }
            }
            if (outcomes.containsKey(Recovery.RECOVERED)) {
                LOGGER.infof("Continuation recovery pass: %s", outcomes);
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
     * After this many passes in a row without the leader lease, a WARN says so. In
     * a cluster another node normally holds it, but the lease is also refused, or
     * cannot be read, on every node while the cluster store is unreachable, and
     * then no node sweeps: a continuation whose schedule write failed waits for the
     * lease to come back. Said once per streak and only when no node is seen
     * holding the lease, so a follower whose leader sweeps stays quiet.
     */
    static final int SKIPPED_PASSES_WARN = 10;

    /** Passes in a row this node ran without the leader lease. */
    private volatile int skippedPasses;
    private volatile boolean stallReported;

    private void noteSkippedPass() {
        int skipped = ++skippedPasses;
        if (skipped < SKIPPED_PASSES_WARN || stallReported) {
            return;
        }
        boolean heldElsewhere;
        try {
            heldElsewhere = leases.peekKey(LEADER_KEY).isPresent();
        } catch (RuntimeException e) {
            heldElsewhere = false;
        }
        if (!heldElsewhere) {
            stallReported = true;
            LOGGER.warnf("Continuation recovery has not run on this node for %d passes: the leader lease (%s) was refused or "
                    + "could not be read, and no node is seen holding it. Until it is granted again, a continuation whose "
                    + "schedule could not be written is not recovered here.", skipped, LEADER_KEY);
        }
    }

    /**
     * Whether this streak of passes without the lease has been reported (for
     * tests).
     */
    boolean stallReported() {
        return stallReported;
    }

    /** Passes in a row this node ran without the leader lease (for tests). */
    int skippedPasses() {
        return skippedPasses;
    }

    /**
     * Moves a candidate this pass could not settle to the back of the queue: its
     * {@code sweepAt} becomes the time it may be tried again (from the outcome, not
     * the pass start, so a slow pass never records a time already past), which is
     * after every record already waiting. Never throws.
     *
     * @return the time it may be tried again
     */
    private long defer(PendingContinuationCandidate candidate) {
        PendingContinuation pending = candidate.pending();
        int attempts = (pending.getSweepAttempts() != null ? Math.max(0, pending.getSweepAttempts()) : 0) + 1;
        long retryAt = clock.millis() + backoff(attempts).toMillis();
        Long expected = pending.getSweepAt();
        if (expected == null) {
            // Not from the sweep's read: nothing to match it by.
            return retryAt;
        }
        try {
            memoryStore.deferPendingContinuation(candidate.conversationId(), pending.getNumber(), pending.getDecisionId(), expected, retryAt,
                    attempts);
        } catch (Exception e) {
            // Left where it is: the next pass tries it again. The store just served the
            // read, so this is a store refusing a one-field update.
            LOGGER.warnf("Could not move the pending continuation of conversation %s back in the recovery queue; the next pass "
                    + "tries it again: %s", sanitize(candidate.conversationId()), e.toString());
        }
        return retryAt;
    }

    /**
     * The wait before the next attempt at a record that has not been settled
     * {@code attempts} times: {@link #FIRST_BACKOFF}, doubling each time, at most
     * {@link #MAX_BACKOFF}. The record is due again that long plus the grace period
     * later.
     */
    static Duration backoff(int attempts) {
        int doublings = Math.min(Math.max(0, attempts - 1), 30);
        long millis = FIRST_BACKOFF.toMillis() << doublings;
        return millis <= 0 || millis > MAX_BACKOFF.toMillis() ? MAX_BACKOFF : Duration.ofMillis(millis);
    }
}
