/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.SpendReservations;
import ai.labs.eddi.engine.memory.SpendReservations.OutstandingDelegations;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps what a conversation's delegations may still cost it beyond the turn
 * that made them.
 * <p>
 * Within a turn, {@link SpendReservations} holds the money. A row here outlives
 * the turn: it is written when a delegation is admitted under a cost ceiling
 * and removed when the caller has charged the finished callee to its own steps.
 * A row that is left — the caller timed out, the callee paused, the tool was
 * cut off, the node died — is counted by the caller's later turns: at the
 * allowance while the callee can still spend, at what the callee did spend once
 * its turn is stored.
 * <p>
 * The callee does not report anything. Its turns carry the row's id in their
 * context, so what the delegation cost is read off the steps the callee
 * conversation stored. A delegation the callee made in such a turn is a row
 * with that row as its parent, and is counted into it.
 * <p>
 * Conversations without a ceiling never reach the store.
 */
@Startup
@ApplicationScoped
public class DelegationLedger {

    private static final Logger LOGGER = Logger.getLogger(DelegationLedger.class);

    private static final String CONTEXT_ID = "context:" + ClientContextGuard.KEY_DELEGATION_ALLOWANCE;

    /** Far above any {@code maxDelegationDepth} in use; stops a cycle. */
    private static final int MAX_DEPTH = 20;

    /** How long a turn goes on without asking again after a failed read. */
    static final Duration READ_PAUSE = Duration.ofSeconds(5);

    private static volatile DelegationLedger instance;

    private final IDelegationAllowanceStore store;
    private final IConversationMemoryStore conversations;
    private final Duration ttl;
    private final Clock clock;

    @Inject
    public DelegationLedger(IDelegationAllowanceStore store, IConversationMemoryStore conversations,
            @ConfigProperty(name = "eddi.delegation.allowance-ttl", defaultValue = "1h") Duration ttl) {
        this(store, conversations, ttl, Clock.systemUTC());
        instance = this;
    }

    /** Explicit clock, not installed (tests). */
    public DelegationLedger(IDelegationAllowanceStore store, IConversationMemoryStore conversations, Duration ttl, Clock clock) {
        this.store = store;
        this.conversations = conversations;
        this.ttl = ttl;
        this.clock = clock;
    }

    @PreDestroy
    void uninstall() {
        if (instance == this) {
            instance = null;
        }
    }

    /** Installs {@code ledger}; null removes it. A test seam. */
    public static void install(DelegationLedger ledger) {
        instance = ledger;
    }

    /** The node's ledger, or null when there is none (unit tests). */
    public static DelegationLedger installed() {
        return instance;
    }

    /**
     * What delegations made before {@code memory} was loaded may still cost it.
     * Read once per loaded conversation, so call it only when a ceiling applies.
     * When the store cannot answer: nothing — a turn does not fail over it, and
     * {@link #open} refuses new delegations. A failed read is not repeated for
     * {@link #READ_PAUSE}, and none is made under the {@link SpendReservations}
     * monitor, where it would stall the turn's parallel tool calls: read before
     * taking it.
     */
    public static OutstandingDelegations outstanding(IConversationMemory memory) {
        DelegationLedger ledger = instance;
        if (ledger == null || memory == null || memory.getConversationId() == null) {
            return OutstandingDelegations.NONE;
        }
        SpendReservations live = memory.getSpendReservations();
        if (live != null && live.outstandingDelegations() == null
                && (Thread.holdsLock(live) || live.outstandingReadsPaused(ledger.clock.instant()))) {
            return OutstandingDelegations.NONE;
        }
        try {
            return ledger.load(memory);
        } catch (RuntimeException e) {
            if (live != null) {
                live.pauseOutstandingReads(ledger.clock.instant().plus(READ_PAUSE));
            }
            LOGGER.warnf("The outstanding delegations of conversation %s could not be read and are not counted now: %s",
                    sanitize(memory.getConversationId()), sanitize(e.getMessage()));
            return OutstandingDelegations.NONE;
        }
    }

