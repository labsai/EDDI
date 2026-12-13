/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.secrets.VaultGrantGate;
import ai.labs.eddi.secrets.VaultHostAllowlist;
import ai.labs.eddi.secrets.model.SecretMetadata;
import ai.labs.eddi.secrets.model.SecretReference;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;

/**
 * Expands {@code ${vars:…}} then {@code ${vault:…}} inside one credential
 * value, and refuses anything that did not fully resolve.
 *
 * <h3>Why this is one class and not three copies</h3> There were three: one in
 * {@code ConnectionResolver}, one in {@code OAuthTokenService}, one in
 * {@code RestConnectionAuthorization}. Each checked a different subset of the
 * reference forms, so the same misconfigured connection behaved three different
 * ways depending on which path reached it — and the copy on the refresh path
 * missed {@code ${vars:}} entirely.
 * <p>
 * That miss is not cosmetic. An unresolved {@code ${vars:client-secret}} is
 * sent to the token endpoint AS the client secret; the provider answers
 * {@code invalid_client}, which the client maps to {@code GRANT_UNUSABLE}, and
 * the grant is marked {@code REFRESH_FAILED} — <em>terminally</em>. Every user
 * of that connection is logged out, permanently, by a typo in a global
 * variable, and no message anywhere names the variable.
 *
 * <h3>Order</h3> Global variables first, then the vault, matching every other
 * resolution chain in the codebase: a variable may expand to a vault reference,
 * and the reverse is never intended.
 */
@ApplicationScoped
public class CredentialReferenceResolver {

    /**
     * The openers of a reference that survived resolution — meaning the key or
     * variable behind it does not exist. Every form is checked, not just the vault
     * one: a {@code ${vars:}} that did not resolve fails identically and just as
     * expensively.
     */
    private static final List<String> UNRESOLVED_OPENERS = List.of("${vault:", "${eddivault:", "${vars:");

    private final SecretResolver secretResolver;
    private final GlobalVariableResolver globalVariableResolver;
    private final VaultHostAllowlist vaultHostAllowlist;

    @Inject
    public CredentialReferenceResolver(SecretResolver secretResolver, GlobalVariableResolver globalVariableResolver,
            VaultHostAllowlist vaultHostAllowlist) {
        this.secretResolver = secretResolver;
        this.globalVariableResolver = globalVariableResolver;
        this.vaultHostAllowlist = vaultHostAllowlist;
    }

    /**
     * Without a destination check — for the save-time helpers and for tests that do
     * not exercise one.
     */
    public CredentialReferenceResolver(SecretResolver secretResolver, GlobalVariableResolver globalVariableResolver) {
        this(secretResolver, globalVariableResolver, null);
    }

    /**
     * Resolves a credential template, or refuses.
     *
     * @param template
     *            the configured value, possibly carrying references
     * @param connectionName
     *            named in the failure message, because "a credential did not
     *            resolve" is not actionable
     * @param what
     *            which field this is ("client secret", "credential"), for the same
     *            reason
     * @throws ConnectionException
     *             with {@code INVALID_CONFIGURATION} when the result is empty or
     *             still carries a reference. Never returns a partially resolved
     *             value: sending one produces a provider rejection that looks like
     *             a revoked grant.
     */
    public String resolveRequired(String template, String connectionName, String what, SecretAccess access) {
        return resolveRequired(template, connectionName, what, null, access);
    }

    /**
     * {@link #resolveRequired(String, String, String)} for a credential that is
     * about to be sent to {@code destination}.
     * <p>
     * A connection's {@code baseUrlAllowlist} says where the <em>connection</em>
     * may be sent; the {@code ${vault:…}} secrets behind it carry their own
     * {@code allowedHosts}, set by whoever vaulted them. Both must hold: without
     * this check a connection was a way around the secret's own policy, because the
     * reference became plaintext here and the caller only ever saw the plaintext.
     * The references are checked after {@code ${vars:…}} expansion, so one a
     * variable points at is checked too, and before anything is decrypted.
     *
     * @param destination
     *            the request's target, or {@code null} when the value is not sent
     *            anywhere this caller knows
     * @param access
     *            on whose behalf the vault references are resolved; see
     *            {@link SecretAccess}
     * @throws ConnectionException
     *             with {@code TARGET_NOT_ALLOWED} when a secret's
     *             {@code allowedHosts} does not admit {@code destination}, and with
     *             {@code SECRET_NOT_GRANTED} when its grant does not admit
     *             {@code access}
     */
    public String resolveRequired(String template, String connectionName, String what, URI destination, SecretAccess access) {
        return resolveRequiredExpanded(template, globalVariableResolver.resolveValue(template), connectionName, what, destination, access);
    }

