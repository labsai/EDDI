/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.memory;

import ai.labs.eddi.datastore.IResourceStore.ResourceNotFoundException;
import ai.labs.eddi.datastore.IResourceStore.ResourceStoreException;
import ai.labs.eddi.engine.agenttests.AgentTestConversations;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.delegation.DelegationLedger;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.ErasureIncompleteException;
import ai.labs.eddi.engine.health.HealthDirtyDays;
import ai.labs.eddi.engine.health.IHealthEventStore;
import ai.labs.eddi.engine.health.IHealthOutcomeStore;
import ai.labs.eddi.engine.health.HealthStoreException;
import ai.labs.eddi.engine.health.IHealthTurnStore;
import ai.labs.eddi.engine.health.model.HealthDeletedRows;
import ai.labs.eddi.engine.hitl.tools.IHitlToolJournalStore;
import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.engine.memory.model.ConversationListingSummary;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.modules.llm.impl.StandaloneDynamicAgents;
import ai.labs.eddi.secrets.AutoVaultedSecrets;
import ai.labs.eddi.secrets.ISecretProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import static ai.labs.eddi.utils.RuntimeUtilities.checkNotNull;

/**
 * Permanently deletes a conversation: resolves a pending approval, then removes
 * its vault slots, attachments, memory checkpoints, HITL tool-journal entries,
 * memory and descriptor.
 * <p>
 * <b>This service checks nobody's rights.</b> It deliberately lives outside the
 * REST layer, so that the resource class exposes only caller-checked methods:
 * {@code RestConversationStore} calls {@link #purge} after its owner check, and
 * the agent-test runner calls {@link #purgeAgentTestConversation}, which
 * refuses everything but the runner's own conversations.
 * <p>
 * Nothing here reads a request identity — the HITL end is attributed to a
 * {@code system:*} actor and the stores are called directly — so it runs on a
 * background thread with authorization enabled, which is where the runner calls
 * it.
 *
 * @since 6.5.0
 */
@ApplicationScoped
public class ConversationPurgeService {

    private static final Logger LOGGER = Logger.getLogger(ConversationPurgeService.class);

    private final IConversationMemoryStore conversationMemoryStore;
    private final IConversationDescriptorStore conversationDescriptorStore;
    private final IConversationService conversationService;
    private final Instance<AutoVaultedSecrets> autoVaultedSecrets;
    private final Instance<IAttachmentStore> attachmentStore;
    private final Instance<IConversationCheckpointStore> checkpointStore;
    private final Instance<IHitlToolJournalStore> toolJournalStore;

    /**
     * Consulted only to tell "no auto-vaulted slot to delete" from "the vault could
     * not be asked". Field-injected so the constructors keep their signatures; null
     * when the service is built by hand.
     */
    @Inject
    Instance<ISecretProvider> secretProvider;

    /**
     * Tears down the standalone sub-agents of a deleted conversation.
     * Field-injected for the same reason; null when the service is built by hand.
     */
    @Inject
    Instance<StandaloneDynamicAgents> standaloneDynamicAgents;

    /**
     * Allowances of delegations from and to the conversation. Field-injected for
     * the same reason; null when the service is built by hand.
     */
    @Inject
    Instance<DelegationLedger> delegationLedger;

    /**
     * Agent Health turn rows of an agent-test conversation, deleted with it (best
     * effort — they hold no content and expire on their own); every other purge
     * erases them through {@link #erasureGuard}. Field-injected like
     * {@link #secretProvider}; null when the service is built by hand.
     */
    @Inject
    Instance<IHealthTurnStore> healthTurnStore;

    /**
     * Marks the days of deleted health rows for a re-roll; null when built by hand.
     */
    @Inject
    Instance<HealthDirtyDays> healthDirtyDays;

    /**
     * Agent Health session outcomes of an agent-test conversation, deleted with its
     * turn rows (best effort, like them); every other purge erases them through
     * {@link #erasureGuard} ({@code HealthErasureWriter}). Null when built by hand.
     */
    @Inject
    Instance<IHealthOutcomeStore> healthOutcomeStore;

    /**
     * Agent Health business events matched to the conversation (H5), deleted with
     * its sessions; null when built by hand.
     */
    @Inject
    Instance<IHealthEventStore> healthEventStore;

