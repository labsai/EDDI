/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.memory.ConversationMemoryUtilities;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;
import ai.labs.eddi.engine.tenancy.QuotaRefusal;

import java.util.Map;
import java.util.OptionalDouble;
import java.util.concurrent.RejectedExecutionException;

/**
 * The delegating conversation's cost ceiling, as the delegation tools see it
 * ({@link ConverseWithAgentTool}, {@link CreateSubAgentTool}).
 * <p>
 * A delegated turn runs in a conversation of its own, so without this its spend
 * reached none of the caller's ceilings — {@code maxCostPerConversationUsd}, a
 * schedule's {@code maxCostPerFire} — and only the tenant's monthly budget
 * stopped a model that kept delegating. Two halves:
 * <ul>
 * <li><b>Before</b> the turn, {@link #remainingUsd} is handed to the callee as
 * the reserved context {@value ClientContextGuard#KEY_DELEGATION_MAX_COST},
 * which its own spend gate takes as a ceiling for that turn (the tighter of it
 * and the callee's own wins). A caller with nothing left does not
 * delegate.</li>
 * <li><b>After</b> the turn, {@link #charge} adds what the callee's
 * conversation spent onto the caller's current step, where the caller's
 * ceilings count it.</li>
 * </ul>
 */
public interface DelegationBudget {

    /** No ceiling to pass down and nowhere to charge — direct construction. */
    DelegationBudget UNLIMITED = new DelegationBudget() {
        @Override
        public OptionalDouble remainingUsd() {
            return OptionalDouble.empty();
        }

        @Override
        public void charge(double usd) {
            // nothing to charge
        }
    };

    /**
     * What the caller may still spend this turn under its effective ceiling, never
     * negative; empty when no ceiling applies.
     */
    OptionalDouble remainingUsd();

    /**
     * Records {@code usd} the callee spent against the caller. Non-finite and
     * non-positive amounts are ignored.
     */
    void charge(double usd);

    /**
     * Holds {@code usd} against the caller's ceiling for the rest of this turn
     * without recording it as spent — for a delegated turn the caller stopped
     * waiting for, which may still spend up to the allowance it was handed. The
     * same money then cannot be handed out again in this turn. Default: nothing.
     */
    default void reserve(double usd) {
    }

    /**
     * One admitted delegation: the allowance handed down, held against the caller's
     * ceiling from admission until it is settled, so parallel delegations of one
     * turn cannot each be handed the same remaining money.
     */
    interface Hold {
        /** Holds nothing and allows without a ceiling — where nothing is admitted. */
        Hold NONE = new Hold() {
            @Override
            public OptionalDouble allowance() {
                return OptionalDouble.empty();
            }

            @Override
            public void release() {
                // nothing held
            }

            @Override
            public void keep(double usd) {
                // nothing held
            }
        };

        /** What the delegation may spend; empty when no ceiling applies. */
        OptionalDouble allowance();

        /**
         * The delegated turn is over (finished or failed): stop holding. Idempotent.
         */
        void release();

        /**
         * The caller stopped waiting while the delegated turn may still run: hold
         * {@code usd} for the rest of this turn instead of the whole allowance. The
         * difference is what the caller has charged.
         */
        void keep(double usd);

        /**
         * As {@link #release}, for a turn that is over with {@code chargedUsd} charged
         * in all, which may follow {@link #keep}. What the callee's own delegations may
         * still cost stays held.
         */
        default void finish(double chargedUsd) {
            release();
        }

        /**
         * The caller is being cut off and may not get to store a charge: nothing is
         * charged, and the stored allowance alone accounts for the delegation.
         *
         * @return false when there is no stored allowance; settle as usual then
         */
        default boolean abandon() {
            return false;
        }

        /** Marks the turns of this delegation in the context handed to the callee. */
        default void mark(Map<String, Context> context) {
        }

        /**
         * The delegation runs in {@code conversationId}.
         *
         * @return false when that could not be stored with the allowance: a message not
         *         yet sent must then not be sent
         */
        default boolean started(String conversationId) {
            return true;
        }

        /**
         * Charges {@code usd} of this delegation to {@code budget}. A stored allowance
         * notes it in the same write, so no snapshot holds one without the other.
         */
        default void charge(DelegationBudget budget, double usd) {
            budget.charge(usd);
        }

        /** The delegated message is about to be sent; until then only a start ran. */
        default void messageSent() {
        }

