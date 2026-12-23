/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.groups;

import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.datastore.IResourceStore;

import java.util.List;

/**
 * Store interface for group conversation transcripts. DB-agnostic, uses
 * {@code IResourceStorageFactory} under the hood.
 *
 * @author ginccc
 */
public interface IGroupConversationStore {

    String create(GroupConversation conversation) throws IResourceStore.ResourceStoreException;

    GroupConversation read(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException;

    /**
     * {@link #read} from the authoritative copy, so a state another node just
     * stored is never missed. For a decision that must not act on a stale replica.
     */
    default GroupConversation readFromPrimary(String id) throws IResourceStore.ResourceNotFoundException, IResourceStore.ResourceStoreException {
        return read(id);
    }

    /**
     * Replaces an existing document. <strong>Never creates one</strong>: a document
     * that no longer exists raises {@link GroupConversationGoneException}. The
     * write used to be an upsert, so a discussion still running when its document
     * was deleted — by a GDPR erasure, or by the delete endpoint — wrote the whole
     * transcript back on its next phase and undid the deletion.
     */
    void update(GroupConversation conversation) throws IResourceStore.ResourceStoreException;

    void delete(String id) throws IResourceStore.ResourceStoreException;

    /**
     * One page of a group's conversations, most recently modified first.
     *
     * @param index
     *            the page number, 0-based: page {@code index} starts at row
     *            {@code index * limit}
     * @param limit
     *            the page size
     */
    List<GroupConversation> listByGroupId(String groupId, int index, int limit) throws IResourceStore.ResourceStoreException;

    /**
     * As {@link #listByGroupId(String, int, int)}, restricted to conversations
     * owned by {@code ownerUserId} ({@code null} = every owner). The owner
     * restriction is part of the QUERY, so {@code index}/{@code limit} page through
     * the caller's own conversations — filtering a page after fetching it handed a
     * non-admin short or empty pages while their conversations sat on later ones.
     */
    List<GroupConversation> listByGroupId(String groupId, String ownerUserId, int index, int limit)
            throws IResourceStore.ResourceStoreException;

    /**
     * Atomically transition a group conversation from expectedState to newState.
     * Returns true if the transition succeeded (state matched), false if the state
     * had already changed (concurrent modification).
     */
    boolean compareAndSetState(String id, GroupConversation.GroupConversationState expectedState,
                               GroupConversation.GroupConversationState newState)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException;

    /**
     * Update the group conversation only if it is currently in the expected state.
     * Throws {@link IResourceStore.ResourceModifiedException} if the conversation
     * exists but the state does not match (CAS conflict — REST: 409), and
     * {@link GroupConversationGoneException} (unchecked) if the conversation was
     * deleted concurrently (REST: 404) — the two zero-match outcomes are
     * deliberately distinguishable so callers never report a deletion as a state
     * conflict.
     */
    void updateIfState(GroupConversation gc, GroupConversation.GroupConversationState expectedState)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException;

    /**
     * As {@link #updateIfState}, but the write also requires the stored
     * {@link GroupConversation#getPauseId() pauseId} to equal
     * {@code expectedPauseId} — ONE atomic multi-field compare-and-set. A
     * state-only CAS cannot tell the pause a decision was issued for from a NEWER
     * pause of the same state (resume then re-pause lands between the read and the
     * write: ABA), so a stale approve/reject/cancel/timeout would act on a pause it
     * never saw; this one conflicts instead. {@code null} {@code expectedPauseId}
     * degrades to the plain state CAS (the caller names no pause). Documents
     * persisted before the field existed carry no pauseId; for them the id is
     * matched as absent, which is safe because any later write stamps it.
     * <p>
     * Same zero-match contract as {@link #updateIfState}.
     */
    void updateIfStateAndPause(GroupConversation gc, GroupConversation.GroupConversationState expectedState,
                               String expectedPauseId)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceModifiedException;

    /**
     * The group conversation targeted by a conditional update no longer exists.
     * Unchecked so existing CAS call sites keep compiling; surfaces that expose the
     * operation should map it to 404 rather than a 409 conflict.
     */
    class GroupConversationGoneException extends RuntimeException {
        public GroupConversationGoneException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Find all group conversations currently in the given state.
     */
    List<GroupConversation> findByState(GroupConversation.GroupConversationState state)
            throws IResourceStore.ResourceStoreException;

    /**
     * Bounded variant of {@link #findByState} with an optional group filter — backs
     * the pending-approvals listing endpoint.
     *
     * @param groupId
     *            restrict results to this group configuration ID; {@code null} for
     *            all groups
     * @param limit
     *            maximum number of conversations to return
     */
    List<GroupConversation> findByState(GroupConversation.GroupConversationState state, String groupId, int limit)
            throws IResourceStore.ResourceStoreException;
}
