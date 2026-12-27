/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import static org.mockito.Mockito.reset;
import ai.labs.eddi.engine.memory.model.ConversationState;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.when;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertNull;
import java.util.HashMap;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.Deployment.Environment;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Finding F18 (follow-up): the delegation-depth guardrail was inert in
 * production. The hop count only rode on the callee's {@code startConversation}
 * context, which {@code Conversation.init()} materializes on step <b>0</b> —
 * but the delegated message is processed on the <b>next</b> step, so
 * {@code AgentOrchestrator.resolveDelegationDepth} read nothing and every
 * delegated agent resolved depth 0. The depth must ride on every per-turn
 * {@link InputData} too, exactly as {@code GroupConversationService} does for
 * {@code groupDepth}.
 * <p>
 * The end-to-end half of this — replaying the callee's memory and resolving the
 * depth back out of it — lives in
 * {@code AgentOrchestratorBuiltInToolWiringTest}, where the package-private
 * resolver is visible.
 */
@DisplayName("ConverseWithAgentTool — delegation depth reaches the turn that processes the message")
class ConverseWithAgentToolDepthPropagationTest {

    private IConversationService conversationService;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        // A supplied conversationId is ownership-checked before it is driven; these
        // tests continue conversations the bound user owns.
        var ownSnapshot = new ConversationMemorySnapshot();
        ownSnapshot.setUserId("user-1");
        ownSnapshot.setAgentId("agent-b");
        lenient().when(conversationService.getConversationMemorySnapshot(anyString())).thenReturn(ownSnapshot);
        lenient().when(conversationService.startConversation(any(), anyString(), any(), any()))
                .thenReturn(new ConversationResult("conv-b", null));
        lenient().doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    private static DynamicAgentConfig permissive() {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowDelegation(true);
        return config;
    }

