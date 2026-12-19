/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.security;

/**
 * The agent version and the workflow version whose lifecycle tasks are running
 * on this thread — what {@code ${caller:token}} is released from.
 * <p>
 * Bound by {@code LifecycleManager} around the tasks of one workflow, so a
 * nested agent (a group member, a sub-agent) binds its own chain and never
 * inherits its parent's. {@link CallerIdentityContext#propagate} carries it to
 * the threads a turn hands work to (tool calls, cascades), next to the caller.
 *
 * @param agentId
 *            the agent the conversation runs
 * @param agentVersion
 *            the agent version the conversation runs
 * @param workflowId
 *            the workflow whose tasks are executing
 * @param workflowVersion
 *            that workflow's version
 */
public record ExecutingChain(String agentId, Integer agentVersion, String workflowId, Integer workflowVersion) {

    /** Whether every part is known; a chain missing one cannot be vouched for. */
    public boolean isComplete() {
        return agentId != null && !agentId.isBlank() && agentVersion != null && workflowId != null && !workflowId.isBlank()
                && workflowVersion != null;
    }
}
