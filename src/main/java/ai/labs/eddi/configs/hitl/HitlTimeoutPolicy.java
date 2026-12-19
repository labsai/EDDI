/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.hitl;

/**
 * What happens when a human does not decide a pending HITL approval within the
 * configured {@code approvalTimeout}. Shared by the regular (agent) and group
 * surfaces.
 *
 * @since 6.0.0
 */
public enum HitlTimeoutPolicy {
    WAIT_INDEFINITELY, AUTO_APPROVE, AUTO_REJECT, ABORT;

    /**
     * The approval timeout a client may render as a deadline
     * ({@code pausedAt + approvalTimeout}): the stored one under a finite policy,
     * {@code null} under {@code WAIT_INDEFINITELY} or no policy — nothing decides
     * such a pause on a timer, also when a duration was configured (for example an
     * inherited {@code AUTO_APPROVE} demoted for a tool pause).
     *
     * @param policy
     *            the pause's policy name as stored; {@code null} or unknown counts
     *            as no finite policy
     */
    public static String reportedTimeout(String policy, String approvalTimeout) {
        if (policy == null) {
            return null;
        }
        for (HitlTimeoutPolicy value : values()) {
            if (value.name().equals(policy)) {
                return value == WAIT_INDEFINITELY ? null : approvalTimeout;
            }
        }
        return null;
    }
}
