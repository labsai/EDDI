/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Which EDDI reply a Teams message carried, so that a click on its feedback
 * buttons can be filed as a rating of that reply. The feedback activity names
 * only the Teams message it rates ({@code replyToId}); the conversation and the
 * step have to be remembered from when the message was posted.
 * <p>
 * A row is written only for a message posted with feedback buttons (the agent's
 * version takes reply ratings), and expires some time after its rating window
 * closes, so the store holds at most one row per rated reply until then. Each
 * row names the conversation's owner and is erased with that user's data.
 *
 * @since 6.8.0
 */
public interface ITeamsReplyStore {

    /**
     * One posted reply.
     *
     * @param appId
     *            the bot's app id (lower-case)
     * @param conversationId
     *            the Teams conversation, without a channel thread's
     *            {@code ;messageid=} part
     * @param messageId
     *            the id the Bot Connector gave the posted message
     * @param eddiConversationId
     *            the EDDI conversation the reply belongs to
     * @param stepIndex
     *            the reply's step, as the rating endpoints count steps
     * @param userId
     *            the EDDI conversation's owner — the only person whose click counts
     * @param expiresAt
     *            when the row may be forgotten
     */
    record TeamsReply(String appId, String conversationId, String messageId, String eddiConversationId, int stepIndex, String userId,
            Instant expiresAt) {
    }

    /** Inserts or replaces the row for its (appId, conversationId, messageId). */
    void put(TeamsReply reply);

    /** The row of one message; empty when unknown or expired. */
    Optional<TeamsReply> find(String appId, String conversationId, String messageId);

    /** The rows naming {@code userId}, for export. */
    List<TeamsReply> findByUser(String userId);

    /** Deletes the rows naming {@code userId}; returns how many. */
    long deleteByUser(String userId);

    /** How many rows name {@code userId}, seeing every committed write. */
    long countByUser(String userId);

    /** Deletes the row of one message of an EDDI conversation, if it is there. */
    void deleteMessage(String eddiConversationId, String messageId);

    /** Deletes the rows of an EDDI conversation; returns how many. */
    long deleteByConversation(String eddiConversationId);

    /**
     * How many rows an EDDI conversation has, seeing every committed write.
     */
    long countByConversation(String eddiConversationId);

    /** Deletes expired rows; returns how many. Retention, not enforcement. */
    long deleteExpired();
}
