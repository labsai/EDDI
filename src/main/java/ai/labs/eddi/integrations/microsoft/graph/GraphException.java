/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.microsoft.graph;

import java.time.Duration;

/**
 * A Microsoft Graph call that did not succeed, typed so a caller can react to
 * the kind (back off on {@link Kind#THROTTLED}, start over on
 * {@link Kind#CURSOR_INVALID}, name the missing permission on
 * {@link Kind#FORBIDDEN}) instead of parsing a message. The message names the
 * operation, the status and Graph's own error code, never a token and never the
 * query of a link (a delta or skip token).
 */
public class GraphException extends Exception {

    /** What went wrong — a bounded set, fit for a metric tag. */
    public enum Kind {
        /** The connection's credential could not be resolved. */
        CREDENTIAL,
        /**
         * The target is not the configured Graph host and path, or the outbound policy
         * refused it. Nothing was sent.
         */
        POLICY,
        /** 401: the token was refused. */
        UNAUTHORIZED,
        /**
         * 403: the app lacks the permission (or the Exchange RBAC scope) for this
         * resource.
         */
        FORBIDDEN,
        /** 404: the user, mailbox, folder or item does not exist. */
        NOT_FOUND,
        /**
         * 410, or a {@code resyncRequired} / {@code syncStateNotFound} error: the delta
         * or skip token cannot be continued from.
         */
        CURSOR_INVALID,
        /**
         * 429 or 503 after the retry budget, or the per-key concurrency limit was not
         * available in time.
         */
        THROTTLED,
        /** The response body was larger than the caller's cap. */
        TOO_LARGE,
        /** Any other 4xx. */
        BAD_REQUEST,
        /** Any other 5xx. */
        SERVER,
        /**
         * Connecting or reading failed, or the call timed out; the request may have
         * reached Graph.
         */
        TRANSPORT
    }

    private final Kind kind;
    private final int status;
    private final String graphCode;
    private final Duration retryAfter;

    public GraphException(Kind kind, int status, String graphCode, Duration retryAfter, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.status = status;
        this.graphCode = graphCode;
        this.retryAfter = retryAfter;
    }

    public GraphException(Kind kind, String message, Throwable cause) {
        this(kind, -1, null, null, message, cause);
    }

    public Kind kind() {
        return kind;
    }

    /** The HTTP status, or -1 when there was no response. */
    public int status() {
        return status;
    }

    /** Graph's {@code error.code}, or null. */
    public String graphCode() {
        return graphCode;
    }

    /** What Graph asked to wait ({@code Retry-After}), or null. */
    public Duration retryAfter() {
        return retryAfter;
    }

    /** Whether repeating the same request later can succeed. */
    public boolean transientFailure() {
        return kind == Kind.THROTTLED || kind == Kind.SERVER || kind == Kind.TRANSPORT;
    }
}
