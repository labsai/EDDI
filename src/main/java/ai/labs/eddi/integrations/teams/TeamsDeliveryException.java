/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

/**
 * A message could not be delivered to Teams. The message never contains a
 * credential.
 *
 * @since 6.7.0
 */
public class TeamsDeliveryException extends RuntimeException {

    private final boolean outcomeUnknown;

    public TeamsDeliveryException(String message) {
        super(message);
        this.outcomeUnknown = false;
    }

    public TeamsDeliveryException(String message, Throwable cause) {
        this(message, cause, false);
    }

    /**
     * @param outcomeUnknown
     *            whether Teams may have posted the message although the send failed
     */
    TeamsDeliveryException(String message, Throwable cause, boolean outcomeUnknown) {
        super(message, cause);
        this.outcomeUnknown = outcomeUnknown;
    }

    /**
     * Whether Teams may have posted the message although the send failed: the
     * connection was lost after the request may have left.
     */
    public boolean isOutcomeUnknown() {
        return outcomeUnknown;
    }
}
