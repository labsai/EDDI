/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.util.HashSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/** {@link IWatchStateStore} in memory, for tests. */
public class InMemoryWatchStateStore implements IWatchStateStore {

    private final Map<String, TreeMap<String, SourceState>> sources = new HashMap<>();
    private final Map<String, DailyUsage> usage = new HashMap<>();
    private final Set<String> notices = new HashSet<>();

    public synchronized void clear() {
        sources.clear();
        usage.clear();
        notices.clear();
    }

    @Override
    public synchronized Optional<SourceState> readSource(String integrationId, String sourceId) {
        return Optional.ofNullable(sources.getOrDefault(integrationId, new TreeMap<>()).get(sourceId));
    }

    @Override
    public synchronized List<SourceState> listSources(String integrationId) {
        return List.copyOf(sources.getOrDefault(integrationId, new TreeMap<>()).values());
    }

    @Override
    public synchronized void saveSource(SourceState state) {
        sources.computeIfAbsent(state.integrationId(), k -> new TreeMap<>()).put(state.sourceId(), state);
    }

    @Override
    public synchronized Optional<DailyUsage> readUsage(String integrationId) {
        return Optional.ofNullable(usage.get(integrationId));
    }

    /** The stored counters, rolled over to {@code day} when it is newer. */
    private DailyUsage rolled(String integrationId, LocalDate day) {
        DailyUsage current = usage.get(integrationId);
        if (current == null || current.day().isBefore(day)) {
            current = new DailyUsage(day, 0.0, 0);
            usage.put(integrationId, current);
        }
        return current;
    }

    @Override
    public synchronized double addSpend(String integrationId, LocalDate day, double amountUsd) {
        DailyUsage current = rolled(integrationId, day);
        if (current.day().equals(day)) {
            current = new DailyUsage(day, current.spentUsd() + amountUsd, current.deliveries());
            usage.put(integrationId, current);
        }
        return current.spentUsd();
    }

    @Override
    public synchronized boolean tryReserveDelivery(String integrationId, LocalDate day, int dailyCap) {
        if (dailyCap <= 0) {
            return false;
        }
        DailyUsage current = rolled(integrationId, day);
        if (!current.day().equals(day) || current.deliveries() >= dailyCap) {
            return false;
        }
        usage.put(integrationId, new DailyUsage(day, current.spentUsd(), current.deliveries() + 1));
        return true;
    }

    @Override
    public synchronized void releaseDelivery(String integrationId, LocalDate day) {
        DailyUsage current = usage.get(integrationId);
        if (current != null && current.day().equals(day) && current.deliveries() > 0) {
            usage.put(integrationId, new DailyUsage(day, current.spentUsd(), current.deliveries() - 1));
        }
    }

    @Override
    public synchronized boolean claimNotice(String integrationId, String noticeKey, Instant now) {
        return notices.add(integrationId + "|" + noticeKey);
    }

    @Override
    public synchronized void deleteSource(String integrationId, String sourceId) {
        TreeMap<String, SourceState> rows = sources.get(integrationId);
        if (rows != null) {
            rows.remove(sourceId);
        }
    }

    @Override
    public synchronized void delete(String integrationId) {
        sources.remove(integrationId);
        usage.remove(integrationId);
        notices.removeIf(key -> key.startsWith(integrationId + "|"));
    }
}
