/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.microsoft.graph;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Who a Graph call runs as and how it is accounted for.
 * <p>
 * <b>Credential.</b> The EDDI connection named by {@code connection} supplies
 * the token; {@link GraphClient} never handles a secret itself. Three ways an
 * Entra app gets a Graph token, all of them connection configuration:
 * <ul>
 * <li>{@code OAUTH2_CLIENT_CREDENTIALS} with a client secret,</li>
 * <li>{@code OAUTH2_CLIENT_CREDENTIALS} with
 * {@code clientAuthMethod: private_key_jwt} (a certificate, the recommended
 * one),</li>
 * <li>{@code OAUTH2_AUTHORIZATION_CODE} bound {@code PER_USER}, a delegated
 * token of the verified user of the turn ({@link #perUser}).</li>
 * </ul>
 * A service call ({@link #service}) accepts only the first two, re-checked on
 * every call, so a connection edited to {@code PER_USER} can never hand one
 * user's token to a background job.
 *
 * @param connection
 *            the connection name, without {@code ${connection:...}}
 * @param principal
 *            for a per-user call, the conversation's user id (a cross-check of
 *            the principal bound to the turn); null for a service call
 * @param agentId
 *            for a per-user call, the agent whose turn it is: the connection's
 *            secrets are resolved for that agent, so its vault grant
 *            ({@code allowedAgents}) must name it; null for a service call (a
 *            per-user call without one resolves only secrets open to every
 *            agent)
 * @param perUser
 *            whether this is a delegated call
 * @param concurrencyKey
 *            calls sharing a key share one concurrency limit (a mailbox: Graph
 *            allows 4 concurrent requests per app per mailbox); null for none
 * @param operation
 *            a short, bounded name for metrics and messages (e.g.
 *            {@code mail.delta})
 * @param headers
 *            extra request headers (e.g. {@code Prefer})
 */
public record GraphCall(String connection, String principal, String agentId, boolean perUser, String concurrencyKey, String operation,
        Map<String, String> headers) {

    public GraphCall {
        Objects.requireNonNull(connection, "connection");
        Objects.requireNonNull(operation, "operation");
        headers = headers == null ? Map.of() : Map.copyOf(headers);
        if (perUser && (principal == null || principal.isBlank())) {
            throw new IllegalArgumentException("A per-user Graph call needs the principal it runs as.");
        }
    }

    /**
     * An app-only call (client credentials, secret or certificate).
     */
    public static GraphCall service(String connection, String concurrencyKey, String operation) {
        return new GraphCall(connection, null, null, false, concurrencyKey, operation, Map.of());
    }

    /** A delegated call as the verified user of the current turn. */
    public static GraphCall perUser(String connection, String principal, String agentId, String concurrencyKey, String operation) {
        return new GraphCall(connection, principal, agentId, true, concurrencyKey, operation, Map.of());
    }

    /** The same call with another operation name. */
    public GraphCall withOperation(String newOperation) {
        return new GraphCall(connection, principal, agentId, perUser, concurrencyKey, newOperation, headers);
    }

    /** The same call with one more header ({@code name} replaced if present). */
    public GraphCall withHeader(String name, String value) {
        Map<String, String> next = new LinkedHashMap<>(headers);
        next.put(name, value);
        return new GraphCall(connection, principal, agentId, perUser, concurrencyKey, operation, next);
    }

    /** The connection reference the resolver takes. */
    String reference() {
        return "${connection:" + connection + "}";
    }

    @Override
    public String toString() {
        return "GraphCall[" + operation + ", connection=" + connection + (perUser ? ", perUser" : "") + "]";
    }
}