    /**
     * The erasure guarantee for rows written asynchronously about the conversation
     * (alert events): tombstone, drain barrier on every node, delete, verify.
     * Field-injected; null when the service is built by hand — such a service
     * refuses every permanent delete that needs the guarantee rather than deleting
     * without it.
     */
    @Inject
    ErasureGuard erasureGuard;

    @Inject
    public ConversationPurgeService(IConversationMemoryStore conversationMemoryStore, IConversationDescriptorStore conversationDescriptorStore,
            IConversationService conversationService, Instance<AutoVaultedSecrets> autoVaultedSecrets, Instance<IAttachmentStore> attachmentStore,
            Instance<IConversationCheckpointStore> checkpointStore, Instance<IHitlToolJournalStore> toolJournalStore) {
        this.conversationMemoryStore = conversationMemoryStore;
        this.conversationDescriptorStore = conversationDescriptorStore;
        this.conversationService = conversationService;
        this.autoVaultedSecrets = autoVaultedSecrets;
        this.attachmentStore = attachmentStore;
        this.checkpointStore = checkpointStore;
        this.toolJournalStore = toolJournalStore;
    }

    /** Without a checkpoint store: for callers that build the service by hand. */
    public ConversationPurgeService(IConversationMemoryStore conversationMemoryStore, IConversationDescriptorStore conversationDescriptorStore,
            IConversationService conversationService, Instance<AutoVaultedSecrets> autoVaultedSecrets, Instance<IAttachmentStore> attachmentStore) {
        this(conversationMemoryStore, conversationDescriptorStore, conversationService, autoVaultedSecrets, attachmentStore, null, null);
    }

    /**
     * Gives a service built by hand (not by CDI) the erasure guard it needs for a
     * permanent delete; without one it refuses them.
     */
    public void useErasureGuard(ErasureGuard guard) {
        this.erasureGuard = guard;
    }

    static final String NO_GUARD = "This conversation purge service was built without the erasure guard, so it cannot guarantee that "
            + "asynchronously written data (alerts, Agent Health rows) of the conversation is gone and cannot be written later.";

    /**
     * The erasure guarantee for many conversations about to be deleted permanently
     * — the retention sweep: one tombstone write and one drain barrier for all of
     * them, then the delete and verification of each one's async-written rows
     * ({@link ErasureGuard#eraseConversations}). Must run before anything else of
     * them is deleted.
     *
     * @return the conversations to keep for the next run, each with the reason;
     *         every one of them when this service has no erasure guard
     */
    public Map<String, String> eraseAsyncWrittenData(Collection<String> conversationIds) {
        if (conversationIds.isEmpty()) {
            return Map.of();
        }
        if (erasureGuard == null) {
            Map<String, String> all = new LinkedHashMap<>();
            conversationIds.forEach(id -> all.put(id, NO_GUARD));
            return all;
        }
        Map<String, String> failed = erasureGuard.eraseConversations(conversationIds);
        if (!failed.isEmpty()) {
            LOGGER.errorf("GDPR: the asynchronously written data of %d of %d conversation(s) could not be erased with a guarantee; they are "
                    + "kept for the next run: %s", failed.size(), conversationIds.size(), sanitize(failed.values().iterator().next()));
        }
        return failed;
    }

    /** Thrown when a purge is asked for a conversation the caller does not own. */
    public static class PurgeRefusedException extends IllegalStateException {
        public PurgeRefusedException(String message) {
            super(message);
        }
    }

