/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.engine.org.OrgPropagation;
import ai.labs.eddi.utils.LogSanitizer;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * A maintenance claim held for as long as its work runs: renewed by a
 * heartbeat, and treated as lost from the moment it cannot be shown to be held
 * (#1179).
 *
 * <p>
 * A claim is recorded with a deadline one lease ahead
 * ({@link IngestionPipeline#claimLease}); past it, the next claimant reaps the
 * claim and takes the source. An owed removal's delete at the vector store is
 * one blocking call that can outlast that deadline, and a run admitted
 * meanwhile would lose the chunks it writes to the tail of the delete. So while
 * the work runs, the heartbeat moves the deadline a full lease ahead every
 * {@link #RENEW_EVERY} ({@link IIngestionStateStore#renewRun} — one conditional
 * write the database orders against the reaper's).
 *
 * <p>
 * The holder writes under the claim only while {@link #held()}: the claim is
 * known not to have been reaped — no renewal has reported it gone — and the
 * last deadline a renewal (or the claim) confirmed is still more than
 * {@link #SAFETY_MARGIN} away. A renewal that fails for want of the store is
 * not a loss yet, since nothing else can reap the claim before that deadline
 * either; a renewal that finds the claim gone is, for good.
 *
 * <p>
 * What a lease cannot do is recall a call already in flight: a delete the
 * vector store is still carrying out when the claim is lost — this process
 * frozen, or cut off from the state store, for a whole lease — still runs to
 * its end. Everything the holder would write after it is fenced instead.
 */
final class MaintenanceClaimLease implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(MaintenanceClaimLease.class);

    /** How often the heartbeat renews — a small fraction of any lease. */
    static final Duration RENEW_EVERY = Duration.ofMinutes(1);

    /**
     * How long before the last confirmed deadline the holder stops counting on it:
     * room for clock skew between this node and a reaping one, and for the write it
     * is about to make.
     */
    static final Duration SAFETY_MARGIN = Duration.ofMinutes(2);

    /** Threads the heartbeats of this process share. */
    private static final int HEARTBEAT_THREADS = 4;

    /** Schedules the heartbeat. A seam, so tests drive the ticks themselves. */
    @FunctionalInterface
    interface Heartbeat {

        /**
         * Runs {@code tick} every {@code interval} until the returned handle is closed.
         */
        AutoCloseable every(Duration interval, Runnable tick);
    }

    /**
     * A few daemon threads for every heartbeat of this process: a tick is one short
     * write, and a stuck one holds one thread while the others keep renewing.
     */
    static final Heartbeat SCHEDULED = new Heartbeat() {

        private volatile ScheduledExecutorService executor;

        @Override
        public AutoCloseable every(Duration interval, Runnable tick) {
            return scheduleOn(executor(), interval, tick);
        }

        private ScheduledExecutorService executor() {
            ScheduledExecutorService current = executor;
            if (current == null) {
                synchronized (this) {
                    current = executor;
                    if (current == null) {
                        // A few threads, not one: a renewal that waits on a locked run row must
                        // not hold up the other claims' renewals.
                        var pool = new ScheduledThreadPoolExecutor(HEARTBEAT_THREADS, runnable -> {
                            Thread thread = new Thread(runnable, "eddi-ingestion-claim-heartbeat");
                            thread.setDaemon(true);
                            return thread;
                        });
                        pool.setRemoveOnCancelPolicy(true);
                        current = pool;
                        executor = current;
                    }
                }
            }
            return current;
        }
    };

    /**
     * Schedules {@code tick} on {@code executor}; closing the handle cancels the
     * scheduled future. Split out of {@link #SCHEDULED} so a test can hand in the
     * executor and observe the cancellation without waiting for a tick.
     */
    static AutoCloseable scheduleOn(ScheduledExecutorService executor, Duration interval, Runnable tick) {
        // the tick runs on the heartbeat thread: carry the org of the claim's holder
        ScheduledFuture<?> future = executor.scheduleWithFixedDelay(OrgPropagation.wrap(tick), interval.toMillis(), interval.toMillis(),
                TimeUnit.MILLISECONDS);
        return () -> future.cancel(false);
    }

    private final String claimId;
    private final String description;
    private final Supplier<Optional<Instant>> renewal;
    private final Clock clock;
    private final AutoCloseable heartbeat;

    private volatile boolean lost;
    private volatile Instant confirmedUntil;

    /**
     * @param claimId
     *            the claim, as {@link IngestionPipeline#claimForMaintenance}
     *            returned it
     * @param claimedNotBefore
     *            a clock reading taken before the claim was asked for
     * @param lease
     *            {@link IngestionPipeline#claimLease}: the claim's deadline is at
     *            least {@code claimedNotBefore + lease}
     * @param renewal
     *            one renewal — the deadline it recorded, or empty when the claim is
     *            gone; may throw when the store cannot be reached
     * @param description
     *            what the claim is on, for the log
     */
    MaintenanceClaimLease(String claimId, Instant claimedNotBefore, Duration lease, Supplier<Optional<Instant>> renewal,
            Heartbeat heartbeat, Clock clock, String description) {
        this.claimId = claimId;
        this.description = description;
        this.renewal = renewal;
        this.clock = clock;
        this.confirmedUntil = claimedNotBefore.plus(lease);
        this.heartbeat = heartbeat.every(RENEW_EVERY, this::renew);
    }

    String claimId() {
        return claimId;
    }

    /**
     * One renewal: the heartbeat's tick. Never throws — a store that cannot be
     * reached leaves the lease to run out on its own.
     */
    void renew() {
        if (lost) {
            return;
        }
        Optional<Instant> renewed;
        try {
            renewed = renewal.get();
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not renew the claim on %s; it holds until %s", LogSanitizer.sanitize(description), confirmedUntil);
            return;
        }
        if (renewed == null || renewed.isEmpty()) {
            synchronized (this) {
                lost = true;
            }
            LOGGER.warnf("The claim on %s was reaped or closed while its work ran; nothing more is written under it",
                    LogSanitizer.sanitize(description));
            return;
        }
        synchronized (this) {
            // A loss recorded by a concurrent renewal wins over a deadline from one that
            // succeeded before the reap.
            if (!lost && renewed.get().isAfter(confirmedUntil)) {
                confirmedUntil = renewed.get();
            }
        }
    }

    /**
     * Whether the claim may still be written under, as far as is known without
     * asking the store — see the class Javadoc.
     */
    boolean held() {
        synchronized (this) {
            return !lost && clock.instant().isBefore(confirmedUntil.minus(SAFETY_MARGIN));
        }
    }

    /**
     * Renews now and answers {@link #held()}: for the moment right after a long
     * call, before the first write that depends on the claim.
     */
    boolean confirm() {
        renew();
        return held();
    }

    /** Whether a renewal found the claim gone. */
    boolean isLost() {
        return lost;
    }

    /** Stops the heartbeat; the claim itself is released by its holder. */
    @Override
    public void close() {
        try {
            heartbeat.close();
        } catch (Exception e) {
            LOGGER.debugf(e, "Could not stop the heartbeat of the claim on %s", LogSanitizer.sanitize(description));
        }
    }
}
