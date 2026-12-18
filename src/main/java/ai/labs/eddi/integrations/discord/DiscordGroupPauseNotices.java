/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HitlPauseEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HumanInputRequestedEvent;

/**
 * What a Discord group thread says when a discussion stops for a person: a
 * reviewer's approval ({@link HitlPauseEvent}) or a human member's turn
 * ({@link HumanInputRequestedEvent}).
 * <p>
 * The seam the Discord approval cards plug into. Today's implementation,
 * {@link #PLAIN}, posts a plain notice and points at the places where the pause
 * can be resolved; the card-based one (buttons and an edit-before-approve
 * modal) is built on the channel-agnostic HITL notices once they exist, and
 * replaces it without touching {@link DiscordGroupThreadListener}.
 *
 * @since 6.7.0
 */
public interface DiscordGroupPauseNotices {

    /** Posts into the discussion's thread. */
    interface Poster {
        void post(String text);
    }

    /** The discussion paused for a reviewer. */
    void groupPaused(String groupConversationId, HitlPauseEvent event, Poster thread);

    /** The discussion waits for a human member's contribution. */
    void humanInputRequested(String groupConversationId, HumanInputRequestedEvent event, Poster thread);

    /** Plain notices, no components. */
    DiscordGroupPauseNotices PLAIN = new DiscordGroupPauseNotices() {
        @Override
        public void groupPaused(String groupConversationId, HitlPauseEvent event, Poster thread) {
            thread.post(PAUSED_NOTICE.formatted(phaseOf(event == null ? null : event.phaseName())));
        }

        @Override
        public void humanInputRequested(String groupConversationId, HumanInputRequestedEvent event, Poster thread) {
            // Not the display name: an escalation to a person carries their principal id
            // there, which must not be posted in a public channel.
            thread.post(HUMAN_INPUT_NOTICE);
        }
    };

    String PAUSED_NOTICE = "⏸️ The discussion is waiting for a reviewer's approval%s. It can be approved in the EDDI Manager, "
            + "over the API or MCP; the result is not posted here yet.";

    String HUMAN_INPUT_NOTICE = "✋ The discussion is waiting for a team member's contribution, which they can give in EDDI Workforce.";

    private static String phaseOf(String phaseName) {
        return phaseName == null || phaseName.isBlank() ? "" : " (phase " + DiscordGroupThreadListener.plain(phaseName) + ")";
    }
}
