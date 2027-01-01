/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.engine.memory.IConversationMemory.IConversationStep;
import ai.labs.eddi.engine.memory.IConversationMemory.IWritableConversationStep;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot.ConversationStepSnapshot;
import ai.labs.eddi.engine.memory.model.Data;
import ai.labs.eddi.engine.model.Context;
import ai.labs.eddi.engine.security.ClientContextGuard;

import java.util.Collection;
import java.util.HashMap;
import java.util.Map;

/**
 * What a conversation's steps say they have charged for each delegation
 * ({@link MemoryKeys#AUDIT_DELEGATION_CHARGES}). Stored in the same write as
 * the charge itself, so a stored conversation answers whether it carries it.
 */
public final class DelegationCharges {

    /** The context entry naming the delegation a callee's step ran for. */
    public static final String CONTEXT_ID = "context:" + ClientContextGuard.KEY_DELEGATION_ALLOWANCE;

    private DelegationCharges() {
    }

    /** A context entry's value; a stored one may come back as a map. */
    public static String contextValue(Object context) {
        Object value = context instanceof Context entry ? entry.getValue() : context instanceof Map<?, ?> map ? map.get("value") : null;
        return value != null ? String.valueOf(value) : null;
    }

    /**
     * What discarding {@code steps} takes from each delegation that reached this
     * conversation: a step's spend under the delegation it ran for, and what it had
     * itself inherited from earlier discarded steps.
     */
    static Map<String, Double> discardedSpendOf(Collection<IConversationStep> steps) {
        Map<String, Double> total = new HashMap<>();
        for (IConversationStep step : steps) {
            Map<String, Double> spend = new HashMap<>();
            IData<Object> inherited = step.getData(MemoryKeys.AUDIT_DISCARDED_DELEGATION_SPEND);
            addTo(spend, inherited != null ? inherited.getResult() : null);
            IData<Object> reachedBy = step.getData(CONTEXT_ID);
            String own = reachedBy != null ? contextValue(reachedBy.getResult()) : null;
            if (own != null) {
                // Cost it inherited is this delegation's only where noted above.
                IData<Object> discarded = step.getData(MemoryKeys.AUDIT_DISCARDED_COST);
                double unnoted = discarded != null && discarded.getResult() instanceof Number cost && cost.doubleValue() > 0.0
                        ? cost.doubleValue()
                        : 0.0;
                spend.merge(own, Math.max(0.0, ConversationMemory.recordedSpend(step) - unnoted), Double::sum);
            }
            spend.forEach((id, usd) -> {
                if (usd > 0.0) {
                    total.merge(id, usd, Double::sum);
                }
            });
        }
        return total;
    }

    /** Notes on {@code step} that {@code usd} is charged for {@code id} in all. */
    public static void record(IWritableConversationStep step, String id, double usd) {
        synchronized (step) {
            Map<String, Double> charges = new HashMap<>();
            addTo(charges, valueOf(step));
            charges.put(id, usd);
            step.storeData(new Data<>(MemoryKeys.AUDIT_DELEGATION_CHARGES, charges));
        }
    }

    /** Every charge {@code memory} carries, undone steps included. */
    public static Map<String, Double> of(IConversationMemory memory) {
        Map<String, Double> charges = new HashMap<>();
        var steps = memory.getAllSteps();
        if (steps != null) {
            for (IData<Object> data : steps.<Object>getExactDataPerStep(MemoryKeys.AUDIT_DELEGATION_CHARGES)) {
                addTo(charges, data != null ? data.getResult() : null);
            }
        }
        charges.putAll(ofSteps(memory.getRedoCache()));
        return charges;
    }

    static Map<String, Double> ofSteps(Collection<IConversationStep> steps) {
        Map<String, Double> charges = new HashMap<>();
        if (steps != null) {
            steps.forEach(step -> addTo(charges, valueOf(step)));
        }
        return charges;
    }

    /** As {@link #of(IConversationMemory)}; empty for {@code null}. */
    public static Map<String, Double> of(ConversationMemorySnapshot snapshot) {
        Map<String, Double> charges = new HashMap<>();
        if (snapshot != null) {
            snapshot.getConversationSteps().forEach(step -> charges.putAll(of(step)));
            if (snapshot.getRedoCache() != null) {
                snapshot.getRedoCache().forEach(step -> charges.putAll(of(step)));
            }
        }
        return charges;
    }

    public static Map<String, Double> of(ConversationStepSnapshot step) {
        return read(step, MemoryKeys.AUDIT_DELEGATION_CHARGES);
    }

    /** {@link MemoryKeys#AUDIT_DISCARDED_DELEGATION_SPEND} of a stored step. */
    public static Map<String, Double> discardedSpend(ConversationStepSnapshot step) {
        return read(step, MemoryKeys.AUDIT_DISCARDED_DELEGATION_SPEND);
    }

    private static Map<String, Double> read(ConversationStepSnapshot step, String key) {
        Map<String, Double> charges = new HashMap<>();
        if (step != null && step.getWorkflows() != null) {
            step.getWorkflows().stream().filter(run -> run != null && run.getLifecycleTasks() != null)
                    .flatMap(run -> run.getLifecycleTasks().stream())
                    .filter(data -> data != null && key.equals(data.getKey()))
                    .forEach(data -> addTo(charges, data.getResult()));
        }
        return charges;
    }

    private static Object valueOf(IConversationStep step) {
        IData<Object> data = step != null ? step.getData(MemoryKeys.AUDIT_DELEGATION_CHARGES) : null;
        return data != null ? data.getResult() : null;
    }

    private static void addTo(Map<String, Double> charges, Object stored) {
        if (stored instanceof Map<?, ?> entries) {
            entries.forEach((id, usd) -> {
                if (id != null && usd instanceof Number amount && Double.isFinite(amount.doubleValue())) {
                    charges.put(String.valueOf(id), amount.doubleValue());
                }
            });
        }
    }
}
