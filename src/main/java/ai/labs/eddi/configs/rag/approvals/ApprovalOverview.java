/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.time.Instant;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The agents that use a personal knowledge base, and which of them its owner
 * lets answer from it.
 *
 * @param agents
 *            what needs the owner first
 * @param notShown
 *            agents that use it, are not approved, and that the caller may not
 *            open
 * @param more
 *            true when there are more than listed
 * @param mayApprove
 *            whether the caller is the owner; an administrator may only take an
 *            approval back
 */
public record ApprovalOverview(List<AgentApproval> agents, int notShown, boolean more, boolean mayApprove) {

    /** Clients translate the names: never rename one. */
    public enum State {
        /** Searched in the owner's conversations with this version. */
        APPROVED,
        /** Never approved: not searched. */
        WAITING,
        /** An earlier version was approved, and this one does something else. */
        CHANGED,
        /** Approved once; no current or deployed version uses the knowledge base. */
        UNUSED
    }

    /**
     * One version of one agent.
     *
     * @param name
     *            null when it has none, or the caller may not open the agent
     * @param current
     *            whether it is the agent's newest version
     * @param approvedVersion
     *            the version approved last; null when none is, and for an approved
     *            one that is not among the approvals read for the list
     * @param changes
     *            what differs from {@code approvedVersion}, for {@code CHANGED}
     * @param changedValues
     *            the prompt snippets and global variables that hold something else
     *            since {@code approvedVersion} was approved, by name
     * @param destinations
     *            the models and servers it names
     * @param problem
     *            why it cannot be approved as it is, and what to do; null when it
     *            can
     * @param seen
     *            stands for what is described here. Sent back with an approval, it
     *            is refused when the agent does something else by then
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record AgentApproval(String agentId, String name, int version, boolean current, boolean deployed, State state,
            Integer approvedVersion, Instant approvedAt, List<ChainPart> changes, List<String> changedValues,
            List<AgentChainReader.Destination> destinations, String problem, String seen) {

        /** For a caller who may not open the agent. */
        AgentApproval withoutDetails() {
            return new AgentApproval(agentId, null, version, current, deployed, state, approvedVersion, approvedAt, changes, List.of(), List.of(),
                    null,
                    null);
        }
    }
}
