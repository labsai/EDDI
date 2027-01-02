/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.FacilitatorCheckpoint;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.FacilitatorConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.FacilitatorMove;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TiePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteConfig;
import ai.labs.eddi.configs.groups.model.HumanTieBreakConfig;

import java.util.List;

/** Groups that reach people in each of the ways a configuration can. */
public final class PeopleFixtures {

    private PeopleFixtures() {
    }

    public static GroupMember human(String principalId) {
        return new GroupMember(principalId, "Person " + principalId, 1, null, MemberType.HUMAN);
    }

    public static GroupMember subGroup(String id) {
        return new GroupMember(id, "Sub", 2, null, MemberType.GROUP);
    }

    public static AgentGroupConfiguration groupOf(GroupMember... members) {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(members));
        return config;
    }

    /**
     * {@code config} with a facilitator that may escalate to {@code principalId}.
     */
    public static AgentGroupConfiguration escalatingTo(AgentGroupConfiguration config, String principalId) {
        config.setFacilitator(new FacilitatorConfig(true, "facilitator", List.of(FacilitatorMove.CONTINUE, FacilitatorMove.ESCALATE_HUMAN),
                FacilitatorCheckpoint.EACH_PHASE, 5, principalId));
        return config;
    }

    /** {@code config} with a vote whose tie {@code principalId} decides. */
    public static AgentGroupConfiguration tieDecidedBy(AgentGroupConfiguration config, String principalId) {
        config.setPhases(List.of(voteDecidedBy(principalId)));
        return config;
    }

    public static DiscussionPhase voteDecidedBy(String principalId) {
        var vote = new VoteConfig(null, null, null, 0, null, false, TiePolicy.HUMAN_DECIDES,
                principalId != null ? new HumanTieBreakConfig(principalId, null, null) : null);
        return new DiscussionPhase("Vote", PhaseType.VOTE, "ALL", null, null, false, null, 1, false, null, false, vote, null);
    }
}
