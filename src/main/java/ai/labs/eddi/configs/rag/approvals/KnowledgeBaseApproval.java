/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import java.time.Instant;

/**
 * The owner of a personal knowledge base let one version of an agent answer
 * from it.
 *
 * @param ragId
 *            the knowledge base
 * @param ownerUserId
 *            its owner, who approved
 * @param agentId
 *            the agent
 * @param agentVersion
 *            the version that was approved
 * @param digest
 *            the {@link AgentChainDigest#total() digest} of everything that
 *            version runs, at the time of the approval; a version with the same
 *            digest needs no approval of its own
 * @param parts
 *            the digests of the parts
 *            ({@link AgentChainDigest#encodedParts()}), only to say what
 *            changed since; decides nothing
 * @param approvedAt
 *            when
 */
public record KnowledgeBaseApproval(String ragId, String ownerUserId, String agentId, int agentVersion, String digest, String parts,
        Instant approvedAt) {
}
