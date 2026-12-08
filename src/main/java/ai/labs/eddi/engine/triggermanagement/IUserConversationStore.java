/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.triggermanagement;

import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;

import java.util.List;

import static ai.labs.eddi.datastore.IResourceStore.ResourceAlreadyExistsException;

public interface IUserConversationStore {
    UserConversation readUserConversation(String intent, String userId) throws IResourceStore.ResourceStoreException;

    /**
     * {@link #readUserConversation}, read where a write that just committed is
     * certain to be visible. The MongoDB client reads from the nearest member, and
     * a lagging secondary can answer "no mapping" for one the primary already
     * holds; the claim path decides on this read whether to end a conversation, so
     * it reads the primary. The default is the plain read, for a store without
     * replicas.
     */
    default UserConversation readUserConversationFromPrimary(String intent, String userId) throws IResourceStore.ResourceStoreException {
        return readUserConversation(intent, userId);
    }

    /**
     * Reverse lookup: find the managed-conversation mapping that references the
     * given conversationId. Used to resolve a conversation back to its originating
     * channel/thread (e.g. after a HITL resume, to push the outcome to Slack).
     * <p>
     * A conversationId is expected to appear in at most one mapping. If more than
     * one references it, an arbitrary one is returned.
     *
     * @return the mapping, or {@code null} if no mapping references this
     *         conversationId
     */
    UserConversation readUserConversationByConversationId(String conversationId) throws IResourceStore.ResourceStoreException;

    void createUserConversation(UserConversation userConversation) throws ResourceAlreadyExistsException, IResourceStore.ResourceStoreException;

    /**
     * Claim the (intent, userId) mapping for {@code candidate}, or adopt the
     * mapping a concurrent caller stored first.
     * <p>
     * Two requests that both find no mapping (or the same ended one) both start a
     * conversation and both try to store it; only one insert can win. The loser
     * gets the winner's mapping back, so both go on talking to one conversation.
     * <p>
     * <b>The caller owns the conversation it started.</b> When the returned mapping
     * names a different conversation than {@code candidate}, nothing points at the
     * caller's own conversation any more, and the caller must end it.
     * <p>
     * <b>A throw is ambiguous.</b> It does not prove that {@code candidate} was not
     * stored: an insert can commit and the store still fail afterwards (an
     * acknowledgement or a connection close that throws), and a concurrent caller
     * may already have adopted the committed mapping. So after a throw — checked or
     * unchecked, as the MongoDB store lets driver failures through unchecked — the
     * caller re-reads the mapping with {@link #readUserConversationFromPrimary} and
     * ends its own conversation only when no mapping exists or the mapping names
     * another conversation. When the mapping names the caller's conversation, or
     * the re-read fails too, the caller leaves its conversation running.
     *
     * @return {@code candidate} if it was stored, otherwise the mapping that won
     * @throws IResourceStore.ResourceStoreException
     *             if the store fails, or if the insert collided with a mapping that
     *             was gone again by the time it was read
     */
    default UserConversation createOrAdopt(UserConversation candidate) throws IResourceStore.ResourceStoreException {
        try {
            createUserConversation(candidate);
            return candidate;
        } catch (ResourceAlreadyExistsException e) {
            UserConversation winner = readUserConversationFromPrimary(candidate.getIntent(), candidate.getUserId());
            if (winner == null) {
                throw new IResourceStore.ResourceStoreException(
                        "The managed conversation mapping was claimed concurrently and removed again before it could be read");
            }
            return winner;
        }
    }

    void deleteUserConversation(String intent, String userId) throws IResourceStore.ResourceStoreException;

    /**
     * Delete the mapping only if it still points at {@code conversationId}, as one
     * atomic operation.
     * <p>
     * For replacing a mapping whose conversation has ended. Two messages that find
     * the same ended conversation both try to replace it; with a plain delete the
     * second one deletes the fresh mapping the first has just written, and the two
     * go on talking to two different new conversations. Conditioned on the ended
     * conversation's id, the second delete matches nothing, its create then
     * collides with the first one's mapping, and both converge on that one.
     *
     * @return {@code true} if a mapping was deleted
     */
    boolean deleteUserConversationIfMatches(String intent, String userId, String conversationId)
            throws IResourceStore.ResourceStoreException;

    /**
     * Clear the {@link UserConversation#getSilentObserver() silentObserver} marker
     * of the (intent, userId) mapping, as one atomic update that leaves every other
     * field alone — so a concurrent reader never sees the mapping missing. A
     * mapping without the marker, or no mapping, is left as it is.
     *
     * @return {@code true} if a marked mapping was cleared
     */
    boolean confirmThreadParticipation(String intent, String userId) throws IResourceStore.ResourceStoreException;

    // === GDPR ===

    /**
     * Delete all managed conversation mappings for a user (GDPR Art. 17).
     *
     * @return number of mappings deleted
     */
    long deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException;

    /**
     * Get all managed conversation mappings for a user (GDPR Art. 15/20 export).
     */
    List<UserConversation> getAllForUser(String userId) throws IResourceStore.ResourceStoreException;
}
