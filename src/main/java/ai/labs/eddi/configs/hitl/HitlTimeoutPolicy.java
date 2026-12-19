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
     * ({@code pausedAt + approvalTimeout}): {@code null} under an explicit
     * {@code WAIT_INDEFINITELY} — nothing decides such a pause on a timer, also
     * when a duration was configured (for example an inherited {@code AUTO_APPROVE}
     * demoted for a tool pause) — and the stored duration otherwise. No policy is
     * not the same: a group's HUMAN turn and tie-break pause store their timer with
     * no policy, and that timer fires.
     *
     * @param policy
     *            the pause's policy name as stored, or {@code null}
     */
    public static String reportedTimeout(String policy, String approvalTimeout) {
        return WAIT_INDEFINITELY.name().equals(policy) ? null : approvalTimeout;
    }
}
