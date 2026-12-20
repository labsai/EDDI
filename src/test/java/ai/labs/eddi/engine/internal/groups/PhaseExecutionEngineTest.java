/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ContextScope;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DiscussionPhase;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.GroupMember;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.PhaseType;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberFailurePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.ProtocolConfig.MemberUnavailablePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.OptionsSource;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TiePolicy;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.TurnOrder;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteConfig;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.VoteMethod;
import ai.labs.eddi.configs.groups.model.DiscussionStylePresets;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.Dissent;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntry;
import ai.labs.eddi.configs.groups.model.GroupConversation.TranscriptEntryType;
import ai.labs.eddi.configs.groups.model.SharedTaskList;
import ai.labs.eddi.configs.groups.model.SharedTaskList.ChapterTask;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskItem;
import ai.labs.eddi.configs.groups.model.SharedTaskList.TaskStatus;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Focused unit tests for {@link PhaseExecutionEngine}, extracted from
 * {@code GroupConversationService} during the Wave R (R1 step 5) refactor.
 * Mocks {@link MemberTurnExecutor} and {@link GroupContextBuilder} rather than
 * constructing real ones — their own behavior is covered by their dedicated
 * test classes; these tests verify the phase-execution turn-order logic
 * (sequential budget/ordering, parallel fan-out/fan-in, peer-targeted
 * self-exclusion) in isolation.
 *
 * @author tests
 */
class PhaseExecutionEngineTest {

    private static final String GROUP_ID = "group-1";

    private MemberTurnExecutor memberTurnExecutor;
    private GroupContextBuilder contextBuilder;

    private PhaseExecutionEngine engine() {
        memberTurnExecutor = mock(MemberTurnExecutor.class);
        // As for a member that does not sign: the entry comes back as it went in.
        when(memberTurnExecutor.sign(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        contextBuilder = mock(GroupContextBuilder.class);
        // The 10-ARG overload (I9 added window + gc, I8's review round added
        // retroConfig) — the only one PhaseExecutionEngine calls. Stubbing a
        // shorter one left every turn running with a null input, so a regression
        // that dropped the phase rendering entirely and passed the raw question
        // through would not have failed a single test here.
        when(contextBuilder.buildPhaseInput(any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenReturn("rendered-input");
        return new PhaseExecutionEngine(memberTurnExecutor, contextBuilder,
                Executors.newVirtualThreadPerTaskExecutor(), new CallerIdentityContext(null, null));
    }

    private GroupMember member(String id) {
        return new GroupMember(id, id, 1, null);
    }

    private DiscussionPhase phase(TurnOrder turnOrder) {
        return new DiscussionPhase("P", PhaseType.OPINION, "ALL", turnOrder, ContextScope.FULL, false, null, 1, false);
    }

    private ProtocolConfig protocol() {
        return new ProtocolConfig(5, MemberFailurePolicy.SKIP, 0, MemberUnavailablePolicy.SKIP);
    }

    private GroupConversation gc() {
        var g = new GroupConversation();
        g.setId("gc-1");
        g.setGroupId(GROUP_ID);
        return g;
    }

    private TranscriptEntry opinionEntry(String agentId) {
        return new TranscriptEntry(agentId, agentId, "said something", 0, "P", TranscriptEntryType.OPINION, Instant.now(), null, null);
    }

    @Test
    void sequentialPhase_visitsEachSpeaker_inOrder_untilBudgetExhausted() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var speakers = List.of(member("a"), member("b"), member("c"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), speakers, phase(TurnOrder.SEQUENTIAL), protocol(), "Q?", 0, null,
                turnCounter, 2);

        // maxTurns=2 caps it at the first two speakers, in order — and the cut is
        // recorded (K3), so a discussion stopped by the cap says so
        assertEquals(3, gc.getTranscript().size());
        assertTrue(gc.getTranscript().get(2).errorReason().startsWith(TurnBudget.CUT_NOTE_PREFIX));
        assertEquals("a", gc.getTranscript().get(0).speakerAgentId());
        assertEquals("b", gc.getTranscript().get(1).speakerAgentId());
        assertEquals(2, turnCounter.get());
        // eq("rendered-input"), not any(), in the INPUT position. Every verification
        // here used any() there, so nothing observed what the member was actually
        // prompted with — an implementation that skipped GroupContextBuilder and
        // passed the raw question through (no role, no transcript scope, no debate
        // framing) passed this whole class.
        verify(memberTurnExecutor, times(2))
                .executeAgentTurn(any(), eq(gc), eq("rendered-input"), any(), eq(0), any(), isNull(), isNull());
    }

    @Test
    void sequentialPhase_zeroBudget_noTurnsRun() throws Exception {
        var engine = engine();
        var gc = gc();

        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), List.of(member("a")), phase(TurnOrder.SEQUENTIAL), protocol(), "Q?", 0,
                null, new AtomicInteger(0), 0);

        assertTrue(TurnBudget.wasCut(gc), "the cut speaker is noted (K3)");
        assertEquals(1, gc.getTranscript().size());
        verifyNoInteractions(memberTurnExecutor);
    }

    @Test
    void sequentialPhase_withStartSpeakerIdx_resumesOnlyRemainingSpeakers() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var speakers = List.of(member("a"), member("b"), member("c"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        // F2: a pause bookmarked speaker index 1 ("b") — resume must skip "a"
        // entirely (already spoke before the pause) and run only "b" and "c".
        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), speakers, phase(TurnOrder.SEQUENTIAL), protocol(), "Q?", 0, null,
                turnCounter, 10, 1);

        assertEquals(2, gc.getTranscript().size());
        assertEquals("b", gc.getTranscript().get(0).speakerAgentId());
        assertEquals("c", gc.getTranscript().get(1).speakerAgentId());
        assertEquals(2, turnCounter.get());
        verify(memberTurnExecutor, never()).executeAgentTurn(argThat(m -> "a".equals(m.agentId())), any(), any(), any(), anyInt(), any(), any(),
                any());
    }

