/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mail;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.time.Duration;
import java.util.List;

/**
 * A message the {@link SystemMailer} could not hand to the relay.
 * <p>
 * The message names the category and the relay's own words, never a recipient
 * address or the body. {@link #isPermanent()} is true only when the relay
 * refused the message or recipient with a 5xx reply — retrying cannot change
 * that answer; everything else (connect, TLS, authentication, a 4xx) may be
 * transient and is retried by the caller.
 */
public class MailSendException extends Exception {

    /** Why the send failed — a bounded category, fit for a metric tag or a log. */
    public enum Category {
        /** The mailer is not configured or its configuration is unusable. */
        NOT_CONFIGURED,
        /** The relay host was refused by the socket policy or does not resolve. */
        SOCKET_POLICY,
        /** No TCP connection, or it broke. */
        CONNECT,
        /** TLS or STARTTLS failed, including a relay that does not offer STARTTLS. */
        TLS,
        /** The credential could not be resolved, or the relay rejected it. */
        AUTHENTICATION,
        /** The relay refused the sender, a recipient or the message. */
        REJECTED,
        /**
         * The message could not be S/MIME-signed, or signing is required
         * ({@code emailControl.smime.sign: required}) and no usable certificate is
         * available. Never sent unsigned instead; the row waits.
         */
        SIGNING,
        /** Anything else. */
        OTHER
    }

    private final Category category;
    private final boolean permanent;
    private final List<String> rejectedRecipients;
    private Duration retryAfter;
    private Boolean submitting;

    public MailSendException(Category category, boolean permanent, String message, Throwable cause) {
        this(category, permanent, message, cause, List.of());
    }

    /**
     * @param rejectedRecipients
     *            the envelope recipients the relay refused (lower-cased), when it
     *            named them; empty otherwise
     */
    public MailSendException(Category category, boolean permanent, String message, Throwable cause, List<String> rejectedRecipients) {
        super(message, cause);
        this.category = category;
        this.permanent = permanent;
        this.rejectedRecipients = rejectedRecipients == null ? List.of() : List.copyOf(rejectedRecipients);
    }

    /**
     * The envelope recipients the relay refused ({@code RCPT TO} answered 5xx),
     * lower-cased; empty when it refused the message as a whole or named nobody.
     */
    public List<String> getRejectedRecipients() {
        return rejectedRecipients;
    }

    public Category getCategory() {
        return category;
    }

    /** This failure, with how long the provider asked to wait before a retry. */
    public MailSendException withRetryAfter(Duration wait) {
        this.retryAfter = wait;
        return this;
    }

    /** How long the provider asked to wait before a retry, or null. */
    public Duration getRetryAfter() {
        return retryAfter;
    }

    /**
     * This failure, with whether the message was being handed over when it
     * happened. False for a failure while connecting or logging in, where nothing
     * was sent whatever the category says.
     */
    public MailSendException whileSubmitting(boolean handingOver) {
        this.submitting = handingOver;
        return this;
    }

    /**
     * Whether the message may have been delivered although the send failed: the
     * connection broke or timed out, or the provider failed, after the message
     * could have reached it. False when no connection was made, and for every
     * refusal.
     */
    public boolean mayHaveBeenDelivered() {
        if (permanent || retryAfter != null) {
            return false;
        }
        if (submitting != null) {
            // The sender knows how far it got. TLS too: the session can break after DATA.
            return submitting && (category == Category.CONNECT || category == Category.OTHER || category == Category.TLS);
        }
        if (category != Category.CONNECT && category != Category.OTHER) {
            return false;
        }
        Throwable cause = getCause();
        for (int depth = 0; cause != null && depth < 10; depth++, cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException
                    || cause instanceof HttpConnectTimeoutException) {
                return false;
            }
        }
        return true;
    }

    /** Whether retrying the same message to the same relay cannot succeed. */
    public boolean isPermanent() {
        return permanent;
    }
}
