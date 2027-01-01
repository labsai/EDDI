/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.delegation;

import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.DelegationCharges;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IConversationMemoryStore;
import ai.labs.eddi.engine.memory.SpendReservations;
import ai.labs.eddi.engine.memory.SpendReservations.OutstandingDelegations;
import ai.labs.eddi.engine.memory.MemoryKeys;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import io.quarkus.runtime.Startup;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.UUID;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps what a conversation's delegations may still cost it beyond the turn
 * that made them.
 * <p>
 * Within a turn, {@link SpendReservations} holds the money. A row here outlives
 * the turn: it is written when a delegation is admitted under a cost ceiling
 * and removed when the caller's <em>stored</em> conversation carries the whole
 * charge. A row that is left — the caller timed out, the callee paused, the
 * tool was cut off, the node died, the caller's turn could not be stored — is
 * counted by the caller's later turns: at the allowance while the callee can
 * still spend, at what the callee did spend once its turn is stored.
 * <p>
 * The caller's steps say what they have charged for which row
 * ({@link DelegationCharges}), and only the rest counts. The row does not
 * repeat it: a turn that was never stored charged nothing.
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

    /** Far above any {@code maxDelegationDepth} in use; stops a cycle. */
    private static final int MAX_DEPTH = 20;

    /** How long a failed read is not repeated. */
    static final Duration READ_PAUSE = Duration.ofSeconds(5);

    /** A read that failed faster than this is tried once more at once. */
    static final Duration QUICK_FAILURE = Duration.ofSeconds(1);

    /** Differences below it are rounding. */
    private static final double ROUNDING_USD = 1e-9;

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
     * When the store cannot answer: {@link OutstandingDelegations#UNKNOWN}, which
     * no ceiling allows. A quick failure is tried once more first; after that no
     * read is made for {@link #READ_PAUSE}, and none ever under the
     * {@link SpendReservations} monitor, where it would stall the turn's parallel
     * tool calls: read before taking it.
     */
    public static OutstandingDelegations outstanding(IConversationMemory memory) {
        DelegationLedger ledger = instance;
        if (ledger == null || memory == null || memory.getConversationId() == null) {
            return OutstandingDelegations.NONE;
        }
        SpendReservations live = memory.getSpendReservations();
        if (live != null && live.outstandingDelegations() == null
                && (Thread.holdsLock(live) || live.outstandingReadsPaused(ledger.clock.instant()))) {
            return OutstandingDelegations.UNKNOWN;
        }
        Instant asked = ledger.clock.instant();
        try {
            return ledger.load(memory);
        } catch (RuntimeException e) {
            LOGGER.debugf("Reading the outstanding delegations of conversation %s failed: %s", sanitize(memory.getConversationId()),
                    sanitize(e.getMessage()));
        }
        if (ledger.clock.instant().isBefore(asked.plus(QUICK_FAILURE))) {
            try {
                return ledger.load(memory);
            } catch (RuntimeException e) {
                LOGGER.debugf("Reading them once more failed, too: %s", sanitize(e.getMessage()));
            }
        }
        if (live != null) {
            live.pauseOutstandingReads(ledger.clock.instant().plus(READ_PAUSE));
        }
        LOGGER.warnf("The outstanding delegations of conversation %s could not be read; it makes no paid call until they can",
                sanitize(memory.getConversationId()));
        return OutstandingDelegations.UNKNOWN;
    }

    private OutstandingDelegations load(IConversationMemory memory) {
        SpendReservations live = memory.getSpendReservations();
        OutstandingDelegations known = live != null ? live.outstandingDelegations() : null;
        if (known != null) {
            return known;
        }
        Map<String, Double> charges = DelegationCharges.of(memory);
        double before = 0.0;
        double thisTurn = 0.0;
        for (DelegationAllowance row : store.findByCaller(memory.getConversationId())) {
            double usd = evaluate(row, charges.getOrDefault(row.id(), 0.0), 0).usd();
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
        var reachedBy = step != null ? step.<Object>getData(DelegationCharges.CONTEXT_ID) : null;
        store.add(new DelegationAllowance(id, reachedBy != null ? DelegationCharges.contextValue(reachedBy.getResult()) : null,
                memory.getConversationId(),
                memory.size(), null, allowanceUsd, 0.0, false, null, null, clock.instant().plus(ttl)));
        return id;
    }

    /**
     * The delegation runs in {@code calleeConversationId}. Tried twice.
     *
     * @return false when the row could not be told: it then counts at its allowance
     *         until it expires, and settles at nothing
     */
    public boolean started(String id, String calleeConversationId) {
        return quietly("name the callee of", id, () -> store.attach(id, calleeConversationId))
                || quietly("name the callee of", id, () -> store.attach(id, calleeConversationId));
    }

    /** The caller stops waiting for a callee that may go on. */
    public void letGo(String id, boolean anyTurn) {
        quietly("let go of", id, () -> store.letGo(id, anyTurn, clock.instant().plus(ttl)));
    }

    /**
     * The callee is done and the caller has charged {@code chargedUsd}, all of it.
     * The row goes once the caller's conversation is stored with that charge
     * ({@link #callerStored}), or at its next {@link #outstanding}.
     *
     * @param calleeConversationId
     *            null when the callee never ran
     * @return what delegations the callee made may still cost; empty when that
     *         could not be read
     */
    public OptionalDouble finished(IConversationMemory memory, String id, String calleeConversationId, double chargedUsd) {
        OptionalDouble nested = nestedUsd(id, calleeConversationId);
        boolean nothingNested = nested.isPresent() && !(nested.getAsDouble() > 0.0);
        if (nothingNested && !(chargedUsd > 0.0)) {
            if (!quietly("delete", id, () -> store.delete(id))) {
                quietly("delete", id, () -> store.delete(id));
            }
            return nested;
        }
        quietly("finish", id, () -> store.finish(id, chargedUsd));
        SpendReservations live = memory.getSpendReservations();
        if (nothingNested && live != null) {
            live.delegationCharged(id);
        }
        return nested;
    }

    private OptionalDouble nestedUsd(String id, String calleeConversationId) {
        try {
            List<DelegationAllowance> children = store.findByParent(id);
            Map<String, Double> charges = children.isEmpty() ? Map.of() : DelegationCharges.of(load(calleeConversationId));
            double nested = 0.0;
            for (DelegationAllowance child : children) {
                nested += evaluate(child, chargedFor(child, charges), 1).usd();
            }
            return OptionalDouble.of(nested);
        } catch (RuntimeException e) {
            LOGGER.warnf("What delegations below allowance %s may still cost could not be read: %s", id, sanitize(e.getMessage()));
            return OptionalDouble.empty();
        }
    }

    /**
     * {@code memory} was stored as {@code stored}: deletes the rows whose whole
     * charge that write carries. Never throws; a row that stays is dropped by the
     * caller's next {@link #outstanding}.
     */
    public static void callerStored(IConversationMemory memory, ConversationMemorySnapshot stored) {
        DelegationLedger ledger = instance;
        SpendReservations live = memory != null ? memory.getSpendReservations() : null;
        if (ledger == null || live == null || !live.hasChargedDelegations()) {
            return;
        }
        quietly("remove the charged", memory.getConversationId(), () -> {
            var charged = DelegationCharges.of(stored.getConversationSteps().getLast()).keySet();
            live.takeChargedDelegations(charged).forEach(ledger.store::delete);
        });
    }

    /**
     * Before a conversation is deleted: fixes what it cost the conversations that
     * delegated to it, and deletes the rows of its own delegations. One that such a
     * conversation still counts is kept without the deleted conversation's id,
     * until its callee is done.
     *
     * @throws RuntimeException
     *             when a store failed; the conversation must be kept for a retry
     */
    public void conversationDeleted(String conversationId) {
        List<DelegationAllowance> reachedBy = store.findByCallee(conversationId);
        List<DelegationAllowance> made = store.findByCaller(conversationId);
        if (reachedBy.isEmpty() && made.stream().allMatch(row -> row.parentId() == null)) {
            made.forEach(row -> deleteWithForgotten(row, 0));
            return;
        }
        ConversationMemorySnapshot conversation = load(conversationId);
        Map<String, Double> charges = DelegationCharges.of(conversation);
        for (DelegationAllowance row : made) {
            if (row.parentId() != null && store.find(row.parentId()).filter(parent -> parent.settledUsd() == null).isPresent()) {
                store.forgetCaller(row.id(), charges.getOrDefault(row.id(), 0.0));
            } else {
                deleteWithForgotten(row, 0);
            }
        }
        for (DelegationAllowance row : reachedBy) {
            store.finish(row.id(), observe(row, conversation).spentUsd());
            store.forgetCallee(row.id());
        }
    }

    /** Deletes a row and those below it whose caller is gone, children first. */
    private void deleteWithForgotten(DelegationAllowance row, int depth) {
        if (depth < MAX_DEPTH) {
            store.findByParent(row.id()).stream().filter(child -> child.callerConversationId() == null)
                    .forEach(child -> deleteWithForgotten(child, depth + 1));
        }
        store.delete(row.id());
    }

    private ConversationMemorySnapshot load(String conversationId) {
        try {
            return conversationId != null ? conversations.loadConversationMemorySnapshot(conversationId) : null;
        } catch (Exception e) {
            throw new DelegationStoreException("Conversation " + sanitize(conversationId) + " could not be read", e);
        }
    }

    /** What a row still counts for, and whether that can still change. */
    private record Amount(double usd, boolean settled) {
    }

    /** What {@code child}'s caller, whose steps carry {@code charges}, charged. */
    private static double chargedFor(DelegationAllowance child, Map<String, Double> charges) {
        return child.callerConversationId() == null ? child.chargedUsd() : charges.getOrDefault(child.id(), 0.0);
    }

    private static double rest(double totalUsd, double chargedUsd) {
        double rest = totalUsd - chargedUsd;
        return rest > ROUNDING_USD ? rest : 0.0;
    }

    /**
     * @param charged
     *            what the caller's stored steps carry for the row
     */
    private Amount evaluate(DelegationAllowance row, double charged, int depth) {
        if (row.settledUsd() != null) {
            return settle(row, row.settledUsd(), charged, List.of());
        }
        boolean expired = !clock.instant().isBefore(row.expiresAt());
        double open = rest(row.allowanceUsd(), charged);
        boolean known = row.calleeSpentUsd() != null;
        if (!known && row.calleeConversationId() == null) {
            // The start failed after it may have run, or the caller's node died.
            return expired ? settle(row, 0.0, charged, store.findByParent(row.id())) : new Amount(open, false);
        }
        if (depth >= MAX_DEPTH) {
            return new Amount(open, false);
        }
        List<DelegationAllowance> children = known ? store.findByParent(row.id()) : null;
        ConversationMemorySnapshot callee = null;
        if (children == null || children.stream().anyMatch(child -> child.callerConversationId() != null)) {
            try {
                callee = load(row.calleeConversationId());
            } catch (DelegationStoreException e) {
                LOGGER.debugf("%s; its delegation counts at its allowance", e.getMessage());
                return new Amount(known ? Math.max(open, rest(row.calleeSpentUsd(), charged)) : open, false);
            }
        }
        if (!known && callee == null) {
            // A deletion records the spend before the conversation goes, possibly since
            // the row was read: without this, that spend would be settled as nothing.
            Optional<DelegationAllowance> again = store.find(row.id());
            if (again.isEmpty()) {
                return new Amount(0.0, true);
            }
            if (again.get().calleeSpentUsd() != null || again.get().settledUsd() != null) {
                return evaluate(again.get(), charged, depth);
            }
        }
        if (children == null) {
            children = store.findByParent(row.id());
        }
        Progress progress = known ? new Progress(row.calleeSpentUsd(), true, false) : observe(row, callee);
        Map<String, Double> charges = DelegationCharges.of(callee);
        double total = progress.spentUsd();
        boolean nestedSettled = true;
        for (DelegationAllowance child : children) {
            Amount cost = evaluate(child, chargedFor(child, charges), depth + 1);
            total += cost.usd();
            nestedSettled &= cost.settled();
        }
        if (progress.finished() || (expired && !progress.paused())) {
            return nestedSettled ? settle(row, total, charged, children) : new Amount(rest(total, charged), false);
        }
        return new Amount(Math.max(open, rest(total, charged)), false);
    }

    /**
     * The delegation costs {@code totalUsd} for good. The row stays while the
     * caller has not charged all of it; {@code children} without a caller are part
     * of it now.
     */
    private Amount settle(DelegationAllowance row, double totalUsd, double charged, List<DelegationAllowance> children) {
        double rest = rest(totalUsd, charged);
        if (rest > 0.0 && row.settledUsd() == null) {
            store.settle(row.id(), totalUsd);
        }
        children.stream().filter(child -> child.callerConversationId() == null).forEach(child -> store.delete(child.id()));
        if (!(rest > 0.0)) {
            store.delete(row.id());
        }
        return new Amount(rest, true);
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
            spent += spentFor(steps.get(i), row.id(), last);
            // Step 0 is the start turn; the message turn is still to come unless the
            // caller said otherwise.
            seen |= last && (row.anyTurn() || i > 0);
            seen |= DelegationCharges.discardedSpend(steps.get(i)).containsKey(row.id());
        }
        if (callee.getRedoCache() != null) {
            for (ConversationStepSnapshot undone : callee.getRedoCache()) {
                boolean belongs = belongsTo(undone, row.id());
                spent += spentFor(undone, row.id(), belongs);
                seen |= belongs || DelegationCharges.discardedSpend(undone).containsKey(row.id());
            }
        }
        ConversationState state = callee.getConversationState();
        boolean paused = last && state == ConversationState.AWAITING_HUMAN;
        boolean running = last && state == ConversationState.IN_PROGRESS;
        return new Progress(spent, state == ConversationState.ENDED || (seen && !paused && !running), paused);
    }

    /**
     * What of {@code step}'s spend is {@code id}'s: its own cost when it ran for
     * it, and what it inherited from discarded turns noted as that delegation's.
     * Other inherited cost stays the conversation's alone.
     */
    private static double spentFor(ConversationStepSnapshot step, String id, boolean belongs) {
        double inherited = DelegationCharges.discardedSpend(step).getOrDefault(id, 0.0);
        return belongs ? Math.max(0.0, ConversationMemoryUtilities.stepCost(step) - discardedCost(step)) + inherited : inherited;
    }

    private static double discardedCost(ConversationStepSnapshot step) {
        if (step == null || step.getWorkflows() == null) {
            return 0.0;
        }
        return step.getWorkflows().stream().filter(run -> run != null && run.getLifecycleTasks() != null)
                .flatMap(run -> run.getLifecycleTasks().stream())
                .filter(data -> data != null && MemoryKeys.AUDIT_DISCARDED_COST.equals(data.getKey()))
                .mapToDouble(data -> data.getResult() instanceof Number cost && cost.doubleValue() > 0.0 ? cost.doubleValue() : 0.0).sum();
    }

    private static boolean belongsTo(ConversationStepSnapshot step, String id) {
        if (step == null || step.getWorkflows() == null) {
            return false;
        }
        return step.getWorkflows().stream().filter(run -> run != null && run.getLifecycleTasks() != null)
                .flatMap(run -> run.getLifecycleTasks().stream())
                .anyMatch(data -> data != null && DelegationCharges.CONTEXT_ID.equals(data.getKey())
                        && id.equals(DelegationCharges.contextValue(data.getResult())));
    }

    /** @return whether it worked */
    private static boolean quietly(String what, String id, Runnable work) {
        try {
            work.run();
            return true;
        } catch (RuntimeException e) {
            // The row stays as it was, which counts too much rather than too little.
            LOGGER.warnf("Could not %s delegation allowance %s: %s", what, sanitize(id), sanitize(e.getMessage()));
            return false;
        }
    }
}