    @Test
    void sequentialPhase_startSpeakerIdxAtOrBeyondSize_clampsToNoTurns() throws Exception {
        var engine = engine();
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        // F2 Javadoc contract: an out-of-range offset (config edited to remove
        // members while paused) clamps to speakers.size() — zero turns, not an
        // IndexOutOfBoundsException. GroupHitlCoordinator's drift guard is what
        // is meant to catch this before it gets here; this only proves the
        // fallback itself is safe.
        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), List.of(member("a"), member("b")), phase(TurnOrder.SEQUENTIAL),
                protocol(), "Q?", 0, null, turnCounter, 10, 5);

        assertTrue(gc.getTranscript().isEmpty());
        assertEquals(0, turnCounter.get());
        verifyNoInteractions(memberTurnExecutor);
    }

    // =================================================================
    // I6 — human member turns
    // =================================================================

    private GroupMember human(String id) {
        return new GroupMember(id, "Human " + id, 5, null, AgentGroupConfiguration.MemberType.HUMAN);
    }

    @Test
    void sequentialPhase_humanSpeaker_pausesWithRenderedPromptAndAbsoluteIndex() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var speakers = List.of(member("a"), human("h"), member("c"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        var pause = assertThrows(PhaseExecutionEngine.HumanTurnRequired.class,
                () -> engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), speakers, phase(TurnOrder.SEQUENTIAL),
                        protocol(), "Q?", 0, null, turnCounter, 10));

        assertEquals("h", pause.member().agentId());
        assertEquals(1, pause.speakerIdx(), "the index into the phase's resolved speaker list — the resume bookmark");
        assertEquals("rendered-input", pause.renderedPrompt(), "the human sees exactly what an agent speaker would");
        assertFalse(pause.parallel());
        assertEquals(1, gc.getTranscript().size(), "the agent BEFORE the human spoke");
        assertEquals(1, turnCounter.get(), "the human's own turn is accounted by the pause commit, not the loop");
        // The speaker after the human never ran — the pause ends the leg.
        verify(memberTurnExecutor, times(1)).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any());
    }

    @Test
    void sequentialPhase_turnBudgetExhaustedBeforeHuman_noPause() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var turnCounter = new AtomicInteger(0);

        // Budget of 1: the agent takes it; the human's turn is no longer owed —
        // an exhausted budget must not park the discussion on a human.
        engine.executeSequentialPhase(gc(), new AgentGroupConfiguration(), List.of(member("a"), human("h")),
                phase(TurnOrder.SEQUENTIAL), protocol(), "Q?", 0, null, turnCounter, 1);

        assertEquals(1, turnCounter.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void parallelPhase_humansPromptedAfterFanOut_blindToTheBatch() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var speakers = List.of(member("a"), human("h"), member("b"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        var pause = assertThrows(PhaseExecutionEngine.HumanTurnRequired.class,
                () -> engine.executeParallelPhase(gc, new AgentGroupConfiguration(), speakers, phase(TurnOrder.PARALLEL),
                        protocol(), "Q?", 0, null, turnCounter, 10));

        assertTrue(pause.parallel());
        assertEquals(0, pause.speakerIdx(), "the index into the phase's HUMAN-ONLY sublist");
        assertEquals(2, gc.getTranscript().size(), "both agents fanned out and completed first");
        assertEquals(2, turnCounter.get(), "agent turns are counted; the human's comes with the pause commit");
        // Blindness: the human's prompt renders from the PRE-fan-out snapshot.
        var transcriptCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(contextBuilder).buildPhaseInput(any(), argThat(m -> "h".equals(m.agentId())), any(),
                transcriptCaptor.capture(), anyInt(), any(), any(), any(), any(), any());
        assertTrue(transcriptCaptor.getValue().isEmpty(),
                "a 'parallel' (independent) round must stay independent — the human must not read the batch's answers");
    }

    @Test
    void parallelPhase_resumeHumanTail_allAnswered_completesWithoutReRunningFanOut() throws Exception {
        var engine = engine();
        var gc = gc();
        gc.getTranscript().add(opinionEntry("a")); // the fan-out's pre-pause output

        engine.executeParallelPhase(gc, new AgentGroupConfiguration(), List.of(member("a"), human("h")),
                phase(TurnOrder.PARALLEL), protocol(), "Q?", 0, null, new AtomicInteger(2), 10, 1);

        verifyNoInteractions(memberTurnExecutor);
        assertEquals(1, gc.getTranscript().size(), "no re-run, no duplicate agent entries");
    }

    @Test
    @SuppressWarnings("unchecked")
    void parallelPhase_resumeHumanTail_nextHumanPauses_blindToThePhase() throws Exception {
        var engine = engine();
        var gc = gc();
        gc.getTranscript().add(opinionEntry("a")); // phaseIndex 0 — this phase's entry

        var pause = assertThrows(PhaseExecutionEngine.HumanTurnRequired.class,
                () -> engine.executeParallelPhase(gc, new AgentGroupConfiguration(),
                        List.of(member("a"), human("h1"), human("h2")),
                        phase(TurnOrder.PARALLEL), protocol(), "Q?", 0, null, new AtomicInteger(2), 10, 1));

        assertEquals("h2", pause.member().agentId());
        assertEquals(1, pause.speakerIdx());
        verifyNoInteractions(memberTurnExecutor);
        var transcriptCaptor = org.mockito.ArgumentCaptor.forClass(List.class);
        verify(contextBuilder).buildPhaseInput(any(), argThat(m -> "h2".equals(m.agentId())), any(),
                transcriptCaptor.capture(), anyInt(), any(), any(), any(), any(), any());
        assertTrue(transcriptCaptor.getValue().isEmpty(),
                "the resumed human prompt excludes this phase's entries entirely — the blindness bound survives the pause");
    }

    // =================================================================
    // I1 — cost ceiling gates
    // =================================================================

    private ProtocolConfig protocolWithCeiling(double ceiling) {
        return new ProtocolConfig(5, MemberFailurePolicy.SKIP, 0, MemberUnavailablePolicy.SKIP, 50, ceiling, null);
    }

    @Test
    void sequentialPhase_ceilingAlreadyExceeded_runsNoTurns() throws Exception {
        var engine = engine();
        var gc = gc();
        gc.setTotalCost(5.0);
        var turnCounter = new AtomicInteger(0);

        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), List.of(member("a"), member("b")), phase(TurnOrder.SEQUENTIAL),
                protocolWithCeiling(1.0), "Q?", 0, null, turnCounter, 10);

        verifyNoInteractions(memberTurnExecutor);
        assertEquals(0, turnCounter.get(), "a turn blocked by the ceiling must not consume turn budget either");
        assertEquals(1, gc.getTranscript().size(), "exactly one SKIPPED entry — the loop breaks, it does not re-check per speaker");
        assertEquals(TranscriptEntryType.SKIPPED, gc.getTranscript().get(0).type());
    }

    @Test
    void sequentialPhase_ceilingExceededMidPhase_stopsAtThatSpeaker() throws Exception {
        var engine = engine();
        var gc = gc();
        // Each turn pushes the running total up; the ceiling trips before speaker 3.
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> {
                    gc.setTotalCost(gc.getTotalCost() + 0.6);
                    return opinionEntry(((GroupMember) inv.getArgument(0)).agentId());
                });
        var turnCounter = new AtomicInteger(0);

        engine.executeSequentialPhase(gc, new AgentGroupConfiguration(), List.of(member("a"), member("b"), member("c")),
                phase(TurnOrder.SEQUENTIAL), protocolWithCeiling(1.0), "Q?", 0, null, turnCounter, 10);

        // a runs (cost 0 -> 0.6), b runs (0.6 <= 1.0, cost -> 1.2), c is blocked (1.2 >
        // 1.0)
        verify(memberTurnExecutor, times(2)).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any());
        assertEquals(2, turnCounter.get());
        var lastEntry = gc.getTranscript().get(gc.getTranscript().size() - 1);
        assertEquals(TranscriptEntryType.SKIPPED, lastEntry.type());
        assertTrue(lastEntry.errorReason().contains("Cost ceiling reached"));
    }

    @Test
    void parallelPhase_ceilingAlreadyExceeded_dispatchesNoBatch() throws Exception {
        var engine = engine();
        var gc = gc();
        gc.setTotalCost(5.0);
        var turnCounter = new AtomicInteger(0);

        engine.executeParallelPhase(gc, new AgentGroupConfiguration(), List.of(member("a"), member("b")), phase(TurnOrder.PARALLEL),
                protocolWithCeiling(1.0), "Q?", 0, null, turnCounter, 10);

        verifyNoInteractions(memberTurnExecutor);
        assertEquals(0, turnCounter.get());
        assertEquals(1, gc.getTranscript().size());
        assertEquals(TranscriptEntryType.SKIPPED, gc.getTranscript().get(0).type());
    }

    @Test
    void peerTargetedPhase_ceilingAlreadyExceeded_runsNoTurns() throws Exception {
        var engine = engine();
        var gc = gc();
        gc.setTotalCost(5.0);
        var a = member("a");
        var b = member("b");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(a, b));
        var turnCounter = new AtomicInteger(0);

        engine.executePeerTargetedPhase(gc, config, List.of(a, b), phase(TurnOrder.SEQUENTIAL), protocolWithCeiling(1.0), "Q?", 0, null,
                turnCounter, 10);

        verifyNoInteractions(memberTurnExecutor);
        assertEquals(0, turnCounter.get());
    }

    @Test
    void parallelPhase_allSpeakers_produceEntries() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any()))
                .thenAnswer(inv -> opinionEntry(((GroupMember) inv.getArgument(0)).agentId()));
        var speakers = List.of(member("a"), member("b"), member("c"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        engine.executeParallelPhase(gc, new AgentGroupConfiguration(), speakers, phase(TurnOrder.PARALLEL), protocol(), "Q?", 0, null, turnCounter,
                10);

        assertEquals(3, gc.getTranscript().size());
        assertEquals(3, turnCounter.get());
        var speakerIds = gc.getTranscript().stream().map(TranscriptEntry::speakerAgentId).sorted().toList();
        assertEquals(List.of("a", "b", "c"), speakerIds);
    }

    @Test
    void parallelPhase_zeroRemainingBudget_noop() throws Exception {
        var engine = engine();
        var gc = gc();
        var turnCounter = new AtomicInteger(5);

        engine.executeParallelPhase(gc, new AgentGroupConfiguration(), List.of(member("a")), phase(TurnOrder.PARALLEL), protocol(), "Q?", 0, null,
                turnCounter, 5);

        assertTrue(TurnBudget.wasCut(gc), "the cut speaker is noted (K3)");
        assertEquals(1, gc.getTranscript().size());
        verifyNoInteractions(memberTurnExecutor);
    }

    @Test
    void peerTargetedPhase_excludesSelf_targetsEveryOtherConfiguredMember() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any()))
                .thenAnswer(inv -> new TranscriptEntry(((GroupMember) inv.getArgument(0)).agentId(), ((GroupMember) inv.getArgument(0)).agentId(),
                        "said something", 0, "P", TranscriptEntryType.OPINION, Instant.now(), null, (String) inv.getArgument(6)));
        var a = member("a");
        var b = member("b");
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(a, b));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        engine.executePeerTargetedPhase(gc, config, List.of(a, b), phase(TurnOrder.SEQUENTIAL), protocol(), "Q?", 0, null, turnCounter, 10);

        // a→b and b→a: 2 turns, never a speaker targeting themselves
        assertEquals(2, gc.getTranscript().size());
        assertEquals("b", gc.getTranscript().get(0).targetAgentId());
        assertEquals("a", gc.getTranscript().get(1).targetAgentId());
    }

    // =================================================================
    // I3 — recordDebateVerdict
    // =================================================================

    private DiscussionPhase judgmentPhase(String inputTemplate) {
        return new DiscussionPhase("Judgment", PhaseType.SYNTHESIS, "MODERATOR", TurnOrder.SEQUENTIAL,
                ContextScope.FULL, false, inputTemplate, 1, false);
    }

    private GroupConversation gcWithSynthesis(String content) {
        var gc = gc();
        gc.getTranscript().add(new TranscriptEntry("judge", "Judge", content, 1, "Judgment",
                TranscriptEntryType.SYNTHESIS, Instant.now(), null, null));
        return gc;
    }

    private AgentGroupConfiguration debateConfig() {
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(new GroupMember("pro", "Pro", 1, "PRO"), new GroupMember("con", "Con", 2, "CON")));
        return config;
    }

    private List<GroupMember> judgeAsSpeaker() {
        return List.of(new GroupMember("mod", "Moderator", 0, "MODERATOR"));
    }

    /** Makes the engine's shared predicate report a debate judgment. */
    private void stubIsJudgment(boolean value) {
        when(contextBuilder.isDebateJudgment(any(), any(), any(), anyInt(), any())).thenReturn(value);
    }

    @Test
    void recordDebateVerdict_afterAJudgment_populatesTheDecision() {
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("""
                {"winner": "CON", "scores": {"PRO": 4, "CON": 9}, "reasoning": "PRO cited nothing."}""");

        assertTrue(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));

        assertEquals(DecisionType.VERDICT, gc.getDecision().type());
        assertEquals("CON", gc.getDecision().winner());
    }

    @Test
    void recordDebateVerdict_notAJudgment_writesNoDecisionAtAll() {
        // The engine must not record a "failed parse" for a synthesis that was
        // never asked to produce JSON — that would put a NONE verdict on every
        // ordinary discussion and make a real parse failure indistinguishable.
        var engine = engine();
        stubIsJudgment(false);
        var gc = gcWithSynthesis("Both sides made good points.");

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));

        assertNull(gc.getDecision());
    }

    @Test
    void recordDebateVerdict_asksThePredicateWithTheResolvedSynthesizerAndRoster() {
        // The whole point of taking speakers + config rather than re-deriving: this
        // call must see exactly what buildPhaseInput saw, or the two can disagree
        // about whether a verdict was ever requested.
        var engine = engine();
        stubIsJudgment(false);
        var config = debateConfig();
        var speakers = judgeAsSpeaker();
        var gc = gcWithSynthesis("prose");

        engine.recordDebateVerdict(gc, config, judgmentPhase(null), 1, speakers);

        verify(contextBuilder).isDebateJudgment(any(), eq(speakers.get(0)), eq(gc.getTranscript()), eq(1), eq(config.getMembers()));
    }

    @Test
    void recordDebateVerdict_unparseableJudgment_recordsNoneAndKeepsTheText() {
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("I award this to PRO, narrowly.");

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()),
                "a failed parse is not a verdict");

        assertEquals(DecisionType.NONE, gc.getDecision().type());
        assertEquals("I award this to PRO, narrowly.", gc.getDecision().raw());
    }

    @Test
    void recordDebateVerdict_preservesDissentsAlreadyRecorded() {
        // Ordering insurance: the dissent round normally runs after this, but if a
        // config ever produces dissents first they must not be dropped by the
        // verdict replacing the record wholesale.
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("""
                {"winner": "PRO"}""");
        var dissent = new Dissent("a", "A", "I disagree");
        gc.setDecision(new DecisionRecord(DecisionType.NONE, null, null, null,
                List.of(dissent), "dissent-round", "Judgment", null));

        engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker());

        assertEquals(DecisionType.VERDICT, gc.getDecision().type());
        assertEquals(List.of(dissent), gc.getDecision().dissents());
    }

    @Test
    void recordDebateVerdict_noSynthesisEntry_writesNoDecision() {
        // A synthesizer that was skipped, errored, or ran out of turn budget leaves
        // nothing to judge. Recording a phantom NONE record here would also flip
        // recordDissents onto its merge-onto-existing branch.
        var engine = engine();
        stubIsJudgment(true);
        var gc = gc();

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));

        assertNull(gc.getDecision());
    }

    @Test
    void recordDebateVerdict_blankSynthesis_writesNoDecision() {
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("   ");

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));

        assertNull(gc.getDecision());
    }

    @Test
    void recordDebateVerdict_noSpeakers_stillAsksThePredicateWithANullSpeaker() {
        var engine = engine();
        stubIsJudgment(false);
        var gc = gcWithSynthesis("prose");

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, List.of()));

        verify(contextBuilder).isDebateJudgment(any(), isNull(), any(), anyInt(), any());
    }

    // =================================================================
    // Branch review — recruits must be first-class in roster-keyed paths
    // =================================================================

    @Test
    void dissentRound_includesRecruitedMembers() throws Exception {
        // A recruit could speak in every phase but was structurally unable to
        // register a minority view, because runDissentRound read the CONFIG roster
        // rather than the effective one. That is the single thing the minority
        // report exists to capture.
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenAnswer(inv -> new TranscriptEntry(((GroupMember) inv.getArgument(0)).agentId(),
                        ((GroupMember) inv.getArgument(0)).agentId(), "I disagree", 1, "Judgment",
                        TranscriptEntryType.OPINION, Instant.now(), null, null));
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(member("configured")));
        var gc = gcWithSynthesis("A synthesis everyone reacts to.");
        gc.addDynamicMember(new GroupMember("recruit", "Recruit", Integer.MAX_VALUE, null));

        int dissents = engine.runDissentRound(gc, config, judgmentPhase(null), protocol(), 1,
                List.of(member("synthesizer")), null, new AtomicInteger(0), 10);

        assertEquals(2, dissents, "the recruit gets a dissent turn like any other member");
        assertTrue(gc.getTranscript().stream()
                .anyMatch(e -> e.type() == TranscriptEntryType.DISSENT && "recruit".equals(e.speakerAgentId())));
    }

    /**
     * The signature covers the entry type, so a dissent is signed as a DISSENT
     * rather than carrying the signature its reply got as the turn's own type.
     */
    @Test
    void dissentRound_theDissentIsSignedAsADissent() throws Exception {
        var engine = engine();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenReturn(new TranscriptEntry("critic", "Critic", "I disagree", 1, "Judgment", TranscriptEntryType.SYNTHESIS,
                        Instant.now(), null, null, "reply-sig", "reply-nonce", 1L, 1, 1));
        var signed = new TranscriptEntry("critic", "Critic", "I disagree", 1, "Judgment", TranscriptEntryType.DISSENT, Instant.now(), null,
                null, "dissent-sig", "dissent-nonce", 2L, 1, 1);
        when(memberTurnExecutor.sign(any(), argThat(e -> e != null && e.type() == TranscriptEntryType.DISSENT))).thenReturn(signed);
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(member("critic")));
        var gc = gcWithSynthesis("A synthesis everyone reacts to.");

        engine.runDissentRound(gc, config, judgmentPhase(null), protocol(), 1, List.of(member("synthesizer")), null,
                new AtomicInteger(0), 10);

        var dissent = gc.getTranscript().stream().filter(e -> e.type() == TranscriptEntryType.DISSENT).findFirst().orElseThrow();
        assertSame(signed, dissent);
    }

    @Test
    void aLaterRoundNeverAdoptsAnEarlierRoundsConclusion() {
        // Round 2 of a DEBATE whose judge fails (undeployed, timed out, abstained,
        // or the cost ceiling fired) leaves a SKIPPED entry with null content. An
        // unscoped scan then found ROUND 1's judgment and recorded it as round 2's
        // verdict, ran the dissent round against round 1's conclusion, and reported
        // COMPLETED with an answer to a question round 2 never answered.
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("""
                {"winner": "PRO", "scores": {"PRO": 9, "CON": 2}}""");
        // A continuation begins here: everything above belongs to round 1.
        gc.setRound(2);
        gc.setRoundStartTranscriptIndex(gc.getTranscript().size());
        gc.getTranscript().add(new TranscriptEntry(null, "System", null, 1, "Judgment",
                TranscriptEntryType.SKIPPED, Instant.now(), "Timeout", null));

        assertFalse(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));

        assertNull(gc.getDecision(), "round 1's verdict must not be reported as round 2's");
    }

    @Test
    void aFirstRoundStillSeesItsOwnSynthesis() {
        // roundStartTranscriptIndex is 0 for a first round, i.e. the whole
        // transcript — the scoping must not break the ordinary case.
        var engine = engine();
        stubIsJudgment(true);
        var gc = gcWithSynthesis("""
                {"winner": "CON", "scores": {"PRO": 3, "CON": 8}}""");

        assertTrue(engine.recordDebateVerdict(gc, debateConfig(), judgmentPhase(null), 1, judgeAsSpeaker()));
        assertEquals("CON", gc.getDecision().winner());
    }

    @Test
    void peerTargetedDenominatorMatchesTheLoopEvenWithARecruit() {
        // executePeerTargetedPhase iterates config.getMembers() for TARGETS while
        // speakers come from the recruit-inclusive roster. Passing the recruit
        // roster as targets made the denominator 4x4-4=12 where the loop runs
        // 4x3-3=9, so I4's unanimous-abstention exit became arithmetically
        // unreachable for any peer-targeted phase once a recruit existed.
        var config = new AgentGroupConfiguration();
        config.setMembers(List.of(member("a"), member("b"), member("c")));
        var gc = gc();
        gc.addDynamicMember(new GroupMember("recruit", "Recruit", Integer.MAX_VALUE, null));
        var speakers = List.of(member("a"), member("b"), member("c"), member("recruit"));
        var phase = new DiscussionPhase("P", PhaseType.CRITIQUE, "ALL", TurnOrder.SEQUENTIAL,
                ContextScope.FULL, true, null, 1, false, null, true);

        // 9 abstentions is what the loop actually produces; the exit must fire on it.
        var entries = new ArrayList<TranscriptEntry>();
        for (int i = 0; i < 9; i++) {
            entries.add(new TranscriptEntry("a", "a", null, 0, "P", TranscriptEntryType.ABSTAINED, Instant.now(), null, null));
        }

        var outcome = engine().checkConvergence(gc, config, phase, protocol(), 0, 0, speakers, entries, null, null,
                new AtomicInteger(0), 10);

        assertFalse(outcome.isContinue(), "every scheduled turn abstained — the phase must stop");
    }

    // =================================================================
    // I14 review round 1 — the moderator tiebreak is budget-gated
    // =================================================================

    private DiscussionPhase votePhase() {
        var voteConfig = new VoteConfig(VoteMethod.MAJORITY, OptionsSource.EXPLICIT,
                List.of("Adopt PostgreSQL", "Stay on MongoDB"), 0.5, Map.of(), false, TiePolicy.MODERATOR_DECIDES);
        return new DiscussionPhase("Ballot", PhaseType.VOTE, "ALL", TurnOrder.PARALLEL, ContextScope.NONE,
                false, null, 1, false, null, false, voteConfig);
    }

    private TranscriptEntry voteEntry(String agentId, String json) {
        return new TranscriptEntry(agentId, agentId, json, 0, "Ballot", TranscriptEntryType.VOTE, Instant.now(), null, null);
    }

    @Test
    void voteTiebreak_turnBudgetExhausted_keepsNoDecision_andSpendsNothing() throws Exception {
        var engine = engine();
        var config = new AgentGroupConfiguration();
        config.setModeratorAgentId("mod");
        var ballots = List.of(
                voteEntry("a", "{\"vote\": \"Adopt PostgreSQL\"}"),
                voteEntry("b", "{\"vote\": \"Stay on MongoDB\"}"));
        var turnCounter = new AtomicInteger(5);

        engine.recordVoteDecision(gc(), config, votePhase(), protocol(), 0, ballots,
                List.of(member("a"), member("b")), null, turnCounter, 5);

        verify(memberTurnExecutor, never()).executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any());
        assertEquals(5, turnCounter.get(), "a blocked tiebreak must not consume a turn");
    }

    @Test
    void voteTiebreak_withinBudget_countsItsTurn_andCarriesTheLosersDissent() throws Exception {
        var engine = engine();
        var config = new AgentGroupConfiguration();
        config.setModeratorAgentId("mod");
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any(), any()))
                .thenReturn(voteEntry("mod", "Adopt PostgreSQL"));
        var ballots = List.of(
                voteEntry("a", "{\"vote\": \"Adopt PostgreSQL\", \"statement\": \"pgvector\"}"),
                voteEntry("b", "{\"vote\": \"Stay on MongoDB\", \"statement\": \"migration risk is real\"}"));
        var gc = gc();
        var turnCounter = new AtomicInteger(0);

        engine.recordVoteDecision(gc, config, votePhase(), protocol(), 0, ballots,
                List.of(member("a"), member("b")), null, turnCounter, 10);

        assertEquals(1, turnCounter.get(), "the tiebreak is a real LLM turn and must be counted");
        DecisionRecord decision = gc.getDecision();
        assertEquals(DecisionType.VOTE, decision.type());
        assertEquals("Adopt PostgreSQL", decision.winner());
        assertEquals(VoteTallyEngine.METHOD_TIEBREAK, decision.method());
        // The review defect: reusing the unresolved record's empty dissent list
        // dropped the minority report for exactly the closest votes.
        assertEquals(1, decision.dissents().size(), "the losing side's statement must survive the tiebreak");
        assertEquals("migration risk is real", decision.dissents().get(0).position());
    }

    @Test
    void setDecisionCarryingDissents_mergesEarlierAndNewDissents() {
        // M-G3: a vote carrying its own minority report used to REPLACE the dissents
        // an earlier dissent round recorded, instead of adding to them.
        var gc = new GroupConversation();
        var earlier = new Dissent("a", "A", "The timeline is unrealistic");
        gc.setDecision(new DecisionRecord(DecisionType.NONE, null, null, null, List.of(earlier), "dissent-round",
                "Dissent", null));
        var fromVote = new Dissent("b", "B", "Hold it");

        PhaseExecutionEngine.setDecisionCarryingDissents(gc, new DecisionRecord(DecisionType.VOTE, "Ship it wins",
                "Ship it", Map.of(), List.of(fromVote, earlier), "vote", "Ballot", null));

        assertEquals(DecisionType.VOTE, gc.getDecision().type());
        assertEquals(List.of(earlier, fromVote), gc.getDecision().dissents(),
                "earlier dissents first, the vote's added, an identical one kept once");
    }

    // ==================== WP 3.3 — the ordered merge at its call sites
    // ====================

    /**
     * A discussion whose latest chapter batch holds two completed chapters, filed
     * out of document order (u2 first), so only a merge that sorts by the document
     * gets u1 first.
     */
    private GroupConversation gcWithChapters() {
        var list = new SharedTaskList();
        for (String[] t : new String[][]{{"t2", "u2 — Risks", "Risks summary"}, {"t1", "u1 — Intro", "Intro summary"}}) {
            list.addTask(new TaskItem(t[0], t[1], "Summarize", TaskStatus.ASSIGNED, "a", "a", List.of(), null, null, false, 0, Instant.now(),
                    null, null, null));
            list.startTask(t[0]);
            list.completeTask(t[0], t[2]);
        }
        int batch = list.nextChapterBatch();
        list.markChapter("t1", ChapterTask.filed(batch, 0, "u1", "Intro", "1-4", "0123456789abcdef"));
        list.markChapter("t2", ChapterTask.filed(batch, 1, "u2", "Risks", "5-8", "0123456789abcdef"));
        var g = gc();
        g.setTaskList(list);
        return g;
    }

    private DiscussionPhase synthesis(TurnOrder turnOrder) {
        return new DiscussionPhase("S", PhaseType.SYNTHESIS, "ALL", turnOrder, ContextScope.FULL, false, null, 1, false);
    }

    /** Records every member turn's input, on either executeAgentTurn overload. */
    private List<String> recordInputs() throws Exception {
        List<String> inputs = new CopyOnWriteArrayList<>();
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any())).thenAnswer(inv -> {
            inputs.add(inv.getArgument(2));
            return opinionEntry(((GroupMember) inv.getArgument(0)).agentId());
        });
        when(memberTurnExecutor.executeAgentTurn(any(), any(), any(), any(), anyInt(), any(), any(), any(), any())).thenAnswer(inv -> {
            inputs.add(inv.getArgument(2));
            return opinionEntry(((GroupMember) inv.getArgument(0)).agentId());
        });
        return inputs;
    }

    private static void assertOrderedMerge(String input) {
        int u1 = input.indexOf("[u1 'Intro', p.1–4]");
        int u2 = input.indexOf("[u2 'Risks', p.5–8]");
        assertTrue(u1 >= 0 && u2 > u1, "the chapters in document order:\n" + input);
        // Each chapter's summary sits under its own heading, before the next one.
        int intro = input.indexOf("Intro summary", u1);
        int risks = input.indexOf("Risks summary", u2);
        assertTrue(intro > u1 && intro < u2, "the Intro summary between its heading and the next:\n" + input);
        assertTrue(risks > u2, "the Risks summary after its heading:\n" + input);
        assertFalse(input.contains("rendered-input"), "the ordered merge replaces the default synthesis prompt:\n" + input);
    }

    @Test
    void sequentialSynthesis_overChapters_readsThemInDocumentOrder() throws Exception {
        var engine = engine();
        List<String> inputs = recordInputs();

        engine.executeSequentialPhase(gcWithChapters(), new AgentGroupConfiguration(), List.of(member("mod")), synthesis(TurnOrder.SEQUENTIAL),
                protocol(), "Q?", 1, null, new AtomicInteger(), 5);

        assertEquals(1, inputs.size());
        assertOrderedMerge(inputs.getFirst());
    }

    @Test
    void parallelSynthesis_overChapters_readsThemInDocumentOrder() throws Exception {
        var engine = engine();
        List<String> inputs = recordInputs();

        engine.executeParallelPhase(gcWithChapters(), new AgentGroupConfiguration(), List.of(member("a"), member("b")),
                synthesis(TurnOrder.PARALLEL), protocol(), "Q?", 1, null, new AtomicInteger(), 5);

        assertEquals(2, inputs.size());
        inputs.forEach(PhaseExecutionEngineTest::assertOrderedMerge);
    }

    @Test
    void synthesisWithoutChapters_keepsTheRenderedInput() throws Exception {
        var engine = engine();
        List<String> inputs = recordInputs();

        engine.executeSequentialPhase(gc(), new AgentGroupConfiguration(), List.of(member("mod")), synthesis(TurnOrder.SEQUENTIAL), protocol(),
                "Q?", 1, null, new AtomicInteger(), 5);

        assertEquals(List.of("rendered-input"), inputs);
    }
}
