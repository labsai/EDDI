/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.httpclient.outbound;

/**
 * A target the SSRF policy refuses — the initial URL or a redirect hop. Nothing
 * was sent to it.
 * <p>
 * An {@link IllegalArgumentException}, with the validator's message unchanged,
 * because that is what {@code UrlValidationUtils} has always thrown and every
 * existing caller catches.
 */
public class OutboundBlockedException extends IllegalArgumentException {

    private final boolean afterDispatch;

    public OutboundBlockedException(String message, Throwable cause) {
        this(message, cause, false);
    }

    public OutboundBlockedException(String message, Throwable cause, boolean afterDispatch) {
        super(message, cause);
        this.afterDispatch = afterDispatch;
    }

    public OutboundBlockedException(String message) {
        this(message, false);
    }

    public OutboundBlockedException(String message, boolean afterDispatch) {
        super(message);
        this.afterDispatch = afterDispatch;
    }

    /**
     * True when the refusal came after the request may have been sent, so a caller
     * accounting for "was anything sent" must count it as sent.
     */
    public boolean afterDispatch() {
        return afterDispatch;
    }
}
