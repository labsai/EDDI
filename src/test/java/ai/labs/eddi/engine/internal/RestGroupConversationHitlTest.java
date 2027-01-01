/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.internal.groups.ReviewRefusalException;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.model.PendingApprovalSummary;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.OwnershipValidator;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.security.Principal;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import jakarta.ws.rs.NotFoundException;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for REST ownership validation on group conversation HITL endpoints
 * in {@link RestGroupConversation}. Covers cancel, approve, approveStreaming,
 * and getApprovalStatus — verifying owner, non-owner, and admin scenarios.
 */
class RestGroupConversationHitlTest {

    private static final String GROUP_ID = "group-1";
    private static final String GC_ID = "gc-hitl-1";
    private static final String OWNER_ID = "owner1";
    private static final String ATTACKER_ID = "attacker";
    private static final String ADMIN_ID = "admin-user";

    private IGroupConversationService groupService;
    private IJsonSerialization jsonSerialization;
    private SecurityIdentity identity;
    private OwnershipValidator ownershipValidator;
    private RestGroupConversation restGroupConversation;
    private ResourceAccessGuard resourceAccessGuard;

    @BeforeEach
    void setUp() throws Exception {
        groupService = mock(IGroupConversationService.class);
        resourceAccessGuard = mock(ResourceAccessGuard.class);
        jsonSerialization = mock(IJsonSerialization.class);
        identity = mock(SecurityIdentity.class);
        // Use a real OwnershipValidator with auth enabled to test actual logic
        ownershipValidator = new OwnershipValidator(true);

        when(identity.isAnonymous()).thenReturn(false);

        // Real guard wired with the same mocks + real OwnershipValidator, so the group
        // HITL ownership + listing assertions still exercise that logic end-to-end.
        var hitlAccessGuard = new HitlAccessGuard(
                identity, ownershipValidator,
                mock(IConversationDescriptorStore.class),
                mock(IConversationService.class),
                groupService);
        restGroupConversation = new RestGroupConversation(
                groupService, jsonSerialization, identity, ownershipValidator, hitlAccessGuard,
                resourceAccessGuard, new CallerIdentityContext(null, null));
    }

    /** Creates a GC owned by the given userId. */
    private GroupConversation makeGc(String ownerId) {
        var gc = new GroupConversation();
        gc.setId(GC_ID);
        gc.setGroupId(GROUP_ID);
        gc.setUserId(ownerId);
        gc.setState(GroupConversationState.AWAITING_APPROVAL);
        return gc;
    }

    /** Configures identity to return the given principal name. */
    private void asUser(String userId) throws Exception {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn(userId);
        when(identity.getPrincipal()).thenReturn(principal);
        when(identity.hasRole("eddi-admin")).thenReturn(false);
    }

    /** Configures identity as admin. */
    private void asAdmin(String userId) throws Exception {
        var principal = mock(Principal.class);
        when(principal.getName()).thenReturn(userId);
        when(identity.getPrincipal()).thenReturn(principal);
        when(identity.hasRole("eddi-admin")).thenReturn(true);
    }

