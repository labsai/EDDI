/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import java.time.Instant;
import java.util.List;

/**
 * Durable {@link PendingSubAgentDelete} markers, one per agent id, on MongoDB
 * or PostgreSQL.
 * <p>
 * <strong>Cluster contract.</strong> {@link #claimDue} must hand each due
 * marker to one caller only, as one storage-level step per marker: every node
 * runs the sweep. {@link #complete} and {@link #reschedule} act only while the
 * caller's claim is still the marker's claim, so a {@link #record} that lands
 * while a sweep is retrying (it drops the claim) is never lost: the marker
 * stays and the next sweep retries the union of both.
 * <p>
 * Every method throws {@link StoreException} when the database cannot answer.
 */
public interface IPendingSubAgentDeleteStore {

    /**
     * Records leftovers of {@code agentId}. An existing marker keeps the leftovers
     * it already names (the flags are OR-ed), restarts its attempts, is no longer
     * exhausted and drops any claim.
     *
     * @param firstAttemptAt
     *            when the first retry is due
     */
    void record(String agentId, boolean historyLeft, boolean recordsLeft, Instant firstAttemptAt);

    /**
     * Records a delete whose effect on the current version is unknown: like
     * {@link #record} with both leftovers set, and the marker becomes
     * {@link PendingSubAgentDelete#unconfirmed() unconfirmed} (sticky: a later
     * {@link #record} keeps it) with {@code restoreRecords} added to the ones it
     * already names.
     */
    void recordUnconfirmed(String agentId, List<String> restoreRecords, Instant firstAttemptAt);

    /**
     * Claims up to {@code max} markers that are due at {@code now} and not
     * exhausted, oldest due first: each claimed marker gets {@code claimId} and is
     * not due again until {@code claimUntil}, so a sweep that dies mid-way leaves
     * it to a later one.
     *
     * @return the claimed markers, carrying {@code claimId}
     */
    List<PendingSubAgentDelete> claimDue(Instant now, Instant claimUntil, String claimId, int max);

    /**
     * Deletes the marker — only while {@code claimId} still holds it.
     *
     * @return whether it was deleted
     */
    boolean complete(String agentId, String claimId);

    /**
     * Stores what a failed retry left behind and when to try again (or that
     * retrying stopped), and drops the claim — only while {@code claimId} still
     * holds the marker.
     *
     * @param unconfirmed
     *            {@code true} keeps the marker's {@code unconfirmed} flag and
     *            {@code restoreRecords} as they are; {@code false} (the retry
     *            confirmed the current version gone) clears both
     * @return whether the marker was updated
     */
    boolean reschedule(String agentId, String claimId, boolean historyLeft, boolean recordsLeft, int attempts, Instant nextAttemptAt,
                       boolean exhausted, boolean unconfirmed);

    /** The marker of {@code agentId}, or {@code null}. */
    PendingSubAgentDelete find(String agentId);

    /** The store could not answer. */
    class StoreException extends RuntimeException {
        public StoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
