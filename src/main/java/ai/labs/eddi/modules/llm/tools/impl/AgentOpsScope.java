/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools.impl;

import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

/**
 * The groups an agent-operations tool may name: the agent's own group (the one
 * its running discussion belongs to), the teams that group's
 * {@code teamBudget.oversight.teams} lets it read, and any groups the agent's
 * {@code agentOps.scorecard.groupIds} lists — each of them only while the
 * conversation's own user may view it.
 * <p>
 * The view check is the one the REST budget and workspace reads make
 * ({@code ResourceAccessGuard}, VIEW on the group), asked about the
 * conversation's user rather than the model. It runs at <em>call</em> time, not
 * assembly time, so a share withdrawn mid-conversation takes effect on the next
 * call.
 * <p>
 * While people other than that user read the discussion the turn answers into,
 * only the discussion's own group is left: the user's right to view another
 * team says nothing about the right of the people who would read its numbers.
 * That is asked at call time too, since a person can join while a turn runs.
 *
 * @param candidates
 *            own group first, then the others, no duplicates
 * @param mayView
 *            whether the conversation's user may view a group
 * @param ownGroupId
 *            the running discussion's group, or {@code null} for none
 * @param otherPeopleRead
 *            whether somebody other than the conversation's user reads what the
 *            turn answers
 */
public record AgentOpsScope(List<String> candidates, Predicate<String> mayView, String ownGroupId, BooleanSupplier otherPeopleRead) {

    /** What a tool says when {@link #onlyOwnGroup()} holds. */
    static final String OTHER_TEAMS_NOT_SHOWN = "Other people read this discussion, so other teams are not shown here. "
            + "Ask about them in a private chat with the agent.";

    public AgentOpsScope {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        mayView = mayView == null ? id -> false : mayView;
        otherPeopleRead = otherPeopleRead == null ? () -> false : otherPeopleRead;
    }

    /** A scope of a conversation only its own user reads. */
    public AgentOpsScope(List<String> candidates, Predicate<String> mayView) {
        this(candidates, mayView, null, null);
    }

    /** The candidates the user may view right now, in order. */
    public List<String> visible() {
        boolean onlyOwn = onlyOwnGroup();
        return candidates.stream().filter(id -> !onlyOwn || id.equals(ownGroupId)).filter(this::mayViewSafely).toList();
    }

    /** Whether {@code groupId} is both a candidate and viewable. */
    public boolean contains(String groupId) {
        return groupId != null && candidates.contains(groupId) && (groupId.equals(ownGroupId) || !onlyOwnGroup()) && mayViewSafely(groupId);
    }

    /**
     * Whether other people read what the turn answers right now, which leaves only
     * the discussion's own group.
     */
    public boolean onlyOwnGroup() {
        try {
            return otherPeopleRead.getAsBoolean();
        } catch (RuntimeException e) {
            // Fail closed, as for the view check.
            return true;
        }
    }

    private boolean mayViewSafely(String groupId) {
        try {
            return mayView.test(groupId);
        } catch (RuntimeException e) {
            // Fail closed: a check that cannot answer is not a yes.
            return false;
        }
    }
}