        /**
         * Whether the delegation is refused (allowance {@code 0}) because the allowance
         * store failed, not because nothing is left.
         */
        default boolean storeUnavailable() {
            return false;
        }
    }

    /**
     * Admits a delegation: reads the remaining allowance and holds it in one step.
     * Default: no hold — the allowance is {@link #remainingUsd()}, and
     * {@link Hold#keep} falls back to {@link #reserve}.
     */
    default Hold admit() {
        OptionalDouble remaining = remainingUsd();
        DelegationBudget self = this;
        return new Hold() {
            @Override
            public OptionalDouble allowance() {
                return remaining;
            }

            @Override
            public void release() {
                // nothing held
            }

            @Override
            public void keep(double usd) {
                self.reserve(usd);
            }
        };
    }

    /**
     * Settles a delegated turn whose outcome the caller did not get (a timeout, a
     * failure after the start): charges what the callee's conversation has recorded
     * since {@code costBefore} — read now — and, when {@code stillRunning},
     * reserves the rest of {@code allowance}.
     */
    static void settleUnfinished(DelegationBudget budget, IConversationService conversationService, String conversationId,
                                 double costBefore, OptionalDouble allowance, boolean stillRunning) {
        settleUnfinished(budget, null, conversationService, conversationId, costBefore, allowance, stillRunning);
    }

    /**
     * As above, settling {@code hold} too: released, or — when {@code stillRunning}
     * — kept at the rest of {@code allowance}, the ORIGINAL allowance handed down
     * (what was observed since {@code costBefore} already includes a start turn's
     * spend; subtracting it from a reduced allowance would count it twice).
     */
    static void settleUnfinished(DelegationBudget budget, Hold hold, IConversationService conversationService, String conversationId,
                                 double costBefore, OptionalDouble allowance, boolean stillRunning) {
        settleUnfinished(budget, hold, conversationService, conversationId, costBefore, Double.NaN, allowance, stillRunning);
    }

    /**
     * As above, with {@code knownCost}: the callee conversation's total as last
     * read successfully during this delegation (its start turn's, say), or
     * {@code NaN} when none was. When the settlement read fails, that total is
     * still spent: charging only from {@code costBefore} would charge nothing and
     * free the hold while the callee had already spent it. A read that succeeds is
     * charged as it stands.
     *
     * @return what was charged
     */
    static double settleUnfinished(DelegationBudget budget, Hold hold, IConversationService conversationService, String conversationId,
                                   double costBefore, double knownCost, OptionalDouble allowance, boolean stillRunning) {
        if (budget == null) {
            return 0.0;
        }
        double observed = 0.0;
        if (conversationId != null) {
            double now = costOf(conversationService, conversationId, Double.NaN);
            if (Double.isNaN(now)) {
                now = Double.isFinite(knownCost) && knownCost > costBefore ? knownCost : costBefore;
            }
            observed = Double.isFinite(now - costBefore) && now - costBefore > 0.0 ? now - costBefore : 0.0;
            if (hold != null) {
                hold.charge(budget, observed);
            } else {
                budget.charge(observed);
            }
        }
        double rest = allowance != null && allowance.isPresent() ? Math.max(0.0, allowance.getAsDouble() - observed) : 0.0;
        if (hold != null) {
            if (stillRunning && conversationId != null && rest > 0.0) {
                hold.keep(rest);
            } else {
                hold.finish(observed);
            }
        } else if (stillRunning && conversationId != null && rest > 0.0) {
            budget.reserve(rest);
        }
        return observed;
    }

    /**
     * Whether a failed {@code startConversation} provably refused before its start
     * turn ran — the refusals it raises before any paid work: the agent is not
     * ready, processing is restricted (GDPR Art. 18), the tenant quota or its
     * accounting refused, the node is shutting down or at its in-flight turn limit.
     * Any other failure (storing the memory, writing the descriptor, a runtime
     * error) can come after the start turn ran and spent, and the service returns
     * no conversation id to read that spend from.
     */
    static boolean startRefusedBeforeRunning(Throwable failure) {
        // RejectedExecutionException: shutting down, the in-flight turn limit and an
        // unreadable quota store, all raised before the start turn is admitted.
        return failure instanceof IConversationService.AgentNotReadyException
                || failure instanceof ProcessingRestrictedException
                || failure instanceof QuotaRefusal
                || failure instanceof RejectedExecutionException;
    }