    private InputData capturedInputData() throws Exception {
        ArgumentCaptor<InputData> captor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService).say(eq(Environment.production), anyString(), anyString(),
                anyBoolean(), anyBoolean(), any(), captor.capture(), anyBoolean(), any());
        return captor.getValue();
    }

    @Test
    @DisplayName("the message turn carries the hop count, not just the conversation start")
    void depthRidesOnThePerTurnInputData() throws Exception {
        var tool = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 1);

        tool.converseWithAgent("agent-b", "hello", null);

        Map<String, Context> turnContext = capturedInputData().getContext();
        assertNotNull(turnContext, "the say turn carried no context at all — the callee resolves depth 0");
        Context depth = turnContext.get(ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH);
        assertNotNull(depth, "delegationDepth missing from the message turn");
        assertEquals("2", String.valueOf(depth.getValue()));
    }

    @Test
    @DisplayName("an A2A mark stored after the tool was assembled still rides on the delegated turn")
    void peerMarkIsReadAtDelegationTime() throws Exception {
        boolean[] marked = {false};
        var tool = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 1).markPeerOrigin(() -> marked[0]);
        marked[0] = true;

        tool.converseWithAgent("agent-b", "hello", null);

        assertNotNull(capturedInputData().getContext().get(A2AConversations.CONTEXT_PEER));
    }

    @Test
    @DisplayName("continuing an existing conversation also carries the hop count")
    void depthRidesOnAMultiTurnFollowUp() throws Exception {
        var tool = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 2);

        tool.converseWithAgent("agent-b", "follow-up", "conv-existing");

        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
        Context depth = capturedInputData().getContext().get(ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH);
        assertNotNull(depth, "a follow-up turn used to send no depth at all");
        assertEquals("3", String.valueOf(depth.getValue()));
    }

    @Test
    @DisplayName("the start context keeps carrying the hop count too")
    void depthStillRidesOnTheStartContext() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0)
                .converseWithAgent("agent-b", "hi", null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> captor = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(eq(Environment.production), eq("agent-b"), eq("user-1"), captor.capture());

        Context depth = captor.getValue().get(ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH);
        assertNotNull(depth);
        assertEquals("1", String.valueOf(depth.getValue()));
    }

    @Test
    @DisplayName("a null config means permissive defaults, as the javadoc promises — not refuse-everything")
    void nullConfigIsPermissiveNotDisabled() throws Exception {
        var tool = new ConverseWithAgentTool(conversationService, "user-1", null, 0);

        String result = tool.converseWithAgent("agent-b", "hello", null);

        assertTrue(result.contains("conv-b"), "a null config must behave like the two-arg constructor: " + result);
        verify(conversationService).startConversation(any(), eq("agent-b"), eq("user-1"), any());
    }

    @Test
    @DisplayName("a null config is still bounded by the DynamicAgentConfig depth default")
    void nullConfigStillEnforcesDepth() throws Exception {
        var tool = new ConverseWithAgentTool(conversationService, "user-1", null, 3);

        String result = tool.converseWithAgent("agent-b", "hello", null);

        assertTrue(result.contains("Maximum delegation depth"), result);
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("an inherited chain ceiling below the delegate's own limit applies, and is passed on")
    void inheritedCeilingIsEnforcedAndPropagated() throws Exception {
        var generous = permissive();
        generous.setMaxDelegationDepth(5);

        // The originator capped the chain at 1; one hop has happened.
        String refused = new ConverseWithAgentTool(conversationService, "user-1", generous, 1, null, 1)
                .converseWithAgent("agent-b", "hello", null);
        assertTrue(refused.contains("Maximum delegation depth (1)"), refused);
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());

        // Under the ceiling: the strictest limit rides on to the next hop.
        new ConverseWithAgentTool(conversationService, "user-1", generous, 0, null, 2).converseWithAgent("agent-b", "hi", null);
        Context ceiling = capturedInputData().getContext().get(ConverseWithAgentTool.CONTEXT_DELEGATION_DEPTH_MAX);
        assertNotNull(ceiling);
        assertEquals("2", String.valueOf(ceiling.getValue()));
    }

    @Test
    @DisplayName("an inherited ceiling cannot raise the delegate's own limit")
    void inheritedCeilingNeverRaisesTheLimit() throws Exception {
        var strict = permissive();
        strict.setMaxDelegationDepth(1);

        String refused = new ConverseWithAgentTool(conversationService, "user-1", strict, 1, null, 10)
                .converseWithAgent("agent-b", "hello", null);

        assertTrue(refused.contains("Maximum delegation depth (1)"), refused);
    }

    @Test
    @DisplayName("a delegation from an A2A peer's conversation marks the child as a peer on the start and the turn")
    void peerMarkRidesOnStartAndTurn() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).markPeerOrigin(() -> true)
                .converseWithAgent("agent-b", "hi", null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> captor = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(eq(Environment.production), eq("agent-b"), eq("user-1"), captor.capture());
        assertTrue(A2AConversations.isPeerContext(captor.getValue()));
        assertTrue(A2AConversations.isPeerContext(capturedInputData().getContext()));
    }

    @Test
    @DisplayName("a peer's delegation into an existing conversation stores the mark before the message is sent")
    void continuedConversationIsMarkedBeforeTheTurn() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).markPeerOrigin(() -> true)
                .converseWithAgent("agent-b", "hi", "conv-own");

        InOrder order = inOrder(conversationService);
        order.verify(conversationService).markA2aPeer("conv-own");
        order.verify(conversationService).say(any(), eq("agent-b"), eq("conv-own"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
    }

    @Test
    @DisplayName("the same user's conversation with another agent is refused: not marked, nothing sent")
    void anotherAgentsConversationIsNeitherMarkedNorSent() throws Exception {
        String result = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).markPeerOrigin(() -> true)
                .converseWithAgent("agent-c", "hi", "conv-own");

        assertTrue(result.contains("is not a conversation with agent 'agent-c'"), result);
        verify(conversationService, never()).markA2aPeer(anyString());
        verify(conversationService, never()).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
    }

    @Test
    @DisplayName("a peer mark that cannot be stored sends nothing")
    void nothingIsSentWithoutTheMark() throws Exception {
        doThrow(new IllegalStateException("store down")).when(conversationService).markA2aPeer("conv-own");

        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).markPeerOrigin(() -> true)
                .converseWithAgent("agent-b", "hi", "conv-own");

        verify(conversationService, never()).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(),
                any());
    }

    @Test
    @DisplayName("an ordinary conversation's delegation into an existing one stores no mark")
    void noStoredMarkWithoutAPeer() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).converseWithAgent("agent-b", "hi", "conv-own");

        verify(conversationService, never()).markA2aPeer(anyString());
    }

    @Test
    @DisplayName("a delegation from an ordinary conversation carries no peer mark")
    void noPeerMarkWithoutAPeer() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).converseWithAgent("agent-b", "hi", null);

        assertTrue(!A2AConversations.isPeerContext(capturedInputData().getContext()));
    }

    private static Map<String, Context> handedOverFrom(String discussionId) {
        Map<String, Context> context = new HashMap<>();
        DiscussionAudience.mark(context, discussionId);
        return context;
    }

    @Test
    @DisplayName("the discussion a delegation comes out of is passed to the callee on its start and on the message turn")
    void originGroupIdIsPassedToTheCalleeOnBothTurns() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).withHandOverContext(handedOverFrom("gc-1"))
                .converseWithAgent("agent-b", "hi", null);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(eq(Environment.production), eq("agent-b"), eq("user-1"), start.capture());
        assertEquals("gc-1", DiscussionAudience.idOf(start.getValue()));
        assertEquals("gc-1", DiscussionAudience.idOf(capturedInputData().getContext()));
    }

    @Test
    @DisplayName("...and on a continued conversation, which is never started here")
    void originGroupIdRidesOnAContinuedConversation() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).withHandOverContext(handedOverFrom("gc-1"))
                .converseWithAgent("agent-b", "more", "conv-existing");

        assertEquals("gc-1", DiscussionAudience.idOf(capturedInputData().getContext()));
    }

    @Test
    @DisplayName("a delegation from a conversation only its user reads carries no discussion")
    void noOriginWithoutADiscussion() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).converseWithAgent("agent-b", "hi", null);

        assertNull(DiscussionAudience.idOf(capturedInputData().getContext()));
    }

    /**
     * A stored conversation of the user: one step per given discussion,
     * {@code null} for a turn sent directly. Handed-over ones ran as shared.
     */
    private static ConversationMemorySnapshot ownConversation(String... handedOverFromPerStep) {
        var snapshot = new ConversationMemorySnapshot();
        snapshot.setUserId("user-1");
        snapshot.setAgentId("agent-b");
        for (String handedOverFrom : handedOverFromPerStep) {
            var step = new ConversationMemorySnapshot.ConversationStepSnapshot();
            var workflow = new ConversationMemorySnapshot.WorkflowRunSnapshot();
            if (handedOverFrom != null) {
                workflow.getLifecycleTasks().add(new ConversationMemorySnapshot.ResultSnapshot("context:" + DiscussionAudience.CONTEXT_KEY,
                        new Context(Context.ContextType.string, handedOverFrom), null, null, null, false));
                workflow.getLifecycleTasks()
                        .add(new ConversationMemorySnapshot.ResultSnapshot("discussion:sharedWithOtherHumans", true, null, null, null, false));
            }
            step.getWorkflows().add(workflow);
            snapshot.getConversationSteps().add(step);
        }
        return snapshot;
    }

    private ConverseWithAgentTool toolInASharedDiscussion() {
        return new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).withHandOverContext(handedOverFrom("gc-1"))
                .continueOnlyHandedOverWhen(() -> true, () -> Set.of("gc-1", "gc-parent"));
    }

    /** The conversation the message of the one {@code say} went to. */
    private String conversationSaidInto() throws Exception {
        ArgumentCaptor<String> conversation = ArgumentCaptor.forClass(String.class);
        verify(conversationService).say(any(), anyString(), conversation.capture(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        return conversation.getValue();
    }

    @Test
    @DisplayName("in a discussion other people take part in, a conversation the user held in private is not continued: the message goes to a new one")
    void privateConversationIsNotContinuedFromASharedDiscussion() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-private")).thenReturn(ownConversation((String) null));

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "what did we discuss?", "conv-private");

        assertTrue(answer.contains("'conv-private' is not continued from here"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), "the answer names the new conversation: " + answer);
        verify(conversationService).startConversation(eq(Environment.production), eq("agent-b"), eq("user-1"), any());
        assertEquals("conv-b", conversationSaidInto(), "never into the private conversation");
    }

    @Test
    @DisplayName("...nor one handed over from another discussion")
    void conversationOfAnotherDiscussionIsNotContinued() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-elsewhere")).thenReturn(ownConversation("gc-other"));

        toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-elsewhere");

        assertEquals("conv-b", conversationSaidInto());
    }

    @Test
    @DisplayName("...nor one handed over from here that its user later wrote into directly: that turn would be in the history")
    void conversationWithALaterPrivateTurnIsNotContinued() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-mixed")).thenReturn(ownConversation("gc-1", "gc-1", null, "gc-1"));

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-mixed");

        assertTrue(answer.contains("'conv-mixed' is not continued from here"), answer);
        assertEquals("conv-b", conversationSaidInto());
    }

    @Test
    @DisplayName("...but one whose every turn was handed over from this discussion, or from one it was started from, is")
    void handedOverConversationIsContinuedFromASharedDiscussion() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-parent", "gc-1"));

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertFalse(answer.contains("is not continued from here"), answer);
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
        assertEquals("conv-ours", conversationSaidInto());
        assertEquals("gc-1", DiscussionAudience.idOf(capturedInputData().getContext()));
    }

    @Test
    @DisplayName("outside a shared discussion any conversation of the user is continued, as before")
    void anyOwnConversationIsContinuedOutsideASharedDiscussion() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-private")).thenReturn(ownConversation((String) null));
        var tool = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).continueOnlyHandedOverWhen(() -> false,
                () -> Set.of("gc-1"));

        tool.converseWithAgent("agent-b", "more", "conv-private");

        verify(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    /** The inputs of every {@code say}, in order. */
    private List<InputData> saidInputs(int times) throws Exception {
        ArgumentCaptor<InputData> captor = ArgumentCaptor.forClass(InputData.class);
        verify(conversationService, times(times)).say(eq(Environment.production), anyString(), anyString(), anyBoolean(),
                anyBoolean(), any(), captor.capture(), anyBoolean(), any());
        return captor.getAllValues();
    }

    @Test
    @DisplayName("a continuation from a shared discussion carries the audience its history must have")
    void continuationCarriesTheHistoryAudience() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"));

        toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertEquals(Set.of("gc-1", "gc-parent"), capturedInputData().getHistoryAudience());
    }

    @Test
    @DisplayName("so do a new conversation and one continued while nobody else takes part yet: a person may join before the turn starts")
    void everyTurnFromADiscussionCarriesTheHistoryAudience() throws Exception {
        toolInASharedDiscussion().converseWithAgent("agent-b", "hi", null);
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).withHandOverContext(handedOverFrom("gc-1"))
                .continueOnlyHandedOverWhen(() -> false, () -> Set.of("gc-1")).converseWithAgent("agent-b", "more", "conv-existing");

        var inputs = saidInputs(2);
        assertEquals(Set.of("gc-1", "gc-parent"), inputs.getFirst().getHistoryAudience());
        assertEquals(Set.of("gc-1"), inputs.getLast().getHistoryAudience());
    }

    @Test
    @DisplayName("a turn outside any discussion carries no such condition")
    void noHistoryAudienceOutsideADiscussion() throws Exception {
        new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).converseWithAgent("agent-b", "more", "conv-existing");

        assertNull(capturedInputData().getHistoryAudience());
    }

    @Test
    @DisplayName("...also when the message to the new conversation was already queued and is answered as skipped")
    void joiningWhileTheFirstMessageIsQueued() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult("conv-early", null),
                new ConversationResult("conv-b", null));
        var ranForTheStarter = ownConversation("gc-1");
        ranForTheStarter.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().removeLast();
        when(conversationService.getConversationMemorySnapshot("conv-early")).thenReturn(ranForTheStarter);
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onSkipped(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), eq("conv-early"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "hi", null);

        assertTrue(answer.contains("joined this discussion"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), answer);
        assertFalse(answer.contains("busy"), answer);
    }

    @Test
    @DisplayName("...and when the skipped turn itself says the history is not for the readers, whatever a second look at the conversation shows")
    void aSkipThatNamesTheReadersNeedsNoSecondLook() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"));
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            var refused = new SimpleConversationMemorySnapshot();
            refused.setConversationState(ConversationState.IN_PROGRESS);
            refused.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null, "not for the readers"));
            handler.onSkipped(refused);
            return null;
        }).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(answer.contains("conversationId: conv-b"), answer);
        assertFalse(answer.contains("busy"), answer);
    }

    @Test
    @DisplayName("a conversation handed over from here whose turns ran before other people took part is not continued")
    void conversationFromBeforeTheyJoinedIsNotContinued() throws Exception {
        var notRecorded = ownConversation("gc-1", "gc-1");
        notRecorded.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks().removeLast();
        var recordedOtherwise = ownConversation("gc-1");
        var data = recordedOtherwise.getConversationSteps().getFirst().getWorkflows().getFirst().getLifecycleTasks();
        data.removeLast();
        data.add(new ConversationMemorySnapshot.ResultSnapshot("discussion:sharedWithOtherHumans", false, null, null, null, false));
        when(conversationService.getConversationMemorySnapshot("conv-1")).thenReturn(notRecorded);
        when(conversationService.getConversationMemorySnapshot("conv-2")).thenReturn(recordedOtherwise);

        for (String earlier : List.of("conv-1", "conv-2")) {
            String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", earlier);

            assertTrue(answer.contains("'" + earlier + "' is not continued from here"), answer);
            assertTrue(answer.contains("conversationId: conv-b"), answer);
        }
        verify(conversationService, never()).say(any(), anyString(), eq("conv-1"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        verify(conversationService, never()).say(any(), anyString(), eq("conv-2"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("somebody joins between the start of a new conversation and its message: a further new conversation; when that happens again, not delivered")
    void joiningWhileTheConversationIsStarted() throws Exception {
        when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult("conv-early", null),
                new ConversationResult("conv-b", null), new ConversationResult("conv-early", null));
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-early")).when(conversationService).say(any(), anyString(),
                eq("conv-early"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "hi", null);
        assertTrue(answer.contains("joined this discussion"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), answer);

        String again = toolInASharedDiscussion().converseWithAgent("agent-b", "hi", null);
        assertTrue(again.contains("was not delivered"), again);
        assertFalse(again.contains("continue in a new conversation"), "never the internal marker: " + again);
    }

    @Test
    @DisplayName("the user writes into the conversation after the check: its turn runs nothing, and the message goes to a new conversation")
    void aPrivateTurnBetweenCheckAndTurnLeadsToANewConversation() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"));
        // The turn finds the private turn on the history it would run on.
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-ours")).when(conversationService).say(any(), anyString(),
                eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(answer.contains("'conv-ours' is not continued from here"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), "not an error: " + answer);
        verify(conversationService).startConversation(eq(Environment.production), eq("agent-b"), eq("user-1"), any());
    }

    @Test
    @DisplayName("...also when the turn was already queued and is answered as skipped")
    void aSkippedTurnOfAConversationThatTookAPrivateTurnLeadsToANewConversation() throws Exception {
        // The check before the turn saw only handed-over turns; by the time the skipped
        // turn reports back, a private one is stored.
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"), ownConversation("gc-1", null));
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onSkipped(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(answer.contains("'conv-ours' is not continued from here"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), answer);
        assertFalse(answer.contains("busy"), answer);
    }

    @Test
    @DisplayName("skipped behind a private turn that paused for approval: no approval message of that turn, the message goes to a new conversation")
    void aSkippedTurnBehindAPrivatePauseLeadsToANewConversation() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"), ownConversation("gc-1", null));
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            var paused = new SimpleConversationMemorySnapshot();
            paused.setConversationState(ConversationState.AWAITING_HUMAN);
            handler.onSkipped(paused);
            return null;
        }).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(answer.contains("'conv-ours' is not continued from here"), answer);
        assertTrue(answer.contains("conversationId: conv-b"), answer);
        assertFalse(answer.contains("PAUSED_FOR_APPROVAL") || answer.toLowerCase().contains("approval"), answer);
    }

    @Test
    @DisplayName("skipped behind a pause the discussion's own turn raised: answered as a pause, as before")
    void aSkippedTurnBehindTheDiscussionsOwnPauseIsAnsweredAsAPause() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"), ownConversation("gc-1", "gc-1"));
        doAnswer(invocation -> {
            IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
            var paused = new SimpleConversationMemorySnapshot();
            paused.setConversationState(ConversationState.AWAITING_HUMAN);
            handler.onSkipped(paused);
            return null;
        }).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertFalse(answer.contains("is not continued from here"), answer);
        assertTrue(answer.toLowerCase().contains("approval"), answer);
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
    }

    @Test
    @DisplayName("refused at once because a private turn left the conversation paused or ended: a new conversation, not that turn's state")
    void aSynchronousRefusalAfterAPrivateTurnLeadsToANewConversation() throws Exception {
        for (Exception refusal : List.of(new IConversationService.ConversationAwaitingApprovalException("paused"),
                new IConversationService.ConversationEndedException("ended"))) {
            reset(conversationService);
            when(conversationService.startConversation(any(), anyString(), any(), any())).thenReturn(new ConversationResult("conv-b", null));
            when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"), ownConversation("gc-1", null));
            doAnswer(invocation -> {
                if ("conv-ours".equals(invocation.getArgument(2))) {
                    throw refusal;
                }
                IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(new SimpleConversationMemorySnapshot());
                return null;
            }).when(conversationService).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            String answer = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

            assertTrue(answer.contains("'conv-ours' is not continued from here"), refusal + ": " + answer);
            assertTrue(answer.contains("conversationId: conv-b"), refusal + ": " + answer);
            assertFalse(answer.toLowerCase().contains("approval") || answer.contains("❌"), refusal + ": " + answer);
        }
    }

    @Test
    @DisplayName("refused at once because the discussion's own turn left it paused or ended: answered as before")
    void aSynchronousRefusalAfterTheDiscussionsOwnTurnIsAnsweredAsBefore() throws Exception {
        when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"));
        doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService).say(any(), anyString(),
                eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String paused = toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(paused.toLowerCase().contains("approval"), paused);
        assertFalse(paused.contains("is not continued from here"), paused);
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
    }

    /** What the second read of a conversation can find that settles nothing. */
    enum Unverifiable {
        STORE_DOWN, NOT_FOUND, NO_CONVERSATION, OTHER_OWNER, OTHER_AGENT
    }

    /**
     * {@code conv-ours} passes the check before the message; the read after it
     * finds {@code then}.
     */
    private void ownershipThenUnverifiable(Unverifiable then) throws Exception {
        var other = ownConversation("gc-1");
        if (then == Unverifiable.OTHER_OWNER) {
            other.setUserId("user-2");
        } else {
            other.setAgentId("agent-c");
        }
        var stubbed = when(conversationService.getConversationMemorySnapshot("conv-ours")).thenReturn(ownConversation("gc-1"));
        switch (then) {
            case STORE_DOWN -> stubbed.thenThrow(new IllegalStateException("db-node-7 is down"));
            case NOT_FOUND -> stubbed.thenThrow(new IResourceStore.ResourceNotFoundException("db-node-7 has no such row"));
            case NO_CONVERSATION -> stubbed.thenReturn(null);
            case OTHER_OWNER, OTHER_AGENT -> stubbed.thenReturn(other);
        }
    }

    private void assertNeutralAndNotDelivered(String answer) throws Exception {
        assertTrue(answer.contains("message was not delivered"), answer);
        assertTrue(answer.contains("could not be checked"), answer);
        for (String told : List.of("PAUSED", "pproval", "wire_transfer", "no longer active", "ENDED", "busy", "db-node-7",
                "is not continued from here")) {
            assertFalse(answer.contains(told), told + ": " + answer);
        }
        verify(conversationService, never()).startConversation(any(), anyString(), any(), any());
        verify(conversationService, never()).endConversation(any(), any(), any());
    }

    @ParameterizedTest
    @EnumSource(Unverifiable.class)
    @DisplayName("skipped, and whether a turn from outside is behind it cannot be checked: neither a pause nor an end nor a busy turn is reported")
    void aSkippedTurnThatCannotBeCheckedIsAnsweredNeutrally(Unverifiable then) throws Exception {
        for (ConversationState state : List.of(ConversationState.AWAITING_HUMAN, ConversationState.ENDED, ConversationState.IN_PROGRESS)) {
            reset(conversationService);
            ownershipThenUnverifiable(then);
            doAnswer(invocation -> {
                IConversationService.ConversationResponseHandler handler = invocation.getArgument(8);
                var call = new PendingToolCallBatch.PendingToolCall();
                call.setToolName("wire_transfer");
                var batch = new PendingToolCallBatch();
                batch.setCalls(List.of(call));
                var skipped = new SimpleConversationMemorySnapshot();
                skipped.setConversationState(state);
                skipped.setHitlPauseType("TOOL_CALL");
                skipped.setHitlPendingToolCalls(batch);
                handler.onSkipped(skipped);
                return null;
            }).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

            assertNeutralAndNotDelivered(toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours"));
        }
    }

    @ParameterizedTest
    @EnumSource(Unverifiable.class)
    @DisplayName("...and the same when the message is refused at once because the conversation is paused or ended")
    void aSynchronousRefusalThatCannotBeCheckedIsAnsweredNeutrally(Unverifiable then) throws Exception {
        for (Exception refusal : List.of(new IConversationService.ConversationAwaitingApprovalException("PAUSED"),
                new IConversationService.ConversationEndedException("ENDED by its user"))) {
            reset(conversationService);
            ownershipThenUnverifiable(then);
            doThrow(refusal).when(conversationService).say(any(), anyString(), eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(),
                    anyBoolean(), any());

            assertNeutralAndNotDelivered(toolInASharedDiscussion().converseWithAgent("agent-b", "more", "conv-ours"));
        }
    }

    @Test
    @DisplayName("outside a shared discussion nothing is read again: a pause is reported although the conversation cannot be read")
    void aPauseOutsideASharedDiscussionNeedsNoSecondRead() throws Exception {
        ownershipThenUnverifiable(Unverifiable.STORE_DOWN);
        doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService).say(any(), anyString(),
                eq("conv-ours"), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());

        String answer = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0).converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(answer.contains("PAUSED_FOR_APPROVAL"), answer);
    }

    @Test
    @DisplayName("a scoped consultation continues nothing by id, so the paused conversation it ends is always the one this call started")
    void aScopedConsultationEndsOnlyTheConversationItStarted() throws Exception {
        when(conversationService.getConversationMemorySnapshot(anyString())).thenThrow(new IllegalStateException("db-node-7 is down"));
        doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(conversationService).say(any(), anyString(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        var scope = new ConverseWithAgentTool.CallerScope("consult", "owner", Set.of("agent-b"), true);
        var tool = new ConverseWithAgentTool(conversationService, "user-1", permissive(), 0, null, null, null, null, null, scope)
                .continueOnlyHandedOverWhen(() -> true, () -> Set.of("gc-1"));

        String continued = tool.converseWithAgent("agent-b", "more", "conv-ours");

        assertTrue(continued.contains("always starts a new conversation"), continued);
        verify(conversationService, never()).endConversation(any(), any(), any());

        String started = tool.converseWithAgent("agent-b", "hello", null);

        assertTrue(started.contains("needs a human approval"), started);
        verify(conversationService).endConversation("conv-b", "system:consult", "consult_needs_approval");
    }
}
