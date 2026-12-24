/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import java.time.Instant;

/**
 * What one delegation may still cost the conversation that made it. Written
 * when the delegation is admitted and removed when its caller's stored
 * conversation carries the whole charge ({@code DelegationCharges}). Holds
 * conversation ids and amounts only.
 *
 * @param id
 *            also travels in the callee's turn context, which is how the
 *            callee's stored steps are recognised as this delegation's
 * @param parentId
 *            the delegation the caller's own turn was reached by; null at the
 *            top
 * @param callerConversationId
 *            null once that conversation was deleted while {@code parentId}
 *            still counts this delegation
 * @param callerStep
 *            the caller's step count when it delegated
 * @param calleeConversationId
 *            null until the callee's conversation has an id, once it is
 *            deleted, and once settled
 * @param allowanceUsd
 *            what the callee was handed
 * @param chargedUsd
 *            what the caller's deleted conversation had charged; before that
 *            its own steps say it
 * @param anyTurn
 *            whether the callee's start turn already is the delegation's last
 *            one; false while its message turn is still to come
 * @param calleeSpentUsd
 *            what the callee's own turns cost, delegations they charged
 *            included; null while they can still spend
 * @param settledUsd
 *            what the delegation finally cost in all; null while it is open
 * @param expiresAt
 *            when a callee that never finished stops being waited for
 */
public record DelegationAllowance(String id, String parentId, String callerConversationId, int callerStep, String calleeConversationId,
        double allowanceUsd, double chargedUsd, boolean anyTurn, Double calleeSpentUsd, Double settledUsd, Instant expiresAt) {
}
