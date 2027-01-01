/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.channels.hitl;

import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision.HitlVerdict;
import ai.labs.eddi.engine.memory.model.ConversationMemorySnapshot;
import ai.labs.eddi.integrations.channels.HmacSignatures;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * What every chat adapter (Slack, Teams, Discord) says and decides about a
 * human-in-the-loop pause, independent of how it renders it. Plan item 0.7.
 * <p>
 * Three parts, each with a fixed contract an adapter must not re-implement:
 * <ol>
 * <li><b>Texts</b> — the in-thread notices ({@link #PAUSE_NOTICE},
 * {@link #STILL_AWAITING_NOTICE}, {@link #CONVERSATION_NOT_ACTIVE_NOTICE}),
 * {@link #pauseNotice}, {@link #timeoutInfo} and {@link #decisionSummary}.
 * Anything a model or an agent author wrote (the pause reason, a decider id) is
 * passed through the adapter's own escaping function, because only the adapter
 * knows its markup.</li>
 * <li><b>Posting an approval card</b> — {@link #planApprovalCard}. The card is
 * <em>recorded before it is posted</em>, keyed by the pause's identity
 * ({@link #pauseEpochOf}), not the conversation, so a second pause of the same
 * conversation gets its own card and a repeat of the same pause gets none. A
 * card gets actions (buttons) only when approvers are configured, the
 * integration name can be carried in the action, the pause is known and the
 * record was written; otherwise it is a notification. Each card carries a fresh
 * {@link #newCardId() card id} in its actions, so only that card can resolve
 * its pause. If delivery fails the adapter deletes the record, so a later retry
 * is not suppressed.</li>
 * <li><b>Accepting a decision</b> — {@link #checkCard}: after the adapter has
 * verified who clicked (its own approver list, fail closed, and only where
 * {@link ChannelApproverAuthority} lets that list decide), the click must carry
 * a card id, match a card this integration recorded for the subject, the
 * subject must be paused now, and that pause must be the one the card was
 * posted for. Only {@link CardCheck#accepted()} may resume anything, and the
 * resulting {@link CardCheck#pauseId()} goes into the decision
 * ({@link HitlDecision#setPauseId}).</li>
 * </ol>
 *
 * @since 6.7.0
 */
public final class ChatHitlNotices {

    /** In-thread notice when a turn pauses for approval. */
    public static final String PAUSE_NOTICE = "⏸️ This conversation is awaiting human approval.";

    /** Notice when the user keeps messaging a paused conversation. */
    public static final String STILL_AWAITING_NOTICE = "⏸️ Still awaiting approval — a reviewer must decide before I can continue.";

    /**
     * Notice when a message was dropped because the conversation was busy or no
     * longer active (a skipped turn).
     */
    public static final String CONVERSATION_NOT_ACTIVE_NOTICE = "⚠️ I couldn't process that just now — the conversation is busy or no longer active. Please try again.";

    /**
     * Shown on an approval card posted without actions because its pause could not
     * be read yet.
     */
    public static final String UNKNOWN_PAUSE_NOTE = "The pause could not be read yet, so this card has no buttons. The conversation's user "
            + "can send another message in its thread to get a card with buttons, or approve or reject via the API (REST or MCP).";

    /**
     * The pause epoch of an unknown pause; a card recorded with it matches nothing.
     */
    public static final String UNKNOWN_PAUSE = "";

    private static final SecureRandom RANDOM = new SecureRandom();

    private ChatHitlNotices() {
    }

    // ─── Texts ────────────────────────────────────────────────────────────

    /**
     * {@link #PAUSE_NOTICE}, followed by the pause reason when the bookmark has
     * one.
     *
     * @param quoteReason
     *            renders the reason in the adapter's markup, escaped, including its
     *            separator from the notice (Slack: {@code "\n> " + escape(r)})
     */
    public static String pauseNotice(ConversationMemorySnapshot bookmark, UnaryOperator<String> quoteReason) {
        String reason = bookmark != null ? bookmark.getHitlPauseReason() : null;
        if (reason != null && !reason.isBlank()) {
            return PAUSE_NOTICE + quoteReason.apply(reason);
        }
        return PAUSE_NOTICE;
    }

    /**
     * {@code "POLICY (timeout)"}, {@code "POLICY"}, or {@code null} when no policy
     * is set.
     */
    public static String timeoutInfo(String policy, String approvalTimeout) {
        if (policy == null || policy.isBlank()) {
            return null;
        }
        if (approvalTimeout != null && !approvalTimeout.isBlank()) {
            return policy + " (" + approvalTimeout + ")";
        }
        return policy;
    }

    /** {@link #timeoutInfo(String, String)} of a pause bookmark. */
    public static String timeoutInfo(ConversationMemorySnapshot bookmark) {
        if (bookmark == null) {
            return null;
        }
        return timeoutInfo(bookmark.getHitlTimeoutPolicy() != null ? bookmark.getHitlTimeoutPolicy().name() : null,
                bookmark.getHitlApprovalTimeout());
    }

    /**
     * The message posted in the conversation's thread once a pause is resolved.
     *
     * @param decidedBy
     *            the recorded decider ({@code slack:U1}, {@code teams:…},
     *            {@code system:timeout}, …) or null
     * @param continuationFailed
     *            whether the resumed turn ended in error
     * @param mention
     *            renders a human decider in the adapter's markup (a mention, or the
     *            escaped id); automated deciders ({@code system:…}) are shown as is
     */
    public static String decisionSummary(HitlVerdict verdict, String decidedBy, boolean continuationFailed, UnaryOperator<String> mention) {
        boolean automated = decidedBy != null && decidedBy.startsWith("system:");
        String who = automated ? "(" + decidedBy + ")" : (decidedBy != null ? "by " + mention.apply(decidedBy) : "");
        if (continuationFailed) {
            return ("⚠️ Approval processed " + who).trim() + " — but the continuation failed. Please check the agent configuration or logs.";
        }
        if (verdict == HitlVerdict.REJECTED) {
            return ("⛔ Approval rejected " + who).trim() + " — the paused action was not performed.";
        }
        if (verdict == HitlVerdict.APPROVED) {
            return ("✅ Approved " + who).trim() + " — continuing.";
        }
        // No verdict: cancelled, timed out with abort, or ended.
        return ("⛔ The pending approval was cancelled or expired " + who).trim() + " — the paused action was not performed.";
    }

    // ─── Identity of a pause and a card ────────────────────────────────────

    /** Pause identity for a pause timestamp — {@link #UNKNOWN_PAUSE} when null. */
    public static String pauseEpochOf(Instant pausedAt) {
        return pausedAt != null ? String.valueOf(pausedAt.toEpochMilli()) : UNKNOWN_PAUSE;
    }

    /**
     * A fresh, unguessable card id: 128 random bits as URL-safe base64 (22
     * characters, never {@code |} or {@code :}), so it can end an action value.
     */
    public static String newCardId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // ─── Posting a card ───────────────────────────────────────────────────

    /** Writes the record of a card about to be posted. */
    @FunctionalInterface
    public interface CardRecorder {
        /**
         * @return {@code true} when the record was written (post the card),
         *         {@code false} when a live record for this pause already exists (a
         *         card was posted already: post nothing)
         * @throws RuntimeException
         *             when the store failed; the card is then posted without actions
         */
        boolean tryRecord(String cardId, String pauseEpoch);
    }

    /** What {@link #planApprovalCard} decided. */
    public enum CardOutcome {
        /** No approval target is configured: nothing to post. */
        NO_TARGET,
        /** A card for this pause was posted already: post nothing. */
        ALREADY_POSTED,
        /** Post the card (with or without actions, see {@link CardPlan}). */
        POST
    }

    /** Why a posted card has no actions; {@link #NONE} when it has them. */
    public enum NoActionsReason {
        NONE,
        /** No approver is configured: a notification only, by design. */
        NO_APPROVERS,
        /**
         * The approver list may not decide for this agent or group; see
         * {@link ChannelApproverAuthority}.
         */
        NOT_ENTITLED,
        /** The integration name cannot be carried in an action. */
        UNBINDABLE_INTEGRATION,
        /**
         * The pause could not be read yet; see
         * {@link ChatHitlNotices#UNKNOWN_PAUSE_NOTE}.
         */
        UNKNOWN_PAUSE,
        /**
         * The record could not be written; without it no decision could be accepted.
         */
        RECORD_FAILED
    }

    /**
     * The card to post.
     *
     * @param outcome
     *            whether to post at all
     * @param withActions
     *            whether the card gets approve/reject actions
     * @param noActionsReason
     *            why it has none
     * @param recorded
     *            whether a record was written (delete it if delivery fails)
     * @param cardId
     *            the id to carry in the card's actions
     * @param pauseEpoch
     *            the pause the card is for ({@link #UNKNOWN_PAUSE} if unknown)
     * @param note
     *            a note to show on the card, or null
     * @param pauseReason
     *            the pause reason from the bookmark (unescaped), or null
     * @param timeoutInfo
     *            {@link ChatHitlNotices#timeoutInfo} of the bookmark, or null
     */
    public record CardPlan(CardOutcome outcome, boolean withActions, NoActionsReason noActionsReason, boolean recorded, String cardId,
            String pauseEpoch, String note, String pauseReason, String timeoutInfo) {
        public boolean post() {
            return outcome == CardOutcome.POST;
        }
    }

    /**
     * Decides whether and how to post the approval card of a pause, writing its
     * record first.
     *
     * @param approvalTarget
     *            where approval cards go (a channel or conversation id); blank
     *            means notification-only is off
     * @param approversConfigured
     *            whether the integration names approvers (fail closed: none means
     *            no actions)
     * @param integrationBindable
     *            whether the integration's name can be carried in an action value
     * @param bookmark
     *            the pause bookmark (its {@code hitlPausedAt} is the pause
     *            identity), or null when it could not be read
     */
    public static CardPlan planApprovalCard(String approvalTarget, boolean approversConfigured, boolean integrationBindable,
                                            ConversationMemorySnapshot bookmark, CardRecorder recorder) {
        return planApprovalCard(approvalTarget, approversConfigured, true, integrationBindable, bookmark, recorder);
    }

    /**
     * {@link #planApprovalCard(String, boolean, boolean, ConversationMemorySnapshot, CardRecorder)}
     * for an integration whose approver list is checked first.
     *
     * @param approversEntitled
     *            whether that list may decide here
     *            ({@link ChannelApproverAuthority}); the card says so when it may
     *            not. It is recorded all the same, so the pause gets one card
     */
    public static CardPlan planApprovalCard(String approvalTarget, boolean approversListed, boolean approversEntitled,
                                            boolean integrationBindable, ConversationMemorySnapshot bookmark, CardRecorder recorder) {
        boolean approversConfigured = approversListed && approversEntitled;
        NoActionsReason withoutApprovers = approversListed ? NoActionsReason.NOT_ENTITLED : NoActionsReason.NO_APPROVERS;
        String withoutApproversNote = approversListed ? ChannelApproverAuthority.NOT_ENTITLED_NOTE : null;
        String reason = bookmark != null ? bookmark.getHitlPauseReason() : null;
        String timeout = timeoutInfo(bookmark);
        String cardId = newCardId();
        String pauseEpoch = pauseEpochOf(bookmark != null ? bookmark.getHitlPausedAt() : null);
        if (approvalTarget == null || approvalTarget.isBlank()) {
            return new CardPlan(CardOutcome.NO_TARGET, false, NoActionsReason.NONE, false, cardId, pauseEpoch, null, reason, timeout);
        }
        if (!integrationBindable) {
            return new CardPlan(CardOutcome.POST, false, NoActionsReason.UNBINDABLE_INTEGRATION, false, cardId, pauseEpoch, null, reason,
                    timeout);
        }
        if (UNKNOWN_PAUSE.equals(pauseEpoch)) {
            // A card that does not know its pause could approve a later one: no actions,
            // no record. The user's next message in the thread posts a card for the real
            // pause.
            return new CardPlan(CardOutcome.POST, false, approversConfigured ? NoActionsReason.UNKNOWN_PAUSE : withoutApprovers, false,
                    cardId, pauseEpoch, approversConfigured ? UNKNOWN_PAUSE_NOTE : withoutApproversNote, reason, timeout);
        }
        boolean recorded;
        try {
            if (!recorder.tryRecord(cardId, pauseEpoch)) {
                return new CardPlan(CardOutcome.ALREADY_POSTED, false, NoActionsReason.NONE, false, cardId, pauseEpoch, null, reason,
                        timeout);
            }
            recorded = true;
        } catch (RuntimeException e) {
            // Fail closed: without a record no decision on this card could be accepted.
            return new CardPlan(CardOutcome.POST, false, NoActionsReason.RECORD_FAILED, false, cardId, pauseEpoch, null, reason, timeout);
        }
        return new CardPlan(CardOutcome.POST, approversConfigured, approversConfigured ? NoActionsReason.NONE : withoutApprovers, recorded,
                cardId, pauseEpoch, approversConfigured ? null : withoutApproversNote, reason, timeout);
    }

    // ─── Accepting a decision ───────────────────────────────────────────────

    /** A recorded approval card, as the adapter's store holds it. */
    public interface ApprovalCard {
        /** Constant-time match of a presented card id; a missing id never matches. */
        boolean matchesCard(String presentedCardId);

        /** Whether the card was posted for the pause that began at {@code pausedAt}. */
        boolean matchesPause(Instant pausedAt);

        /** {@link #matchesCard} for a stored id. */
        static boolean cardIdsMatch(String storedCardId, String presentedCardId) {
            if (storedCardId == null || storedCardId.isEmpty() || presentedCardId == null || presentedCardId.isEmpty()) {
                return false;
            }
            return HmacSignatures.constantTimeEquals(storedCardId, presentedCardId);
        }

        /** {@link #matchesPause} for a stored pause epoch. */
        static boolean pauseEpochMatches(String storedPauseEpoch, Instant pausedAt) {
            return pausedAt != null && String.valueOf(pausedAt.toEpochMilli()).equals(storedPauseEpoch);
        }
    }

    /**
     * Whether the decision's subject is paused right now, and since when.
     *
     * @param readable
     *            false when it could not be read (a transient store failure)
     */
    public record PauseState(boolean readable, boolean paused, Instant pausedAt) {
        public static final PauseState UNREADABLE = new PauseState(false, false, null);
        public static final PauseState NOT_PAUSED = new PauseState(true, false, null);

        public static PauseState pausedSince(Instant pausedAt) {
            return new PauseState(true, true, pausedAt);
        }
    }

    /** Why a decision was not accepted, or {@link #ACCEPTED}. */
    public enum CardVerdict {
        ACCEPTED,
        /** The action carries no card id: a legacy or forged action. */
        NOT_BOUND,
        /** The records could not be read: refuse, the card may be retried. */
        RECORDS_UNREADABLE,
        /** This integration recorded no card for the subject. */
        NO_CARD_POSTED,
        /** The card id matches none of this integration's cards for the subject. */
        UNKNOWN_CARD,
        /** The subject could not be read: refuse, leave the card for a retry. */
        PAUSE_UNREADABLE,
        /**
         * The subject is not paused (resolved, ended, gone): show the card as resolved.
         */
        NOT_PAUSED,
        /** The card was posted for an earlier pause: show it as resolved. */
        EARLIER_PAUSE
    }

    /**
     * The outcome of {@link #checkCard}; {@code pauseId} is set when accepted.
     */
    public record CardCheck(CardVerdict verdict, String pauseId) {
        public boolean accepted() {
            return verdict == CardVerdict.ACCEPTED;
        }

        /**
         * Whether the card should now be shown as resolved (nothing left to decide).
         */
        public boolean cardIsStale() {
            return verdict == CardVerdict.NOT_PAUSED || verdict == CardVerdict.EARLIER_PAUSE;
        }
    }

    /** Reads this integration's recorded cards for the subject. */
    @FunctionalInterface
    public interface CardLookup {
        List<? extends ApprovalCard> cards();
    }

    /** Reads the subject's current pause. */
    @FunctionalInterface
    public interface PauseLookup {
        PauseState pause();
    }

    /**
     * Checks a clicked action against the recorded cards and the subject's current
     * pause, in this order: card id present, records readable, a card recorded, the
     * card id matches one, the pause readable, paused, and the same pause. Call it
     * only after the clicking user was verified as an approver.
     */
    public static CardCheck checkCard(String presentedCardId, CardLookup cards, PauseLookup pause) {
        if (presentedCardId == null || presentedCardId.isBlank()) {
            return new CardCheck(CardVerdict.NOT_BOUND, null);
        }
        List<? extends ApprovalCard> records;
        try {
            records = cards.cards();
        } catch (RuntimeException e) {
            return new CardCheck(CardVerdict.RECORDS_UNREADABLE, null);
        }
        if (records == null || records.isEmpty()) {
            return new CardCheck(CardVerdict.NO_CARD_POSTED, null);
        }
        ApprovalCard card = records.stream().filter(r -> r.matchesCard(presentedCardId)).findFirst().orElse(null);
        if (card == null) {
            return new CardCheck(CardVerdict.UNKNOWN_CARD, null);
        }
        PauseState state = pause.pause();
        if (state == null || !state.readable()) {
            return new CardCheck(CardVerdict.PAUSE_UNREADABLE, null);
        }
        if (!state.paused()) {
            return new CardCheck(CardVerdict.NOT_PAUSED, null);
        }
        if (!card.matchesPause(state.pausedAt())) {
            return new CardCheck(CardVerdict.EARLIER_PAUSE, null);
        }
        return new CardCheck(CardVerdict.ACCEPTED, HitlDecision.pauseIdOf(state.pausedAt()));
    }
}
