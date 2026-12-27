/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import java.util.concurrent.atomic.AtomicReference;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.TurnError;
import ai.labs.eddi.engine.a2a.A2AConversations;
import ai.labs.eddi.configs.changes.ConfigChangeContext;
import ai.labs.eddi.configs.changes.ChangeOrigin;
import ai.labs.eddi.configs.changes.ChangeContext;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResponseHandler;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.internal.TurnNotStored;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DiscussionAudience;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.SetupAgentRequest;
import ai.labs.eddi.engine.setup.SetupResult;
import ai.labs.eddi.engine.tenancy.QuotaExceededException;
import org.junit.jupiter.api.BeforeEach;
import ai.labs.eddi.modules.templating.impl.TemplatingEngine;
import io.quarkus.qute.Engine;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.stubbing.Answer;

import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * F15 / Finding 25: {@link CreateSubAgentTool}'s initial-message turn must NOT
 * report a SKIPPED turn as a real "Initial response" (the default
 * onSkipped→onComplete would surface the previous-turn output), and must report
 * a deliberate HITL pause as PAUSED_FOR_APPROVAL rather than a stale reply.
 */
class CreateSubAgentToolHitlTest {

    private AgentSetupService agentSetupService;
    private IConversationService conversationService;
    private DynamicAgentConfig config;
    private CreateSubAgentTool tool;

    @BeforeEach
    void setUp() throws Exception {
        agentSetupService = mock(AgentSetupService.class);
        conversationService = mock(IConversationService.class);

        config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);

        tool = new CreateSubAgentTool(agentSetupService, conversationService,
                "parent-1", "user-1", config, new ArrayList<>(), new HashSet<>());

        // setupAgent succeeds and yields a deployed sub-agent
        SetupResult setupResult = SetupResult.builder()
                .action("setup_complete").agentId("sub-1").agentName("parent-1/helper")
                .provider("openai").model("gpt-4o").deployed(true).deploymentStatus("READY").build();
        when(agentSetupService.setupAgent(any(), any())).thenReturn(setupResult);