    /**
     * Purges a conversation of an agent test run — and only that: a conversation
     * whose user id is not {@code agent-test:<runId>:…} is refused. Defence in
     * depth for the one caller that purges without a request to check: the runner
     * can only ever delete what it created.
     *
     * @throws PurgeRefusedException
     *             when the conversation does not belong to {@code runId}
     */
    public void purgeAgentTestConversation(String conversationId, String runId) throws ResourceStoreException, ResourceNotFoundException {
        checkNotNull(conversationId, "conversationId");
        checkNotNull(runId, "runId");
        ConversationMemorySnapshot snapshot;
        try {
            snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        } catch (ResourceNotFoundException e) {
            return; // already gone
        }
        if (snapshot == null) {
            return; // the store answers null for a conversation that does not exist
        }
        String userId = snapshot.getUserId();
        String expectedPrefix = AgentTestConversations.userIdPrefixOf(runId);
        if (userId == null || !userId.startsWith(expectedPrefix)) {
            throw new PurgeRefusedException("Conversation " + sanitize(conversationId) + " is not a conversation of agent test run "
                    + sanitize(runId) + "; refusing to delete it.");
        }
        // No erasure guarantee here: an agent-test conversation belongs to no person
        // (its user is the synthetic agent-test:<runId>:… id), so there is nothing to
        // erase — and a cluster-wide drain plus a 400-day tombstone per test
        // conversation would make every test run as slow as the slowest node's alert
        // queue. Its alert rows age out on eddi.alerts.event-retention.
        purge(conversationId, false);
    }

    /**
     * The permanent delete. The caller must already have decided the delete is
     * allowed.
     *
     * @throws ResourceStoreException
     *             when the conversation could not first be set to {@code ENDED}
     *             (nothing is deleted), or when the vault slots, attachments,
     *             checkpoints or tool-journal entries could not be deleted; the
     *             snapshot and descriptors are then kept, so the conversation stays
     *             findable and a retry of the same delete finishes the job
     */
    public void purge(String conversationId) throws ResourceStoreException, ResourceNotFoundException {
        purge(conversationId, true);
    }

