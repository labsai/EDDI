/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.hitl;

import static org.mockito.Mockito.times;
import static org.mockito.Mockito.reset;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.IAgentGroupStore;
import ai.labs.eddi.engine.security.GroupHumanMembers;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.HumanRequestDetail;
import ai.labs.eddi.configs.hitl.model.ToolApprovalsConfig;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

import jakarta.ws.rs.NotFoundException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class HitlAccessGuardTest {

    OwnershipValidator ownershipValidator;
    IConversationService conversationService;
    IConversationDescriptorStore descriptorStore;
    IGroupConversationService groupConversationService;
    SecurityIdentity identity;
    HitlAccessGuard guard;

    @BeforeEach
    void setup() {
        ownershipValidator = mock(OwnershipValidator.class);
        conversationService = mock(IConversationService.class);
        descriptorStore = mock(IConversationDescriptorStore.class);
        groupConversationService = mock(IGroupConversationService.class);
        // A member still in the group, unless a test says otherwise.
        when(groupConversationService.pendingMember(any())).thenReturn(GroupHumanMembers.PendingMember.MEMBER);
        identity = mock(SecurityIdentity.class);
        guard = new HitlAccessGuard(identity, ownershipValidator, descriptorStore,
                conversationService, groupConversationService);
    }

    private void callerNamed(String name) {
        Principal p = mock(Principal.class);
        when(p.getName()).thenReturn(name);
        when(identity.getPrincipal()).thenReturn(p);
    }

    @Test
    void listScopedPendingApprovals_adminSeesAll() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        when(conversationService.listPendingApprovals(50)).thenReturn(List.of());

        List<PendingApprovalSummary> result = guard.listScopedPendingApprovals(50);

        assertTrue(result.isEmpty());
        verify(conversationService).listPendingApprovals(50);
        verify(conversationService, never()).listPendingApprovals(anyString(), anyInt());
    }

    @Test
    void listScopedPendingApprovals_approverSeesAll() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(true);
        when(conversationService.listPendingApprovals(30)).thenReturn(List.of());

        guard.listScopedPendingApprovals(30);

        verify(conversationService).listPendingApprovals(30);
        verify(conversationService, never()).listPendingApprovals(anyString(), anyInt());
    }

    @Test
    void listScopedPendingApprovals_ownerSeesOnlyOwn() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        callerNamed("alice");
        when(conversationService.listPendingApprovals("alice", 50)).thenReturn(List.of());

        guard.listScopedPendingApprovals(50);

        verify(conversationService).listPendingApprovals("alice", 50);
        verify(conversationService, never()).listPendingApprovals(anyInt());
    }

    @Test
    void listScopedPendingApprovals_anonymousSeesNothing() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(null);

        List<PendingApprovalSummary> result = guard.listScopedPendingApprovals(50);

        assertTrue(result.isEmpty());
        verify(conversationService, never()).listPendingApprovals(anyInt());
        verify(conversationService, never()).listPendingApprovals(anyString(), anyInt());
    }

    @Test
    void requireConversationHitlAccess_allowed_returnsOwner() throws Exception {
        ConversationDescriptor descriptor = mock(ConversationDescriptor.class);
        when(descriptor.getUserId()).thenReturn("owner1");
        when(descriptorStore.readDescriptor("c1", 0)).thenReturn(descriptor);

        String owner = guard.requireConversationHitlAccess("c1");

        assertEquals("owner1", owner);
        verify(ownershipValidator).requireOwnerAdminOrApprover(identity, "owner1", "conversation");
    }

    @Test
    void requireConversationHitlAccess_denied_throwsForbidden() throws Exception {
        ConversationDescriptor descriptor = mock(ConversationDescriptor.class);
        when(descriptor.getUserId()).thenReturn("owner1");
        when(descriptorStore.readDescriptor("c1", 0)).thenReturn(descriptor);
        doThrow(new ForbiddenException("no"))
                .when(ownershipValidator).requireOwnerAdminOrApprover(eq(identity), eq("owner1"), eq("conversation"));

        assertThrows(ForbiddenException.class, () -> guard.requireConversationHitlAccess("c1"));
    }

    @Test
    void requireConversationHitlAccess_missingDescriptor_nonAdminFailsClosed() throws Exception {
        when(descriptorStore.readDescriptor("c1", 0)).thenThrow(new ResourceNotFoundException("not found"));
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);

        assertThrows(ForbiddenException.class, () -> guard.requireConversationHitlAccess("c1"));
    }

    @Test
    void requireConversationHitlAccess_missingDescriptor_adminReturnsNull() throws Exception {
        when(descriptorStore.readDescriptor("c1", 0)).thenThrow(new ResourceNotFoundException("not found"));
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);

        assertNull(guard.requireConversationHitlAccess("c1"));
    }

    @SuppressWarnings("unchecked")
    private ConversationAccessGuard withTurnGuard() throws Exception {
        ConversationDescriptor descriptor = mock(ConversationDescriptor.class);
        when(descriptor.getUserId()).thenReturn("owner1");
        when(descriptorStore.readDescriptor("c1", 0)).thenReturn(descriptor);
        var turnGuard = mock(ConversationAccessGuard.class);
        Instance<ConversationAccessGuard> instance = mock(Instance.class);
        when(instance.isResolvable()).thenReturn(true);
        when(instance.get()).thenReturn(turnGuard);
        guard.conversationAccessGuardInstance = instance;
        return turnGuard;
    }

    @Test
    void requireConversationResumeAccess_owner_mustStillPassTheTurnCheck() throws Exception {
        var turnGuard = withTurnGuard();
        // The owner's share on the agent was revoked: the turn check refuses.
        doThrow(new ForbiddenException("no use")).when(turnGuard).requireConversationTurnAccess("c1");

        assertThrows(ForbiddenException.class, () -> guard.requireConversationResumeAccess("c1", new HitlDecision()));
        verify(turnGuard).requireConversationTurnAccess("c1");
    }

    @Test
    void requireConversationResumeAccess_approverDecidesByRole() throws Exception {
        var turnGuard = withTurnGuard();
        when(ownershipValidator.isApprover(identity)).thenReturn(true);

        assertEquals("owner1", guard.requireConversationResumeAccess("c1", new HitlDecision()));
        verify(turnGuard, never()).requireConversationTurnAccess(anyString());
    }

    @Test
    void requireConversationResumeAccess_adminDecidesByRole() throws Exception {
        var turnGuard = withTurnGuard();
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);

        assertEquals("owner1", guard.requireConversationResumeAccess("c1", new HitlDecision()));
        verify(turnGuard, never()).requireConversationTurnAccess(anyString());
    }

    // ---- toolApprovals.deciders ---------------------------------------------

    private void pausedOnToolCall(ToolApprovalsConfig.Deciders deciders) throws Exception {
        var effective = new ToolApprovalsConfig();
        effective.setDeciders(deciders);
        var batch = new PendingToolCallBatch();
        batch.setEffectiveToolApprovals(effective);
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPauseType("TOOL_CALL");
        snapshot.setHitlPendingToolCalls(batch);
        when(conversationService.getConversationMemoryTail("c1")).thenReturn(ConversationMemoryTail.ofFullSnapshot(snapshot));
    }

    @Test
    void requireConversationResumeAccess_roleOnly_refusesTheOwner() throws Exception {
        var turnGuard = withTurnGuard();
        pausedOnToolCall(ToolApprovalsConfig.Deciders.ROLE_ONLY);

        assertThrows(ForbiddenException.class, () -> guard.requireConversationResumeAccess("c1", new HitlDecision()));
        verify(turnGuard, never()).requireConversationTurnAccess(anyString());
        // The owner still sees the pause: reading it is the plain HITL access.
        assertEquals("owner1", guard.requireConversationHitlAccess("c1"));
    }

    @Test
    void requireConversationResumeAccess_roleOnly_admitsTheApprover() throws Exception {
        withTurnGuard();
        pausedOnToolCall(ToolApprovalsConfig.Deciders.ROLE_ONLY);
        when(ownershipValidator.isApprover(identity)).thenReturn(true);

        assertEquals("owner1", guard.requireConversationResumeAccess("c1", new HitlDecision()));
    }

    @Test
    void requireConversationResumeAccess_ownerOrRole_admitsTheOwnerAsBefore() throws Exception {
        var turnGuard = withTurnGuard();
        pausedOnToolCall(ToolApprovalsConfig.Deciders.OWNER_OR_ROLE);

        assertEquals("owner1", guard.requireConversationResumeAccess("c1", new HitlDecision()));
        verify(turnGuard).requireConversationTurnAccess("c1");
    }

    @Test
    void requireConversationResumeAccess_unreadablePause_failsClosedForTheOwner() throws Exception {
        withTurnGuard();
        when(conversationService.getConversationMemoryTail("c1")).thenThrow(new ResourceStoreException("down"));

        assertThrows(ForbiddenException.class, () -> guard.requireConversationResumeAccess("c1", new HitlDecision()));
    }

    // ---- owner binding to the checked pause ---------------------------------

    private void pausedAt(String pauseType, Instant pausedAt) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPauseType(pauseType);
        snapshot.setHitlPausedAt(pausedAt);
        when(conversationService.getConversationMemoryTail("c1")).thenReturn(ConversationMemoryTail.ofFullSnapshot(snapshot));
    }

    @Test
    void requireConversationResumeAccess_owner_isBoundToTheCheckedToolPause() throws Exception {
        withTurnGuard();
        pausedAt("TOOL_CALL", Instant.ofEpochMilli(1_000L));
        var decision = new HitlDecision();

        assertEquals("owner1", guard.requireConversationResumeAccess("c1", decision));
        assertTrue(decision.isOwnerBound());
        assertEquals("1000", decision.getOwnerCheckedPauseId());
    }

    @Test
    void requireConversationResumeAccess_owner_isBoundToACheckedRulePause() throws Exception {
        withTurnGuard();
        pausedAt("RULE", Instant.ofEpochMilli(2_000L));
        var decision = new HitlDecision();

        guard.requireConversationResumeAccess("c1", decision);
        assertTrue(decision.isOwnerBound());
        assertEquals("2000", decision.getOwnerCheckedPauseId());
    }

    @Test
    void requireConversationResumeAccess_owner_withNoCurrentPause_isBoundToNoPause() throws Exception {
        withTurnGuard();
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.IN_PROGRESS);
        when(conversationService.getConversationMemoryTail("c1")).thenReturn(ConversationMemoryTail.ofFullSnapshot(snapshot));
        var decision = new HitlDecision();

        guard.requireConversationResumeAccess("c1", decision);
        assertTrue(decision.isOwnerBound(), "an owner checked while nothing was paused must not be left unbound");
        assertEquals(HitlDecision.NO_PAUSE_CHECKED, decision.getOwnerCheckedPauseId());
    }

    @Test
    void requireConversationResumeAccess_approverAndAdmin_areNotBound() throws Exception {
        withTurnGuard();
        pausedAt("TOOL_CALL", Instant.ofEpochMilli(1_000L));
        when(ownershipValidator.isApprover(identity)).thenReturn(true);
        var byApprover = new HitlDecision();
        guard.requireConversationResumeAccess("c1", byApprover);
        assertFalse(byApprover.isOwnerBound());
        assertNull(byApprover.getOwnerCheckedPauseId());

        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        var byAdmin = new HitlDecision();
        guard.requireConversationResumeAccess("c1", byAdmin);
        assertFalse(byAdmin.isOwnerBound());
    }

    @Test
    void requireConversationResumeAccess_refusedOwner_isNotBound() throws Exception {
        withTurnGuard();
        pausedOnToolCall(ToolApprovalsConfig.Deciders.ROLE_ONLY);
        var decision = new HitlDecision();

        assertThrows(ForbiddenException.class, () -> guard.requireConversationResumeAccess("c1", decision));
        assertFalse(decision.isOwnerBound());
    }

    // ---- group surface -----------------------------------------------------

    private PendingApprovalSummary groupSummaryOwnedBy(String gcId, String ownerId) {
        return new PendingApprovalSummary(gcId, "agent-1", ownerId, Instant.now(), "needs review", "AUTO_APPROVE");
    }

    @Test
    void listScopedGroupPendingApprovals_adminSeesAll() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        when(groupConversationService.listGroupPendingApprovals(null, 25))
                .thenReturn(List.of(groupSummaryOwnedBy("gc-1", "alice"), groupSummaryOwnedBy("gc-2", "bob")));

        List<PendingApprovalSummary> result = guard.listScopedGroupPendingApprovals(null, 25);

        assertEquals(2, result.size());
    }

    @Test
    void listScopedGroupPendingApprovals_ownerFilteredToOwn() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        callerNamed("bob");
        when(groupConversationService.listGroupPendingApprovals("g1", 10))
                .thenReturn(List.of(groupSummaryOwnedBy("gc-bob", "bob"), groupSummaryOwnedBy("gc-other", "alice")));

        List<PendingApprovalSummary> result = guard.listScopedGroupPendingApprovals("g1", 10);

        assertEquals(1, result.size());
        assertEquals("gc-bob", result.get(0).getConversationId());
    }

    @Test
    void listScopedGroupPendingApprovals_anonymousSeesNothing() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        when(identity.getPrincipal()).thenReturn(null);
        when(groupConversationService.listGroupPendingApprovals("g1", 10))
                .thenReturn(List.of(groupSummaryOwnedBy("gc-1", "alice")));

        assertTrue(guard.listScopedGroupPendingApprovals("g1", 10).isEmpty());
    }

    @Test
    void requireGroupConversationHitlAccess_allowed() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getGroupId()).thenReturn("g1");
        when(gc.getUserId()).thenReturn("owner1");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);

        guard.requireGroupConversationHitlAccess("g1", "gc1");

        verify(ownershipValidator).requireOwnerAdminOrApprover(identity, "owner1", "group conversation");
    }

    @Test
    void requireGroupConversationHitlAccess_wrongGroup_throwsNotFound() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getGroupId()).thenReturn("g2");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);

        assertThrows(NotFoundException.class,
                () -> guard.requireGroupConversationHitlAccess("g1", "gc1"));
        verify(ownershipValidator, never()).requireOwnerAdminOrApprover(any(), any(), any());
    }

    @Test
    void requireGroupConversationHitlAccess_denied_throwsForbidden() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getGroupId()).thenReturn("g1");
        when(gc.getUserId()).thenReturn("owner1");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        doThrow(new ForbiddenException("no"))
                .when(ownershipValidator).requireOwnerAdminOrApprover(eq(identity), eq("owner1"), eq("group conversation"));

        assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationHitlAccess("g1", "gc1"));
    }

    // =================================================================
    // I6 — requireGroupHumanInputAccess (speaking ≠ approving)
    // =================================================================

    private GroupConversation humanPausedGc() throws Exception {
        GroupConversation gc = new GroupConversation();
        gc.setId("gc1");
        gc.setGroupId("g1");
        gc.setUserId("owner1");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        return gc;
    }

    @Test
    void humanInputAccess_thePendingMemberThemselves_allowed() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        humanPausedGc();
        callerNamed("hannah");

        guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
    }

    @Test
    void humanInputAccess_adminBreakGlass_allowed() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        humanPausedGc();
        callerNamed("some-admin");

        guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
    }

    @Test
    void humanInputAccess_ownerAndApprover_forbidden_speakingIsNotApproving() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        when(ownershipValidator.isApprover(identity)).thenReturn(true);
        humanPausedGc();
        // The conversation OWNER, who is also an approver — may decide approvals,
        // but must never speak AS another human.
        callerNamed("owner1");

        assertThrows(ForbiddenException.class,
                () -> guard.requireGroupHumanInputAccess("g1", "gc1", "hannah"));
    }

    @Test
    void humanInputAccess_wrongGroupPath_404sWithoutLeaking() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        humanPausedGc();
        callerNamed("hannah");

        assertThrows(NotFoundException.class,
                () -> guard.requireGroupHumanInputAccess("other-group", "gc1", "hannah"));
    }

    @Test
    void humanInputAccess_authDisabled_noOp() {
        when(ownershipValidator.isAuthEnabled()).thenReturn(false);

        guard.requireGroupHumanInputAccess("g1", "gc1", "anyone");

        verify(ownershipValidator, never()).isAdmin(any());
    }

    @Test
    void readAccess_pendingMemberMayReadTheStatusOfTheirTurn() throws Exception {
        var gc = humanPausedGc();
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput("hannah", "Hannah", 0, 0, 1,
                "OPINION", "the prompt", "SKIP_TURN", Instant.now()));
        callerNamed("hannah");
        // Not owner, not admin, not approver — the strict guard would refuse.
        doThrow(new ForbiddenException("no"))
                .when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

        guard.requireGroupConversationReadAccess("g1", "gc1");
    }

    @Test
    void readAccess_strangerStillRefused_andWrongGroup404s() throws Exception {
        var gc = humanPausedGc();
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput("hannah", "Hannah", 0, 0, 1,
                "OPINION", "the prompt", "SKIP_TURN", Instant.now()));
        callerNamed("mallory");
        doThrow(new ForbiddenException("no"))
                .when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

        assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationReadAccess("g1", "gc1"));
        assertThrows(NotFoundException.class,
                () -> guard.requireGroupConversationReadAccess("other-group", "gc1"));
    }

    @Test
    void groupInbox_pendingMemberSeesTheirTurn_withoutOwningTheConversation() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        callerNamed("hannah");
        var ownTurn = new PendingApprovalSummary("gc1", null, "owner1", Instant.now(), "waiting", null);
        ownTurn.setPendingMemberId("hannah");
        var someoneElses = new PendingApprovalSummary("gc2", null, "owner2", Instant.now(), "waiting", null);
        someoneElses.setPendingMemberId("bob");
        when(groupConversationService.listGroupPendingApprovals(null, 50)).thenReturn(List.of(ownTurn, someoneElses));

        List<PendingApprovalSummary> result = guard.listScopedGroupPendingApprovals(null, 50);

        assertEquals(1, result.size());
        assertEquals("gc1", result.get(0).getConversationId());
    }

    // =================================================================
    // A person taken out of the group while a turn waited on them
    // =================================================================

    private GroupConversation pausedOnHannah() throws Exception {
        var gc = humanPausedGc();
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput("hannah", "Hannah", 0, 0, 1,
                "OPINION", "the prompt", "SKIP_TURN", Instant.now()));
        return gc;
    }

    @Test
    void removedMember_mayNoLongerAnswerTheTurn_andIsToldWhy() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        var gc = pausedOnHannah();
        when(groupConversationService.pendingMember(gc)).thenReturn(GroupHumanMembers.PendingMember.REMOVED);
        callerNamed("hannah");

        var refused = assertThrows(ForbiddenException.class, () -> guard.requireGroupHumanInputAccess("g1", "gc1", "hannah"));

        assertEquals(GroupHumanMembers.REMOVED_MESSAGE, refused.getMessage());
    }

    @Test
    void removedMember_anAdministratorCanStillAnswerForThem() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        var gc = pausedOnHannah();
        when(groupConversationService.pendingMember(gc)).thenReturn(GroupHumanMembers.PendingMember.REMOVED);
        callerNamed("some-admin");

        guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
    }

    @Test
    void removedMember_mayNoLongerReadTheStatusOrThePrompt() throws Exception {
        var gc = pausedOnHannah();
        when(groupConversationService.pendingMember(gc)).thenReturn(GroupHumanMembers.PendingMember.REMOVED);
        callerNamed("hannah");
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

        var refused = assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationReadAccess("g1", "gc1"));
        assertEquals(GroupHumanMembers.REMOVED_MESSAGE, refused.getMessage());
        assertFalse(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void memberStillInTheGroup_readsThePrompt() throws Exception {
        var gc = pausedOnHannah();
        callerNamed("hannah");

        assertTrue(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void removedMember_whoOwnsTheDiscussion_keepsTheOwnersRead() throws Exception {
        var gc = pausedOnHannah();
        gc.setUserId("hannah");
        when(groupConversationService.pendingMember(gc)).thenReturn(GroupHumanMembers.PendingMember.REMOVED);
        when(ownershipValidator.isOwner(identity, "hannah")).thenReturn(true);
        callerNamed("hannah");

        guard.requireGroupConversationReadAccess("g1", "gc1");
        assertTrue(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void groupInbox_aRemovedMemberNoLongerSeesTheTurn_theOwnerStillDoes() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        var turn = new PendingApprovalSummary("gc1", null, "owner1", Instant.now(), "waiting", null);
        turn.setPendingMemberId("hannah");
        turn.setPendingMemberRemoved(Boolean.TRUE);
        when(groupConversationService.listGroupPendingApprovals(null, 50)).thenReturn(List.of(turn));

        callerNamed("hannah");
        assertTrue(guard.listScopedGroupPendingApprovals(null, 50).isEmpty());

        callerNamed("owner1");
        assertEquals(1, guard.listScopedGroupPendingApprovals(null, 50).size());
    }

    @Test
    void uncheckedMembership_isRefusedForNow_withATryAgainText() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        var gc = pausedOnHannah();
        when(groupConversationService.pendingMember(gc)).thenReturn(GroupHumanMembers.PendingMember.UNCHECKED);
        callerNamed("hannah");
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

        var submit = assertThrows(ForbiddenException.class, () -> guard.requireGroupHumanInputAccess("g1", "gc1", "hannah"));
        assertEquals(GroupHumanMembers.UNCHECKED_MESSAGE, submit.getMessage());
        var read = assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationReadAccess("g1", "gc1"));
        assertEquals(GroupHumanMembers.UNCHECKED_MESSAGE, read.getMessage());
        assertFalse(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void uncheckedMembership_keepsTheTurnInTheInbox() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        // The listing marks only a member known to be removed.
        var turn = new PendingApprovalSummary("gc1", null, "owner1", Instant.now(), "waiting", null);
        turn.setPendingMemberId("hannah");
        when(groupConversationService.listGroupPendingApprovals(null, 50)).thenReturn(List.of(turn));
        callerNamed("hannah");

        assertEquals(1, guard.listScopedGroupPendingApprovals(null, 50).size());
    }

    /**
     * One read of the group per decision: a guard that asked "removed?" and then
     * "unchecked?" could get a failed read for the first and a successful one,
     * without the member, for the second, and match neither refusal.
     */
    @Test
    void firstReadFails_secondReadFindsTheMemberGone_isNeverAdmitted() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());
        var store = mock(IAgentGroupStore.class);
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(store.getCurrentResourceId("g1")).thenReturn(current);
        callerNamed("hannah");

        for (int path = 0; path < 3; path++) {
            var gc = pausedOnHannah();
            // Fails once, then answers with a configuration hannah is not in.
            reset(store);
            when(store.getCurrentResourceId("g1")).thenReturn(current);
            when(store.read("g1", 1)).thenThrow(new IResourceStore.ResourceStoreException("down")).thenReturn(new AgentGroupConfiguration());
            when(groupConversationService.pendingMember(gc)).thenAnswer(inv -> GroupHumanMembers.pendingMember(store, gc));
            switch (path) {
                case 0 -> assertEquals(GroupHumanMembers.UNCHECKED_MESSAGE,
                        assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationReadAccess("g1", "gc1")).getMessage());
                case 1 -> assertFalse(guard.mayReadPendingHumanPrompt(gc));
                default -> assertEquals(GroupHumanMembers.UNCHECKED_MESSAGE,
                        assertThrows(ForbiddenException.class, () -> guard.requireGroupHumanInputAccess("g1", "gc1", "hannah")).getMessage());
            }
            verify(store, times(1)).read("g1", 1);
        }
    }

    /** hannah's pause without a speaker position, judged against a group. */
    private GroupConversation pausedWithoutAPosition(HumanRequestDetail detail, AgentGroupConfiguration group) throws Exception {
        var gc = humanPausedGc();
        gc.setPendingHumanInput(new GroupConversation.PendingHumanInput("hannah", "Hannah", 0, 0, -1, "OPINION", "the prompt", "SKIP_TURN",
                Instant.now(), detail));
        var store = mock(IAgentGroupStore.class);
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(store.getCurrentResourceId("g1")).thenReturn(current);
        when(store.read("g1", 1)).thenReturn(group);
        when(groupConversationService.pendingMember(gc)).thenAnswer(inv -> GroupHumanMembers.pendingMember(store, gc));
        return gc;
    }

    private static HumanRequestDetail task() {
        return new HumanRequestDetail(HumanRequestDetail.KIND_TASK, List.of(), "task-1", null, null);
    }

    @Test
    void removedMember_mayNoLongerReadOrCompleteATask_anAdministratorStillCan() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());
        var gc = pausedWithoutAPosition(task(), new AgentGroupConfiguration());
        callerNamed("hannah");

        assertEquals(GroupHumanMembers.REMOVED_MESSAGE,
                assertThrows(ForbiddenException.class, () -> guard.requireGroupHumanInputAccess("g1", "gc1", "hannah")).getMessage());
        assertEquals(GroupHumanMembers.REMOVED_MESSAGE,
                assertThrows(ForbiddenException.class, () -> guard.requireGroupConversationReadAccess("g1", "gc1")).getMessage());
        assertFalse(guard.mayReadPendingHumanPrompt(gc));

        when(ownershipValidator.isAdmin(identity)).thenReturn(true);
        callerNamed("some-admin");
        guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
        assertTrue(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void memberStillInTheGroup_readsAndCompletesTheirTask() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());
        var group = new AgentGroupConfiguration();
        group.setMembers(List.of(new GroupMember("hannah", "Hannah", 1, null, MemberType.HUMAN)));
        var gc = pausedWithoutAPosition(task(), group);
        callerNamed("hannah");

        guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
        guard.requireGroupConversationReadAccess("g1", "gc1");
        assertTrue(guard.mayReadPendingHumanPrompt(gc));
    }

    @Test
    void tieBreakAndEscalation_stayOpenToAnAddresseeWhoIsNoMember() throws Exception {
        when(ownershipValidator.isAuthEnabled()).thenReturn(true);
        doThrow(new ForbiddenException("no")).when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());
        for (HumanRequestDetail detail : Arrays.asList(null, HumanRequestDetail.tieBreak(List.of("a", "b"), 0, "NO_DECISION"))) {
            var gc = pausedWithoutAPosition(detail, new AgentGroupConfiguration());
            callerNamed("hannah");

            guard.requireGroupHumanInputAccess("g1", "gc1", "hannah");
            guard.requireGroupConversationReadAccess("g1", "gc1");
            assertTrue(guard.mayReadPendingHumanPrompt(gc));
        }
    }
}
