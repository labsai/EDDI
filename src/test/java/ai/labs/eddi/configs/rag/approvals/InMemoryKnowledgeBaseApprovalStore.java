/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;

/** What both real stores do ({@link KnowledgeBaseApprovalStoreParityTest}). */
public class InMemoryKnowledgeBaseApprovalStore implements IKnowledgeBaseApprovalStore {

    private final List<KnowledgeBaseApproval> rows = new ArrayList<>();

    @Override
    public void approve(KnowledgeBaseApproval approval) {
        remove(row -> row.ragId().equals(approval.ragId()) && row.ownerUserId().equals(approval.ownerUserId())
                && row.agentId().equals(approval.agentId()) && row.agentVersion() == approval.agentVersion());
        rows.add(approval);
    }

    @Override
    public boolean isApproved(String ragId, String ownerUserId, String agentId, String digest) {
        return findByAgent(ragId, ownerUserId, agentId, Integer.MAX_VALUE).stream().anyMatch(row -> row.digest().equals(digest));
    }

    @Override
    public boolean hasApproval(String agentId) {
        return rows.stream().anyMatch(row -> row.agentId().equals(agentId));
    }

    @Override
    public List<KnowledgeBaseApproval> findByKnowledgeBase(String ragId, String ownerUserId, int limit) {
        return find(row -> row.ragId().equals(ragId) && row.ownerUserId().equals(ownerUserId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByAgent(String ragId, String ownerUserId, String agentId, int limit) {
        return find(row -> row.ragId().equals(ragId) && row.ownerUserId().equals(ownerUserId) && row.agentId().equals(agentId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByOwner(String ownerUserId, int limit) {
        return find(row -> row.ownerUserId().equals(ownerUserId), limit);
    }

    private List<KnowledgeBaseApproval> find(Predicate<KnowledgeBaseApproval> which, int limit) {
        return rows.stream().filter(which).sorted(Comparator.comparing(KnowledgeBaseApproval::approvedAt)
                .thenComparing(KnowledgeBaseApproval::agentVersion).reversed()).limit(limit).toList();
    }

    @Override
    public int revoke(String ragId, String ownerUserId, String agentId, int agentVersion, String digest) {
        return remove(row -> row.ragId().equals(ragId) && row.ownerUserId().equals(ownerUserId) && row.agentId().equals(agentId)
                && (row.agentVersion() == agentVersion || row.digest().equals(digest)));
    }

    @Override
    public int revokeAgent(String ragId, String ownerUserId, String agentId) {
        return remove(row -> row.ragId().equals(ragId) && row.ownerUserId().equals(ownerUserId) && row.agentId().equals(agentId));
    }

    @Override
    public int deleteByKnowledgeBase(String ragId) {
        return remove(row -> row.ragId().equals(ragId));
    }

    @Override
    public int deleteByOwner(String ownerUserId) {
        return remove(row -> row.ownerUserId().equals(ownerUserId));
    }

    private int remove(Predicate<KnowledgeBaseApproval> which) {
        int before = rows.size();
        rows.removeIf(which);
        return before - rows.size();
    }
}
