/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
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
 * node.</li>
 * <li><b>Outage of the outbox itself.</b> It usually shares the counters'
 * database, so the row can fail to be written too. Such charges wait in memory
 * on this node, at most {@link #MAX_IN_MEMORY}, and every {@link #sweep} and an
 * orderly shutdown try to store them. What is lost: charges still in memory
 * when the node dies, and the oldest ones past the cap (each logged).</li>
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

    /** Oldest first; guarded by itself. */
    private final ArrayDeque<SpendCharge> inMemory = new ArrayDeque<>();

    @Inject
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store) {
        this(tenantQuotaService, documentSpend, sinks, store, Clock.systemUTC());
    }

    /**
     * Explicit clock and collaborators (tests); a null {@code store} keeps
     * everything in memory.
     */
    public SpendOutbox(TenantQuotaService tenantQuotaService, IDocumentSpendStore documentSpend, SpendSinks sinks, ISpendOutboxStore store,
            Clock clock) {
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
        if (apply(charge).settled()) {
            fire(charge);
            return;
        }
        if (keep(charge)) {
            LOGGER.warnf("A %s charge of $%.6f could not be posted; stored in the outbox and retried", charge.target(), charge.usd());
        } else {
            LOGGER.warnf("A %s charge of $%.6f could not be posted, and the outbox could not be written; kept in this node's memory and retried",
                    charge.target(), charge.usd());
            holdInMemory(charge);
        }
    }

    @Scheduled(every = "1m", delayed = "1m", identity = "spend-outbox-sweep", concurrentExecution = Scheduled.ConcurrentExecution.SKIP)
    void scheduledSweep() {
        OrgJobs.run("job:SpendOutbox.scheduledSweep", this::sweep);
    }

    /** Posts what is waiting, on any node. Never throws. */
    public void sweep() {
        flushMemory();
        if (store == null) {
            return;
        }
        int failures = 0;
        try {
            for (int i = 0; i < MAX_PER_SWEEP && failures < MAX_FAILURES_IN_A_ROW; i++) {
                Instant now = clock.instant();
                Optional<SpendCharge> next = store.claimNext(now, now.plus(LEASE));
                if (next.isEmpty()) {
                    return;
                }
                failures = replay(next.get(), now.plus(LEASE)) ? 0 : failures + 1;
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("The spend outbox could not be swept; retried with the next sweep: %s", sanitize(e.getMessage()));
        }
    }

    /** Posts a claimed charge; false when it stays in the outbox. */
    private boolean replay(SpendCharge charge, Instant leaseUntil) {
        Applied applied = apply(charge);
        if (!applied.settled()) {
            return false;
        }
        if (store.settle(charge.id())) {
            // Only the caller that removed the row reports the charge, so a sink sees it
            // once although it may be posted twice.
            fire(charge);
        } else if (applied == Applied.ADDED && charge.target() == SpendCharge.Target.USER_DAY && clock.instant().isBefore(leaseUntil)) {
            // Under the lease no other node can have settled the charge, and yet its row is
            // gone: an erasure of the user removed it in between. The bucket this posting
            // just created must not outlive it.
            documentSpend.deleteBySubject(SubjectKind.USER, charge.subject());
        }
        return true;
    }

    /** Stores what waits in memory, or posts it directly without a store. */
    private void flushMemory() {
        List<SpendCharge> waiting;
        synchronized (inMemory) {
            waiting = new ArrayList<>(inMemory);
        }
        for (SpendCharge charge : waiting) {
            boolean posted = store == null && apply(charge).settled();
            if (!posted && !keep(charge)) {
                return;
            }
            boolean removed;
            synchronized (inMemory) {
                removed = inMemory.removeIf(held -> held == charge);
            }
            if (posted && removed) {
                fire(charge);
            } else if (!posted && !removed) {
                // Dropped by the cap, or its user erased, while it was being stored: the row
                // goes, and an entry without the user is stored by the next sweep.
                settleQuietly(charge);
            }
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
            flushMemory();
        }
        int left = inMemoryCount();
        if (left > 0) {
            LOGGER.warnf("Shutting down with %d spend charge(s) that could not be stored; they are lost", left);
        }
    }

    /** How many charges wait in this node's memory. */
    int inMemoryCount() {
        synchronized (inMemory) {
            return inMemory.size();
        }
    }

    private boolean keep(SpendCharge charge) {
        if (store == null) {
            return false;
        }
        try {
            store.add(charge);
            return true;
        } catch (RuntimeException e) {
            LOGGER.debugf("The spend outbox could not be written: %s", sanitize(e.getMessage()));
            return false;
        }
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
        ADDED, NOTHING_TO_ADD, FAILED;

        boolean settled() {
            return this != FAILED;
        }
    }

    private Applied apply(SpendCharge charge) {
        try {
            return charge.target() == SpendCharge.Target.TENANT_MONTH ? applyToTenant(charge) : applyToDay(charge);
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
        if (posting == CostPosting.UNAVAILABLE) {
            return Applied.FAILED;
        }
        return posting == CostPosting.ALREADY_RECORDED || posting == CostPosting.PERIOD_CLOSED ? Applied.NOTHING_TO_ADD : Applied.ADDED;
    }

    private Applied applyToDay(SpendCharge charge) {
        long today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC).toEpochDay();
        long oldestRetained = today - Math.max(1, charge.retentionDays()) + 1;
        if (charge.epochDay() < oldestRetained) {
            // Its bucket would already have been deleted.
            return Applied.NOTHING_TO_ADD;
        }
        SubjectKind kind = charge.target() == SpendCharge.Target.USER_DAY ? SubjectKind.USER : SubjectKind.TEAM;
        return documentSpend.addOnce(charge.id(), kind, charge.subject(), charge.epochDay(), charge.usd(), oldestRetained).added()
                ? Applied.ADDED
                : Applied.NOTHING_TO_ADD;
    }

    private String tenantOf(SpendCharge charge) {
        return charge.subject() != null || tenantQuotaService == null
                ? charge.subject()
                : OrgQuotaKeys.current(tenantQuotaService.getDefaultTenantId());
    }

    private void fire(SpendCharge charge) {
        if (charge.target() != SpendCharge.Target.TENANT_MONTH || sinks == null) {
            return;
        }
        sinks.fire(new SpendEvent(tenantOf(charge), null, null, null, charge.userId(), charge.groupId(), charge.groupConversationId(),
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
