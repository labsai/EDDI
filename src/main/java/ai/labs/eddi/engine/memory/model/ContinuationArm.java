/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory.model;

/**
 * What identifies one armed continuation against a
 * {@link ContinuationWithdrawal}.
 *
 * @param epoch
 *            the conversation's withdrawal epoch the deciding turn loaded, or
 *            {@code null} for a decision or schedule written before the epoch
 *            existed (or by a node that does not know it)
 * @param scheduleId
 *            the id of its schedule row, when there is one
 * @param decisionId
 *            the decision's id, when it has one
 */
public record ContinuationArm(Long epoch, String scheduleId, String decisionId) {
}
