/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.transport;

/**
 * A mailbox could not be read. The message names the host and the cause, never
 * a credential or a resolved address; the category is fit for a metric tag.
 */
public class MailboxException extends Exception {

    /** Why — a bounded set. */
    public enum Category {
        /** The socket policy refused the host or port. */
        POLICY,
        /** The connection's credential could not be resolved. */
        CREDENTIAL,
        /**
         * The mailbox has no usable grant on its {@code MAILBOX}-bound connection —
         * never linked, unlinked, or rejected by the provider. An administrator must
         * link it (again); nothing a retry does fixes it.
         */
        NOT_CONNECTED,
        /** The server refused the login. */
        AUTHENTICATION,
        /** Connecting, TLS or the protocol exchange failed. */
        CONNECTION,
        /** The folder does not exist or cannot be opened for writing. */
        FOLDER,
        /** A single message could not be fetched. */
        FETCH,
        /** A message turned out larger than the limit while it was fetched. */
        TOO_LARGE,
        /**
         * A Message-ID search stopped at its fetch budget before it saw the copy asked
         * for: neither found nor absent, so a caller retries rather than refuses.
         */
        INCOMPLETE,
        /**
         * The message was listed but no longer exists when it was fetched (deleted in
         * between). Retrying cannot succeed, so it is settled, not left for the next
         * poll.
         */
        GONE
    }

    private final Category category;

    public MailboxException(Category category, String message, Throwable cause) {
        super(message, cause);
        this.category = category;
    }

    public Category getCategory() {
        return category;
    }
}
