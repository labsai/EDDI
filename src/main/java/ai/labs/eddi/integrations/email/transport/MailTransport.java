/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

import ai.labs.eddi.configs.channels.model.EmailChannelSettings;
import ai.labs.eddi.configs.channels.model.EmailControl;
import ai.labs.eddi.engine.mail.MailSendException;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * A mailbox transport (email plan §6): fetch raw bytes, mark done, and — for a
 * conversation-mode integration only — send raw bytes. The one input format is
 * the raw RFC 5322 message; parsing, sender authentication and every guard are
 * transport-independent. IMAP in + SMTP out ({@link ImapMailTransport}) and
 * Microsoft Graph ({@link GraphMailTransport}) implement it; where a poll
 * stands is an opaque {@link MailboxCursor}, so an API transport (Gmail
 * history, Graph delta) fits without a poller change.
 */
public interface MailTransport {

    /** The {@code transport} value this implementation serves. */
    String id();

    /**
     * Connects, authenticates and opens the configured folder for writing.
     *
     * @throws MailboxException
     *             on every failure, categorised
     */
    MailboxSession open(String integrationId, EmailChannelSettings settings) throws MailboxException;

    /**
     * One open mailbox. Not thread-safe; closed by the poll that opened it.
     * <p>
     * Everything the poller needs to know about where it stands is a
     * {@link MailboxCursor} it cannot read: IMAP keeps {@code UIDVALIDITY} and a
     * UID in it ({@link UidFolderSession}), an API transport a history id or a
     * delta link. A new transport is one implementation of this interface; the
     * poller does not change.
     */
    interface MailboxSession extends AutoCloseable {

        /**
         * The cursor of a first poll: after everything already in the folder, so
         * connecting an integration to a full mailbox does not process old mail.
         */
        MailboxCursor startCursor() throws MailboxException;

        /**
         * Envelope data of up to {@code max} messages after {@code cursor}, in the
         * order their cursors advance. No body is fetched.
         * <p>
         * A cursor this session cannot continue from — the folder was rebuilt (IMAP
         * {@code UIDVALIDITY} changed), the history expired, or another transport wrote
         * it — is not an error: the batch comes back with {@link Batch#cursorReset()}
         * set, starting over from a cursor the transport chooses, and the message
         * ledger deduplicates what was seen before.
         */
        Batch messagesAfter(MailboxCursor cursor, int max) throws MailboxException;

        /**
         * Marks a message processed as {@code settings.processedAction()} says
         * ({@code flag}, {@code move:<folder>} or {@code label:<name>}, each as far as
         * the transport supports it — the save-time validation refuses what it cannot
         * do). IMAP: the {@value #PROCESSED_KEYWORD} keyword where the server allows
         * keywords, and a move for {@code move:}. Never deletes. Called only after the
         * ledger row is written.
         *
         * @return what was done, for logs and tests
         */
        MarkResult markProcessed(MailboxMessage message, EmailChannelSettings settings) throws MailboxException;

        /**
         * Marks a message held for review (email channel v3 plan §7.2): as
         * {@link #markProcessed}, except that with {@code move:<folder>} it moves to
         * the Held folder ({@link EmailChannelSettings#heldFolder()}) instead. The
         * cursor advances past it either way; a release finds it again by its
         * Message-ID ({@link #findByMessageId}, which searches the Held folder too).
         */
        default MarkResult markHeld(MailboxMessage message, EmailChannelSettings settings) throws MailboxException {
            return markProcessed(message, settings);
        }

        /**
         * Finds a message by its Message-ID in the polled folder or, when processed
         * mail is moved, in that folder or the Held folder, and fetches it (at most
         * {@code maxBytes}). How a mail whose turn never ran is submitted again: it was
         * marked or moved already, so the cursor does not list it any more. Empty when
         * it is in neither folder.
         */
        default Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings settings, long maxBytes) throws MailboxException {
            return Optional.empty();
        }

