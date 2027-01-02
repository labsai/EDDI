/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.model;

import com.fasterxml.jackson.annotation.JsonFormat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

/**
 * Non-sensitive metadata about a stored secret. Plaintext values are NEVER
 * exposed through this record.
 * <p>
 * Secrets are stored at the <b>tenant level</b>. Which agents may use one is
 * governed by {@code allowedAgents}, checked twice: when an agent is deployed
 * (see {@link ai.labs.eddi.secrets.VaultGrantGate}), so a misconfiguration
 * surfaces before the agent serves traffic, and whenever a secret is resolved
 * (see {@link ai.labs.eddi.secrets.SecretResolver}), so the grant holds on a
 * cluster and after it is narrowed.
 * <p>
 * What a violation costs depends on {@code eddi.vault.grant-enforcement}: under
 * {@code enforce} (the default) the deployment is blocked and the resolution
 * refused, under {@code warn} both are logged and allowed, and under
 * {@code off} neither check runs.
 *
 * @param tenantId
 *            the owning tenant
 * @param keyName
 *            the secret key name
 * @param createdAt
 *            when the secret was first stored
 * @param lastAccessedAt
 *            when the secret was last resolved (null if never accessed)
 * @param lastRotatedAt
 *            when the secret value was last updated (null if never rotated)
 * @param checksum
 *            SHA-256 hex digest of the plaintext value (for integrity
 *            verification without decryption)
 * @param description
 *            human-readable description of what this secret is for (e.g.
 *            "OpenAI API key for production")
 * @param allowedAgents
 *            list of agent IDs allowed to use this secret, or {@code ["*"]} for
 *            all agents. {@code null} or empty means unrestricted, not "deny
 *            all". Enforced at deployment time and at resolution time.
 * @param allowedHosts
 *            the destinations this secret may be sent to, as exact {@code host}
 *            or {@code host:port} entries (no scheme, no path, no wildcard).
 *            {@code null} or empty means any destination. Unlike the agent
 *            grant this one is enforced where the reference is resolved for an
 *            outbound request — an API call's target URL, an LLM provider's
 *            {@code baseUrl} — by
 *            {@link ai.labs.eddi.secrets.VaultHostAllowlist}, because the
 *            destination is only known at that moment.
 * @param sendAsData
 *            whether, although {@code allowedHosts} restricts it, an httpcall
 *            may send the secret as <em>data</em>, in a body, a path or any
 *            other field, and not only as the credential of a header or a query
 *            parameter ({@link ai.labs.eddi.secrets.CredentialPlacement}).
 *            {@code false} unless an administrator said otherwise: a host that
 *            is allowed to receive the secret may hand back what it was sent as
 *            data in another spelling, and the author of the call reads the
 *            answer. Enforced by
 *            {@link ai.labs.eddi.secrets.VaultDataPlacement}
 *
 * @author ginccc
 * @since 6.0.0
 */
public record SecretMetadata(String tenantId, String keyName, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant createdAt,
        @JsonFormat(shape = JsonFormat.Shape.STRING) Instant lastAccessedAt, @JsonFormat(shape = JsonFormat.Shape.STRING) Instant lastRotatedAt,
        String checksum, String description, List<String> allowedAgents, List<String> allowedHosts,
        boolean sendAsData) {

    /** A secret that may not be sent as data, which is the default. */
    public SecretMetadata(String tenantId, String keyName, Instant createdAt, Instant lastAccessedAt, Instant lastRotatedAt, String checksum,
            String description, List<String> allowedAgents, List<String> allowedHosts) {
        this(tenantId, keyName, createdAt, lastAccessedAt, lastRotatedAt, checksum, description, allowedAgents, allowedHosts, false);
    }

    /**
     * A secret without a destination allow-list — the shape every row had before
     * {@code allowedHosts} existed.
     */
    public SecretMetadata(String tenantId, String keyName, Instant createdAt, Instant lastAccessedAt, Instant lastRotatedAt, String checksum,
            String description, List<String> allowedAgents) {
        this(tenantId, keyName, createdAt, lastAccessedAt, lastRotatedAt, checksum, description, allowedAgents, null);
    }

    /**
     * Whether {@code allowedHosts} restricts where the secret may be sent.
     * {@code null} and empty both mean "anywhere", for the same reason the agent
     * grant reads them that way: every row written before the field existed has
     * neither.
     */
    public static boolean restrictsHosts(List<String> allowedHosts) {
        return allowedHosts != null && !allowedHosts.isEmpty();
    }

    /**
     * The one spelling of "every agent may use this secret". Defined here, next to
     * the field it describes, because several layers need it — the provider's
     * default, the persistence default, the deploy-time check and the grant-edit
     * endpoint — and a second definition drifting from this one would mean a grant
     * that looks narrow in one layer and open in another.
     */
    public static final String WILDCARD_AGENT = "*";

    /**
     * Whether {@code allowedAgents} leaves the secret open to every agent.
     * <p>
     * Three shapes mean that, and all three predate this method: {@code null} and
     * empty (documented on this record as "unrestricted, not deny all", and treated
     * as such by {@link ai.labs.eddi.secrets.VaultGrantChecker}), and a list
     * containing {@link #WILDCARD_AGENT}.
     */
    public static boolean grantsAllAgents(List<String> allowedAgents) {
        return allowedAgents == null || allowedAgents.isEmpty() || allowedAgents.contains(WILDCARD_AGENT);
    }

    /**
     * The canonical storage form of a grant list: {@code ["*"]} when it means every
     * agent, otherwise the list as given.
     * <p>
     * This collapses the existing spellings of "everyone" onto the documented one
     * rather than adding another. It matters most for the mixed case —
     * {@code ["*", "someAgentId"]} — which the deploy-time check already reads as
     * unrestricted: stored verbatim it reads to a human as a narrow grant that
     * happens to contain a wildcard, which is the opposite of what it does.
     * <p>
     * An entry that is not text (old data) is kept as {@code null}, so that a
     * damaged list can still be shown and replaced; it matches no agent.
     */
    public static List<String> canonicalGrant(List<String> allowedAgents) {
        return grantsAllAgents(allowedAgents) ? List.of(WILDCARD_AGENT) : copyOf(allowedAgents);
    }

    /**
     * {@code list} as an unmodifiable copy that, unlike List.copyOf, takes null.
     */
    public static List<String> copyOf(List<String> list) {
        return Collections.unmodifiableList(new ArrayList<>(list));
    }

    /**
     * Whether two grants mean the same thing: equal as sets, with every spelling of
     * the wildcard equal to every other. The order ids happen to be listed in is
     * not part of what a grant means.
     */
    public static boolean sameGrant(List<String> left, List<String> right) {
        return new HashSet<>(canonicalGrant(left)).equals(new HashSet<>(canonicalGrant(right)));
    }
}
