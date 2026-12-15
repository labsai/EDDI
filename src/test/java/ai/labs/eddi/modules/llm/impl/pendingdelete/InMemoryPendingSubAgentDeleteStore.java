/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * {@link IPendingSubAgentDeleteStore} in memory, with the semantics the
 * database implementations follow, for unit tests.
 */
class InMemoryPendingSubAgentDeleteStore implements IPendingSubAgentDeleteStore {

    final Map<String, PendingSubAgentDelete> markers = new ConcurrentHashMap<>();

    @Override
    public synchronized void record(String agentId, boolean historyLeft, boolean recordsLeft, Instant firstAttemptAt) {
        PendingSubAgentDelete existing = markers.get(agentId);
        boolean history = historyLeft || (existing != null && existing.historyLeft());
        boolean records = recordsLeft || (existing != null && existing.recordsLeft());
        markers.put(agentId, new PendingSubAgentDelete(agentId, history, records, 0, firstAttemptAt.toEpochMilli(), false, null, false, List.of(),
                null));
    }

    @Override
    public synchronized void recordIntent(String agentId, String intentId, List<String> restoreRecords, boolean supersede,
                                          Instant firstAttemptAt) {
        PendingSubAgentDelete existing = markers.get(agentId);
        Set<String> restore = new LinkedHashSet<>(existing == null || supersede ? List.of() : existing.restoreRecords());
        restore.addAll(restoreRecords);
        markers.put(agentId, new PendingSubAgentDelete(agentId, true, true, 0, firstAttemptAt.toEpochMilli(), false, null, true,
                List.copyOf(restore), intentId));
    }

    @Override
    public synchronized boolean clearIntent(String agentId, String intentId) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null || !Objects.equals(intentId, m.intentId())) {
            return false;
        }
        markers.remove(agentId);
        return true;
    }

    @Override
    public synchronized void withdrawIntent(String agentId, String intentId) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null) {
            return;
        }
        List<String> restore = m.restoreRecords().stream().filter(entry -> !entry.endsWith(":" + intentId)).toList();
        boolean mine = Objects.equals(intentId, m.intentId());
        if (mine && restore.isEmpty()) {
            markers.remove(agentId);
            return;
        }
        markers.put(agentId, new PendingSubAgentDelete(agentId, m.historyLeft(), m.recordsLeft(), m.attempts(), m.nextAttemptAtMs(), m.exhausted(),
                m.claimId(), m.unconfirmed(), restore, mine ? null : m.intentId()));
    }

    @Override
    public synchronized void clearRestoreRecords(String agentId) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m != null) {
            markers.put(agentId, new PendingSubAgentDelete(agentId, m.historyLeft(), m.recordsLeft(), m.attempts(), m.nextAttemptAtMs(),
                    m.exhausted(), m.claimId(), m.unconfirmed(), List.of(), m.intentId()));
        }
    }

    @Override
    public synchronized List<PendingSubAgentDelete> claimDue(Instant now, Instant claimUntil, String claimId, int max) {
        List<PendingSubAgentDelete> due = markers.values().stream().filter(m -> !m.exhausted() && m.nextAttemptAtMs() <= now.toEpochMilli())
                .sorted(Comparator.comparingLong(PendingSubAgentDelete::nextAttemptAtMs)).limit(max).toList();
        List<PendingSubAgentDelete> claimed = new ArrayList<>();
        for (PendingSubAgentDelete m : due) {
            PendingSubAgentDelete c = new PendingSubAgentDelete(m.agentId(), m.historyLeft(), m.recordsLeft(), m.attempts(),
                    claimUntil.toEpochMilli(), false, claimId, m.unconfirmed(), m.restoreRecords(), m.intentId());
            markers.put(m.agentId(), c);
            claimed.add(c);
        }
        return claimed;
    }

    @Override
    public synchronized boolean complete(String agentId, String claimId) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null || !claimId.equals(m.claimId())) {
            return false;
        }
        markers.remove(agentId);
        return true;
    }

    @Override
    public synchronized boolean removeRestoreRecord(String agentId, String claimId, String restoreRecord) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null || !claimId.equals(m.claimId())) {
            return false;
        }
        List<String> restore = m.restoreRecords().stream().filter(entry -> !entry.equals(restoreRecord)).toList();
        markers.put(agentId, new PendingSubAgentDelete(agentId, m.historyLeft(), m.recordsLeft(), m.attempts(), m.nextAttemptAtMs(), m.exhausted(),
                m.claimId(), m.unconfirmed(), restore, m.intentId()));
        return true;
    }

    @Override
    public synchronized boolean reschedule(String agentId, String claimId, boolean historyLeft, boolean recordsLeft, int attempts,
                                           Instant nextAttemptAt, boolean exhausted, boolean unconfirmed) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null || !claimId.equals(m.claimId())) {
            return false;
        }
        boolean keep = unconfirmed && m.unconfirmed();
        markers.put(agentId,
                new PendingSubAgentDelete(agentId, historyLeft, recordsLeft, attempts, nextAttemptAt.toEpochMilli(), exhausted, null, keep,
                        unconfirmed ? m.restoreRecords() : List.of(), unconfirmed ? m.intentId() : null));
        return true;
    }

    @Override
    public PendingSubAgentDelete find(String agentId) {
        return markers.get(agentId);
    }
}
