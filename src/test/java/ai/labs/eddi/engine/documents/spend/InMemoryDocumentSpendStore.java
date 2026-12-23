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
        if (!charges.computeIfAbsent(bucket, key -> ConcurrentHashMap.newKeySet()).add(chargeId) && buckets.containsKey(bucket)) {
            return new DayPosting(buckets.get(bucket), false);
        }
        DaySpend after = buckets.merge(new Key(kind, subject, epochDay), new DaySpend(kind, subject, epochDay, amount, 1L),
                (held, added) -> new DaySpend(kind, subject, epochDay, held.spentUsd() + added.spentUsd(), held.calls() + 1L));
        buckets.keySet().removeIf(key -> key.kind() == kind && key.subject().equals(subject) && key.day() < oldestRetainedDay);
        return new DayPosting(after, true);
    }

    @Override
    public synchronized void removeUserCharge(String chargeId, long epochDay, double usd) {
        for (Key key : List.copyOf(buckets.keySet())) {
            if (key.kind() == SubjectKind.USER && key.day() == epochDay && charges.getOrDefault(key, Set.of()).remove(chargeId)) {
                buckets.computeIfPresent(key, (k, held) -> held.calls() <= 1
                        ? null
                        : new DaySpend(k.kind(), k.subject(), k.day(), held.spentUsd() - Math.max(0.0, usd), held.calls() - 1));
            }
        }
    }

    @Override
    public void removeCall(SubjectKind kind, String subject, long epochDay) {
        buckets.computeIfPresent(new Key(kind, subject, epochDay),
                (key, held) -> new DaySpend(kind, subject, epochDay, held.spentUsd(), Math.max(0L, held.calls() - 1L)));
    }

    @Override
    public double spent(SubjectKind kind, String subject, long epochDay) {
        DaySpend held = buckets.get(new Key(kind, subject, epochDay));
        return held == null ? 0.0 : held.spentUsd();
    }

    @Override
    public long deleteBySubject(SubjectKind kind, String subject) {
        List<Key> matching = buckets.keySet().stream().filter(key -> key.kind() == kind && key.subject().equals(subject)).toList();
        matching.forEach(buckets::remove);
        return matching.size();
    }

    @Override
    public List<DaySpend> findBySubject(SubjectKind kind, String subject, int max) {
        List<DaySpend> found = new ArrayList<>(
                buckets.values().stream().filter(day -> day.kind() == kind && day.subject().equals(subject)).toList());
        found.sort(Comparator.comparingLong(DaySpend::epochDay).reversed());
        return found.subList(0, Math.min(Math.max(0, max), found.size()));
    }

    @Override
    public long deleteBefore(long oldestRetainedDay) {
        List<Key> matching = buckets.keySet().stream().filter(key -> key.day() < oldestRetainedDay).toList();
        matching.forEach(buckets::remove);
        return matching.size();
    }
}
