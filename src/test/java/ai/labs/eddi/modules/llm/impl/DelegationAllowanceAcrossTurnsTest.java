/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DynamicAgentConfig;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.ConversationResult;
import ai.labs.eddi.engine.delegation.DelegationAllowance;
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.delegation.DelegationStoreException;
import ai.labs.eddi.engine.delegation.IDelegationAllowanceStore;
import ai.labs.eddi.engine.delegation.InMemoryDelegationAllowanceStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.setup.AgentSetupService;
import ai.labs.eddi.engine.setup.SetupResult;
import ai.labs.eddi.modules.llm.tools.ConverseWithAgentTool;
import ai.labs.eddi.modules.llm.tools.CreateSubAgentTool;
import ai.labs.eddi.modules.llm.tools.DelegationBudget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.OptionalDouble;
import ai.labs.eddi.engine.memory.DelegationCharges;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What a delegation may still cost its caller once the caller's turn is over.
 * Every caller turn here is a newly loaded memory, as in production.
 */
@DisplayName("Delegation — allowances that outlive the caller's turn")
class DelegationAllowanceAcrossTurnsTest {

    private static final String CALLER = "aaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String CALLEE = "bbbbbbbbbbbbbbbbbbbbbbbb";
    private static final String NESTED = "cccccccccccccccccccccccc";
    private static final Duration TTL = Duration.ofHours(1);

    private Instant now = Instant.parse("2026-12-23T10:00:00Z");
    private final InMemoryDelegationAllowanceStore store = new InMemoryDelegationAllowanceStore();
    private final Map<String, ConversationMemorySnapshot> stored = new HashMap<>();
    private IConversationMemoryStore conversations;
    private IConversationService service;
    private DelegationLedger ledger;

    @BeforeEach
    void setUp() throws Exception {
        conversations = mock(IConversationMemoryStore.class);
        when(conversations.loadConversationMemorySnapshot(anyString())).thenAnswer(call -> stored.get(call.<String>getArgument(0)));
        service = mock(IConversationService.class);
        when(service.getConversationMemorySnapshot(anyString())).thenAnswer(call -> stored.get(call.<String>getArgument(0)));
        ledger = ledger(store);
        DelegationLedger.install(ledger);
    }

