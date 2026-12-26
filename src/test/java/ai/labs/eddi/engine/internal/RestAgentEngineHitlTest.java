/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.descriptor.model.ConversationDescriptor;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.hitl.tools.MandatoryApprovalRefusedException;
import ai.labs.eddi.engine.hitl.tools.MandatoryApproverCheck;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.security.Principal;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for HITL REST endpoints in {@link RestAgentEngine}.
 */
class RestAgentEngineHitlTest {

    private static final String CONVERSATION_ID = "conv-rest-hitl";
    private static final String USER_ID = "test-user";
    private static final int AGENT_TIMEOUT = 30;

    @Mock
    private IConversationService conversationService;
    @Mock
    private IConversationDescriptorStore conversationDescriptorStore;
    @Mock
    private SecurityIdentity identity;
    @Mock
    private OwnershipValidator ownershipValidator;
    @Mock
    private Principal principal;
    @Mock
    private IHitlToolJournalStore hitlToolJournalStore;
    @Mock
    private IConversationMemoryStore conversationMemoryStore;

    private RestAgentEngine restAgentEngine;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);

        // Default: ownership check passes (descriptor found, owner matches)
        var descriptor = new ConversationDescriptor();
        descriptor.setUserId(USER_ID);
        doReturn(descriptor).when(conversationDescriptorStore).readDescriptor(anyString(), anyInt());
        doNothing().when(ownershipValidator).requireOwnerOrAdmin(any(), any(), any());

        // Identity principal for resumeConversation (not tested here but needed)
        doReturn(principal).when(identity).getPrincipal();
        doReturn(USER_ID).when(principal).getName();

        // Real guard wired with the same mocks — the HITL ownership check and the
        // owner-scoped listing now live here, so every assertion below still exercises
        // that logic end-to-end through the delegating REST endpoint.
        var hitlAccessGuard = new HitlAccessGuard(
                identity, ownershipValidator, conversationDescriptorStore, conversationService,
                mock(IGroupConversationService.class));
        var conversationAccessGuard = new ConversationAccessGuard(
                identity, ownershipValidator, conversationDescriptorStore);
        restAgentEngine = new RestAgentEngine(
                conversationService, conversationMemoryStore, identity, ownershipValidator,
                conversationAccessGuard, mock(ResourceAccessGuard.class), hitlAccessGuard, hitlToolJournalStore, mock(AgentDisplayNameResolver.class),
                AGENT_TIMEOUT);
    }

    // =========================================================================
    // cancelConversation
    // =========================================================================

    @Nested
    @DisplayName("cancelConversation")
    class CancelConversation {

        @BeforeEach
        void callerOwnsTheConversation() {
            doReturn(true).when(ownershipValidator).isOwner(identity, USER_ID);
        }

        @Test
        @DisplayName("returns 200 OK when the service reports CANCELLED, attributing the caller")
        void returns200Ok() throws Exception {
            doReturn(IConversationService.CancelOutcome.CANCELLED)
                    .when(conversationService).cancelConversation(eq(CONVERSATION_ID), eq(ControlSignal.CANCEL_GRACEFUL), any());

            Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

            assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
            // the cancelling principal is threaded through for audit attribution
            verify(conversationService).cancelConversation(CONVERSATION_ID, ControlSignal.CANCEL_GRACEFUL, USER_ID);
        }

        @Test
        @DisplayName("returns 404 when the conversation does not exist")
        void returns404WhenUnknown() throws Exception {
            doReturn(IConversationService.CancelOutcome.NOT_FOUND)
                    .when(conversationService).cancelConversation(eq(CONVERSATION_ID), eq(ControlSignal.CANCEL_GRACEFUL), any());

            Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

            assertEquals(Response.Status.NOT_FOUND.getStatusCode(), response.getStatus());
        }

        @Test
        @DisplayName("returns 409 when there is nothing to cancel")
        void returns409WhenNothingToCancel() throws Exception {
            doReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL)
                    .when(conversationService).cancelConversation(eq(CONVERSATION_ID), eq(ControlSignal.CANCEL_GRACEFUL), any());

            Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

            assertEquals(Response.Status.CONFLICT.getStatusCode(), response.getStatus());
        }

        // L9 (security review 2026-10-15): the approver role decides pauses; it is
        // not a licence to stop any user's executing turn.

        @Nested
        @DisplayName("an approver who is neither owner nor admin")
        class ApproverOnly {

            @BeforeEach
            void approverOnly() {
                doReturn(false).when(ownershipValidator).isOwner(eq(identity), any());
                doReturn(false).when(ownershipValidator).isAdmin(identity);
                doReturn(true).when(ownershipValidator).isApprover(identity);
            }

            @Test
            @DisplayName("cancels through the paused-only path — one CAS on AWAITING_HUMAN, never the full cancel")
            void cancelsAPausedConversation() throws Exception {
                doReturn(IConversationService.CancelOutcome.CANCELLED)
                        .when(conversationService).cancelPausedConversation(eq(CONVERSATION_ID), any());

                Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

                assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
                verify(conversationService).cancelPausedConversation(CONVERSATION_ID, USER_ID);
                verify(conversationService, never()).cancelConversation(any(), any(), any());
            }

            @Test
            @DisplayName("is refused with 403 when the conversation is not awaiting a decision (the CAS found nothing to cancel)")
            void cannotCancelAnExecutingTurn() throws Exception {
                doReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL)
                        .when(conversationService).cancelPausedConversation(eq(CONVERSATION_ID), any());

                assertThrows(ForbiddenException.class, () -> restAgentEngine.cancelConversation(CONVERSATION_ID));

                verify(conversationService, never()).cancelConversation(any(), any(), any());
            }

            @Test
            @DisplayName("an unknown conversation is still a 404")
            void unknownConversationIs404() throws Exception {
                doReturn(IConversationService.CancelOutcome.NOT_FOUND)
                        .when(conversationService).cancelPausedConversation(eq(CONVERSATION_ID), any());

                Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

                assertEquals(Response.Status.NOT_FOUND.getStatusCode(), response.getStatus());
            }
        }

        @Test
        @DisplayName("an admin cancels an executing conversation through the full cancel")
        void adminIsNotStateLimited() throws Exception {
            doReturn(false).when(ownershipValidator).isOwner(eq(identity), any());
            doReturn(true).when(ownershipValidator).isAdmin(identity);
            doReturn(IConversationService.CancelOutcome.CANCELLED)
                    .when(conversationService).cancelConversation(eq(CONVERSATION_ID), eq(ControlSignal.CANCEL_GRACEFUL), any());

            Response response = restAgentEngine.cancelConversation(CONVERSATION_ID);

            assertEquals(Response.Status.OK.getStatusCode(), response.getStatus());
            verify(conversationService, never()).cancelPausedConversation(any(), any());
        }

        @Test
        @DisplayName("the owner cancels an executing conversation through the full cancel")
        void ownerIsNotStateLimited() throws Exception {
            doReturn(IConversationService.CancelOutcome.CANCELLED)
                    .when(conversationService).cancelConversation(eq(CONVERSATION_ID), eq(ControlSignal.CANCEL_GRACEFUL), any());

            restAgentEngine.cancelConversation(CONVERSATION_ID);

            verify(conversationService, never()).cancelPausedConversation(any(), any());
        }
    }

    // =========================================================================
    // listPendingApprovals
    // =========================================================================

    @Nested
    @DisplayName("listPendingApprovals")
    class ListPendingApprovals {

        private PendingApprovalSummary summaryOwnedBy(String conversationId, String ownerId) {
            return new PendingApprovalSummary(
                    conversationId, "agent-1", ownerId, Instant.now(), "needs review", "AUTO_APPROVE");
        }

        @Test
        @DisplayName("admin sees all summaries")
        void adminSeesAll() throws Exception {
            doReturn(true).when(ownershipValidator).isAdmin(identity);
            doReturn(List.of(summaryOwnedBy("conv-1", USER_ID), summaryOwnedBy("conv-2", "someone-else")))
                    .when(conversationService).listPendingApprovals(anyInt());

            List<PendingApprovalSummary> result = restAgentEngine.listPendingApprovals(200);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("approver sees all summaries (they must be able to list what they can decide)")
        void approverSeesAll() throws Exception {
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(true).when(ownershipValidator).isApprover(identity);
            doReturn(List.of(summaryOwnedBy("conv-1", USER_ID), summaryOwnedBy("conv-2", "someone-else")))
                    .when(conversationService).listPendingApprovals(anyInt());

            List<PendingApprovalSummary> result = restAgentEngine.listPendingApprovals(200);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("non-admin uses the owner-scoped query (filter applied before the limit)")
        void nonAdminSeesOnlyOwn() throws Exception {
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(false).when(ownershipValidator).isApprover(identity);
            // the owner filter is pushed into the query — the service is invoked
            // with the caller's id, never post-filtered from the global listing
            doReturn(List.of(summaryOwnedBy("conv-mine", USER_ID)))
                    .when(conversationService).listPendingApprovals(eq(USER_ID), anyInt());

            List<PendingApprovalSummary> result = restAgentEngine.listPendingApprovals(200);

            assertEquals(1, result.size());
            assertEquals("conv-mine", result.get(0).getConversationId());
            verify(conversationService).listPendingApprovals(USER_ID, 200);
            verify(conversationService, never()).listPendingApprovals(anyInt());
        }

        @Test
        @DisplayName("anonymous caller sees nothing (fail-closed)")
        void anonymousSeesNothing() throws Exception {
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(false).when(ownershipValidator).isApprover(identity);
            doReturn(null).when(identity).getPrincipal();
            doReturn(List.of(summaryOwnedBy("conv-1", USER_ID)))
                    .when(conversationService).listPendingApprovals(anyInt());

            List<PendingApprovalSummary> result = restAgentEngine.listPendingApprovals(200);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("returns empty list when no pending approvals")
        void returnsEmptyList() throws Exception {
            doReturn(true).when(ownershipValidator).isAdmin(identity);
            doReturn(List.of()).when(conversationService).listPendingApprovals(anyInt());

            List<PendingApprovalSummary> result = restAgentEngine.listPendingApprovals(200);

            assertNotNull(result);
            assertTrue(result.isEmpty());
        }
    }

    // =========================================================================
    // resumeConversation — input bounds
    // =========================================================================

    @Nested
    @DisplayName("resumeConversation input validation")
    class ResumeInputValidation {

        @Test
        @DisplayName("decision note longer than 4096 chars → 400, service never called")
        void oversizedNoteRejected() throws Exception {
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            decision.setNote("x".repeat(4097));

            Response response = restAgentEngine.resumeConversation(CONVERSATION_ID, decision);

            assertEquals(400, response.getStatus(), "oversized note must be rejected with 400");
            verify(conversationService, never()).resumeConversation(anyString(), any(), any());
        }

        @Test
        @DisplayName("H4b: a decision for a pause that is no longer current → 409 naming the changed pause")
        void pauseMismatchIs409() throws Exception {
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            decision.setPauseId("1000");
            doThrow(new IConversationService.PauseMismatchException("changed"))
                    .when(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());

            Response response = restAgentEngine.resumeConversation(CONVERSATION_ID, decision);

            assertEquals(409, response.getStatus());
            assertTrue(String.valueOf(response.getEntity()).contains("pauseId no longer current"));
        }

        @Test
        @DisplayName("an approval of a mandatory call this approver cannot give → 403 with the fixed refusal text")
        void mandatoryApprovalRefusedIs403() throws Exception {
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            doThrow(new MandatoryApprovalRefusedException(MandatoryApproverCheck.REFUSED_NOT_USER))
                    .when(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());

            Response response = restAgentEngine.resumeConversation(CONVERSATION_ID, decision);

            assertEquals(403, response.getStatus());
            assertEquals(MandatoryApproverCheck.REFUSED_NOT_USER, response.getEntity());
        }

        @Test
        @DisplayName("H4b: approval-status reports the pauseId a decision passes back")
        void approvalStatusReportsPauseId() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
            snapshot.setHitlPausedAt(Instant.ofEpochMilli(1_700_000_000_123L));
            doReturn(snapshot).when(conversationService).getConversationMemorySnapshot(CONVERSATION_ID);
            lenient().doReturn(snapshot).when(conversationService).getConversationMemorySnapshotForApprover(CONVERSATION_ID);
            lenient().doAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot)).when(conversationService)
                    .getConversationMemoryTail(CONVERSATION_ID);

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, null);

            @SuppressWarnings("unchecked")
            var summary = (Map<String, Object>) response.getEntity();
            assertEquals("1700000000123", summary.get("pauseId"));
        }

        @Test
        @DisplayName("note of exactly 4096 chars is accepted")
        void maxLengthNoteAccepted() throws Exception {
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            decision.setNote("x".repeat(4096));

            Response response = restAgentEngine.resumeConversation(CONVERSATION_ID, decision);

            assertEquals(200, response.getStatus());
            verify(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());
        }

        @Test
        @DisplayName("missing verdict → 400, service never called")
        void missingVerdictRejected() throws Exception {
            var decision = new HitlDecision();

            Response response = restAgentEngine.resumeConversation(CONVERSATION_ID, decision);

            assertEquals(400, response.getStatus());
            verify(conversationService, never()).resumeConversation(anyString(), any(), any());
        }
    }

    // =========================================================================
    // getApprovalStatus — approver read scope
    // =========================================================================

    @Nested
    @DisplayName("getApprovalStatus — approver read scope")
    class GetApprovalStatus {

        private ConversationMemorySnapshot snapshotInState(ConversationState state) throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(state);
            doReturn(snapshot).when(conversationService).getConversationMemorySnapshot(CONVERSATION_ID);
            lenient().doReturn(snapshot).when(conversationService).getConversationMemorySnapshotForApprover(CONVERSATION_ID);
            lenient().doAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot)).when(conversationService)
                    .getConversationMemoryTail(CONVERSATION_ID);
            return snapshot;
        }

        @Test
        @DisplayName("approver-only caller may read detail=full while paused")
        void approverFullWhilePaused() throws Exception {
            var snapshot = snapshotInState(ConversationState.AWAITING_HUMAN);

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(200, response.getStatus());
            assertSame(snapshot, response.getEntity(), "Full view should return the memory snapshot");
        }

        @Test
        @DisplayName("approver-only caller gets 403 for detail=full on a non-paused conversation")
        void approverFullDeniedWhenNotPaused() throws Exception {
            snapshotInState(ConversationState.READY);
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(false).when(ownershipValidator).isOwner(eq(identity), any());

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(403, response.getStatus(),
                    "Approver role must not be a universal read-everything grant");
        }

        @Test
        @DisplayName("owner may read detail=full even when not paused")
        void ownerFullWhenNotPaused() throws Exception {
            var snapshot = snapshotInState(ConversationState.ENDED);
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(true).when(ownershipValidator).isOwner(identity, USER_ID);

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(200, response.getStatus());
            assertSame(snapshot, response.getEntity());
        }

        @Test
        @DisplayName("detail=full withholds the compiled system prompt from a caller who only chats, also with workspaces off")
        void fullWithholdsCompiledPromptFromAChatUser() throws Exception {
            var snapshot = snapshotInState(ConversationState.AWAITING_HUMAN);
            snapshot.setAgentId("agent-1");
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("audit:compiled_prompt", "SYSTEM PROMPT", null,
                    new Date(), null, false));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
            var guard = mock(ResourceAccessGuard.class);
            doReturn(true).when(guard).hasAccess("agent-1", AccessLevel.VIEW);
            var engine = new RestAgentEngine(conversationService, conversationMemoryStore, identity, ownershipValidator,
                    new ConversationAccessGuard(identity, ownershipValidator, conversationDescriptorStore), guard,
                    new HitlAccessGuard(identity, ownershipValidator, conversationDescriptorStore, conversationService,
                            mock(IGroupConversationService.class)),
                    hitlToolJournalStore, mock(AgentDisplayNameResolver.class), AGENT_TIMEOUT);

            Response response = engine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(200, response.getStatus());
            assertTrue(workflow.getLifecycleTasks().isEmpty(), "audit:compiled_prompt must not be served");
        }

        @Test
        @DisplayName("detail=full leaves the file numbering out, for an administrator too")
        void fullLeavesFileNumberingOut() throws Exception {
            var snapshot = snapshotInState(ConversationState.AWAITING_HUMAN);
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("attachments:numbering", List.of("digest-1"), null,
                    new Date(), null, false));
            workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("output:text", "hi", null, new Date(), null, true));
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
            doReturn(true).when(ownershipValidator).isAdmin(identity);

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(200, response.getStatus());
            assertEquals(List.of("output:text"),
                    workflow.getLifecycleTasks().stream().map(ConversationMemorySnapshot.ResultSnapshot::getKey).toList());
        }

        @Test
        @DisplayName("admin may read detail=full even when not paused")
        void adminFullWhenNotPaused() throws Exception {
            snapshotInState(ConversationState.ENDED);
            doReturn(true).when(ownershipValidator).isAdmin(identity);

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "full");

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("summary suppresses stale bookmark fields when not paused")
        void summarySuppressesStaleFields() throws Exception {
            var snapshot = snapshotInState(ConversationState.ENDED);
            snapshot.setHitlPauseReason("stale reason");

            Response response = restAgentEngine.getApprovalStatus(CONVERSATION_ID, "summary");

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var summary = (Map<String, Object>) response.getEntity();
            assertEquals("", summary.get("pauseReason"), "Stale pause fields must be suppressed");
        }
    }

    // =========================================================================
    // Endpoint-level ownership enforcement (finding 23) — mirrors the group
    // surface's 403 tests for the REGULAR HITL surface (resume / cancel /
    // approval-status). Verifies the approver-inclusive validator is used and
    // that a ForbiddenException from it propagates before the service runs.
    // =========================================================================

    @Nested
    @DisplayName("HITL ownership enforcement (resume / cancel / approval-status)")
    class HitlOwnershipEnforcement {

        private HitlDecision approvedDecision() {
            var d = new HitlDecision();
            d.setVerdict(HitlVerdict.APPROVED);
            return d;
        }

        // -- resume --------------------------------------------------------

        @Test
        @DisplayName("non-owner non-approver → resume propagates ForbiddenException, service never called")
        void resumeDeniedForNonOwner() throws Exception {
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.resumeConversation(CONVERSATION_ID, approvedDecision()));

            verify(conversationService, never()).resumeConversation(anyString(), any(), any());
        }

        @Test
        @DisplayName("resume uses the approver-INCLUSIVE variant (requireOwnerAdminOrApprover), not requireOwnerOrAdmin")
        void resumeUsesApproverInclusiveVariant() throws Exception {
            restAgentEngine.resumeConversation(CONVERSATION_ID, approvedDecision());

            // An approver must be able to decide approvals — dropping to the
            // non-approver variant would silently exclude them.
            verify(ownershipValidator).requireOwnerAdminOrApprover(eq(identity), eq(USER_ID), eq("conversation"));
            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
            verify(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());
        }

        @Test
        @DisplayName("approver (not owner) → resume allowed, service invoked")
        void resumeAllowedForApprover() throws Exception {
            // requireOwnerAdminOrApprover passes (approver role) → default no-op stub
            restAgentEngine.resumeConversation(CONVERSATION_ID, approvedDecision());

            verify(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());
        }

        @Test
        @DisplayName("missing descriptor + plain user → resume Forbidden (fail-closed), service never called")
        void resumeFailClosedForPlainUserWhenDescriptorMissing() throws Exception {
            // No descriptor to verify ownership against; caller is neither admin
            // nor approver → the HITL branch fails closed.
            doThrow(new ResourceNotFoundException("no descriptor"))
                    .when(conversationDescriptorStore).readDescriptor(anyString(), anyInt());
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(false).when(ownershipValidator).isApprover(identity);

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.resumeConversation(CONVERSATION_ID, approvedDecision()));
            verify(conversationService, never()).resumeConversation(anyString(), any(), any());
        }

        @Test
        @DisplayName("missing descriptor + admin → resume proceeds (fail-closed only for plain users)")
        void resumeAllowedForAdminWhenDescriptorMissing() throws Exception {
            doThrow(new ResourceNotFoundException("no descriptor"))
                    .when(conversationDescriptorStore).readDescriptor(anyString(), anyInt());
            doReturn(true).when(ownershipValidator).isAdmin(identity);

            restAgentEngine.resumeConversation(CONVERSATION_ID, approvedDecision());

            verify(conversationService).resumeConversation(eq(CONVERSATION_ID), any(), any());
        }

        // -- cancel --------------------------------------------------------

        @Test
        @DisplayName("non-owner non-approver → cancel propagates ForbiddenException, service never called")
        void cancelDeniedForNonOwner() throws Exception {
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.cancelConversation(CONVERSATION_ID));

            verify(conversationService, never()).cancelConversation(anyString(), any(), any());
        }

        @Test
        @DisplayName("cancel uses the approver-INCLUSIVE variant (requireOwnerAdminOrApprover)")
        void cancelUsesApproverInclusiveVariant() throws Exception {
            // An approver-only caller is admitted to the paused-only cancel (L9); the
            // ownership variant under test is what admits them at all.
            doReturn(IConversationService.CancelOutcome.CANCELLED)
                    .when(conversationService).cancelPausedConversation(eq(CONVERSATION_ID), any());

            restAgentEngine.cancelConversation(CONVERSATION_ID);

            verify(ownershipValidator).requireOwnerAdminOrApprover(eq(identity), eq(USER_ID), eq("conversation"));
            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
        }

        @Test
        @DisplayName("missing descriptor + plain user → cancel Forbidden (fail-closed), service never called")
        void cancelFailClosedForPlainUserWhenDescriptorMissing() throws Exception {
            doThrow(new ResourceNotFoundException("no descriptor"))
                    .when(conversationDescriptorStore).readDescriptor(anyString(), anyInt());
            doReturn(false).when(ownershipValidator).isAdmin(identity);
            doReturn(false).when(ownershipValidator).isApprover(identity);

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.cancelConversation(CONVERSATION_ID));
            verify(conversationService, never()).cancelConversation(anyString(), any(), any());
        }

        // -- approval-status ----------------------------------------------

        @Test
        @DisplayName("non-owner non-approver → approval-status propagates ForbiddenException, service never called")
        void approvalStatusDeniedForNonOwner() throws Exception {
            doThrow(new ForbiddenException("Access denied"))
                    .when(ownershipValidator).requireOwnerAdminOrApprover(any(), any(), any());

            assertThrows(ForbiddenException.class,
                    () -> restAgentEngine.getApprovalStatus(CONVERSATION_ID, "summary"));

            verify(conversationService, never()).getConversationMemorySnapshot(anyString());

            verify(conversationService, never()).getConversationMemoryTail(anyString());

            verify(conversationService, never()).getConversationMemorySnapshotForApprover(anyString());
        }

        @Test
        @DisplayName("approval-status uses the approver-INCLUSIVE variant (requireOwnerAdminOrApprover)")
        void approvalStatusUsesApproverInclusiveVariant() throws Exception {
            var snapshot = new ConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
            doReturn(snapshot).when(conversationService).getConversationMemorySnapshot(CONVERSATION_ID);
            lenient().doReturn(snapshot).when(conversationService).getConversationMemorySnapshotForApprover(CONVERSATION_ID);
            lenient().doAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot)).when(conversationService)
                    .getConversationMemoryTail(CONVERSATION_ID);

            restAgentEngine.getApprovalStatus(CONVERSATION_ID, "summary");

            verify(ownershipValidator).requireOwnerAdminOrApprover(eq(identity), eq(USER_ID), eq("conversation"));
            verify(ownershipValidator, never()).requireOwnerOrAdmin(any(), any(), any());
        }
    }
}