    private void purge(String conversationId, boolean guarded) throws ResourceStoreException, ResourceNotFoundException {
        checkNotNull(conversationId, "conversationId");
        if (guarded && erasureGuard == null) {
            // Before anything is touched: deleting without the guarantee would report a
            // delete as done while a queued alert write could still recreate its data.
            throw new ResourceStoreException(NO_GUARD + " Conversation " + conversationId + " was not deleted.");
        }
        // If the conversation is a live pending approval, resolve the HITL state
        // BEFORE removing the document: endConversation disarms the armed
        // timeout schedule (otherwise it fires later against a deleted
        // conversation, logs "Conversation not found", and leaves a dead
        // schedule row), clears the bookmark, writes the hitl.approval
        // cancellation audit, and invalidates the cached AWAITING_HUMAN state
        // (which getConversationState would otherwise keep serving for a
        // nonexistent conversation until TTL).
        // Every conversation that is not ended yet goes through endConversation, not
        // only a paused one: it is what signals a turn still running (on this node or
        // the one holding the lease), so that turn stops instead of carrying on after
        // the delete.
        try {
            ConversationState state = conversationMemoryStore.getConversationState(conversationId);
            if (state != null && state != ConversationState.ENDED) {
                // G4: attribute the pause-terminating end (no request principal here,
                // and this also runs from scheduled cleanup).
                conversationService.endConversation(conversationId, "system:admin-end");
            }
        } catch (Exception e) {
            LOGGER.warnf("HITL cleanup before permanent delete failed for conversation %s: %s", sanitize(conversationId), e.getMessage());
        }

        // From the first irreversible cleanup step on, the conversation must not take
        // another
        // turn: a delete that fails part-way keeps the snapshot for the retry, and
        // until the
        // retry finishes an open conversation would still run against vault slots or
        // attachments that are already gone. ENDED is terminal and refuses a turn; the
        // retry,
        // the retention sweep and an erasure all still find it. If the write fails
        // nothing is
        // deleted: the delete stops here and is retried.
        try {
            conversationMemoryStore.setConversationState(conversationId, ConversationState.ENDED);
        } catch (Exception e) {
            // Not best effort: without the terminal state a delete that then fails part-way
            // would
            // leave an open conversation running against slots and attachments already
            // gone.
            throw new ResourceStoreException("Could not end conversation " + conversationId
                    + " before deleting it; nothing was deleted. Retry once the conversation store accepts writes.", e);
        }

        // From here no checkpoint is written for the conversation, and one that is
        // being
        // written is waited for, so the deletes below are the last word on them.
        CheckpointWriteFence.sealAndDrain(conversationId);

        // Before anything else is deleted: the conversation's tombstone, the drain
        // barrier of the async writers on every node, and the delete and verification
        // of their rows. If any of it fails nothing else is deleted, so the owner's
        // retry of the same delete finishes it (the snapshot is what lets them).
        if (guarded) {
            try {
                erasureGuard.eraseConversation(conversationId);
            } catch (ErasureIncompleteException e) {
                LOGGER.errorf("GDPR: the asynchronously written data of conversation %s could not be erased with a guarantee: %s",
                        sanitize(conversationId), sanitize(e.getMessage()));
                throw new ResourceStoreException(
                        "Could not erase the asynchronously written data (alerts, Agent Health rows) of conversation " + conversationId
                                + " with a guarantee: " + e.getMessage() + ". The conversation was not deleted. Retry the delete.",
                        e);
            }
        }

        // The snapshot holds the only references to the conversation's vault
        // slots: if they cannot be deleted, nothing is — a retry can then still
        // find them. Deleting the snapshot anyway would orphan the credentials.
        if (!deleteAutoVaultedSecrets(conversationId)) {
            throw new ResourceStoreException("Could not delete the vault secrets of conversation " + conversationId
                    + "; the conversation was not deleted. Retry once the secrets vault is reachable.");
        }
        // Same rule for the dependent data: the snapshot and descriptors are what make
        // the conversation findable - by its owner retrying the delete, by the
        // retention
        // sweep, by a user erasure. Deleting them after a failed child delete left the
        // attachments, checkpoints (copies of the properties) or journal entries behind
        // with nothing pointing at them, while the delete was reported as done.
        if (!deleteDependentData(conversationId)) {
            throw new ResourceStoreException("Could not delete every attachment, memory checkpoint and tool-journal entry of conversation "
                    + conversationId + "; the conversation was not deleted. Retry the delete.");
        }
        // The agent, while the snapshot still names it: the fallback for re-rolling the
        // health days when the deleted rows' days cannot be read.
        String agentId = guarded ? null : agentOf(conversationId);
        // While the snapshot still names them: the standalone sub-agents this
        // conversation created and did not retain go with it. Best effort — a failure
        // leaves the agent deployed and is logged, and does not keep the conversation.
        if (standaloneDynamicAgents != null && standaloneDynamicAgents.isResolvable()) {
            standaloneDynamicAgents.get().cleanup(conversationId);
        }
        // What the retry finds the conversation by goes last: the descriptor for an
        // owner, the user id in the snapshot for the clean-up of an agent test run.
        if (guarded) {
            conversationMemoryStore.deleteConversationMemorySnapshot(conversationId);
            conversationDescriptorStore.deleteAllDescriptor(conversationId);
        } else {
            conversationDescriptorStore.deleteAllDescriptor(conversationId);
            conversationMemoryStore.deleteConversationMemorySnapshot(conversationId);
        }
        // Once more, after the snapshot: a write that had started before the seal above
        // was waited for, but the conversation's turn may be running on another node,
        // where only its cancel signal stops it. Best effort — nothing is left to retry
        // the delete by.
        deleteCheckpoints(conversationId);
        if (!guarded) {
            // A guarded delete erased them through the erasure guard already
            // (HealthErasureWriter); an agent-test conversation's are deleted here.
            deleteHealthTurns(conversationId, agentId);
        }
        LOGGER.infof("Conversation has been permanently deleted (conversationId=%s)", sanitize(conversationId));
    }

    /**
     * Deletes the Agent Health turn rows of an agent-test conversation, which is
     * purged without the erasure guarantee (its user is synthetic). Best effort:
     * the rows carry ids and counts, not content, and expire with
     * {@code eddi.health.facts-retention}; a row its queue writes later is removed
     * by the daily orphan sweep of {@code HealthTurnRetention}.
     */
    void deleteHealthTurns(String conversationId) {
        deleteHealthTurns(conversationId, null);
    }