    private DelegationLedger ledger(IDelegationAllowanceStore rows) {
        return new DelegationLedger(rows, conversations, TTL, new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now;
            }
        });
    }

    @AfterEach
    void tearDown() {
        DelegationLedger.install(null);
    }

    /** The caller as loaded for its {@code turn}-th turn, with a $1 ceiling. */
    private static ConversationMemory turn(int turn) {
        ConversationMemory memory = new ConversationMemory(CALLER, "agent-a", 1, "user-1");
        for (int i = 0; i < turn; i++) {
            memory.startNextStep();
        }
        memory.setConversationCostCeilingUsd(1.0);
        return memory;
    }

    /** The caller's next turn after its last one was stored. */
    private static ConversationMemory next(ConversationMemory caller) {
        var memory = (ConversationMemory) ConversationMemoryUtilities
                .convertConversationMemorySnapshot(ConversationMemoryUtilities.convertConversationMemory(caller));
        memory.startNextStep();
        memory.setConversationCostCeilingUsd(1.0);
        return memory;
    }

    /** What the engine does once the caller's turn is stored. */
    private static void store(ConversationMemory caller) {
        DelegationLedger.callerStored(caller, ConversationMemoryUtilities.convertConversationMemory(caller));
    }

    private static double left(ConversationMemory memory) {
        return new MemoryDelegationBudget(memory).remainingUsd().getAsDouble();
    }

    private static Map<String, Context> marked(DelegationBudget.Hold hold) {
        Map<String, Context> context = new HashMap<>();
        DelegationBudget.addCeiling(context, hold.allowance());
        hold.mark(context);
        return context;
    }

    /** One step of a callee: the delegation's context and what it spent. */
    private static void step(ConversationMemory callee, Map<String, Context> context, double usd) {
        context.forEach((key, value) -> callee.getCurrentStep().storeData(new Data<>("context:" + key, value)));
        callee.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, usd));
    }

    /** Stores a callee whose start turn and message turn ran for a delegation. */
    private void calleeRan(String id, Map<String, Context> context, double startUsd, double messageUsd, ConversationState state) {
        ConversationMemory callee = new ConversationMemory(id, "agent-b", 1, "user-1");
        step(callee, context, startUsd);
        callee.startNextStep();
        step(callee, context, messageUsd);
        callee.setConversationState(state);
        stored.put(id, ConversationMemoryUtilities.convertConversationMemory(callee));
    }

    /** A delegation the caller gave up on after charging {@code chargedUsd}. */
    private Map<String, Context> timedOut(ConversationMemory caller, String callee, double chargedUsd) {
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit();
        Map<String, Context> context = marked(hold);
        hold.started(callee);
        // stored with its start turn; the message turn runs
        ConversationMemory started = new ConversationMemory(callee, "agent-b", 1, "user-1");
        step(started, context, 0.0);
        stored.put(callee, ConversationMemoryUtilities.convertConversationMemory(started));
        hold.messageSent();
        budget.charge(chargedUsd);
        hold.keep(hold.allowance().getAsDouble() - chargedUsd);
        return context;
    }

    @Test
    @DisplayName("a later turn counts the allowance while the callee runs, and its real spend once the callee's turn is stored")
    void timedOutThenCompleted() {
        ConversationMemory first = turn(1);
        Map<String, Context> context = timedOut(first, CALLEE, 0.1);
        assertEquals(0.2, left(first), 1e-9, "0.8 handed down; the caller keeps the rest");

        // Only the start turn is stored: the message turn still runs.
        ConversationMemory running = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        step(running, context, 0.1);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(running));
        assertEquals(0.2, left(next(first)), 1e-9, "0.1 charged, 0.7 outstanding");

        calleeRan(CALLEE, context, 0.1, 0.25, ConversationState.READY);
        assertEquals(0.65, left(next(first)), 1e-9, "0.35 spent, 0.1 of it charged before");

        stored.clear();
        assertEquals(0.65, left(next(first)), 1e-9, "settled: the callee is not read again");
        assertEquals(0.65, left(turn(2)), 1e-9, "also when the turn that charged the 0.1 was never stored");
    }

    @Test
    @DisplayName("a paused callee keeps its allowance past the expiry, and is counted at its spend after the resume")
    void pausedThenResumed() {
        ConversationMemory first = turn(1);
        Map<String, Context> context = timedOut(first, CALLEE, 0.1);
        calleeRan(CALLEE, context, 0.0, 0.1, ConversationState.AWAITING_HUMAN);
        now = now.plus(TTL.multipliedBy(48));
        assertEquals(0.2, left(next(first)), 1e-9);

        calleeRan(CALLEE, context, 0.0, 0.5, ConversationState.READY);
        assertEquals(0.5, left(next(first)), 1e-9);
    }

    @Test
    @DisplayName("later turns of the callee that this delegation did not start are not counted")
    void otherTurnsOfTheCallee() {
        Map<String, Context> context = timedOut(turn(1), CALLEE, 0.0);
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        step(callee, Map.of(), 5.0);
        callee.startNextStep();
        step(callee, context, 0.2);
        callee.startNextStep();
        step(callee, Map.of(), 7.0);
        callee.setConversationState(ConversationState.AWAITING_HUMAN);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        assertEquals(0.8, left(turn(2)), 1e-9);
    }

    @Test
    @DisplayName("a callee that never finishes stops counting when the allowance expires")
    void expiry() {
        timedOut(turn(1), CALLEE, 0.0);
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        now = now.plus(TTL).minusSeconds(1);
        assertEquals(0.2, left(turn(2)), 1e-9);
        now = now.plusSeconds(1);
        assertEquals(1.0, left(turn(3)), 1e-9);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("the node dies while the delegation runs: the next turn still counts it, and it expires")
    void crashDuringADelegation() {
        new MemoryDelegationBudget(turn(1), 0.8).admit();
        assertEquals(0.2, left(turn(2)), 1e-9);
        now = now.plus(TTL);
        assertEquals(1.0, left(turn(3)), 1e-9);
    }

    @Test
    @DisplayName("the task gate and the paid-call gate of a later turn count it too")
    void laterGates() {
        ConversationMemory first = turn(1);
        new MemoryDelegationBudget(first, 1.0).admit();
        var gate = new LlmSpendGate(null, new SimpleMeterRegistry());
        assertNotNull(gate.check(turn(2)));
        assertFalse(gate.admit(turn(2), 0.0, 0.0).allowed());
        now = now.plus(TTL);
        assertNull(gate.check(turn(3)));
    }

    @Test
    @DisplayName("an earlier turn's delegation does not use up a later turn's own allowance")
    void perTurnAllowance() {
        timedOut(turn(1), CALLEE, 0.0);
        ConversationMemory fire = turn(2);
        fire.setConversationCostCeilingUsd(-1.0);
        fire.getCurrentStep().storeData(new Data<>("context:" + ClientContextGuard.KEY_DELEGATION_MAX_COST,
                new Context(Context.ContextType.string, "0.5")));
        assertEquals(0.5, left(fire), 1e-9);
    }

    @Test
    @DisplayName("a turn that paused after delegating still counts the delegation against its own allowance once resumed")
    void resumedCallerTurn() {
        Map<String, Context> allowance = Map.of(ClientContextGuard.KEY_DELEGATION_MAX_COST, new Context(Context.ContextType.string, "0.5"));
        ConversationMemory fire = turn(1);
        fire.setConversationCostCeilingUsd(-1.0);
        step(fire, allowance, 0.0);
        new MemoryDelegationBudget(fire, 0.8).admit();

        ConversationMemory resumed = turn(1);
        resumed.setConversationCostCeilingUsd(-1.0);
        step(resumed, allowance, 0.0);
        assertEquals(0.1, left(resumed), 1e-9);
    }

    @Test
    @DisplayName("nested: the caller keeps holding what the callee's own delegation may still cost, in this turn and later ones")
    void nested() {
        ConversationMemory caller = turn(1);
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit(); // 0.8
        Map<String, Context> context = marked(hold);
        hold.started(CALLEE);
        hold.messageSent();

        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        callee.startNextStep();
        step(callee, context, 0.0);
        Map<String, Context> nestedContext = timedOut(callee, NESTED, 0.0); // 0.64
        step(callee, context, 0.1);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));

        budget.charge(0.1);
        hold.finish(0.1);

        assertEquals(1.0 - 0.1 - 0.64, left(caller), 1e-9, "this turn");
        assertEquals(1.0 - 0.1 - 0.64, left(next(caller)), 1e-9, "a later turn");
        assertEquals(1.0 - 0.1 - 0.64, left(turn(2)), 1e-9, "a later turn when this one was never stored");

        calleeRan(NESTED, nestedContext, 0.0, 0.3, ConversationState.READY);
        assertEquals(1.0 - 0.1 - 0.3, left(next(caller)), 1e-9, "settled at what the nested callee spent");
    }

    @Test
    @DisplayName("a delegated turn the callee undid and replaced still counts for the delegation that started it")
    void calleeDiscardedTheDelegatedTurn() {
        Map<String, Context> context = timedOut(turn(1), CALLEE, 0.0);
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        step(callee, context, 0.0);
        callee.startNextStep();
        step(callee, context, 0.25);
        callee.undoLastStep();
        callee.startNextStep();
        step(callee, Map.of(), 7.0);
        callee.undoLastStep();
        callee.startNextStep();
        step(callee, Map.of(), 1.0);
        callee.setConversationState(ConversationState.READY);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));

        assertEquals(0.75, left(turn(2)), 1e-9, "0.25 is the delegation's; the other turns are not");
    }

    @Test
    @DisplayName("cost another turn discarded is not the delegation's, also after its own turn is replaced")
    void unrelatedDiscardedCostIsNotTheDelegations() {
        Map<String, Context> context = timedOut(turn(1), CALLEE, 0.0);
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        step(callee, context, 0.0);
        callee.startNextStep();
        step(callee, Map.of(), 7.0);
        callee.undoLastStep();
        callee.startNextStep();
        step(callee, context, 0.25);
        callee.setConversationState(ConversationState.AWAITING_HUMAN);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        assertEquals(0.2, left(turn(2)), 1e-9, "paused: the allowance stays");

        callee.undoLastStep();
        callee.startNextStep();
        step(callee, Map.of(), 1.0);
        callee.setConversationState(ConversationState.READY);
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        assertEquals(0.75, left(turn(3)), 1e-9);
    }

    @Test
    @DisplayName("a callee deleted while its delegation is being read keeps the spend the deletion recorded")
    void calleeDeletedDuringTheRead() throws Exception {
        timedOut(turn(1), CALLEE, 0.0);
        String id = store.rows().getFirst().id();
        doAnswer(_ -> {
            store.finish(id, 0.3);
            return null;
        }).when(conversations).loadConversationMemorySnapshot(CALLEE);

        assertEquals(0.7, left(turn(2)), 1e-9);
    }

    @Test
    @DisplayName("a callee that is gone with nothing recorded still settles")
    void goneCalleeSettles() {
        timedOut(turn(1), CALLEE, 0.0);
        stored.remove(CALLEE);

        assertEquals(1.0, left(turn(2)), 1e-9);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("a new callee that cannot be recorded with the allowance is sent no message, by either tool")
    void newCalleeNotRecorded() throws Exception {
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            calleeRan(CALLEE, call.getArgument(3), 0.05, 0.0, ConversationState.READY);
            return new ConversationResult(CALLEE, null);
        });
        for (boolean create : List.of(false, true)) {
            var rows = attachFails(Integer.MAX_VALUE);
            ConversationMemory caller = turn(1);

            String result = create
                    ? creator(caller).createSubAgent("helper", "You help.", null, null, "hello", false)
                    : tool(caller).converseWithAgent("agent-b", "hello", null);

            assertTrue(result.contains("could not be recorded"), result);
            assertEquals(0.95, left(caller), 1e-9, "the start turn's spend, and nothing held");
            store(caller);
            assertTrue(rows.rows().isEmpty());
        }
        verify(service, never()).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
    }

    @Test
    @DisplayName("the charge and the note of what it was charged for are one write")
    void chargeAndEntryTogether() {
        ConversationMemory caller = turn(1);
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit();
        String id = store.rows().getFirst().id();
        var observed = new ArrayList<Boolean>();
        var probe = new DelegationBudget.Hold() {
            @Override
            public OptionalDouble allowance() {
                return hold.allowance();
            }

            @Override
            public void release() {
                hold.release();
            }

            @Override
            public void charge(DelegationBudget into, double usd) {
                hold.charge(into, usd);
            }

            @Override
            public void keep(double usd) {
                observed.add(caller.getCurrentStep().getData(MemoryKeys.AUDIT_DELEGATED_COST) != null
                        && DelegationCharges.of(caller).containsKey(id));
                hold.keep(usd);
            }
        };

        DelegationBudget.settlePaused(budget, probe, 0.2, hold.allowance());

        assertEquals(List.of(true), observed, "stored between the two, the charge would count twice");
        assertEquals(0.2, DelegationCharges.of(caller).get(id), 1e-9);
    }

    @Test
    @DisplayName("a snapshot taken while a step is being written waits for the write")
    void snapshotWaitsForTheStepWrite() throws Exception {
        ConversationMemory caller = turn(1);
        caller.getCurrentStep().storeData(new Data<>(MemoryKeys.AUDIT_COST, 0.1)); // an empty step is not read
        var converted = new CompletableFuture<Object>();
        synchronized (caller.getCurrentStep()) {
            Thread.ofVirtual().start(() -> converted.complete(ConversationMemoryUtilities.convertConversationMemory(caller)));
            assertThrows(TimeoutException.class, () -> converted.get(200, TimeUnit.MILLISECONDS));
        }
        assertNotNull(converted.get(10, TimeUnit.SECONDS));
    }

    /** A store whose first {@code failures} attempts to name a callee fail. */
    private InMemoryDelegationAllowanceStore attachFails(int failures) {
        var left = new AtomicInteger(failures);
        var rows = new InMemoryDelegationAllowanceStore() {
            @Override
            public synchronized void attach(String id, String callee) {
                if (left.getAndDecrement() > 0) {
                    throw new DelegationStoreException("down", null);
                }
                super.attach(id, callee);
            }
        };
        DelegationLedger.install(ledger(rows));
        return rows;
    }

    @Test
    @DisplayName("a callee that cannot be recorded with the allowance is not sent the message")
    void calleeNotRecorded() throws Exception {
        var rows = attachFails(Integer.MAX_VALUE);
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        ConversationMemory caller = turn(1);

        String result = tool(caller).converseWithAgent("agent-b", "hello", CALLEE);

        assertTrue(result.contains("could not be recorded"), result);
        verify(service, never()).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        assertEquals(1.0, left(caller), 1e-9, "nothing ran, nothing held");
        assertTrue(rows.rows().isEmpty());
    }

    @Test
    @DisplayName("naming a started callee is tried once more")
    void calleeRecordedOnTheSecondAttempt() {
        var rows = attachFails(1);
        var hold = new MemoryDelegationBudget(turn(1), 0.8).admit();
        hold.started(CALLEE);
        assertEquals(CALLEE, rows.rows().getFirst().calleeConversationId());
    }

    @Test
    @DisplayName("a finished delegation leaves no record once the caller's turn is stored")
    void finishedLeavesNothing() {
        ConversationMemory caller = turn(1);
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit();
        assertEquals(1, store.rows().size());
        budget.charge(0.3);
        hold.finish(0.3);
        assertEquals(0.7, left(caller), 1e-9);
        assertEquals(1, store.rows().size());
        store(caller);
        assertTrue(store.rows().isEmpty());
        assertEquals(0.7, left(next(caller)), 1e-9);
    }

    @Test
    @DisplayName("the tool cut off by its own timeout charges nothing to the caller's step; the record carries the whole spend")
    void cutOffTool() throws Exception {
        var context = new HashMap<String, Context>();
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            context.putAll(call.getArgument(3));
            calleeRan(CALLEE, context, 0.05, 0.05, ConversationState.IN_PROGRESS);
            return new ConversationResult(CALLEE, null);
        });
        doAnswer(call -> {
            assertEquals(context.get(ClientContextGuard.KEY_DELEGATION_ALLOWANCE).getValue(),
                    call.<InputData>getArgument(6).getContext().get(ClientContextGuard.KEY_DELEGATION_ALLOWANCE).getValue());
            Thread.currentThread().interrupt();
            return null;
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        ConversationMemory caller = turn(1);

        String result = tool(caller).converseWithAgent("agent-b", "hello", null);

        assertTrue(Thread.interrupted(), "restored");
        assertTrue(result.contains("Stopped waiting"), result);
        assertNull(caller.getCurrentStep().getData(MemoryKeys.AUDIT_DELEGATED_COST));
        calleeRan(CALLEE, context, 0.05, 0.4, ConversationState.READY);
        assertEquals(0.55, left(turn(2)), 1e-9);
    }

    private ConverseWithAgentTool tool(ConversationMemory caller) {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowDelegation(true);
        return new ConverseWithAgentTool(service, "user-1", config, 0, null, null, null,
                new MemoryDelegationBudget(caller, config.getDelegationBudgetShare()), null);
    }

    @Test
    @DisplayName("an answered delegation through the tool is charged and leaves no record")
    void answeredThroughTheTool() throws Exception {
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            calleeRan(CALLEE, call.getArgument(3), 0.0, 0.0, ConversationState.READY);
            return new ConversationResult(CALLEE, null);
        });
        doAnswer(call -> {
            var answer = new SimpleConversationMemorySnapshot();
            answer.setConversationCost(0.25);
            call.<IConversationService.ConversationResponseHandler>getArgument(8).onComplete(answer);
            return null;
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        ConversationMemory caller = turn(1);
        tool(caller).converseWithAgent("agent-b", "hello", null);
        assertEquals(0.75, left(caller), 1e-9);
        store(caller);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("a cut-off call that fails with another exception charges nothing either")
    void cutOffWithAnotherException() throws Exception {
        var context = new HashMap<String, Context>();
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            context.putAll(call.getArgument(3));
            calleeRan(CALLEE, context, 0.05, 0.05, ConversationState.IN_PROGRESS);
            return new ConversationResult(CALLEE, null);
        });
        doAnswer(call -> {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("driver interrupted");
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        ConversationMemory caller = turn(1);

        tool(caller).converseWithAgent("agent-b", "hello", null);

        assertTrue(Thread.interrupted(), "still set");
        assertNull(caller.getCurrentStep().getData(MemoryKeys.AUDIT_DELEGATED_COST));
        calleeRan(CALLEE, context, 0.05, 0.4, ConversationState.READY);
        assertEquals(0.55, left(turn(2)), 1e-9);
    }

    private CreateSubAgentTool creator(ConversationMemory caller) throws Exception {
        var config = new DynamicAgentConfig();
        config.setEnabled(true);
        config.setAllowCreation(true);
        AgentSetupService setup = mock(AgentSetupService.class);
        when(setup.setupAgent(any(), any())).thenReturn(SetupResult.builder().action("setup_complete").agentId("sub-1").agentName("helper")
                .provider("openai").model("gpt-4o").deployed(true).deploymentStatus("READY").build());
        return new CreateSubAgentTool(setup, service, "agent-a", "user-1", config, new ArrayList<>(), new HashSet<>(), null, null,
                new MemoryDelegationBudget(caller, config.getDelegationBudgetShare()));
    }

    @Test
    @DisplayName("create_sub_agent: an answered first message is charged and leaves no record")
    void subAgentAnswered() throws Exception {
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            calleeRan(CALLEE, call.getArgument(3), 0.0, 0.0, ConversationState.READY);
            return new ConversationResult(CALLEE, null);
        });
        doAnswer(call -> {
            assertEquals(1, store.rows().size(), "stored while the sub-agent runs");
            var answer = new SimpleConversationMemorySnapshot();
            answer.setConversationCost(0.25);
            call.<IConversationService.ConversationResponseHandler>getArgument(8).onComplete(answer);
            return null;
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        ConversationMemory caller = turn(1);

        creator(caller).createSubAgent("helper", "You help.", null, null, "hello", false);

        assertEquals(0.75, left(caller), 1e-9);
        store(caller);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("create_sub_agent cut off by its own timeout: the record carries the whole spend")
    void subAgentCutOff() throws Exception {
        var context = new HashMap<String, Context>();
        when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
            context.putAll(call.getArgument(3));
            calleeRan(CALLEE, context, 0.05, 0.05, ConversationState.IN_PROGRESS);
            return new ConversationResult(CALLEE, null);
        });
        doAnswer(_ -> {
            Thread.currentThread().interrupt();
            return null;
        }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
        ConversationMemory caller = turn(1);

        creator(caller).createSubAgent("helper", "You help.", null, null, "hello", false);

        assertTrue(Thread.interrupted(), "restored");
        assertNull(caller.getCurrentStep().getData(MemoryKeys.AUDIT_DELEGATED_COST));
        assertEquals(0.2, left(turn(2)), 1e-9);
        calleeRan(CALLEE, context, 0.05, 0.4, ConversationState.READY);
        assertEquals(0.55, left(turn(2)), 1e-9);
    }

    @Test
    @DisplayName("an allowance that cannot be stored refuses the delegation, and says so")
    void storeDown() throws Exception {
        store.down = true;
        ConversationMemory caller = turn(1);
        String result = tool(caller).converseWithAgent("agent-b", "hello", null);
        assertTrue(result.contains("could not be recorded"), result);
        verify(service, never()).startConversation(any(), anyString(), any(), anyMap());
        assertEquals(0.0, caller.getSpendReservations().heldUsd());
        store.down = false;
        now = now.plusSeconds(5);
        assertTrue(new MemoryDelegationBudget(caller).admit().allowance().getAsDouble() > 0.0);
    }

    @Test
    @DisplayName("a failed read of earlier delegations refuses capped spending, is not repeated at once, never made under the turn's monitor, and tried again later")
    void failedReadsDoNotStallTheTurn() {
        timedOut(turn(1), CALLEE, 0.1);
        ConversationMemory caller = turn(2);
        var gate = new LlmSpendGate(null, new SimpleMeterRegistry());
        var reads = new AtomicInteger();
        var underMonitor = new AtomicInteger();
        var slow = mock(IDelegationAllowanceStore.class, delegatesTo(store));
        doAnswer(call -> {
            reads.incrementAndGet();
            if (Thread.holdsLock(caller.getSpendReservations())) {
                underMonitor.incrementAndGet();
            }
            return store.findByCaller(call.getArgument(0));
        }).when(slow).findByCaller(anyString());
        DelegationLedger.install(ledger(slow));

        store.down = true;
        for (int i = 0; i < 3; i++) {
            var refused = gate.admit(caller, 0.0, 0.0);
            assertFalse(refused.allowed());
            assertEquals(LlmSpendGate.REASON_DELEGATION_ACCOUNTING_UNAVAILABLE, refused.refusal().reason());
            assertEquals(LlmSpendGate.REASON_DELEGATION_ACCOUNTING_UNAVAILABLE, gate.check(caller).reason());
            assertEquals(LlmSpendGate.REASON_DELEGATION_ACCOUNTING_UNAVAILABLE, LoopSideCallSpend.refusal(caller, null, 0.0));
            assertEquals(0.0, left(caller));
            assertTrue(new MemoryDelegationBudget(caller).admit().storeUnavailable());
        }
        assertEquals(2, reads.get(), "asked, and once more");
        // the pause ends while the next caller waits for the monitor
        now = now.plusSeconds(60);
        assertFalse(caller.getSpendReservations().computeExclusively(() -> DelegationLedger.outstanding(caller).known()));
        assertEquals(0, underMonitor.get());

        store.down = false;
        assertEquals(0.2, left(caller), 1e-9, "1.0 less what the running callee still holds");
        assertTrue(gate.admit(caller, 0.0, 0.0).allowed());
        assertEquals(3, reads.get());
        assertEquals(0, underMonitor.get());
    }

    @Test
    @DisplayName("a read that fails once refuses nothing; one that failed slowly is not repeated at once")
    void oneFailedRead() {
        timedOut(turn(1), CALLEE, 0.0);
        for (Duration took : List.of(Duration.ofMillis(20), Duration.ofSeconds(30))) {
            var reads = new AtomicInteger();
            var flaky = mock(IDelegationAllowanceStore.class, delegatesTo(store));
            doAnswer(call -> {
                if (reads.incrementAndGet() == 1) {
                    now = now.plus(took);
                    throw new DelegationStoreException("blip", null);
                }
                return store.findByCaller(call.getArgument(0));
            }).when(flaky).findByCaller(anyString());
            DelegationLedger.install(ledger(flaky));
            boolean quick = took.toMillis() < 1000;

            assertEquals(quick ? 0.2 : 0.0, left(turn(2)), 1e-9, took.toString());
            assertEquals(quick ? 2 : 1, reads.get(), took.toString());
        }
    }

    @Test
    @DisplayName("a store that fails while a finished delegation is recorded does not make later turns count it twice")
    void failuresWhileFinishing() {
        for (String broken : List.of("findByParent", "finish", "delete")) {
            var down = new AtomicBoolean(true);
            var flaky = mock(IDelegationAllowanceStore.class, call -> {
                if (down.get() && call.getMethod().getName().equals(broken)) {
                    throw new DelegationStoreException("blip", null);
                }
                return delegatesTo(store).answer(call);
            });
            DelegationLedger.install(ledger(flaky));
            ConversationMemory caller = turn(1);
            var budget = new MemoryDelegationBudget(caller, 0.8);
            var hold = budget.admit();
            hold.started(CALLEE);
            calleeRan(CALLEE, marked(hold), 0.0, 0.3, ConversationState.READY);
            budget.charge(0.3);
            hold.finish(0.3);
            store(caller);
            down.set(false);

            assertEquals("finish".equals(broken) ? 0 : 1, store.rows().size(), broken);
            assertEquals(0.7, left(next(caller)), 1e-9, broken + ": nothing beyond what the caller's own steps carry");
            assertTrue(store.rows().isEmpty(), broken);
        }
    }

    @Test
    @DisplayName("a finished delegation whose charge was never stored with the caller still counts")
    void callerTurnNotStored() {
        ConversationMemory lost = turn(1);
        var budget = new MemoryDelegationBudget(lost, 0.8);
        var hold = budget.admit();
        hold.started(CALLEE);
        hold.messageSent();
        budget.charge(0.3);
        hold.finish(0.3);

        assertEquals(0.7, left(turn(1)), 1e-9, "the next turn starts from the conversation as it was before");
        assertEquals(0.7, left(turn(2)), 1e-9);
        ledger.conversationDeleted(CALLER);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("a charged step that is undone and then dropped is neither counted twice nor forgotten")
    void undoneCharge() {
        ConversationMemory caller = turn(1);
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit();
        budget.charge(0.3);
        hold.finish(0.3);
        // stored, but the node died before it removed the record
        caller.undoLastStep();
        assertEquals(1, store.rows().size());
        assertEquals(0.7, left(next(caller)), 1e-9);
        assertTrue(store.rows().isEmpty());
    }

    /** A caller whose finished callee left a delegation of its own open. */
    private record Chain(ConversationMemory caller, DelegationBudget.Hold hold, ConversationMemory callee, Map<String, Context> nestedContext) {
    }

    /**
     * 0.8 handed to the callee, which spends 0.1 and hands on 0.7 to one that runs.
     */
    private Chain chain() {
        ConversationMemory caller = turn(1);
        var budget = new MemoryDelegationBudget(caller, 0.8);
        var hold = budget.admit();
        Map<String, Context> context = marked(hold);
        hold.started(CALLEE);
        hold.messageSent();
        ConversationMemory callee = new ConversationMemory(CALLEE, "agent-b", 1, "user-1");
        callee.startNextStep();
        step(callee, context, 0.1);
        Map<String, Context> nestedContext = new HashMap<>();
        var nestedBudget = new MemoryDelegationBudget(callee, 1.0);
        var nestedHold = nestedBudget.admit();
        nestedContext.putAll(marked(nestedHold));
        nestedHold.started(NESTED);
        calleeRan(NESTED, nestedContext, 0.0, 0.0, ConversationState.IN_PROGRESS);
        nestedHold.messageSent();
        nestedHold.keep(nestedHold.allowance().getAsDouble());
        stored.put(CALLEE, ConversationMemoryUtilities.convertConversationMemory(callee));
        budget.charge(0.1);
        return new Chain(caller, hold, callee, nestedContext);
    }

    @Test
    @DisplayName("while the nested delegations cannot be read, the rest of the allowance stays held")
    void unknownNestedCost() {
        for (int failing : List.of(1, 2)) {
            store.rows().forEach(row -> store.delete(row.id()));
            var reads = new AtomicInteger(Integer.MIN_VALUE);
            var flaky = mock(IDelegationAllowanceStore.class, delegatesTo(store));
            doAnswer(call -> {
                if (reads.incrementAndGet() == failing) {
                    throw new DelegationStoreException("blip", null);
                }
                return store.findByParent(call.getArgument(0));
            }).when(flaky).findByParent(anyString());
            DelegationLedger.install(ledger(flaky));
            Chain chain = chain();

            reads.set(0);
            chain.hold().finish(0.1);

            assertEquals(0.7, chain.caller().getSpendReservations().heldUsd(), 1e-9, "read " + failing + " failed");
            assertEquals(1.0 - 0.1 - 0.7, left(next(chain.caller())), 1e-9, "a later turn reads it");
        }
    }

    @Test
    @DisplayName("deleting a callee whose own delegation is paused: the caller counts what that one costs in the end")
    void calleeDeletedWhileItsDelegationIsPaused() {
        Chain chain = chain();
        chain.hold().finish(0.1);
        calleeRan(NESTED, chain.nestedContext(), 0.0, 0.05, ConversationState.AWAITING_HUMAN);

        ledger.conversationDeleted(CALLEE);
        ledger.conversationDeleted(CALLEE);
        stored.remove(CALLEE);
        assertTrue(store.rows().stream().noneMatch(row -> CALLEE.equals(row.callerConversationId()) || CALLEE.equals(row.calleeConversationId())));
        assertEquals(1.0 - 0.1 - 0.7, left(next(chain.caller())), 1e-9, "still paused");

        calleeRan(NESTED, chain.nestedContext(), 0.0, 0.2, ConversationState.READY);
        assertEquals(1.0 - 0.1 - 0.2, left(next(chain.caller())), 1e-9, "resumed and done");
        assertEquals(1, store.rows().size(), "the nested one is part of it now");
        assertEquals(1.0 - 0.1 - 0.2, left(next(chain.caller())), 1e-9);
        ledger.conversationDeleted(CALLER);
        assertTrue(store.rows().isEmpty());
    }

    @Test
    @DisplayName("deleting the caller of such a chain leaves nothing, in whatever order its conversations go")
    void chainDeleted() {
        for (List<String> order : List.of(List.of(CALLEE, CALLER, NESTED), List.of(CALLER, CALLEE, NESTED), List.of(NESTED, CALLEE, CALLER))) {
            Chain chain = chain();
            chain.hold().finish(0.1);
            calleeRan(NESTED, chain.nestedContext(), 0.0, 0.05, ConversationState.AWAITING_HUMAN);
            order.forEach(id -> {
                ledger.conversationDeleted(id);
                stored.remove(id);
            });
            assertTrue(store.rows().isEmpty(), order + ": " + store.rows());
        }
    }

    @Test
    @DisplayName("a callee that cannot be read is not settled on deletion; the retry settles what it spent")
    void unreadableCalleeIsNotSettled() throws Exception {
        ConversationMemory first = turn(1);
        Map<String, Context> context = timedOut(first, CALLEE, 0.1);
        calleeRan(CALLEE, context, 0.0, 0.3, ConversationState.READY);
        List<DelegationAllowance> before = store.rows();
        when(conversations.loadConversationMemorySnapshot(CALLEE)).thenThrow(new IllegalStateException("down"));

        assertThrows(RuntimeException.class, () -> ledger.conversationDeleted(CALLEE));
        assertEquals(before, store.rows());
        assertEquals(0.2, left(next(first)), 1e-9, "a ceiling check still counts the allowance");

        doAnswer(_ -> stored.get(CALLEE)).when(conversations).loadConversationMemorySnapshot(CALLEE);
        ledger.conversationDeleted(CALLEE);
        stored.clear();
        assertEquals(0.7, left(next(first)), 1e-9);
    }

    @Test
    @DisplayName("a consultation that paused and was ended is recorded at exactly what was charged for it; one that could not be ended stays held")
    void endedScopedPause() throws Exception {
        for (boolean ends : List.of(true, false)) {
            store.rows().forEach(row -> store.delete(row.id()));
            if (!ends) {
                doThrow(new IllegalStateException("down")).when(service).endConversation(anyString(), anyString(), anyString());
            }
            when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
                calleeRan(CALLEE, call.getArgument(3), 0.0, 0.0, ConversationState.READY);
                return new ConversationResult(CALLEE, null);
            });
            doAnswer(call -> {
                var paused = new SimpleConversationMemorySnapshot();
                paused.setConversationState(ConversationState.AWAITING_HUMAN);
                paused.setConversationCost(0.2);
                call.<IConversationService.ConversationResponseHandler>getArgument(8).onComplete(paused);
                return null;
            }).when(service).say(any(), anyString(), anyString(), anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
            ConversationMemory caller = turn(1);
            var config = new DynamicAgentConfig();
            config.setEnabled(true);
            config.setAllowDelegation(true);
            var scope = new ConverseWithAgentTool.CallerScope("consult", "owner", Set.of("agent-b"), true);

            String result = new ConverseWithAgentTool(service, "user-1", config, 0, null, null, null, new MemoryDelegationBudget(caller, 0.8), null,
                    scope).converseWithAgent("agent-b", "hello", null);

            assertTrue(result.contains("needs a human approval"), result);
            assertEquals(ends ? (Double) 0.2 : null, store.rows().getFirst().calleeSpentUsd());
            assertEquals(ends ? 0.8 : 0.2, left(caller), 1e-9);
        }
    }

    @Test
    @DisplayName("a consultation found paused when its message is sent is charged once, and held on when it cannot be ended")
    void scopedPauseFoundOnSend() throws Exception {
        for (boolean ends : List.of(true, false)) {
            store.rows().forEach(row -> store.delete(row.id()));
            if (!ends) {
                doThrow(new IllegalStateException("down")).when(service).endConversation(anyString(), anyString(), anyString());
            }
            when(service.startConversation(any(), anyString(), any(), anyMap())).thenAnswer(call -> {
                calleeRan(CALLEE, call.getArgument(3), 0.2, 0.0, ConversationState.READY);
                return new ConversationResult(CALLEE, null);
            });
            doThrow(new IConversationService.ConversationAwaitingApprovalException("paused")).when(service).say(any(), anyString(), anyString(),
                    anyBoolean(), anyBoolean(), any(), any(), anyBoolean(), any());
            ConversationMemory caller = turn(1);
            var config = new DynamicAgentConfig();
            config.setEnabled(true);
            config.setAllowDelegation(true);
            var scope = new ConverseWithAgentTool.CallerScope("consult", "owner", Set.of("agent-b"), true);

            new ConverseWithAgentTool(service, "user-1", config, 0, null, null, null, new MemoryDelegationBudget(caller, 0.8), null, scope)
                    .converseWithAgent("agent-b", "hello", null);

            assertEquals(ends ? 0.8 : 0.2, left(caller), 1e-9, "ended: " + ends);
        }
    }

    @Test
    @DisplayName("deleting the callee settles the caller's record at the recorded spend; deleting the caller removes it")
    void deletion() {
        Map<String, Context> context = timedOut(turn(1), CALLEE, 0.0);
        calleeRan(CALLEE, context, 0.1, 0.2, ConversationState.AWAITING_HUMAN);
        ledger.conversationDeleted(CALLEE);
        stored.clear();
        DelegationAllowance row = store.rows().getFirst();
        assertNull(row.calleeConversationId());
        assertEquals(0.7, left(turn(2)), 1e-9);

        ledger.conversationDeleted(CALLER);
        assertTrue(store.rows().isEmpty());

        store.down = true;
        assertThrows(RuntimeException.class, () -> ledger.conversationDeleted(CALLER), "the conversation must be kept for a retry");
    }

    @Test
    @DisplayName("a conversation without a ceiling never reaches the store")
    void noCeilingNoStore() {
        IDelegationAllowanceStore untouched = mock(IDelegationAllowanceStore.class);
        DelegationLedger.install(ledger(untouched));
        ConversationMemory memory = turn(1);
        memory.setConversationCostCeilingUsd(-1.0);
        var budget = new MemoryDelegationBudget(memory, 0.8);
        var hold = budget.admit();
        assertTrue(hold.allowance().isEmpty());
        assertTrue(marked(hold).isEmpty());
        hold.started(CALLEE);
        hold.messageSent();
        budget.charge(0.5);
        hold.finish(0.5);
        var gate = new LlmSpendGate(null, new SimpleMeterRegistry());
        assertNull(gate.check(memory));
        assertTrue(gate.admit(memory, 0.0, 0.0).allowed());
        assertNull(LoopSideCallSpend.refusal(memory, null, 0.0));
        verifyNoInteractions(untouched);
        verifyNoInteractions(conversations);
    }
}
