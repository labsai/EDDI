/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.util.List;

/**
 * Which agent versions the owners of personal knowledge bases approved. A row
 * is the only thing that lets a personal knowledge base be searched, so it is
 * written by its owner's request alone and kept apart from the configuration:
 * an export, an import or a copy of a knowledge base carries none.
 *
 * <p>
 * Every method throws a {@link RuntimeException} when the store cannot answer.
 * A caller on the way to somebody's documents reads that as "not approved".
 */
public interface IKnowledgeBaseApprovalStore {

    /** Stores an approval, replacing the one of the same agent version. */
    void approve(KnowledgeBaseApproval approval);

    /**
     * Whether {@code ownerUserId} approved a version of {@code agentId} with this
     * digest for {@code ragId}. Read from the authoritative copy, so that a
     * revocation counts from the next question on, on every node.
     */
    boolean isApproved(String ragId, String ownerUserId, String agentId, String digest);

    /**
     * Whether an approval of any version of {@code agentId} is stored, whoever gave
     * it and for whichever knowledge base.
     */
    boolean hasApproval(String agentId);

    /** An owner's approvals for one knowledge base, newest first. */
    List<KnowledgeBaseApproval> findByKnowledgeBase(String ragId, String ownerUserId, int limit);

    /** The approvals for one agent of one knowledge base, newest first. */
    List<KnowledgeBaseApproval> findByAgent(String ragId, String ownerUserId, String agentId, int limit);

    /** A person's approvals for all their knowledge bases, newest first. */
    List<KnowledgeBaseApproval> findByOwner(String ownerUserId, int limit);

    /**
     * Takes back the approval of one agent version and every other one with
     * {@code digest}: left behind, any of them would go on approving that version.
     *
     * @return how many approvals were removed
     */
    int revoke(String ragId, String ownerUserId, String agentId, int agentVersion, String digest);

    /** Takes back every approval of the agent for the knowledge base. */
    int revokeAgent(String ragId, String ownerUserId, String agentId);

    /** Removes every approval for a knowledge base, whoever gave it. */
    int deleteByKnowledgeBase(String ragId);

    /** Removes every approval a person gave. */
    int deleteByOwner(String ownerUserId);
}
