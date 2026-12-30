/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch;

import ai.labs.eddi.configs.groups.IGroupConversationStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.CostKind;
import ai.labs.eddi.integrations.watch.ledger.IWatchStateStore.TrackedCost;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Counts what the conversations and group discussions a watch started cost, for
 * its {@code dailyCostBudgetUsd}. The figures are EDDI's own: the
 * conversation's {@code audit:cost} total and the group conversation's
 * {@code totalCost}. Each check books the difference to what was counted before
 * to the UTC day of the check, so work that goes on after an approval is
 * counted too.
 * <p>
 * The tenant quota and a team's budget apply to the same work on their own;
 * nothing here touches them. Never throws: an unreadable cost is read again.
 */
@ApplicationScoped
public class WatchCostSettlement {

    private static final Logger LOGGER = Logger.getLogger(WatchCostSettlement.class);

    /** Work older than this is read a last time and then no more. */
    static final Duration MAX_AGE = Duration.ofDays(7);
    /**
     * A conversation waiting for its next turn is followed this long after it
     * started.
     */
    static final Duration IDLE_AFTER = Duration.ofHours(24);
    /** Work older than this is read at most every {@link #OLD_RECHECK}. */
    static final Duration YOUNG = Duration.ofHours(1);
    static final Duration OLD_RECHECK = Duration.ofMinutes(15);
    /** Rows one settlement reads. */
    static final int BATCH = 200;

    private final IWatchStateStore stateStore;
    private final IConversationMemoryStore conversationStore;
    private final IGroupConversationStore groupStore;

    Clock clock = Clock.systemUTC();

    @Inject
    public WatchCostSettlement(IWatchStateStore stateStore, IConversationMemoryStore conversationStore, IGroupConversationStore groupStore) {
        this.stateStore = stateStore;
        this.conversationStore = conversationStore;
        this.groupStore = groupStore;
    }

    /** Remembers work a watch started. */
    void track(String integrationId, String refId, CostKind kind) {
        if (refId == null) {
            return;
        }
        try {
            stateStore.trackCost(integrationId, refId, kind, clock.instant());
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: the cost of %s will not be counted: %s", sanitize(integrationId), sanitize(refId),
                    sanitize(e.getMessage()));
        }
    }

    /**
     * Books a cost that a finished turn reported itself. It may be more than what
     * is stored, when the turn ran but its write failed.
     */
    void observe(String integrationId, String conversationId, Double costUsd) {
        if (conversationId == null) {
            return;
        }
        // The turn can finish before the start returns.
        track(integrationId, conversationId, CostKind.AGENT);
        if (costUsd == null) {
            return;
        }
        try {
            stateStore.readCost(integrationId, conversationId).ifPresent(row -> book(row, costUsd, today()));
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: the cost of a turn could not be recorded yet: %s", sanitize(integrationId), sanitize(e.getMessage()));
        }
    }

    /** Reads what the watch's open work cost and books what is new. */
    void settle(String integrationId) {
        try {
            Instant now = clock.instant();
            LocalDate today = today();
            for (TrackedCost row : stateStore.openCosts(integrationId, BATCH)) {
                if (Thread.currentThread().isInterrupted()) {
                    return;
                }
                if (row.checkedAt() != null && row.startedAt().isBefore(now.minus(YOUNG))
                        && row.checkedAt().isAfter(now.minus(OLD_RECHECK))) {
                    continue;
                }
                settle(row, now, today);
            }
            stateStore.deleteClosedCosts(integrationId, today);
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: its costs could not be settled: %s", sanitize(integrationId), sanitize(e.getMessage()));
        }
    }

    /** Removes rows nothing settles any more. */
    void purge() {
        try {
            stateStore.purgeCosts(clock.instant().minus(MAX_AGE).minus(Duration.ofDays(1)));
        } catch (RuntimeException e) {
            LOGGER.debugf("Old watch cost rows could not be removed: %s", sanitize(e.getMessage()));
        }
    }

    /** What the stored work says now; {@code costUsd} null when it is gone. */
    private record Reading(Double costUsd, boolean finished) {
    }

    private void settle(TrackedCost row, Instant now, LocalDate today) {
        boolean expired = row.startedAt().isBefore(now.minus(MAX_AGE));
        try {
            Reading reading = row.kind() == CostKind.GROUP ? group(row) : conversation(row, now);
            boolean fresh = reading.costUsd() != null && isNew(row, reading.costUsd());
            if (fresh) {
                book(row, reading.costUsd(), today);
            }
            // Finished work is read once more, in case its last figure came late; and a
            // figure that another node's booking kept out is read again too.
            boolean closed = expired || reading.costUsd() == null || reading.finished() && !fresh && row.checkedAt() != null;
            stateStore.markCostChecked(row.integrationId(), row.refId(), now, closed);
        } catch (IResourceStore.ResourceNotFoundException e) {
            stateStore.markCostChecked(row.integrationId(), row.refId(), now, true);
        } catch (IResourceStore.ResourceStoreException | RuntimeException e) {
            LOGGER.debugf("Watch %s: the cost of %s could not be read: %s", sanitize(row.integrationId()), sanitize(row.refId()),
                    sanitize(e.getMessage()));
            // To the back of the queue, so that it does not keep others from being read.
            stateStore.markCostChecked(row.integrationId(), row.refId(), now, expired);
        }
    }

    private Reading conversation(TrackedCost row, Instant now)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        ConversationMemorySnapshot snapshot = conversationStore.loadConversationMemorySnapshot(row.refId());
        if (snapshot == null) {
            return new Reading(null, true);
        }
        ConversationState state = snapshot.getConversationState();
        boolean finished = state == ConversationState.ENDED || state == ConversationState.ERROR
                || state == ConversationState.EXECUTION_INTERRUPTED
                || state == ConversationState.READY && row.startedAt().isBefore(now.minus(IDLE_AFTER));
        return new Reading(ConversationMemoryUtilities.totalCost(snapshot), finished);
    }

    private Reading group(TrackedCost row) throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        GroupConversation conversation = groupStore.read(row.refId());
        if (conversation == null) {
            return new Reading(null, true);
        }
        var state = conversation.getState();
        boolean finished = state == GroupConversation.GroupConversationState.COMPLETED
                || state == GroupConversation.GroupConversationState.FAILED
                || state == GroupConversation.GroupConversationState.REJECTED
                || state == GroupConversation.GroupConversationState.CANCELLED
                || state == GroupConversation.GroupConversationState.CLOSED;
        return new Reading(conversation.getTotalCost(), finished);
    }

    private static boolean isNew(TrackedCost row, double totalUsd) {
        // NaN fails every comparison, so it is not new.
        return Double.isFinite(totalUsd) && totalUsd > row.countedUsd();
    }

    private void book(TrackedCost row, double totalUsd, LocalDate today) {
        if (isNew(row, totalUsd)) {
            // False when another node booked first; the next check sees its figure.
            stateStore.bookCost(row.integrationId(), row.refId(), row.countedUsd(), totalUsd, today);
        }
    }

    private LocalDate today() {
        return clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
    }
}