    /**
     * {@link #resolveRequired(String, String, String, URI, SecretAccess)} for a
     * {@code template} whose {@code ${vars:…}} the caller already expanded into
     * {@code expanded}, so that a grant check, a binding fingerprint and the
     * resolution all read one expansion rather than one each: a variable repointed
     * and pointed back between those reads would otherwise pass a comparison of the
     * first and the last while the middle one saw the other secret (#1179). The
     * template is still passed, because the plaintext-variable rule compares the
     * two.
     */
    public String resolveRequiredExpanded(String template, String expanded, String connectionName, String what, URI destination,
                                          SecretAccess access) {
        if (template != null && !template.equals(expanded) && !ConnectionConfiguration.isAcceptableValueTemplate(expanded)) {
            // A ${vars:} in a header template may stand for a vault reference or for
            // the scaffolding around one ("Bearer "). It may not stand for the
            // credential itself: a global variable is readable by every editor, and
            // expanding one into the header would carry a plaintext key the vault never
            // saw. The expanded template is held to the same rule the author would face
            // writing it literally.
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' expands a ${vars:…} reference into something that is not a "
                            + "${vault:…} reference or short scaffolding around one. A global variable is readable by every editor, so a "
                            + "credential may only live in the vault: store it with PUT /secretstore/secrets/{tenantId}/{keyName} and let "
                            + "the variable hold the ${vault:…} reference.");
        }
        String resolved;
        try {
            if (destination != null && vaultHostAllowlist != null && expanded != null
                    && !VaultHostAllowlist.referencesIn(List.of(expanded)).isEmpty()) {
                // The host policy and the value come from one read of each secret's record:
                // a rotation that replaced the value and narrowed allowedHosts between a
                // check made beforehand and the read would otherwise release the new value
                // to a host its own record refuses.
                resolved = resolveOnTheirRecords(expanded, destination, connectionName, what, access);
            } else {
                requireDestinationAllowed(expanded, destination, connectionName, what);
                resolved = secretResolver.resolveValue(expanded, access);
            }
        } catch (VaultHostAllowlist.HostNotAllowedException e) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, e.getMessage(), e);
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new ConnectionException(reasonOf(e),
                    "The " + what + " for connection '" + connectionName + "': " + e.getMessage(), e);
        } catch (SecretResolver.CredentialBindingUnavailableException e) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The " + what + " for connection '"
                    + connectionName + "' could not be read from the vault. The next request will retry.", e);
        }
        requireUsable(resolved, connectionName, what);
        return resolved;
    }

    /**
     * {@code expanded} with each vault reference replaced by the value of the
     * record it was read from, that record's {@code allowedHosts} checked against
     * {@code destination} before anything is decrypted
     * ({@link #resolveVaultBackedWithBindingFor} does the same for one reference).
     * The literal text around the references is kept.
     */
    private String resolveOnTheirRecords(String expanded, URI destination, String connectionName, String what, SecretAccess access) {
        String target = destination.toString();
        String usedFor = "The " + what + " for connection '" + connectionName + "'";
        return SecretReference.scanner().replaceAll(expanded, match -> {
            String reference = match.text();
            Consumer<SecretMetadata> hostCheck = metadata -> vaultHostAllowlist.requireAllowed(reference, metadata, target, usedFor);
            return secretResolver.resolveWithBinding(reference, access, hostCheck).value();
        });
    }

    /**
     * Refuses a resolved value that is empty or still carries a reference; see
     * {@link #resolveRequired(String, String, String, SecretAccess)}.
     */
    private static void requireUsable(String resolved, String connectionName, String what) {
        if (resolved == null || resolved.isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' resolved to an empty value. Check that the referenced vault key "
                            + "or global variable exists.");
        }
        if (hasUnresolvedReference(resolved)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' has a reference that did not resolve. The vault key or global "
                            + "variable is missing, or the vault is inactive. Refusing rather than sending the literal text, which the "
                            + "provider would reject as a bad credential and which is indistinguishable from a revoked grant.");
        }
    }

    /**
     * Refuses when a vault secret {@code template} names (after {@code ${vars:…}}
     * expansion) restricts its hosts to a list {@code destination} is not on — for
     * a field that is sent but not decrypted here, such as a BASIC connection's
     * {@code username}, which may itself be a vault reference.
     *
     * @throws ConnectionException
     *             with {@code TARGET_NOT_ALLOWED} when a secret may not go there,
     *             or its list could not be read
     */
    public void requireHostsAllowed(String template, String destination, String connectionName, String what) {
        if (template == null || template.isBlank()) {
            return;
        }
        requireHostsAllowedExpanded(template, globalVariableResolver.resolveValue(template), destination, connectionName, what);
    }

    /**
     * {@link #requireHostsAllowed} for a {@code template} already expanded into
     * {@code expanded}; see {@link #resolveRequiredExpanded}.
     */
    public void requireHostsAllowedExpanded(String template, String expanded, String destination, String connectionName, String what) {
        if (template == null || template.isBlank()) {
            return;
        }
        String effective = expanded == null ? template : expanded;
        if (VaultHostAllowlist.referencesIn(List.of(effective)).isEmpty()) {
            return; // nothing vaulted in it, so no secret's list to consult
        }
        requireDestinationAllowed(effective, destination == null ? null : URI.create(destination), connectionName, what);
    }

    /**
     * {@link #resolveVaultBacked(String, String, String, URI)} for a destination
     * given as text.
     */
    public String resolveVaultBackedFor(String template, String destination, String connectionName, String what, SecretAccess access) {
        return resolveVaultBacked(template, connectionName, what, destination == null ? null : URI.create(destination), access);
    }

    /**
     * {@link #resolveVaultBackedFor}, returning with the value the fingerprint
     * ({@link #credentialBinding}) of the revision it was read from: see
     * {@link SecretResolver#resolveWithBinding}. For an OAuth client credential,
     * whose tokens are stored under that fingerprint (#1179); the value never comes
     * from the plaintext cache, so it cannot be an older revision than the
     * fingerprint names. {@code ${vars:…}} is expanded once, for both.
     *
     * @throws ConnectionException
     *             as {@link #resolveVaultBackedFor}, except that the secret's
     *             {@code allowedHosts} is checked on the revision the value is read
     *             from, and {@code TOKEN_ENDPOINT_UNAVAILABLE} when the secret's
     *             metadata could not be read, its {@code allowedHosts} included
     */
    public SecretResolver.BoundValue resolveVaultBackedWithBindingFor(String template, String destination, String connectionName, String what,
                                                                      SecretAccess access) {
        String expanded = vaultBackedExpansion(template, connectionName, what);
        // The secret's allowedHosts is checked on the record the value is read from,
        // before it is decrypted, rather than once beforehand: the checksum does not
        // cover the list, so a list narrowed in between would otherwise let the value
        // go to a host the revision it came from refuses. A record that cannot be
        // read is a vault outage there, retried, not a refusal.
        Consumer<SecretMetadata> hostCheck = destination == null || vaultHostAllowlist == null
                ? null
                : metadata -> vaultHostAllowlist.requireAllowed(expanded, metadata, destination,
                        "The " + what + " for connection '" + connectionName + "'");
        SecretResolver.BoundValue bound;
        try {
            bound = secretResolver.resolveWithBinding(expanded, access, hostCheck);
        } catch (VaultHostAllowlist.HostNotAllowedException e) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, e.getMessage(), e);
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new ConnectionException(reasonOf(e), "The " + what + " for connection '" + connectionName + "': " + e.getMessage(), e);
        } catch (SecretResolver.CredentialBindingUnavailableException e) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The " + what + " for connection '"
                    + connectionName + "' could not be read from the vault. The next request will retry.", e);
        }
        requireUsable(bound.value(), connectionName, what);
        return bound;
    }

    /**
     * {@link #resolveRequired(String, String, String, URI)} for a destination given
     * as text.
     */
    public String resolveRequiredFor(String template, String destination, String connectionName, String what, SecretAccess access) {
        return resolveRequired(template, connectionName, what, destination == null ? null : URI.create(destination), access);
    }

    /**
     * Refuses {@code access} when a vault secret {@code template} names (after
     * {@code ${vars:…}} expansion) has a grant that does not admit it, without
     * decrypting anything.
     * <p>
     * For a caller that holds a credential derived from the secret in a cache of
     * its own: an OAuth access token minted with a client secret is handed out from
     * the grant store without the client secret ever being resolved again, so the
     * agent grant has to be read before that lookup. See
     * {@link SecretResolver#requireGranted}.
     *
     * @throws ConnectionException
     *             with {@code SECRET_NOT_GRANTED}
     */
    public void requireGranted(String template, SecretAccess access, String connectionName, String what) {
        if (template == null || template.isBlank()) {
            return;
        }
        requireGrantedExpanded(template, globalVariableResolver.resolveValue(template), access, connectionName, what);
    }

    /**
     * {@link #requireGranted} for a {@code template} already expanded into
     * {@code expanded}; see {@link #resolveRequiredExpanded}.
     */
    public void requireGrantedExpanded(String template, String expanded, SecretAccess access, String connectionName, String what) {
        if (template == null || template.isBlank()) {
            return;
        }
        String effective = expanded == null ? template : expanded;
        if (checksShape(access) && GlobalVariableResolver.containsReference(effective)) {
            // A ${vars:…} the expansion left in place (a deleted variable) names no
            // secret, so a grant check over it would pass while a token minted from the
            // credential the variable used to hold is still in the grant store (#1179).
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "The " + what + " for connection '"
                    + connectionName + "' names a global variable that does not resolve, so its vault grant cannot be checked. "
                    + "Restore the variable or point the connection at a ${vault:…} reference.");
        }
        try {
            secretResolver.requireGranted(VaultHostAllowlist.referencesIn(List.of(effective)), access,
                    "the " + what + " of connection '" + connectionName + "'");
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new ConnectionException(reasonOf(e), e.getMessage(), e);
        }
    }

    /**
     * {@link #requireGranted} for a field that must be exactly one vault reference
     * when it is used ({@link #resolveVaultBacked}): an OAuth client secret or
     * private key, which mints tokens that are then served from the grant store.
     * <p>
     * A token is handed out from that store without the credential being resolved
     * again, so the grant check before it is all that stands between the token and
     * an agent. Over a credential that names no secret — a {@code ${vars:…}} an
     * editor changed to a literal, or a field emptied — that check would pass
     * vacuously, and a token minted while the credential still named a secret the
     * agent is not granted would be served. A mint would refuse such a credential;
     * so is the token minted from its predecessor (#1179).
     *
     * @throws ConnectionException
     *             {@code INVALID_CONFIGURATION} when, for an access the grant
     *             governs, the field does not expand to one vault reference;
     *             otherwise as {@link #requireGranted}
     */
    public void requireGrantedVaultBacked(String template, SecretAccess access, String connectionName, String what) {
        requireGrantedVaultBackedExpanded(template, expandVariables(template), access, connectionName, what);
    }

    /**
     * {@link #requireGrantedVaultBacked}, and refuses a token obtained with another
     * credential than the one this check read: {@code tokenBinding} must be the
     * fingerprint ({@link #credentialBinding}) of a state of the very expansion
     * whose grant was just checked, and the grant of that same state must admit
     * {@code access}.
     * <p>
     * For the check made after a token was acquired. A grant check on its own reads
     * the credential the field names now, which need not be the one the token came
     * from: a {@code ${vars:…}} repointed to a secret the agent is not granted
     * while the token was minted, and pointed back before this check, would pass
     * the check with a token minted from the other secret (#1179). The variable is
     * expanded once, for the grant check and the fingerprint both. Nor does a grant
     * check followed by a separate read of the fingerprint establish that the state
     * the token belongs to admits the agent: a grant narrowed between the two, the
     * reference unchanged, would pass the check on the wider grant and match the
     * fingerprint of the narrower one. So the token is released only on one
     * snapshot of the secret's state that both has the token's fingerprint and
     * admits {@code access} ({@link SecretResolver#bindingAdmits}). Only under
     * {@code enforce}, for an access the grant governs: elsewhere the grant check
     * refuses nothing, and neither does this.
     *
     * @param tokenBinding
     *            the fingerprint the token was obtained under; {@code null},
     *            unknown, is refused
     * @throws CredentialNotTheTokens
     *             when the token was not obtained with the checked credential, a
     *             transient {@code SECRET_CHANGING}: the next acquisition renews
     *             the token under the current credential
     * @throws ConnectionException
     *             {@code SECRET_NOT_GRANTED} when the state the token was obtained
     *             under does not admit {@code access}
     */
    public void requireGrantedVaultBackedFor(String template, SecretAccess access, String connectionName, String what, String tokenBinding) {
        // One expansion for the grant check and the fingerprints compared below.
        String effective = expandVariables(template);
        requireGrantedVaultBackedExpanded(template, effective, access, connectionName, what);
        if (!checksShape(access) || secretResolver.grantEnforcement() != VaultGrantGate.Mode.ENFORCE) {
            return;
        }
        if (tokenStateAdmits(effective, tokenBinding, access, connectionName, what)) {
            return;
        }
        throw new CredentialNotTheTokens("The access token of connection '" + connectionName + "' was not obtained with the " + what
                + " whose grant was just checked: the credential changed while the token was being obtained. It is not handed out; "
                + "the next request obtains one under the current credential.");
    }

    /**
     * Whether a state of the secret {@code expanded} names has the fingerprint
     * {@code tokenBinding} and admits {@code access}, judged on one snapshot; see
     * {@link SecretResolver#bindingAdmits}.
     */
    private boolean tokenStateAdmits(String expanded, String tokenBinding, SecretAccess access, String connectionName, String what) {
        if (tokenBinding == null || expanded == null || !ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            return false;
        }
        try {
            return secretResolver.bindingAdmits(expanded, tokenBinding, access, "the " + what + " of connection '" + connectionName + "'");
        } catch (SecretResolver.SecretNotGrantedException e) {
            throw new ConnectionException(reasonOf(e), e.getMessage(), e);
        } catch (SecretResolver.CredentialBindingUnavailableException e) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The " + what + " for connection '"
                    + connectionName + "' could not be read to check a stored token against it. The grant is unchanged; the next "
                    + "request will retry.", e);
        }
    }

    /**
     * A token was acquired under another client credential than the one whose agent
     * grant was checked after it. Transient: the credential changed during the
     * acquisition, and the next one is made under the current credential.
     */
    public static final class CredentialNotTheTokens extends ConnectionException {
        public CredentialNotTheTokens(String message) {
            super(Reason.SECRET_CHANGING, message);
        }
    }

    /**
     * {@link #requireGrantedVaultBacked} for a {@code template} already expanded
     * into {@code expanded} ({@link #expandVariables}); see
     * {@link #resolveRequiredExpanded}.
     */
    public void requireGrantedVaultBackedExpanded(String template, String expanded, SecretAccess access, String connectionName,
                                                  String what) {
        if (checksShape(access)) {
            if (expanded == null || expanded.isBlank()) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "The " + what + " for connection '"
                        + connectionName + "' is empty, so its vault grant cannot be checked and no token minted from it is handed out. "
                        + "Re-save the connection with a ${vault:…} reference.");
            }
            if (!GlobalVariableResolver.containsReference(expanded) && !ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
                // A leftover ${vars:…} is refused by requireGranted below, with its own
                // message.
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "The " + what + " for connection '" + connectionName + "' " + notVaultBacked(template, expanded)
                                + " Its vault grant cannot be checked, so no token minted from it is handed out.");
            }
        }
        requireGrantedExpanded(template, expanded, access, connectionName, what);
    }

    /**
     * Whether the grant checks above hold a credential to naming a vault secret:
     * for an access the grant governs, unless grants are not checked at all
     * ({@code eddi.vault.grant-enforcement=off}). Off, the grant check passes
     * whatever the field names, so refusing a field that names none would stop a
     * warm OAuth token that nothing else refuses. Under {@code warn} the shape is
     * still refused, as a missing secret is: there is no grant to warn about.
     */
    private boolean checksShape(SecretAccess access) {
        return access != null && access.checksGrant() && secretResolver.grantEnforcement() != VaultGrantGate.Mode.OFF;
    }

    /**
     * The fingerprint of the one vault secret a client credential field names,
     * after {@code ${vars:…}} expansion: see
     * {@link SecretResolver#credentialBinding}. An OAuth token is bound to it when
     * obtained and handed out only while the field still has it, so a rotated
     * secret, a repointed variable or a changed grant renews the token instead of
     * serving one minted under the old state (#1179).
     *
     * @param fresh
     *            read the secret's metadata from the vault rather than the grant
     *            cache
     * @return the fingerprint, or {@code null} when the field is empty, does not
     *         expand to exactly one vault reference, or names a secret that does
     *         not exist; {@code null} matches no stored binding
     * @throws ConnectionException
     *             {@code TOKEN_ENDPOINT_UNAVAILABLE} when the secret's metadata
     *             could not be read (transient: the binding is neither confirmed
     *             nor refuted)
     */
    public String credentialBinding(String template, String connectionName, String what, boolean fresh) {
        return credentialBindingOf(expandVariables(template), connectionName, what, fresh);
    }

    /** {@link #credentialBinding} of a field already expanded. */
    private String credentialBindingOf(String expanded, String connectionName, String what, boolean fresh) {
        if (expanded == null || expanded.isBlank() || !ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            return null;
        }
        try {
            return secretResolver.credentialBinding(expanded, fresh);
        } catch (SecretResolver.CredentialBindingUnavailableException e) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "The " + what + " for connection '"
                    + connectionName + "' could not be read to check a stored token against it. The grant is unchanged; the next "
                    + "request will retry.", e);
        }
    }

    /**
     * {@code template} with its {@code ${vars:…}} expanded, as the grant check and
     * the resolution read it; references only, nothing is decrypted. {@code null}
     * stays {@code null}.
     */
    public String expandVariables(String template) {
        if (template == null || template.isBlank()) {
            return template;
        }
        String expanded = globalVariableResolver.resolveValue(template);
        return expanded == null ? template : expanded;
    }

    /**
     * A secret that does not exist is a configuration error (400), not a grant
     * refusal (403): an administrator widening a grant cannot fix it.
     */
    private static ConnectionException.Reason reasonOf(SecretResolver.SecretNotGrantedException e) {
        if (e instanceof SecretResolver.SecretMissingException) {
            return ConnectionException.Reason.INVALID_CONFIGURATION;
        }
        // A secret being changed is no refusal: retried, it is checked against the new
        // grant (503, not 403).
        return e instanceof SecretResolver.SecretChangingException
                ? ConnectionException.Reason.SECRET_CHANGING
                : ConnectionException.Reason.SECRET_NOT_GRANTED;
    }

    /**
     * What {@code find()} of <code>\$\{(vault|eddivault|vars):[^}]*}</code>
     * answers, in linear time. The body class excludes only the closing brace, so
     * an opener is a match exactly when a closing brace follows it anywhere — that
     * is, when it starts before the LAST one. The regex instead rescanned the rest
     * of the decrypted value at every unterminated opener.
     */
    static boolean hasUnresolvedReference(String value) {
        int lastClose = value.lastIndexOf('}');
        if (lastClose < 0) {
            return false;
        }
        for (String opener : UNRESOLVED_OPENERS) {
            int at = value.indexOf(opener);
            if (at >= 0 && at + opener.length() <= lastClose) {
                return true;
            }
        }
        return false;
    }

    private void requireDestinationAllowed(String expanded, URI destination, String connectionName, String what) {
        if (destination == null || vaultHostAllowlist == null || expanded == null) {
            return;
        }
        try {
            vaultHostAllowlist.requireAllowed(VaultHostAllowlist.referencesIn(List.of(expanded)), destination.toString(),
                    "The " + what + " for connection '" + connectionName + "'");
        } catch (VaultHostAllowlist.HostNotAllowedException e) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, e.getMessage(), e);
        }
    }

    /**
     * {@link #resolveRequired} for a field whose whole value must be a vault
     * reference — {@code oauth.clientSecret}, {@code staticAuth.passwordRef}.
     * <p>
     * Save-time validation accepts {@code ${vars:x}} in those fields, so that a
     * variable can carry the reference for several connections. It is accepted on
     * one condition: the variable holds a {@code ${vault:…}} reference. Without the
     * condition the variable store, which every editor can read, is a second place
     * a client secret can live in plaintext, outside the vault, export scrubbing
     * and the grant check. The condition is checked here, at resolution, because
     * the variable can be created or changed after the connection was saved.
     *
     * @throws ConnectionException
     *             with {@code INVALID_CONFIGURATION} when the field, after
     *             {@code ${vars:…}} expansion, is not exactly one vault reference
     */
    public String resolveVaultBacked(String template, String connectionName, String what, SecretAccess access) {
        return resolveVaultBacked(template, connectionName, what, null, access);
    }

    /**
     * {@link #resolveVaultBacked(String, String, String)} for a value about to be
     * sent to {@code destination}; see
     * {@link #resolveRequired(String, String, String, URI)}.
     */
    public String resolveVaultBacked(String template, String connectionName, String what, URI destination, SecretAccess access) {
        if (template == null || template.isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' is empty. Re-save the connection with a ${vault:…} reference.");
        }
        return resolveVaultBackedExpanded(template, globalVariableResolver.resolveValue(template), connectionName, what, destination, access);
    }

    /**
     * {@link #resolveVaultBacked(String, String, String, URI, SecretAccess)} for a
     * {@code template} already expanded into {@code expanded}; see
     * {@link #resolveRequiredExpanded}. A vault reference holds no
     * {@code ${vars:…}}, so nothing is expanded a second time.
     */
    public String resolveVaultBackedExpanded(String template, String expanded, String connectionName, String what, URI destination,
                                             SecretAccess access) {
        if (template == null || template.isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' is empty. Re-save the connection with a ${vault:…} reference.");
        }
        if (!ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' " + notVaultBacked(template, expanded));
        }
        return resolveRequiredExpanded(expanded, expanded, connectionName, what, destination, access);
    }

    /**
     * {@code template} with its {@code ${vars:…}} expanded, refused unless that is
     * exactly one vault reference.
     */
    private String vaultBackedExpansion(String template, String connectionName, String what) {
        if (template == null || template.isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' is empty. Re-save the connection with a ${vault:…} reference.");
        }
        String expanded = globalVariableResolver.resolveValue(template);
        if (!ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "The " + what + " for connection '" + connectionName + "' " + notVaultBacked(template, expanded));
        }
        return expanded;
    }

    /**
     * Refuses a client credential that, expanded, is not exactly one vault
     * reference, without naming the expansion: what a mint or a stored token's
     * binding refuses anyway, refused before a connection is pinned to it.
     */
    public void requireVaultBackedExpansion(String template, String expanded, String connectionName, String what) {
        if (expanded == null || !ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "The " + what + " for connection '"
                    + connectionName + "' " + (expanded == null || expanded.isBlank() ? "is empty." : notVaultBacked(template, expanded)));
        }
    }

    /**
     * The save-time half of {@link #resolveVaultBacked}: refuses a
     * {@code ${vars:x}} whose variable exists and holds anything but a vault
     * reference. A variable that does not exist yet is let through — the connection
     * may be saved before the variable, and {@link #resolveVaultBacked} refuses the
     * connection at use until the variable is right.
     *
     * @throws IllegalArgumentException
     *             with the message the 400 carries
     */
    public void requireVaultBacked(String value, String field) {
        if (value == null || !value.contains("${vars:")) {
            return;
        }
        String expanded = globalVariableResolver.resolveValue(value);
        if (expanded.contains("${vars:") || ConnectionConfiguration.isVaultReferenceOnly(expanded)) {
            return;
        }
        throw new IllegalArgumentException(field + " " + notVaultBacked(value, expanded));
    }

    /**
     * The save-time half of the header-template rule in {@link #resolveRequired}:
     * refuses a {@code staticAuth.valueTemplate} whose variables, expanded now,
     * leave something {@link ConnectionConfiguration#isAcceptableValueTemplate}
     * would not accept — a key where only a reference or scaffolding may stand. A
     * variable that does not exist yet is let through, as in
     * {@link #requireVaultBacked}; the use-time check closes that.
     *
     * @throws IllegalArgumentException
     *             with the message the 400 carries
     */
    public void requireAcceptableTemplate(String template, String field) {
        if (template == null || !template.contains("${vars:")) {
            return;
        }
        String expanded = globalVariableResolver.resolveValue(template);
        if (expanded.contains("${vars:") || ConnectionConfiguration.isAcceptableValueTemplate(expanded)) {
            return;
        }
        throw new IllegalArgumentException(field + " expands a ${vars:…} reference into something that is not a ${vault:…} reference or "
                + "short scaffolding around one. A global variable is readable by every editor, so a credential may only live in the "
                + "vault: store it with PUT /secretstore/secrets/{tenantId}/{keyName} and let the variable hold the ${vault:…} reference.");
    }

    /** Never quotes the expansion: it may be the very credential this refuses. */
    private static String notVaultBacked(String template, String expanded) {
        String reason = expanded.contains("${vault:") || expanded.contains("${eddivault:")
                ? "expands " + template + " into more than one vault reference"
                : "expands " + template + " into a value that is not a ${vault:…} reference";
        return reason + ". A global variable is readable by every editor, so it may only point at the vault: store the credential with "
                + "PUT /secretstore/secrets/{tenantId}/{keyName} and set the variable to the ${vault:…} reference it answers with.";
    }
}
