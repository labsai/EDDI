/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import static org.junit.jupiter.api.Assertions.assertNull;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import ai.labs.eddi.engine.memory.model.ConversationOutput;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.MemberType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberFailurePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberUnavailablePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.HumanTurnSkipReasons;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationAwaitingApprovalException;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionException;
import ai.labs.eddi.engine.attachments.AttachmentSelector;
import ai.labs.eddi.engine.internal.GroupConversationService;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import ai.labs.eddi.engine.lifecycle.model.ControlSignal;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.Attachment;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.security.EmailApprovalGate;
import ai.labs.eddi.engine.security.TurnOrigin;
import ai.labs.eddi.engine.runtime.IAgent;
import ai.labs.eddi.engine.runtime.IAgentFactory;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Focused unit tests for {@link MemberTurnExecutor}, extracted from
 * {@code GroupConversationService} during the Wave R (R1 step 4) refactor.
 * Covers the pure-function methods directly; the retryable
 * {@code executeAgentTurn} call (cooperative cancellation, HITL sub-flows,
 * nested-group recursion) is already thoroughly exercised via reflection
 * through the facade's delegators by
 * {@code GroupConversationServiceHitlCoverage2Test},
 * {@code GroupConversationServiceHitlCoverage3Test}, and
 * {@code GroupConversationServiceConcurrencyTest} — re-verified green against
 * this class post-extraction rather than duplicated here.
 *
 * @author tests
 */
class MemberTurnExecutorTest {

    private static final String AGENT_A = "agent-a";

    private MemberTurnExecutor executor() {
        return new MemberTurnExecutor(
                Mockito.mock(IConversationService.class),
                Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"),
                180, 2);
    }

    private GroupMember member() {
        return new GroupMember(AGENT_A, "Agent A", 1, null);
    }

    private DiscussionPhase phase(PhaseType type) {
        return new DiscussionPhase("P-" + type, type, "ALL", TurnOrder.SEQUENTIAL, ContextScope.FULL, false, null, 1, false);
    }

    private ProtocolConfig protocol(MemberFailurePolicy failurePolicy) {
        return new ProtocolConfig(60, failurePolicy, 2, MemberUnavailablePolicy.SKIP);
    }

