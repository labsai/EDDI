/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.gdpr;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Result of a GDPR cascading user data deletion.
 * <p>
 * The counters describe every store the cascade touches, not just the five it
 * used to report. Attachments, HITL journal entries, checkpoints, group
 * transcripts, shared artifacts and schedules were computed and written to the
 * audit ledger but never returned, so the DPO producing an Art. 17 confirmation
 * could not see whether they had been touched without reading the server log.
 * <p>
 * {@link #complete()} and {@link #failedSteps()} exist because the cascade
 * deliberately continues past a failing step: without them a run in which
 * {@code deleteConversationsByUserId} threw was indistinguishable from a user
 * who simply had no conversations, and the request was filed as fulfilled while
 * the data was still there.
 *
 * @param userId
 *            the user whose data was deleted
 * @param memoriesDeleted
 *            number of user memory entries removed
 * @param conversationsDeleted
 *            number of conversation snapshots removed
 * @param conversationMappingsDeleted
 *            number of managed conversation mappings removed
 * @param logsPseudonymized
 *            number of database log entries pseudonymized
 * @param auditEntriesPseudonymized
 *            number of audit ledger entries pseudonymized
 * @param attachmentsDeleted
 *            number of binary attachments removed
 * @param journalEntriesDeleted
 *            number of HITL tool journal entries removed
 * @param checkpointsDeleted
 *            number of conversation memory checkpoints removed
 * @param groupConversationsDeleted
 *            number of group discussion transcripts removed
 * @param sharedArtifactsDeleted
 *            number of shared artifacts removed
 * @param schedulesDeleted
 *            number of schedules removed
 * @param connectionGrantsDeleted
 *            number of OAuth connection grants removed — each holds a live
 *            refresh token for the user's account at a third party
 * @param autoVaultedSecretsDeleted
 *            vault slots holding the user's {@code scope: "secret"} property
 *            values (see {@code AutoVaultedSecrets})
 * @param failedSteps
 *            names of the cascade steps that threw; empty on a clean run
 * @param additionalDeleted
 *            records removed by each {@link IGdprParticipant}, keyed by its
 *            name
 * @param completedAt
 *            timestamp of completion
 * @param auditEntriesRedacted
 *            audit ledger entries whose recorded content (prompt, response, LLM
 *            detail, tool calls) was replaced by a redaction marker; 0 under
 *            {@code eddi.audit.erasure-mode=pseudonymize}, which keeps it
 * @param notices
 *            what the caller must act on although no step failed — data a
 *            participant deliberately did not reach (an unverified directory
 *            e-mail address, say) and the remedy, each prefixed with the
 *            participant's name; never an identifier. Does not affect
 *            {@link #complete()}, which says whether every step ran; empty on
 *            most runs
 * @param reviewItems
 *            what was kept and needs a human look, because it can itself
 *            contain the person's data and only a reviewer can know: one
 *            display string per item, such as
 *            {@code team:<path>/<slug> (document kept; contributor pseudonymized)}.
 *            Never a user id; a document's name can still name a person. Does
 *            not affect {@link #complete()}; empty on most runs
 * @param outstanding
 *            data of this person that is still there although no step failed:
 *            its removal is on record and is made later without repeating the
 *            erasure (vectors in a store whose secret's grant refuses the
 *            removal for now, say). One sentence per item, prefixed with the
 *            participant's name, with where it is and what it waits for. While
 *            there is any, the user directory entry is kept and is an item of
 *            its own: only repeating the erasure removes that one. Not empty
 *            means the erasure is not {@link #complete()}
 *
 * @author ginccc
 * @since 6.0.0
 */
public record GdprDeletionResult(
        String userId,
        long memoriesDeleted,
        long conversationsDeleted,
        long conversationMappingsDeleted,
        long logsPseudonymized,
        long auditEntriesPseudonymized,
        long attachmentsDeleted,
        long journalEntriesDeleted,
        long checkpointsDeleted,
        long groupConversationsDeleted,
        long sharedArtifactsDeleted,
        long schedulesDeleted,
        long connectionGrantsDeleted,
        long autoVaultedSecretsDeleted,
        List<String> failedSteps,
        Instant completedAt,
        Map<String, Long> additionalDeleted,
        long auditEntriesRedacted,
        List<String> notices,
        List<String> reviewItems,
        List<String> outstanding) {

    /**
     * Compatibility constructor for the shape that predates {@code outstanding},
     * reported as none.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, long autoVaultedSecretsDeleted, List<String> failedSteps, Instant completedAt,
            Map<String, Long> additionalDeleted, long auditEntriesRedacted, List<String> notices, List<String> reviewItems) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, completedAt, additionalDeleted,
                auditEntriesRedacted, notices, reviewItems, List.of());
    }

    /**
     * Compatibility constructor for the shape that predates {@code reviewItems},
     * reported as none.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, long autoVaultedSecretsDeleted, List<String> failedSteps, Instant completedAt,
            Map<String, Long> additionalDeleted, long auditEntriesRedacted, List<String> notices) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, completedAt, additionalDeleted,
                auditEntriesRedacted, notices, List.of());
    }

    /**
     * Compatibility constructor for the shape that predates {@code notices},
     * reported as none.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, long autoVaultedSecretsDeleted, List<String> failedSteps, Instant completedAt,
            Map<String, Long> additionalDeleted, long auditEntriesRedacted) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, completedAt, additionalDeleted,
                auditEntriesRedacted, List.of());
    }

    /**
     * Compatibility constructor for the shape that predates
     * {@code auditEntriesRedacted}, reported as 0.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, long autoVaultedSecretsDeleted, List<String> failedSteps, Instant completedAt,
            Map<String, Long> additionalDeleted) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, completedAt, additionalDeleted, 0);
    }

    /**
     * Compatibility constructor for the shape that predates
     * {@link IGdprParticipant} counts.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, long autoVaultedSecretsDeleted, List<String> failedSteps, Instant completedAt) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, autoVaultedSecretsDeleted, failedSteps, completedAt, Map.of());
    }

    /**
     * Compatibility constructor for the shape that predates
     * {@code autoVaultedSecretsDeleted}, reported as 0.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            long connectionGrantsDeleted, List<String> failedSteps, Instant completedAt) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, connectionGrantsDeleted, 0, failedSteps, completedAt);
    }

    /**
     * Compatibility constructor for the shape that predates both
     * {@code connectionGrantsDeleted} and {@code autoVaultedSecretsDeleted},
     * reported as 0.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, long attachmentsDeleted, long journalEntriesDeleted,
            long checkpointsDeleted, long groupConversationsDeleted, long sharedArtifactsDeleted, long schedulesDeleted,
            List<String> failedSteps, Instant completedAt) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                attachmentsDeleted, journalEntriesDeleted, checkpointsDeleted, groupConversationsDeleted, sharedArtifactsDeleted,
                schedulesDeleted, 0, 0, failedSteps, completedAt);
    }

    /**
     * Compatibility constructor for the original seven-component shape, so existing
     * callers and tests keep compiling. Reports the added counters as 0 and the run
     * as clean.
     */
    public GdprDeletionResult(String userId, long memoriesDeleted, long conversationsDeleted, long conversationMappingsDeleted,
            long logsPseudonymized, long auditEntriesPseudonymized, Instant completedAt) {
        this(userId, memoriesDeleted, conversationsDeleted, conversationMappingsDeleted, logsPseudonymized, auditEntriesPseudonymized,
                0, 0, 0, 0, 0, 0, 0, 0, List.of(), completedAt);
    }

    public GdprDeletionResult {
        failedSteps = failedSteps == null ? List.of() : List.copyOf(failedSteps);
        additionalDeleted = additionalDeleted == null ? Map.of() : Map.copyOf(additionalDeleted);
        notices = notices == null ? List.of() : List.copyOf(notices);
        reviewItems = reviewItems == null ? List.of() : List.copyOf(reviewItems);
        outstanding = outstanding == null ? List.of() : List.copyOf(outstanding);
    }

    /**
     * Whether every step of the cascade succeeded and nothing it covers is still
     * {@linkplain #outstanding() outstanding}. False means some of the user's data
     * may still exist — the caller must not report the erasure as fulfilled.
     * <p>
     * Annotated because this is a derived method, not a record component and not a
     * bean getter, so Jackson left it out of the REST entity while
     * {@code McpGdprTools} puts it into the MCP payload explicitly — the same
     * result reported in two different shapes, and a client written against the MCP
     * JSON silently reading null from the REST one. {@code READ_ONLY} keeps it out
     * of deserialization, where the canonical record constructor has no matching
     * component.
     */
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    public boolean complete() {
        return failedSteps.isEmpty() && outstanding.isEmpty();
    }
}
