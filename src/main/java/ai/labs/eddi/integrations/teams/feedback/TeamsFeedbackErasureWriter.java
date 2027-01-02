/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.engine.gdpr.ProcessingRestrictedException;
import ai.labs.eddi.engine.gdpr.ProcessingRestrictionUnavailableException;
import ai.labs.eddi.engine.gdpr.erasure.AsyncErasureWriter;
import ai.labs.eddi.engine.gdpr.erasure.DrainBarrier;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard;
import ai.labs.eddi.engine.gdpr.erasure.ErasureGuard.Admission;
import ai.labs.eddi.engine.ratings.IConversationRatingStore;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.WebApplicationException;

import java.time.Duration;
import java.time.Instant;

/**
 * The part of Teams feedback in the erasure guarantee ({@link ErasureGuard}).
 * Two writes happen after the turn they belong to: the row that says which step
 * a posted message carried, written once Teams took the message, and the rating
 * a click gives. Either could land after an erasure removed the user's data.
 * <ul>
 * <li>{@link #guarded} runs each of them, on the caller's thread, inside the
 * drain barrier and between the guard's two checks.</li>
 * <li>User erasure: {@link TeamsReplyMaintenance} deletes the reply rows and
 * verifies; the ratings are deleted by their own participant.</li>
 * <li>A conversation delete removes its reply rows. Its ratings stay, as every
 * rating of a deleted conversation does.</li>
 * </ul>
 * Row ids hold no user id, as they are stored in pending removals:
 * {@code reply:<conversation>|<message>} and
 * {@code rating:<conversation>|<step>}, both with the EDDI conversation.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsFeedbackErasureWriter implements AsyncErasureWriter {

    /**
     * Recorded in pending removals: never rename. Also the name of
     * {@link TeamsReplyMaintenance}, whose verification retries them.
     */
    public static final String NAME = "teamsReplies";

    private static final String REPLY_PREFIX = "reply:";
    private static final String RATING_PREFIX = "rating:";

    private final ITeamsReplyStore replies;
    private final IConversationRatingStore ratings;
    private final DrainBarrier barrier = new DrainBarrier();

    @Inject
    public TeamsFeedbackErasureWriter(ITeamsReplyStore replies, IConversationRatingStore ratings) {
        this.replies = replies;
        this.ratings = ratings;
    }

    public static String replyRowId(String eddiConversationId, String messageId) {
        return REPLY_PREFIX + eddiConversationId + "|" + messageId;
    }

    public static String ratingRowId(String eddiConversationId, int stepIndex) {
        return RATING_PREFIX + eddiConversationId + "|" + stepIndex;
    }

    /**
     * Runs {@code write} unless the user or the conversation was erased, and takes
     * the row back when an erasure began meanwhile. A write that throws is checked
     * too: it may have reached the store. A write that <em>refuses</em> (a
     * {@link WebApplicationException} or an exception of the processing
     * restriction, as the rating writer throws before it stores) is not: the row
     * there, if any, is an older one.
     *
     * @param capturedAt
     *            when the content arose, not when it is written
     * @return whether the row was written and may stay; {@code false} only when the
     *         user or the conversation was erased
     * @throws IllegalStateException
     *             when the tombstones could not be read, so nothing was kept: the
     *             write may be tried again
     */
    public boolean guarded(ErasureGuard guard, String userId, String eddiConversationId, Instant capturedAt, String rowId, Runnable write) {
        boolean[] kept = new boolean[1];
        barrier.execute(Runnable::run, () -> {
            Admission admission = guard.beforeWrite(userId, eddiConversationId, capturedAt);
            if (!admission.allowed()) {
                requireErased(admission);
                return;
            }
            // An earlier attempt whose check failed may have left a removal of this row
            // behind; its retry would delete what is stored now. Cleared first, so the
            // retry cannot run between the write and the clearing.
            guard.cancelPendingRemoval(NAME, rowId);
            try {
                write.run();
            } catch (WebApplicationException | ProcessingRestrictedException | ProcessingRestrictionUnavailableException refused) {
                throw refused;
            } catch (RuntimeException e) {
                guard.afterWrite(NAME, rowId, admission, () -> removeRow(rowId));
                throw e;
            }
            if (guard.afterWrite(NAME, rowId, admission, () -> removeRow(rowId))) {
                requireErased(guard.beforeWrite(userId, eddiConversationId, capturedAt));
                return;
            }
            kept[0] = true;
        });
        return kept[0];
    }

    /** Nothing was kept: fine after an erasure, an error when that is not known. */
    private static void requireErased(Admission admission) {
        if (admission.allowed() || admission.checkFailed()) {
            throw new IllegalStateException("Could not check whether the user or conversation was erased; nothing was stored");
        }
    }

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public boolean awaitDrained(Duration timeout) throws InterruptedException {
        return barrier.awaitDrained(timeout);
    }

    @Override
    public void removeRow(String rowId) {
        boolean reply = rowId != null && rowId.startsWith(REPLY_PREFIX);
        boolean rating = rowId != null && rowId.startsWith(RATING_PREFIX);
        String[] parts = reply || rating ? rowId.substring(rowId.indexOf(':') + 1).split("\\|", 2) : new String[0];
        if (parts.length != 2) {
            throw new IllegalArgumentException("Not a Teams feedback row id: " + rowId);
        }
        if (reply) {
            replies.deleteMessage(parts[0], parts[1]);
        } else {
            ratings.delete(parts[0], Integer.parseInt(parts[1]));
        }
    }

    @Override
    public long eraseConversation(String conversationId) {
        return replies.deleteByConversation(conversationId);
    }

    @Override
    public long countForConversation(String conversationId) {
        return replies.countByConversation(conversationId);
    }
}