    /**
     * As above. The daily rows of the deleted rows' days are re-rolled; when the
     * store cannot answer those days, every retained day of {@code agentId} is (see
     * {@code HealthDirtyDays.markDeletedRows}). The rows are deleted even when the
     * agent is unknown too (its lookup failed): they carry the conversation's and
     * the agent's ids, so they do not wait for a sweep. Nothing can be re-rolled
     * then, so the agent-test daily rows of those days keep the deleted counts
     * until {@code eddi.health.daily-retention}, with a WARN; those rows hold
     * counts only and are outside every default report origin. None of this ever
     * blocks the conversation's own delete.
     */
    void deleteHealthTurns(String conversationId, String agentId) {
        // Each store on its own: one that is missing or fails never keeps the others'
        // rows.
        deleteTurnRows(conversationId, agentId);
        if (healthOutcomeStore != null && healthOutcomeStore.isResolvable()) {
            try {
                healthOutcomeStore.get().deleteByConversationId(conversationId);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not delete the Agent Health sessions of deleted conversation %s; the orphan sweep or the health "
                        + "retention removes them: %s", sanitize(conversationId), sanitize(e.getMessage()));
            }
        }
        if (healthEventStore != null && healthEventStore.isResolvable()) {
            try {
                healthEventStore.get().deleteByConversationId(conversationId);
            } catch (RuntimeException e) {
                LOGGER.warnf("Could not delete the Agent Health business events of deleted conversation %s; the health retention removes "
                        + "them: %s", sanitize(conversationId), sanitize(e.getMessage()));
            }
        }
    }

    private void deleteTurnRows(String conversationId, String agentId) {
        if (healthTurnStore == null || !healthTurnStore.isResolvable()) {
            return;
        }
        try {
            HealthDeletedRows deleted = healthTurnStore.get().deleteConversationReturningDays(conversationId);
            if (deleted != null && deleted.deleted() > 0 && healthDirtyDays != null && healthDirtyDays.isResolvable()) {
                healthDirtyDays.get().markDeletedRows(conversationId, agentId == null ? List.of() : List.of(agentId), deleted);
            }
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not delete the Agent Health rows of deleted conversation %s; they expire with the health retention: %s",
                    sanitize(conversationId), sanitize(e.getMessage()));
            // Part of the rows may be gone already: have their days recomputed.
            if (e instanceof HealthStoreException failure && failure.mayHaveDeleted() != null && healthDirtyDays != null
                    && healthDirtyDays.isResolvable()) {
                try {
                    healthDirtyDays.get().markDeletedRows(conversationId, agentId == null ? List.of() : List.of(agentId), failure.mayHaveDeleted());
                } catch (RuntimeException markFailure) {
                    LOGGER.debugf("Could not mark the days of partly deleted Agent Health rows dirty: %s", markFailure.getMessage());
                }
            }
        }
    }

    /**
     * The conversation's agent, best effort; {@code null} when it cannot be read.
     */
    private String agentOf(String conversationId) {
        try {
            Map<String, ConversationListingSummary> summaries = conversationMemoryStore.loadListingSummaries(List.of(conversationId));
            ConversationListingSummary summary = summaries == null ? null : summaries.get(conversationId);
            return summary == null ? null : summary.agentId();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Deletes the vault slots the conversation's auto-vaulted properties point at.
     *
     * @return false when they could not be deleted — the conversation must then be
     *         kept, with its references, for a retry
     */
    public boolean deleteAutoVaultedSecrets(String conversationId) {
        if (autoVaultedSecrets == null || !autoVaultedSecrets.isResolvable()) {
            return true;
        }
        ConversationMemorySnapshot snapshot;
        try {
            snapshot = conversationMemoryStore.loadConversationMemorySnapshot(conversationId);
        } catch (ResourceNotFoundException e) {
            return true; // no snapshot, no references
        } catch (Exception e) {
            LOGGER.warnf("Could not read conversation %s to delete its auto-vaulted secrets: %s", sanitize(conversationId), e.getMessage());
            return false;
        }
        if (snapshot == null) {
            return true;
        }
        try {
            var memory = ConversationMemoryUtilities.convertConversationMemorySnapshot(snapshot);
            var propertyVersions = ConversationMemory.everyPropertyVersion(memory);
            if (vaultUnavailable()
                    && propertyVersions.stream().anyMatch(property -> property != null && Boolean.TRUE.equals(property.getAutoVaulted()))) {
                // The vault answers "nothing deleted" while it is unavailable, which reads
                // like success - and deleting the conversation then would throw away the
                // only references to slots that may well exist (a master key removed, a
                // provider not up yet). Keep the conversation for a retry.
                LOGGER.warnf("The secrets vault is unavailable; keeping conversation %s, which references auto-vaulted secrets, for a retry",
                        sanitize(conversationId));
                return false;
            }
            int deleted = autoVaultedSecrets.get().deleteForConversation(propertyVersions, snapshot.getUserId());
            if (deleted > 0) {
                LOGGER.debugf("Deleted %d auto-vaulted secret(s) for conversation %s", deleted, sanitize(conversationId));
            }
            return true;
        } catch (Exception e) {
            LOGGER.warnf("Failed to delete auto-vaulted secrets for conversation %s; keeping the conversation for a retry: %s",
                    sanitize(conversationId), e.getMessage());
            return false;
        }
    }

    /**
     * Deletes everything stored about the conversation outside its snapshot and
     * descriptors - attachments, memory checkpoints, HITL tool-journal entries,
     * delegation allowances. Every part is attempted even when an earlier one
     * fails.
     *
     * @return false when any part could not be deleted - the caller must then keep
     *         the snapshot and descriptors, which a retry needs to find the
     *         conversation again
     */
    public boolean deleteDependentData(String conversationId) {
        boolean attachments = deleteAttachments(conversationId);
        boolean checkpoints = deleteCheckpoints(conversationId);
        boolean journal = deleteToolJournal(conversationId);
        boolean delegations = settleDelegations(conversationId);
        return attachments && checkpoints && journal && delegations;
    }

    /**
     * Settles the allowances of delegations to the conversation - read from its
     * steps, so before the snapshot goes - and deletes those of its own.
     *
     * @return false when the store failed
     */
    private boolean settleDelegations(String conversationId) {
        if (delegationLedger == null || !delegationLedger.isResolvable()) {
            return true;
        }
        try {
            delegationLedger.get().conversationDeleted(conversationId);
            return true;
        } catch (Exception e) {
            LOGGER.warnf("Failed to delete the delegation allowances of conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
            return false;
        }
    }

    /**
     * Deletes the conversation's memory checkpoints. The tool loop writes one
     * before every tool call, each a full copy of the conversation's properties -
     * left behind, a deleted conversation would live on in them.
     *
     * @return false when the store failed
     */
    public boolean deleteCheckpoints(String conversationId) {
        if (checkpointStore != null && checkpointStore.isResolvable()) {
            try {
                long deleted = checkpointStore.get().deleteByConversationId(conversationId);
                if (deleted > 0) {
                    LOGGER.debugf("Deleted %d memory checkpoints for conversation %s", deleted, sanitize(conversationId));
                }
            } catch (Exception e) {
                LOGGER.warnf("Failed to delete memory checkpoints for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
                return false;
            }
        }
        return true;
    }

    /**
     * Deletes the conversation's HITL tool-journal entries (the record of each
     * gated tool call's execution).
     *
     * @return false when the store failed
     */
    public boolean deleteToolJournal(String conversationId) {
        if (toolJournalStore != null && toolJournalStore.isResolvable()) {
            try {
                long deleted = toolJournalStore.get().deleteByConversationId(conversationId);
                if (deleted > 0) {
                    LOGGER.debugf("Deleted %d HITL tool-journal entries for conversation %s", deleted, sanitize(conversationId));
                }
            } catch (Exception e) {
                LOGGER.warnf("Failed to delete HITL tool-journal entries for conversation %s: %s", sanitize(conversationId),
                        sanitize(e.getMessage()));
                return false;
            }
        }
        return true;
    }

    /**
     * Deletes the conversation's stored attachments.
     *
     * @return false when the store failed
     */
    public boolean deleteAttachments(String conversationId) {
        if (attachmentStore != null && attachmentStore.isResolvable()) {
            try {
                long deleted = attachmentStore.get().deleteByConversation(conversationId);
                if (deleted > 0) {
                    LOGGER.debugf("Deleted %d attachments for conversation %s", deleted, sanitize(conversationId));
                }
            } catch (Exception e) {
                LOGGER.warnf("Failed to delete attachments for conversation %s: %s", sanitize(conversationId), sanitize(e.getMessage()));
                return false;
            }
        }
        return true;
    }

    private boolean vaultUnavailable() {
        if (secretProvider == null || !secretProvider.isResolvable()) {
            return false;
        }
        try {
            return !secretProvider.get().isAvailable();
        } catch (RuntimeException e) {
            return true;
        }
    }
}
