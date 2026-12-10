/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets;

import ai.labs.eddi.engine.lifecycle.exceptions.AgentConfigurationRefusal;
import ai.labs.eddi.secrets.model.ReferenceScanner;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Enforces a secret's {@code allowedHosts} where a {@code ${vault:…}} reference
 * is resolved for an outbound destination.
 * <p>
 * The agent grant ({@code allowedAgents}) says <em>which agent</em> may use a
 * key and is checked when the agent is deployed. It says nothing about
 * <em>where</em> the key goes: an editor who may change an agent's LLM
 * configuration can point {@code baseUrl} at a host of their own and keep
 * {@code apiKey: ${vault:openai-key}}, and the deploy-time check passes because
 * the agent is granted the key. The destination is only known at the moment the
 * reference is resolved — the API call's target URL, the model's base URL — so
 * that is where this check runs, by the two callers that resolve for an
 * outbound request: {@code ApiCallExecutor} and {@code ChatModelRegistry}.
 * <p>
 * <b>Matching.</b> An entry is an exact {@code host} or {@code host:port},
 * compared case-insensitively. {@code host} alone matches that host on any
 * port; {@code host:port} matches only that port, where the destination's port
 * is the one in its URL or, absent that, the scheme default (443 for https, 80
 * for http). No wildcards, no suffix matching: {@code example.com} does not
 * admit {@code api.example.com}, and nothing admits
 * {@code example.com.attacker.net}. A secret without a list may go anywhere,
 * which is what every secret stored before the list existed does.
 * <p>
 * <b>Encrypted transport.</b> An entry names a host, not a scheme, so on its
 * own it would admit {@code http://api.openai.com} as readily as
 * {@code https://api.openai.com} — and an editor who may change the URL can
 * pick the plaintext one, sending the key across the network in the clear to
 * the right host. A restricted secret is therefore refused for {@code http} or
 * {@code ws} to a host other than loopback ({@code localhost},
 * {@code 127.0.0.1}, {@code [::1]}), unless the deployment says otherwise with
 * {@value #ALLOW_PLAINTEXT_PROPERTY} — the same rule, and the same loopback
 * exemption, as a connection's {@code allowPlaintextRemoteOrigins}. A
 * destination without an http-family scheme (a bare {@code host:port}, a
 * {@code mongodb://} string) is not judged here: its transport security is the
 * client's configuration, not something the scheme reveals.
 * <p>
 * <b>Failure is closed.</b> A reference whose metadata cannot be read is
 * refused: a key that cannot be checked is not a key that may go anywhere. That
 * includes a reference whose secret no longer exists: on the API-call path this
 * runs after resolution, so a secret deleted in between must not leave with no
 * host check. A string that is not a vault reference, or names a reserved key
 * the resolver refuses, is skipped. The refusal message names the reference,
 * the destination and the list — none of which is a secret — so the operator
 * can fix the list or the configuration without reading a log.
 */
@ApplicationScoped
public class VaultHostAllowlist {

    private static final Logger LOGGER = Logger.getLogger(VaultHostAllowlist.class);

    /**
     * What an allow-list entry may look like: a host name or IP literal, optionally
     * with a port. Bracketed IPv6 is accepted in the same shape a URL writes it.
     */
    private static final Pattern ENTRY = Pattern.compile("(?:[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?(?:\\.[a-z0-9]([a-z0-9-]{0,62}[a-z0-9])?)*\\.?"
            + "|\\[[0-9a-f:.]+])(?::[0-9]{1,5})?");

    /**
     * Upper bound on a list — a guard against a pasted file, not a security
     * control.
     */
    public static final int MAX_ALLOWED_HOSTS = 100;

    /**
     * Deployment opt-out for the encrypted-transport rule in
     * {@link #requireAllowed(Iterable, String, String)}.
     */
    public static final String ALLOW_PLAINTEXT_PROPERTY = "eddi.vault.allow-plaintext-remote-hosts";

    private final ISecretProvider secretProvider;
    private final boolean allowPlaintextRemoteHosts;

    @Inject
    public VaultHostAllowlist(ISecretProvider secretProvider,
            @ConfigProperty(name = ALLOW_PLAINTEXT_PROPERTY, defaultValue = "false") boolean allowPlaintextRemoteHosts) {
        this.secretProvider = secretProvider;
        this.allowPlaintextRemoteHosts = allowPlaintextRemoteHosts;
    }

    /** With the shipped default: plaintext to a remote host is refused. */
    public VaultHostAllowlist(ISecretProvider secretProvider) {
        this(secretProvider, false);
    }

    /**
     * Validates and normalises a list as it arrives in a request body.
     *
     * @return the entries lower-cased, trimmed and de-duplicated, in the operator's
     *         order; an empty list for an empty input
     * @throws IllegalArgumentException
     *             with an operator-readable message naming the offending entry
     */
    public static List<String> validatedHosts(List<String> allowedHosts) {
        if (allowedHosts == null) {
            return null;
        }
        if (allowedHosts.size() > MAX_ALLOWED_HOSTS) {
            throw new IllegalArgumentException("allowedHosts must not contain more than " + MAX_ALLOWED_HOSTS + " entries.");
        }
        var distinct = new LinkedHashSet<String>();
        for (String entry : allowedHosts) {
            if (entry == null || entry.isBlank()) {
                throw new IllegalArgumentException("allowedHosts must not contain blank entries.");
            }
            String normalised = entry.trim().toLowerCase(Locale.ROOT);
            if (normalised.contains("://") || normalised.contains("/") || normalised.contains("*")) {
                throw new IllegalArgumentException("allowedHosts entries are exact host or host:port values — no scheme, no path, no "
                        + "wildcard. Got: " + entry.trim());
            }
            if (!ENTRY.matcher(normalised).matches() || !validPort(normalised)) {
                throw new IllegalArgumentException("allowedHosts entry is not a host or host:port: " + entry.trim());
            }
            distinct.add(normalised);
        }
        return new ArrayList<>(distinct);
    }

    /**
     * The one entry that says "no destination restriction" out loud. It is accepted
     * only alone, as {@code ["*"]}, and stored as the empty list every other layer
     * already reads as unrestricted; it is never a pattern.
     */
    public static final String ANY_HOST = "*";

    /** Whether a request list is exactly {@code ["*"]}. */
    public static boolean isExplicitlyUnrestricted(List<String> allowedHosts) {
        return allowedHosts != null && allowedHosts.size() == 1 && allowedHosts.getFirst() != null
                && ANY_HOST.equals(allowedHosts.getFirst().trim());
    }

    /**
     * {@link #validatedHosts} for a REST body that may also say {@code ["*"]}: that
     * comes back as the empty list, which is what an unrestricted secret stores.
     * {@code null} stays {@code null} ("not supplied").
     */
    public static List<String> requestedHosts(List<String> allowedHosts) {
        return isExplicitlyUnrestricted(allowedHosts) ? List.of() : validatedHosts(allowedHosts);
    }

    private static boolean validPort(String entry) {
        int colon = entry.lastIndexOf(':');
        if (colon < 0 || entry.endsWith("]")) {
            return true;
        }
        try {
            int port = Integer.parseInt(entry.substring(colon + 1));
            return port >= 1 && port <= 65535;
        } catch (NumberFormatException e) {
            // ENTRY admits only digits here, but an overlong run overflows parseInt;
            // either way the entry is not a port.
            return false;
        }
    }

    /**
     * Refuses {@code destination} for every vault reference in {@code references}
     * whose secret restricts its hosts to a list the destination is not on.
     *
     * @param references
     *            the reference strings ({@code ${vault:…}}) that were, or are about
     *            to be, resolved into the request
     * @param destination
     *            the request's target: a URL, or a bare {@code host[:port]}
     * @param usedFor
     *            what is being sent, for the message (e.g. {@code "API call
     *            'weather'"})
     * @throws HostNotAllowedException
     *             when a secret may not be sent there, or its list could not be
     *             read
     */
    public void requireAllowed(Iterable<String> references, String destination, String usedFor) {
        if (references == null) {
            return;
        }
        for (String reference : references) {
            SecretReference ref;
            try {
                ref = SecretReference.parse(reference);
            } catch (IllegalArgumentException e) {
                continue; // Not a vault reference: nothing to check.
            }
            if (SecretReference.isReservedKeyName(ref.keyName())) {
                continue; // The resolver refuses these outright.
            }
            List<String> allowedHosts;
            try {
                allowedHosts = secretProvider.getMetadata(ref).allowedHosts();
            } catch (ISecretProvider.SecretNotFoundException e) {
                // Fail closed. This used to be skipped on the grounds that the resolver
                // refuses a missing secret, but this check runs AFTER resolution on the
                // API-call path: a secret deleted in between (or served from the
                // resolver's cache) would leave with no host check at all. Before
                // resolution, the request fails on the missing secret anyway.
                throw new HostRefusedException(
                        usedFor + " uses " + SecretReference.describe(reference) + ", which does not exist (it may just have been "
                                + "deleted), so its allowedHosts cannot be checked and the request is refused.");
            } catch (ISecretProvider.SecretProviderException e) {
                LOGGER.errorf("Could not read the allowed hosts of %s for %s: %s", sanitize(reference), sanitize(usedFor), e.getMessage());
                throw new HostNotAllowedException("The allowed hosts of " + reference + " could not be read, so " + usedFor
                        + " is refused rather than sent with a secret whose destination list is unknown.");
            }
            requireAllowed(reference, ref, allowedHosts, destination, usedFor);
        }
    }

    /**
     * {@link #requireAllowed(Iterable, String, String)} for one secret whose
     * metadata the caller has already read: for a caller that must check the
     * {@code allowedHosts} of the revision it resolved, not of whatever the row
     * holds by the time this would read it again.
     *
     * @param reference
     *            the {@code ${vault:…}} reference, for the message
     * @param metadata
     *            the secret's metadata, as read by the caller
     * @throws HostRefusedException
     *             when the secret may not be sent to {@code destination}
     */
    public void requireAllowed(String reference, SecretMetadata metadata, String destination, String usedFor) {
        SecretReference ref = SecretReference.parse(reference.strip());
        requireAllowed(reference, ref, metadata == null ? null : metadata.allowedHosts(), destination, usedFor);
    }

    private void requireAllowed(String reference, SecretReference ref, List<String> allowedHosts, String destination, String usedFor) {
        if (!SecretMetadata.restrictsHosts(allowedHosts)) {
            return;
        }
        HostPort target = HostPort.of(destination);
        if (target == null || !isAllowed(target, allowedHosts)) {
            throw new HostRefusedException(usedFor + " sends " + reference + " to " + (target == null ? "an unparseable destination" : target)
                    + ", which is not on that secret's allowedHosts " + allowedHosts
                    + ". Add the host with PUT /secretstore/secrets/" + ref.tenantId() + "/" + ref.keyName()
                    + "/grant {\"allowedHosts\": [...]} (an eddi-admin call that needs no secret value), or point the configuration at an "
                    + "allowed host.");
        }
        if (target.plaintext() && !allowPlaintextRemoteHosts && !isLoopback(target.host())) {
            throw new HostRefusedException(usedFor + " sends " + reference + " to " + target + " over unencrypted "
                    + target.scheme() + ". The host is on that secret's allowedHosts, but allowedHosts names a host, not a "
                    + "transport, and the secret would cross the network in the clear. Use https (or wss), or set "
                    + ALLOW_PLAINTEXT_PROPERTY + "=true to accept an unencrypted secret to a remote host deliberately.");
        }
    }

    /**
     * {@code localhost}, {@code 127.0.0.1} or {@code ::1} — the set a connection's
     * plaintext rule exempts, for the same reason: it never leaves the machine.
     */
    static boolean isLoopback(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "[::1]".equals(host) || "::1".equals(host);
    }

    /**
     * The map form of {@link #requireAllowed}: every {@code ${vault:…}} reference
     * found in any value of {@code params} is checked against {@code destination}.
     */
    public void requireAllowed(Map<String, String> params, String destination, String usedFor) {
        if (params == null || params.isEmpty()) {
            return;
        }
        requireAllowed(referencesIn(params.values()), destination, usedFor);
    }

    /**
     * Every vault reference string occurring in {@code values}, de-duplicated.
     * Found with the linear {@link SecretReference#scanner()}, not the regex, whose
     * {@code find()} rescans the rest of the text at each unterminated opener.
     */
    public static Set<String> referencesIn(Iterable<String> values) {
        var references = new LinkedHashSet<String>();
        for (String value : values) {
            if (value == null) {
                continue;
            }
            for (ReferenceScanner.Match match : SecretReference.scanner().findAll(value)) {
                references.add(match.text());
            }
        }
        return references;
    }

    static boolean isAllowed(HostPort target, List<String> allowedHosts) {
        for (String entry : allowedHosts) {
            if (entry == null) {
                continue;
            }
            String allowed = entry.trim().toLowerCase(Locale.ROOT);
            if (allowed.equals(target.host()) || allowed.equals(target.host() + ":" + target.port())) {
                return true;
            }
        }
        return false;
    }

    /**
     * A destination reduced to what the list is compared against. {@code port} is
     * the explicit or scheme-default port, or -1 when neither is known;
     * {@code scheme} is the URL's, lower-cased, or {@code null} for a bare
     * {@code host[:port]}.
     */
    record HostPort(String host, int port, String scheme) {

        /** Whether the scheme says the request goes out unencrypted. */
        boolean plaintext() {
            return "http".equals(scheme) || "ws".equals(scheme);
        }

        static HostPort of(String destination) {
            if (destination == null || destination.isBlank()) {
                return null;
            }
            String value = destination.trim();
            try {
                boolean hasScheme = value.contains("://");
                URI uri = hasScheme ? new URI(value) : new URI("placeholder://" + value);
                if (uri.getHost() == null) {
                    return null;
                }
                String scheme = hasScheme && uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : null;
                int port = uri.getPort();
                if (port < 0 && scheme != null) {
                    port = switch (scheme) {
                        case "https", "wss" -> 443;
                        case "http", "ws" -> 80;
                        default -> -1;
                    };
                }
                return new HostPort(uri.getHost().toLowerCase(Locale.ROOT), port, scheme);
            } catch (URISyntaxException e) {
                return null;
            }
        }

        @Override
        public String toString() {
            return port < 0 ? host : host + ":" + port;
        }
    }

    /**
     * A secret was about to be sent somewhere its {@code allowedHosts} does not
     * name.
     */
    public static class HostNotAllowedException extends IllegalStateException {
        public HostNotAllowedException(String message) {
            super(message);
        }
    }

    /**
     * The configuration itself is refused: the secret it sends does not exist, or
     * its {@code allowedHosts} (or the transport) forbids the destination. Unlike
     * its parent, which is also thrown when the allowed hosts could not be READ,
     * this is never the server's fault, so a conversation start that fails on it
     * answers 422 instead of 500.
     */
    public static class HostRefusedException extends HostNotAllowedException implements AgentConfigurationRefusal {
        public HostRefusedException(String message) {
            super(message);
        }
    }
}
