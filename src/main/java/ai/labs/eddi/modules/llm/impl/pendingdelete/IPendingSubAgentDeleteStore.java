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
 * runs the sweep. {@link #complete}, {@link #reschedule} and
 * {@link #removeRestoreRecord} act only while the caller's claim is still the
 * marker's claim, so a {@link #record} or {@link #recordIntent} that lands
 * while a sweep is retrying (they drop the claim) is never lost: the marker
 * stays and the next sweep retries the union of both.
 * <p>
 * Every method throws {@link StoreException} when the database cannot answer.
 */
public interface IPendingSubAgentDeleteStore {

    /**
     * Records leftovers of {@code agentId}, whose current version is known to be
     * gone. An existing marker keeps the leftovers it already names (the flags are
     * OR-ed), restarts its attempts, is no longer exhausted, drops any claim, and
     * is confirmed: {@code unconfirmed}, {@code restoreRecords} and
     * {@code intentId} are cleared.
     *
     * @param firstAttemptAt
     *            when the first retry is due
     */
    void record(String agentId, boolean historyLeft, boolean recordsLeft, Instant firstAttemptAt);

    /**
     * Records, before a permanent delete starts, that it is about to: the marker
     * becomes {@link PendingSubAgentDelete#unconfirmed() unconfirmed} with both
     * leftovers set, its attempts restart, it is no longer exhausted, drops any
     * claim and carries {@code intentId}.
     *
     * @param restoreRecords
     *            added to the ones the marker already names, or replacing them when
     *            {@code supersede} is set (an explicit undeploy: an earlier
     *            teardown's records must not be put back over it)
     */
    void recordIntent(String agentId, String intentId, List<String> restoreRecords, boolean supersede, Instant firstAttemptAt);

    /**
     * Deletes the marker while it still carries {@code intentId}: the teardown that
     * wrote it found nothing left.
     *
     * @return whether it was deleted
     */
    boolean clearIntent(String agentId, String intentId);

    /**
     * The teardown that wrote {@code intentId} kept the agent: removes the restore
     * records that end in {@code :intentId} (it put them back itself), then deletes
     * the marker if it still carries {@code intentId} and names no other restore
     * record, or else clears {@code intentId} and leaves it to the sweep.
     */
    void withdrawIntent(String agentId, String intentId);

    /**
     * Drops every restore record of {@code agentId}'s marker, if there is one: an
     * explicit undeploy is newer than whatever an earlier teardown meant to put
     * back.
     */
    void clearRestoreRecords(String agentId);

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
     * Removes one restore record — only while {@code claimId} still holds the
     * marker. Idempotent.
     *
     * @return whether the claim still holds the marker
     */
    boolean removeRestoreRecord(String agentId, String claimId, String restoreRecord);

    /**
     * Stores what a failed retry left behind and when to try again (or that
     * retrying stopped), and drops the claim — only while {@code claimId} still
     * holds the marker.
     *
     * @param unconfirmed
     *            {@code true} keeps the marker's {@code unconfirmed} flag,
     *            {@code restoreRecords} and {@code intentId} as they are;
     *            {@code false} (the retry confirmed the current version gone)
     *            clears all three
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