        // A fresh conversation is started for the initial message
        when(conversationService.startConversation(any(), eq("sub-1"), any(), any()))
                .thenReturn(new ConversationResult("conv-init", URI.create("eddi://conv/conv-init")));
    }

    /** A budget with 0.5 left that records how its one hold was settled. */
    private static final class RecordingBudget implements DelegationBudget {
        final List<String> settled = new ArrayList<>();

        @Override
        public OptionalDouble remainingUsd() {
            return OptionalDouble.of(0.5);
        }

        @Override
        public void charge(double usd) {
            settled.add("charge " + usd);
        }

        @Override
        public Hold admit() {
            return new Hold() {
                @Override
                public OptionalDouble allowance() {
                    return OptionalDouble.of(0.5);
                }

                @Override
                public void release() {
                    settled.add("release");
                }

                @Override
                public void keep(double usd) {
                    settled.add("keep " + usd);
                }
            };
        }
    }

    private CreateSubAgentTool budgeted(RecordingBudget budget) {
        return new CreateSubAgentTool(agentSetupService, conversationService, "parent-1", "user-1", config, new ArrayList<>(),
                new HashSet<>(), null, null, budget);
    }

    @Test
    void subAgentOfAPeerConversationIsStartedAsAPeerConversation() throws Exception {
        tool.markPeerOrigin(() -> true);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> context = ArgumentCaptor.forClass(Map.class);

        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(new SimpleConversationMemorySnapshot());
            return null;
        }).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"), any(), any(), any(), any(), anyBoolean(), any());

        tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        verify(conversationService).startConversation(any(), eq("sub-1"), any(), context.capture());
        assertTrue(context.getValue().containsKey(A2AConversations.CONTEXT_PEER), context.getValue().keySet().toString());
    }

    @Test
    void startFailingAfterItMayHaveRun_keepsTheAllowanceHeld() throws Exception {
        // The store failed after the start turn could have spent: no id to read the
        // spend from, so the whole allowance stays held and nothing is charged.
        when(conversationService.startConversation(any(), eq("sub-1"), any(), any()))
                .thenThrow(new IResourceStore.ResourceStoreException("descriptor write failed"));
        var budget = new RecordingBudget();

        String result = budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("Initial message failed"), result);
        assertEquals(List.of("keep 0.5"), budget.settled);
    }

    @Test
    void initialTurnPausing_chargesItsSpendAndKeepsTheRestHeld() throws Exception {
        // Paused, not finished: a reviewer can resume the turn within its allowance,
        // so the rest must not be released to another delegation of this turn.
        when(conversationService.getConversationMemorySnapshot("conv-init")).thenReturn(new ConversationMemorySnapshot());
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);
        snapshot.setConversationCost(0.25);
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"), any(), any(), any(), any(), anyBoolean(), any());
        var budget = new RecordingBudget();

        String result = budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("PAUSED_FOR_APPROVAL"), result);
        assertEquals(List.of("charge 0.25", "keep 0.25"), budget.settled);
    }

    @Test
    void initialTurnWithUnconfirmedWrite_keepsTheRestHeldAsAPauseWould() throws Exception {
        // The write's outcome is unknown: the turn may be stored paused, though its
        // snapshot reads ERROR. Releasing the hold would let a resumed turn, or another
        // delegation of this turn, spend the same allowance again.
        when(conversationService.getConversationMemorySnapshot("conv-init")).thenReturn(new ConversationMemorySnapshot());
        for (TurnNotStored.Reason reason : List.of(TurnNotStored.Reason.OUTCOME_UNKNOWN, TurnNotStored.Reason.STORE_FAILURE)) {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationCost(0.25);
            TurnNotStored.withoutAnswer(snapshot, reason.error());
            doAnswer(invocation -> {
                ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onComplete(snapshot);
                return null;
            }).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"), any(), any(), any(), any(), anyBoolean(), any());
            var budget = new RecordingBudget();

            String result = budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

            assertTrue(result.contains("Initial message storage problem"), result);
            assertEquals(List.of("charge 0.25", "keep 0.25"), budget.settled, reason.name());
        }
    }

    @Test
    void initialTurnRefusedAsConflict_releasesTheRest() throws Exception {
        // Refused, not unconfirmed: the stored document is another writer's, so this
        // turn cannot be paused there and its allowance is free again.
        when(conversationService.getConversationMemorySnapshot("conv-init")).thenReturn(new ConversationMemorySnapshot());
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationCost(0.25);
        TurnNotStored.withoutAnswer(snapshot, TurnNotStored.Reason.CONFLICT.error());
        doAnswer(invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(snapshot);
            return null;
        }).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"), any(), any(), any(), any(), anyBoolean(), any());
        var budget = new RecordingBudget();

        budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertEquals(List.of("charge 0.25", "release"), budget.settled);
    }

    @Test
    void startTurnPausing_withNothingLeft_reportsThePause_andSendsNothing() throws Exception {
        var callee = new ConversationMemory("abcdef0123456789abcdef01", "sub-1", 1, "user-1");
        callee.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.5));
        var started = ConversationMemoryUtilities.convertConversationMemory(callee);
        started.setConversationState(ConversationState.AWAITING_HUMAN);
        when(conversationService.getConversationMemorySnapshot("conv-init")).thenReturn(started);
        var budget = new RecordingBudget();

        String result = budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("PAUSED_FOR_APPROVAL"), result);
        assertTrue(result.contains("conv-init"), result);
        assertEquals(List.of("charge 0.5", "release"), budget.settled);
        verify(conversationService, never()).say(any(), any(), any(), any(), any(), any(), any(), anyBoolean(), any());
    }

    @Test
    void startRefusedBeforeRunning_releasesTheAllowance() throws Exception {
        when(conversationService.startConversation(any(), eq("sub-1"), any(), any()))
                .thenThrow(new QuotaExceededException("over quota"));
        var budget = new RecordingBudget();

        budgeted(budget).createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertEquals(List.of("release"), budget.settled);
    }

    @Test
    void theSubAgentIsWrittenAsTheParentAgentsChangeByTheVerifiedCaller() throws Exception {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        ChangeContext derived = new ChangeContext("alice", ChangeOrigin.AGENT, null, "sub-agent of parent-1", null, "cs", null, null);
        when(changes.derive(ChangeOrigin.AGENT, "sub-agent of parent-1")).thenReturn(derived);
        tool.withChangeContext(changes);
        AtomicReference<ChangeContext> bound = new AtomicReference<>();
        SetupResult setupResult = SetupResult.builder()
                .action("setup_complete").agentId("sub-1").agentName("parent-1/helper")
                .provider("openai").model("gpt-4o").deployed(true).deploymentStatus("READY").build();
        when(agentSetupService.setupAgent(any(), any())).thenAnswer(invocation -> {
            bound.set(ConfigChangeContext.bound());
            return setupResult;
        });

        Instant before = ChangeContext.admittedNow();
        tool.createSubAgent("helper", "You help.", null, null, null, false);
        Instant after = ChangeContext.admittedNow();

        assertNotNull(bound.get().admittedAt());
        assertEquals(derived.withAdmittedAt(bound.get().admittedAt()), bound.get(),
                "the actor is the verified caller, not the conversation's userId (user-1)");
        assertFalse(bound.get().admittedAt().isBefore(before), "admitted when the tool call began");
        assertFalse(bound.get().admittedAt().isAfter(after));
        assertNull(ConfigChangeContext.bound(), "restored after the setup");
    }

    @Test
    void theSubAgentsWritesAreAdmittedWhenTheToolCallBeganNotWhenTheContextWasDerived() throws Exception {
        // derive() runs after the parent profile is read; an erasure finishing in
        // between must still be after the admission time the recorder checks against.
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        Instant later = Instant.now().plusSeconds(3600);
        when(changes.derive(ChangeOrigin.AGENT, "sub-agent of parent-1"))
                .thenReturn(new ChangeContext("alice", ChangeOrigin.AGENT, null, "sub-agent of parent-1", null, "cs", null, null, later));
        tool.withChangeContext(changes);
        AtomicReference<ChangeContext> bound = new AtomicReference<>();
        when(agentSetupService.setupAgent(any(), any())).thenAnswer(invocation -> {
            bound.set(ConfigChangeContext.bound());
            return SetupResult.builder().action("setup_complete").agentId("sub-1").agentName("parent-1/helper")
                    .provider("openai").model("gpt-4o").deployed(true).deploymentStatus("READY").build();
        });

        Instant before = ChangeContext.admittedNow();
        tool.createSubAgent("helper", "You help.", null, null, null, false);

        assertTrue(bound.get().admittedAt().isBefore(later), "the tool call's own admission, not the later derivation");
        assertFalse(bound.get().admittedAt().isBefore(before));
    }

    @Test
    void anEarlierAdmissionOfTheOuterRequestIsKept() throws Exception {
        ConfigChangeContext changes = mock(ConfigChangeContext.class);
        Instant earlier = ChangeContext.admittedNow().minusSeconds(60);
        ChangeContext derived = new ChangeContext("alice", ChangeOrigin.AGENT, null, "sub-agent of parent-1", null, "cs", null, null, earlier);
        when(changes.derive(ChangeOrigin.AGENT, "sub-agent of parent-1")).thenReturn(derived);
        tool.withChangeContext(changes);
        AtomicReference<ChangeContext> bound = new AtomicReference<>();
        when(agentSetupService.setupAgent(any(), any())).thenAnswer(invocation -> {
            bound.set(ConfigChangeContext.bound());
            return SetupResult.builder().action("setup_complete").agentId("sub-1").agentName("parent-1/helper")
                    .provider("openai").model("gpt-4o").deployed(true).deploymentStatus("READY").build();
        });

        tool.createSubAgent("helper", "You help.", null, null, null, false);

        assertEquals(derived, bound.get());
    }

    @Test
    void initialTurnSkipped_busy_reportsRetry_notStaleReply() throws Exception {
        // F15/H7: the initial say() is skipped (busy) — the previous-turn output must
        // NOT be reported as the "Initial response".
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.IN_PROGRESS);

        Answer<Void> skip = invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onSkipped(snapshot);
            return null;
        };
        doAnswer(skip).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"),
                any(), any(), any(), any(), anyBoolean(), any());

        String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("Sub-agent created successfully"), result);
        assertTrue(result.contains("busy"), result);
        assertTrue(result.contains("not delivered"), result);
        assertFalse(result.contains("PAUSED_FOR_APPROVAL"), result);
    }

    /**
     * Somebody joined after say() had queued the message: the same instructions as
     * for a refusal at once, whatever state the skipped turn reports.
     */
    @Test
    void initialTurnSkipped_becauseSomebodyJoined_saysWhatToDo() throws Exception {
        for (var state : List.of(ConversationState.IN_PROGRESS, ConversationState.READY, ConversationState.AWAITING_HUMAN)) {
            var snapshot = new SimpleConversationMemorySnapshot();
            snapshot.setConversationState(state);
            snapshot.setError(new TurnError(TurnError.HISTORY_NOT_FOR_AUDIENCE, false, null, "not for the readers"));
            doAnswer(invocation -> {
                ConversationResponseHandler handler = invocation.getArgument(8);
                handler.onSkipped(snapshot);
                return null;
            }).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"), any(), any(), any(), any(), anyBoolean(), any());

            String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

            assertTrue(result.contains("not delivered") && result.contains("converse_with_agent"), result);
            assertFalse(result.contains("busy") || result.contains("PAUSED_FOR_APPROVAL"), result);
        }
    }

    @Test
    void initialTurnNotStored_isNeverReportedAsTheInitialResponse() throws Exception {
        // S4: the initial turn ran but was not stored in the sub-agent's conversation.
        var snapshot = new SimpleConversationMemorySnapshot();
        TurnNotStored.withoutAnswer(snapshot, TurnNotStored.Reason.CONFLICT.error());

        Answer<Void> deliver = invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(snapshot);
            return null;
        };
        doAnswer(deliver).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"),
                any(), any(), any(), any(), anyBoolean(), any());

        String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("Initial message storage problem"), result);
    }

    @Test
    void modelWrittenSystemPromptIsStoredAsLiteralText() throws Exception {
        // The parent model writes this prompt (a chat user can steer it) and it becomes
        // the sub-agent's system prompt, which LlmTask renders as a template every
        // turn.
        String prompt = "You help. Key: {vars.apiKey} {#for i in 3}x{/for}";

        tool.createSubAgent("helper", prompt, null, null, null, false);

        ArgumentCaptor<SetupAgentRequest> request = ArgumentCaptor.forClass(SetupAgentRequest.class);
        verify(agentSetupService).setupAgent(request.capture(), any());
        String rendered = new TemplatingEngine(Engine.builder().addDefaults().strictRendering(false).build())
                .processTemplate(request.getValue().systemPrompt(), Map.of("vars", Map.of("apiKey", "s3cret")));
        assertEquals(prompt, rendered, "the stored prompt must render to exactly what the model wrote");
    }

    @Test
    void initialTurnSkipped_ended_reportsNotActive() throws Exception {
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.ENDED);

        Answer<Void> skip = invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onSkipped(snapshot);
            return null;
        };
        doAnswer(skip).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"),
                any(), any(), any(), any(), anyBoolean(), any());

        String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("no longer active"), result);
        assertTrue(result.contains("not delivered"), result);
    }

    @Test
    void initialTurnPausesForApproval_reportsPaused() throws Exception {
        // The initial turn pauses for approval — report the pending approval, not a
        // skip/stale reply.
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.AWAITING_HUMAN);

        Answer<Void> pause = invocation -> {
            ConversationResponseHandler handler = invocation.getArgument(8);
            handler.onComplete(snapshot);
            return null;
        };
        doAnswer(pause).when(conversationService).say(any(), eq("sub-1"), eq("conv-init"),
                any(), any(), any(), any(), anyBoolean(), any());

        String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertTrue(result.contains("PAUSED_FOR_APPROVAL"), result);
        assertTrue(result.contains("conv-init"), result);
        assertTrue(result.contains("/resume"), result);
    }

    @Test
    void messageFromADiscussion_carriesTheHistoryAudience_andARefusalSaysWhatToDo() throws Exception {
        Map<String, Context> handOver = new HashMap<>();
        DiscussionAudience.mark(handOver, "gc-1");
        tool.withHandOverContext(handOver);
        ArgumentCaptor<InputData> input = ArgumentCaptor.forClass(InputData.class);
        doThrow(new IConversationService.ConversationHistoryAudienceException("conv-init")).when(conversationService).say(any(), eq("sub-1"),
                eq("conv-init"), any(), any(), any(), input.capture(), anyBoolean(), any());

        String result = tool.createSubAgent("helper", "You help.", null, null, "bootstrap context", false);

        assertEquals(Set.of("gc-1"), input.getValue().getHistoryAudience());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Context>> start = ArgumentCaptor.forClass(Map.class);
        verify(conversationService).startConversation(any(), eq("sub-1"), any(), start.capture());
        assertEquals("gc-1", DiscussionAudience.idOf(start.getValue()), "the start turn names the discussion as well, or it would never qualify");
        assertTrue(result.contains("not delivered") && result.contains("converse_with_agent"), result);
    }
}