    @Test
    @DisplayName("approve — a lost email gate is a 409 that says why, not 'not awaiting approval'")
    void approve_lostEmailGate_saysWhy() throws Exception {
        asAdmin("admin");
        when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));
        when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenThrow(new IGroupConversationService.GroupEmailGateLostException());
        var decision = new HitlDecision();
        decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
        var request = new GroupApprovalRequest();
        request.setDecision(decision);

        var response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

        assertEquals(409, response.getStatus());
        assertEquals(IGroupConversationService.GroupEmailGateLostException.MESSAGE, response.getEntity());
    }

    // =================================================================
    // Ownership denied tests
    // =================================================================

    @Nested
    @DisplayName("Ownership denied — non-owner gets 403")
    class OwnershipDenied {

        @Test
        @DisplayName("Non-owner calling cancelDiscussion throws ForbiddenException")
        void cancelDenied() throws Exception {
            asUser(ATTACKER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.cancelDiscussion(GROUP_ID, GC_ID),
                    "Non-owner cancel should throw ForbiddenException");
        }

        @Test
        @DisplayName("Non-owner calling approveGroupPhase throws ForbiddenException")
        void approveDenied() throws Exception {
            asUser(ATTACKER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));

            // Valid body — body validation runs before the ownership check,
            // so an empty request would short-circuit to 400 instead.
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);
            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request),
                    "Non-owner approve should throw ForbiddenException");
        }

        @Test
        @DisplayName("Empty body returns 400 before any ownership check")
        void emptyBodyRejectedBeforeAuthz() throws Exception {
            asUser(ATTACKER_ID);

            var response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, new GroupApprovalRequest());
            assertEquals(Response.Status.BAD_REQUEST.getStatusCode(), response.getStatus());
        }

        @Test
        @DisplayName("Non-owner calling getGroupApprovalStatus throws ForbiddenException")
        void statusDenied() throws Exception {
            asUser(ATTACKER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));

            assertThrows(ForbiddenException.class,
                    () -> restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, null),
                    "Non-owner status check should throw ForbiddenException");
        }
    }

    // =================================================================
    // Owner approved tests
    // =================================================================

    @Nested
    @DisplayName("Owner approved — 200 OK")
    class OwnerApproved {

        @Test
        @DisplayName("Owner calling approveGroupPhase returns 200")
        void ownerApproveOk() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(gc);

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            assertEquals(200, response.getStatus(),
                    "Owner approve should return 200 OK");
            verify(groupService).resumeDiscussion(eq(GC_ID), any(), any());
        }

        @Test
        @DisplayName("Owner calling cancelDiscussion returns 200")
        void ownerCancelOk() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.cancelDiscussion(eq(GC_ID), any())).thenReturn(true);

            Response response = restGroupConversation.cancelDiscussion(GROUP_ID, GC_ID);

            assertEquals(200, response.getStatus(),
                    "Owner cancel should return 200 OK");
        }

        @Test
        @DisplayName("Cancel of already-terminal GC returns 409")
        void ownerCancelAlreadyTerminal() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.cancelDiscussion(eq(GC_ID), any())).thenReturn(false);

            Response response = restGroupConversation.cancelDiscussion(GROUP_ID, GC_ID);

            assertEquals(409, response.getStatus(),
                    "Cancel of a terminal conversation should return 409 Conflict");
        }

        @Test
        @DisplayName("Owner calling getGroupApprovalStatus returns 200")
        void ownerStatusOk() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, null);

            assertEquals(200, response.getStatus(),
                    "Owner status check should return 200 OK");
        }
    }

    // =================================================================
    // Admin bypass tests
    // =================================================================

    @Nested
    @DisplayName("Admin bypass — admin can access anyone's GC")
    class AdminBypass {

        @Test
        @DisplayName("Admin calling approve for another user's GC returns 200")
        void adminApproveBypass() throws Exception {
            asAdmin(ADMIN_ID);
            var gc = makeGc(OWNER_ID); // owned by someone else
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(gc);

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            assertEquals(200, response.getStatus(),
                    "Admin should bypass ownership check and get 200 OK");
        }

        @Test
        @DisplayName("Admin calling cancel for another user's GC returns 200")
        void adminCancelBypass() throws Exception {
            asAdmin(ADMIN_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.cancelDiscussion(eq(GC_ID), any())).thenReturn(true);

            Response response = restGroupConversation.cancelDiscussion(GROUP_ID, GC_ID);

            assertEquals(200, response.getStatus(),
                    "Admin should bypass ownership check and get 200 OK");
        }

        @Test
        @DisplayName("Admin calling status for another user's GC returns 200")
        void adminStatusBypass() throws Exception {
            asAdmin(ADMIN_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, null);

            assertEquals(200, response.getStatus(),
                    "Admin should bypass ownership check and get 200 OK");
        }
    }

    // =================================================================
    // Note cap — group approve
    // =================================================================

    @Nested
    @DisplayName("Decision note cap")
    class NoteCap {

        @Test
        @DisplayName("approve with a note longer than 4096 chars → 400, service never called")
        void oversizedNoteRejected() throws Exception {
            asUser(OWNER_ID);
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setNote("x".repeat(4097));
            request.setDecision(decision);

            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            assertEquals(400, response.getStatus(), "oversized note must be rejected with 400");
            verify(groupService, never()).resumeDiscussion(anyString(), any(), any());
        }
    }

    // =================================================================
    // Pending approvals listing — summaries + visibility filter
    // =================================================================

    @Nested
    @DisplayName("Pending approvals listing")
    class PendingApprovalsListing {

        private PendingApprovalSummary summaryOwnedBy(String gcId, String ownerId) {
            var summary = new PendingApprovalSummary(
                    gcId, null, ownerId, Instant.now(), "needs review", "WAIT_INDEFINITELY");
            summary.setGroupId(GROUP_ID);
            return summary;
        }

        @Test
        @DisplayName("admin sees all of the group's pending summaries")
        void adminSeesAll() throws Exception {
            asAdmin(ADMIN_ID);
            when(groupService.listGroupPendingApprovals(eq(GROUP_ID), anyInt())).thenReturn(List.of(
                    summaryOwnedBy("gc-1", OWNER_ID), summaryOwnedBy("gc-2", "someone-else")));

            var result = restGroupConversation.listGroupPendingApprovals(GROUP_ID, 100);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("approver sees all of the group's pending summaries")
        void approverSeesAll() throws Exception {
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("reviewer");
            when(identity.getPrincipal()).thenReturn(principal);
            when(identity.hasRole("eddi-admin")).thenReturn(false);
            when(identity.hasRole("eddi-approver")).thenReturn(true);
            when(groupService.listGroupPendingApprovals(eq(GROUP_ID), anyInt())).thenReturn(List.of(
                    summaryOwnedBy("gc-1", OWNER_ID), summaryOwnedBy("gc-2", "someone-else")));

            var result = restGroupConversation.listGroupPendingApprovals(GROUP_ID, 100);

            assertEquals(2, result.size());
        }

        @Test
        @DisplayName("regular user sees ONLY their own conversations")
        void ownerSeesOnlyOwn() throws Exception {
            asUser(OWNER_ID);
            when(groupService.listGroupPendingApprovals(eq(GROUP_ID), anyInt())).thenReturn(List.of(
                    summaryOwnedBy("gc-mine", OWNER_ID),
                    summaryOwnedBy("gc-theirs", "someone-else"),
                    summaryOwnedBy("gc-unowned", null)));

            var result = restGroupConversation.listGroupPendingApprovals(GROUP_ID, 100);

            assertEquals(1, result.size());
            assertEquals("gc-mine", result.get(0).getConversationId());
        }

        @Test
        @DisplayName("caller without a principal sees nothing (fail-closed)")
        void anonymousSeesNothing() throws Exception {
            when(identity.getPrincipal()).thenReturn(null);
            when(identity.hasRole(anyString())).thenReturn(false);
            when(groupService.listGroupPendingApprovals(eq(GROUP_ID), anyInt())).thenReturn(List.of(
                    summaryOwnedBy("gc-1", OWNER_ID)));

            var result = restGroupConversation.listGroupPendingApprovals(GROUP_ID, 100);

            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("null limit param defaults to 100")
        void nullLimitDefaults() throws Exception {
            asAdmin(ADMIN_ID);
            when(groupService.listGroupPendingApprovals(GROUP_ID, 100)).thenReturn(List.of());

            restGroupConversation.listGroupPendingApprovals(GROUP_ID, null);

            verify(groupService).listGroupPendingApprovals(GROUP_ID, 100);
        }
    }

    // =================================================================
    // Approval status — detail param + approver read scope
    // =================================================================

    @Nested
    @DisplayName("Approval status — detail param + approver read scope")
    class ApprovalStatusReadScope {

        /** Configures identity as an approver who is NOT the owner and NOT admin. */
        private void asApprover(String userId) throws Exception {
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn(userId);
            when(identity.getPrincipal()).thenReturn(principal);
            when(identity.hasRole("eddi-admin")).thenReturn(false);
            when(identity.hasRole("eddi-approver")).thenReturn(true);
        }

        @Test
        @DisplayName("Default (summary) returns pause coordinates, not the full conversation")
        void summaryHasNoTranscript() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            gc.setHitlPauseReason("Requires human approval");
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, null);

            assertEquals(200, response.getStatus());
            assertInstanceOf(Map.class, response.getEntity(),
                    "Summary must be a projection, not the full GroupConversation");
            @SuppressWarnings("unchecked")
            var summary = (Map<String, Object>) response.getEntity();
            assertEquals(GroupConversationState.AWAITING_APPROVAL.name(), summary.get("state"));
            assertEquals("Requires human approval", summary.get("pauseReason"));
            assertFalse(summary.containsKey("transcript"), "Summary must not leak the transcript");
        }

        @Test
        @DisplayName("Approver may read detail=full while the conversation is paused")
        void approverFullWhilePaused() throws Exception {
            asApprover(ATTACKER_ID); // approver, but not the owner
            var gc = makeGc(OWNER_ID); // AWAITING_APPROVAL
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, "full");

            assertEquals(200, response.getStatus());
            assertSame(gc, response.getEntity(), "Full view should return the conversation");
        }

        @Test
        @DisplayName("Approver gets 403 for detail=full during a HUMAN-TURN pause — nothing awaits their decision")
        void approverFullDeniedDuringHumanTurnPause() throws Exception {
            // Review finding: the gate used the shared `paused` predicate, which
            // also covers AWAITING_HUMAN_INPUT — an approver could read the full
            // transcript of a discussion merely waiting on a human member's turn.
            asApprover(ATTACKER_ID);
            var gc = makeGc(OWNER_ID);
            gc.setState(GroupConversationState.AWAITING_HUMAN_INPUT);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, "full");

            assertEquals(403, response.getStatus(),
                    "The approver full-view window is the APPROVAL pause only");
        }

        @Test
        @DisplayName("Approver gets 403 for detail=full on a non-paused conversation")
        void approverFullDeniedWhenNotPaused() throws Exception {
            asApprover(ATTACKER_ID);
            var gc = makeGc(OWNER_ID);
            gc.setState(GroupConversationState.COMPLETED);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, "full");

            assertEquals(403, response.getStatus(),
                    "Approver role must not be a universal read-everything grant");
        }

        @Test
        @DisplayName("Owner may read detail=full even when not paused")
        void ownerFullWhenNotPaused() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            gc.setState(GroupConversationState.COMPLETED);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, "full");

            assertEquals(200, response.getStatus());
        }

        @Test
        @DisplayName("Summary suppresses stale pause fields once the conversation left AWAITING_APPROVAL")
        void summarySuppressesStaleFields() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            gc.setState(GroupConversationState.CANCELLED);
            gc.setHitlPauseReason("stale reason");
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, null);

            assertEquals(200, response.getStatus());
            @SuppressWarnings("unchecked")
            var summary = (Map<String, Object>) response.getEntity();
            assertEquals(GroupConversationState.CANCELLED.name(), summary.get("state"));
            assertEquals("", summary.get("pauseReason"), "Stale pause fields must be suppressed");
        }
    }

    // =================================================================
    // decidedBy server-side override
    // =================================================================

    @Nested
    @DisplayName("decidedBy server-side enforcement")
    class DecidedByServerSide {

        @Test
        @DisplayName("Request body decidedBy=attacker is overwritten with authenticated user")
        void decidedByOverwritten() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(gc);

            // Attacker tries to set decidedBy to their name in the request body
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy(ATTACKER_ID); // should be overwritten
            request.setDecision(decision);

            restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            // After setDecidedByFromIdentity, decidedBy should be the actual caller
            assertEquals(OWNER_ID, request.getDecision().getDecidedBy(),
                    "decidedBy should be set server-side to the authenticated user, not the attacker's value");
        }

        @Test
        @DisplayName("decidedBy is set even when request body has null decidedBy")
        void decidedBySetWhenNull() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(gc);

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            // decidedBy deliberately left null
            request.setDecision(decision);

            restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            assertEquals(OWNER_ID, request.getDecision().getDecidedBy(),
                    "decidedBy should be set server-side even when request body leaves it null");
        }
    }

    // =================================================================
    // Edge case: approve with CONFLICT (ResourceModifiedException)
    // =================================================================

    @Nested
    @DisplayName("Approve conflict")
    class ApproveConflict {

        @Test
        @DisplayName("ResourceModifiedException returns 409 CONFLICT")
        void conflictReturns409() throws Exception {
            asUser(OWNER_ID);
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any()))
                    .thenThrow(new IResourceStore.ResourceModifiedException("State changed"));

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            assertEquals(Response.Status.CONFLICT.getStatusCode(), response.getStatus(),
                    "ResourceModifiedException should map to 409 CONFLICT");
        }
    }

    // =================================================================
    // A decision for a pause that is no longer current
    // =================================================================

    @Nested
    @DisplayName("Approve with a stale pauseId")
    class ApprovePauseChanged {

        private GroupApprovalRequest staleDecision() throws Exception {
            asUser(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any()))
                    .thenThrow(new IGroupConversationService.GroupPauseMismatchException("pause changed"));
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setPauseId("1");
            request.setDecision(decision);
            return request;
        }

        @Test
        @DisplayName("approve → 409 telling the reviewer to re-read approval-status, not 'not awaiting approval'")
        void approveReturnsPauseChanged409() throws Exception {
            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, staleDecision());

            assertEquals(Response.Status.CONFLICT.getStatusCode(), response.getStatus());
            String body = String.valueOf(response.getEntity());
            assertTrue(body.contains("re-read approval-status"), body);
            assertFalse(body.contains("not awaiting approval"), body);
        }

        @Test
        @DisplayName("approve (streaming) → group_error telling the reviewer to re-read approval-status")
        void streamingApproveReportsPauseChanged() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class);
            var eventBuilder = mock(OutboundSseEvent.Builder.class);
            when(sse.newEventBuilder()).thenReturn(eventBuilder);
            when(eventBuilder.name(anyString())).thenReturn(eventBuilder);
            when(eventBuilder.data(any(Class.class), any())).thenReturn(eventBuilder);
            when(eventBuilder.build()).thenReturn(mock(OutboundSseEvent.class));

            restGroupConversation.approveGroupPhaseStreaming(GROUP_ID, GC_ID, staleDecision(), eventSink, sse);

            var errorEvent = ArgumentCaptor.forClass(Object.class);
            verify(jsonSerialization, atLeastOnce()).serialize(errorEvent.capture());
            var error = errorEvent.getAllValues().stream()
                    .filter(GroupConversationEventSink.GroupErrorEvent.class::isInstance)
                    .map(GroupConversationEventSink.GroupErrorEvent.class::cast)
                    .findFirst().orElseThrow();
            assertTrue(error.error().contains("re-read approval-status"), error.error());
            verify(eventSink).close();
        }
    }

    @Nested
    @DisplayName("Invalid review fields — the 400 names the refused field on both approve paths")
    class InvalidApprovalDetail {

        private GroupApprovalRequest refusedRequest() throws Exception {
            asUser(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any()))
                    .thenThrow(new ReviewRefusalException("editedAnswer is only valid with verdict APPROVED"));
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.REJECTED);
            request.setDecision(decision);
            return request;
        }

        @Test
        @DisplayName("approve → 400 carrying the refusal message")
        void approveReturnsTheDetail() throws Exception {
            Response response = restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, refusedRequest());

            assertEquals(Response.Status.BAD_REQUEST.getStatusCode(), response.getStatus());
            assertEquals("Invalid approval request: editedAnswer is only valid with verdict APPROVED", String.valueOf(response.getEntity()));
        }

        @Test
        @DisplayName("approve (streaming) → the same detail in the error event, not the old fixed 'unknown task id' text")
        void streamingApproveReturnsTheSameDetail() throws Exception {
            var eventSink = mock(SseEventSink.class);
            var sse = mock(Sse.class);
            var eventBuilder = mock(OutboundSseEvent.Builder.class);
            when(sse.newEventBuilder()).thenReturn(eventBuilder);
            when(eventBuilder.name(anyString())).thenReturn(eventBuilder);
            when(eventBuilder.data(any(Class.class), any())).thenReturn(eventBuilder);
            when(eventBuilder.build()).thenReturn(mock(OutboundSseEvent.class));

            restGroupConversation.approveGroupPhaseStreaming(GROUP_ID, GC_ID, refusedRequest(), eventSink, sse);

            var errorEvent = ArgumentCaptor.forClass(Object.class);
            verify(jsonSerialization, atLeastOnce()).serialize(errorEvent.capture());
            var error = errorEvent.getAllValues().stream()
                    .filter(GroupConversationEventSink.GroupErrorEvent.class::isInstance)
                    .map(GroupConversationEventSink.GroupErrorEvent.class::cast)
                    .findFirst().orElseThrow();
            assertEquals("Invalid approval request: editedAnswer is only valid with verdict APPROVED", error.error());
            verify(eventSink).close();
        }

        @Test
        @DisplayName("only the review validation's own refusal is shown: capped and control-stripped; any other IllegalArgumentException gets the fixed hint")
        void curatedOnly() throws Exception {
            String capped = RestGroupConversation.invalidApprovalDetail(new ReviewRefusalException("x".repeat(500)));
            assertEquals("Invalid approval request: ".length() + 300, capped.length());
            assertEquals("Invalid approval request: a b",
                    RestGroupConversation.invalidApprovalDetail(new ReviewRefusalException("a" + (char) 10 + "b")));
            String fixed = RestGroupConversation.invalidApprovalDetail(new IllegalArgumentException("db host 10.0.0.5 refused"));
            assertTrue(fixed.contains("unknown task id"), fixed);
            assertFalse(fixed.contains("10.0.0.5"), fixed);
        }
    }

    // =================================================================
    // groupId path-parameter validation (CodeQL: unused path param)
    // =================================================================

    @Nested
    @DisplayName("groupId path validation — 404 on group mismatch")
    class GroupIdPathValidation {

        private static final String OTHER_GROUP = "some-other-group";

        @Test
        @DisplayName("approve with a mismatched groupId path throws 404 NotFoundException")
        void approveWrongGroup404() throws Exception {
            asAdmin(ADMIN_ID); // authz passes — the membership check must still 404
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID)); // groupId=GROUP_ID

            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);

            assertThrows(NotFoundException.class,
                    () -> restGroupConversation.approveGroupPhase(OTHER_GROUP, GC_ID, request),
                    "approving under the wrong group path must 404, not act on the conversation");
        }

        @Test
        @DisplayName("cancel with a mismatched groupId path throws 404 NotFoundException")
        void cancelWrongGroup404() throws Exception {
            asAdmin(ADMIN_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));

            assertThrows(NotFoundException.class,
                    () -> restGroupConversation.cancelDiscussion(OTHER_GROUP, GC_ID),
                    "cancelling under the wrong group path must 404");
        }

        @Test
        @DisplayName("approval-status with a mismatched groupId path throws 404 NotFoundException")
        void statusWrongGroup404() throws Exception {
            asAdmin(ADMIN_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));

            assertThrows(NotFoundException.class,
                    () -> restGroupConversation.getGroupApprovalStatus(OTHER_GROUP, GC_ID, "summary"),
                    "reading approval-status under the wrong group path must 404");
        }

        @Test
        @DisplayName("matching groupId path proceeds normally (no 404)")
        void matchingGroupProceeds() throws Exception {
            asAdmin(ADMIN_ID);
            var gc = makeGc(OWNER_ID); // groupId == GROUP_ID
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);

            // Correct group → membership check passes; status returns 200.
            Response response = restGroupConversation.getGroupApprovalStatus(GROUP_ID, GC_ID, "summary");
            assertEquals(Response.Status.OK.getStatusCode(), response.getStatus(),
                    "a matching groupId path must not 404");
        }
    }

    // =================================================================
    // decidedBy comes from the server, never from the caller
    // =================================================================

    /**
     * A caller must not be able to self-assert who approved something, so the
     * server overwrites {@code decidedBy} from the authenticated principal. That
     * much was already true and deliberate.
     * <p>
     * What was not: with {@code eddi.security.allow-unauthenticated=true} there is
     * no principal to name, and the ledger recorded {@code "decidedBy": ""} --
     * which reads as "we recorded an empty answer" rather than "there was nobody to
     * record". The audit writer already renders a null decider as
     * {@code "unknown"}, so a blank name is written as null to land on that same
     * honest value.
     */
    @Nested
    @DisplayName("decidedBy is server-side")
    class DecidedBy {

        /** Captures the request the service actually received. */
        private GroupApprovalRequest resumeWith(HitlDecision decision) throws Exception {
            var gc = makeGc(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(gc);
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(gc);

            var request = new GroupApprovalRequest();
            request.setDecision(decision);
            restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, request);

            var captor = ArgumentCaptor.forClass(GroupApprovalRequest.class);
            verify(groupService).resumeDiscussion(eq(GC_ID), captor.capture(), any());
            return captor.getValue();
        }

        private HitlDecision decision(String claimedDecider) {
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            decision.setDecidedBy(claimedDecider);
            return decision;
        }

        @Test
        @DisplayName("the authenticated principal replaces whatever the caller claimed")
        void principalWins() throws Exception {
            asUser(OWNER_ID);

            var sent = resumeWith(decision("someone-else"));

            assertEquals(OWNER_ID, sent.getDecision().getDecidedBy(),
                    "a caller must not be able to name the decider");
        }

        /**
         * The shape that actually produced {@code "decidedBy": ""} on the demo
         * instance: {@code eddi.security.allow-unauthenticated=true} leaves the
         * identity ANONYMOUS, which the ownership check waves through, and Quarkus's
         * anonymous identity carries a principal whose name is empty. An authenticated
         * identity with a blank name never gets this far --
         * {@code NamelessPrincipalAugmentor} fails it at 401 and
         * {@code OwnershipValidator} at 403.
         */
        @Test
        @DisplayName("an anonymous caller's empty principal is recorded as null, not as an empty string")
        void anonymousBlankPrincipalBecomesNull() throws Exception {
            when(identity.isAnonymous()).thenReturn(true);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("");
            when(identity.getPrincipal()).thenReturn(principal);

            var sent = resumeWith(decision("officer"));

            assertNull(sent.getDecision().getDecidedBy(),
                    "the audit writer renders null as \"unknown\"; \"\" is recorded verbatim");
        }

        @Test
        @DisplayName("a whitespace-only principal is treated the same way")
        void whitespacePrincipalBecomesNull() throws Exception {
            when(identity.isAnonymous()).thenReturn(true);
            var principal = mock(Principal.class);
            when(principal.getName()).thenReturn("   ");
            when(identity.getPrincipal()).thenReturn(principal);

            var sent = resumeWith(decision("officer"));

            assertNull(sent.getDecision().getDecidedBy());
        }

        /**
         * The self-assertion hole this found: the overwrite used to be guarded on a
         * non-null principal, so with no principal at all the client's claimed decider
         * survived into the ledger. It is now unconditional.
         */
        @Test
        @DisplayName("the caller's claim is discarded even when there is no principal at all")
        void noPrincipalStillDiscardsTheClaim() throws Exception {
            when(identity.isAnonymous()).thenReturn(true);
            when(identity.getPrincipal()).thenReturn(null);

            var sent = resumeWith(decision("officer"));

            assertNull(sent.getDecision().getDecidedBy(),
                    "a caller must never be able to name the decider, in any branch");
        }
    }

    @Nested
    @DisplayName("resume is USE-gated for the transcript owner")
    class ResumeUseGate {

        private GroupApprovalRequest approval() {
            var request = new GroupApprovalRequest();
            var decision = new HitlDecision();
            decision.setVerdict(HitlVerdict.APPROVED);
            request.setDecision(decision);
            return request;
        }

        @Test
        @DisplayName("an owner who lost USE on the group cannot resume it")
        void ownerWithoutUseIsRefused() throws Exception {
            asUser(OWNER_ID);
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess(GROUP_ID, "group");

            assertThrows(ForbiddenException.class, () -> restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, approval()));
            verify(groupService, never()).resumeDiscussion(any(), any(), any());
        }

        @Test
        @DisplayName("an admin decides by role, whatever their group access")
        void adminIsNotGroupGated() throws Exception {
            asAdmin("root");
            when(groupService.readGroupConversation(GC_ID)).thenReturn(makeGc(OWNER_ID));
            doThrow(new ForbiddenException("no")).when(resourceAccessGuard).requireUseAccess(GROUP_ID, "group");
            when(groupService.resumeDiscussion(eq(GC_ID), any(), any())).thenReturn(makeGc(OWNER_ID));

            assertEquals(200, restGroupConversation.approveGroupPhase(GROUP_ID, GC_ID, approval()).getStatus());
        }
    }
}
