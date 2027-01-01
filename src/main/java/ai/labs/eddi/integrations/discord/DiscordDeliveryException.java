/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

/**
 * A Discord call that did not happen or did not complete: a network failure, a
 * 5xx, a rate limit longer than the adapter waits, an open circuit breaker, or
 * a credential that could not be resolved. A 4xx answer is not an exception —
 * {@link DiscordRestTransport} returns it, so the caller can fall back.
 *
 * @since 6.7.0
 */
public class DiscordDeliveryException extends RuntimeException {

    private final boolean circuitOpen;
    private final boolean notApplied;

    public DiscordDeliveryException(String message) {
        this(message, false, false, null);
    }

    public DiscordDeliveryException(String message, Throwable cause) {
        this(message, false, false, cause);
    }

    private DiscordDeliveryException(String message, boolean circuitOpen, boolean notApplied, Throwable cause) {
        super(message, cause);
        this.circuitOpen = circuitOpen;
        this.notApplied = notApplied;
    }

    /**
     * A call Discord definitely did not apply: refused by a rate limit (a 429 or an
     * exhausted bucket), or never sent. Unlike a network failure or a 5xx, the
     * message it carried does not exist, so it is safe to post elsewhere.
     */
    public static DiscordDeliveryException notApplied(String message) {
        return new DiscordDeliveryException(message, false, true, null);
    }

    /**
     * Whether Discord definitely did not apply the call (see {@link #notApplied}).
     */
    public boolean isNotApplied() {
        return notApplied;
    }

    /** Refused because the integration's circuit breaker is open. */
    public static DiscordDeliveryException circuitOpen(String integrationName) {
        return new DiscordDeliveryException("Discord calls for integration '" + integrationName + "' are paused after repeated "
                + "401/403 answers; check the bot token and the bot's permissions.", true, true, null);
    }

    public boolean isCircuitOpen() {
        return circuitOpen;
    }
}