    private OutstandingDelegations load(IConversationMemory memory) {
        SpendReservations live = memory.getSpendReservations();
        OutstandingDelegations known = live != null ? live.outstandingDelegations() : null;
        if (known != null) {
            return known;
        }
        double before = 0.0;
        double thisTurn = 0.0;
        for (DelegationAllowance row : store.findByCaller(memory.getConversationId())) {
            double usd = evaluate(row, 0, false).usd();
            if (row.callerStep() < memory.size()) {
                before += usd;
            } else {
                // made by this very turn before it paused and was loaded again
                thisTurn += usd;
            }
        }
        OutstandingDelegations found = new OutstandingDelegations(before, thisTurn);
        // The first result stays: one read later could contain a row this turn has
        // written since, which its live reservation already holds.
        return live != null ? live.rememberOutstanding(found) : found;
    }

    /**
     * Writes the row of a delegation {@code memory}'s current turn was admitted.
     *
     * @return its id
     * @throws RuntimeException
     *             when the store failed; the delegation must not run
     */
    public String open(IConversationMemory memory, double allowanceUsd) {
        load(memory);
        String id = UUID.randomUUID().toString();
        var step = memory.getCurrentStep();
        var reachedBy = step != null ? step.<Object>getData(CONTEXT_ID) : null;
        store.add(new DelegationAllowance(id, reachedBy != null ? contextValue(reachedBy.getResult()) : null, memory.getConversationId(),
                memory.size(), null, allowanceUsd, 0.0, false, null, clock.instant().plus(ttl)));
        return id;
    }

    /** The delegation runs in {@code calleeConversationId}. */
    public void started(String id, String calleeConversationId) {
        quietly("name the callee of", id, () -> store.attach(id, calleeConversationId));
    }

    /**
     * The caller stops waiting for a callee that may go on, having charged
     * {@code chargedUsd} to its own steps.
     */
    public void letGo(String id, double chargedUsd, boolean anyTurn) {
        quietly("let go of", id, () -> store.letGo(id, chargedUsd, anyTurn, clock.instant().plus(ttl)));
    }

    /**
     * The callee is done and the caller has charged {@code chargedUsd}, all of it.
     * When the store fails, one more write is tried: the row must go or carry
     * {@code chargedUsd}, or later turns count that amount a second time.
     *
     * @return what delegations the callee made may still cost; the row then stays
     *         for them
     */
    public double finished(String id, double chargedUsd) {
        double nested = 0.0;
        boolean nothingOwed = false;
        try {
            for (DelegationAllowance child : store.findByParent(id)) {
                nested += evaluate(child, 1, false).usd();
            }
            nothingOwed = !(nested > 0.0);
            close(id, chargedUsd, nothingOwed);
        } catch (RuntimeException e) {
            LOGGER.debugf("Finishing delegation allowance %s failed; trying once more: %s", id, sanitize(e.getMessage()));
            boolean delete = nothingOwed;
            quietly("finish", id, () -> close(id, chargedUsd, delete));
        }
        return nested;
    }

    /** Deletes the row, or keeps it for what nested delegations may still cost. */
    private void close(String id, double chargedUsd, boolean delete) {
        if (delete) {
            store.delete(id);
        } else {
            store.letGo(id, chargedUsd, true, clock.instant().plus(ttl));
        }
    }

    /**
     * Before a conversation is deleted: fixes what it cost the conversations that
     * delegated to it, and deletes the rows of its own delegations.
     *
     * @throws RuntimeException
     *             when the store failed; the conversation must be kept for a retry
     */
    public void conversationDeleted(String conversationId) {
        for (DelegationAllowance row : store.findByCallee(conversationId)) {
            Amount cost = evaluate(row, 0, true);
            if (!cost.settled()) {
                settle(row, cost.usd());
            }
        }
        store.deleteByCaller(conversationId);
    }

    /** What a row counts for, and whether that can still change. */
    private record Amount(double usd, boolean settled) {
    }

