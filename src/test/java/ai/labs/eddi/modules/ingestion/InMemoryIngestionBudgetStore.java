/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * {@link IIngestionBudgetStore} for unit tests: the counters in a map, each
 * reservation one atomic compute.
 */
public class InMemoryIngestionBudgetStore implements IIngestionBudgetStore {

    private final Map<String, Long> counters = new ConcurrentHashMap<>();

    @Override
    public boolean reserve(String budgetKey, long amount, long limit, Instant expiresAt) {
        if (amount <= 0) {
            return true;
        }
        if (amount > limit) {
            return false;
        }
        AtomicBoolean granted = new AtomicBoolean();
        counters.compute(budgetKey, (key, spent) -> {
            long current = spent == null ? 0L : spent;
            if (current + amount > limit) {
                return spent;
            }
            granted.set(true);
            return current + amount;
        });
        return granted.get();
    }

    @Override
    public void release(String budgetKey, long amount) {
        if (amount <= 0) {
            return;
        }
        counters.computeIfPresent(budgetKey, (key, spent) -> Math.max(0L, spent - amount));
    }

    @Override
    public long spent(String budgetKey) {
        return counters.getOrDefault(budgetKey, 0L);
    }

    /** Every counter, for assertions. */
    public Map<String, Long> counters() {
        return Map.copyOf(counters);
    }
}
