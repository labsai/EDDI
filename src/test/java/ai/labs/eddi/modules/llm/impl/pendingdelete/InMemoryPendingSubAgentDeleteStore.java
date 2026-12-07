/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl.pendingdelete;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
        markers.put(agentId, new PendingSubAgentDelete(agentId, history, records, 0, firstAttemptAt.toEpochMilli(), false, null));
    }

    @Override
    public synchronized List<PendingSubAgentDelete> claimDue(Instant now, Instant claimUntil, String claimId, int max) {
        List<PendingSubAgentDelete> due = markers.values().stream().filter(m -> !m.exhausted() && m.nextAttemptAtMs() <= now.toEpochMilli())
                .sorted(Comparator.comparingLong(PendingSubAgentDelete::nextAttemptAtMs)).limit(max).toList();
        List<PendingSubAgentDelete> claimed = new ArrayList<>();
        for (PendingSubAgentDelete m : due) {
            PendingSubAgentDelete c = new PendingSubAgentDelete(m.agentId(), m.historyLeft(), m.recordsLeft(), m.attempts(),
                    claimUntil.toEpochMilli(),
                    false, claimId);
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
    public synchronized boolean reschedule(String agentId, String claimId, boolean historyLeft, boolean recordsLeft, int attempts,
                                           Instant nextAttemptAt, boolean exhausted) {
        PendingSubAgentDelete m = markers.get(agentId);
        if (m == null || !claimId.equals(m.claimId())) {
            return false;
        }
        markers.put(agentId, new PendingSubAgentDelete(agentId, historyLeft, recordsLeft, attempts, nextAttemptAt.toEpochMilli(), exhausted, null));
        return true;
    }

    @Override
    public PendingSubAgentDelete find(String agentId) {
        return markers.get(agentId);
    }
}
