/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.agenttests;

/**
 * Who started a test run, and what they may decide on its behalf — captured
 * from the request that started it, because the run itself executes on a
 * background thread with no caller.
 * <p>
 * A suite's HITL decision is the starter's decision: it is recorded as made by
 * {@code principal}, and an approval that would let a gated call run for real
 * ({@code toolMode: live} or {@code unmockedTools: live}) is made only when the
 * starter could have made it through the REST or MCP resume — an
 * {@code eddi-admin} or an {@code eddi-approver} (every caller, with
 * authorization off). Approving into a mock, rejecting and letting a pause time
 * out reach nothing outside and stay open to every run.
 *
 * @param principal
 *            the starter's principal name, recorded as the decider
 * @param mayApproveLive
 *            the starter may approve a pause whose approval runs a call live
 * @since 6.8.0
 */
public record RunAuthority(String principal, boolean mayApproveLive) {

    /** The starter, without the right to approve a live call. */
    public static RunAuthority none(String principal) {
        return new RunAuthority(principal, false);
    }
}
