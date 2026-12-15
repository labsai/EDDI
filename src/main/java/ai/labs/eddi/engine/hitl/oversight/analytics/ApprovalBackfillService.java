/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl.oversight.analytics;

import ai.labs.eddi.engine.audit.IAuditStore;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.hitl.audit.HitlApprovalAudit;
import ai.labs.eddi.engine.hitl.audit.HitlDecisionUnit;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Rebuilds approval-decision facts from the audit ledger: pages the
 * {@code hitl.approval} entries newest first, parses each with
 * {@link HitlApprovalAudit#parse} (schema 1 and 2) and stores the units through
 * the projector. Idempotent — a unit already stored is skipped — so it repairs
 * a gap left by a lost event or a failed write, and imports the decisions made
 * before 6.7 (as {@code legacy} rows).
 * <p>
 * One rebuild runs at a time per node.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class ApprovalBackfillService {

    private static final Logger LOGGER = Logger.getLogger(ApprovalBackfillService.class);

    static final int PAGE_SIZE = 500;
    /** Upper bound of entries one rebuild reads (2 million). */
    static final int MAX_PAGES = 4_000;
    /**
     * Upper bound of pending rows one reconciliation checks. Rows are pending only
     * while a projection is in flight or after one failed, so this is a backlog
     * bound, not a throughput limit.
     */
    static final int RECONCILE_LIMIT = 1_000;
    /** Upper bound of ledger pages read to find one pending row's entry. */
    static final int LEDGER_LOOKUP_PAGES = 20;
    /**
     * How long after its decision a row's ledger entry may still be in flight: the
     * ledger writes asynchronously (a flush every few seconds, re-queued on
     * failure), and the live projection runs as soon as the entry is queued. Until
     * then a row whose entry is not found stays pending instead of settling masked.
     */
    static final Duration LEDGER_GRACE = Duration.ofHours(1);

    private final IAuditStore auditStore;
    private final ApprovalDecisionProjector projector;
    /** Id of the last pending row the previous reconciliation read; null: start. */
    private final AtomicReference<String> reconcileCursor = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();

    private final Clock clock;

    @Inject
    public ApprovalBackfillService(IAuditStore auditStore, ApprovalDecisionProjector projector) {
        this(auditStore, projector, Clock.systemUTC());
    }

    ApprovalBackfillService(IAuditStore auditStore, ApprovalDecisionProjector projector, Clock clock) {
        this.auditStore = auditStore;
        this.projector = projector;
        this.clock = clock;
    }

    /** What a rebuild did. */
    public record Result(long entriesRead, long unitsStored, boolean truncated) {
    }

    /**
     * Settles rows a projection left pending (it failed, or the process stopped,
     * before it confirmed the row against the erased-subject record or handed it to
     * earned autonomy), at most {@value #RECONCILE_LIMIT}. A pending row is stored
     * masked, so its identities are read back from its ledger entry (by
     * conversation) and settled through the same two checks as a fresh projection;
     * a row whose entry is gone or redacted keeps its masked identities. Run by the
     * hourly HITL maintenance and, for the rebuilt window only
     * ({@link #reconcilePending(Instant, Instant)}), after a rebuild; a row that
     * cannot be settled now stays pending.
     * <p>
     * Each run reads the next {@value #RECONCILE_LIMIT} pending rows in id order
     * after the last row the previous run read, and starts from the first again
     * once it reaches the end, so rows that stay pending (their ledger entry is
     * beyond the lookup bound) cannot keep later rows from being settled. The
     * cursor is held in memory, per node; after a restart a node starts from the
     * first pending row.
     *
     * @return how many rows were settled
     */
    public int reconcilePending() {
        String after = reconcileCursor.get();
        List<IApprovalDecisionStore.Pending> pending;
        try {
            pending = projector.pendingRows(after, RECONCILE_LIMIT);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read approval decisions pending the erased-subject check: %s", e.getMessage());
            return 0;
        }
        // Rotate past the rows read, settled or not, so rows that stay pending cannot
        // hold the next run on the same batch; a short batch reached the end.
        String next = pending.size() < RECONCILE_LIMIT ? null : pending.getLast().row().id();
        reconcileCursor.compareAndSet(after, next);
        return settleAll(pending);
    }

    /**
     * As {@link #reconcilePending()}, but only for pending rows decided (paused,
     * when the row has no decision time) in {@code [from, to)}; a row with neither
     * time counts as inside. A bound that is null is open, and with both null this
     * is {@link #reconcilePending()}. A rebuild runs this for the window it
     * rebuilt, so a date-limited rebuild looks up the ledger only for its own rows
     * and hands nothing outside the window to earned autonomy; the hourly
     * maintenance run settles every other pending row.
     * <p>
     * It reads the first {@value #RECONCILE_LIMIT} pending rows of the window (the
     * store applies the window before the limit) in id order and does not move the
     * cursor of {@link #reconcilePending()}: a windowed pass is an extra, not a
     * step of the rotation.
     *
     * @return how many rows were settled
     */
    public int reconcilePending(Instant from, Instant to) {
        if (from == null && to == null) {
            return reconcilePending();
        }
        List<IApprovalDecisionStore.Pending> pending;
        try {
            pending = projector.pendingRows(null, RECONCILE_LIMIT, from, to);
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not read approval decisions pending the erased-subject check: %s", e.getMessage());
            return 0;
        }
        return settleAll(pending.stream().filter(p -> inWindow(p.row(), from, to)).toList());
    }

    private static boolean inWindow(ApprovalDecision row, Instant from, Instant to) {
        Instant at = row.decidedAt() != null ? row.decidedAt() : row.pausedAt();
        if (at == null) {
            return true;
        }
        return (from == null || !at.isBefore(from)) && (to == null || at.isBefore(to));
    }

    private int settleAll(List<IApprovalDecisionStore.Pending> pending) {
        List<ApprovalDecision> settled = new ArrayList<>();
        for (IApprovalDecisionStore.Pending p : pending) {
            ApprovalDecision row = p.row();
            try {
                LedgerLookup lookup = fromLedger(row);
                if (!lookup.complete()) {
                    LOGGER.warnf("The ledger entry of pending approval decision %s was not found within %d entries of its conversation; "
                            + "it stays pending", sanitize(row.id()), LEDGER_LOOKUP_PAGES * PAGE_SIZE);
                    continue;
                }
                if (lookup.row() == null && entryMayBeInFlight(row)) {
                    // Not found yet is not gone: the ledger may not have flushed the entry.
                    continue;
                }
                // Settling hands a live row to earned autonomy before it clears the pending
                // mark, so a rejection whose live hand-off failed reaches it here; a row a
                // rebuild stored is not owed one (its pending mark records that).
                ApprovalDecision now = lookup.row() != null
                        ? projector.settle(lookup.row(), row, p.version(), p.handOff())
                        : projector.settleMasked(row, p.version(), p.handOff());
                if (now != null) {
                    settled.add(now);
                }
            } catch (RuntimeException e) {
                LOGGER.warnf("Pending approval decision %s could not be settled yet: %s", sanitize(row.id()), e.getMessage());
            }
        }
        if (!settled.isEmpty()) {
            LOGGER.infof("Settled %d approval decision row(s) left pending the erased-subject check", settled.size());
        }
        return settled.size();
    }

    /**
     * Whether a row is recent enough that its ledger entry may not have been
     * persisted yet ({@link #LEDGER_GRACE}). A row without a time is not.
     */
    private boolean entryMayBeInFlight(ApprovalDecision row) {
        Instant at = row.decidedAt() != null ? row.decidedAt() : row.pausedAt();
        return at != null && at.isAfter(clock.instant().minus(LEDGER_GRACE));
    }

    /**
     * The result of looking a pending row's entry up in the ledger.
     *
     * @param row
     *            the row as the ledger has it, or null when the entry was not found
     * @param complete
     *            false when the lookup stopped at its page bound: "not found" is
     *            then unknown, not an answer
     */
    record LedgerLookup(ApprovalDecision row, boolean complete) {
    }

    /**
     * The row as the ledger has it: the {@code hitl.approval} entry of the row's
     * conversation that holds its decision, at the row's unit index.
     */
    LedgerLookup fromLedger(ApprovalDecision row) {
        if (row.conversationId() == null || row.decisionId() == null) {
            return new LedgerLookup(null, true);
        }
        for (int page = 0; page < LEDGER_LOOKUP_PAGES; page++) {
            List<AuditEntry> entries = auditStore.getEntries(row.conversationId(), page * PAGE_SIZE, PAGE_SIZE);
            for (AuditEntry entry : entries) {
                if (!HitlApprovalAudit.TASK_ID.equals(entry.taskId())) {
                    continue;
                }
                List<HitlDecisionUnit> units = HitlApprovalAudit.parse(entry);
                int index = row.unitIndex();
                if (index >= 0 && index < units.size() && units.get(index) != null && row.decisionId().equals(units.get(index).decisionId())) {
                    return new LedgerLookup(ApprovalDecision.of(units.get(index), index), true);
                }
            }
            if (entries.size() < PAGE_SIZE) {
                return new LedgerLookup(null, true);
            }
        }
        return new LedgerLookup(null, false);
    }

    /** Whether a rebuild is running on this node. */
    public boolean isRunning() {
        return running.get();
    }

    /**
     * Rebuilds the decisions in {@code [from, to)}.
     *
     * @return the result, or null when another rebuild is already running here
     */
    public Result rebuild(Instant from, Instant to) {
        if (!running.compareAndSet(false, true)) {
            return null;
        }
        long read = 0;
        long stored = 0;
        boolean truncated = true;
        try {
            for (int page = 0; page < MAX_PAGES; page++) {
                List<AuditEntry> entries = auditStore.getEntriesByTask(HitlApprovalAudit.TASK_ID, null, page * PAGE_SIZE, PAGE_SIZE);
                boolean reachedStart = false;
                for (AuditEntry entry : entries) {
                    read++;
                    Instant at = entry.timestamp();
                    if (at != null && to != null && !at.isBefore(to)) {
                        continue;
                    }
                    if (at != null && from != null && at.isBefore(from)) {
                        // Newest first: everything after this is older still.
                        reachedStart = true;
                        break;
                    }
                    stored += projector.project(HitlApprovalAudit.parse(entry), false);
                }
                if (reachedStart || entries.size() < PAGE_SIZE) {
                    truncated = false;
                    break;
                }
            }
            reconcilePending(from, to);
            LOGGER.infof("Approval analytics rebuild read %d hitl.approval entries and stored %d new decision rows%s", read, stored,
                    truncated ? " (stopped at the page limit)" : "");
            return new Result(read, stored, truncated);
        } catch (UnsupportedOperationException e) {
            LOGGER.warnf("The audit store cannot list entries by task; approval analytics cannot be rebuilt: %s", e.getMessage());
            return new Result(read, stored, true);
        } finally {
            running.set(false);
        }
    }
}
