/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.documents.spend.DocumentSpendGate;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.gdpr.erasure.DrainBarrier;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.Admission;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.RowRemover;
import ai.labs.eddi.engine.org.OrgJobs;
import ai.labs.eddi.engine.org.OrgQuotaKeys;
import ai.labs.eddi.engine.tenancy.TenantQuotaService;
import ai.labs.eddi.engine.tenancy.model.CostPosting;
import io.quarkus.scheduler.Scheduled;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Posts {@link SpendCharge}s to the counter they belong to and keeps the ones a
 * counter could not take until it can.
 * <ul>
 * <li><b>Posting</b> ({@link #post}) goes straight to the counter. Only when
 * that fails is the charge written to the {@link ISpendOutboxStore}, so a
 * healthy deployment writes nothing there.</li>
 * <li><b>Period.</b> A charge carries when it was incurred and is posted into
 * that UTC month (tenant) or day (user, team). A tenant charge whose month the
 * counter has already left is settled without being added: the closed month has
 * no counter any more, and adding it to the current month would spend a budget
 * it does not belong to. Its {@link SpendEvent} is still delivered, dated when
 * it was incurred.</li>
 * <li><b>Exactly once.</b> The counters take each charge id once, in the same
 * atomic write as the amount, so a charge may be posted again after an answer
 * was lost, after a crash between posting and removing the row, or by another
 * node, at any time: a counter keeps an id for as long as it would still take
 * that charge. It does not ask whether the row here is gone, because a node
 * whose lease ran out may still be about to post.</li>
 * <li><b>Reported once.</b> A settled charge moves the usage metric and is sent
 * to the sinks by whoever settles it, also when an earlier posting was the one
 * that added it. The {@link SpendEvent} carries no id: for a stored charge it
 * is delivered by whoever removes the row, so it is lost when the answer to
 * that is, and delivered twice when a charge is stored, posted by another node
 * and then stored again because the answer to the first write was lost.</li>
 * <li><b>Outage of the outbox itself.</b> It usually shares the counters'
 * database, so the row can fail to be written too. Such charges wait in memory
 * on this node, at most {@link #MAX_IN_MEMORY}, and every {@link #sweep} and an
 * orderly shutdown try to store them. What is lost: charges still in memory
 * when the node dies, and the oldest ones past the cap (each logged).</li>
 * <li><b>Erasure.</b> A user's daily charge is personal data, and one can be
 * waiting here, in this node's memory or on a slow counter while the user is
 * erased on another node. Every write of it is therefore guarded
 * ({@link ErasureGuard}, with {@link SpendErasureWriter} as the writer). For an
 * erased user the daily charge is dropped and the tenant's charge goes on
 * without the user id. While the guard cannot tell, the charge waits; it is
 * never treated as erased, so no spend is lost over it.</li>
 * </ul>
 */
@ApplicationScoped
public class SpendOutbox {

    private static final Logger LOGGER = Logger.getLogger(SpendOutbox.class);

    /** How many charges wait in memory while the outbox cannot be written. */
    static final int MAX_IN_MEMORY = 256;

    /** How long a claimed charge is left to the node working on it. */
    static final Duration LEASE = Duration.ofMinutes(2);

    /** The most charges one sweep posts. */
    static final int MAX_PER_SWEEP = 1_000;

    /** A sweep gives up after this many failures in a row. */
    private static final int MAX_FAILURES_IN_A_ROW = 3;

    private final TenantQuotaService tenantQuotaService;
    private final IDocumentSpendStore documentSpend;
    private final SpendSinks sinks;
    private final ISpendOutboxStore store;
    private final Clock clock;

    /** How long a failed erasure check counts as failed without asking again. */
    static final Duration CHECK_PAUSE = Duration.ofSeconds(10);

    /** Null: unguarded (tests). */
    private final ErasureGuard erasureGuard;
    /** Everything that may write a user id, for the erasure's drain barrier. */
    private final DrainBarrier barrier = new DrainBarrier();
    private volatile Instant checksPausedUntil = Instant.MIN;

    /**
     * How long new charges go straight to memory after the outbox could not be
     * written: the caller would wait out one more driver timeout per charge.
     */
    static final Duration WRITE_PAUSE = Duration.ofSeconds(10);
    private volatile Instant writesPausedUntil = Instant.MIN;

    /** Held for a whole flush of {@link #inMemory}. */
    private final ReentrantLock flushing = new ReentrantLock();
    /** How long a shutdown waits for a flush already running. */
    private static final Duration SHUTDOWN_WAIT = Duration.ofSeconds(10);

    /** Oldest first; guarded by itself. */
    private final ArrayDeque<SpendCharge> inMemory = new ArrayDeque<>();

    @Inject
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store,
            ErasureGuard erasureGuard) {
        this(tenantQuotaService, documentSpend, sinks, store, erasureGuard, Clock.systemUTC());
    }

    /**
     * Without the erasure guard (tests, and the meters' own constructors for
     * tests); a null {@code store} keeps everything in memory.
     */
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store) {
        this(tenantQuotaService, documentSpend, sinks, store, null, Clock.systemUTC());
    }

    /**
     * Explicit clock and collaborators, without the erasure guard (tests); a null
     * {@code store} keeps everything in memory.
     */
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store,
            Clock clock) {
        this(tenantQuotaService, documentSpend, sinks, store, null, clock);
    }

    /** As above, guarded. */
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store,
            ErasureGuard erasureGuard, Clock clock) {
        this.erasureGuard = erasureGuard;
        this.tenantQuotaService = tenantQuotaService;
        this.documentSpend = documentSpend;
        this.sinks = sinks;
        this.store = store;
        this.clock = clock;
    }

    /** The time new charges are incurred at. */
    Instant now() {
        return clock.instant();
    }

    /**
     * Posts {@code charge} now, or keeps it for later. Never throws: the spend has
     * already happened.
     */
    public void post(SpendCharge charge) {
        tracked(charge, () -> {
            postNow(charge);
            return null;
        });
    }

    private void postNow(SpendCharge charge) {
        Check check = null;
        if (charge.target() == SpendCharge.Target.USER_DAY) {
            check = check(charge);
            if (check.erased()) {
                return;
            }
            if (check.unknown()) {
                LOGGER.warnf("A %s charge of $%.6f waits in this node's memory: whether its user was erased could not be checked", charge.target(),
                        charge.usd());
                holdInMemory(charge);
                return;
            }
        }
        Applied applied = apply(charge, check);
        if (applied.settled()) {
            report(charge, applied);
            return;
        }
        if (applied == Applied.FAILED && keep(charge, check != null ? check : check(charge))) {
            LOGGER.warnf("A %s charge of $%.6f could not be posted; stored in the outbox and retried", charge.target(), charge.usd());
        } else {
            LOGGER.warnf("A %s charge of $%.6f could be neither posted nor stored in the outbox; kept in this node's memory and retried",
                    charge.target(), charge.usd());
            holdInMemory(charge);
        }
    }

    /** Runs {@code work} so that an erasure waits for it when it holds a user. */
    private <T> T tracked(SpendCharge charge, Supplier<T> work) {
        if (charge.userId() == null) {
            return work.get();
        }
        AtomicReference<T> result = new AtomicReference<>();
        barrier.execute(Runnable::run, () -> result.set(work.get()));
        return result.get();
    }

    /** See {@link SpendErasureWriter#awaitDrained}. */
    boolean awaitDrained(Duration timeout) throws InterruptedException {
        return barrier.awaitDrained(timeout);
    }

    /**
     * Whether a charge's user was erased after it was incurred.
     *
     * @param unknown
     *            the tombstones could not be read: try again later
     * @param admission
     *            for {@link ErasureGuard#afterWrite}; null when nothing is guarded
     */
    private record Check(boolean erased, boolean unknown, Admission admission) {
        private static final Check UNGUARDED = new Check(false, false, null);
        private static final Check ERASED = new Check(true, false, null);
        private static final Check UNKNOWN = new Check(false, true, null);
    }

    private Check check(SpendCharge charge) {
        if (erasureGuard == null || charge.userId() == null) {
            return Check.UNGUARDED;
        }
        if (clock.instant().isBefore(checksPausedUntil)) {
            return Check.UNKNOWN;
        }
        Admission admission = erasureGuard.beforeWrite(charge.userId(), null, charge.incurredAt());
        if (admission.checkFailed()) {
            checksPausedUntil = clock.instant().plus(CHECK_PAUSE);
            return Check.UNKNOWN;
        }
        return admission.allowed() ? new Check(false, false, admission) : Check.ERASED;
    }

    /**
     * Whether what was just written had to be taken back: the user was erased
     * meanwhile, or that could not be checked. The charge is then tried again, and
     * the next {@link #check} tells which it was.
     */
    private boolean takenBack(Check check, String rowId, RowRemover remover) {
        return check != null && check.admission() != null
                && erasureGuard.afterWrite(SpendErasureWriter.NAME, rowId, check.admission(), remover);
    }

    /**
     * Before a checked user's daily charge is written or settled: forgets a removal
     * an earlier attempt recorded for {@code rowId} because the check failed then,
     * whose retry would undo the charge. False when that could not be done.
     */
    private boolean cancelStaleRemoval(Check check, String rowId) {
        if (check.admission() == null) {
            return true;
        }
        try {
            erasureGuard.cancelPendingRemoval(SpendErasureWriter.NAME, rowId);
            return true;
        } catch (RuntimeException e) {
            LOGGER.debugf("A pending removal could not be cancelled; the charge waits: %s", sanitize(e.getMessage()));
            return false;
        }
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "spend-outbox-sweep", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSweep() {
        OrgJobs.run("job:SpendOutbox.scheduledSweep", this::sweep);
    }

    /** Posts what is waiting, on any node. Never throws. */
    public void sweep() {
        checksPausedUntil = Instant.MIN;
        writesPausedUntil = Instant.MIN;
        flushMemory();
        if (store == null) {
            return;
        }
        // Tenant counters and daily buckets fail apart: one run of failures must not
        // keep the sweep from the other.
        int tenantFailures = 0;
        int dayFailures = 0;
        try {
            for (int i = 0; i < MAX_PER_SWEEP && Math.min(tenantFailures, dayFailures) < MAX_FAILURES_IN_A_ROW; i++) {
                Instant now = clock.instant();
                Optional<SpendCharge> next = store.claimNext(now, now.plus(LEASE));
                if (next.isEmpty()) {
                    return;
                }
                SpendCharge charge = next.get();
                boolean tenant = charge.target() == SpendCharge.Target.TENANT_MONTH;
                if ((tenant ? tenantFailures : dayFailures) >= MAX_FAILURES_IN_A_ROW) {
                    continue; // not tried; due again when its lease ends
                }
                boolean failed = tracked(charge, () -> replay(charge)) == Replay.FAILED;
                if (tenant) {
                    tenantFailures = failed ? tenantFailures + 1 : 0;
                } else {
                    dayFailures = failed ? dayFailures + 1 : 0;
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("The spend outbox could not be swept; retried with the next sweep: %s", sanitize(e.getMessage()));
        }
    }

    private enum Replay {
        DONE,
        /** Waits for the erasure guard; says nothing about the counters. */
        LATER, FAILED
    }

    /** Posts a claimed charge; it stays in the outbox unless this is DONE. */
    private Replay replay(SpendCharge charge) {
        Check check = null;
        if (charge.target() == SpendCharge.Target.USER_DAY) {
            check = check(charge);
            if (check.unknown()) {
                return Replay.LATER;
            }
            if (check.erased()) {
                forgetDaily(charge);
                return Replay.DONE;
            }
        }
        if (check != null && !cancelStaleRemoval(check, SpendErasureWriter.dayRowId(charge))) {
            return Replay.LATER;
        }
        Applied applied = apply(charge, check);
        if (!applied.settled()) {
            return applied == Applied.FAILED ? Replay.FAILED : Replay.LATER;
        }
        if (store.settle(charge.id())) {
            // Only the caller that removed the row reports the charge, so it is reported
            // once although it may be posted twice.
            report(charge, applied);
        }
        return Replay.DONE;
    }

    /**
     * Takes back what an attempt to post or store an erased user's daily charge may
     * have written although it was reported as failed.
     */
    private void forgetDaily(SpendCharge charge) {
        if (documentSpend != null) {
            documentSpend.removeUserCharge(charge.id(), charge.epochDay(), charge.usd());
        }
        if (store != null) {
            store.eraseCharge(charge.id());
        }
    }

    /** Stores what waits in memory, or posts it directly without a store. */
    private void flushMemory() {
        // Two flushes of the same charge would take each other's stored row for one
        // to delete.
        flushing.lock();
        try {
            List<SpendCharge> waiting;
            synchronized (inMemory) {
                waiting = new ArrayList<>(inMemory);
            }
            for (SpendCharge charge : waiting) {
                if (!tracked(charge, () -> flush(charge))) {
                    return;
                }
            }
        } finally {
            flushing.unlock();
        }
    }

    /** False when the store cannot be written, so the rest need not be tried. */
    private boolean flush(SpendCharge charge) {
        Check check = check(charge);
        if (check.unknown()) {
            return true; // stays; charges without a user can still be stored
        }
        if (check.erased()) {
            return flushErased(charge);
        }
        if (store == null && charge.target() == SpendCharge.Target.USER_DAY
                && !cancelStaleRemoval(check, SpendErasureWriter.dayRowId(charge))) {
            return true;
        }
        Applied applied = store == null ? apply(charge, check) : Applied.FAILED;
        boolean posted = applied.settled();
        if (!posted && !keep(charge, check)) {
            return false;
        }
        boolean removed = removeFromMemory(charge);
        if (posted && removed) {
            report(charge, applied);
        } else if (!posted && !removed) {
            // Dropped by the cap, or its user erased, while it was being stored: the row
            // goes, and an entry without the user is stored by the next sweep.
            settleQuietly(charge);
        }
        return true;
    }

    private boolean flushErased(SpendCharge charge) {
        try {
            if (charge.target() == SpendCharge.Target.USER_DAY) {
                forgetDaily(charge);
                removeFromMemory(charge);
                return true;
            }
            if (store != null) {
                store.eraseCharge(charge.id());
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("A charge of an erased user could not be cleaned up; retried with the next sweep: %s", sanitize(e.getMessage()));
            return false;
        }
        SpendCharge anonymous = charge.withoutUser();
        synchronized (inMemory) {
            if (!removeFromMemory(charge)) {
                return true;
            }
            inMemory.addFirst(anonymous);
        }
        return flush(anonymous);
    }

    private boolean removeFromMemory(SpendCharge charge) {
        synchronized (inMemory) {
            return inMemory.removeIf(held -> held == charge);
        }
    }

    private void settleQuietly(SpendCharge charge) {
        try {
            store.settle(charge.id());
        } catch (RuntimeException e) {
            LOGGER.warnf("A dropped spend charge could not be removed from the outbox again: %s", sanitize(e.getMessage()));
        }
    }

    @PreDestroy
    void storeBeforeShutdown() {
        if (store != null) {
            writesPausedUntil = Instant.MIN;
            flushBeforeShutdown();
        }
        int left = inMemoryCount();
        if (left > 0) {
            LOGGER.warnf("Shutting down with %d spend charge(s) that could not be stored; they are lost", left);
        }
    }

    private void flushBeforeShutdown() {
        try {
            if (!flushing.tryLock(SHUTDOWN_WAIT.toMillis(), TimeUnit.MILLISECONDS)) {
                LOGGER.warn("Shutting down while a sweep is still storing what waits in memory");
                return;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        try {
            flushMemory();
            storeTenantChargesWithoutUser();
        } finally {
            flushing.unlock();
        }
    }

    /**
     * The last chance for tenant charges whose user could not be checked: the
     * tenant owes the amount either way, so it is stored without the user.
     */
    private void storeTenantChargesWithoutUser() {
        List<SpendCharge> waiting;
        synchronized (inMemory) {
            waiting = inMemory.stream().filter(charge -> charge.target() == SpendCharge.Target.TENANT_MONTH && charge.userId() != null).toList();
        }
        for (SpendCharge charge : waiting) {
            if (!keep(charge.withoutUser(), Check.UNGUARDED)) {
                return;
            }
            removeFromMemory(charge);
        }
    }

    /** How many charges wait in this node's memory. */
    int inMemoryCount() {
        synchronized (inMemory) {
            return inMemory.size();
        }
    }

    /** Writes {@code charge} to the outbox; false when it has to wait in memory. */
    private boolean keep(SpendCharge charge, Check check) {
        if (store == null || check.unknown() || clock.instant().isBefore(writesPausedUntil)) {
            return false;
        }
        if (check.erased()) {
            // A daily charge never gets here: post and flush drop it.
            return keep(charge.withoutUser(), Check.UNGUARDED);
        }
        if (charge.target() == SpendCharge.Target.USER_DAY && !cancelStaleRemoval(check, SpendErasureWriter.outboxRowId(charge))) {
            return false;
        }
        try {
            store.add(charge);
        } catch (RuntimeException e) {
            writesPausedUntil = clock.instant().plus(WRITE_PAUSE);
            LOGGER.debugf("The spend outbox could not be written: %s", sanitize(e.getMessage()));
            return false;
        }
        boolean takenBack = takenBack(check, SpendErasureWriter.outboxRowId(charge), () -> store.eraseCharge(charge.id()));
        // A tenant charge keeps its row, without the user.
        return !takenBack || charge.target() == SpendCharge.Target.TENANT_MONTH;
    }

    private void holdInMemory(SpendCharge charge) {
        List<SpendCharge> dropped = new ArrayList<>();
        synchronized (inMemory) {
            inMemory.addLast(charge);
            while (inMemory.size() > MAX_IN_MEMORY) {
                dropped.add(inMemory.pollFirst());
            }
        }
        for (SpendCharge lost : dropped) {
            LOGGER.warnf("Dropping a %s charge of $%.6f: more than %d are waiting in memory for the store", lost.target(), lost.usd(),
                    MAX_IN_MEMORY);
        }
    }

    /** What one posting did. */
    private enum Applied {
        ADDED,
        /** The counter holds it from an earlier posting. */
        ADDED_BEFORE, NOTHING_TO_ADD, FAILED,
        /** Added and removed again by the erasure guard. */
        TAKEN_BACK;

        boolean counted() {
            return this == ADDED || this == ADDED_BEFORE;
        }

        boolean settled() {
            return counted() || this == NOTHING_TO_ADD;
        }
    }

    private Applied apply(SpendCharge charge, Check check) {
        try {
            Applied applied = charge.target() == SpendCharge.Target.TENANT_MONTH ? applyToTenant(charge) : applyToDay(charge);
            if (applied == Applied.ADDED && charge.target() == SpendCharge.Target.USER_DAY
                    && takenBack(check, SpendErasureWriter.dayRowId(charge),
                            () -> documentSpend.removeUserCharge(charge.id(), charge.epochDay(), charge.usd()))) {
                return Applied.TAKEN_BACK;
            }
            return applied;
        } catch (RuntimeException e) {
            LOGGER.debugf("Posting a %s charge failed: %s", charge.target(), sanitize(e.getMessage()));
            return Applied.FAILED;
        }
    }

    private Applied applyToTenant(SpendCharge charge) {
        if (tenantQuotaService == null) {
            return Applied.NOTHING_TO_ADD;
        }
        CostPosting posting = tenantQuotaService.recordCostOnce(tenantOf(charge), charge.id(), charge.month(), charge.usd());
        if (posting == CostPosting.PERIOD_CLOSED) {
            LOGGER.infof("A tenant charge of $%.6f belongs to %s, which the budget counter has already closed; it is reported to the spend "
                    + "sinks and not added to the current month", charge.usd(), charge.month());
        }
        if (posting == CostPosting.RECORDED_OVER_BUDGET) {
            LOGGER.warnf("The monthly cost budget of tenant '%s' is used up: the last charge was %s for %s %s (group %s)",
                    sanitize(tenantOf(charge)), DocumentSpendGate.usd(charge.usd()), charge.kind(), sanitize(charge.detail()),
                    sanitize(charge.groupId()));
        }
        if (posting == CostPosting.UNAVAILABLE) {
            return Applied.FAILED;
        }
        if (posting == CostPosting.NO_COUNTER || posting == CostPosting.PERIOD_CLOSED) {
            return Applied.NOTHING_TO_ADD;
        }
        return posting == CostPosting.ALREADY_RECORDED ? Applied.ADDED_BEFORE : Applied.ADDED;
    }

    private Applied applyToDay(SpendCharge charge) {
        long today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toEpochDay();
        long oldestRetained = today - Math.max(1, charge.retentionDays()) + 1;
        if (charge.epochDay() < oldestRetained) {
            // Its bucket would already have been deleted.
            return Applied.NOTHING_TO_ADD;
        }
        SubjectKind kind = charge.target() == SpendCharge.Target.USER_DAY ? SubjectKind.USER : SubjectKind.TEAM;
        // The cutoff as of the charge's day, not today: the store dates the bucket's
        // expiry from it, and a late posting must not shorten that. Older buckets go
        // with later writes and the sweep.
        long cutoff = charge.epochDay() - Math.max(1, charge.retentionDays()) + 1;
        return documentSpend.addOnce(charge.id(), kind, charge.subject(), charge.epochDay(), charge.usd(), cutoff).added()
                ? Applied.ADDED
                : Applied.ADDED_BEFORE;
    }

    private String tenantOf(SpendCharge charge) {
        return charge.subject() != null || tenantQuotaService == null
                ? charge.subject()
                : OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId());
    }

    /** A settled tenant charge: the usage metric, and the sinks. */
    private void report(SpendCharge charge, Applied applied) {
        if (charge.target() != SpendCharge.Target.TENANT_MONTH) {
            return;
        }
        if (applied.counted() && tenantQuotaService != null) {
            tenantQuotaService.countSettledCost(tenantOf(charge), charge.usd());
        }
        if (sinks == null) {
            return;
        }
        // The counter has the amount already; only the attribution depends on this.
        boolean withhold = charge.userId() != null && erasureGuard != null
                && erasureGuard.erasedForReading(charge.userId(), null, charge.incurredAt());
        sinks.fire(
                new SpendEvent(tenantOf(charge), null, null, null, withhold ? null : charge.userId(), charge.groupId(), charge.groupConversationId(),
                        charge.kind(), charge.detail(), charge.usd(), charge.unpricedCalls(), charge.inputTokens(), charge.outputTokens(),
                        charge.incurredAt()));
    }

    /** What still waits for {@code userId}, at most {@code max}. */
    public List<SpendCharge> findByUser(String userId, int max) {
        List<SpendCharge> found = new ArrayList<>(store != null ? store.findByUser(userId, max) : List.of());
        synchronized (inMemory) {
            inMemory.stream().filter(charge -> userId.equals(charge.userId())).forEach(found::add);
        }
        return found.size() > max ? found.subList(0, max) : found;
    }

    /**
     * Erases {@code userId}: the user's daily charges are dropped, and tenant
     * charges attributed to them keep the amount without the user.
     *
     * @return how many charges were deleted or changed
     */
    public long eraseUser(String userId) {
        long erased = 0L;
        synchronized (inMemory) {
            List<SpendCharge> anonymous = new ArrayList<>();
            for (Iterator<SpendCharge> it = inMemory.iterator(); it.hasNext();) {
                SpendCharge charge = it.next();
                if (userId.equals(charge.userId())) {
                    it.remove();
                    erased++;
                    if (charge.target() == SpendCharge.Target.TENANT_MONTH) {
                        anonymous.add(charge.withoutUser());
                    }
                }
            }
            anonymous.forEach(inMemory::addLast);
        }
        return erased + (store != null ? store.eraseUser(userId) : 0L);
    }
}
