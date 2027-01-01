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
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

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

    /** Reported costs kept while the state store cannot take them. */
    static final int MAX_UNBOOKED = 1000;

    private record TurnRef(String integrationId, String conversationId) {
    }

    private record Reported(double totalUsd, LocalDate day) {
    }

    /**
     * A turn that was not stored has its cost nowhere but here until it is booked.
     * Held in memory: a node that stops loses what it could not book.
     */
    private final Map<TurnRef, Reported> unbooked = new ConcurrentHashMap<>();

    private record Started(CostKind kind, Instant at) {
    }

    /** Started work whose cost row could not be written yet; in memory as well. */
    private final Map<TurnRef, Started> untracked = new ConcurrentHashMap<>();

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
        track(new TurnRef(integrationId, refId), new Started(kind, clock.instant()));
    }

    private void track(TurnRef ref, Started started) {
        try {
            stateStore.trackCost(ref.integrationId(), ref.conversationId(), started.kind(), started.at());
            untracked.remove(ref);
        } catch (RuntimeException e) {
            boolean kept = untracked.containsKey(ref) || untracked.size() < MAX_UNBOOKED;
            if (kept) {
                untracked.putIfAbsent(ref, started);
            }
            LOGGER.warnf("Watch %s: the cost of %s %s: %s", sanitize(ref.integrationId()), sanitize(ref.conversationId()),
                    kept ? "cannot be counted yet" : "will not be counted", sanitize(e.getMessage()));
        }
    }

    private void trackUntracked(String integrationId) {
        untracked.forEach((ref, started) -> {
            if (ref.integrationId().equals(integrationId)) {
                track(ref, started);
            }
        });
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
        var turn = new TurnRef(integrationId, conversationId);
        var reported = new Reported(costUsd, today());
        if (book(turn, reported)) {
            return;
        }
        if (unbooked.size() < MAX_UNBOOKED) {
            unbooked.merge(turn, reported, (a, b) -> a.totalUsd() >= b.totalUsd() ? a : b);
        } else {
            LOGGER.warnf("Watch %s: the cost of a turn is lost, too many wait to be booked", sanitize(integrationId));
        }
    }

    /** @return false when the reported cost still has to be booked */
    private boolean book(TurnRef turn, Reported reported) {
        try {
            var row = stateStore.readCost(turn.integrationId(), turn.conversationId());
            return row.isPresent() && book(row.get(), reported.totalUsd(), reported.day());
        } catch (RuntimeException e) {
            LOGGER.warnf("Watch %s: the cost of a turn could not be recorded yet: %s", sanitize(turn.integrationId()),
                    sanitize(e.getMessage()));
            return false;
        }
    }

    private void bookUnbooked(String integrationId) {
        unbooked.forEach((turn, reported) -> {
            if (turn.integrationId().equals(integrationId)) {
                track(integrationId, turn.conversationId(), CostKind.AGENT);
                if (book(turn, reported)) {
                    unbooked.remove(turn, reported);
                }
            }
        });
    }

    /** Reads what the watch's open work cost and books what is new. */
    void settle(String integrationId) {
        try {
            Instant now = clock.instant();
            LocalDate today = today();
            trackUntracked(integrationId);
            bookUnbooked(integrationId);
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
        // Those of a watch that no longer polls are never booked.
        LocalDate oldest = today().minusDays(MAX_AGE.toDays());
        unbooked.values().removeIf(reported -> reported.day().isBefore(oldest));
        untracked.values().removeIf(started -> started.at().isBefore(clock.instant().minus(MAX_AGE)));
        try {
            stateStore.purgeCosts(clock.instant().minus(MAX_AGE).minus(Duration.ofDays(1)), today());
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

    /** @return false when another node booked first and the figure may be short */
    private boolean book(TrackedCost row, double totalUsd, LocalDate day) {
        return !isNew(row, totalUsd) || stateStore.bookCost(row.integrationId(), row.refId(), row.countedUsd(), totalUsd, day);
    }

    private LocalDate today() {
        return clock.instant().atZone(ZoneOffset.UTC).toLocalDate();
    }
}
