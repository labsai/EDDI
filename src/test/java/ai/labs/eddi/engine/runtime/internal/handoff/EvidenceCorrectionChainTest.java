/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.runtime.internal.handoff;

import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.configs.groups.InMemoryEvidenceSheetStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.EvidenceConfig;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptPolicy;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.AcceptRule;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.GroupHandoffConfig;
import ai.labs.eddi.configs.groups.model.HandoffPolicies.IntakeMode;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.internal.groups.GroupSigningGuard;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.groups.evidence.EvidenceService;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.Actor;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.ClaimPatch;
import ai.labs.eddi.engine.groups.evidence.EvidenceService.SourceInput;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Two teams that use each other's claims, over the real handoff service: a
 * correction is not sent back along the chain it came from.
 */
class EvidenceCorrectionChainTest {

    private static final String A = "team-a";
    private static final String B = "team-b";

    /**
     * The quoted claim text is an agent's and nobody signed it, so a team with a
     * verifying member gets a person's correction for review, not on its backlog.
     */
    @Test
    @SuppressWarnings("unchecked")
    void aPersonsCorrectionIsReviewedWhereAMemberVerifies() throws Exception {
        var workspaces = new HandoffFakes.WorkspaceStore();
        IAgentGroupStore groupStore = mock(IAgentGroupStore.class);
        var resourceId = mock(IResourceStore.IResourceId.class);
        when(resourceId.getVersion()).thenReturn(1);
        var owner = new AgentGroupConfiguration();
        owner.setEvidenceConfig(new EvidenceConfig(true, List.of(B), List.of()));
        var reader = new AgentGroupConfiguration();
        reader.setEvidenceConfig(new EvidenceConfig(true, List.of(), List.of(A)));
        reader.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null,
                new AcceptPolicy(List.of(new AcceptRule("group:" + A, IntakeMode.AUTO, null)), 0, 0)));
        when(groupStore.getCurrentResourceId(A)).thenReturn(resourceId);
        when(groupStore.getCurrentResourceId(B)).thenReturn(resourceId);
        when(groupStore.read(A, 1)).thenReturn(owner);
        when(groupStore.read(B, 1)).thenReturn(reader);
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        var meters = new SimpleMeterRegistry();
        // A team with a verifying member: only a signing agent's text is taken.
        var handoffs = new TeamHandoffService(workspaces, groupStore, new HandoffFakes.QuotaStore(), mock(AuditLedgerService.class), meters,
                admissions, 3, Duration.ofDays(30), Clock.systemUTC(),
                (config, agentId) -> !GroupSigningGuard.UNSIGNED_AUTHOR.equals(agentId));
        var store = new InMemoryEvidenceSheetStore();
        var service = new EvidenceService(store, groupStore, handoffs, meters);

        String sheet = service.create(A, "From A", "u").value().getId();
        service.addClaim(A, sheet, "a", null, List.of(new SourceInput("https://example.org", null, null, "PRIMARY", null, null)), null);
        service.useClaims(B, sheet, List.of("c1"), 2, "B's article");
        service.updateClaim(A, sheet, "c1", null, new ClaimPatch(null, "RETRACTED", null, null), Actor.NONE);

        assertEquals("QUEUED_FOR_REVIEW", store.read(sheet).getUsages().getFirst().notices().getFirst().outcome());
        assertEquals(0, workspaces.find(B).getBacklog().size());
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCorrectsBCorrectsBackAndTheChainEnds() throws Exception {
        var workspaces = new HandoffFakes.WorkspaceStore();
        IAgentGroupStore groupStore = mock(IAgentGroupStore.class);
        for (String[] pair : new String[][]{{A, B}, {B, A}}) {
            var config = new AgentGroupConfiguration();
            config.setEvidenceConfig(new EvidenceConfig(true, List.of(pair[1]), List.of(pair[1])));
            config.setHandoffConfig(new GroupHandoffConfig(null, null, 0, 0, 0, null,
                    new AcceptPolicy(List.of(new AcceptRule("group:" + pair[1], IntakeMode.AUTO, null)), 0, 0)));
            var resourceId = mock(IResourceStore.IResourceId.class);
            when(resourceId.getVersion()).thenReturn(1);
            when(groupStore.getCurrentResourceId(pair[0])).thenReturn(resourceId);
            when(groupStore.read(pair[0], 1)).thenReturn(config);
        }
        Instance<HandoffAdmission> admissions = mock(Instance.class);
        when(admissions.isUnsatisfied()).thenReturn(true);
        var meters = new SimpleMeterRegistry();
        var handoffs = new TeamHandoffService(workspaces, groupStore, new HandoffFakes.QuotaStore(), mock(AuditLedgerService.class), meters,
                admissions, 3, Duration.ofDays(30), Clock.systemUTC());
        var store = new InMemoryEvidenceSheetStore();
        var service = new EvidenceService(store, groupStore, handoffs, meters);
        var source = List.of(new SourceInput("https://example.org", null, null, "PRIMARY", null, null));

        String sheetA = service.create(A, "From A", "u").value().getId();
        service.addClaim(A, sheetA, "a", null, source, null);
        String sheetB = service.create(B, "From B", "u").value().getId();
        service.addClaim(B, sheetB, "b", null, source, null);
        service.useClaims(B, sheetA, List.of("c1"), 2, "B's article");
        service.useClaims(A, sheetB, List.of("c1"), 2, "A's article");

        service.updateClaim(A, sheetA, "c1", null, new ClaimPatch("a corrected", null, null, null), Actor.NONE);
        var backlog = workspaces.find(B).getBacklog();
        assertEquals(1, backlog.size());

        // B's cadence discussion works that task and inherits its chain.
        var discussion = new GroupConversation();
        HandoffLineage.stamp(discussion, backlog.all(), workspaces.find(B));
        var chain = discussion.handoffStateOrCreate();
        service.updateClaim(B, sheetB, "c1", null, new ClaimPatch("b corrected", null, null, null),
                new Actor("u", "agent-b", "gc-b", chain.getHop(), chain.getLineage()));

        assertEquals(0, workspaces.find(A) == null ? 0 : workspaces.find(A).getBacklog().size());
        assertEquals("LOOP", store.read(sheetB).getUsages().getFirst().notices().getFirst().outcome());
    }
}
