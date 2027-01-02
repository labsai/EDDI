/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;

/**
 * {@link UrlValidationUtils#validateUrl} refused a host after looking it up: it
 * does not resolve, or it resolves to a private/internal address.
 * <p>
 * The message says which, for the log and for an operator. Somebody who only
 * chats with an agent must not be told: the difference reveals which internal
 * names exist. Code that hands a failure to the model or the user takes its
 * text from {@link #reasonForCaller(Throwable)}.
 */
public class UnreachableTargetException extends IllegalArgumentException {

    /** The one answer for both cases. */
    public static final String CALLER_MESSAGE = "URL is not allowed: its host does not resolve to a public address";

    private static final int MAX_CAUSE_DEPTH = 8;

    public UnreachableTargetException(String message) {
        super(message);
    }

    /**
     * {@code failure}'s message, or {@link #CALLER_MESSAGE} when the failure (or a
     * cause, as for a redirect hop) is about what a host resolved to. That includes
     * a refusal after the connection was made, whose message names the address it
     * reached.
     */
    public static String reasonForCaller(Throwable failure) {
        return isAboutTheTarget(failure) ? CALLER_MESSAGE : failure.getMessage();
    }

    /**
     * What a log line may say about a URL somebody sent: the message of a refused
     * target, which names only its host, otherwise the exception's type. Other
     * messages can quote the whole URL — {@code URISyntaxException} does — and with
     * it a signature in the query.
     */
    public static String reasonForLog(Throwable failure) {
        return isAboutTheTarget(failure) || failure instanceof OutboundBlockedException
                ? failure.getMessage()
                : failure.getClass().getSimpleName();
    }

    /** Whether the failure, or a cause, is about what a host resolved to. */
    public static boolean isAboutTheTarget(Throwable failure) {
        Throwable current = failure;
        for (int depth = 0; current != null && depth < MAX_CAUSE_DEPTH; depth++) {
            if (current instanceof UnreachableTargetException
                    || current instanceof OutboundBlockedException blocked && blocked.afterDispatch()) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }
}
