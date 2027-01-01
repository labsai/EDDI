/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.spend;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * An in-memory {@link IDocumentSpendStore} for unit tests, held to the same
 * {@link DocumentSpendStoreContract} as the real stores.
 */
public class InMemoryDocumentSpendStore implements IDocumentSpendStore {

    private record Key(SubjectKind kind, String subject, long day) {
    }

    private final Map<Key, DaySpend> buckets = new ConcurrentHashMap<>();
    private final Map<Key, Set<String>> charges = new ConcurrentHashMap<>();

    @Override
    public synchronized DayPosting addOnce(String chargeId, SubjectKind kind, String subject, long epochDay, double usd, long oldestRetainedDay) {
        double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
        Key bucket = new Key(kind, subject, epochDay);
        boolean added = chargeId == null || charges.computeIfAbsent(bucket, key -> ConcurrentHashMap.newKeySet()).add(chargeId);
        DaySpend after = added
                ? buckets.merge(bucket, new DaySpend(kind, subject, epochDay, amount, 1L),
                        (held, more) -> new DaySpend(kind, subject, epochDay, held.spentUsd() + more.spentUsd(), held.calls() + 1L))
                : buckets.get(bucket);
        delete(key -> key.kind() == kind && key.subject().equals(subject) && key.day() < oldestRetainedDay);
        return new DayPosting(after, added);
    }

    /** A bucket's charge ids go with it. */
    private long delete(Predicate<Key> which) {
        List<Key> matching = buckets.keySet().stream().filter(which).toList();
        matching.forEach(key -> {
            buckets.remove(key);
            charges.remove(key);
        });
        return matching.size();
    }

    @Override
    public synchronized void removeUserCharge(String chargeId, long epochDay, double usd) {
        for (Key key : List.copyOf(buckets.keySet())) {
            Set<String> taken = charges.get(key);
            if (key.kind() == SubjectKind.USER && key.day() == epochDay && taken != null && taken.remove(chargeId)) {
                double amount = Double.isFinite(usd) && usd > 0.0 ? usd : 0.0;
                buckets.computeIfPresent(key,
                        (k, held) -> new DaySpend(k.kind(), k.subject(), k.day(), held.spentUsd() - amount, held.calls() - 1));
            }
        }
        delete(key -> key.kind() == SubjectKind.USER && key.day() == epochDay && buckets.get(key).calls() <= 0);
    }

    @Override
    public synchronized void removeCall(SubjectKind kind, String subject, long epochDay) {
        buckets.computeIfPresent(new Key(kind, subject, epochDay),
                (key, held) -> new DaySpend(kind, subject, epochDay, held.spentUsd(), Math.max(0L, held.calls() - 1L)));
    }

    @Override
    public double spent(SubjectKind kind, String subject, long epochDay) {
        DaySpend held = buckets.get(new Key(kind, subject, epochDay));
        return held == null ? 0.0 : held.spentUsd();
    }

    @Override
    public synchronized long deleteBySubject(SubjectKind kind, String subject) {
        return delete(key -> key.kind() == kind && key.subject().equals(subject));
    }

    @Override
    public List<DaySpend> findBySubject(SubjectKind kind, String subject, int max) {
        List<DaySpend> found = new ArrayList<>(
                buckets.values().stream().filter(day -> day.kind() == kind && day.subject().equals(subject)).toList());
        found.sort(Comparator.comparingLong(DaySpend::epochDay).reversed());
        return found.subList(0, Math.min(Math.max(0, max), found.size()));
    }

    @Override
    public synchronized long deleteBefore(long oldestRetainedDay) {
        return delete(key -> key.day() < oldestRetainedDay);
    }
}
