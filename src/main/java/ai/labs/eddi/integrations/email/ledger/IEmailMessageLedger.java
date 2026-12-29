/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * The email message ledger (email plan §12): one row per message EDDI sends or
 * receives — its state, its retries, and the facts needed to rebuild it.
 * MongoDB and PostgreSQL twins, selected by {@code eddi.datastore.type}.
 * <p>
 * <b>What a row is not:</b> a copy of the message. No body, subject or rendered
 * MIME is ever stored (an inbound row the email approval gate holds keeps a
 * SHA-256 of the raw mail, {@link LedgerEntry#contentHash()}, which reveals
 * nothing of it); a retry re-renders the message from its source (for a
 * notification, the pause it is about), so personal data lives in one place and
 * an erased conversation leaves nothing readable behind here. The one address a
 * row holds is its {@link LedgerEntry#recipient()} — the counterpart of the
 * message: whom an outbound row goes to, whom an inbound row came from — which
 * GDPR erasure and export reach through {@link #findByRecipient} /
 * {@link #deleteByRecipient}.
 * <p>
 * <b>Exactly once, cluster-wide.</b> Two unique keys make every insert a claim:
 * {@link LedgerEntry#idempotencyKey()} (one notification per pause per
 * recipient however many pods observe the pause) and
 * {@code (integrationId, direction, messageId)} (the inbound dedup key of
 * trigger mode). {@link #insertIfAbsent} returns {@code false} for the loser.
 * <p>
 * <b>Claims.</b> A row is worked on by whoever holds its
 * {@link LedgerEntry#claimToken()}: the inserting pod for the immediate first
 * attempt, then a sweeper that won {@link #claimDue}. A claim moves
 * {@code nextAttemptAt} to the end of a lease, so a pod that dies mid-send
 * leaves a row the next sweep picks up, and every state change is conditional
 * on the token, so a claim that was taken over cannot overwrite the new owner's
 * result.
 * <p>
 * <b>Inbound.</b> A trigger-mode mail is a {@link Kind#TRIGGER} row,
 * {@link Direction#IN}, keyed by its Message-ID, moving
 * {@code RECEIVED → CLAIMED → TURN_SUBMITTED → DONE | REFUSED} through
 * conditional {@link #transition}s. While a row is {@code RECEIVED},
 * {@code nextAttemptAt} is when a deferred mail may be tried again; while it is
 * {@code TURN_SUBMITTED}, it is the deadline after which the turn counts as
 * stranded ({@link #findDue}).
 * <p>
 * <b>Replies.</b> A conversation-mode reply is a {@link Kind#REPLY} row,
 * {@link Direction#OUT}, under an idempotency key derived from conversation,
 * step and reply kind, worked like a notification (claim, lease, complete,
 * reschedule). Its Message-ID is what a correspondent's next mail names in
 * {@code In-Reply-To}/{@code References}, so the row is also the thread index
 * ({@link #findByMessage} with {@link Direction#OUT}). Relay webhooks will add
 * single-use replay tokens.
 * <p>
 * <b>Reply recipients.</b> A reply that copies the thread
 * ({@code replyAudience: thread}, email v2 plan §9.5) has more than one
 * address. The row's own {@link LedgerEntry#recipient()} stays its {@code To};
 * every recipient, the {@code To} included, is also a {@link ReplyRecipient} —
 * the child store {@code email_reply_recipients} — written when the reply is
 * queued and narrowed when an attempt drops a {@code Cc}. It is what
 * {@link #hasSentReply} reads (a {@code Cc} of a reply that was sent is a
 * participant of its thread) and what GDPR export and erasure reach by address.
 */
public interface IEmailMessageLedger {

    /** The integration id of mail the deployment sends itself (no channel). */
    String SYSTEM_INTEGRATION = "system";

    /**
     * The most of {@link LedgerEntry#providerId()} a store keeps (the PostgreSQL
     * column width).
     */
    int MAX_PROVIDER_ID = 255;

    /**
     * The most of {@link LedgerEntry#lastError()} a store keeps (the PostgreSQL
     * column width).
     */
    int MAX_LAST_ERROR = 512;

    /**
     * {@code value} cut to at most {@code max} characters, never between the two
     * halves of a surrogate pair. Every store caps the two free-text fields with it
     * on every write: a value over the column width made PostgreSQL refuse the
     * update, which left the row claimed until its lease ran out and retried it
     * forever.
     */
    static String cap(String value, int max) {
        if (value == null || value.length() <= max) {
            return value;
        }
        int end = Character.isHighSurrogate(value.charAt(max - 1)) ? max - 1 : max;
        return value.substring(0, end);
    }

    /** In or out. */
    enum Direction {
        IN, OUT
    }

    /** How an address received a reply. */
    enum RecipientRole {
        TO, CC,
        /**
         * A {@code Cc} whose copy bounced for good: never sent to again and not a
         * participant, but kept so an erasure or export of the address still finds the
         * thread its address sits in.
         */
        BOUNCED
    }

    /**
     * One recipient of a reply row (email v2 plan §9.5).
     *
     * @param rowId
     *            the reply's ledger row
     * @param integrationId
     *            its integration
     * @param conversationId
     *            its conversation, or null
     * @param address
     *            the normalised address
     * @param role
     *            {@code To} or {@code Cc}
     * @param createdAt
     *            when it was written
     * @param expiresAt
     *            when retention removes it (the row's own)
     * @param pendingBounce
     *            the status code of a report that this address failed for good,
     *            while nothing proves who wrote it and nobody has decided about it;
     *            else null
     */
    record ReplyRecipient(String rowId, String integrationId, String conversationId, String address, RecipientRole role, Instant createdAt,
            Instant expiresAt, String pendingBounce) {
        public ReplyRecipient(String rowId, String integrationId, String conversationId, String address, RecipientRole role, Instant createdAt,
                Instant expiresAt) {
            this(rowId, integrationId, conversationId, address, role, createdAt, expiresAt, null);
        }

        public ReplyRecipient {
            Objects.requireNonNull(rowId, "rowId");
            Objects.requireNonNull(integrationId, "integrationId");
            Objects.requireNonNull(address, "address");
            Objects.requireNonNull(role, "role");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }

        /** No address: recipients reach log lines. */
        @Override
        public String toString() {
            return "ReplyRecipient[row=" + rowId + ", " + role + "]";
        }
    }

    /** What a message is for. */
    enum Kind {
        /** A HITL approval notification. */
        NOTIFY,
        /** A conversation-mode reply. */
        REPLY,
        /** An inbound mail that starts a turn (trigger mode). */
        TRIGGER,
        /**
         * A one-off notice to an integration's owners (a budget was reached), sent
         * once, never retried.
         */
        NOTICE,
        /**
         * The sending-health self-test (email channel v3 plan §6.5): the mail an
         * integration sends to its own address. {@code sourceRef} holds the SHA-256 of
         * its single-use token (never the token); the row is {@code SENT} while the
         * test is open and {@code DONE} once the mail came back, with the result in
         * {@code lastError} (see {@code EmailSelfTestResult}).
         */
        SELF_TEST,
        /**
         * A mail a send-out agent sent to a third party (email plan v3 §10), with the
         * requester who asked for it; its own approval, never a reply.
         */
        SENDOUT,
        /**
         * Read only: a kind this version does not know, written by a newer one. No
         * worker picks such a row up and nothing is decided from it. It is never
         * written.
         */
        UNKNOWN;

        /** The stored kind {@code name}, {@link #UNKNOWN} when there is none. */
        static Kind of(String name) {
            for (Kind kind : values()) {
                if (kind.name().equals(name)) {
                    return kind;
                }
            }
            return UNKNOWN;
        }
    }

    /** Where a message is in its life. */
    enum State {
        /** Waiting for its first or a further attempt. */
        PENDING,
        /** Accepted by the relay. Terminal. */
        SENT,
        /** Given up on: a permanent refusal, or the last attempt failed. Terminal. */
        FAILED,
        /**
         * Deliberately not sent — the reason that made it necessary is gone (the pause
         * was decided) or the recipient is suppressed. Terminal.
         */
        SUPPRESSED,
        /**
         * Inbound: recorded, not yet handed to a turn — on its way, or deferred
         * (temporary authentication result, a budget, a quota) until
         * {@code nextAttemptAt}.
         */
        RECEIVED,
        /**
         * Inbound: claimed by one poll, nothing done outside EDDI yet — no conversation
         * started, no turn submitted, the mail not marked. A claim past its deadline
         * (the node died) goes back to {@link #RECEIVED} and the mail, still unmarked
         * in the polled folder, is fetched again.
         */
        CLAIMED,
        /**
         * Inbound: past the point of no return — the conversation is being started or
         * the turn submitted; waiting for it to finish.
         */
        TURN_SUBMITTED,
        /** Inbound: the turn ran (or was resolved by the stranded sweep). Terminal. */
        DONE,
        /**
         * Inbound: deliberately not processed, the reason in {@code lastError}.
         * Terminal.
         */
        REFUSED,
        /**
         * Inbound: refused for reviewable reasons only, and held for a reviewer (email
         * channel v3 plan §7.2). The mail is marked processed (moved to the Held
         * folder) so the cursor advances; {@code nextAttemptAt} is when the review
         * expires. A decision moves it to {@link #RECEIVED} (released) or
         * {@link #REFUSED}. Not terminal, but never due for a poll: only a reviewer or
         * the expiry sweep moves it.
         */
        HELD;

        public boolean isTerminal() {
            return switch (this) {
                case PENDING, RECEIVED, CLAIMED, TURN_SUBMITTED, HELD -> false;
                case SENT, FAILED, SUPPRESSED, DONE, REFUSED -> true;
            };
        }
    }

    /**
     * One ledger row.
     *
     * @param id
     *            the row id (random)
     * @param integrationId
     *            the channel integration, or {@link #SYSTEM_INTEGRATION}
     * @param kind
     *            what the message is for
     * @param direction
     *            in or out
     * @param messageId
     *            the RFC 5322 Message-ID ({@code <…@…>}), minted before the first
     *            attempt and kept across retries
     * @param conversationId
     *            the conversation the message belongs to, or null
     * @param sourceRef
     *            what the message is rebuilt from: for {@link Kind#NOTIFY} the
     *            pause id; for {@link Kind#REPLY} the conversation step
     * @param idempotencyKey
     *            unique; for a notification a digest of kind, conversation, pause
     *            and recipient
     * @param recipient
     *            the normalised address it goes to (outbound) or came from
     *            (inbound: the {@code From}, authenticated or not), or null
     * @param state
     *            its state
     * @param attempts
     *            send attempts started so far
     * @param nextAttemptAt
     *            when a sweeper may claim it next (the end of the current lease
     *            while claimed)
     * @param claimToken
     *            the current claim, or null when unclaimed
     * @param providerId
     *            what the relay answered on acceptance (SMTP reply, capped)
     * @param lastError
     *            the last failure's category and short message, or null — never a
     *            body or a recipient
     * @param createdAt
     *            when it was written
     * @param updatedAt
     *            when it last changed
     * @param expiresAt
     *            when retention removes it
     * @param threadKey
     *            for a {@link Kind#REPLY}, the thread it answers —
     *            {@code sha256(integrationId + "\n" + threadRoot)}, see
     *            {@code EmailThreads} — so a thread's replies are counted together
     *            whoever they went to; null on every other row and on replies
     *            written before it existed (email v2 plan §7.7)
     * @param approvalState
     *            inbound only: where the email approval gate's hold of the mail
     *            stands ({@code EmailApprovalNotes}), or null. Its own field, so
     *            that a deferral, a claim or a retry — which rewrite
     *            {@code lastError} — never lose an approval; changed only by
     *            {@link #transitionApproval}
     * @param contentHash
     *            inbound only: SHA-256 (hex) of the raw mail the gate held, so the
     *            mail that runs after the approval is the mail that was approved;
     *            or null. Also set when a mail is held for review (v3 §7.2): only
     *            that mail may run once released
     * @param signed
     *            OUT rows: whether the message left S/MIME-signed, or null when not
     *            known (inbound rows, rows written before v3 phase C2)
     * @param authVerdict
     *            inbound rows held for review: the sender authentication verdict
     *            when it was held ({@code aligned-pass}, {@code fail}, ...), or
     *            null
     * @param review
     *            inbound rows held for review: where the review stands —
     *            {@code held:<reasons>}, {@code released:<decision>:<reasons>},
     *            {@code discarded:<reasons>} or {@code expired:<reasons>}, reasons
     *            joined by {@code +} — or null. Its own field, so deferrals and the
     *            approval gate, which rewrite {@code lastError}, never lose it;
     *            changed only by {@link #transitionReview}
     * @param requester
     *            {@link Kind#SENDOUT} only: the normalised address of the
     *            authenticated sender who asked for the send — found by
     *            {@link #findByRecipient} and erased by {@link #deleteByRecipient}
     *            like the recipient; null on every other row
     * @param heldAt
     *            inbound rows held for review: when the mail was held (the daily
     *            caps count by it), or null
     * @param submittedAt
     *            inbound rows: when the mail's turn was last submitted (the daily
     *            turn limits count by it), or null when it never was, or was before
     *            this field existed
     * @param claimedMessageId
     *            inbound rows whose {@code messageId} is not the mail's own
     *            Message-ID but a key EDDI made: the Message-ID the mail names.
     *            Anyone can write it, so nothing is decided by it alone; the mail
     *            log shows it, and the mailbox is searched by it. Null otherwise
     * @param notice
     *            inbound rows: something the mail log says about a mail besides its
     *            outcome, {@code <category>:<detail>}, kept when the mail is done;
     *            or null
     */
    record LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId, String sourceRef,
            String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken, String providerId,
            String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey, String approvalState, String contentHash,
            Boolean signed, String authVerdict, String review, Instant heldAt, String requester, Instant submittedAt, String claimedMessageId,
            String notice) {

        /**
         * A row whose Message-ID is its key, that has not reached a turn and carries no
         * notice.
         */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey,
                String approvalState, String contentHash, Boolean signed, String authVerdict, String review, Instant heldAt, String requester) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, approvalState, contentHash, signed, authVerdict,
                    review, heldAt, requester, (Instant) null, (String) null, (String) null);
        }

        /** A row with no requester (every row but a send-out). */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey,
                String approvalState, String contentHash, Boolean signed, String authVerdict, String review, Instant heldAt) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, approvalState, contentHash, signed, authVerdict,
                    review, heldAt, (String) null);
        }

        /** The kind to store; refuses {@link Kind#UNKNOWN}. */
        String storedKind() {
            if (kind == Kind.UNKNOWN) {
                throw new IllegalArgumentException("A row of an unknown kind is never written");
            }
            return kind.name();
        }

        /** This row with {@code requester} ({@link Kind#SENDOUT}). */
        public LedgerEntry withRequester(String requester) {
            return new LedgerEntry(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state,
                    attempts, nextAttemptAt, claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, approvalState,
                    contentHash, signed, authVerdict, review, heldAt, requester, submittedAt, claimedMessageId, notice);
        }

        /**
         * This row for a mail that names {@code claimedMessageId} as its Message-ID and
         * whose raw bytes hash to {@code contentHash}.
         */
        public LedgerEntry ofMail(String claimedMessageId, String contentHash) {
            return new LedgerEntry(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state,
                    attempts, nextAttemptAt, claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, approvalState,
                    contentHash, signed, authVerdict, review, heldAt, requester, submittedAt, claimedMessageId, notice);
        }

        /**
         * The Message-ID the mail itself carries: {@link #messageId()}, unless the row
         * is keyed otherwise because nothing proved that the id is the mail's own.
         */
        public String wireMessageId() {
            return claimedMessageId != null ? claimedMessageId : messageId;
        }

        /** A row whose review, if any, records no hold time, and of no thread. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String approvalState,
                String contentHash, Boolean signed, String authVerdict, String review) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, approvalState, contentHash, signed,
                    authVerdict, review, (Instant) null);
        }

        /** A row of no thread, with a review and the time it was held. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String approvalState,
                String contentHash, Boolean signed, String authVerdict, String review, Instant heldAt) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, approvalState, contentHash, signed,
                    authVerdict, review, heldAt);
        }

        /** A row of a thread, with an approval hold and no review. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey,
                String approvalState, String contentHash, Boolean signed) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, approvalState, contentHash, signed, (String) null,
                    (String) null, (Instant) null);
        }

        /**
         * A row without an approval hold whose {@code signed} is not known (inbound
         * rows, and every row written before v3 phase C2).
         */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, (String) null, (String) null, (Boolean) null);
        }

        /** A row of a thread, without an approval hold. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, (String) null, (String) null, (Boolean) null);
        }

        /**
         * A row of a thread, without an approval hold, whose {@code signed} is known.
         */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String threadKey, Boolean signed) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey, (String) null, (String) null, signed);
        }

        /** A row of no thread and no approval hold whose {@code signed} is known. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, Boolean signed) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, (String) null, (String) null, signed);
        }

        /**
         * A row of no thread with an approval hold whose {@code signed} is not known.
         */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String approvalState,
                String contentHash) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, approvalState, contentHash, (Boolean) null);
        }

        /** A row of no thread with an approval hold. */
        public LedgerEntry(String id, String integrationId, Kind kind, Direction direction, String messageId, String conversationId,
                String sourceRef, String idempotencyKey, String recipient, State state, int attempts, Instant nextAttemptAt, String claimToken,
                String providerId, String lastError, Instant createdAt, Instant updatedAt, Instant expiresAt, String approvalState,
                String contentHash, Boolean signed) {
            this(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state, attempts, nextAttemptAt,
                    claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, (String) null, approvalState, contentHash, signed);
        }

        /**
         * This row with the approval hold, the content hash, the review, the submission
         * time, the claimed Message-ID and the notice of {@code other} — every field
         * the row-rewriting copies must carry over.
         */
        public LedgerEntry withApprovalOf(LedgerEntry other) {
            return new LedgerEntry(id, integrationId, kind, direction, messageId, conversationId, sourceRef, idempotencyKey, recipient, state,
                    attempts, nextAttemptAt, claimToken, providerId, lastError, createdAt, updatedAt, expiresAt, threadKey,
                    other == null ? null : other.approvalState(), other == null ? null : other.contentHash(), signed,
                    other == null ? null : other.authVerdict(), other == null ? null : other.review(), other == null ? null : other.heldAt(),
                    requester, other == null ? null : other.submittedAt(), other == null ? null : other.claimedMessageId(),
                    other == null ? null : other.notice());
        }

        public LedgerEntry {
            Objects.requireNonNull(id, "id");
            Objects.requireNonNull(integrationId, "integrationId");
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(direction, "direction");
            Objects.requireNonNull(messageId, "messageId");
            Objects.requireNonNull(idempotencyKey, "idempotencyKey");
            Objects.requireNonNull(state, "state");
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(expiresAt, "expiresAt");
        }

        /** No recipient: rows reach log lines. */
        @Override
        public String toString() {
            return "LedgerEntry[id=" + id + ", kind=" + kind + ", " + direction + ", state=" + state + ", attempts=" + attempts + "]";
        }
    }

    /**
     * Writes {@code entry} unless a row with its idempotency key, or with its
     * {@code (integrationId, direction, messageId)}, already exists — atomically,
     * so of two pods inserting the same notification exactly one gets {@code true}.
     */
    boolean insertIfAbsent(LedgerEntry entry);

    Optional<LedgerEntry> findById(String id);

    Optional<LedgerEntry> findByIdempotencyKey(String idempotencyKey);

    /**
     * Claims up to {@code limit} {@link State#PENDING} rows of {@code kind} whose
     * {@code nextAttemptAt} is due — each kind has its own worker, so a sweeper
     * never holds a row it cannot send: each gets a new claim token, its
     * {@code nextAttemptAt} moves to {@code leaseUntil} and its attempt count goes
     * up by one. Each row is claimed by a conditional update, so two sweepers
     * running at once never claim the same row.
     *
     * @return the claimed rows, as they are after the claim
     */
    List<LedgerEntry> claimDue(Kind kind, Instant now, Instant leaseUntil, int limit);

    /**
     * Moves a claimed row to a terminal state, only if {@code claimToken} still
     * holds its claim.
     *
     * @return whether the row was changed
     */
    boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Instant now);

    /**
     * {@link #complete}, recording whether the message left S/MIME-signed (OUT
     * rows; v3 phase C2). Never the signature bytes.
     */
    boolean complete(String id, String claimToken, State terminal, String providerId, String lastError, Boolean signed, Instant now);

    /**
     * Called right before a claimed row is handed to the mail server: checks that
     * {@code claimToken} still holds the claim, moves its lease to
     * {@code leaseUntil} and stores {@code note} as {@code lastError}, in one
     * conditional update. The note says what is known should nothing be recorded
     * afterwards; every later {@link #complete}, {@link #reschedule} and
     * {@link #hold} replaces it.
     *
     * @return whether the claim still held the row; when not, nothing may be sent
     */
    boolean beginSend(String id, String claimToken, Instant leaseUntil, String note, Instant now);

    /**
     * Releases a claimed {@code PENDING} row to wait until {@code nextAttemptAt}
     * without spending an attempt: the claim's increment is given back. For mail
     * held for a reason a retry cannot fix by itself — an S/MIME certificate that
     * {@code sign: required} needs and that is missing or expired — so a held reply
     * does not run out of attempts and fail while its owner renews the certificate.
     *
     * @return whether the claim still held the row
     */
    boolean hold(String id, String claimToken, Instant nextAttemptAt, String reason, Instant now);

    /**
     * Releases a claimed row for another attempt at {@code nextAttemptAt}, only if
     * {@code claimToken} still holds its claim.
     *
     * @return whether the row was changed
     */
    boolean reschedule(String id, String claimToken, Instant nextAttemptAt, String lastError, Instant now);

    /**
     * How many {@code kind} rows to {@code recipient} were created at or after
     * {@code since} and not {@link State#SUPPRESSED} — the cluster-wide count a
     * per-recipient rate limit reads. Suppressed rows do not count, so a flood that
     * is being refused does not keep the window full for ever.
     */
    long countCreatedSince(String recipient, Kind kind, Instant since);

    /** Rows not yet terminal, store-wide (the pending gauge). */
    long countPending();

    /**
     * Removes rows — and reply recipients — whose retention ended at or before
     * {@code now}.
     */
    long deleteExpired(Instant now);

    /** The row of one message, by the inbound dedup key. */
    Optional<LedgerEntry> findByMessage(String integrationId, Direction direction, String messageId);

    /**
     * Up to {@code limit} inbound rows of {@code integrationId} whose
     * {@link LedgerEntry#claimedMessageId()} is {@code messageId}, newest first.
     */
    List<LedgerEntry> findByClaimedMessageId(String integrationId, String messageId, int limit);

    /**
     * The {@code lastError} of an accepted mail that EDDI was not asked into.
     */
    String REASON_NOT_ADDRESSED = "not_addressed";

    /**
     * Whether a mail that names {@code messageId} as its own was accepted: it ran,
     * or was left alone as {@link #REASON_NOT_ADDRESSED}. However many refused
     * mails name the same id.
     */
    boolean hasAcceptedMail(String integrationId, String messageId);

    /**
     * Keys an inbound row on {@code messageId}, once the mail is proven to carry it
     * itself. Only a {@link State#RECEIVED} row that nobody reviewed or approved is
     * changed, and only while no other row holds that Message-ID.
     *
     * @return whether the row was changed
     */
    boolean rekeyMessage(String id, String messageId, Instant now);

    /**
     * The most of {@link LedgerEntry#notice()} a store keeps (the PostgreSQL column
     * width).
     */
    int MAX_NOTICE = 128;

    /** Sets a row's {@link LedgerEntry#notice()}, whatever its state. */
    void setNotice(String id, String notice, Instant now);

    /**
     * Any outbound row, of any integration (the system mailer included), whose
     * Message-ID is {@code messageId} — how a mail referring to something EDDI sent
     * is recognised (loop guard).
     */
    Optional<LedgerEntry> findOutboundByMessageId(String messageId);

    /**
     * Moves a row from {@code from} to {@code to}, only if it is still in
     * {@code from} — the inbound claim. Sets {@code nextAttemptAt} and
     * {@code lastError} as given (null clears them), {@code conversationId} only
     * when not null, and adds one to {@code attempts} when {@code countAttempt}.
     * Entering {@link State#TURN_SUBMITTED} from another state sets
     * {@link LedgerEntry#submittedAt()} to {@code now}.
     *
     * @return whether the row was changed (false: someone else moved it first)
     */
    boolean transition(String id, State from, State to, String conversationId, Instant nextAttemptAt, String lastError, boolean countAttempt,
                       Instant now);

    /**
     * Up to {@code limit} rows of {@code kind} in {@code state} whose
     * {@code nextAttemptAt} is at or before {@code now}, oldest first — the
     * stranded-turn sweep reads {@link State#TURN_SUBMITTED} rows past their
     * deadline. Reading claims nothing; resolve each with {@link #transition}.
     */
    List<LedgerEntry> findDue(Kind kind, State state, Instant now, int limit);

    /**
     * Up to {@code limit} {@link Kind#TRIGGER} rows of {@code integrationId} in
     * {@link State#RECEIVED} that already name a conversation — or that a reviewer
     * released from review ({@link LedgerEntry#review()} {@code released:…}, with
     * or without a conversation; v3 §7.3) — and whose {@code nextAttemptAt} is at
     * or before {@code now}, oldest first — the mail one integration's poll must
     * find again by its Message-ID and submit once more. Scoped to the integration
     * in the store, so rows nobody polls any more (a deleted integration's, an
     * invalid one's) never take another integration's places; retention removes
     * them.
     */
    List<LedgerEntry> findDueResubmissions(String integrationId, Instant now, int limit);

    /** The first delay after a search for a mail that ended at a limit. */
    Duration MIN_SEARCH_DELAY = Duration.ofMinutes(2);

    /** The longest one. */
    Duration MAX_SEARCH_DELAY = Duration.ofHours(1);

    /**
     * When a row of {@link #findDueResubmissions} whose mail could not be searched
     * for to the end is due again: after twice the time it waited last, within the
     * two bounds. Its last change is when that wait began, so no count is stored.
     */
    static Instant nextSearch(LedgerEntry row, Instant now) {
        Duration waited = Duration.between(row.updatedAt(), row.nextAttemptAt()).multipliedBy(2);
        Duration delay = waited.compareTo(MIN_SEARCH_DELAY) < 0
                ? MIN_SEARCH_DELAY
                : waited.compareTo(MAX_SEARCH_DELAY) > 0 ? MAX_SEARCH_DELAY : waited;
        return now.plus(delay);
    }

    /**
     * Makes {@code row} due again at {@link #nextSearch}, so that rows after it get
     * their turn: only if it is still {@link State#RECEIVED} and due when it was
     * read. Neither an attempt nor an error is recorded.
     *
     * @return whether the row was changed
     */
    boolean postponeSearch(LedgerEntry row, Instant now);

    /**
     * The most of {@link LedgerEntry#review()} a store keeps (the PostgreSQL column
     * width).
     */
    int MAX_REVIEW = 128;

    /**
     * The most of {@link LedgerEntry#authVerdict()} a store keeps (the PostgreSQL
     * column width).
     */
    int MAX_AUTH_VERDICT = 32;

    /**
     * Moves a row from {@code from} to {@code to}, only if it is still in
     * {@code from}, and sets its {@link LedgerEntry#review()} — the held-mail
     * transitions (v3 §7): held, released, discarded, expired. Of two reviewers (or
     * a reviewer and the expiry sweep) exactly one wins. Sets {@code nextAttemptAt}
     * and {@code lastError} as given; {@link LedgerEntry#authVerdict()} and
     * {@link LedgerEntry#contentHash()} only when not null.
     *
     * @return whether the row was changed
     */
    default boolean transitionReview(String id, State from, State to, String review, String authVerdict, String contentHash,
                                     Instant nextAttemptAt, String lastError, Instant now) {
        return transitionReview(id, from, to, review, authVerdict, contentHash, nextAttemptAt, lastError, null, now);
    }

    /**
     * As the other {@code transitionReview}, also moving {@code expiresAt} to
     * {@code expiresAt} when that is later — a released row must outlive its run.
     * Moving to {@link State#HELD} sets {@link LedgerEntry#heldAt()} to
     * {@code now}.
     */
    boolean transitionReview(String id, State from, State to, String review, String authVerdict, String contentHash, Instant nextAttemptAt,
                             String lastError, Instant expiresAt, Instant now);

    /**
     * Up to {@code limit} {@link Kind#TRIGGER} rows of {@code integrationId} in
     * {@link State#HELD}, oldest first — the review queue.
     */
    List<LedgerEntry> findHeld(String integrationId, int limit);

    /**
     * How many {@link Kind#TRIGGER} rows of {@code integrationId} were held for
     * review at or after {@code since} ({@link LedgerEntry#heldAt()}, whatever was
     * decided since — a discard does not free a place).
     * <ul>
     * <li>{@code aligned} null: all of them;</li>
     * <li>{@code aligned} true: those held with an aligned pass from a sender of
     * {@code senderDomain} — so a forged From cannot use up a real domain's
     * share;</li>
     * <li>{@code aligned} false: those held without one, whatever their From claims
     * — one shared bucket ({@code senderDomain} is ignored).</li>
     * </ul>
     */
    long countHeldSince(String integrationId, String senderDomain, Boolean aligned, Instant since);

    /**
     * The most of {@link LedgerEntry#approvalState()} a store keeps (the PostgreSQL
     * column width).
     */
    int MAX_APPROVAL_STATE = 64;

    /**
     * Sets a row's {@link LedgerEntry#approvalState()} to {@code to}, only if it is
     * still {@code from} ({@code null}: none yet) — so the resume observer and the
     * stranded sweep, which both settle a held mail, settle it once. Sets
     * {@link LedgerEntry#contentHash()} too when {@code contentHash} is not null,
     * and leaves state, {@code lastError} and {@code nextAttemptAt} alone.
     *
     * @return whether the row was changed
     */
    boolean transitionApproval(String id, String from, String to, String contentHash, Instant now);

    /**
     * Up to {@code limit} {@link Kind#TRIGGER} rows whose
     * {@link LedgerEntry#approvalState()} is {@code approvalState} and whose
     * {@code nextAttemptAt} is unset or at or before {@code now}, oldest first —
     * the held mails the stranded sweep reconciles with their conversation.
     */
    List<LedgerEntry> findByApprovalState(String approvalState, Instant now, int limit);

    /**
     * How many {@link Kind#TRIGGER} rows of {@code integrationId} from
     * {@code sender} ({@code null}: from anyone) had their turn
     * ({@link State#TURN_SUBMITTED} or {@link State#DONE}) submitted at or after
     * {@code since} — the daily turn limits. A mail that waited overnight counts on
     * the day it runs. A row without {@link LedgerEntry#submittedAt()} counts by
     * {@code createdAt}.
     */
    long countInboundTurns(String integrationId, String sender, Instant since);

    /**
     * The first ({@code latest} false) or the latest ({@code latest} true) by
     * {@code createdAt} {@link Kind#TRIGGER} row, {@link Direction#IN}, of
     * {@code conversationId} that reached a turn ({@link State#TURN_SUBMITTED} or
     * {@link State#DONE}), of any integration — the mail that started a thread (its
     * sender may continue it) and the mail a reply answers (email plan §11). One
     * indexed lookup however many rows the conversation has.
     */
    Optional<LedgerEntry> findInboundTurn(String conversationId, boolean latest);

    /**
     * Whether a {@link Kind#REPLY} row of {@code conversationId} that reached
     * {@link State#SENT} went to {@code recipient} (normalised) — as its
     * {@code To}, or as a {@code Cc} the child store still holds for it. The test
     * of who may continue a thread ({@code anyAuthenticatedParticipant}, and every
     * participant under {@code replyAudience: thread}). A recipient of a reply that
     * was never sent, or a {@code Cc} an attempt dropped, does not count — nor does
     * a pause notice (a row whose {@code sourceRef} names the {@code pause} kind):
     * it says the turn waits, it does not carry what a continuation exposes. This
     * holds for {@link #countSentReplies}, {@link #countSentRepliesTo} and
     * {@link #answeredMailIdsSentTo} too.
     */
    boolean hasSentReply(String conversationId, String recipient);

    /**
     * How many {@link Kind#REPLY} rows of {@code conversationId} reached
     * {@link State#SENT}.
     */
    long countSentReplies(String conversationId);

    /**
     * How many of those went to {@code recipient} (normalised) — as their
     * {@code To}, or as a {@code Cc} the child store still holds. Equal to
     * {@link #countSentReplies} exactly when the address read every reply the
     * conversation sent: the test of who may continue a thread conversation under
     * {@code replyAudience: thread} (email v2 plan §9.4).
     */
    long countSentRepliesTo(String conversationId, String recipient);

    /**
     * The ids of the inbound mails of {@code conversationId} that ran a turn there
     * ({@link State#TURN_SUBMITTED} or {@link State#DONE}): every one of them is in
     * the history the agent reads, answered or not. A mail refused after it named
     * the conversation (an input too large, a restricted conversation) never ran,
     * so it is not here: no reply to it will ever exist to cover.
     */
    Set<String> turnMailIds(String conversationId);

    /**
     * The ids of the inbound mails of {@code conversationId} that a
     * {@link State#SENT} {@link Kind#REPLY} row went to {@code recipient}
     * (normalised) for — as its {@code To}, or as a {@code Cc} the child store
     * still holds. A mail answered by a pause notice and again by its resume reply
     * counts once, which is the point: the test of who may continue a thread
     * conversation is that every {@link #turnMailIds} entry is in this set — per
     * turn, not per reply row (email v2 plan §9.4).
     */
    Set<String> answeredMailIdsSentTo(String conversationId, String recipient);

    /**
     * The inbound mail id a reply row's {@code sourceRef}
     * ({@code <inbound row id>|<kind>|<discriminator>}) names.
     */
    static String inboundIdOf(String sourceRef) {
        if (sourceRef == null) {
            return "";
        }
        int bar = sourceRef.indexOf('|');
        return bar < 0 ? sourceRef : sourceRef.substring(0, bar);
    }

    /**
     * Records the recipients of a reply row. Idempotent per
     * {@code (rowId, address)}: a recipient written twice is kept once.
     */
    void addReplyRecipients(List<ReplyRecipient> recipients);

    /** The recipients of {@code rowId}, {@code To} first, then in written order. */
    List<ReplyRecipient> findReplyRecipients(String rowId);

    /**
     * Removes recipients of {@code rowId} — the {@code Cc}s an attempt no longer
     * sends to (suppressed, or narrowed by the settings), so they do not count as
     * participants.
     *
     * @return how many were removed
     */
    long removeReplyRecipients(String rowId, Collection<String> addresses);

    /**
     * Turns the {@code Cc} entry of {@code address} on {@code rowId} into a
     * {@link RecipientRole#BOUNCED} one: it stops counting as a participant and is
     * never copied again, yet stays findable by address.
     *
     * @return how many entries changed
     */
    long markReplyRecipientBounced(String rowId, String address);

    /**
     * The most of {@link ReplyRecipient#pendingBounce()} a store keeps (the
     * PostgreSQL column width).
     */
    int MAX_PENDING_BOUNCE = 16;

    /**
     * Notes on the entry of {@code address} on {@code rowId} that a report nothing
     * proves calls it undeliverable. One note per recipient: a second report leaves
     * the first one's status.
     *
     * @return whether this call noted it; false when it was noted before or the row
     *         has no such recipient
     */
    boolean notePendingBounce(String rowId, String address, String status);

    /**
     * Removes that note.
     *
     * @return whether there was one
     */
    boolean clearPendingBounce(String rowId, String address);

    /**
     * The recipients of {@code rowIds} that carry such a note, in written order.
     */
    List<ReplyRecipient> findPendingBounces(Collection<String> rowIds);

    /**
     * Every reply recipient entry of {@code address} (normalised), for GDPR export.
     */
    List<ReplyRecipient> findReplyRecipientsByAddress(String address);

    /**
     * Whether a {@link Kind#SENDOUT} row of {@code integrationId} to
     * {@code recipient} (normalised) reached {@link State#SENT} — whether an
     * internal address is new to send-out ({@code approveInternal: new}).
     */
    boolean hasSentOut(String integrationId, String recipient);

    /**
     * How many {@code kind} rows of {@code conversationId} were created at or after
     * {@code since} and not {@link State#SUPPRESSED} — the per-thread reply budget
     * ({@code maxRepliesPerThreadPerHour}), counted cluster-wide.
     */
    long countByConversationSince(String conversationId, Kind kind, Instant since);

    /**
     * How many {@code kind} rows of {@code integrationId} with {@code threadKey}
     * were created at or after {@code since} and not {@link State#SUPPRESSED} — the
     * per-thread reply budget ({@code maxRepliesPerThreadPerHour}) across every
     * conversation of one mail thread, counted cluster-wide. Rows without a thread
     * key never count.
     */
    long countByThreadSince(String integrationId, String threadKey, Kind kind, Instant since);

    /**
     * Rows addressed to {@code recipient} (normalised), or naming it as the
     * requester of a send-out, for GDPR export.
     */
    List<LedgerEntry> findByRecipient(String recipient);

    /**
     * The claim token {@link #deleteByRecipient} leaves on a send-out row it
     * stripped: if the send was still in flight, the sender records the outcome
     * under it, with no provider reply and no error text.
     */
    String ERASED_CLAIM = "erased";

    /**
     * The idempotency key of a stripped send-out row starts with this, followed by
     * the digest of its call, {@code :} and the row id.
     */
    String ERASED_SENDOUT_KEY = "sendout-erased:";

    /**
     * A send-out row's idempotency key. {@code callDigest} names the call and
     * {@code mailDigest} what it sends; only the first survives an erasure, so it
     * must not be derived from the recipient or the content.
     */
    static String sendOutKey(String callDigest, String mailDigest) {
        return "sendout:" + callDigest + ":" + mailDigest;
    }

    /**
     * The key {@link #deleteByRecipient} leaves on the stripped row {@code rowId}.
     */
    static String erasedSendOutKey(String idempotencyKey, String rowId) {
        String[] parts = idempotencyKey.split(":", -1);
        return ERASED_SENDOUT_KEY + (parts.length > 1 ? parts[1] : "") + ":" + rowId;
    }

    /**
     * Whether an erasure stripped a send-out row of {@code integrationId} for the
     * call {@code callDigest}: that call was handled and is not sent again.
     */
    boolean hasErasedSendOut(String integrationId, String callDigest);

    /**
     * The {@code sourceRef} of a send-out row: the agent and, when known, the
     * inbound mail's row and the run of that mail that sent. Ids only, so an
     * erasure keeps it. The agent stays first: readers of older rows stop at the
     * colon after it.
     */
    static String sendOutSource(String agentId, String mailRowId, String run) {
        return "sendout:" + agentId + (mailRowId == null || run == null ? "" : sendOutMail(mailRowId) + run);
    }

    /** The part of {@link #sendOutSource} that names the inbound mail. */
    static String sendOutMail(String mailRowId) {
        return ":" + mailRowId + ":";
    }

    /**
     * The runs of the inbound mail {@code mailRowId} other than {@code run} that
     * attempted a send-out to {@code recipient} (normalised). A mail is run again
     * when its node died before the turn was stored; the second run has new
     * tool-call ids, so {@link #sendOutKey} does not recognise what the first one
     * sent. A row whose recipient was erased counts for every recipient, and a
     * failed one counts too, because a connection can break after the server took
     * the mail. Only {@link State#SUPPRESSED} rows, which were never submitted, do
     * not. Rows an older release wrote name no run and are not found.
     */
    Set<String> sendOutRunsOtherThan(String integrationId, String mailRowId, String run, String recipient);

    /** The run a send-out row's {@code sourceRef} names. */
    static String sendOutRunOf(String sourceRef) {
        return sourceRef.substring(sourceRef.lastIndexOf(':') + 1);
    }

    /**
     * Notes on the {@link Kind#SENDOUT} row {@code id} that its outcome was never
     * recorded: still {@link State#PENDING}, with {@code note} and no next attempt,
     * so it is not due again. The claim stays, so a slow sender can still record
     * its outcome.
     *
     * @return whether this call did it; of several nodes only one gets true
     */
    boolean noteSendOutUnconfirmed(String id, String note, Instant now);

    /**
     * Removes rows addressed to {@code recipient} (normalised), with their reply
     * recipients, and every reply recipient entry of that address on other rows —
     * and rows naming it as the requester of a send-out — for GDPR erasure.
     * <p>
     * {@link Kind#SENDOUT} rows are stripped instead of removed: they carry the
     * daily cap and the at-most-once record of their call, and the mail of a
     * {@link State#PENDING} one may be on its way. Recipient, requester and
     * provider reply are cleared, the error cut to its category, the key replaced
     * by {@link #erasedSendOutKey} and the claim by {@link #ERASED_CLAIM}.
     * Retention removes them. The erasure does not wait for a send.
     *
     * @return rows removed plus rows stripped
     */
    long deleteByRecipient(String recipient);

    /**
     * The {@code lastError} of a signature marker row (one per DKIM signature that
     * ran, written by the replay guard): a dedup record, not a mail. The mail log
     * leaves these out unless asked, and the outcome counts never include them.
     */
    String MARKER_REASON = "signature_seen";

    /**
     * The {@code sourceRef} of a self-test slot row ({@link Kind#SELF_TEST}): one
     * of the hourly self-test limit's slots, claimed by a unique key. Bookkeeping,
     * not a mail — the mail log leaves these out like the signature markers (a real
     * self-test mail's row holds a token hash there and is listed).
     */
    String SELF_TEST_SLOT_SOURCE = "slot";

    /**
     * Whether {@code row} is bookkeeping rather than a mail: a signature marker or
     * a self-test slot. The mail log and the Message-ID lookup leave these out.
     */
    static boolean isBookkeeping(LedgerEntry row) {
        return row != null && (MARKER_REASON.equals(row.lastError())
                || row.kind() == Kind.SELF_TEST && SELF_TEST_SLOT_SOURCE.equals(row.sourceRef()));
    }

    /** The most rows one {@link #findByIntegration} page returns. */
    int MAX_PAGE = 200;

    /**
     * The category of a reason: {@code lastError} up to its first {@code :}
     * ({@code blocked:not_allowlisted} → {@code blocked}), or null without one.
     */
    static String reasonCategory(String lastError) {
        if (lastError == null || lastError.isBlank()) {
            return null;
        }
        int colon = lastError.indexOf(':');
        return colon < 0 ? lastError : lastError.substring(0, colon);
    }

    /**
     * The key {@link #countInboundByOutcome} counts a row under: the state in lower
     * case, and for a {@link State#REFUSED} row also the reason category
     * ({@code refused:blocked}, {@code refused:unknown} without a reason). A
     * {@link State#RECEIVED} row with a reason (deferred: a budget, a temporary
     * authentication result) is counted as {@code deferred:<category>}.
     */
    static String outcomeKey(State state, String lastError) {
        String category = reasonCategory(lastError);
        if (state == State.REFUSED) {
            return "refused:" + (category == null ? "unknown" : category);
        }
        if (state == State.RECEIVED && category != null) {
            return "deferred:" + category;
        }
        return state.name().toLowerCase(Locale.ROOT);
    }

    /**
     * A position in a {@link #findByIntegration} listing: the last row of the
     * previous page. Opaque to clients ({@link #encode()}).
     */
    record Cursor(Instant createdAt, String id) {

        public Cursor {
            Objects.requireNonNull(createdAt, "createdAt");
            Objects.requireNonNull(id, "id");
        }

        public static Cursor after(LedgerEntry row) {
            return new Cursor(row.createdAt(), row.id());
        }

        public String encode() {
            return Base64.getUrlEncoder().withoutPadding().encodeToString((createdAt + "|" + id).getBytes(StandardCharsets.UTF_8));
        }

        /**
         * @throws IllegalArgumentException
         *             when {@code value} is not a cursor this ledger issued
         */
        public static Cursor decode(String value) {
            try {
                String decoded = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
                int bar = decoded.indexOf('|');
                if (bar <= 0 || bar == decoded.length() - 1) {
                    throw new IllegalArgumentException("malformed cursor");
                }
                return new Cursor(Instant.parse(decoded.substring(0, bar)), decoded.substring(bar + 1));
            } catch (IllegalArgumentException | DateTimeParseException e) {
                throw new IllegalArgumentException("malformed cursor", e);
            }
        }
    }

    /**
     * A filter over one integration's rows. Every field but {@code limit} may be
     * null (no filter).
     *
     * @param direction
     *            in or out
     * @param kind
     *            what the rows are for
     * @param state
     *            their state
     * @param reasonCategory
     *            the {@link IEmailMessageLedger#reasonCategory reason category}
     *            equals it: {@code lastError} is the category itself or starts with
     *            it followed by {@code :}. Whole categories only, never a prefix of
     *            the text: the mail log shows a reason redacted, and a filter
     *            matching the stored text would let a caller find out, one
     *            character at a time, what the redaction hides. The category itself
     *            is shown unredacted in every row, so selecting by it reveals
     *            nothing the listing does not
     * @param since
     *            created at or after
     * @param until
     *            created before
     * @param limit
     *            rows per page, clamped to 1..{@link #MAX_PAGE}
     * @param after
     *            continue after this row
     * @param includeMarkers
     *            also list bookkeeping rows: signature markers
     *            ({@link #MARKER_REASON}) and self-test slots
     *            ({@link #SELF_TEST_SLOT_SOURCE})
     */
    record LedgerQuery(Direction direction, Kind kind, State state, String reasonCategory, Instant since, Instant until, int limit, Cursor after,
            boolean includeMarkers) {

        public LedgerQuery {
            limit = Math.max(1, Math.min(limit, MAX_PAGE));
            if (reasonCategory != null && reasonCategory.isBlank()) {
                reasonCategory = null;
            }
        }

        /** Every row, newest first, {@code limit} per page. */
        public static LedgerQuery all(int limit) {
            return new LedgerQuery(null, null, null, null, null, null, limit, null, false);
        }

        /**
         * Whether {@code lastError} is of {@code category}: the category itself, or the
         * category followed by {@code :} — {@link IEmailMessageLedger#reasonCategory}
         * read backwards, and what both stores evaluate.
         */
        public static boolean inCategory(String lastError, String category) {
            return lastError != null && (lastError.equals(category) || lastError.startsWith(category + ":"));
        }

        /**
         * Whether the row is in {@code category} by its reason, or by its
         * {@link LedgerEntry#notice()}: a reply that failed for its {@code To} can
         * still wait for a decision about a copy.
         */
        private static boolean inCategory(LedgerEntry row, String category) {
            return inCategory(row.lastError(), category) || category.equals(row.notice());
        }

        /** Whether {@code row} passes this filter (cursor and integration aside). */
        public boolean matches(LedgerEntry row) {
            return (direction == null || row.direction() == direction) && (kind == null || row.kind() == kind)
                    && (state == null || row.state() == state)
                    && (reasonCategory == null || inCategory(row, reasonCategory))
                    && (since == null || !row.createdAt().isBefore(since)) && (until == null || row.createdAt().isBefore(until))
                    && (includeMarkers || !isBookkeeping(row));
        }
    }

    /**
     * One page of a listing.
     *
     * @param rows
     *            newest first
     * @param nextCursor
     *            {@link Cursor#encode()} of the last row when more may follow, else
     *            null
     */
    record LedgerPage(List<LedgerEntry> rows, String nextCursor) {

        /**
         * The page from up to {@code limit + 1} rows read in order: the extra row only
         * says that there is more.
         */
        public static LedgerPage of(List<LedgerEntry> readAhead, int limit) {
            if (readAhead.size() <= limit) {
                return new LedgerPage(List.copyOf(readAhead), null);
            }
            List<LedgerEntry> page = List.copyOf(readAhead.subList(0, limit));
            return new LedgerPage(page, Cursor.after(page.get(limit - 1)).encode());
        }
    }

    /**
     * Rows of one integration, newest first — keyset-paginated on
     * {@code (createdAt desc, id desc)}, so equal timestamps neither repeat nor
     * skip a row across pages. The mail log of the Manager and of {@code GET
     * /channelstore/channels/{id}/email-log}.
     */
    LedgerPage findByIntegration(String integrationId, LedgerQuery query);

    /**
     * How many {@link Kind#TRIGGER} rows of one integration were created in
     * {@code [since, until)}, by {@link #outcomeKey} — the owner digest. Signature
     * markers are not counted.
     */
    Map<String, Long> countInboundByOutcome(String integrationId, Instant since, Instant until);
}
