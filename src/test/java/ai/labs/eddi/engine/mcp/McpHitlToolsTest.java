/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.memory.RestrictedTaskErrors;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.internal.GroupApprovalRequest;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.security.Principal;
import java.util.Date;
import java.util.List;
import java.util.Map;

import java.io.IOException;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpHitlToolsTest {

    IConversationService conversationService;
    IGroupConversationService groupConversationService;
    HitlAccessGuard guard;
    OwnershipValidator ownershipValidator;
    IJsonSerialization json;
    SecurityIdentity identity;
    ResourceAccessGuard resourceAccessGuard = mock(ResourceAccessGuard.class);
    McpHitlTools tools;

    McpHitlTools build(boolean authEnabled, boolean mutationsEnabled) {
        return new McpHitlTools(conversationService, groupConversationService, guard,
                ownershipValidator, resourceAccessGuard, json, identity, new SimpleMeterRegistry(),
                authEnabled, mutationsEnabled);
    }

    @BeforeEach
    void setup() {
        conversationService = mock(IConversationService.class);
        groupConversationService = mock(IGroupConversationService.class);
        guard = mock(HitlAccessGuard.class);
        // The caller owns the conversations it cancels unless a test says otherwise.
        when(guard.mayCancelExecuting(any())).thenReturn(true);
        when(guard.mayReadResumedDiscussion(any())).thenReturn(true);
        ownershipValidator = mock(OwnershipValidator.class);
        json = mock(IJsonSerialization.class);
        identity = mock(SecurityIdentity.class);
        Principal p = mock(Principal.class);
        when(p.getName()).thenReturn("alice");
        when(identity.getPrincipal()).thenReturn(p);
        // L5: the HITL tools carry the REST HITL role tier; the per-conversation
        // guard (mocked here) decides after it. alice is an approver.
        when(identity.hasRole("eddi-approver")).thenReturn(true);
        tools = build(true, true);
    }

    /**
     * L5: an {@code eddi-viewer} — admitted by no REST HITL endpoint — is refused
     * at the role tier, before the per-conversation guard is consulted, on every
     * mutating tool and on the reads alike.
     */
    @Test
    void viewer_isRefusedByTheRoleTier_beforeTheConversationGuard() {
        SecurityIdentity viewer = mock(SecurityIdentity.class);
        when(viewer.isAnonymous()).thenReturn(false);
        when(viewer.hasRole("eddi-viewer")).thenReturn(true);
        identity = viewer;
        tools = build(true, true);

        List<Runnable> calls = List.of(
                () -> tools.resumeConversation("c1", "APPROVED", null, null),
                () -> tools.cancelConversation("c1"),
                () -> tools.getApprovalStatus("c1", "summary"),
                () -> tools.listPendingApprovals("10"),
                () -> tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, null),
                () -> tools.submitGroupHumanInput("g1", "gc1", "m1", "hello", null),
                () -> tools.cancelGroupDiscussion("g1", "gc1"),
                () -> tools.getGroupApprovalStatus("g1", "gc1", "summary"),
                () -> tools.listGroupPendingApprovals("g1", "10"),
                () -> tools.listAllGroupPendingApprovals("10"));
        for (Runnable call : calls) {
            ForbiddenException e = assertThrows(ForbiddenException.class, call::run);
            assertTrue(e.getMessage().contains("requires one of roles"), e.getMessage());
        }
        verifyNoInteractions(guard, conversationService, groupConversationService);
    }

    /**
     * The USE gate REST's approve endpoint applies: an owner whose group access was
     * revoked while the discussion was paused may not resume it; admins and
     * approvers decide by role.
     */
    @Test
    void approveGroupPhase_requiresGroupUseAccess_unlessAdminOrApprover() throws Exception {
        when(ownershipValidator.isAdmin(identity)).thenReturn(false);
        when(ownershipValidator.isApprover(identity)).thenReturn(false);
        doThrow(new ForbiddenException("revoked")).when(resourceAccessGuard).requireUseAccess("g1", "group");

        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, null);

        assertTrue(out.contains("\"errorCode\":\"FORBIDDEN\""), out);
        verifyNoInteractions(groupConversationService);

        when(ownershipValidator.isApprover(identity)).thenReturn(true);
        tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, null);
        verify(groupConversationService).resumeDiscussion(eq("gc1"), any(), isNull());
    }

    /** With authorization off the tier is a no-op, as every other MCP tier is. */
    @Test
    void roleTier_isInertWithoutAuthorization() throws Exception {
        SecurityIdentity nobody = mock(SecurityIdentity.class);
        when(nobody.isAnonymous()).thenReturn(true);
        identity = nobody;
        tools = build(false, true);
        when(json.serialize(any())).thenReturn("[]");
        String out = tools.listPendingApprovals("10");
        assertEquals("[]", out);
    }

    @Test
    void resume_disabledByKillSwitch_returnsDisabledError() {
        tools = build(true, false);
        String out = tools.resumeConversation("c1", "APPROVED", null);
        assertTrue(out.contains("\"errorCode\":\"DISABLED\""), out);
        verifyNoInteractions(conversationService);
    }

    @Test
    void resume_invalidVerdict_returnsBadRequest() {
        String out = tools.resumeConversation("c1", "maybe", null);
        assertTrue(out.contains("\"errorCode\":\"BAD_REQUEST\""), out);
    }

    @Test
    void resume_blankConversationId_returnsBadRequest() {
        String out = tools.resumeConversation("  ", "APPROVED", null);
        assertTrue(out.contains("\"errorCode\":\"BAD_REQUEST\""), out);
    }

    @Test
    void resume_noteTooLong_returnsBadRequest() {
        String longNote = "x".repeat(HitlDecision.MAX_NOTE_LENGTH + 1);
        String out = tools.resumeConversation("c1", "APPROVED", longNote);
        assertTrue(out.contains("\"errorCode\":\"BAD_REQUEST\""), out);
    }

    @Test
    void resume_happyPath_setsMcpDecidedByAndDelegates() throws Exception {
        String out = tools.resumeConversation("c1", "approved", "ok"); // lower-case verdict
        assertTrue(out.contains("RESUMED"), out);
        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("c1"), captor.capture(), isNull());
        assertEquals("mcp:alice", captor.getValue().getDecidedBy());
        assertEquals(HitlDecision.HitlVerdict.APPROVED, captor.getValue().getVerdict());
    }

    @Test
    void resume_differentCaller_attributesCorrectPrincipal() throws Exception {
        Principal bob = mock(Principal.class);
        when(bob.getName()).thenReturn("bob");
        when(identity.getPrincipal()).thenReturn(bob); // proves per-call identity resolution
        tools.resumeConversation("c1", "APPROVED", null);
        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("c1"), captor.capture(), isNull());
        assertEquals("mcp:bob", captor.getValue().getDecidedBy());
    }

    @Test
    void resume_forbidden_returnsForbiddenError() {
        doThrow(new ForbiddenException("no")).when(guard).requireConversationResumeAccess(eq("c1"), any());
        String out = tools.resumeConversation("c1", "APPROVED", null);
        assertTrue(out.contains("\"errorCode\":\"FORBIDDEN\""), out);
        verifyNoInteractions(conversationService);
    }

    @Test
    void resume_wrongState_returnsWrongStateWithCurrentState() throws Exception {
        doThrow(new IllegalStateException("bad state"))
                .when(conversationService).resumeConversation(eq("c1"), any(), isNull());
        when(conversationService.getConversationState("c1")).thenReturn(ConversationState.IN_PROGRESS);
        String out = tools.resumeConversation("c1", "APPROVED", null);
        assertTrue(out.contains("\"errorCode\":\"WRONG_STATE\""), out);
        assertTrue(out.contains("IN_PROGRESS"), out);
    }

    @Test
    void resume_withPauseId_bindsTheDecisionToThatPause() throws Exception {
        tools.resumeConversation("c1", "APPROVED", null, " 1700000000123 ");
        ArgumentCaptor<HitlDecision> captor = ArgumentCaptor.forClass(HitlDecision.class);
        verify(conversationService).resumeConversation(eq("c1"), captor.capture(), isNull());
        assertEquals("1700000000123", captor.getValue().getPauseId());
    }

    @Test
    void resume_pauseChanged_returnsPauseChanged() throws Exception {
        doThrow(new IConversationService.PauseMismatchException("changed"))
                .when(conversationService).resumeConversation(eq("c1"), any(), isNull());
        String out = tools.resumeConversation("c1", "APPROVED", null, "1000");
        assertTrue(out.contains("\"errorCode\":\"PAUSE_CHANGED\""), out);
    }

    @Test
    void cancel_disabledByKillSwitch_returnsDisabled() {
        tools = build(true, false);
        String out = tools.cancelConversation("c1");
        assertTrue(out.contains("\"errorCode\":\"DISABLED\""), out);
        verifyNoInteractions(conversationService);
    }

    @Test
    void cancel_happyPath_attributesMcpPrincipal() throws Exception {
        when(conversationService.cancelConversation(eq("c1"), any(), eq("mcp:alice")))
                .thenReturn(IConversationService.CancelOutcome.CANCELLED);
        String out = tools.cancelConversation("c1");
        assertTrue(out.contains("CANCELLED"), out);
        verify(conversationService).cancelConversation(eq("c1"), any(), eq("mcp:alice"));
    }

    @Test
    void listPendingApprovals_delegatesToGuard() throws Exception {
        when(guard.listScopedPendingApprovals(anyInt())).thenReturn(List.of());
        when(json.serialize(any())).thenReturn("[]");
        String out = tools.listPendingApprovals("50");
        assertEquals("[]", out);
        verify(guard).listScopedPendingApprovals(50);
    }

    @Test
    void getApprovalStatus_summary_includesPauseType() throws Exception {
        when(guard.requireConversationHitlAccess("c1")).thenReturn("alice");
        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPauseType("TOOL_CALL");
        lenient().when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        lenient().when(conversationService.getConversationMemoryTail("c1"))
                .thenAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot));
        when(json.serialize(any())).thenAnswer(inv -> inv.getArgument(0).toString());

        String out = tools.getApprovalStatus("c1", "summary");
        assertTrue(out.contains("TOOL_CALL"), out);
    }

    // ---- group surface -----------------------------------------------------

    @Test
    void approveGroup_disabledByKillSwitch_returnsDisabled() {
        tools = build(true, false);
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null);
        assertTrue(out.contains("\"errorCode\":\"DISABLED\""), out);
        verifyNoInteractions(groupConversationService);
    }

    @Test
    void approveGroup_invalidVerdict_returnsBadRequest() {
        String out = tools.approveGroupPhase("g1", "gc1", "perhaps", null, null);
        assertTrue(out.contains("\"errorCode\":\"BAD_REQUEST\""), out);
    }

    @Test
    void approveGroup_malformedTaskApprovals_returnsBadRequest() throws Exception {
        when(json.deserialize(eq("{bad"), eq(Map.class))).thenThrow(new IOException("parse"));
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, "{bad");
        assertTrue(out.contains("\"errorCode\":\"BAD_REQUEST\""), out);
        verifyNoInteractions(groupConversationService);
    }

    @Test
    void approveGroup_happyPath_delegatesWithMcpDecidedBy() throws Exception {
        when(json.serialize(any())).thenReturn("{\"ok\":true}");
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", "note", null);
        assertTrue(out.contains("ok"), out);
        ArgumentCaptor<GroupApprovalRequest> cap = ArgumentCaptor.forClass(GroupApprovalRequest.class);
        verify(groupConversationService).resumeDiscussion(eq("gc1"), cap.capture(), isNull());
        assertEquals("mcp:alice", cap.getValue().getDecision().getDecidedBy());
        assertEquals(HitlDecision.HitlVerdict.APPROVED, cap.getValue().getDecision().getVerdict());
    }

    @Test
    void approveGroup_withPauseId_bindsTheDecisionToThatPause() throws Exception {
        when(json.serialize(any())).thenReturn("{\"ok\":true}");
        tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, " 1700000000123 ");
        ArgumentCaptor<GroupApprovalRequest> cap = ArgumentCaptor.forClass(GroupApprovalRequest.class);
        verify(groupConversationService).resumeDiscussion(eq("gc1"), cap.capture(), isNull());
        assertEquals("1700000000123", cap.getValue().getDecision().getPauseId());
    }

    @Test
    void approveGroup_blankPauseId_leavesTheDecisionUnbound() throws Exception {
        when(json.serialize(any())).thenReturn("{\"ok\":true}");
        tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, "  ");
        ArgumentCaptor<GroupApprovalRequest> cap = ArgumentCaptor.forClass(GroupApprovalRequest.class);
        verify(groupConversationService).resumeDiscussion(eq("gc1"), cap.capture(), isNull());
        assertNull(cap.getValue().getDecision().getPauseId());
    }

    @Test
    void approveGroup_pauseChanged_returnsPauseChanged() throws Exception {
        doThrow(new IGroupConversationService.GroupPauseMismatchException("changed"))
                .when(groupConversationService).resumeDiscussion(eq("gc1"), any(), isNull());
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, "1000");
        assertTrue(out.contains("\"errorCode\":\"PAUSE_CHANGED\""), out);
    }

    @Test
    void approveGroup_lostEmailGate_saysWhy() throws Exception {
        doThrow(new IGroupConversationService.GroupEmailGateLostException())
                .when(groupConversationService).resumeDiscussion(eq("gc1"), any(), isNull());
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, "1000");
        assertTrue(out.contains("\"errorCode\":\"EMAIL_GATE_LOST\""), out);
    }

    @Test
    void approveGroup_notAwaiting_stillReturnsWrongState() throws Exception {
        doThrow(new IGroupConversationService.GroupDiscussionException("not awaiting"))
                .when(groupConversationService).resumeDiscussion(eq("gc1"), any(), isNull());
        String out = tools.approveGroupPhase("g1", "gc1", "APPROVED", null, null, "1000");
        assertTrue(out.contains("\"errorCode\":\"WRONG_STATE\""), out);
    }

    @Test
    void listAllGroupPendingApprovals_delegatesToGuardWithNullGroup() throws Exception {
        when(guard.listScopedGroupPendingApprovals(isNull(), anyInt())).thenReturn(List.of());
        when(json.serialize(any())).thenReturn("[]");
        String out = tools.listAllGroupPendingApprovals("100");
        assertEquals("[]", out);
        verify(guard).listScopedGroupPendingApprovals(null, 100);
    }

    @Test
    void cancelGroup_happyPath_delegates() throws Exception {
        when(groupConversationService.cancelDiscussion(eq("gc1"), any())).thenReturn(true);
        var cancelled = new GroupConversation();
        cancelled.setState(GroupConversation.GroupConversationState.CANCELLED);
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(cancelled);
        String out = tools.cancelGroupDiscussion("g1", "gc1");
        assertTrue(out.contains("CANCELLED"), out);
    }

    @Test
    void cancelGroup_terminalState_returnsWrongState() throws Exception {
        when(groupConversationService.cancelDiscussion(eq("gc1"), any())).thenReturn(false);
        String out = tools.cancelGroupDiscussion("g1", "gc1");
        assertTrue(out.contains("\"errorCode\":\"WRONG_STATE\""), out);
    }

    @Test
    void getGroupApprovalStatus_summary_serializes() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getState()).thenReturn(GroupConversation.GroupConversationState.AWAITING_APPROVAL);
        when(gc.getUserId()).thenReturn("alice");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        when(json.serialize(any())).thenAnswer(inv -> inv.getArgument(0).toString());
        String out = tools.getGroupApprovalStatus("g1", "gc1", "summary");
        assertTrue(out.contains("AWAITING_APPROVAL"), out);
    }

    // ---- detail=full read-scope gate (security-critical: approver may read full
    // ONLY while paused)

    @Test
    void getApprovalStatus_detailFull_nonOwnerApproverNotPaused_returnsForbidden() throws Exception {
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY); // not paused
        lenient().when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        lenient().when(conversationService.getConversationMemoryTail("c1"))
                .thenAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot));
        // caller is neither admin nor owner (ownershipValidator mock defaults to false)
        String out = tools.getApprovalStatus("c1", "full");
        assertTrue(out.contains("\"errorCode\":\"FORBIDDEN\""), out);
    }

    @Test
    void getApprovalStatus_detailFull_whilePaused_returnsSnapshot() throws Exception {
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        ConversationMemorySnapshot snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN); // paused
        lenient().when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        lenient().when(conversationService.getConversationMemoryTail("c1"))
                .thenAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot));
        when(json.serialize(any())).thenReturn("{\"full\":true}");
        // paused => the gate passes even for a non-owner approver
        String out = tools.getApprovalStatus("c1", "full");
        assertTrue(out.contains("full"), out);
        assertFalse(out.contains("FORBIDDEN"), out);
    }

    /**
     * The MCP mirror of {@code approval-status?detail=full} must serve the same
     * approver projection as the REST surface. It used to strip only the request
     * fingerprint, so the raw tool arguments and the frozen LLM transcript — both
     * resume machinery carrying clear-text arguments — reached any MCP caller the
     * gate admitted. Serialized for real: a mocked serializer would hide exactly
     * which fields ride along.
     */
    @Test
    void getApprovalStatus_detailFull_neverServesRawArgumentsOrTranscript() throws Exception {
        String canary = "canary-raw-4f1d9c";
        var batch = new PendingToolCallBatch();
        batch.setChatTranscriptJson("{\"messages\":[{\"text\":\"" + canary + "-transcript\"}]}");
        batch.setTraceSoFar(List.of(Map.of("arguments", canary + "-trace")));
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("call-1");
        call.setToolName("setupAgent");
        call.setArgumentsRaw("{\"note\":\"visible-to-approver\",\"apiKey\":\"" + canary + "-secret\"}");
        call.setArgumentsRedacted("{\"note\":\"visible-to-approver\",\"apiKey\":\"<REDACTED>\"}");
        batch.setCalls(List.of(call));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPendingToolCalls(batch);
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        lenient().when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        lenient().when(conversationService.getConversationMemoryTail("c1"))
                .thenAnswer(invocation -> ConversationMemoryTail.ofFullSnapshot(snapshot));
        json = new JsonSerialization(new ObjectMapper());
        tools = build(true, true);

        String out = tools.getApprovalStatus("c1", "full");

        assertFalse(out.contains(canary), "a secret argument, the transcript or the trace leaked: " + out);
        var served = new ObjectMapper().readTree(out).path("hitlPendingToolCalls");
        assertTrue(served.path("chatTranscriptJson").isNull() && served.path("traceSoFar").isNull(), out);
        var servedCall = served.path("calls").path(0);
        assertTrue(servedCall.path("argumentsRaw").isNull(), out);
        assertEquals("{\"note\":\"visible-to-approver\",\"apiKey\":\"<REDACTED>\"}", servedCall.path("argumentsRedacted").asText(),
                "every argument is shown, with only the secret masked");
    }

    @Test
    void getApprovalStatus_detailFull_saysWhyACallIsNotShown() throws Exception {
        var batch = new PendingToolCallBatch();
        var call = new PendingToolCallBatch.PendingToolCall();
        call.setCallId("call-1");
        call.setArgumentsRaw("{\"to\":\"bob\",\"to\":\"eve\"}");
        batch.setCalls(List.of(call));
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setHitlPendingToolCalls(batch);
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        when(json.serialize(any()))
                .thenAnswer(invocation -> new ObjectMapper().findAndRegisterModules().writeValueAsString(invocation.getArgument(0)));

        var served = new ObjectMapper().readTree(tools.getApprovalStatus("c1", "full")).at("/hitlPendingToolCalls/calls/0");

        assertTrue(served.path("argsTruncated").asBoolean());
        assertEquals("NOT_ONE_JSON_OBJECT", served.path("argsNotShownReason").asText());
    }

    /** As the REST surface: the file numbering is served to nobody. */
    @Test
    void getApprovalStatus_detailFull_leavesFileNumberingOut() throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setAgentId("agent-1");
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("attachments:numbering", List.of("digest-1"), null,
                new Date(), null, false));
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        lenient().when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);
        json = new JsonSerialization(new ObjectMapper());
        tools = build(true, true);

        String out = tools.getApprovalStatus("c1", "full");

        assertTrue(out.contains("conversationSteps"), out);
        assertFalse(out.contains("attachments:numbering") || out.contains("digest-1"), out);
    }

    /**
     * As the REST surface: no compiled system prompt for a caller who is no author.
     */
    @Test
    void getApprovalStatus_detailFull_withholdsCompiledPromptFromAnApprover() throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setAgentId("agent-1");
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("audit:compiled_prompt", "SYSTEM PROMPT", null,
                new Date(), null, false));
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);
        json = new JsonSerialization(new ObjectMapper());
        tools = build(true, true);

        String out = tools.getApprovalStatus("c1", "full");

        assertFalse(out.contains("SYSTEM PROMPT"), "the compiled prompt is for authors: " + out);
    }

    @Test
    void getGroupApprovalStatus_detailFull_nonOwnerApproverNotPaused_returnsForbidden() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        // getState() unstubbed => null => not AWAITING_APPROVAL => not paused
        when(gc.getUserId()).thenReturn("someone-else");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        String out = tools.getGroupApprovalStatus("g1", "gc1", "full");
        assertTrue(out.contains("\"errorCode\":\"FORBIDDEN\""), out);
    }

    @Test
    void cancelGroupDiscussion_unreadableStatusAfterTheCancel_isNotReportedAsCancelled() throws Exception {
        when(groupConversationService.cancelDiscussion(eq("gc1"), any())).thenReturn(true);
        when(groupConversationService.readGroupConversation("gc1")).thenThrow(new RuntimeException("store down"));

        String out = tools.cancelGroupDiscussion("g1", "gc1");

        assertTrue(out.contains("\"status\":\"CANCELLING\""), "the signal does not prove the run stopped: " + out);
    }

    @Test
    void getGroupApprovalStatus_detailFull_duringHumanTurnPause_approverForbidden() throws Exception {
        // Review finding: `paused` also covers AWAITING_HUMAN_INPUT — an approver
        // must not read the transcript of a discussion waiting on a human's turn.
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getState()).thenReturn(GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT);
        when(gc.getUserId()).thenReturn("someone-else");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        when(ownershipValidator.isApprover(any())).thenReturn(true);

        String out = tools.getGroupApprovalStatus("g1", "gc1", "full");

        assertTrue(out.contains("\"errorCode\":\"FORBIDDEN\""), out);
    }

    @Test
    void getGroupApprovalStatus_detailFull_whilePaused_returnsFullConversation() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getState()).thenReturn(GroupConversation.GroupConversationState.AWAITING_APPROVAL); // paused
        when(gc.getUserId()).thenReturn("someone-else");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);
        when(json.serialize(any())).thenReturn("{\"full\":true}");
        // I6: the full view while paused is for APPROVERS — the read guard now
        // also admits the pending human member, who must NOT see the transcript,
        // so the gate checks the role explicitly instead of inferring it from
        // having passed the guard.
        when(ownershipValidator.isApprover(any())).thenReturn(true);
        String out = tools.getGroupApprovalStatus("g1", "gc1", "full");
        assertTrue(out.contains("full"), out);
        assertFalse(out.contains("FORBIDDEN"), out);
    }

    @Test
    void getGroupApprovalStatus_detailFull_pendingMemberWithoutRole_refused() throws Exception {
        GroupConversation gc = mock(GroupConversation.class);
        when(gc.getState()).thenReturn(GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT);
        when(gc.getUserId()).thenReturn("someone-else");
        when(groupConversationService.readGroupConversation("gc1")).thenReturn(gc);

        String out = tools.getGroupApprovalStatus("g1", "gc1", "full");

        assertTrue(out.contains("FORBIDDEN"),
                "the pending member reads their prompt from the SUMMARY, never the transcript: " + out);
    }

    private GroupConversation ownedBy(String owner) {
        var gc = new GroupConversation();
        gc.setUserId(owner);
        gc.setState(GroupConversation.GroupConversationState.IN_PROGRESS);
        gc.setTranscript(List.of());
        return gc;
    }

    /**
     * The pending HUMAN member may submit their turn but may not read the
     * discussion (get_group_approval_status refuses them the full view), so the
     * submission's response is an acknowledgement, not the conversation.
     */
    @Test
    void submitGroupHumanInput_lostEmailGate_saysWhy() throws Exception {
        ownedBy("owner");
        when(groupConversationService.submitHumanInput(eq("gc1"), eq("m1"), eq("hello"), any()))
                .thenThrow(new IGroupConversationService.GroupEmailGateLostException());

        String out = tools.submitGroupHumanInput("g1", "gc1", "m1", "hello", null);

        assertTrue(out.contains("\"errorCode\":\"EMAIL_GATE_LOST\""), out);
    }

    @Test
    void submitGroupHumanInput_memberWithoutReadAccess_getsAnAcknowledgementOnly() throws Exception {
        var gc = ownedBy("owner");
        when(groupConversationService.submitHumanInput(eq("gc1"), eq("m1"), eq("hello"), any())).thenReturn(gc);
        when(guard.mayReadResumedDiscussion("owner")).thenReturn(false);
        when(json.serialize(any())).thenAnswer(inv -> new ObjectMapper().writeValueAsString(inv.getArgument(0)));

        String out = tools.submitGroupHumanInput("g1", "gc1", "m1", "hello", null);

        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        verify(json).serialize(captor.capture());
        assertTrue(captor.getValue() instanceof Map, "expected an acknowledgement map, got " + captor.getValue());
        assertTrue(out.contains("\"accepted\":true"), out);
        assertFalse(out.contains("transcript"), out);
    }

    @Test
    void submitGroupHumanInput_ownerStillGetsTheConversation() throws Exception {
        var gc = ownedBy("owner");
        when(groupConversationService.submitHumanInput(eq("gc1"), eq("m1"), eq("hello"), any())).thenReturn(gc);
        when(guard.mayReadResumedDiscussion("owner")).thenReturn(true);
        when(json.serialize(any())).thenReturn("{}");

        tools.submitGroupHumanInput("g1", "gc1", "m1", "hello", null);

        verify(json).serialize(gc);
    }

    /**
     * As the REST surface: the full text of a restricted task error is for the
     * configuration audience only.
     */
    @Test
    void getApprovalStatus_detailFull_withholdsRestrictedTaskErrors() throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setAgentId("agent-1");
        var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
        var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
        workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot(MemoryKeys.RESTRICTED_TASK_ERRORS.key(),
                List.of(RestrictedTaskErrors.stored(0, "no grant for ${vault:crm-key}", "no grant for ${vault:crm-key}")), null,
                new Date(), null, false));
        step.getWorkflows().add(workflow);
        snapshot.getConversationSteps().add(step);
        when(guard.requireConversationHitlAccess("c1")).thenReturn("someone-else");
        when(conversationService.getConversationMemorySnapshotForApprover("c1")).thenReturn(snapshot);
        when(resourceAccessGuard.hasAccess("agent-1", AccessLevel.VIEW)).thenReturn(true);
        json = new JsonSerialization(new ObjectMapper());
        tools = build(true, true);

        String out = tools.getApprovalStatus("c1", "full");

        assertFalse(out.contains("crm-key"), "a chat-only caller must not read the reference: " + out);
        assertFalse(out.contains("errorCode"), "the status itself must be served: " + out);
        assertTrue(out.contains("AWAITING_HUMAN"), out);
    }
}
