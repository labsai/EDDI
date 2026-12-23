/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import java.time.Instant;

/**
 * What one delegation may still cost the conversation that made it. Written
 * when the delegation is admitted and removed when its caller has charged it;
 * one that is still there when the caller's turn is over belongs to a callee
 * whose outcome the caller did not see. Holds conversation ids and amounts
 * only.
 *
 * @param id
 *            also travels in the callee's turn context, which is how the
 *            callee's stored steps are recognised as this delegation's
 * @param parentId
 *            the delegation the caller's own turn was reached by; null at the
 *            top
 * @param callerStep
 *            the caller's step count when it delegated
 * @param calleeConversationId
 *            null until the callee's conversation has an id, and once settled
 * @param allowanceUsd
 *            what the callee was handed
 * @param chargedUsd
 *            the part the caller has already charged to its own steps
 * @param anyTurn
 *            whether the callee's start turn already is the delegation's last
 *            one; false while its message turn is still to come
 * @param settledUsd
 *            what the delegation finally cost beyond {@code chargedUsd}; null
 *            while it is open
 * @param expiresAt
 *            when a callee that never finished stops being waited for
 */
public record DelegationAllowance(String id, String parentId, String callerConversationId, int callerStep, String calleeConversationId,
        double allowanceUsd, double chargedUsd, boolean anyTurn, Double settledUsd, Instant expiresAt) {
}
