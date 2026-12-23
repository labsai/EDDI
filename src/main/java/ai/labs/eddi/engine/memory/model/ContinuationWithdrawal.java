/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.model;

import java.util.List;

/**
 * What a conversation remembers about the self-continuations that were
 * withdrawn from it, stored at the top level of its document as
 * {@code continuationWithdrawal}. It outlives the schedule rows a cancel
 * deletes by name, so an arm, a recovery or a fire that started before the
 * cancel still finds that it lost.
 * <p>
 * Written only by the two withdrawals of {@code IConversationMemoryStore},
 * never by a turn: every other write keeps what is stored, and drops a
 * {@link PendingContinuation} it covers. It moves neither the conversation's
 * revision nor its fence, so a cancel never fails a turn in flight.
 *
 * @param epoch
 *            raised by every withdrawal of the whole conversation (a cancel, an
 *            end). A decision carries the epoch its turn loaded; one from a
 *            lower epoch is withdrawn. At least the wall clock in milliseconds,
 *            so it keeps growing even after a node that does not know the field
 *            dropped it from the document
 * @param version
 *            raised by every withdrawal, the ones of a single decision
 *            included: how a full-document write learns that the stored value
 *            is newer than the one it loaded. At least the wall clock, for the
 *            same reason as the epoch
 * @param withdrawn
 *            decision ids and schedule ids withdrawn one by one: decisions of a
 *            turn that lost its lease, and records and rows that carry no
 *            epoch. Only the latest {@link #MAX_WITHDRAWN}
 */
public record ContinuationWithdrawal(long epoch, long version, List<String> withdrawn) {

    /** How many single ids are remembered; the oldest go first. */
    public static final int MAX_WITHDRAWN = 32;

    /**
     * Whether this continuation was withdrawn. One without an epoch is withdrawn
     * only when it is named: nothing else tells whether it was decided before or
     * after the cancel.
     */
    public boolean covers(ContinuationArm arm) {
        if (arm == null) {
            return false;
        }
        if (arm.epoch() != null && arm.epoch() < epoch) {
            return true;
        }
        return withdrawn != null && (arm.scheduleId() != null && withdrawn.contains(arm.scheduleId())
                || arm.decisionId() != null && withdrawn.contains(arm.decisionId()));
    }

    /** Whether the decision of this outbox record was withdrawn. */
    public boolean covers(PendingContinuation pending) {
        return pending != null && covers(new ContinuationArm(pending.getEpoch(), null, pending.getDecisionId()));
    }
}