    /**
     * I17: artifact tools have no listener reference, so accepted writes ride the
     * live discussion's change queue until the turn executor drains it. Announced
     * even for a turn that itself went sideways (here: agent not deployed →
     * SKIPPED) — the write already happened.
     */
    @Test
    void executeAgentTurn_announcesQueuedArtifactChanges_andDrainsExactlyOnce() throws Exception {
        var executor = executor();
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 1, AGENT_A, "DRAFT", true));
        var listener = Mockito.mock(GroupDiscussionEventListener.class);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, listener);

        var captor = ArgumentCaptor.forClass(GroupConversationEventSink.ArtifactUpdatedEvent.class);
        verify(listener).onArtifactUpdated(captor.capture());
        assertEquals("doc", captor.getValue().name());
        assertTrue(captor.getValue().created());

        // A second turn must not re-announce the same change.
        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, listener);
        verify(listener, times(1)).onArtifactUpdated(any());
    }

    @Test
    void executeAgentTurn_nullListener_stillDrainsTheQueue() throws Exception {
        var executor = executor();
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 1, AGENT_A, "DRAFT", true));

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null);

        assertTrue(gc.drainArtifactChanges().isEmpty(), "the queue must never grow unbounded on the no-listener path");
    }

    /**
     * I17 review follow-up: a write accepted AFTER a turn's own drain (a timed-out
     * member's still-running agent) is picked up by the discussion leg's final
     * announce pass instead of being stranded in the queue.
     */
    @Test
    void announceArtifactChanges_lateWrite_deliveredByLaterPass() {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var listener = Mockito.mock(GroupDiscussionEventListener.class);

        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 1, AGENT_A, "DRAFT", true));
        MemberTurnExecutor.announceArtifactChanges(gc, listener);

        // The late write, after every turn's own finally already drained.
        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 2, AGENT_A, "DRAFT", false));
        MemberTurnExecutor.announceArtifactChanges(gc, listener);

        var captor = ArgumentCaptor.forClass(GroupConversationEventSink.ArtifactUpdatedEvent.class);
        verify(listener, times(2)).onArtifactUpdated(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).version());
        assertEquals(2, captor.getAllValues().get(1).version(), "events must arrive in write order");
    }

    /**
     * PR #637 review round 2: the announce mutex guards the drain HANDOFF, not the
     * listener callbacks — a slow SSE client must not block other turns'
     * end-of-turn drains. A change queued WHILE the publisher is mid-callback
     * (simulated here by queueing from inside the listener and re-entering the
     * announce) rides the active publisher's next loop instead of blocking or being
     * stranded, and the reentrant call returns immediately.
     */
    @Test
    void announceArtifactChanges_arrivalDuringCallbacks_ridesThePublisherLoop() {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var listener = Mockito.mock(GroupDiscussionEventListener.class);
        Mockito.doAnswer(inv -> {
            GroupConversationEventSink.ArtifactUpdatedEvent event = inv.getArgument(0);
            if (event.version() == 1) {
                // A write lands while the publisher is inside a callback; the
                // writer's own announce call must hand off, not block or recurse.
                gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 2,
                        AGENT_A, "DRAFT", false));
                MemberTurnExecutor.announceArtifactChanges(gc, listener);
            }
            return null;
        }).when(listener).onArtifactUpdated(Mockito.any());

        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 1, AGENT_A, "DRAFT", true));
        MemberTurnExecutor.announceArtifactChanges(gc, listener);

        var captor = ArgumentCaptor.forClass(GroupConversationEventSink.ArtifactUpdatedEvent.class);
        verify(listener, times(2)).onArtifactUpdated(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).version());
        assertEquals(2, captor.getAllValues().get(1).version(),
                "the mid-callback write is published exactly once, in order, by the active publisher's loop");
        assertTrue(gc.drainArtifactChanges().isEmpty(), "nothing stranded");
    }

    @Test
    void announceArtifactChanges_singlePass_preservesWriteOrder() {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var listener = Mockito.mock(GroupDiscussionEventListener.class);
        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 1, AGENT_A, "DRAFT", true));
        gc.queueArtifactChange(new GroupConversation.ArtifactChange("art-1", "doc", "TEXT", 2, AGENT_A, "DRAFT", false));

        MemberTurnExecutor.announceArtifactChanges(gc, listener);

        var captor = ArgumentCaptor.forClass(GroupConversationEventSink.ArtifactUpdatedEvent.class);
        verify(listener, times(2)).onArtifactUpdated(captor.capture());
        assertEquals(1, captor.getAllValues().get(0).version());
        assertEquals(2, captor.getAllValues().get(1).version());
    }

    @Test
    void errorEntry_nullMember_usesUnknownFallbacks() {
        var entry = executor().errorEntry(null, 0, phase(PhaseType.OPINION), "boom");

        assertEquals("unknown", entry.speakerAgentId());
        assertEquals("Unknown", entry.speakerDisplayName());
        assertEquals(TranscriptEntryType.ERROR, entry.type());
        // K9: the exception text is logged, never stored or streamed.
        assertEquals(MemberTurnExecutor.REASON_EXECUTION_FAILED, entry.errorReason());
        assertEquals(GroupConversation.TurnOutcome.FAILED, entry.outcome());
    }

    @Test
    void errorEntry_realMember_usesMemberIdentity() {
        var entry = executor().errorEntry(member(), 2, phase(PhaseType.CRITIQUE), "boom");

        assertEquals(AGENT_A, entry.speakerAgentId());
        assertEquals("Agent A", entry.speakerDisplayName());
        assertEquals(2, entry.phaseIndex());
    }

    @Test
    void handleAgentFailure_abortPolicy_throwsGroupDiscussionException() {
        var ex = assertThrows(GroupDiscussionException.class,
                () -> executor().handleAgentFailure(member(), 0, phase(PhaseType.OPINION),
                        protocol(MemberFailurePolicy.ABORT), new RuntimeException("down"), "Agent failed", null));

        assertTrue(ex.getMessage().contains("Agent failed"));
        assertTrue(ex.getMessage().contains(AGENT_A));
    }

    @Test
    void handleAgentFailure_skipPolicy_returnsSkippedEntry() throws Exception {
        var entry = executor().handleAgentFailure(member(), 1, phase(PhaseType.OPINION),
                protocol(MemberFailurePolicy.SKIP), new RuntimeException("down"), "Agent failed", "target-x");

        assertEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertEquals("target-x", entry.targetAgentId());
        // K9: the stable reason only — the cause's text stays in the server log.
        assertEquals("Agent failed", entry.errorReason());
        assertEquals(GroupConversation.TurnOutcome.FAILED, entry.outcome());
    }

    // =================================================================
    // tryResolveMemberToolPause — the graceful tool-rejection resume path
    // =================================================================

    /**
     * Regression: the graceful path built its {@code TranscriptEntry} with the
     * 9-arg constructor, so a signing-enabled agent produced an <em>unsigned</em>
     * contribution whenever its tool call was auto-rejected — while the normal
     * path, three lines away, signed identically-shaped entries. Peers read both
     * through the same {@code GroupSigningGuard.visibleTo}, so a peer requiring
     * verification withheld the unsigned one.
     */
    @Test
    void tryResolveMemberToolPause_gracefulContribution_isSigned() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        var contextBuilder = Mockito.mock(GroupContextBuilder.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);

        // Resume completes immediately with a tool-less answer.
        doAnswer(inv -> {
            inv.getArgument(2, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).resumeConversation(anyString(), any(), any(), any(), any(), any());
        when(contextBuilder.extractResponse(snapshot)).thenReturn("tool-less answer");
        when(signingGuard.sign(any(), any())).thenAnswer(inv -> {
            TranscriptEntry e = inv.getArgument(1);
            return new TranscriptEntry(e.speakerAgentId(), e.speakerDisplayName(), e.content(), e.phaseIndex(), e.phaseName(),
                    e.type(), e.timestamp(), e.errorReason(), e.targetAgentId(), "sig-abc", "nonce-1", 1234L, 7, 1);
        });

        var executor = new MemberTurnExecutor(conversationService, Mockito.mock(IAgentFactory.class),
                signingGuard, contextBuilder, Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.setRequiresGroupLease(true);

        var entry = executor.tryResolveMemberToolPause(member(), gc, "conv-1", 5, 0,
                phase(PhaseType.OPINION), TranscriptEntryType.OPINION, null);

        assertNotNull(entry, "a completed resume yields a real contribution, not a fallback");
        var resumed = ArgumentCaptor.forClass(ConversationResponseHandler.class);
        verify(conversationService).resumeConversation(anyString(), any(), resumed.capture(), any(), any(), any());
        assertEquals("gc-1", IConversationService.discussionTurnOf(resumed.getValue()), "the member's turn goes on");
        assertTrue(IConversationService.isCadenceTurn(resumed.getValue()));
        assertEquals("tool-less answer", entry.content());
        verify(signingGuard).sign(eq(gc), argThat(e -> AGENT_A.equals(e.speakerAgentId()) && "tool-less answer".equals(e.content())));
        assertEquals("sig-abc", entry.signature());
        assertEquals("nonce-1", entry.signatureNonce());
        assertEquals(1234L, entry.signatureTimestampMs());
        assertEquals(7, entry.signatureKeyVersion());
    }

    /**
     * The signing call must stay a no-op for agents that do not sign — {@code sign}
     * returns the entry unchanged then, and the entry keeps null envelope fields
     * exactly as before the fix.
     */
    @Test
    void tryResolveMemberToolPause_signingDisabled_entryStaysUnsigned() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        var contextBuilder = Mockito.mock(GroupContextBuilder.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);

        doAnswer(inv -> {
            inv.getArgument(2, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).resumeConversation(anyString(), any(), any(), any(), any(), any());
        when(contextBuilder.extractResponse(snapshot)).thenReturn("tool-less answer");
        when(signingGuard.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));

        var executor = new MemberTurnExecutor(conversationService, Mockito.mock(IAgentFactory.class),
                signingGuard, contextBuilder, Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");

        var entry = executor.tryResolveMemberToolPause(member(), gc, "conv-1", 5, 0,
                phase(PhaseType.OPINION), TranscriptEntryType.OPINION, null);

        assertNotNull(entry);
        assertNull(entry.signature());
        assertNull(entry.signatureNonce());
        assertNull(entry.signatureTimestampMs());
        assertNull(entry.signatureKeyVersion());
    }

    /**
     * The graceful resume used to ask for the summary projection — which drops the
     * dynamic-agent tracking keys — and never harvested the resumed run's cost, so
     * an agent created while resuming escaped the group's cleanup and the next
     * member's ceiling check saw a stale total. Both hold for a resume that pauses
     * again, too.
     */
    @Test
    void tryResolveMemberToolPause_recordsTrackingAndCost_ofTheResumedRun() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var contextBuilder = Mockito.mock(GroupContextBuilder.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN); // re-paused: falls back
        var step = new SimpleConversationMemorySnapshot.SimpleConversationStep();
        step.setConversationStep(new ArrayList<>(List.of(new SimpleConversationMemorySnapshot.ConversationStepData(
                MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("sub-agent-1"), null, null))));
        snapshot.setConversationSteps(new ArrayList<>(List.of(step)));
        snapshot.setConversationCost(1.5);
        doAnswer(inv -> {
            inv.getArgument(2, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).resumeConversation(anyString(), any(), any(), eq(true), eq(true), any());

        var executor = new MemberTurnExecutor(conversationService, Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), contextBuilder, Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");

        var entry = executor.tryResolveMemberToolPause(member(), gc, "conv-1", 5, 0,
                phase(PhaseType.OPINION), TranscriptEntryType.OPINION, null, "conv-key");

        assertNull(entry, "a re-paused resume still falls back to SKIP + cancel");
        assertTrue(gc.getCreatedAgentIds().contains("sub-agent-1"), "the resumed run's creation must reach the cleanup registry");
        assertEquals(1.5, gc.getMemberCosts().get("conv-key"), 1e-9, "the resumed run's spend is attributed to the turn's key");
        assertEquals(1.5, gc.getTotalCost(), 1e-9);
    }

    /**
     * The {@code groupTranscript} context a member's own workflow receives is the
     * transcript as {@link GroupSigningGuard#viewFor} lets that member see it — for
     * a member requiring peer verification, with unverified peer entries withheld —
     * never the raw transcript.
     */
    @Test
    void executeAgentTurn_groupTranscriptContext_isWhatTheSigningGuardLetsTheMemberSee() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        var sent = new InputData[1];
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

        var gc = newGc();
        gc.getTranscript().add(new TranscriptEntry("agent-b", "Agent B", "tampered opinion", 0, "P-OPINION",
                TranscriptEntryType.OPINION, Instant.now(), null, null));
        var placeholder = new TranscriptEntry("agent-b", "Agent B", "[withheld]", 0, "P-OPINION",
                TranscriptEntryType.OPINION, Instant.now(), GroupSigningGuard.WITHHELD_MARKER, null);
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        when(signingGuard.viewFor(eq(AGENT_A), eq(gc), any()))
                .thenReturn(new GroupSigningGuard.View(GroupSigningGuard.Requirement.REQUIRED, List.of(placeholder)));
        when(signingGuard.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var executor = new MemberTurnExecutor(conversationService, agentFactory, signingGuard, new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class), new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals(List.of(placeholder), sent[0].getContext().get("groupTranscript").getValue());
    }

    /**
     * The group route of the caller-token confused deputy: an editor's group around
     * an administrator's caller-token agent forwards what that agent fetched with
     * the next administrator's token. A member turn of a group no author saved
     * therefore starts and runs its conversation with the caller's credentials
     * withheld; a turn of an author's group does not.
     */
    @Test
    void executeAgentTurn_withholdsCredentialsUnlessAnAuthorSavedTheGroup() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        var withheldAtStart = new Boolean[1];
        var withheldAtSay = new Boolean[1];
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any())).thenAnswer(inv -> {
            withheldAtStart[0] = CallerIdentityContext.isCredentialsWithheld();
            return new IConversationService.ConversationResult("conv-1", null);
        });
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            withheldAtSay[0] = CallerIdentityContext.isCredentialsWithheld();
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        when(signingGuard.viewFor(eq(AGENT_A), any(), any()))
                .thenReturn(new GroupSigningGuard.View(GroupSigningGuard.Requirement.NOT_REQUIRED, List.of()));
        when(signingGuard.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var groups = Mockito.mock(GroupConversationService.class);
        var executor = new MemberTurnExecutor(conversationService, agentFactory, signingGuard, new GroupContextBuilder(null), groups,
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        when(groups.releasesCallerTokens(any(GroupConversation.class))).thenReturn(false);
        executor.executeAgentTurn(member(), newGc(), "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        assertEquals(Boolean.TRUE, withheldAtStart[0], "an editor's group: the member's conversation starts without credentials");
        assertEquals(Boolean.TRUE, withheldAtSay[0], "and its turn runs without them");
        assertFalse(CallerIdentityContext.isCredentialsWithheld(), "the thread is clean afterwards");

        when(groups.releasesCallerTokens(any(GroupConversation.class))).thenReturn(true);
        executor.executeAgentTurn(member(), newGc(), "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        assertEquals(Boolean.FALSE, withheldAtSay[0], "an author's group: the member carries the caller's credentials");
    }

    /**
     * Email plan v3 §5.3: the taint rides on every member turn, not only on the
     * member's first — a discussion tainted after its members started (continued
     * from a tainted turn) taints conversations an untainted round started.
     */
    @Test
    void executeAgentTurn_taintedDiscussion_taintsEveryMemberTurn() throws Exception {
        for (String origin : new String[]{TurnOrigin.EMAIL, TurnOrigin.FEED, null}) {
            var conversationService = Mockito.mock(IConversationService.class);
            var agentFactory = Mockito.mock(IAgentFactory.class);
            when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
            when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                    .thenReturn(new IConversationService.ConversationResult("conv-1", null));
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            InputData[] turnInput = new InputData[1];
            doAnswer(inv -> {
                turnInput[0] = inv.getArgument(6);
                inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
            var gc = newGc();
            gc.setOrigin(origin);
            var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                    new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                    new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

            executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

            assertEquals(origin, TurnOrigin.fromContext(turnInput[0].getContext()));
        }
    }

    /**
     * The email approval gate of a discussion a gated cadence started: on the
     * member's conversation start and on every turn, the later ones included.
     */
    @Test
    void executeAgentTurn_gatedDiscussion_gatesTheStartAndEveryTurn() throws Exception {
        for (Map<String, Object> gate : Arrays.asList(EmailApprovalGate.failClosedCarried(), null)) {
            var conversationService = Mockito.mock(IConversationService.class);
            var agentFactory = Mockito.mock(IAgentFactory.class);
            when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
            List<Map<String, Context>> starts = new ArrayList<>();
            when(conversationService.startConversation(any(), eq(AGENT_A), any(), any())).thenAnswer(inv -> {
                starts.add(inv.getArgument(3));
                return new IConversationService.ConversationResult("conv-1", null);
            });
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            List<Map<String, Context>> turns = new ArrayList<>();
            doAnswer(inv -> {
                turns.add(inv.getArgument(6, InputData.class).getContext());
                inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
            var gc = newGc();
            gc.setOrigin(TurnOrigin.EMAIL);
            gc.setEmailApprovalGate(gate);
            var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                    new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                    new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

            executor.executeAgentTurn(member(), gc, "one", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
            executor.executeAgentTurn(member(), gc, "two", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

            Object expected = gate == null ? null : EmailApprovalGate.startContextValue(gate).getValue();
            assertEquals(1, starts.size());
            assertEquals(2, turns.size());
            assertEquals(expected, gateIn(starts.get(0)), "the start");
            assertEquals(expected, gateIn(turns.get(0)), "the first turn");
            assertEquals(expected, gateIn(turns.get(1)), "a later turn");
        }
    }

    private static Object gateIn(Map<String, Context> context) {
        Context gate = context.get(EmailApprovalGate.CONTEXT_KEY);
        return gate == null ? null : gate.getValue();
    }

    /** A GROUP member's own discussion is created under its parent's gate. */
    @Test
    void executeGroupMemberTurn_gatedDiscussion_gatesTheNestedOne() throws Exception {
        for (Map<String, Object> gate : Arrays.asList(EmailApprovalGate.failClosedCarried(), null)) {
            var groupConversationService = Mockito.mock(GroupConversationService.class);
            var child = new GroupConversation();
            child.setId("sub-gc-1");
            child.setSynthesizedAnswer("Nested answer");
            List<Map<String, Object>> bound = new ArrayList<>();
            when(groupConversationService.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                    .thenAnswer(inv -> {
                        bound.add(EmailApprovalGate.discussionGate());
                        return child;
                    });
            var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                    new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null), groupConversationService,
                    new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setOrigin(TurnOrigin.EMAIL);
            gc.setEmailApprovalGate(gate);

            executor.executeAgentTurn(new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP), gc, "input",
                    protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

            assertEquals(Collections.singletonList(gate), bound);
            assertNull(EmailApprovalGate.discussionGate());
        }
    }

    /**
     * The same, on ONE discussion: a plain first round starts the member's
     * conversation; the discussion is then tainted (a continuation from a tainted
     * turn), and the second round's turn goes to that existing conversation with
     * the taint, without starting a new one.
     */
    @Test
    void executeAgentTurn_discussionTaintedAfterItsFirstRound_taintsTheExistingConversation() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        List<String> conversationIds = new ArrayList<>();
        List<InputData> inputs = new ArrayList<>();
        doAnswer(inv -> {
            conversationIds.add(inv.getArgument(2));
            inputs.add(inv.getArgument(6));
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        executor.executeAgentTurn(member(), gc, "round 1", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        gc.setOrigin(TurnOrigin.EMAIL);
        executor.executeAgentTurn(member(), gc, "round 2", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        verify(conversationService, times(1)).startConversation(any(), eq(AGENT_A), any(), any());
        assertEquals(2, inputs.size());
        assertEquals(conversationIds.get(0), conversationIds.get(1), "the second turn goes to the conversation the first started");
        assertNull(TurnOrigin.fromContext(inputs.get(0).getContext()), "the plain round");
        assertEquals(TurnOrigin.EMAIL, TurnOrigin.fromContext(inputs.get(1).getContext()), "the tainted round");
    }

    @Test
    void executeAgentTurn_taintedDiscussion_taintsTheMemberConversation() throws Exception {
        for (String origin : new String[]{TurnOrigin.EMAIL, TurnOrigin.FEED, null}) {
            var conversationService = Mockito.mock(IConversationService.class);
            var agentFactory = Mockito.mock(IAgentFactory.class);
            when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
            @SuppressWarnings("unchecked")
            Map<String, Context>[] startContext = new Map[1];
            when(conversationService.startConversation(any(), eq(AGENT_A), any(), any())).thenAnswer(inv -> {
                startContext[0] = inv.getArgument(3);
                return new IConversationService.ConversationResult("conv-1", null);
            });
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(ConversationState.READY);
            doAnswer(inv -> {
                inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
            var gc = newGc();
            gc.setOrigin(origin);
            var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                    new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                    new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

            executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

            assertEquals(origin, TurnOrigin.fromContext(startContext[0]));
        }
    }

    /**
     * A member whose peer-verification setting cannot be read, and was never read
     * on this node, does not take its turn: neither a fully withheld transcript
     * (wrong if it never asked for verification) nor an unverified one (wrong if it
     * did) is a fair basis for a reply that stays in the transcript.
     */
    @Test
    void executeAgentTurn_peerVerificationSettingUnknown_turnSkippedAndAgentNotAsked() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var gc = newGc();
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        when(signingGuard.viewFor(eq(AGENT_A), eq(gc), any()))
                .thenReturn(new GroupSigningGuard.View(GroupSigningGuard.Requirement.UNKNOWN, List.of()));
        var executor = new MemberTurnExecutor(conversationService, agentFactory, signingGuard, new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class), new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertTrue(entry.errorReason().contains("peer-verification setting"), entry.errorReason());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    /**
     * A first turn skipped because the member's peer-verification setting cannot be
     * read starts no member conversation. The discussion's attachments are shared
     * on a member's first turn only, and that is decided by whether its member
     * conversation exists, so starting one for a skipped turn would cost the member
     * the attachments for the rest of the discussion.
     */
    @Test
    void executeAgentTurn_firstTurnSkippedForAnUnknownSetting_theNextTurnStillGetsTheAttachments() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var signingGuard = Mockito.mock(GroupSigningGuard.class);
        when(signingGuard.viewFor(eq(AGENT_A), eq(gc), any())).thenReturn(
                new GroupSigningGuard.View(GroupSigningGuard.Requirement.UNKNOWN, List.of()),
                new GroupSigningGuard.View(GroupSigningGuard.Requirement.NOT_REQUIRED, List.of()));
        when(signingGuard.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        var facade = Mockito.mock(GroupConversationService.class);
        var executor = new MemberTurnExecutor(conversationService, agentFactory, signingGuard, new GroupContextBuilder(null), facade,
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var skipped = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertEquals(TranscriptEntryType.SKIPPED, skipped.type());
        verify(conversationService, never()).startConversation(any(), any(), any(), any());
        assertTrue(gc.getMemberConversationIds().isEmpty(), "no member conversation is recorded for a skipped turn");

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());
    }

    /**
     * Files handed to a discussion by delegate_to_group keep their hop state: every
     * member turn is given the consumed depth and the ceiling, so the member's
     * share policy does not start from 0 under its own limit.
     */
    @Test
    void executeAgentTurn_membersInheritTheFileHopState() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        var sent = new InputData[1];
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        gc.setInheritedShareDepth(1);
        gc.setInheritedShareDepthMax(2);
        var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals("1", sent[0].getContext().get("attachmentShareDepth").getValue());
        assertEquals("2", sent[0].getContext().get("attachmentShareDepthMax").getValue());

        // A file another member shared under a stricter limit tightens it, on every
        // later turn too.
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911"), "a.pdf", "application/pdf", 1,
                "sharer-conv", 2, 2);
        for (int turn = 0; turn < 2; turn++) {
            executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null,
                    null);
            assertEquals("2", sent[0].getContext().get("attachmentShareDepth").getValue());
            assertEquals("2", sent[0].getContext().get("attachmentShareDepthMax").getValue());
        }
    }

    /**
     * WP 3.4: the first turn is given the discussion's files; every later turn is
     * given the files other members shared since, and never the first-turn set
     * again.
     */
    @Test
    void executeAgentTurn_laterTurnsAreGivenTheFilesMembersSharedSince() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var facade = Mockito.mock(GroupConversationService.class);
        var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), facade, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());
        verify(facade, never()).deliverMemberShares(any(), any(), any(), any());

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());
        verify(facade).deliverMemberShares(eq(gc), eq("conv-1"), any(), any());
    }

    /**
     * A first turn marks as delivered only the shared files it was actually given:
     * one whose grant failed is skipped by the binder and stays owed.
     */
    @Test
    void executeAgentTurn_firstTurnMarksOnlyTheInjectedSharesAsDelivered() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var given = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var skipped = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c912");
        GroupAttachmentBinder.addMemberShare(gc, given, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        GroupAttachmentBinder.addMemberShare(gc, skipped, "b.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        // Only the first file is injected; the second grant "failed".
        doAnswer(inv -> {
            Map<String, Context> context = inv.getArgument(2);
            context.put("attachment_0", new Context(Context.ContextType.object, Map.of("storageRef", given.storageRef())));
            return null;
        }).when(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());
        var executor = new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), facade, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        var shares = gc.getMemberShares();
        assertTrue(shares.get(0).deliveredTo().contains("conv-1"), "the injected share is marked delivered");
        assertFalse(shares.get(1).deliveredTo().contains("conv-1"), "the skipped share stays owed");
    }

    private MemberTurnExecutor firstTurnExecutor(IConversationService conversationService, GroupConversationService facade) throws Exception {
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        return new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), facade, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
    }

    private static void injectBoth(GroupConversationService facade, GroupConversation gc, AttachmentSelector a, AttachmentSelector b) {
        doAnswer(inv -> {
            Map<String, Context> context = inv.getArgument(2);
            context.put("attachment_0", new Context(Context.ContextType.object, Map.of("storageRef", a.storageRef())));
            context.put("attachment_1", new Context(Context.ContextType.object, Map.of("storageRef", b.storageRef())));
            return null;
        }).when(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());
    }

    /**
     * A turn the member conversation rejects (it is awaiting a human) delivers
     * nothing: the shared files stay owed for a turn it accepts.
     */
    @Test
    void executeAgentTurn_aRejectedFirstTurnLeavesTheSharesOwed() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        doAnswer(inv -> {
            throw new ConversationAwaitingApprovalException("conv-1");
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var b = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c912");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        GroupAttachmentBinder.addMemberShare(gc, b, "b.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, b);

        firstTurnExecutor(conversationService, facade).executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null);

        assertFalse(gc.getMemberShares().get(0).deliveredTo().contains("conv-1"));
        assertFalse(gc.getMemberShares().get(1).deliveredTo().contains("conv-1"));
    }

    /**
     * Intake keeps only max-per-turn files: a first turn carrying more marks just
     * those, and the rest stay owed.
     */
    @Test
    void executeAgentTurn_firstTurnMarksNoMoreSharesThanIntakeAccepts() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var b = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c912");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        GroupAttachmentBinder.addMemberShare(gc, b, "b.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        when(facade.attachmentsMaxPerTurn()).thenReturn(1);
        injectBoth(facade, gc, a, b);

        firstTurnExecutor(conversationService, facade).executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null);

        assertTrue(gc.getMemberShares().get(0).deliveredTo().contains("conv-1"));
        assertFalse(gc.getMemberShares().get(1).deliveredTo().contains("conv-1"), "the file intake would drop stays owed");
    }

    /**
     * Intake counts every attachment entry against max-per-turn, URL entries
     * included: a shared file behind a URL entry that fills the cap is dropped by
     * intake and stays owed.
     */
    @Test
    void executeAgentTurn_aUrlEntryUsingTheCapLeavesTheSharedFileOwed() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        when(facade.attachmentsMaxPerTurn()).thenReturn(1);
        doAnswer(inv -> {
            Map<String, Context> context = inv.getArgument(2);
            context.put("attachment_0", new Context(Context.ContextType.object, Map.of("url", "https://example.org/x.pdf")));
            context.put("attachment_1", new Context(Context.ContextType.object, Map.of("storageRef", a.storageRef())));
            return null;
        }).when(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());

        firstTurnExecutor(conversationService, facade).executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null);

        assertFalse(gc.getMemberShares().get(0).deliveredTo().contains("conv-1"));
    }

    /**
     * A part of a file that fills the cap must not mark the whole-file share of the
     * same file as delivered.
     */
    @Test
    void executeAgentTurn_aPartDoesNotMarkTheWholeFileShareDelivered() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        String ref = "6560a1b2c3d4e5f6a7b8c911";
        var part = new AttachmentSelector(ref, "1-2", "page", null);
        var whole = AttachmentSelector.wholeFile(ref);
        GroupAttachmentBinder.addMemberShare(gc, part, "x.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        GroupAttachmentBinder.addMemberShare(gc, whole, "x.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        when(facade.attachmentsMaxPerTurn()).thenReturn(1);
        doAnswer(inv -> {
            Map<String, Context> context = inv.getArgument(2);
            context.put("attachment_0", new Context(Context.ContextType.object, Map.of("storageRef", ref, "pages", "1-2", "unit", "page")));
            context.put("attachment_1", new Context(Context.ContextType.object, Map.of("storageRef", ref)));
            return null;
        }).when(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any());

        firstTurnExecutor(conversationService, facade).executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null);

        assertTrue(gc.getMemberShares().get(0).deliveredTo().contains("conv-1"));
        assertFalse(gc.getMemberShares().get(1).deliveredTo().contains("conv-1"), "the whole file was not given");
    }

    /**
     * A queued turn that is skipped before it runs consumed nothing: the shares
     * stay owed.
     */
    @Test
    void executeAgentTurn_aSkippedQueuedTurnLeavesTheSharesOwed() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        // say returns at once and the turn is never processed: the handler is not
        // invoked.
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var b = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c912");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        GroupAttachmentBinder.addMemberShare(gc, b, "b.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, b);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null), facade,
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 1, 0);
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));

        executor.executeAgentTurn(member(), gc, "input", new ProtocolConfig(1, MemberFailurePolicy.SKIP, 0, MemberUnavailablePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null);

        assertFalse(gc.getMemberShares().get(0).deliveredTo().contains("conv-1"));
        assertFalse(gc.getMemberShares().get(1).deliveredTo().contains("conv-1"));
    }

    /**
     * A queued turn the conversation drops (onSkipped): the snapshot is an earlier
     * turn's, so no contribution is recorded and the shares stay owed.
     */
    @Test
    void executeAgentTurn_aTurnDroppedAsBusyRecordsNothingAndLeavesTheSharesOwed() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        skipEveryTurn(conversationService, ConversationState.IN_PROGRESS);
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, a);
        var executor = firstTurnExecutor(conversationService, facade);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNull(entry.content());
        assertEquals(MemberTurnExecutor.REASON_TURN_SKIPPED, entry.errorReason());
        assertFalse(gc.getMemberShares().getFirst().deliveredTo().contains("conv-1"));
    }

    @Test
    void executeAgentTurn_aTurnDroppedAsPausedCancelsThePauseAndNeverResumesIt() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        skipEveryTurn(conversationService, ConversationState.AWAITING_HUMAN);
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        GroupAttachmentBinder.addMemberShare(gc, a, "a.pdf", "application/pdf", 1, "sharer-conv", 1, 1);
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, a);
        var executor = firstTurnExecutor(conversationService, facade);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNull(entry.content());
        assertFalse(gc.getMemberShares().getFirst().deliveredTo().contains("conv-1"));
        verify(conversationService).cancelConversation(eq("conv-1"), any(), any());
        verify(conversationService, never()).resumeConversation(any(), any(), any(), any(), any(), any());
    }

    private static void skipEveryTurn(IConversationService conversationService, ConversationState state) throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(state);
        snapshot.setHitlPauseType("TOOL_CALL");
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onSkipped(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    /**
     * The conversation a member is replaced with receives what the ended one had
     * shared as another conversation's file, with that share's hop state.
     */
    @Test
    void executeAgentTurn_aReplacedConversationKeepsTheHopLimitOfItsEarlierShares() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var sent = new InputData[1];
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), eq("conv-1"), any(), any(), any(), any(), anyBoolean(), any());
        doThrow(new IConversationService.ConversationEndedException("ended"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");
        GroupAttachmentBinder.addMemberShare(gc, AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911"), "a.pdf", "application/pdf", 1,
                "conv-old", 1, 1);
        var executor = firstTurnExecutor(conversationService, Mockito.mock(GroupConversationService.class));

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals("1", sent[0].getContext().get("attachmentShareDepth").getValue());
        assertEquals("1", sent[0].getContext().get("attachmentShareDepthMax").getValue());
    }

    // =================================================================
    // member_tool_call (WS8a)
    // =================================================================

    private MemberTurnExecutor executorWhoseMemberCalls(String tool, ConversationResponseHandler[] seenHandler) throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            ConversationResponseHandler handler = inv.getArgument(8, ConversationResponseHandler.class);
            seenHandler[0] = handler;
            if (handler instanceof IConversationService.ToolCallObserving observing) {
                observing.toolCallObserver().accept(tool);
            }
            handler.onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        return new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
    }

    private GroupConversation newGc() {
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        return gc;
    }

    @Test
    void memberToolCall_reachesGroupListener_withNameOnly() throws Exception {
        var handler = new ConversationResponseHandler[1];
        var executor = executorWhoseMemberCalls("web_search", handler);
        var listener = Mockito.mock(GroupDiscussionEventListener.class);

        executor.executeAgentTurn(member(), newGc(), "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, listener, null);

        var captor = ArgumentCaptor.forClass(GroupConversationEventSink.MemberToolCallEvent.class);
        verify(listener).onMemberToolCall(captor.capture());
        assertEquals("gc-1", IConversationService.discussionTurnOf(handler[0]), "also through the observer");
        assertEquals(AGENT_A, captor.getValue().agentId());
        assertEquals("Agent A", captor.getValue().displayName());
        assertEquals("web_search", captor.getValue().tool());
        // No arguments can leak: the payload has exactly these three components.
        assertEquals(List.of("agentId", "displayName", "tool"),
                Arrays.stream(GroupConversationEventSink.MemberToolCallEvent.class.getRecordComponents()).map(c -> c.getName()).toList());
    }

    @Test
    void memberToolCall_nullListener_installsNoObserver() throws Exception {
        var handler = new ConversationResponseHandler[1];
        var executor = executorWhoseMemberCalls("web_search", handler);

        assertDoesNotThrow(() -> executor.executeAgentTurn(member(), newGc(), "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null));
        assertFalse(handler[0] instanceof IConversationService.ToolCallObserving, "no listener: the turn must not carry an observer");
        assertEquals("gc-1", IConversationService.discussionTurnOf(handler[0]), "the turn says which discussion it is taken for");
        assertFalse(IConversationService.isCadenceTurn(handler[0]), "an ordinary discussion");

        var cadence = newGc();
        cadence.setRequiresGroupLease(true);
        executor.executeAgentTurn(member(), cadence, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);
        assertTrue(IConversationService.isCadenceTurn(handler[0]), "a standing team's scheduled run");
    }

    @Test
    void memberToolCall_afterCancellation_isDropped() {
        var listener = Mockito.mock(GroupDiscussionEventListener.class);
        var cancellation = new GroupConversationService.MemberTurnCancellation();
        cancellation.cancel();

        MemberTurnExecutor.announceToolCall(member(), "web_search", listener, cancellation);

        verifyNoInteractions(listener);
    }

    @Test
    void memberToolCall_throwingListener_doesNotPropagate() {
        var listener = Mockito.mock(GroupDiscussionEventListener.class);
        doThrow(new IllegalStateException("sse closed")).when(listener).onMemberToolCall(any());

        assertDoesNotThrow(() -> MemberTurnExecutor.announceToolCall(member(), "web_search", listener, null));
    }

    @Test
    void constructedWithMockedCollaborators_doesNotThrow() {
        assertDoesNotThrow(this::executor);
    }

    // =================================================================
    // GroupCostLedger wiring (Wave 0, F5)
    // =================================================================

    @Test
    void executeAgentTurn_costTrackedInSnapshot_accumulatesIntoGroupConversation() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));

        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setConversationCost(0.07);

        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals(0.07, gc.getMemberCosts().get(AGENT_A));
        assertEquals(0.07, gc.getTotalCost());
    }

    /**
     * The member conversation's startup step can run an LLM task with creation
     * tools. Started without the group's policy in context, that step resolved the
     * permissive standalone default — the group's "no creation" did not apply.
     */
    @Test
    @SuppressWarnings("unchecked")
    void startMemberConversation_carriesTheGroupsDynamicAgentPolicy() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = newGc();
        gc.getCreatedAgentIds().add("made-earlier");

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        var contextCaptor = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq(AGENT_A), any(), contextCaptor.capture());
        Map<String, Context> startContext = contextCaptor.getValue();
        var policy = (AgentGroupConfiguration.DynamicAgentConfig) startContext.get("dynamicAgentConfig").getValue();
        assertFalse(policy.isEnabled(), "no group policy means explicitly disabled, not the standalone default");
        assertEquals(List.of("made-earlier"), startContext.get("dynamicCreatedAgentIds").getValue());
    }

    /**
     * An undeploy with endAllActiveConversations, or the idle sweep on a long
     * discussion, can end a member's private conversation mid-discussion. Retrying
     * it could never succeed and would fail the member for every remaining turn;
     * the member continues in a fresh conversation instead.
     */
    @Test
    void executeAgentTurn_endedPrivateConversation_continuesInAFreshOne() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-new", null));
        doThrow(new IConversationService.ConversationEndedException("ended"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        var answered = new SimpleConversationMemorySnapshot();
        answered.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(answered);
            return null;
        }).when(conversationService).say(any(), any(), eq("conv-new"), any(), any(), any(), any(), anyBoolean(), any());
        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class), new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNotEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertEquals("conv-new", gc.getMemberConversationIds().get(AGENT_A));
        verify(conversationService).say(any(), any(), eq("conv-new"), any(), any(), any(), any(), anyBoolean(), any());
    }

    /**
     * The fresh conversation reports its own running total, starting from zero,
     * under the same ledger key. Without banking the ended conversation's entry
     * first, that harvest replaced the member's whole earlier spend.
     */
    @Test
    void executeAgentTurn_endedPrivateConversation_keepsItsSpendInTheGroupTotal() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-new", null));
        doThrow(new IConversationService.ConversationEndedException("ended"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        var answered = new SimpleConversationMemorySnapshot();
        answered.setConversationState(ConversationState.READY);
        answered.setConversationCost(0.05);
        doAnswer(inv -> {
            inv.getArgument(8, IConversationService.ConversationResponseHandler.class).onComplete(answered);
            return null;
        }).when(conversationService).say(any(), any(), eq("conv-new"), any(), any(), any(), any(), anyBoolean(), any());
        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class), new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");
        // What the ended conversation had spent over its earlier turns.
        gc.getMemberCosts().put(AGENT_A, 0.30);
        gc.setTotalCost(0.30);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertEquals(0.30, gc.getMemberCosts().get(AGENT_A + ":conv-old"));
        assertEquals(0.05, gc.getMemberCosts().get(AGENT_A));
        assertEquals(0.35, gc.getTotalCost(), 1e-9);
    }

    /**
     * An executor for a member that already has {@code conv-old}; fresh
     * conversations are {@code conv-1}, {@code conv-2}, …
     */
    private MemberTurnExecutor executorWithEarlierConversation(IConversationService conversationService, GroupConversationService facade,
                                                               GroupConversation gc)
            throws Exception {
        var executor = firstTurnExecutor(conversationService, facade);
        var started = new AtomicInteger();
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenAnswer(inv -> new IConversationService.ConversationResult("conv-" + started.incrementAndGet(), null));
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");
        gc.getMemberCosts().put(AGENT_A, 0.30);
        gc.setTotalCost(0.30);
        return executor;
    }

    private static void answers(IConversationService conversationService, String conversationId, InputData[] sent) throws Exception {
        var answered = new SimpleConversationMemorySnapshot();
        answered.setConversationId(conversationId);
        answered.setConversationState(ConversationState.READY);
        answered.setConversationCost(0.05);
        doAnswer(inv -> {
            sent[0] = inv.getArgument(6);
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(answered);
            return null;
        }).when(conversationService).say(any(), any(), eq(conversationId), any(), any(), any(), any(), anyBoolean(), any());
    }

    /**
     * Somebody joined after the member's earlier turns: the turn runs in a fresh
     * conversation, given the files as a first turn is, and the earlier one stays
     * on the discussion with its spend.
     */
    @Test
    void executeAgentTurn_aHistoryMadeForTheStarterAlone_isLeftForAFreshConversation() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, a);
        var executor = executorWithEarlierConversation(conversationService, facade, gc);
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-old"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        var sent = new InputData[1];
        answers(conversationService, "conv-1", sent);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNotEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertEquals(Set.of("gc-1"), sent[0].getHistoryAudience(), "every member turn is held against the discussion's readers");
        assertTrue(sent[0].getContext().containsKey("groupTranscript"));
        assertTrue(sent[0].getContext().containsKey("attachment_0"), "files as on a first turn");
        assertEquals(Map.of(AGENT_A, "conv-1", AGENT_A + ":conv-old", "conv-old"), gc.getMemberConversationIds());
        assertEquals(0.30, gc.getMemberCosts().get(AGENT_A + ":conv-old"));
        assertEquals(0.35, gc.getTotalCost(), 1e-9);
    }

    @Test
    void replaceForFollowUp_keepsTheEarlierConversationAndGivesTheFilesAgain() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var a = AttachmentSelector.wholeFile("6560a1b2c3d4e5f6a7b8c911");
        var facade = Mockito.mock(GroupConversationService.class);
        injectBoth(facade, gc, a, a);
        var executor = executorWithEarlierConversation(conversationService, facade, gc);
        var context = new HashMap<String, Context>();

        assertEquals("conv-1", executor.replaceForFollowUp(gc, member(), "conv-old", context, new ArrayList<>()));

        assertTrue(context.containsKey("attachment_0"));
        assertEquals(Map.of(AGENT_A, "conv-1", AGENT_A + ":conv-old", "conv-old"), gc.getMemberConversationIds());
        assertEquals(0.30, gc.getMemberCosts().get(AGENT_A + ":conv-old"));
        assertFalse(gc.getMemberCosts().containsKey(AGENT_A), "the fresh one starts from nothing");
    }

    /** The person joins while the turn waits: refused later, continued the same. */
    @Test
    void executeAgentTurn_refusedWhileQueued_movesToAFreshConversationWithoutARetry() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        var refused = new SimpleConversationMemorySnapshot();
        refused.setConversationState(ConversationState.READY);
        refused.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null, "not run"));
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onSkipped(refused);
            return null;
        }).when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        answers(conversationService, "conv-1", new InputData[1]);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNotEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertEquals("conv-1", gc.getMemberConversationIds().get(AGENT_A));
    }

    private static SimpleConversationMemorySnapshot spent(String conversationId, double cost) {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationId(conversationId);
        snapshot.setConversationState(ConversationState.READY);
        snapshot.setConversationCost(cost);
        return snapshot;
    }

    /**
     * The first fresh conversation spent something while it was started and is
     * refused before any turn: counted once, beside the others.
     */
    @Test
    void executeAgentTurn_aFreshConversationRefusedBeforeAnyTurn_keepsWhatItsStartSpent() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        for (String refused : List.of("conv-old", "conv-1")) {
            doThrow(new IConversationService.ConversationHistoryAudienceException(refused))
                    .when(conversationService).say(any(), any(), eq(refused), any(), any(), any(), any(), anyBoolean(), any());
        }
        when(conversationService.readConversation(eq("conv-1"), any(), any(), any())).thenReturn(spent("conv-1", 0.02));
        answers(conversationService, "conv-2", new InputData[1]);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals(Map.of(AGENT_A + ":conv-old", 0.30, AGENT_A + ":conv-1", 0.02, AGENT_A, 0.05), gc.getMemberCosts());
        assertEquals(0.37, gc.getTotalCost(), 1e-9);
        verify(conversationService, never()).readConversation(eq("conv-old"), any(), any(), any());
    }

    /**
     * The start of the first fresh conversation created an agent and is refused
     * before any turn: the discussion knows the agent, so its clean-up covers it.
     */
    @Test
    void executeAgentTurn_aFreshConversationRefusedBeforeAnyTurn_keepsTheAgentsItsStartCreated() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        for (String refused : List.of("conv-old", "conv-1")) {
            doThrow(new IConversationService.ConversationHistoryAudienceException(refused))
                    .when(conversationService).say(any(), any(), eq(refused), any(), any(), any(), any(), anyBoolean(), any());
        }
        var step = new SimpleConversationMemorySnapshot.SimpleConversationStep();
        step.setConversationStep(new ArrayList<>(List.of(new SimpleConversationMemorySnapshot.ConversationStepData(
                MemoryKeys.DYNAMIC_CREATED_AGENT_IDS, List.of("agent-new"), null, null))));
        // A start that ran no priced model still created the agent.
        var detailed = spent("conv-1", 0.0);
        detailed.setConversationCost(null);
        detailed.setConversationSteps(new ArrayList<>(List.of(step)));
        // Only the detailed view carries the tracking.
        when(conversationService.readConversation(eq("conv-1"), eq(false), any(), any())).thenReturn(spent("conv-1", 0.02));
        when(conversationService.readConversation(eq("conv-1"), eq(true), any(), any())).thenReturn(detailed);
        answers(conversationService, "conv-2", new InputData[1]);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals(List.of("agent-new"), List.copyOf(gc.getCreatedAgentIds()));
    }

    @Test
    void executeAgentTurn_spendThatCannotBeRead_doesNotStopTheTurn() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        gc.getMemberCosts().clear();
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-old"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        when(conversationService.readConversation(any(), any(), any(), any())).thenThrow(new IllegalStateException("db"));
        answers(conversationService, "conv-1", new InputData[1]);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNotEquals(TranscriptEntryType.SKIPPED, entry.type());
    }

    /**
     * Somebody joined while the member's tool call waited: the paused turn ran for
     * the starter alone, so it is cancelled, not resumed into the discussion.
     */
    @Test
    void aPausedTurnMadeForTheStarterAlone_isNotResumedOnceOthersRead() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        pausesOnATool(conversationService);
        when(conversationService.memberHistoryIsNotFor("conv-old", "gc-1")).thenReturn(true);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertSkippedForReaders(entry);
        verify(conversationService, never()).resumeConversation(any(), any(), any(), any(), any(), any());
        verify(conversationService).cancelConversation("conv-old", ControlSignal.CANCEL_GRACEFUL, "system:group");
        // What the starter told it before is still written for them, while it is
        // paused.
        var order = Mockito.inOrder(conversationService);
        order.verify(conversationService).storeOwedMemories("conv-old");
        order.verify(conversationService).cancelConversation("conv-old", ControlSignal.CANCEL_GRACEFUL, "system:group");
    }

    private static void pausesOnATool(IConversationService conversationService) throws Exception {
        var paused = spent("conv-old", 0.30);
        paused.setConversationState(ConversationState.AWAITING_HUMAN);
        paused.setHitlPauseType("TOOL_CALL");
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(paused);
            return null;
        }).when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
    }

    private static void assertSkippedForReaders(TranscriptEntry entry) {
        assertEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertNull(entry.content());
        assertEquals(MemberTurnExecutor.REASON_SOMEBODY_JOINED, entry.errorReason());
    }

    /**
     * Somebody joined while the turn went on after the group's rejection: its
     * answer rests on the starter's history and is not used, its spend is booked.
     */
    @Test
    void theAnswerOfAResumedTurn_isNotUsedOnceSomebodyJoined() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        pausesOnATool(conversationService);
        var joined = new AtomicBoolean();
        when(conversationService.memberHistoryIsNotFor("conv-old", "gc-1")).thenAnswer(inv -> joined.get());
        var answer = spent("conv-old", 0.40);
        var output = new ConversationOutput();
        output.put("output", List.of("what the starter told me alone"));
        answer.setConversationOutputs(new ArrayList<>(List.of(output)));
        doAnswer(inv -> {
            joined.set(true);
            inv.getArgument(2, ConversationResponseHandler.class).onComplete(answer);
            return null;
        }).when(conversationService).resumeConversation(eq("conv-old"), any(), any(), any(), any(), any());
        var listener = Mockito.mock(GroupDiscussionEventListener.class);

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                listener, null);

        assertSkippedForReaders(entry);
        var event = ArgumentCaptor.forClass(GroupConversationEventSink.MemberPauseSkippedEvent.class);
        verify(listener).onMemberPauseSkipped(event.capture());
        assertTrue(event.getValue().toString().contains(MemberTurnExecutor.REASON_SOMEBODY_JOINED), "the discussion says why");
        assertEquals(0.40, gc.getMemberCosts().get(AGENT_A), 1e-9);
    }

    /** The check of the resume itself, right before the turn goes on. */
    @Test
    void aResumeRefusedForTheReaders_isSkippedWithTheReason() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        pausesOnATool(conversationService);
        var refused = new SimpleConversationMemorySnapshot();
        refused.setConversationState(ConversationState.EXECUTION_INTERRUPTED);
        refused.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null, "not for the readers"));
        doAnswer(inv -> {
            inv.getArgument(2, ConversationResponseHandler.class).onSkipped(refused);
            return null;
        }).when(conversationService).resumeConversation(eq("conv-old"), any(), any(), any(), any(), any());

        assertSkippedForReaders(executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null, null));
    }

    /** A replaced conversation has no next turn that would write what it owes. */
    @Test
    void executeAgentTurn_aReplacedConversation_writesTheMemoriesItOwes() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-old"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        answers(conversationService, "conv-1", new InputData[1]);

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        verify(conversationService).storeOwedMemories("conv-old");
        verify(conversationService, never()).storeOwedMemories("conv-1");
    }

    @Test
    void aPausedFollowUpMadeForTheStarterAlone_isNotResumedOnceOthersRead() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        when(conversationService.memberHistoryIsNotFor("conv-old", "gc-1")).thenReturn(true);

        assertSkippedForReaders(executor.rejectFollowUpToolPause(member(), gc, "conv-old", 1, phase(PhaseType.OPINION)));

        verify(conversationService, never()).resumeConversation(any(), any(), any(), any(), any(), any());
    }

    @Test
    void executeAgentTurn_everyConversationRefused_isAFailureAfterTwoFreshOnes() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var gc = newGc();
        var executor = executorWithEarlierConversation(conversationService, Mockito.mock(GroupConversationService.class), gc);
        doThrow(new IConversationService.ConversationHistoryAudienceException("any"))
                .when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());

        var entry = executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertNull(entry.content());
        verify(conversationService, times(MemberTurnExecutor.MAX_REFUSED_HISTORIES)).startConversation(any(), eq(AGENT_A), any(), any());
        assertEquals(Set.of("conv-old", "conv-1", "conv-2"), Set.copyOf(gc.getMemberConversationIds().values()), "none is lost to the clean-up");
    }

    @Test
    void executeAgentTurn_freshConversationEndingToo_isAFailureNotALoop() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-new", null));
        doThrow(new IConversationService.ConversationEndedException("ended"))
                .when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        var executor = new MemberTurnExecutor(conversationService, agentFactory,
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                Mockito.mock(GroupConversationService.class), new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 0);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");

        var entry = executor.executeAgentTurn(member(), gc, "input", new ProtocolConfig(60, MemberFailurePolicy.SKIP, 0,
                MemberUnavailablePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals(TranscriptEntryType.SKIPPED, entry.type());
        verify(conversationService, times(1)).startConversation(any(), eq(AGENT_A), any(), any());
    }

    @Test
    void executeGroupMemberTurn_rollsUpChildDiscussionCost() throws Exception {
        var groupConversationService = Mockito.mock(GroupConversationService.class);
        var subConversation = new GroupConversation();
        subConversation.setId("sub-gc-1");
        subConversation.setSynthesizedAnswer("Nested answer");
        subConversation.setTotalCost(0.42);
        // The nested overload — I1 added the inherited-cost-ceiling parameter, the
        // parent discussion's id rides along as the source its attachments' storageRefs
        // must be readable from, and K8 the parent's control token and remaining turns.
        when(groupConversationService.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                .thenReturn(subConversation);

        var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                groupConversationService, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);

        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var groupMember = new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP);

        var entry = executor.executeAgentTurn(groupMember, gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertEquals("Nested answer", entry.content());
        // Attribution is keyed per child discussion (agentId:childId) so a member's
        // later children add to — rather than replace — its earlier ones.
        assertEquals(0.42, gc.getMemberCosts().get("sub-group-1:sub-gc-1"));
        assertEquals(0.42, gc.getTotalCost());
    }

    @Test
    void executeGroupMemberTurn_startsTheChildDiscussionFromThisOne() throws Exception {
        var groupConversationService = Mockito.mock(GroupConversationService.class);
        var subConversation = new GroupConversation();
        subConversation.setId("sub-gc-1");
        subConversation.setSynthesizedAnswer("Nested answer");
        var startedFrom = new AtomicReference<String>();
        when(groupConversationService.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                .thenAnswer(inv -> {
                    // What the service records on the child it creates: its human members
                    // count among the child's audience.
                    startedFrom.set(DiscussionAudience.startedFrom());
                    return subConversation;
                });
        var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                groupConversationService, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");

        executor.executeAgentTurn(new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP), gc, "input",
                protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        assertEquals("gc-1", startedFrom.get());
        assertNull(DiscussionAudience.startedFrom(), "the binding ends with the call");
    }

    @Test
    void executeGroupMemberTurn_closesTheChildDiscussionAfterReadingItsAnswer() throws Exception {
        var groupConversationService = Mockito.mock(GroupConversationService.class);
        var subConversation = new GroupConversation();
        subConversation.setId("sub-gc-1");
        subConversation.setState(GroupConversationState.COMPLETED);
        subConversation.setSynthesizedAnswer("Nested answer");
        when(groupConversationService.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                .thenReturn(subConversation);
        // A child that cannot be closed must not fail the parent's turn.
        when(groupConversationService.closeNestedGroupConversation(eq("sub-gc-1"), any(), any())).thenThrow(new RuntimeException("store down"));

        var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                groupConversationService, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var groupMember = new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP);

        var entry = executor.executeAgentTurn(groupMember, gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null,
                null, null);

        assertEquals("Nested answer", entry.content());
        // Nothing else ever closed a nested child: its dynamic agents stayed deployed,
        // and it stayed open to a continuation outside the team budget.
        // The automatic close carries the child's artifacts to this, the live
        // parent, named after the GROUP member; the REST and MCP close deletes them.
        verify(groupConversationService).closeNestedGroupConversation("sub-gc-1", gc, "Sub Group");
        verify(groupConversationService, never()).closeGroupConversation("sub-gc-1");
    }

    /**
     * Only a child that completed hands its artifacts up: a failed one is closed
     * with no parent, so its partial work is removed with it instead of appearing
     * as an ordinary artifact of the parent.
     */
    @Test
    void executeGroupMemberTurn_aFailedChildCarriesNoArtifactsUp() throws Exception {
        var groupConversationService = Mockito.mock(GroupConversationService.class);
        var subConversation = new GroupConversation();
        subConversation.setId("sub-gc-1");
        subConversation.setState(GroupConversationState.FAILED);
        when(groupConversationService.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                .thenReturn(subConversation);

        var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null),
                groupConversationService, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = new GroupConversation();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var groupMember = new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP);

        executor.executeAgentTurn(groupMember, gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.OPINION), null, null, null);

        verify(groupConversationService).closeNestedGroupConversation("sub-gc-1", null, "Sub Group");
        verify(groupConversationService, never()).closeNestedGroupConversation(any(), eq(gc), any());
    }

    /**
     * I6 defense in depth: the phase loops intercept HUMAN speakers BEFORE this
     * method and pause the discussion — any caller reaching it with a human
     * (convergence judge, dissent round, task-force wave, nested group) is an
     * automated context that cannot pause, and gets a SKIPPED entry instead of an
     * attempted LLM call against a person.
     */
    @Test
    void executeAgentTurn_humanMember_skippedInAutomatedContexts() throws Exception {
        var gc = new GroupConversation();
        gc.startHumanMemberRecord();
        gc.setId("gc-1");
        gc.setGroupId("group-1");
        var human = new GroupMember("h-1", "Hannah", 1, null, MemberType.HUMAN);

        var entry = executor().executeAgentTurn(human, gc, "input", protocol(MemberFailurePolicy.SKIP), 0,
                phase(PhaseType.OPINION), null, null);

        assertEquals(TranscriptEntryType.SKIPPED, entry.type());
        assertEquals("h-1", entry.speakerAgentId());
        assertEquals("Hannah", entry.speakerDisplayName());
        assertTrue(entry.errorReason().contains("Human member"), entry.errorReason());
        // the GDPR export reads this reason back as evidence of a person
        assertTrue(entry.errorReason().startsWith(HumanTurnSkipReasons.AUTOMATED_TURN), entry.errorReason());
        assertTrue(HumanTurnSkipReasons.isHumanSkipReason(entry.errorReason()));
        assertEquals(List.of("h-1"), gc.getHumanMemberIds());
    }

    // =================================================================
    // WP 3.1 — a task turn's file parts
    // =================================================================

    private static final AttachmentSelector TASK_PART = new AttachmentSelector("6560a1b2c3d4e5f6a7b8c9d0", "4-7", "u2", "0123456789abcdef");

    /**
     * A member that answers every turn, in {@code conv-1} unless the gc names
     * another.
     */
    private MemberTurnExecutor answeringExecutor(GroupConversationService facade, IConversationService conversationService)
            throws Exception {
        var agentFactory = Mockito.mock(IAgentFactory.class);
        when(agentFactory.getLatestReadyAgent(any(), eq(AGENT_A))).thenReturn(Mockito.mock(IAgent.class));
        when(conversationService.startConversation(any(), eq(AGENT_A), any(), any()))
                .thenReturn(new IConversationService.ConversationResult("conv-1", null));
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.READY);
        doAnswer(inv -> {
            inv.getArgument(8, ConversationResponseHandler.class).onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
        return new MemberTurnExecutor(conversationService, agentFactory, new GroupSigningGuard(null, null, "default"),
                new GroupContextBuilder(null), facade, new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
    }

    @Test
    void taskTurn_onALaterTurn_isGivenTheTasksParts_andNotTheDiscussionsFiles() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        var executor = answeringExecutor(facade, Mockito.mock(IConversationService.class));
        var gc = newGc();
        gc.getMemberConversationIds().put(AGENT_A, "conv-1");

        executor.executeTaskTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null, null,
                List.of(TASK_PART));

        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any(), eq(List.of(TASK_PART)));
        verify(facade, never()).grantAndInjectAttachments(any(), any(), any());
    }

    @Test
    void taskTurn_withAPartThatCouldNotBeDelivered_failsInsteadOfRunningOnASubset() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        when(facade.grantAndInjectAttachments(any(), any(), any(), any())).thenReturn(1);
        var conversationService = Mockito.mock(IConversationService.class);
        var executor = answeringExecutor(facade, conversationService);
        var gc = newGc();
        gc.getMemberConversationIds().put(AGENT_A, "conv-1");

        var entry = executor.executeTaskTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null,
                null, List.of(TASK_PART));

        assertEquals(GroupConversation.TurnOutcome.FAILED, entry.outcome());
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void taskTurn_asTheMembersFirstTurn_isStillGivenOnlyTheTasksParts() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        var executor = answeringExecutor(facade, Mockito.mock(IConversationService.class));
        var gc = newGc();

        executor.executeTaskTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null, null,
                List.of(TASK_PART));

        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any(), eq(List.of(TASK_PART)));
        verify(facade, never()).grantAndInjectAttachments(any(), any(), any());
    }

    @Test
    void ordinaryTurn_aLaterTurn_isGivenNothing_asBefore() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        var executor = answeringExecutor(facade, Mockito.mock(IConversationService.class));
        var gc = newGc();
        gc.getMemberConversationIds().put(AGENT_A, "conv-1");

        executor.executeAgentTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null, null, null);

        verify(facade, never()).grantAndInjectAttachments(any(), any(), any());
        verify(facade, never()).grantAndInjectAttachments(any(), any(), any(), any());
    }

    @Test
    void taskTurn_inAFreshConversationAfterTheOldOneEnded_isGivenTheTasksPartsAgain() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        var conversationService = Mockito.mock(IConversationService.class);
        var executor = answeringExecutor(facade, conversationService);
        doThrow(new IConversationService.ConversationEndedException("ended"))
                .when(conversationService).say(any(), any(), eq("conv-old"), any(), any(), any(), any(), anyBoolean(), any());
        var gc = newGc();
        gc.getMemberConversationIds().put(AGENT_A, "conv-old");

        executor.executeTaskTurn(member(), gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null, null,
                List.of(TASK_PART));

        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-old"), any(), eq(List.of(TASK_PART)));
        verify(facade).grantAndInjectAttachments(eq(gc), eq("conv-1"), any(), eq(List.of(TASK_PART)));
        verify(facade, never()).grantAndInjectAttachments(any(), any(), any());
    }

    @Test
    void taskTurn_withoutParts_isRefused() {
        assertThrows(IllegalArgumentException.class, () -> executor().executeTaskTurn(member(), newGc(), "input",
                protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null, null, List.of()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void taskTurn_ofAGroupMember_handsTheSubGroupTheTasksParts_notTheDiscussionsFiles() throws Exception {
        var facade = Mockito.mock(GroupConversationService.class);
        var subConversation = new GroupConversation();
        subConversation.setId("sub-gc-1");
        subConversation.setSynthesizedAnswer("Nested answer");
        when(facade.discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), any(), any(), eq("gc-1"), any(), any()))
                .thenReturn(subConversation);
        var executor = new MemberTurnExecutor(Mockito.mock(IConversationService.class), Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null), facade,
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = newGc();
        gc.setAttachments(List.of(new Attachment("application/pdf", "report.pdf", 100, TASK_PART.storageRef()),
                new Attachment("application/pdf", "appendix.pdf", 100, "6560a1b2c3d4e5f6a7b8c9d1")));
        var groupMember = new GroupMember("sub-group-1", "Sub Group", 1, null, MemberType.GROUP);

        var entry = executor.executeTaskTurn(groupMember, gc, "input", protocol(MemberFailurePolicy.SKIP), 0, phase(PhaseType.EXECUTE), null,
                null, List.of(TASK_PART));

        assertEquals("Nested answer", entry.content());
        ArgumentCaptor<List<Attachment>> handed = ArgumentCaptor.forClass(List.class);
        verify(facade).discussNested(eq("sub-group-1"), any(), any(), anyInt(), any(), handed.capture(), any(), eq("gc-1"), any(), any());
        assertEquals(1, handed.getValue().size(), "only the task's part");
        Attachment part = handed.getValue().getFirst();
        assertEquals(TASK_PART.storageRef(), part.getStorageRef());
        assertEquals("report.pdf", part.getFileName());
        assertEquals("4-7", part.getMetadata().get(AttachmentSelector.META_PAGES));
        assertEquals("u2", part.getMetadata().get(AttachmentSelector.META_UNIT));
    }

    /**
     * A follow-up stores its discussion right after the rejection: a resume that
     * outlasts the wait is stopped, and what it spent is booked first.
     */
    @Test
    void rejectFollowUpToolPause_timedOutResume_isStoppedAndItsSpendBooked() throws Exception {
        var conversationService = Mockito.mock(IConversationService.class);
        var handler = new ConversationResponseHandler[1];
        Mockito.doAnswer(inv -> {
            handler[0] = inv.getArgument(2);
            return null;
        }).when(conversationService).resumeConversation(anyString(), any(), any(), any(), any(), any());
        var stopped = new SimpleConversationMemorySnapshot();
        stopped.setConversationCost(0.25);
        when(conversationService.cancelConversation(eq("conv-1"), any(), eq("system:group"))).thenAnswer(inv -> {
            // The stop is cooperative: the run settles a little later, on its own thread.
            CompletableFuture.delayedExecutor(300, TimeUnit.MILLISECONDS).execute(() -> handler[0].onComplete(stopped));
            return null;
        });
        var executor = new MemberTurnExecutor(conversationService, Mockito.mock(IAgentFactory.class),
                new GroupSigningGuard(null, null, "default"), new GroupContextBuilder(null), Mockito.mock(GroupConversationService.class),
                new SimpleMeterRegistry().counter("test.member.pause.skipped"), 180, 2);
        var gc = newGc();
        gc.setRequiresGroupLease(true);

        assertNull(executor.rejectFollowUpToolPause(member(), gc, "conv-1", 1, phase(PhaseType.OPINION)));

        assertFalse(IConversationService.isCadenceTurn(handler[0]),
                "somebody's follow-up to a finished cadence run is their turn, although the discussion keeps the run's marks");
        assertEquals(0.25, gc.getMemberCosts().get(member().agentId()), 1e-9);
    }
}
