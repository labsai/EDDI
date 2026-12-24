/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An {@link ISpendOutboxStore} for unit tests, held to
 * {@link SpendOutboxStoreContract} like the real ones. {@link #down} makes
 * every call fail.
 */
public class InMemorySpendOutboxStore implements ISpendOutboxStore {

    private final Map<String, SpendCharge> rows = new LinkedHashMap<>();
    private final Map<String, Instant> dueAt = new LinkedHashMap<>();
    public volatile boolean down;

    private void check() {
        if (down) {
            throw new SpendOutboxException("down", null);
        }
    }

    public synchronized List<SpendCharge> rows() {
        return new ArrayList<>(rows.values());
    }

    @Override
    public synchronized void add(SpendCharge charge) {
        check();
        if (rows.putIfAbsent(charge.id(), charge) == null) {
            dueAt.put(charge.id(), Instant.EPOCH);
        }
    }

    @Override
    public synchronized Optional<SpendCharge> claimNext(Instant now, Instant leaseUntil) {
        check();
        Optional<SpendCharge> next = rows.values().stream().filter(row -> !dueAt.get(row.id()).isAfter(now))
                .min(Comparator.comparing(SpendCharge::incurredAt).thenComparing(SpendCharge::id));
        next.ifPresent(row -> dueAt.put(row.id(), leaseUntil));
        return next;
    }

    @Override
    public synchronized boolean settle(String id) {
        check();
        return rows.remove(id) != null;
    }

    @Override
    public synchronized List<SpendCharge> findByUser(String userId, int max) {
        check();
        return rows.values().stream().filter(row -> userId.equals(row.userId())).sorted(Comparator.comparing(SpendCharge::incurredAt))
                .limit(Math.max(0, max)).toList();
    }

    @Override
    public synchronized void eraseCharge(String id) {
        check();
        rows.computeIfPresent(id, (key, row) -> row.target() == SpendCharge.Target.USER_DAY ? null : row.withoutUser());
    }

    @Override
    public synchronized long eraseUser(String userId) {
        check();
        List<SpendCharge> held = rows.values().stream().filter(row -> userId.equals(row.userId())).toList();
        for (SpendCharge row : held) {
            if (row.target() == SpendCharge.Target.USER_DAY) {
                rows.remove(row.id());
            } else {
                rows.put(row.id(), row.withoutUser());
            }
        }
        return held.size();
    }
}