    /**
     * Settles a hold after {@code startConversation} failed: released when the
     * start provably ran nothing ({@link #startRefusedBeforeRunning}), else kept at
     * the whole allowance for the rest of this turn, as when the start turn's spend
     * could not be read — nothing is charged, since an unknown spend is not a spent
     * one, but the money cannot be handed out again.
     */
    static void settleFailedStart(Hold hold, OptionalDouble allowance, Throwable failure) {
        if (hold == null) {
            return;
        }
        if (!startRefusedBeforeRunning(failure) && allowance != null && allowance.isPresent() && allowance.getAsDouble() > 0.0) {
            hold.keep(allowance.getAsDouble());
        } else {
            hold.release();
        }
    }

    /**
     * Adds the remaining allowance to a delegation's context, when a ceiling
     * applies.
     */
    static void addCeiling(Map<String, Context> context, OptionalDouble remaining) {
        if (remaining != null && remaining.isPresent()) {
            context.put(ClientContextGuard.KEY_DELEGATION_MAX_COST,
                    new Context(Context.ContextType.string, String.valueOf(remaining.getAsDouble())));
        }
    }

    /**
     * What is left of {@code allowance} once a conversation's start turn spent
     * {@code startCost} — never negative; empty stays empty.
     */
    static OptionalDouble remainderAfter(OptionalDouble allowance, double startCost) {
        if (allowance == null || allowance.isEmpty()) {
            return OptionalDouble.empty();
        }
        double spent = Double.isFinite(startCost) && startCost > 0.0 ? startCost : 0.0;
        return OptionalDouble.of(Math.max(0.0, allowance.getAsDouble() - spent));
    }

    /**
     * The spend a conversation has recorded so far. When it cannot be read,
     * {@code ifUnknown}: {@code NaN} lets the caller tell unknown from spent (a
     * start turn whose cost is unreadable refuses the next turn without charging
     * anything).
     */
    static double costOf(IConversationService conversationService, String conversationId, double ifUnknown) {
        double cost = observe(conversationService, conversationId).cost();
        return Double.isNaN(cost) ? ifUnknown : cost;
    }

    /**
     * A delegated conversation as read once: its recorded spend ({@code NaN} when
     * it could not be read) and whether it is paused for human approval.
     */
    record Observed(double cost, boolean awaitingHuman) {
    }

    /**
     * Reads the delegated conversation once — its spend and whether its last turn
     * paused for approval (a start turn can pause before the message is sent).
     */
    static Observed observe(IConversationService conversationService, String conversationId) {
        try {
            ConversationMemorySnapshot snapshot = conversationService.getConversationMemorySnapshot(conversationId);
            return new Observed(ConversationMemoryUtilities.totalCost(snapshot),
                    snapshot != null && snapshot.getConversationState() == ConversationState.AWAITING_HUMAN);
        } catch (Exception e) {
            return new Observed(Double.NaN, false);
        }
    }

    /**
     * Settles a delegated turn that paused for human approval: {@code spent} is
     * charged, and the rest of {@code allowance} — the ORIGINAL allowance handed
     * down — stays held for the rest of the caller's turn instead of being
     * released. The paused turn is not over: a reviewer can resume it on the same
     * step, within the ceiling it was handed, so that money must not be handed to
     * another delegation of this turn.
     */
    static void settlePaused(DelegationBudget budget, Hold hold, double spent, OptionalDouble allowance) {
        double charged = Double.isFinite(spent) && spent > 0.0 ? spent : 0.0;
        if (hold == null) {
            if (budget != null) {
                budget.charge(charged);
            }
            return;
        }
        if (budget != null) {
            hold.charge(budget, charged);
        }
        double rest = allowance != null && allowance.isPresent() ? Math.max(0.0, allowance.getAsDouble() - charged) : 0.0;
        if (rest > 0.0) {
            hold.keep(rest);
        } else {
            hold.finish(charged);
        }
    }

    /**
     * What the callee's conversation spent between {@code costBefore} and the
     * snapshot its turn returned — {@code 0} when either is unknown or the total
     * did not grow.
     */
    static double spentSince(double costBefore, SimpleConversationMemorySnapshot after) {
        if (after == null || after.getConversationCost() == null) {
            return 0.0;
        }
        double delta = after.getConversationCost() - costBefore;
        return Double.isFinite(delta) && delta > 0.0 ? delta : 0.0;
    }
}
