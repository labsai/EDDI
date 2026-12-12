/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email;

import java.util.Set;

/**
 * Where the email approval gate's hold of an inbound mail stands (email plan v3
 * §8.1): the ledger row's own {@code approvalState}, and the matching
 * {@code lastError} notes.
 * <p>
 * A new conversation pauses before {@code CONVERSATION_START}; the mail's own
 * turn cannot be submitted into a paused conversation, so its row is closed as
 * {@link #AWAITING_START}, with a SHA-256 of the raw mail
 * ({@code contentHash}). When the pause is approved the row goes back to
 * {@code RECEIVED} as {@link #START_APPROVED}, the next poll fetches the mail
 * again — the one with that hash — and submits it into the now-started
 * conversation without a second pause. A mail that does not hash the same is
 * not the mail that was approved: it waits for approval again. A rejection
 * leaves the row {@link #REJECTED}; a start that failed, a pause that was
 * cancelled and a conversation that is gone end it {@link #START_FAILED},
 * {@link #START_CANCELLED} and {@link #CONVERSATION_GONE}. The resume observer
 * settles a hold when the decision is made; the stranded sweep settles what it
 * missed ({@code EmailInboundSweeper}).
 * <p>
 * The approval lives in {@code approvalState}, not in {@code lastError}: a
 * deferral, a retry or a claim rewrites {@code lastError}, and must not undo
 * it.
 */
public final class EmailApprovalNotes {

    /** The conversation was started paused; the mail waits for the decision. */
    public static final String AWAITING_START = "email_gate:awaiting_start";
    /** The paused start was approved: submit the mail, do not hold it again. */
    public static final String START_APPROVED = "email_gate:start_approved";
    /**
     * The paused start was approved and the mail is being handed back to the poll:
     * the approval is recorded, the row not yet reopened ({@code DONE} to
     * {@code RECEIVED}). A mail in this state is approved, and the sweep finishes
     * the reopening if the node that recorded it stopped first.
     */
    public static final String START_REOPENING = "email_gate:start_reopening";
    /** An approver rejected the mail before its agent ran. */
    public static final String REJECTED = "email_gate:rejected";
    /** The start was approved, but {@code CONVERSATION_START} ended in an error. */
    public static final String START_FAILED = "email_gate:start_failed";
    /** The pause was cancelled (or timed out without a verdict): nothing ran. */
    public static final String START_CANCELLED = "email_gate:start_cancelled";
    /** The held conversation no longer exists. */
    public static final String CONVERSATION_GONE = "email_gate:conversation_gone";
    /**
     * The reply to the mail was rejected in review, or its review expired (email
     * plan v3 §8.2): nothing was sent. Not a contact: no answer reached the sender.
     */
    public static final String REPLY_REJECTED = "email_gate:reply_rejected";
    /**
     * The mail went to a GROUP target while the integration's reply review is on: a
     * group's answer cannot wait for review, so none was sent.
     */
    public static final String REPLY_REVIEW_UNSUPPORTED = "email_gate:reply_review_unsupported";
    /**
     * Conversation mode: the mail's turn ran to its end, but no reply was written
     * for it - it had nothing to send, or its reply was held, refused or
     * suppressed. Not a contact: no answer reached the sender.
     */
    public static final String NO_REPLY = "no_reply";

    /**
     * {@code approvalState} of a mail whose reply waits for review (email plan v3
     * §8.2). The resume observer settles it when the review is decided; the
     * stranded sweep settles what the observer missed, so an approved reply is sent
     * even when the resume event never came.
     */
    public static final String AWAITING_REVIEW = "email_gate:awaiting_review";
    /** {@code approvalState} of a mail whose reply review was settled. */
    public static final String REVIEW_SETTLED = "email_gate:review_settled";

    /**
     * Notes of {@code DONE} rows whose mail did not (or not yet) run to an answer:
     * they are no earlier contact for {@code firstContact}.
     */
    public static final Set<String> NOT_A_CONTACT = Set.of(AWAITING_START, REJECTED, START_FAILED, START_CANCELLED, CONVERSATION_GONE,
            REPLY_REJECTED, REPLY_REVIEW_UNSUPPORTED, NO_REPLY, "awaiting_human", "turn_skipped", "turn_failed", "recovered:failed",
            "recovered:awaiting_human");

    private EmailApprovalNotes() {
    }
}
