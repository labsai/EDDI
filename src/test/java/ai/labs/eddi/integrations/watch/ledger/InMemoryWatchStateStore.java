/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.watch.ledger;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Comparator;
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
    private final Map<String, TreeMap<String, TrackedCost>> costs = new HashMap<>();

    public synchronized void clear() {
        sources.clear();
        usage.clear();
        notices.clear();
        costs.clear();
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
            current = new DailyUsage(day, 0);
            usage.put(integrationId, current);
        }
        return current;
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
        usage.put(integrationId, new DailyUsage(day, current.deliveries() + 1));
        return true;
    }

    @Override
    public synchronized void releaseDelivery(String integrationId, LocalDate day) {
        DailyUsage current = usage.get(integrationId);
        if (current != null && current.day().equals(day) && current.deliveries() > 0) {
            usage.put(integrationId, new DailyUsage(day, current.deliveries() - 1));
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
        costs.remove(integrationId);
    }

    @Override
    public synchronized void trackCost(String integrationId, String refId, CostKind kind, Instant startedAt) {
        costs.computeIfAbsent(integrationId, k -> new TreeMap<>()).putIfAbsent(refId,
                new TrackedCost(integrationId, refId, kind, startedAt, 0.0, null, 0.0, null, false));
    }

    @Override
    public synchronized Optional<TrackedCost> readCost(String integrationId, String refId) {
        return Optional.ofNullable(rows(integrationId).get(refId));
    }

    @Override
    public synchronized List<TrackedCost> openCosts(String integrationId, int limit) {
        return rows(integrationId).values().stream().filter(c -> !c.closed())
                .sorted(Comparator.comparing((TrackedCost c) -> c.checkedAt() == null ? Instant.MIN : c.checkedAt())).limit(limit).toList();
    }

    @Override
    public synchronized boolean bookCost(String integrationId, String refId, double countedUsd, double totalUsd, LocalDate day) {
        TrackedCost row = rows(integrationId).get(refId);
        if (row == null || row.countedUsd() != countedUsd) {
            return false;
        }
        boolean newer = row.day() == null || row.day().isBefore(day);
        double delta = totalUsd - countedUsd;
        rows(integrationId).put(refId, new TrackedCost(integrationId, refId, row.kind(), row.startedAt(), totalUsd,
                newer ? day : row.day(), newer ? delta : row.dayUsd() + delta, row.checkedAt(), row.closed()));
        return true;
    }

    @Override
    public synchronized void markCostChecked(String integrationId, String refId, Instant now, boolean closed) {
        rows(integrationId).computeIfPresent(refId, (k, row) -> new TrackedCost(integrationId, refId, row.kind(), row.startedAt(),
                row.countedUsd(), row.day(), row.dayUsd(), now, closed));
    }

    @Override
    public synchronized double spentOn(String integrationId, LocalDate day) {
        return rows(integrationId).values().stream().filter(c -> day.equals(c.day())).mapToDouble(TrackedCost::dayUsd).sum();
    }

    @Override
    public synchronized void deleteClosedCosts(String integrationId, LocalDate today) {
        rows(integrationId).values().removeIf(c -> c.closed() && (c.day() == null || c.day().isBefore(today)));
    }

    @Override
    public synchronized void purgeCosts(Instant startedBefore, LocalDate today) {
        costs.values().forEach(
                rows -> rows.values().removeIf(c -> c.startedAt().isBefore(startedBefore) && (c.day() == null || c.day().isBefore(today))));
    }

    private TreeMap<String, TrackedCost> rows(String integrationId) {
        return costs.computeIfAbsent(integrationId, k -> new TreeMap<>());
    }
}