        /**
         * As {@link #findByMessageId(String, EmailChannelSettings, long)}, choosing
         * among several messages that carry the id: the one whose raw bytes hash to
         * {@code expectedSha256} (the mail an approver let through, see
         * {@code EmailApprovalNotes}), else the one at {@code preferredSourceRef}
         * (where it was first seen), else the first. A Message-ID is not a secret, so a
         * second mail can carry it; only the hash says which one was approved. Both
         * preferences may be null.
         */
        default Optional<FoundMessage> findByMessageId(String messageId, EmailChannelSettings settings, long maxBytes, String preferredSourceRef,
                                                       String expectedSha256)
                throws MailboxException {
            return findByMessageId(messageId, settings, maxBytes);
        }

        @Override
        void close();
    }

    /**
     * Submits one rendered reply to exactly one recipient, with the mailbox address
     * as envelope sender (bounces come back to the polled mailbox). Implementations
     * refuse an integration that is not in conversation mode: trigger mode never
     * sends.
     *
     * @return what the relay answered on acceptance
     * @throws MailSendException
     *             when it was not accepted — permanent only for a refusal that a
     *             retry cannot change
     */
    default String send(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, "Transport " + id() + " cannot send mail.", null);
    }

    /**
     * Submits one rendered reply to every address of {@code envelopeRecipients} —
     * its {@code To} first, then the {@code Cc} recipients a thread audience
     * allowed (email v2 plan §9.5) — in one submission. A transport that only knows
     * {@link #send(String, EmailChannelSettings, byte[], String)} takes a single
     * recipient and refuses more, rather than silently dropping them.
     */
    default String send(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients) throws MailSendException {
        if (envelopeRecipients == null || envelopeRecipients.isEmpty()) {
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, "A reply needs a recipient.", null);
        }
        if (envelopeRecipients.size() > 1) {
            throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, "Transport " + id() + " sends to one recipient only.",
                    null);
        }
        return send(integrationId, settings, mime, envelopeRecipients.get(0));
    }

    /**
     * What a submission produced: the relay's answer, and whether the message left
     * S/MIME-signed ({@code emailControl.smime}).
     */
    record Sent(String providerResponse, boolean signed) {
    }

    /**
     * {@link #send}, reporting whether the message was signed. A transport that
     * signs overrides this. The default cannot sign: it sends what it is given,
     * unsigned — except under {@code emailControl.smime.sign: required}, where it
     * sends nothing and fails with a {@code SIGNING} error (not permanent, so the
     * reply is held, exactly as when the certificate is missing).
     */
    default Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, String recipient) throws MailSendException {
        if (settings != null && settings.smimeSign() == EmailControl.SignMode.REQUIRED) {
            throw new MailSendException(MailSendException.Category.SIGNING, false,
                    "smime_unavailable: transport " + id() + " cannot S/MIME-sign, and emailControl.smime.sign is required.", null);
        }
        return new Sent(send(integrationId, settings, mime, recipient), false);
    }

    /**
     * {@link #send(String, EmailChannelSettings, byte[], List)}, reporting whether
     * the message was signed. A transport that signs overrides this; the default is
     * {@link #sendMail(String, EmailChannelSettings, byte[], String)}'s rule: it
     * cannot sign, so under {@code emailControl.smime.sign: required} it sends
     * nothing.
     */
    default Sent sendMail(String integrationId, EmailChannelSettings settings, byte[] mime, List<String> envelopeRecipients)
            throws MailSendException {
        if (settings != null && settings.smimeSign() == EmailControl.SignMode.REQUIRED) {
            throw new MailSendException(MailSendException.Category.SIGNING, false,
                    "smime_unavailable: transport " + id() + " cannot S/MIME-sign, and emailControl.smime.sign is required.", null);
        }
        return new Sent(send(integrationId, settings, mime, envelopeRecipients), false);
    }

    /**
     * Submits the sending-health self-test (email channel v3 plan §6.5): one
     * message from the mailbox to its own address, through its SMTP relay, signed
     * as {@code emailControl.smime} says. Unlike {@link #send} it is allowed in
     * trigger mode, which never replies but may test its relay.
     */
    default Sent sendSelfTest(String integrationId, EmailChannelSettings settings, byte[] mime) throws MailSendException {
        throw new MailSendException(MailSendException.Category.NOT_CONFIGURED, true, "Transport " + id() + " cannot send mail.", null);
    }

    /** The keyword a processed message gets. */
    String PROCESSED_KEYWORD = "$EddiProcessed";

    /**
     * A message found again by its Message-ID, already fetched.
     *
     * @param raw
     *            the raw message
     * @param internalDate
     *            when the server received it, or null
     * @param sourceRef
     *            where it was found
     */
    record FoundMessage(byte[] raw, Instant internalDate, String sourceRef) {
        @Override
        public String toString() {
            return "FoundMessage[" + raw.length + " bytes, " + sourceRef + "]";
        }

        /** SHA-256 (hex) of {@link #raw()}. */
        public String sha256() {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is not available", e);
            }
        }

        /**
         * Of the messages found under one Message-ID: the one hashing to
         * {@code expectedSha256}, else the one at {@code preferredSourceRef}, else the
         * first; empty for none.
         */
        public static Optional<FoundMessage> choose(List<FoundMessage> candidates, String preferredSourceRef, String expectedSha256) {
            if (candidates == null || candidates.isEmpty()) {
                return Optional.empty();
            }
            if (expectedSha256 != null) {
                for (FoundMessage candidate : candidates) {
                    if (expectedSha256.equalsIgnoreCase(candidate.sha256())) {
                        return Optional.of(candidate);
                    }
                }
            }
            if (preferredSourceRef != null) {
                for (FoundMessage candidate : candidates) {
                    if (preferredSourceRef.equals(candidate.sourceRef())) {
                        return Optional.of(candidate);
                    }
                }
            }
            return Optional.of(candidates.get(0));
        }
    }

    /**
     * One listing of {@link MailboxSession#messagesAfter(MailboxCursor, int)}.
     *
     * @param entries
     *            the messages, each with the cursor that settles it and everything
     *            before it
     * @param start
     *            the cursor to keep when nothing is settled: the one asked for, or
     *            after a reset the cursor the rescan starts from
     * @param end
     *            the cursor once every entry is settled; for a transport whose
     *            position moves without messages (an API history), past what was
     *            listed
     * @param cursorReset
     *            the cursor asked for could not be continued from, and the entries
     *            are a rescan
     */
    record Batch(List<Entry> entries, MailboxCursor start, MailboxCursor end, boolean cursorReset) {
        public Batch {
            entries = List.copyOf(entries);
            if (start == null || end == null) {
                throw new IllegalArgumentException("A batch needs a start and an end cursor.");
            }
        }
    }

    /**
     * A listed message and the cursor that is settled once it and every entry
     * before it are.
     */
    record Entry(MailboxMessage message, MailboxCursor settles) {
    }

    /** What {@link MailboxSession#markProcessed} did. */
    enum MarkResult {
        FLAGGED, MOVED, FLAGGED_NOT_MOVED, NOTHING
    }

    /** One message as the envelope describes it; the body is fetched on demand. */
    interface MailboxMessage {
        /**
         * The message's UID where the transport has numeric ids (IMAP), else -1. For
         * logs and the UID-based sessions only; the poller goes by
         * {@link Entry#settles()}.
         */
        default long uid() {
            return -1;
        }

        /** The raw Message-ID header value from the envelope, or null. */
        String envelopeMessageId();

        /** {@code RFC822.SIZE}, or -1 when the server did not say. */
        long size();

        /** {@code INTERNALDATE}: when the server received it. */
        Instant internalDate();

        /** Whether it already carries {@link MailTransport#PROCESSED_KEYWORD}. */
        boolean alreadyProcessed();

        /**
         * Where the message was found, for the ledger's sourceRef:
         * {@code <transport>:...}, e.g. IMAP's
         * {@code imap:<folder>:<uidvalidity>:<uid>}.
         */
        String sourceRef();

        /**
         * The ledger row this message was fetched for, when a row was looked up first
         * and its mail then searched for (a resubmission); null for a listed message.
         */
        default String ledgerRowId() {
            return null;
        }

        /**
         * The raw message ({@code BODY.PEEK[]}, so the {@code \Seen} flag is not set).
         *
         * @throws MailboxException
         *             also when the message turns out larger than {@code maxBytes}
         */
        byte[] fetchRaw(long maxBytes) throws MailboxException;
    }
}
