/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionRecord;
import ai.labs.eddi.configs.groups.model.GroupConversation.DecisionType;
import ai.labs.eddi.configs.groups.model.GroupConversation.DiscussionOutcome;
import ai.labs.eddi.engine.api.IGroupConversationService.GroupDiscussionEventListener;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.CancelledEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.DecisionReachedEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupCompleteEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupErrorEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.GroupStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HitlPauseEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.HumanInputRequestedEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.PhaseStartEvent;
import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink.SpeakerCompleteEvent;
import ai.labs.eddi.integrations.discord.DiscordGroupPauseNotices.Poster;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Streams one group discussion into its Discord thread: each member's
 * contribution as a message, the moderator's synthesis at the end, and a notice
 * when it fails, is cancelled or stops for a person.
 * <p>
 * Agent output stays plain {@code content} (chunked by the poster); the speaker
 * line names the member in bold. Display names come from the group's
 * configuration, so they are flattened to one line and stripped of mention and
 * markdown-heading syntax before they are written.
 * <p>
 * One listener per run, never shared: callbacks arrive on the discussion's own
 * thread in order, and {@link #awaitStop} lets the caller hold its turn slot
 * until the run stops.
 *
 * @since 6.7.0
 */
public class DiscordGroupThreadListener implements GroupDiscussionEventListener {

    private static final Logger LOGGER = Logger.getLogger(DiscordGroupThreadListener.class);

    static final String FAILED_NOTICE = "⚠️ The group discussion failed. Please try again.";
    static final String CANCELLED_NOTICE = "⏹️ The group discussion was cancelled.";
    static final String NO_ANSWER_NOTICE = "_The group discussion ended without an answer._";
    static final String NO_ANSWER = "_%s did not answer (%s)._";

    private final Poster thread;
    private final DiscordGroupPauseNotices pauses;
    private final CountDownLatch stopped = new CountDownLatch(1);
    private volatile String groupConversationId;
    private volatile String stopReason;
    /**
     * This run's deciding record, kept for a round that ends without a synthesis.
     */
    private volatile DecisionRecord decision;

    public DiscordGroupThreadListener(Poster thread, DiscordGroupPauseNotices pauses) {
        this.thread = thread;
        this.pauses = pauses != null ? pauses : DiscordGroupPauseNotices.PLAIN;
    }

    /** The discussion's id, once it has started. */
    public String groupConversationId() {
        return groupConversationId;
    }

    /**
     * Waits until the run completed, failed, was cancelled or paused.
     *
     * @return why it stopped ({@code completed}, {@code failed}, {@code no_answer},
     *         {@code cancelled}, {@code paused}, {@code human_input}), or
     *         {@code null} on timeout
     */
    public String awaitStop(Duration timeout) throws InterruptedException {
        return stopped.await(timeout.toMillis(), TimeUnit.MILLISECONDS) ? stopReason : null;
    }

    private void stop(String reason) {
        if (stopReason == null) {
            stopReason = reason;
        }
        stopped.countDown();
    }

    private void post(String text) {
        try {
            thread.post(text);
        } catch (RuntimeException e) {
            // One message that cannot be posted must not abort the discussion, which
            // runs on regardless and is stored in full.
            LOGGER.warnf("[DISCORD] Could not post a group discussion message: %s", e.getMessage());
        }
    }

    @Override
    public void onGroupStart(GroupStartEvent event) {
        if (event != null) {
            groupConversationId = event.groupConversationId();
            int members = event.memberAgentIds() == null ? 0 : event.memberAgentIds().size();
            post("🧑‍🤝‍🧑 Group discussion" + (event.style() == null ? "" : " (" + plain(event.style()) + ")") + " with " + members
                    + " members.");
        }
    }

    @Override
    public void onPhaseStart(PhaseStartEvent event) {
        if (event != null && event.phaseName() != null && !event.phaseName().isBlank()) {
            post("**" + plain(event.phaseName()) + "**");
        }
    }

    @Override
    public void onSpeakerComplete(SpeakerCompleteEvent event) {
        if (event == null) {
            return;
        }
        String name = plain(event.displayName() == null || event.displayName().isBlank() ? event.agentId() : event.displayName());
        if (SpeakerCompleteEvent.OUTCOME_TIMEOUT.equals(event.outcome()) || SpeakerCompleteEvent.OUTCOME_SKIPPED.equals(event.outcome())) {
            post(NO_ANSWER.formatted(name, SpeakerCompleteEvent.OUTCOME_TIMEOUT.equals(event.outcome()) ? "timed out" : "skipped"));
            return;
        }
        if (event.response() == null || event.response().isBlank()) {
            return;
        }
        String target = event.targetDisplayName() == null || event.targetDisplayName().isBlank()
                ? ""
                : " → " + plain(event.targetDisplayName());
        post("**" + name + "**" + target + "\n" + event.response());
    }

    @Override
    public void onDecisionReached(DecisionReachedEvent event) {
        if (event != null && event.decision() != null && event.decision().type() != DecisionType.NONE) {
            decision = event.decision();
        }
    }

    @Override
    public void onGroupComplete(GroupCompleteEvent event) {
        DiscussionOutcome outcome = event == null ? null : event.outcome();
        // A failed continuation can still carry the earlier round's synthesis: that is
        // not the answer to the new question.
        if (outcome != DiscussionOutcome.FAILED && event != null && event.synthesizedAnswer() != null
                && !event.synthesizedAnswer().isBlank()) {
            post("**Synthesis**\n" + event.synthesizedAnswer());
            stop("completed");
            return;
        }
        // No answer was posted: say how the round ended (the state can still be
        // COMPLETED, e.g. a failed continuation of an answered discussion).
        if (outcome == DiscussionOutcome.FAILED) {
            if (stopReason == null) {
                // not repeated when onGroupError has already told the channel
                post(FAILED_NOTICE);
            }
            stop("failed");
        } else if (outcome == DiscussionOutcome.NO_ANSWER) {
            if (stopReason == null) {
                post(NO_ANSWER_NOTICE);
            }
            stop("no_answer");
        } else {
            // A negotiation that ends in agreement has no synthesis phase: the decision is
            // the round's answer.
            DecisionRecord decided = decision;
            if (outcome == DiscussionOutcome.ANSWERED && decided != null && decided.outcome() != null && !decided.outcome().isBlank()) {
                post("**Decision**\n" + decided.outcome());
            }
            stop("completed");
        }
    }

    @Override
    public void onGroupError(GroupErrorEvent event) {
        if (stopReason != null) {
            // The service reports some failures twice (the run and its async wrapper).
            return;
        }
        // The error text can name internals; it goes to the log, not the channel.
        LOGGER.warnf("[DISCORD] Group discussion %s failed: %s", sanitize(groupConversationId), event == null ? null : sanitize(event.error()));
        post(FAILED_NOTICE);
        stop("failed");
    }

    @Override
    public void onCancelled(CancelledEvent event) {
        post(CANCELLED_NOTICE);
        stop("cancelled");
    }

    @Override
    public void onHitlPause(HitlPauseEvent event) {
        try {
            pauses.groupPaused(groupConversationId, event, this::post);
        } catch (RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not post the approval notice: %s", e.getMessage());
        }
        stop("paused");
    }

    @Override
    public void onHumanInputRequested(HumanInputRequestedEvent event) {
        try {
            pauses.humanInputRequested(groupConversationId, event, this::post);
        } catch (RuntimeException e) {
            LOGGER.warnf("[DISCORD] Could not post the human-input notice: %s", e.getMessage());
        }
        stop("human_input");
    }

    /**
     * A configured label (a display name, a phase or style name) made safe to put
     * inside a line: one line, at most 80 characters, no mention, heading or
     * emphasis syntax.
     */
    static String plain(String label) {
        if (label == null) {
            return "";
        }
        String flat = label.replaceAll("[\\r\\n\\t_]+", " ").replaceAll("[@<>*`#|~]", "").replaceAll(" {2,}", " ").trim();
        if (flat.length() <= 80) {
            return flat;
        }
        int cut = 79;
        if (Character.isHighSurrogate(flat.charAt(cut - 1))) {
            cut--; // never leave half of a surrogate pair at the cut
        }
        return flat.substring(0, cut) + "…";
    }
}