    private Amount evaluate(DelegationAllowance row, int depth, boolean calleeGoes) {
        if (row.settledUsd() != null) {
            return new Amount(row.settledUsd(), true);
        }
        boolean expired = !clock.instant().isBefore(row.expiresAt());
        double open = Math.max(0.0, row.allowanceUsd() - row.chargedUsd());
        if (row.calleeConversationId() == null) {
            // The start failed after it may have run, or the caller's node died.
            return expired ? settle(row, 0.0) : new Amount(open, false);
        }
        if (depth >= MAX_DEPTH) {
            return new Amount(open, false);
        }
        Progress progress;
        try {
            progress = observe(row, conversations.loadConversationMemorySnapshot(row.calleeConversationId()));
        } catch (Exception e) {
            LOGGER.debugf("Conversation %s could not be read; its delegation counts at its allowance: %s",
                    sanitize(row.calleeConversationId()), sanitize(e.getMessage()));
            return new Amount(open, false);
        }
        double nested = 0.0;
        boolean nestedSettled = true;
        for (DelegationAllowance child : store.findByParent(row.id())) {
            Amount cost = evaluate(child, depth + 1, false);
            nested += cost.usd();
            nestedSettled &= cost.settled();
        }
        double owed = Math.max(0.0, progress.spentUsd() + nested - row.chargedUsd());
        if (progress.finished() || calleeGoes || (expired && !progress.paused())) {
            return nestedSettled ? settle(row, owed) : new Amount(owed, false);
        }
        return new Amount(Math.max(open, owed), false);
    }

    private Amount settle(DelegationAllowance row, double usd) {
        if (usd > 0.0) {
            store.settle(row.id(), usd);
        } else {
            store.delete(row.id());
        }
        return new Amount(usd, true);
    }

    /** How far the callee's stored conversation has got with a delegation. */
    private record Progress(double spentUsd, boolean finished, boolean paused) {
    }

    private static Progress observe(DelegationAllowance row, ConversationMemorySnapshot callee) {
        if (callee == null) {
            return new Progress(0.0, true, false); // deleted
        }
        double spent = 0.0;
        boolean seen = false;
        boolean last = false;
        List<ConversationStepSnapshot> steps = callee.getConversationSteps();
        for (int i = 0; i < steps.size(); i++) {
            last = belongsTo(steps.get(i), row.id());
            if (last) {
                spent += ConversationMemoryUtilities.stepCost(steps.get(i));
                // Step 0 is the start turn; the message turn is still to come unless the
                // caller said otherwise.
                seen |= row.anyTurn() || i > 0;
            }
        }
        if (callee.getRedoCache() != null) {
            for (ConversationStepSnapshot undone : callee.getRedoCache()) {
                if (belongsTo(undone, row.id())) {
                    spent += ConversationMemoryUtilities.stepCost(undone);
                    seen = true;
                }
            }
        }
        ConversationState state = callee.getConversationState();
        boolean paused = last && state == ConversationState.AWAITING_HUMAN;
        boolean running = last && state == ConversationState.IN_PROGRESS;
        return new Progress(spent, state == ConversationState.ENDED || (seen && !paused && !running), paused);
    }

    private static boolean belongsTo(ConversationStepSnapshot step, String id) {
        if (step == null || step.getWorkflows() == null) {
            return false;
        }
        return step.getWorkflows().stream().filter(run -> run != null && run.getLifecycleTasks() != null)
                .flatMap(run -> run.getLifecycleTasks().stream())
                .anyMatch(data -> data != null && CONTEXT_ID.equals(data.getKey()) && id.equals(contextValue(data.getResult())));
    }

    /** A context entry's value; a stored one may come back as a map. */
    private static String contextValue(Object context) {
        Object value = context instanceof Context entry ? entry.getValue() : context instanceof Map<?, ?> map ? map.get("value") : null;
        return value != null ? String.valueOf(value) : null;
    }

    private static void quietly(String what, String id, Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            // The row stays as it was, which counts too much rather than too little.
            LOGGER.warnf("Could not %s delegation allowance %s: %s", what, id, sanitize(e.getMessage()));
        }
    }
}
