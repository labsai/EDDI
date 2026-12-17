/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime;

import ai.labs.eddi.engine.model.CoordinatorStatus;
import ai.labs.eddi.engine.model.DeadLetterEntry;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Conversation coordinator — ensures sequential message processing per
 * conversation. Extends {@link IEventBus} to inherit the pluggable event bus
 * contract.
 *
 * <p>
 * Also provides status introspection and dead-letter management for the
 * Coordinator Dashboard (Item 5.30).
 * </p>
 *
 * @author ginccc
 */
public interface IConversationCoordinator extends IEventBus {
    // submitInOrder is inherited from IEventBus

    // ==================== Status Methods ====================

    /**
     * @return the coordinator type: "in-memory" or "nats"
     */
    default String getCoordinatorType() {
        return "in-memory";
    }

    /**
     * @return true if the coordinator is connected and operational
     */
    default boolean isConnected() {
        return true;
    }

    /**
     * @return detailed connection status string
     */
    default String getConnectionStatus() {
        return "CONNECTED";
    }

    /**
     * @return per-conversation queue depths (conversationId → number of queued
     *         tasks)
     */
    default Map<String, Integer> getQueueDepths() {
        return Collections.emptyMap();
    }

    /**
     * @return total number of tasks processed since startup
     */
    default long getTotalProcessed() {
        return 0;
    }

    /**
     * @return total number of tasks dead-lettered since startup
     */
    default long getTotalDeadLettered() {
        return 0;
    }

    /**
     * @return full status snapshot
     */
    default CoordinatorStatus getStatus() {
        return new CoordinatorStatus(getCoordinatorType(), isConnected(), getConnectionStatus(), getQueueDepths().size(), getTotalProcessed(),
                getTotalDeadLettered(), getQueueDepths());
    }

    // ==================== Dead-Letter Methods ====================

    /**
     * @return list of dead-letter entries
     */
    default List<DeadLetterEntry> getDeadLetters() {
        return Collections.emptyList();
    }

    /**
     * One page of dead-letter entries, oldest first: at most {@code limit} entries
     * that come after the entry with id {@code after} ({@code null} or blank: from
     * the start).
     * <p>
     * A cursor that names an entry which is no longer there (it was replayed or
     * discarded between two page requests) must not send the caller back to the
     * first page, or a client that follows the cursor never ends. This default
     * pages {@link #getDeadLetters()}, whose ids are ascending numbers, and carries
     * on after the cursor's number; a cursor it cannot place at all gets an empty
     * page. A coordinator whose entries live elsewhere overrides it and reads the
     * page from there.
     */
    default List<DeadLetterEntry> getDeadLetters(int limit, String after) {
        List<DeadLetterEntry> all = getDeadLetters();
        int start = 0;
        if (after != null && !after.isBlank()) {
            start = -1;
            for (int i = 0; i < all.size(); i++) {
                if (after.equals(all.get(i).id())) {
                    start = i + 1;
                    break;
                }
            }
            if (start < 0) {
                Long cursor = parseEntryNumber(after);
                if (cursor == null) {
                    return List.of();
                }
                start = all.size();
                for (int i = 0; i < all.size(); i++) {
                    Long number = parseEntryNumber(all.get(i).id());
                    if (number != null && number > cursor) {
                        start = i;
                        break;
                    }
                }
            }
        }
        return List.copyOf(all.subList(Math.min(start, all.size()), Math.min(all.size(), start + Math.max(0, limit))));
    }

    private static Long parseEntryNumber(String id) {
        try {
            return id == null ? null : Long.valueOf(id.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * @return one dead-letter entry, if it exists
     */
    default Optional<DeadLetterEntry> getDeadLetter(String entryId) {
        return getDeadLetters().stream().filter(e -> e.id().equals(entryId)).findFirst();
    }

    /**
     * Removes an entry after its replay was submitted. The replay itself — a NEW
     * turn built from the entry's captured input — is performed by the admin API
     * through the conversation service; the failed task object is gone and is never
     * re-run.
     *
     * @param entryId
     *            the dead-letter entry ID
     * @return true if the entry was found and removed
     */
    default boolean replayDeadLetter(String entryId) {
        return false;
    }

    /**
     * Discard (acknowledge/remove) a dead-letter entry.
     *
     * @param entryId
     *            the dead-letter entry ID
     * @return true if the entry was found and discarded
     */
    default boolean discardDeadLetter(String entryId) {
        return false;
    }

    /**
     * Removes every dead letter of one conversation — GDPR erasure: a dead letter
     * carries the failed turn's input.
     *
     * @return the number of entries removed
     */
    default int purgeDeadLetters(String conversationId) {
        return 0;
    }

    /**
     * Purge all dead-letter entries.
     *
     * @return the number of entries purged
     */
    default int purgeDeadLetters() {
        return 0;
    }

    /**
     * Called by the graceful shutdown as soon as it starts, before the drain: a
     * coordinator stops admitting work it has not started yet. The cluster
     * coordinator fails the turns still waiting for a conversation lease, which
     * answers them 409 + Retry-After so the client retries on another node. A no-op
     * in memory, where every queued turn runs during the drain.
     */
    default void beginShutdown() {
    }

    /**
     * Called by the graceful shutdown after the drain, whether it completed or
     * timed out. The cluster coordinator releases the leases this node still holds,
     * so those conversations continue on other nodes at once.
     */
    default void completeShutdown() {
    }
}
