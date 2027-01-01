/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.hitl.HitlSchedules;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.ConversationMemoryTail;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.lang.reflect.Field;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Unit tests for {@link HitlTimeoutHandler}.
 */
class HitlTimeoutHandlerTest {

    @Mock
    private IConversationService conversationService;

    @Mock
    private IGroupConversationService groupConversationService;

    private HitlTimeoutHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        MockitoAnnotations.openMocks(this);
        handler = new HitlTimeoutHandler();
        // Inject mocks into @Inject fields via reflection
        setField(handler, "conversationService", conversationService);
        setField(handler, "groupConversationService", groupConversationService);
        meters = new SimpleMeterRegistry();
        setField(handler, "meterRegistry", meters);
    }

    private SimpleMeterRegistry meters;

    private static void setField(Object target, String fieldName, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    /** What the store holds for the conversation: its state and current pause. */
    private void stubTail(String conversationId, ConversationState state, long pausedAtMillis) throws Exception {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setConversationState(state);
        snapshot.setHitlPausedAt(Instant.ofEpochMilli(pausedAtMillis));
        when(conversationService.getConversationMemoryTail(conversationId)).thenReturn(new ConversationMemoryTail(snapshot, 1, 1, 0, null));
    }

    // =========================================================================
    // AUTO_APPROVE
    // =========================================================================

    @Nested
    @DisplayName("AUTO_APPROVE policy")
    class AutoApprove {

        @Test
        @DisplayName("regular surface → calls resumeConversation with APPROVED verdict and decidedBy=system:timeout")
        void regularSurface_callsResumeConversationWithApproved() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "AUTO_APPROVE",
                    "surface", "regular",
                    "conversationId", "conv-123");

            handler.handleTimeout(metadata);

            var decisionCaptor = ArgumentCaptor.forClass(HitlDecision.class);
            verify(conversationService).resumeConversation(eq("conv-123"), decisionCaptor.capture(), isNull());
            HitlDecision captured = decisionCaptor.getValue();
            assertEquals(HitlVerdict.APPROVED, captured.getVerdict());
            assertEquals("system:timeout", captured.getDecidedBy());
            assertNotNull(captured.getNote());
            assertTrue(captured.getNote().toLowerCase().contains("approved"));

            verifyNoInteractions(groupConversationService);
        }

        @Test
        @DisplayName("group surface → calls resumeDiscussion with APPROVED verdict")
        void groupSurface_callsResumeDiscussionWithApproved() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "AUTO_APPROVE",
                    "surface", "group",
                    "conversationId", "gc-123");

            handler.handleTimeout(metadata);

            verify(groupConversationService).resumeDiscussion(eq("gc-123"), any(), isNull());
            verifyNoInteractions(conversationService);
        }
    }

    // =========================================================================
    // AUTO_REJECT
    // =========================================================================

    @Nested
    @DisplayName("AUTO_REJECT policy")
    class AutoReject {

        @Test
        @DisplayName("regular surface → calls resumeConversation with REJECTED verdict")
        void regularSurface_callsResumeConversationWithRejected() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "AUTO_REJECT",
                    "surface", "regular",
                    "conversationId", "conv-123");

            handler.handleTimeout(metadata);

            var decisionCaptor = ArgumentCaptor.forClass(HitlDecision.class);
            verify(conversationService).resumeConversation(eq("conv-123"), decisionCaptor.capture(), isNull());
            HitlDecision captured = decisionCaptor.getValue();
            assertEquals(HitlVerdict.REJECTED, captured.getVerdict());
            assertEquals("system:timeout", captured.getDecidedBy());
            assertNotNull(captured.getNote());
            assertTrue(captured.getNote().toLowerCase().contains("rejected"));

            verifyNoInteractions(groupConversationService);
        }

        @Test
        @DisplayName("group surface → calls resumeDiscussion with REJECTED verdict")
        void groupSurface_callsResumeDiscussionWithRejected() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "AUTO_REJECT",
                    "surface", "group",
                    "conversationId", "gc-123");

            handler.handleTimeout(metadata);

            verify(groupConversationService).resumeDiscussion(eq("gc-123"), any(), isNull());
            verifyNoInteractions(conversationService);
        }
    }

    // =========================================================================
    // ABORT
    // =========================================================================

    @Nested
    @DisplayName("ABORT policy")
    class Abort {

        @Test
        @DisplayName("regular surface → cancels only the pause the timeout was armed for, never a running turn")
        void regularSurface_cancelsItsPauseOnly() throws Exception {
            var metadata = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_REGULAR, "conv-123", "1700000000000");
            when(conversationService.cancelPausedConversation("conv-123", "system:timeout", "1700000000000"))
                    .thenReturn(IConversationService.CancelOutcome.CANCELLED);

            handler.handleTimeout(metadata);

            // system-attributed so the cancellation audit entry names the actor; the
            // paused-only cancel bound to the pause id, so a fire claimed just before a
            // resume cannot stop the resumed turn or abort a newer pause
            verify(conversationService).cancelPausedConversation("conv-123", "system:timeout", "1700000000000");
            verify(conversationService, never()).cancelConversation(anyString(), any(), anyString());
            verifyNoInteractions(groupConversationService);
        }

        @Test
        @DisplayName("regular surface → a late fire that finds its pause gone completes without retrying")
        void regularSurface_lateFireCompletes() throws Exception {
            var metadata = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_REGULAR, "conv-123", "1700000000000");
            when(conversationService.cancelPausedConversation("conv-123", "system:timeout", "1700000000000"))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);

            assertDoesNotThrow(() -> handler.handleTimeout(metadata));
        }

        @Test
        @DisplayName("regular surface → a fire that meets a resume still in flight stays armed")
        void regularSurface_resumeInFlightIsRetried() throws Exception {
            // The paused-only cancel finds nothing to cancel because a resume holds the
            // pause (IN_PROGRESS). That resume may still fail and restore the pause, and
            // only this fire would then apply the ABORT.
            var metadata = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_REGULAR, "conv-123", "1700000000000");
            when(conversationService.cancelPausedConversation("conv-123", "system:timeout", "1700000000000"))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            stubTail("conv-123", ConversationState.IN_PROGRESS, 1700000000000L);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(metadata));
        }

        @Test
        @DisplayName("regular surface → a resume that failed and restored this very pause meanwhile: the ABORT is retried")
        void regularSurface_restoredSamePauseIsRetried() throws Exception {
            // The cancel's compare-and-set met IN_PROGRESS; the resume then failed and put
            // the pause back. Completing now would consume the one-shot fire and leave the
            // restored pause without its ABORT. The (stale) cached state says READY.
            var metadata = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_REGULAR, "conv-123", "1700000000000");
            when(conversationService.cancelPausedConversation("conv-123", "system:timeout", "1700000000000"))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            when(conversationService.getConversationState("conv-123")).thenReturn(ConversationState.READY);
            stubTail("conv-123", ConversationState.AWAITING_HUMAN, 1700000000000L);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(metadata));
        }

        @Test
        @DisplayName("regular surface → the conversation paused again on another request: the ABORT completes, never loops")
        void regularSurface_newerPauseCompletes() throws Exception {
            var metadata = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_REGULAR, "conv-123", "1700000000000");
            when(conversationService.cancelPausedConversation("conv-123", "system:timeout", "1700000000000"))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            when(conversationService.getConversationState("conv-123")).thenReturn(ConversationState.AWAITING_HUMAN);
            stubTail("conv-123", ConversationState.AWAITING_HUMAN, 1700000099999L);

            assertDoesNotThrow(() -> handler.handleTimeout(metadata));
        }

        @Test
        @DisplayName("group surface → paused-only cancel bound to the pause, CANCEL_GRACEFUL")
        void groupSurface_callsCancelDiscussion() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "ABORT",
                    "surface", "group",
                    "conversationId", "gc-123");

            handler.handleTimeout(metadata);

            verify(groupConversationService).cancelPausedDiscussion("gc-123", ControlSignal.CANCEL_GRACEFUL, null);
            verify(groupConversationService, never()).cancelDiscussion(any(), any());
            verifyNoInteractions(conversationService);
        }
    }

    // =========================================================================
    // WAIT_INDEFINITELY
    // =========================================================================

    @Nested
    @DisplayName("WAIT_INDEFINITELY policy")
    class WaitIndefinitely {

        @Test
        @DisplayName("no service methods called")
        void noMethodsCalled() {
            var metadata = Map.<String, Object>of(
                    "policy", "WAIT_INDEFINITELY",
                    "surface", "regular",
                    "conversationId", "conv-123");

            handler.handleTimeout(metadata);

            verifyNoInteractions(conversationService);
            verifyNoInteractions(groupConversationService);
        }
    }

    // =========================================================================
    // Unknown policy
    // =========================================================================

    @Nested
    @DisplayName("Unknown policy string")
    class UnknownPolicy {

        @Test
        @DisplayName("no method calls and no exception thrown")
        void unknownPolicy_noCallsNoException() {
            var metadata = Map.<String, Object>of(
                    "policy", "DOES_NOT_EXIST",
                    "surface", "regular",
                    "conversationId", "conv-123");

            assertDoesNotThrow(() -> handler.handleTimeout(metadata));

            verifyNoInteractions(conversationService);
            verifyNoInteractions(groupConversationService);
        }
    }

    // =========================================================================
    // I6 — human-turn timeouts (surface group-human, OnHumanTimeout policies)
    // =========================================================================

    @Nested
    @DisplayName("group-human surface (I6)")
    class HumanTurnTimeouts {

        @Test
        @DisplayName("SKIP_TURN → skipHumanTurnOnTimeout, never the approval resume path")
        void skipTurn_routesToSkipHumanTurn() {
            var metadata = Map.<String, Object>of(
                    "policy", "SKIP_TURN",
                    "surface", "group-human",
                    "conversationId", "gc-1");

            handler.handleTimeout(metadata);

            verify(groupConversationService).skipHumanTurnOnTimeout("gc-1", null);
            verifyNoMoreInteractions(groupConversationService);
            verifyNoInteractions(conversationService);
        }

        @Test
        @DisplayName("ABORT → graceful cancel of the discussion")
        void abort_cancelsDiscussion() throws Exception {
            var metadata = Map.<String, Object>of(
                    "policy", "ABORT",
                    "surface", "group-human",
                    "conversationId", "gc-1");
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, null)).thenReturn(true);

            handler.handleTimeout(metadata);

            verify(groupConversationService).cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, null);
            verifyNoMoreInteractions(groupConversationService);
        }

        @Test
        @DisplayName("an unknown human policy degrades to SKIP_TURN — a lost turn beats a stuck discussion")
        void unknownHumanPolicy_degradesToSkip() {
            var metadata = Map.<String, Object>of(
                    "policy", "SOMETHING_NEW",
                    "surface", "group-human",
                    "conversationId", "gc-1");

            assertDoesNotThrow(() -> handler.handleTimeout(metadata));

            verify(groupConversationService).skipHumanTurnOnTimeout("gc-1", null);
        }

        @Test
        @DisplayName("the scheduled pauseId binds the skip and the abort to the pause the timeout was armed for")
        void pauseIdIsPassedThrough() throws Exception {
            handler.handleTimeout(HitlSchedules.timeoutMetadata("SKIP_TURN", HitlSchedules.SURFACE_GROUP_HUMAN, "gc-1", "42"));
            handler.handleTimeout(HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP_HUMAN, "gc-2", "43"));
            handler.handleTimeout(HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP, "gc-3", "44"));

            verify(groupConversationService).skipHumanTurnOnTimeout("gc-1", "42");
            verify(groupConversationService).cancelPausedDiscussion("gc-2", ControlSignal.CANCEL_GRACEFUL, "43");
            verify(groupConversationService).cancelPausedDiscussion("gc-3", ControlSignal.CANCEL_GRACEFUL, "44");
            verify(groupConversationService, never()).cancelDiscussion(any(), any());
        }
    }

    // =========================================================================
    // H2/H3 — a decision that cannot be applied yet keeps the timeout armed;
    // a decision is bound to the pause it was armed for
    // =========================================================================

    @Nested
    @DisplayName("Failure before execution and pause binding")
    class RetryAndPauseBinding {

        private Map<String, Object> regular(String policy) {
            return HitlSchedules.timeoutMetadata(policy, HitlSchedules.SURFACE_REGULAR, "conv-1", "1700000000000");
        }

        @Test
        @DisplayName("the decision names the pause the timeout was armed for")
        void decisionCarriesPauseId() throws Exception {
            handler.handleTimeout(regular("AUTO_REJECT"));

            var captor = ArgumentCaptor.forClass(HitlDecision.class);
            verify(conversationService).resumeConversation(eq("conv-1"), captor.capture(), isNull());
            assertEquals("1700000000000", captor.getValue().getPauseId());
        }

        @Test
        @DisplayName("agent undeployed while still paused → RetryLaterException, so the fire is FAILED and re-armed, not COMPLETED")
        void undeployedAgent_isRetried() throws Exception {
            doThrow(new IllegalStateException("Agent not deployed for resume"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_REJECT")));
        }

        @Test
        @DisplayName("a node draining for shutdown is retried too")
        void shutdownDrain_isRetried() throws Exception {
            doThrow(new RejectedExecutionException("shutting down"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_APPROVE")));
        }

        @Test
        @DisplayName("a stale fire for an earlier pause completes without deciding anything")
        void pauseMismatch_isDone() throws Exception {
            doThrow(new IConversationService.PauseMismatchException("changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());

            assertDoesNotThrow(() -> handler.handleTimeout(regular("AUTO_REJECT")));
            verify(conversationService, never()).getConversationState(anyString());
        }

        @Test
        @DisplayName("a conversation no longer paused (decided, cancelled) completes without retrying")
        void noLongerPaused_isDone() throws Exception {
            doThrow(new IllegalStateException("not AWAITING_HUMAN"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.READY);

            assertDoesNotThrow(() -> handler.handleTimeout(regular("AUTO_REJECT")));
        }

        @Test
        @DisplayName("group: still awaiting approval → retried; mismatch → done")
        void group() throws Exception {
            var md = HitlSchedules.timeoutMetadata("AUTO_REJECT", HitlSchedules.SURFACE_GROUP, "gc-1", "42");
            doThrow(new IllegalStateException("agent missing")).when(groupConversationService).resumeDiscussion(eq("gc-1"), any(), isNull());
            var gc = new GroupConversation();
            gc.setState(GroupConversation.GroupConversationState.AWAITING_APPROVAL);
            when(groupConversationService.readGroupConversation("gc-1")).thenReturn(gc);
            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(md));

            reset(groupConversationService);
            doThrow(new IGroupConversationService.GroupPauseMismatchException("changed"))
                    .when(groupConversationService).resumeDiscussion(eq("gc-1"), any(), isNull());
            assertDoesNotThrow(() -> handler.handleTimeout(md));
        }

        @Test
        @DisplayName("ABORT whose cancel fails while still paused is retried, not dropped")
        void abortRegular_isRetried() throws Exception {
            doThrow(new IllegalStateException("store blip"))
                    .when(conversationService).cancelPausedConversation(eq("conv-1"), anyString(), any());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);
            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("ABORT")));

            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.ENDED);
            assertDoesNotThrow(() -> handler.handleTimeout(regular("ABORT")));
        }

        @Test
        @DisplayName("group ABORT and an expired human turn are retried while their pause is still waiting")
        void abortGroupAndHumanTurn_areRetried() throws Exception {
            var abort = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP, "gc-1", "42");
            doThrow(new IllegalStateException("store blip")).when(groupConversationService)
                    .cancelPausedDiscussion(eq("gc-1"), any(), eq("42"));
            var gc = new GroupConversation();
            gc.setState(GroupConversation.GroupConversationState.AWAITING_APPROVAL);
            when(groupConversationService.readGroupConversation("gc-1")).thenReturn(gc);
            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(abort));

            var human = HitlSchedules.timeoutMetadata("SKIP_TURN", HitlSchedules.SURFACE_GROUP_HUMAN, "gc-1", "42");
            doThrow(new IllegalStateException("store blip")).when(groupConversationService).skipHumanTurnOnTimeout("gc-1", "42");
            gc.setState(GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT);
            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(human));

            gc.setState(GroupConversation.GroupConversationState.COMPLETED);
            assertDoesNotThrow(() -> handler.handleTimeout(human));
        }
    }

    // =========================================================================
    // A decision that can never apply ends the pause; a paused-only cancel that
    // lost a race on the still-waiting pause is retried (review S1)
    // =========================================================================

    @Nested
    @DisplayName("Undecidable pauses and lost cancels")
    class UndecidableAndLostCancel {

        private static final String PAUSE_ID = "1700000000000";

        private Map<String, Object> regular(String policy) {
            return HitlSchedules.timeoutMetadata(policy, HitlSchedules.SURFACE_REGULAR, "conv-1", PAUSE_ID);
        }

        private double undecidable(String surface, String reason) {
            var counter = meters.find(HitlTimeoutHandler.METRIC_UNDECIDABLE).tag("surface", surface).tag("reason", reason).counter();
            return counter != null ? counter.count() : 0;
        }

        private GroupConversation groupPausedAt(GroupConversation.GroupConversationState state, long pausedAtMillis) {
            var gc = new GroupConversation();
            gc.setState(state);
            gc.setPausedAt(Instant.ofEpochMilli(pausedAtMillis));
            return gc;
        }

        @Test
        @DisplayName("regular: the stored plan changed after the pause → the pause it was armed for is cancelled and counted")
        void planChanged_cancelsThePause() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID))
                    .thenReturn(IConversationService.CancelOutcome.CANCELLED);

            assertDoesNotThrow(() -> handler.handleTimeout(regular("AUTO_APPROVE")));

            verify(conversationService).cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID);
            assertEquals(1.0, undecidable("regular", HitlTimeoutHandler.REASON_PLAN_CHANGED));
        }

        @Test
        @DisplayName("regular: a generic IllegalArgumentException from the resume never cancels the pause — it is retried")
        void genericIllegalArgument_doesNotCancel() throws Exception {
            doThrow(new IllegalArgumentException("a bug somewhere in the resume"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_REJECT")));

            verify(conversationService, never()).cancelPausedConversation(anyString(), anyString(), any());
            verify(conversationService, never()).cancelPausedConversation(anyString(), anyString());
        }

        @Test
        @DisplayName("regular: plan changed, but a decision on the pause is in flight (NOTHING_TO_CANCEL, IN_PROGRESS) → retried")
        void planChangedCancelLostToInFlightDecision_isRetried() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            stubTail("conv-1", ConversationState.IN_PROGRESS, Long.parseLong(PAUSE_ID));

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_APPROVE")));
            assertEquals(0.0, undecidable("regular", HitlTimeoutHandler.REASON_PLAN_CHANGED), "counted only when cancelled");
        }

        @Test
        @DisplayName("regular: plan changed, the cancel finds nothing but this very pause is back in AWAITING_HUMAN → retried")
        void planChangedCancelNothingWhileAwaiting_isRetried() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            // the cached state is stale; the store says the pause is back
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.READY);
            stubTail("conv-1", ConversationState.AWAITING_HUMAN, Long.parseLong(PAUSE_ID));

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_APPROVE")));
        }

        @Test
        @DisplayName("regular: plan changed, the cancel finds nothing because the conversation paused again on another request → completes")
        void planChangedCancelNothingNewerPause_isDone() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);
            stubTail("conv-1", ConversationState.AWAITING_HUMAN, Long.parseLong(PAUSE_ID) + 1);

            assertDoesNotThrow(() -> handler.handleTimeout(regular("AUTO_APPROVE")));
            assertEquals(0.0, undecidable("regular", HitlTimeoutHandler.REASON_PLAN_CHANGED), "the newer pause was not cancelled");
        }

        @Test
        @DisplayName("regular: a timeout row that names no pause never cancels the current pause on a plan mismatch")
        void planChangedUnboundRow_doesNotCancel() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            var unbound = HitlSchedules.timeoutMetadata("AUTO_APPROVE", HitlSchedules.SURFACE_REGULAR, "conv-1", null);

            assertDoesNotThrow(() -> handler.handleTimeout(unbound));

            verify(conversationService, never()).cancelPausedConversation(anyString(), anyString(), any());
            verify(conversationService, never()).cancelPausedConversation(anyString(), anyString());
            assertEquals(1.0, undecidable("regular", HitlTimeoutHandler.REASON_UNBOUND));
        }

        @Test
        @DisplayName("regular: plan changed, and the pause is no longer the one the timeout was armed for → completes")
        void planChangedPauseGone_isDone() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            when(conversationService.cancelPausedConversation("conv-1", "system:timeout", PAUSE_ID))
                    .thenReturn(IConversationService.CancelOutcome.NOTHING_TO_CANCEL);
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.READY);
            stubTail("conv-1", ConversationState.READY, Long.parseLong(PAUSE_ID));

            assertDoesNotThrow(() -> handler.handleTimeout(regular("AUTO_APPROVE")));
        }

        @Test
        @DisplayName("regular: the cancel of an undecidable pause fails while it still waits → retried")
        void undecidableCancelFails_isRetried() throws Exception {
            doThrow(new IConversationService.PlanMismatchException("plan changed"))
                    .when(conversationService).resumeConversation(eq("conv-1"), any(), isNull());
            doThrow(new IllegalStateException("store blip"))
                    .when(conversationService).cancelPausedConversation(eq("conv-1"), anyString(), any());
            when(conversationService.getConversationState("conv-1")).thenReturn(ConversationState.AWAITING_HUMAN);

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(regular("AUTO_REJECT")));
        }

        private void refuseLostGate() throws Exception {
            var lost = new IGroupConversationService.GroupEmailGateLostException();
            doThrow(lost).when(groupConversationService).resumeDiscussion(eq("gc-1"), any(), isNull());
            doThrow(new IllegalStateException("skip failed", lost)).when(groupConversationService).skipHumanTurnOnTimeout(eq("gc-1"), any());
            // Still waiting: without the special case the fire is retried for good.
            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_APPROVAL, 42));
        }

        @Test
        @DisplayName("group approval: the email gate was lost → the pause is cancelled and counted, not retried")
        void lostEmailGate_approvalTimeoutCancels() throws Exception {
            refuseLostGate();
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(true);

            assertDoesNotThrow(() -> handler.handleTimeout(
                    HitlSchedules.timeoutMetadata("AUTO_APPROVE", HitlSchedules.SURFACE_GROUP, "gc-1", "42")));

            verify(groupConversationService).cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42");
            assertEquals(1.0, undecidable("group", HitlTimeoutHandler.REASON_EMAIL_GATE_LOST));
        }

        @Test
        @DisplayName("human turn: the email gate was lost → the pause is cancelled and counted, not retried")
        void lostEmailGate_humanTurnTimeoutCancels() throws Exception {
            refuseLostGate();
            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT, 42));
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(true);

            assertDoesNotThrow(() -> handler.handleTimeout(
                    HitlSchedules.timeoutMetadata("SKIP_TURN", HitlSchedules.SURFACE_GROUP_HUMAN, "gc-1", "42")));

            assertEquals(1.0, undecidable(HitlSchedules.SURFACE_GROUP_HUMAN, HitlTimeoutHandler.REASON_EMAIL_GATE_LOST));
        }

        @Test
        @DisplayName("lost email gate: a cancel that does not apply is retried while the pause waits; a newer pause completes")
        void lostEmailGate_cancelNotApplied() throws Exception {
            refuseLostGate();
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(false);
            var md = HitlSchedules.timeoutMetadata("AUTO_REJECT", HitlSchedules.SURFACE_GROUP, "gc-1", "42");
            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(md));

            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_APPROVAL, 99));
            assertDoesNotThrow(() -> handler.handleTimeout(md));
            assertEquals(0.0, undecidable("group", HitlTimeoutHandler.REASON_EMAIL_GATE_LOST));
        }

        @Test
        @DisplayName("lost email gate: a timeout row that names no pause cancels nothing")
        void lostEmailGate_unboundRowDoesNotCancel() throws Exception {
            refuseLostGate();

            assertDoesNotThrow(() -> handler.handleTimeout(
                    HitlSchedules.timeoutMetadata("AUTO_REJECT", HitlSchedules.SURFACE_GROUP, "gc-1", null)));

            verify(groupConversationService, never()).cancelPausedDiscussion(any(), any(), any());
            assertEquals(1.0, undecidable("group", HitlTimeoutHandler.REASON_UNBOUND_EMAIL_GATE_LOST));
        }

        @Test
        @DisplayName("group ABORT: the paused-only cancel returns false but the same pause still waits → retried")
        void groupAbortLostRace_isRetried() throws Exception {
            var md = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP, "gc-1", "42");
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(false);
            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_APPROVAL, 42));

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(md));
        }

        @Test
        @DisplayName("group ABORT: false because the discussion paused again since → completes")
        void groupAbortNewerPause_isDone() throws Exception {
            var md = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP, "gc-1", "42");
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(false);
            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_APPROVAL, 99));

            assertDoesNotThrow(() -> handler.handleTimeout(md));
        }

        @Test
        @DisplayName("human-turn ABORT: false while the same turn still waits → retried")
        void humanAbortLostRace_isRetried() throws Exception {
            var md = HitlSchedules.timeoutMetadata("ABORT", HitlSchedules.SURFACE_GROUP_HUMAN, "gc-1", "42");
            when(groupConversationService.cancelPausedDiscussion("gc-1", ControlSignal.CANCEL_GRACEFUL, "42")).thenReturn(false);
            when(groupConversationService.readGroupConversation("gc-1"))
                    .thenReturn(groupPausedAt(GroupConversation.GroupConversationState.AWAITING_HUMAN_INPUT, 42));

            assertThrows(HitlTimeoutHandler.RetryLaterException.class, () -> handler.handleTimeout(md));
        }
    }
}
