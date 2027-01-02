/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.configs.connections.model.StaticAuth;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.documents.library.team.TeamLibraryEnvironment;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.CallerTokenChainPolicy;
import ai.labs.eddi.engine.security.ResolutionPrincipal;
import ai.labs.eddi.engine.security.ResolutionPrincipalContext;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.utils.LogSanitizer;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * Turns a {@code ${connection:name}} reference into a credential for
 * <em>this</em> request.
 * <p>
 * The one implementation of credential resolution that all five outbound paths
 * share, replacing five {@code apiKey}-shaped fields each with its own
 * {@code globalVariableResolver → secretResolver} snippet.
 *
 * <h3>Why this is not part of {@code SecretResolver}</h3>
 * {@code SecretResolver} deliberately has no agent and no user identity, and
 * {@code ChatModelRegistry} caches built models keyed on <em>unresolved</em>
 * parameters. Both are load-bearing properties of the deploy-time vault-grant
 * design: enforcement can happen at deploy because a reference means the same
 * thing every time it is resolved. A per-user, per-request, network-calling
 * resolver inside that class would break both. So the vault stays a static
 * secret store, and connections live above it and <em>use</em> it for their
 * client secrets.
 *
 * <h3>Fail closed, always</h3> Every failure path throws
 * {@link ConnectionException}. There is no path that returns "no credential"
 * and no path that substitutes the service grant when a user's is missing.
 * Sending the wrong authority is how one user reads another's data;
 * {@code CallerIdentityResolver} made the same call for
 * {@code ${caller:token}}.
 */
@ApplicationScoped
public class ConnectionResolver {

    private static final Logger LOGGER = Logger.getLogger(ConnectionResolver.class);

    /** Principal under which a {@link Binding#SERVICE} grant is stored. */
    public static final String SERVICE_PRINCIPAL = "__service__";

    private final ConnectionRegistry connectionRegistry;
    private final CredentialReferenceResolver credentialReferenceResolver;
    private final CallerIdentityContext callerIdentityContext;
    private final MeterRegistry meterRegistry;
    private final boolean authorizationEnabled;

    /**
     * Supplies OAuth access tokens. Injected as an interface so this class carries
     * no OAuth machinery of its own.
     */
    private final AccessTokenSupplier accessTokenSupplier;

    /**
     * The principal of the conversation turn running on this thread, and how much
     * that identity is worth. The authoritative input to a {@link Binding#PER_USER}
     * decision.
     * <p>
     * Field-injected rather than taken through the constructor because a
     * {@code ConnectionResolver} is also built directly, without a container. A
     * {@code null} context is not a licence to fall back to something else: nothing
     * is bound, so every {@code PER_USER} resolution refuses, which is the only
     * safe reading of "I cannot tell who this is".
     */
    @Inject
    ResolutionPrincipalContext resolutionPrincipalContext;

    /**
     * Deployment settings, read for
     * {@value ConnectionsConfig#ALLOW_PLAINTEXT_REMOTE_ORIGINS}. Field-injected for
     * the same reason as {@link #resolutionPrincipalContext}; a resolver built
     * without a container reads the property as {@code false}, the refusing
     * default.
     */
    @Inject
    ConnectionsConfig connectionsConfig;

    /**
     * Decides whether the agent and workflow running on this thread may act with a
     * person's own account. Field-injected for the same reason as
     * {@link #resolutionPrincipalContext}; a resolver built without a container has
     * none and judges no chain (the withheld-credentials rule below still holds).
     */
    @Inject
    CallerTokenChainPolicy personalAccountPolicy;

    /**
     * The person whose own account a PER_USER call of this turn uses, when that is
     * known for certain: the turn's bound user, authenticated as that user. Null
     * otherwise, and for a CALLER_SUPPLIED credential, which belongs to whoever
     * sent the request (on a resumed turn, the approver) and not to the turn's
     * user.
     */
    private String ownAccountOf(Binding binding) {
        if (binding != Binding.PER_USER || resolutionPrincipalContext == null) {
            return null;
        }
        ResolutionPrincipal principal = resolutionPrincipalContext.current();
        return principal != null && principal.isVerified() ? principal.userId() : null;
    }

    /**
     * Refuses to act with a person's own account — a {@link Binding#PER_USER}
     * connection, which holds each user's own grant, or a
     * {@link Binding#CALLER_SUPPLIED} one — for an agent nobody vouched for.
     * <p>
     * The allowlist says where such a credential may go; it says nothing about
     * where the answer goes next, which whoever assembled the agent decides. So the
     * agent version and workflow version running on this thread must have been
     * saved by an author role
     * ({@link CallerTokenChainPolicy#requireAuthorAssembledForConnection}), the
     * rule {@code ${caller:token}} is released under; and a turn that runs with the
     * caller's credentials withheld (a member turn of a group nobody vouched for,
     * an agent called from such an agent) uses none. Outside any agent — no chain
     * bound — it is refused as well.
     * <p>
     * {@link Binding#SERVICE} connections are not judged, and nothing is judged
     * with authorization disabled. Ingestion for a personal knowledge base reads
     * its owner's account through {@link #resolveForIngestion}, which is no agent's
     * call and does not come through here.
     *
     * @param access
     *            also says which {@code ${vars:…}} the call's credential was
     *            configured with ({@link SecretAccess#configuredAs})
     */
    private void requireMaySpendPersonalAccount(ConnectionConfiguration connection, SecretAccess access) {
        Binding binding = connection.getBinding();
        if (binding != Binding.PER_USER && binding != Binding.CALLER_SUPPLIED) {
            return;
        }
        if (!authorizationEnabled) {
            return;
        }
        CallerIdentity caller = callerIdentityContext == null ? null : callerIdentityContext.current();
        // A CALLER_SUPPLIED credential is gone from a withheld identity already, and
        // its own refusal further down says so; a PER_USER grant is looked up by who
        // the user is, so it has to be refused here.
        if (binding == Binding.PER_USER
                && (CallerIdentityContext.isCredentialsWithheld() || (caller != null && caller.credentialsWithheld()))) {
            throw new ConnectionException(ConnectionException.Reason.NOT_PERMITTED, "Connection '" + connection.getName()
                    + "' was not used: this part of the conversation runs without people's own accounts, because it has not been "
                    + "approved to act with them. An administrator can approve the agents and the group involved.");
        }
        if (personalAccountPolicy == null) {
            return;
        }
        try {
            personalAccountPolicy.requireAuthorAssembledForConnection(CallerIdentityContext.currentExecutingChain(), connection.getName(),
                    ownAccountOf(binding), access == null ? Set.of() : access.configuredVariables());
        } catch (CallerTokenChainPolicy.PersonalAccountRefusedException e) {
            // Every refusal, not only the first of a cached verdict: the person is told
            // one plain sentence, and this line is where an operator finds the reason.
            LOGGER.infof("[PERSONAL-ACCOUNT] Connection '%s' was not used (%s): %s", LogSanitizer.sanitize(connection.getName()),
                    CallerIdentityContext.currentExecutingChain(), LogSanitizer.sanitize(e.detail()));
            throw new ConnectionException(ConnectionException.Reason.NOT_PERMITTED, e.getMessage());
        }
    }

    @Inject
    public ConnectionResolver(ConnectionRegistry connectionRegistry, CredentialReferenceResolver credentialReferenceResolver,
            CallerIdentityContext callerIdentityContext, MeterRegistry meterRegistry, AccessTokenSupplier accessTokenSupplier,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled) {
        this.connectionRegistry = connectionRegistry;
        this.credentialReferenceResolver = credentialReferenceResolver;
        this.callerIdentityContext = callerIdentityContext;
        this.meterRegistry = meterRegistry;
        this.accessTokenSupplier = accessTokenSupplier;
        this.authorizationEnabled = authorizationEnabled;
    }

    /**
     * Tells {@code listener} whenever a connection changes, on this node or
     * another: see {@link ConnectionRegistry#onInvalidation}.
     */
    public void onConnectionChange(ConnectionRegistry.InvalidationListener listener) {
        if (connectionRegistry != null) {
            connectionRegistry.onInvalidation(listener);
        }
    }

    /**
     * The credential references the connection {@code reference} names now, with
     * their {@code ${vars:…}} expanded, as one string, or {@code ""} when it does
     * not exist. Nothing is decrypted, but a variable may hold a literal
     * credential, so the result is key material: digest it, never log it. For a
     * cache keyed on a {@code ${connection:…}} reference, so that a rebinding is a
     * new key even on a node that never received the change's event and only
     * reloaded the connection when its registry entry expired (#1179).
     */
    public String bindingFingerprint(String reference) {
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.find(ConnectionReference.parse(reference)).orElse(null);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        return fingerprintOf(connection);
    }

    /**
     * Whether {@code fingerprint}, as {@link #bindingFingerprint} or
     * {@link #requireGrantedBinding} returns it, was taken of a
     * {@link Binding#CALLER_SUPPLIED} connection. Read off the fingerprint itself
     * ({@code authType|binding|…}), so the answer belongs to the very document the
     * fingerprint was computed from and cannot disagree with it after a rebind.
     */
    public static boolean isCallerSuppliedFingerprint(String fingerprint) {
        if (fingerprint == null) {
            return false;
        }
        String[] parts = fingerprint.split("\\|", 3);
        return parts.length >= 2 && Binding.CALLER_SUPPLIED.name().equals(parts[1]);
    }

    /**
     * Whether {@code fingerprint} was taken of a connection whose credential is NOT
     * one shared by every caller: a {@link Binding#PER_USER},
     * {@link Binding#CALLER_SUPPLIED} or other non-{@link Binding#SERVICE} binding.
     * A tool result fetched under such a credential must not answer another user
     * from a user-agnostic cache scope, since a cache hit returns before the
     * credential of the second caller is resolved (#1179).
     */
    public static boolean isNonServiceFingerprint(String fingerprint) {
        if (fingerprint == null) {
            return false;
        }
        String[] parts = fingerprint.split("\\|", 3);
        return parts.length >= 2 && !Binding.SERVICE.name().equals(parts[1]);
    }

    /**
     * {@link #bindingFingerprint} of a connection already loaded, so a caller that
     * checked or resolves that document fingerprints the same one; {@code ""} for
     * none.
     */
    private String fingerprintOf(ConnectionConfiguration connection) {
        return fingerprintOf(connection, new Expansion());
    }

    /**
     * {@link #fingerprintOf(ConnectionConfiguration)} over {@code expansion}, so a
     * caller that also checks the grant or resolves the credential reads the same
     * expansion of every {@code ${vars:…}} as the fingerprint (#1179).
     */
    private String fingerprintOf(ConnectionConfiguration connection, Expansion expansion) {
        if (connection == null) {
            return "";
        }
        // Expanded, as the grant check reads them: a ${vars:…} repointed from one
        // secret to another is then another fingerprint, so a card fetched with the
        // old secret is not reused for an agent checked against the new one.
        StringBuilder fingerprint = new StringBuilder().append(connection.getAuthType()).append('|').append(connection.getBinding());
        StaticAuth staticAuth = connection.getStaticAuth();
        AuthType type = connection.getAuthType();
        if (staticAuth != null) {
            // Only the fields the auth type sends, as the grant check reads them
            // (requireCredentialsGranted): a passwordRef retained on a STATIC connection
            // is never resolved, so a consumer that reads the vault revisions of the
            // references named here must not be failed by a secret nothing uses. An unset
            // type fingerprints every field, as it checks every field. The slots stay
            // empty, so one document's fingerprint keeps one shape.
            boolean sendsCredential = type == null || type == AuthType.STATIC;
            boolean sendsLogin = type == null || type == AuthType.BASIC;
            // The header the value travels in is part of what the peer is sent: a
            // result fetched under another header name is not the same call's answer.
            fingerprint.append('|').append(sendsCredential ? staticAuth.getHeaderName() + "=" + expansion.of(staticAuth.getValueTemplate()) : "")
                    .append('|')
                    // The username as stored too, not only as expanded: the BASIC header encodes
                    // the
                    // stored text, so "buildbot" changed to a ${vars:login} that expands to
                    // "buildbot" is another credential sent, and must not match the old binding.
                    .append(sendsLogin
                            ? staticAuth.getHeaderName() + "=" + expansion.of(staticAuth.getUsername()) + "~" + staticAuth.getUsername()
                            : "")
                    .append('|')
                    .append(sendsLogin ? expansion.of(staticAuth.getPasswordRef()) : "");
        }
        if (mintsTokens(connection)) {
            fingerprint.append('|').append(expansion.of(connection.getOauth().clientCredentialReference(connection.getAuthType())));
            // The identity the token is issued for: narrowing the scopes, or changing the
            // audience or token endpoint, under the same client secret deletes the old
            // grant, and a result fetched under the broader one must not be reused for it.
            fingerprint.append('|').append(OAuthConfig.identityFingerprint(connection.getOauth()));
        }
        return fingerprint.toString();
    }

    /**
     * {@code template} with its {@code ${vars:…}} expanded, when there is a
     * resolver to expand them.
     */
    private String expandVariables(String template) {
        return credentialReferenceResolver != null ? credentialReferenceResolver.expandVariables(template) : template;
    }

    /**
     * One read of the {@code ${vars:…}} behind a connection's credential fields:
     * each template is expanded the first time it is asked for, and every later
     * question gets that same answer.
     * <p>
     * The binding fingerprint, the grant check and the resolution each used to
     * expand the fields themselves. Comparing the fingerprint before and after then
     * passed a variable repointed from A to B and back to A in between, while the
     * grant check, or the credential actually sent, had read B: the fingerprint
     * returned named a credential nobody checked (#1179). Read through one
     * expansion, they cannot disagree. Lazy, so a field the auth type never uses is
     * expanded only when a fingerprint asks for it, as before.
     */
    private final class Expansion {

        private final Map<String, String> expanded = new HashMap<>();

        String of(String template) {
            if (template == null) {
                return null;
            }
            return expanded.computeIfAbsent(template, ConnectionResolver.this::expandVariables);
        }
    }

    /** Whether a value carries a connection reference. */
    public static boolean containsReference(String value) {
        return ConnectionReference.contains(value);
    }

    /**
     * Resolves the credential a reference names, for a call to {@code targetUrl}.
     *
     * @param reference
     *            a value containing {@code ${connection:name}}
     * @param targetUrl
     *            where the call is going; checked against the connection's
     *            {@code baseUrlAllowlist}
     * @param principalOverride
     *            the conversation's user id as the caller knows it, or {@code null}
     *            when the caller has none to offer. A cross-check only: the
     *            authority for a {@link Binding#PER_USER} grant is the
     *            {@link ResolutionPrincipal} bound to this turn, which carries a
     *            provenance this parameter cannot. A non-null value that disagrees
     *            with the bound principal is refused rather than preferred — see
     *            {@link #resolvePrincipal(ConnectionConfiguration, String)}.
     * @param access
     *            the agent (or other caller) the credential is resolved for; every
     *            vault secret behind the connection must be granted to it, checked
     *            before any cached token is handed out (see
     *            {@link #requireCredentialsGranted})
     * @throws ConnectionException
     *             on every failure; never returns null
     */
    public ResolvedCredential resolve(String reference, URI targetUrl, String principalOverride, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            // Counted here rather than in the block below, because the lookup happens
            // before there is a connection to read authType and binding from — and
            // leaving it uncounted meant a deleted or misspelled connection failed
            // every turn while every dashboard stayed flat.
            countLookupFailure(e);
            throw e;
        }
        return resolveLoaded(connection, targetUrl, principalOverride, access);
    }

    /**
     * {@link #resolve} for a connection already loaded — so a caller that checked
     * the document resolves from that same document, not from a second read an edit
     * may have changed in between.
     */
    private ResolvedCredential resolveLoaded(ConnectionConfiguration connection, URI targetUrl, String principalOverride,
                                             SecretAccess access) {
        return resolveLoaded(connection, new Expansion(), false, targetUrl, principalOverride, access);
    }

    /**
     * {@link #resolveLoaded(ConnectionConfiguration, URI, String, SecretAccess)}
     * reading every {@code ${vars:…}} through {@code expansion}.
     *
     * @param pinned
     *            whether the credential must be the one {@code expansion} names
     *            even where it is resolved outside this class: an OAuth token is
     *            then obtained for a copy of the connection whose client credential
     *            is that expansion ({@link #pinClientCredential}). For a caller
     *            that keys a cache on the fingerprint of the same expansion
     */
    private ResolvedCredential resolveLoaded(ConnectionConfiguration connection, Expansion expansion, boolean pinned, URI targetUrl,
                                             String principalOverride, SecretAccess access) {
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            refuseMailbox(connection, "an HTTP header (httpcalls, MCP, A2A, ingestion)");
            requireTargetAllowed(connection, targetUrl);
            requireMaySpendPersonalAccount(connection, access);
            requireCredentialsGranted(connection, expansion, access);
            ConnectionConfiguration minting = pinned ? pinClientCredential(connection, expansion) : connection;
            // An OAuth token is checked against the grant once more as it is acquired,
            // for the connection it is minted for (see acquireToken); no other
            // credential is minted.
            ResolvedCredential credential = resolveCredential(minting, expansion, pinned, principalOverride, targetUrl, access);
            record(connection, "success", sample);
            return credential;
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample);
            throw e;
        }
    }

    /**
     * Resolves the <em>bare</em> OAuth access token a reference names, for a
     * protocol that carries the token itself rather than an HTTP header — SASL
     * {@code XOAUTH2} for IMAP and SMTP, where the client library builds the
     * authentication string from the token.
     * <p>
     * Legal for the two OAuth auth types only. A {@code STATIC} or {@code BASIC}
     * connection resolves to a header value, and there is no way to tell from that
     * value whether it is a token, a {@code Basic} blob or an API key, so it is
     * refused rather than guessed at — the same reason the LLM paths cannot take a
     * connection (see {@code docs/connections.md}). A {@code CALLER_SUPPLIED}
     * connection is refused too: its value is a header the calling system sent, not
     * a token EDDI holds.
     * <p>
     * Everything else is exactly {@link #resolve}: the allowlist is checked against
     * {@code targetUrl}, {@link Binding#PER_USER} still needs a verified principal
     * bound to the turn, and the token comes from the same
     * {@link AccessTokenSupplier}, so refresh and caching are shared with the HTTP
     * paths. The allowlist must name the mail origin itself
     * ({@code smtps://smtp.office365.com}, {@code imaps://outlook.office365.com}):
     * an https origin of the same host does not cover it, so a token allowed to
     * reach an HTTP API is not thereby allowed to log in to a mailbox.
     *
     * @param reference
     *            a value containing {@code ${connection:name}}
     * @param targetUrl
     *            where the token is going; checked against the connection's
     *            {@code baseUrlAllowlist}
     * @param principalOverride
     *            as for {@link #resolve}: a cross-check only
     * @return the live access token, never null or blank
     * @throws ConnectionException
     *             on every failure,
     *             {@link ConnectionException.Reason#UNSUPPORTED_PLACEMENT} for a
     *             connection that has no bare token to give
     */
    public String resolveAccessToken(String reference, URI targetUrl, String principalOverride, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            refuseMailbox(connection, "a bare access token outside the email channel (for example the system mailer)");
            requireBareTokenAvailable(connection);
            requireTargetAllowed(connection, targetUrl);
            requireMaySpendPersonalAccount(connection, access);
            requireCredentialsGranted(connection, access);
            String accessToken = acquireToken(connection, resolvePrincipal(connection, principalOverride), access);
            if (accessToken == null || accessToken.isBlank()) {
                // The supplier contract says never null — but a blank token handed to
                // XOAUTH2 fails as an authentication error at the mail server, with
                // nothing on this side naming the cause.
                throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE,
                        "Connection '" + connection.getName() + "' produced an empty access token.");
            }
            record(connection, "success", sample);
            return accessToken;
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample);
            throw e;
        }
    }

    /**
     * Resolves the access token of one dedicated mailbox, for the email channel's
     * IMAP and SMTP {@code XOAUTH2} login — the one place a {@link Binding#MAILBOX}
     * grant may be spent.
     * <p>
     * The grant is the one filed under {@code mailbox:<address>}
     * ({@link MailboxGrants#principalOf}); no conversation principal is consulted,
     * because a poll runs as nobody and the mailbox, not a person, owns the grant.
     * The target must be on the connection's {@code baseUrlAllowlist} exactly as
     * for every other credential. A missing grant, and one the provider rejected
     * ({@code invalid_grant}, so the grant reads {@code REFRESH_FAILED}), are both
     * {@link ConnectionException.Reason#NOT_CONNECTED}: either way an administrator
     * has to link the mailbox again, and the poll reports exactly that.
     *
     * @param reference
     *            a value containing {@code ${connection:name}}
     * @param targetUrl
     *            the mail origin the token is for ({@code imaps://imap.gmail.com},
     *            {@code smtps://smtp.gmail.com})
     * @param mailboxAddress
     *            the integration's mailbox address
     * @param access
     *            on whose behalf the token is minted, checked against the grant of
     *            the credential that mints it exactly as on every other resolve
     *            path; the email channel passes
     *            {@link SecretAccess#outsideAgentGrants}
     * @return the live access token, never null or blank
     * @throws ConnectionException
     *             {@link ConnectionException.Reason#UNSUPPORTED_PLACEMENT} for a
     *             connection that is not {@code MAILBOX}-bound, and on every other
     *             failure
     */
    public String resolveMailboxAccessToken(String reference, URI targetUrl, String mailboxAddress, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            if (connection.getBinding() != Binding.MAILBOX || connection.getAuthType() != AuthType.OAUTH2_AUTHORIZATION_CODE) {
                throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                        "Connection '" + connection.getName() + "' is " + connection.getAuthType() + " / " + connection.getBinding()
                                + ", not an OAUTH2_AUTHORIZATION_CODE connection bound MAILBOX, so it holds no mailbox grants.");
            }
            String principal;
            try {
                principal = MailboxGrants.principalOf(mailboxAddress);
            } catch (IllegalArgumentException e) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "The mailbox address given for connection '" + connection.getName() + "' is not a plain email address: " + e.getMessage());
            }
            requireTargetAllowed(connection, targetUrl);
            requireCredentialsGranted(connection, access);
            String accessToken;
            try {
                accessToken = acquireToken(connection, principal, access);
            } catch (ConnectionException e) {
                if (e.getReason() != ConnectionException.Reason.NOT_CONNECTED && e.getReason() != ConnectionException.Reason.GRANT_UNUSABLE) {
                    throw e;
                }
                throw new ConnectionException(ConnectionException.Reason.NOT_CONNECTED,
                        "The mailbox is not linked to connection '" + connection.getName() + "'"
                                + (e.getReason() == ConnectionException.Reason.GRANT_UNUSABLE ? " any more (the provider rejected its grant)" : "")
                                + ". An administrator must link it: POST /connections/" + connection.getName()
                                + "/mailbox-grants/authorize, or Manager → Connections → Mailbox grants.",
                        e);
            }
            if (accessToken == null || accessToken.isBlank()) {
                throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE,
                        "Connection '" + connection.getName() + "' produced an empty access token.");
            }
            record(connection, "success", sample);
            return accessToken;
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample);
            throw e;
        }
    }

    /**
     * Where {@link #resolveForIngestion} learns whose account a source reads.
     * Without it every such request refuses.
     */
    @Inject
    Instance<PersonalSourceLookup> personalSources;

    /**
     * The delegated credential of the person who owns an ingestion source, for a
     * background run that reads their own account.
     * <p>
     * The only way a {@link Binding#PER_USER} grant is used without its owner being
     * present, so the caller names the source and not the person: the owner is read
     * from the saved knowledge base on every request. A thread that runs a
     * conversation turn is refused, so no tool call can reach another user's grant
     * by naming their source. There is no fallback: without a grant the run fails.
     *
     * @throws ConnectionException
     *             when the source does not read its owner's account, the connection
     *             is not {@code PER_USER} {@code OAUTH2_AUTHORIZATION_CODE}, or the
     *             owner has no usable grant
     */
    public ResolvedCredential resolveForIngestion(String reference, URI targetUrl, IngestionSourceRef source, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            countLookupFailure(e, PURPOSE_INGESTION);
            throw e;
        }
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            if (connection.getBinding() != Binding.PER_USER || connection.getAuthType() != AuthType.OAUTH2_AUTHORIZATION_CODE) {
                throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                        "Connection '" + connection.getName() + "' is " + connection.getAuthType() + " / " + connection.getBinding()
                                + ", not an OAUTH2_AUTHORIZATION_CODE connection bound PER_USER, so it holds no user's grant.");
            }
            if (resolutionPrincipalContext != null && resolutionPrincipalContext.current() != null) {
                throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL, "Connection '" + connection.getName()
                        + "' was asked for on behalf of an ingestion source from inside a conversation turn. Refusing.");
            }
            if (source == null || personalSources == null || !personalSources.isResolvable()) {
                throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                        "Connection '" + connection.getName() + "' is PER_USER and this run names no saved source to read the owner from.");
            }
            PersonalSourceLookup.PersonalSource saved = personalSources.get().require(source);
            if (!connection.getName().equals(saved.connection())) {
                throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL, "The ingestion source is not saved with connection '"
                        + connection.getName() + "'.");
            }
            if (saved.owner() == null || saved.owner().isBlank() || SERVICE_PRINCIPAL.equals(saved.owner())) {
                throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL, "The ingestion source has no owner.");
            }
            if (targetUrl == null || !"https".equalsIgnoreCase(targetUrl.getScheme())) {
                throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "A user's credential is only sent over https.");
            }
            requireTargetAllowed(connection, targetUrl);
            requireCredentialsGranted(connection, access);
            String accessToken = acquireToken(connection, saved.owner(), access);
            if (accessToken == null || accessToken.isBlank()) {
                throw new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE,
                        "Connection '" + connection.getName() + "' produced an empty access token.");
            }
            record(connection, "success", sample, PURPOSE_INGESTION);
            return new ResolvedCredential("Authorization", "Bearer " + accessToken);
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample, PURPOSE_INGESTION);
            throw e;
        }
    }

    /**
     * Refuses a {@link Binding#MAILBOX} connection on an entry point other than
     * {@link #resolveMailboxAccessToken}.
     * <p>
     * Checked first, before the allowlist: a mailbox grant reads and sends a whole
     * mailbox, and the answer must name that rule rather than an allowlist the
     * author could "fix" by adding an origin. Without it the binding would fall
     * through to {@link #resolvePrincipal}, which maps every non-PER_USER binding
     * to the service principal and would report a misleading "not connected".
     */
    private static void refuseMailbox(ConnectionConfiguration connection, String placement) {
        if (connection.getBinding() == Binding.MAILBOX) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is bound MAILBOX: its grants belong to dedicated mailboxes and are used only "
                            + "by the email channel's IMAP/SMTP login, never as " + placement + ". Use a separate connection for anything else.");
        }
    }

    /**
     * A username and password for a protocol login — SMTP {@code AUTH PLAIN/LOGIN},
     * IMAP {@code LOGIN} — where the client library takes the two values, not an
     * HTTP {@code Basic} header. {@link #toString()} never prints the password.
     */
    public record BasicLogin(String username, String password) {
        @Override
        public String toString() {
            return "BasicLogin[username=" + username + "]";
        }
    }

    /**
     * Resolves the username and vault-backed password of a {@code BASIC}
     * connection, for a mail login (the app-password case of email plan §7.1).
     * <p>
     * The same checks as {@link #resolve}: the target must be on the connection's
     * {@code baseUrlAllowlist} (a mail origin such as
     * {@code smtp://relay.example.com:587}), and a document that lost its username
     * or password reference is refused. Any other auth type is
     * {@link ConnectionException.Reason#UNSUPPORTED_PLACEMENT}: an OAuth connection
     * goes through {@link #resolveAccessToken}, and a STATIC value is a header
     * whose shape cannot be split into two fields.
     *
     * @throws ConnectionException
     *             on every failure; never returns null
     */
    public BasicLogin resolveBasicLogin(String reference, URI targetUrl, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            refuseMailbox(connection, "a username and password login");
            if (connection.getAuthType() != AuthType.BASIC || connection.getBinding() == Binding.CALLER_SUPPLIED) {
                throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                        "Connection '" + connection.getName() + "' is " + connection.getAuthType()
                                + ", which has no username and password to log in with. A mail login needs a BASIC connection, "
                                + "or an OAuth connection for XOAUTH2.");
            }
            requireTargetAllowed(connection, targetUrl);
            StaticAuth staticAuth = requireStaticAuth(connection, "BASIC");
            if (staticAuth.getUsername() == null || staticAuth.getUsername().isBlank() || staticAuth.getPasswordRef() == null
                    || staticAuth.getPasswordRef().isBlank()) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "Connection '" + connection.getName() + "' is BASIC but lacks staticAuth.username or staticAuth.passwordRef. "
                                + "Re-save the connection to apply the current validation rules.");
            }
            String destination = targetUrl.toString();
            requireCredentialsGranted(connection, access);
            credentialReferenceResolver.requireHostsAllowed(staticAuth.getUsername(), destination, connection.getName(), "username");
            String password = credentialReferenceResolver.resolveVaultBackedFor(staticAuth.getPasswordRef(), destination, connection.getName(),
                    "password", access);
            record(connection, "success", sample);
            return new BasicLogin(staticAuth.getUsername(), password);
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample);
            throw e;
        }
    }

    /**
     * Save-time check of a mail login, without resolving any credential: the
     * connection exists, can log in to a mailbox ({@code BASIC} for an app
     * password, an OAuth type for {@code XOAUTH2} — a {@code MAILBOX}-bound one
     * included; never {@code CALLER_SUPPLIED}) and its {@code baseUrlAllowlist}
     * names {@code targetUrl} (a mail origin such as
     * {@code imaps://outlook.office365.com}). The same rules
     * {@link #resolveBasicLogin} and {@link #resolveAccessToken} apply when the
     * login happens, checked where the author is waiting for an answer.
     *
     * @throws ConnectionException
     *             naming the rule that failed
     */
    public void requireMailLoginTarget(String reference, URI targetUrl) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection = connectionRegistry.require(parsed);
        if (connection.getAuthType() != AuthType.BASIC) {
            requireBareTokenAvailable(connection);
        } else if (connection.getBinding() == Binding.CALLER_SUPPLIED) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is CALLER_SUPPLIED, which has no username and password to log in with.");
        }
        if (connection.getBinding() == Binding.PER_USER) {
            // A poll runs as no verified person, so a per-user grant could never be used.
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is bound PER_USER, but a mailbox poll runs as no verified user. Use a "
                            + "SERVICE-bound connection for a mailbox.");
        }
        requireTargetAllowed(connection, targetUrl);
    }

    /**
     * Save-time check of a connection a channel integration names, without
     * resolving any credential: the connection exists, is bound
     * {@link Binding#SERVICE} (an inbound chat event runs as no verified EDDI user,
     * so a per-user grant could never be used and a caller-supplied one has no
     * caller), uses one of {@code acceptedAuthTypes} (empty: any), and, when
     * {@code targetUrl} is given, its {@code baseUrlAllowlist} names that origin.
     * Without a fixed origin the allowlist must still be non-empty and list https
     * origins only, so a connection that could never be sent anywhere is refused
     * where the author is waiting rather than on every send. On every send
     * {@link #resolveService} re-checks the binding and auth type, refuses a
     * non-https target, and checks the target against the allowlist.
     *
     * @param targetUrl
     *            the channel type's API origin; {@code null} when it is not fixed
     *            and is only known per send
     * @throws ConnectionException
     *             naming the rule that failed
     */
    public void requireServiceTarget(String reference, URI targetUrl, Set<AuthType> acceptedAuthTypes) {
        ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
        requireServiceBinding(connection, acceptedAuthTypes);
        if (targetUrl != null) {
            requireTargetAllowed(connection, targetUrl);
            return;
        }
        List<String> allowlist = connection.getBaseUrlAllowlist();
        if (allowlist == null || allowlist.isEmpty()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' has an empty baseUrlAllowlist, so it may not be sent anywhere.");
        }
        for (String allowed : allowlist) {
            // Canonicalised first, so an entry such as "https://" with no host is
            // refused as malformed rather than passing a prefix test.
            if (allowed == null || !canonicalise(allowed, connection).startsWith("https://")) {
                throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                        "Connection '" + connection.getName() + "' lists a non-https origin in its baseUrlAllowlist; a channel "
                                + "credential is only ever sent over https.");
            }
        }
    }

    /**
     * Resolves a channel integration's credential for one send, re-applying the
     * rules {@link #requireServiceTarget} checked at save time: the connection may
     * have been edited since (bound {@code PER_USER}, given another auth type), and
     * a {@code PER_USER} connection resolved here would hand the token of whichever
     * user's turn is bound to this thread to the chat platform. The checks and the
     * resolution use one read of the connection, so an edit cannot land between
     * them. The target must be https: a channel credential never travels in
     * plaintext, whatever the allowlist would admit.
     *
     * @throws ConnectionException
     *             when the connection is no longer {@code SERVICE}-bound or of an
     *             accepted auth type, the target is not https, or as
     *             {@link #resolve} does
     */
    public ResolvedCredential resolveService(String reference, URI targetUrl, Set<AuthType> acceptedAuthTypes) {
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(ConnectionReference.parse(reference));
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        requireServiceBinding(connection, acceptedAuthTypes);
        if (targetUrl == null || !"https".equalsIgnoreCase(targetUrl.getScheme())) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED,
                    "A channel credential is only sent over https, not to " + (targetUrl == null ? "no target" : targetUrl.getScheme()) + ".");
        }
        return resolveLoaded(connection, targetUrl, null, CHANNEL_CREDENTIALS);
    }

    /**
     * A provider answered 401 to a request sent with {@code rejected}, which this
     * resolver handed out for {@code reference}. Drops the stored token of a
     * service account, which would otherwise be sent until it expires, up to an
     * hour later. Only a {@link Binding#SERVICE} service account's: a user's grant
     * is never touched, since a refused token there can mean that the user must
     * link the account again.
     *
     * @return whether resolving again may yield another token, so that one more try
     *         is worth it. False for a token obtained only a moment ago: then the
     *         provider refuses the account, not a stale token
     */
    public boolean discardRejectedServiceToken(String reference, ResolvedCredential rejected) {
        if (rejected == null || rejected.headerValue() == null || !rejected.headerValue().startsWith(BEARER)) {
            return false;
        }
        try {
            ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
            if (connection.getBinding() != Binding.SERVICE || connection.getAuthType() == null || !connection.getAuthType().isServiceAccount()) {
                return false;
            }
            return accessTokenSupplier.discardRejected(connection, SERVICE_PRINCIPAL, rejected.headerValue().substring(BEARER.length()));
        } catch (RuntimeException e) {
            // The caller reports the 401 it has; the token stays until it expires.
            LOGGER.warnf(e, "Could not drop the refused access token of %s", LogSanitizer.sanitize(reference));
            return false;
        }
    }

    private static final String BEARER = "Bearer ";

    /**
     * A channel integration's credential is used by the channel adapter, not by the
     * agent it routes to; the agent grant has never governed it (see
     * {@link SecretAccess}, and {@code ChannelTargetRouter}, which resolves a
     * channel's own vault references the same way).
     */
    private static final SecretAccess CHANNEL_CREDENTIALS = SecretAccess.outsideAgentGrants("channel integration connection");

    /**
     * The OAuth client id of the connection a reference names, without resolving
     * anything — so a channel type whose application id is its Entra client id (a
     * Teams bot) can check at save time that the connection is that application's.
     *
     * @return the client id, or empty when the connection does not exist or has no
     *         OAuth client id
     */
    public Optional<String> oauthClientIdOf(String reference) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        try {
            return connectionRegistry.find(parsed)
                    .map(ConnectionConfiguration::getOauth)
                    .map(OAuthConfig::getClientId)
                    .filter(clientId -> !clientId.isBlank());
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
    }

    /**
     * How the connection a reference names authenticates its OAuth client
     * ({@code oauth.clientAuthMethod}, such as
     * {@link OAuthConfig#CLIENT_AUTH_PRIVATE_KEY_JWT}), without resolving anything.
     * For a channel type whose target refuses tokens a client secret obtained
     * (Teams file downloads from 2027-03-01).
     *
     * @return the method, or empty when the connection does not exist or has no
     *         OAuth settings
     */
    public Optional<String> oauthClientAuthMethodOf(String reference) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        try {
            return connectionRegistry.find(parsed)
                    .map(ConnectionConfiguration::getOauth)
                    .map(OAuthConfig::getClientAuthMethod)
                    .filter(method -> !method.isBlank());
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
    }

    private static void requireServiceBinding(ConnectionConfiguration connection, Set<AuthType> acceptedAuthTypes) {
        if (connection.getBinding() != Binding.SERVICE) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is bound " + connection.getBinding()
                            + ", but a channel integration acts as no verified user. Use a SERVICE-bound connection.");
        }
        AuthType authType = connection.getAuthType();
        if (authType == null) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' has no authType.");
        }
        if (acceptedAuthTypes != null && !acceptedAuthTypes.isEmpty() && !acceptedAuthTypes.contains(authType)) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is " + authType + "; this channel type needs one of "
                            + new TreeSet<>(acceptedAuthTypes.stream().map(Enum::name).toList()) + ".");
        }
    }

    /**
     * Checks, without a network call, that a {@link Binding#SERVICE} OAuth
     * service-account connection is the identity a channel type demands: its
     * {@code oauth.clientId} is {@code clientId} (compared case-insensitively, the
     * ids being GUIDs), its {@code oauth.tokenUrl} is exactly {@code tokenUrl} (a
     * discovered or substituted endpoint would let a connection "mint" for any
     * client id), and its scopes contain {@code scope}.
     * <p>
     * Run on every inbound activity as well as at save time, because a ZIP import
     * or a direct store write skips save validation and a connection can be edited
     * after the integration was saved.
     *
     * @throws ConnectionException
     *             naming the rule that failed
     */
    public void requireServiceIdentity(String reference, String clientId, String tokenUrl, String scope) {
        ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
        requireServiceIdentity(connection, clientId, tokenUrl, scope);
    }

    /**
     * {@link #requireServiceIdentity} and then proof of possession: one access
     * token is obtained <em>right now</em> from the pinned token endpoint with the
     * connection's own secret or certificate, and dropped
     * ({@link AccessTokenSupplier#freshServiceToken}). A connection that names
     * someone else's client id with a made-up secret fails here, because the
     * identity provider refuses it.
     * <p>
     * Never a stored grant: a grant is keyed by the connection's name, not by its
     * client id or endpoint, so one minted before the connection was edited to name
     * another application would "prove" that application. A successful proof is
     * remembered for {@link #PROOF_TTL} under a fingerprint of the connection's
     * identity fields, for {@link #requireProvenServiceIdentity}.
     *
     * @throws ConnectionException
     *             naming the rule that failed, or the reason no token was issued
     */
    public void proveServiceIdentity(String reference, String clientId, String tokenUrl, String scope) {
        ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
        requireServiceIdentity(connection, clientId, tokenUrl, scope);
        mintProof(connection);
    }

    /**
     * {@link #requireServiceIdentity}, and a proof of possession for the connection
     * exactly as it is now: remembered from an earlier proof of the same identity
     * fields, or obtained now (one token exchange). For inbound traffic of an
     * integration that never passed save validation (a ZIP import, a direct store
     * write) or whose connection was edited since. So a check that finds no
     * remembered proof (after a restart, on another node, or {@link #PROOF_TTL}
     * after the last one) costs one token request. A failed proof is remembered for
     * {@link #FAILED_PROOF_TTL} with its reason, so a stream of activities for a
     * bad connection does not become a stream of token requests; while it is
     * remembered the check fails with that same reason, so an unreachable token
     * endpoint ({@link ConnectionException.Reason#TOKEN_ENDPOINT_UNAVAILABLE})
     * still reads as an outage and not as a refused identity.
     *
     * @throws ConnectionException
     *             naming the rule that failed, or the reason no token was issued
     */
    public void requireProvenServiceIdentity(String reference, String clientId, String tokenUrl, String scope) {
        ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
        requireServiceIdentity(connection, clientId, tokenUrl, scope);
        String fingerprint = identityFingerprint(connection);
        if (provenIdentities.getIfPresent(fingerprint) != null) {
            return;
        }
        ConnectionException.Reason failed = failedProofs.getIfPresent(fingerprint);
        if (failed != null) {
            throw new ConnectionException(failed,
                    "Connection '" + connection.getName() + "' recently failed to obtain a token; retrying after a short pause.");
        }
        mintProof(connection);
    }

    /** How long a proof of possession is trusted before it is obtained again. */
    static final Duration PROOF_TTL = Duration.ofHours(6);

    /** How long a failed proof is remembered before the next attempt. */
    static final Duration FAILED_PROOF_TTL = Duration.ofMinutes(5);

    private final Cache<String, Boolean> provenIdentities = Caffeine.newBuilder().expireAfterWrite(PROOF_TTL).maximumSize(10_000).build();
    private final Cache<String, ConnectionException.Reason> failedProofs = Caffeine.newBuilder().expireAfterWrite(FAILED_PROOF_TTL)
            .maximumSize(10_000)
            .build();

    private void mintProof(ConnectionConfiguration connection) {
        String fingerprint = identityFingerprint(connection);
        try {
            accessTokenSupplier.freshServiceToken(connection);
        } catch (RuntimeException e) {
            failedProofs.put(fingerprint, e instanceof ConnectionException refused && refused.getReason() != null
                    ? refused.getReason()
                    : ConnectionException.Reason.GRANT_UNUSABLE);
            provenIdentities.invalidate(fingerprint);
            throw e;
        }
        failedProofs.invalidate(fingerprint);
        provenIdentities.put(fingerprint, Boolean.TRUE);
    }

    /**
     * A digest of everything that decides which application a connection's token
     * belongs to: tenant, name, auth type, client id, token endpoint, scopes, the
     * client authentication method, the client assertion algorithm and the secret,
     * key and thumbprint (as stored, normally vault references). Any edit of one of
     * them yields a new fingerprint and so needs a new proof.
     */
    static String identityFingerprint(ConnectionConfiguration connection) {
        var oauth = connection.getOauth();
        String joined = String.join("\u0000", String.valueOf(connection.getTenantId()), String.valueOf(connection.getName()),
                String.valueOf(connection.getAuthType()), String.valueOf(oauth.getClientId()), String.valueOf(oauth.getTokenUrl()),
                String.valueOf(oauth.getScopes()), String.valueOf(oauth.getClientAuthMethod()), String.valueOf(oauth.getClientAssertionAlgorithm()),
                String.valueOf(oauth.getClientSecret()),
                String.valueOf(oauth.getPrivateKey()), String.valueOf(oauth.getPrivateKeyId()), String.valueOf(oauth.getCertificateThumbprint()));
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(joined.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private static void requireServiceIdentity(ConnectionConfiguration connection, String clientId, String tokenUrl, String scope) {
        String name = connection.getName();
        if (connection.getBinding() != Binding.SERVICE || connection.getAuthType() == null || !connection.getAuthType().isServiceAccount()
                || connection.getOauth() == null) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + name + "' must be a SERVICE-bound OAUTH2_CLIENT_CREDENTIALS or OAUTH2_JWT_BEARER connection.");
        }
        String actualClientId = connection.getOauth().getClientId();
        if (clientId == null || actualClientId == null || !clientId.trim().equalsIgnoreCase(actualClientId.trim())) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + name + "' has oauth.clientId '" + actualClientId + "', but the integration declares application id '"
                            + clientId + "'. They must be the same app registration.");
        }
        if (tokenUrl != null && !sameEndpoint(tokenUrl, connection.getOauth().getTokenUrl())) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + name + "' must have oauth.tokenUrl " + tokenUrl + " (found " + connection.getOauth().getTokenUrl() + ").");
        }
        List<String> scopes = connection.getOauth().getScopes();
        if (scope != null && (scopes == null || !scopes.contains(scope))) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + name + "' must request the scope " + scope + ".");
        }
    }

    private static boolean sameEndpoint(String expected, String actual) {
        if (actual == null) {
            return false;
        }
        String a = expected.trim();
        String b = actual.trim();
        while (a.endsWith("/")) {
            a = a.substring(0, a.length() - 1);
        }
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return a.equalsIgnoreCase(b);
    }

    private static void requireBareTokenAvailable(ConnectionConfiguration connection) {
        AuthType authType = connection.getAuthType();
        boolean oauth = authType != null && authType.isOAuth();
        if (!oauth || connection.getBinding() == Binding.CALLER_SUPPLIED) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is " + authType
                            + (connection.getBinding() == Binding.CALLER_SUPPLIED ? " / CALLER_SUPPLIED" : "")
                            + ", which resolves to a header value, not an OAuth access token. A bare token (for example for "
                            + "IMAP/SMTP XOAUTH2) needs an OAUTH2_CLIENT_CREDENTIALS, OAUTH2_JWT_BEARER or OAUTH2_AUTHORIZATION_CODE connection.");
        }
    }

    /**
     * Resolves the credential for a <em>discovery</em> request — one whose result
     * is shared, not served to the user who happened to trigger it.
     * <p>
     * The MCP {@code initialize} handshake and {@code tools/list} run once per
     * cached client and their outcome is reused by every conversation that follows.
     * Sending one user's credential there would pin that user's session, and their
     * permissions, onto everybody after them.
     * <p>
     * That is a reason to withhold a {@link Binding#PER_USER} grant (and, for the
     * same reason, a {@link Binding#CALLER_SUPPLIED} one). It was mistakenly
     * applied to <em>every</em> binding, and the consequence was that a
     * connection-bound MCP server registered ZERO tools: discovery went out
     * unauthenticated, the server answered 401, and the failure surfaced as an
     * agent that silently had no tools. A {@link Binding#SERVICE} grant is the same
     * credential for everyone by definition, so there is nothing to leak and every
     * reason to send it.
     *
     * @return the credential, or empty when the connection is {@code PER_USER} or
     *         {@code CALLER_SUPPLIED} (see {@link #isWithheldFromDiscovery}) and
     *         genuinely has nothing a shared session may carry — the caller sends
     *         the request unauthenticated and lets the server decide
     * @throws ConnectionException
     *             if any other connection cannot be resolved; a discovery failure
     *             must be loud, not another silent empty tool list
     */
    public Optional<ResolvedCredential> resolveForDiscovery(String reference, URI targetUrl, SecretAccess access) {
        // Read the binding without resolving. An unknown name falls through to
        // resolve(), which throws NOT_FOUND and counts it — swallowing it here would
        // reintroduce the empty-tool-list-with-no-explanation failure by a new route.
        Binding binding = bindingOf(reference).orElse(null);
        // CALLER_SUPPLIED is withheld from discovery for exactly the reason PER_USER
        // is: the handshake's result is cached and replayed for every conversation
        // that follows, so whichever caller happened to trigger it would pin their
        // credential — and their permissions — onto everybody after them.
        if (isWithheldFromDiscovery(binding)) {
            return Optional.empty();
        }
        return Optional.of(resolve(reference, targetUrl, null, access));
    }

    /**
     * What {@link #resolveBoundForDiscovery} returns: the credential, empty when
     * withheld from discovery, with the {@link #bindingFingerprint} of the one
     * connection document it was resolved from.
     */
    public record DiscoveryCredential(Optional<ResolvedCredential> credential, String bindingFingerprint) {
    }

    /**
     * {@link #resolveForDiscovery}, from ONE read of the connection, together with
     * that document's {@link #bindingFingerprint}. For a cache keyed on the
     * binding: a fingerprint read before or after the resolution may belong to
     * another document than the one the credential came from, when the connection
     * was rebound (and perhaps rebound back) in between, so a result fetched with
     * one binding could be cached, or served, as another's (#1179).
     *
     * <p>
     * The fingerprint and the credential are read through one expansion of the
     * document's {@code ${vars:…}}, so the credential sent is the one the
     * fingerprint names even when a variable is repointed, and pointed back, while
     * it is resolved; an OAuth token is obtained for that expansion's client
     * credential ({@link #pinClientCredential}).
     *
     * @throws ConnectionException
     *             as {@link #resolveForDiscovery}
     */
    public DiscoveryCredential resolveBoundForDiscovery(String reference, URI targetUrl, SecretAccess access) {
        return resolveBoundForDiscovery(reference, targetUrl, access, null);
    }

    /**
     * {@link #resolveBoundForDiscovery(String, URI, SecretAccess)} for a request
     * whose grant was checked on the connection document fingerprinted
     * {@code expectedBinding} ({@link #requireGrantedBinding}): a document rebound
     * since that check is refused before its credential is resolved, so the
     * credential of a binding the asking agent's grant never covered is not sent at
     * all, rather than sent and its answer discarded (#1179).
     *
     * @param expectedBinding
     *            the fingerprint the grant was checked on, or {@code null} to skip
     *            the comparison
     * @throws ConnectionException
     *             {@code SECRET_CHANGING} when the connection was rebound since the
     *             check, otherwise as {@link #resolveForDiscovery}
     */
    public DiscoveryCredential resolveBoundForDiscovery(String reference, URI targetUrl, SecretAccess access, String expectedBinding) {
        ConnectionConfiguration connection = load(reference);
        // One expansion of the document's ${vars:…} for the fingerprint and for the
        // credential: what is sent is what the fingerprint names, whatever a variable
        // does meanwhile (#1179).
        Expansion expansion = new Expansion();
        if (expectedBinding != null) {
            requireUnchanged(expectedBinding, connection, expansion, reference);
        }
        String fingerprint = fingerprintOf(connection, expansion);
        Optional<ResolvedCredential> credential;
        if (isWithheldFromDiscovery(connection.getBinding())) {
            credential = Optional.empty();
        } else {
            credential = Optional.of(resolveLoaded(connection, expansion, true, targetUrl, null, access));
        }
        return new DiscoveryCredential(credential, fingerprint);
    }

    /**
     * {@link #resolve} for a call whose grant was checked on the connection
     * document fingerprinted {@code expectedBinding}
     * ({@link #requireGrantedBinding}): the document is read once, and one rebound
     * since that check is refused before its credential is resolved, so the call
     * carries exactly the binding the check (and anything keyed on it, such as a
     * result cache partition) covered (#1179). The credential is read through the
     * expansion the fingerprint was compared on.
     *
     * @param expectedBinding
     *            the fingerprint the grant was checked on, or {@code null} to skip
     *            the comparison
     * @throws ConnectionException
     *             {@code SECRET_CHANGING} when the connection was rebound since the
     *             check, otherwise as {@link #resolve}
     */
    public ResolvedCredential resolveBound(String reference, URI targetUrl, String principalOverride, SecretAccess access,
                                           String expectedBinding) {
        ConnectionConfiguration connection = load(reference);
        Expansion expansion = new Expansion();
        if (expectedBinding != null) {
            requireUnchanged(expectedBinding, connection, expansion, reference);
        }
        return resolveLoaded(connection, expansion, expectedBinding != null, targetUrl, principalOverride, access);
    }

    /** One registry read of {@code reference}, a failure counted. */
    private ConnectionConfiguration load(String reference) {
        try {
            return connectionRegistry.require(ConnectionReference.parse(reference));
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
    }

    /**
     * Whether a connection of this binding contributes nothing to a shared, cached
     * session.
     */
    public static boolean isWithheldFromDiscovery(Binding binding) {
        return binding == Binding.PER_USER || binding == Binding.CALLER_SUPPLIED;
    }

    /**
     * The binding a reference names, without resolving anything — so a caller that
     * was handed nothing by {@link #resolveForDiscovery} can say <em>why</em> in
     * its own log line, naming the actual binding rather than guessing
     * {@code PER_USER}.
     *
     * @return the binding, or empty when no connection of that name exists
     * @throws ConnectionException
     *             when the registry could not be read at all — counted as a lookup
     *             failure, exactly as {@link #resolve} counts it, so a store outage
     *             on the discovery path does not present as a flat dashboard
     */
    public Optional<Binding> bindingOf(String reference) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        try {
            return connectionRegistry.find(parsed).map(ConnectionConfiguration::getBinding);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
    }

    /**
     * The auth type a reference names, without resolving anything — so a mail
     * client can choose between {@link #resolveBasicLogin} and
     * {@link #resolveAccessToken} without provoking a refusal first.
     *
     * @return the auth type, or empty when no connection of that name exists
     */
    public Optional<AuthType> authTypeOf(String reference) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        try {
            return connectionRegistry.find(parsed).map(ConnectionConfiguration::getAuthType);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
    }

    /**
     * Refuses {@code access} when a vault secret behind the connection
     * {@code reference} names has a grant that does not admit it, without resolving
     * anything. For a caller that keeps a client authenticated with the connection
     * in a cache of its own (an MCP session, an A2A agent card) and so must check
     * before its own lookup.
     *
     * @throws ConnectionException
     *             {@code SECRET_NOT_GRANTED} when refused, {@code NOT_FOUND} when
     *             there is no such connection
     */
    public void requireGranted(String reference, SecretAccess access) {
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(ConnectionReference.parse(reference));
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        requireCredentialsGranted(connection, access);
    }

    /**
     * {@link #requireGranted} that also returns the {@link #bindingFingerprint} of
     * the very document it checked: one read for both, so a cache keyed on the
     * fingerprint never holds an entry for a binding other than the one whose grant
     * was checked. For the MCP session, whose cached tool list and client are keyed
     * on it and whose handshake sends only that binding's credential
     * ({@link #resolveForDiscovery(String, URI, SecretAccess, String)}), and for
     * the A2A agent card, compared with the binding the card was fetched with
     * ({@link #resolveBoundForDiscovery}) (#1179).
     *
     * @return the fingerprint of the checked connection; key material, so digest it
     *         and never log it
     * @throws ConnectionException
     *             {@code SECRET_NOT_GRANTED} when refused, {@code NOT_FOUND} when
     *             there is no such connection
     */
    public String requireGrantedBinding(String reference, SecretAccess access) {
        ConnectionConfiguration connection = load(reference);
        // The fingerprint and the grant check read one expansion of the document's
        // ${vars:…}: expanded twice, a variable repointed and pointed back in between
        // would key a cache on a secret the check never read (#1179).
        Expansion expansion = new Expansion();
        String fingerprint = fingerprintOf(connection, expansion);
        requireCredentialsGranted(connection, expansion, access);
        return fingerprint;
    }

    /**
     * Refuses a connection whose fingerprint, read through {@code expansion}, is
     * not {@code expected}: the connection, or a {@code ${vars:…}} it names, was
     * rebound since the session's grant was checked. The credential is then
     * resolved through the same expansion, so no later read of a variable can put
     * another credential behind the fingerprint compared here.
     */
    private void requireUnchanged(String expected, ConnectionConfiguration connection, Expansion expansion, String reference) {
        if (!expected.equals(fingerprintOf(connection, expansion))) {
            throw new ConnectionException(ConnectionException.Reason.SECRET_CHANGING, "The connection " + reference
                    + " was rebound after its grant was checked for this session, so its new credential is not sent. The next "
                    + "discovery checks the new binding.");
        }
    }

    /**
     * {@link #resolveForDiscovery(String, URI, SecretAccess)} for a session whose
     * grant was checked on the connection document fingerprinted
     * {@code expectedBinding} ({@link #requireGrantedBinding}): the binding is read
     * from the same single load the credential is resolved from, and a document
     * rebound since that check is refused rather than sent, so a credential the
     * requesting agent's grant never covered cannot reach the handshake (#1179).
     *
     * @param expectedBinding
     *            the fingerprint the session was checked under, or {@code null} to
     *            skip the comparison
     * @throws ConnectionException
     *             {@code SECRET_CHANGING} when the connection was rebound since the
     *             check (the next discovery checks the new binding), and otherwise
     *             as {@link #resolveForDiscovery(String, URI, SecretAccess)}
     */
    public Optional<ResolvedCredential> resolveForDiscovery(String reference, URI targetUrl, SecretAccess access, String expectedBinding) {
        return resolveForDiscovery(reference, targetUrl, access, expectedBinding, null);
    }

    /**
     * {@link #resolveForDiscovery(String, URI, SecretAccess, String)} that also
     * reads the grant of {@code grantedTo}, the agent whose check produced
     * {@code expectedBinding}, on the document the credential is resolved from. The
     * fingerprint binds the connection and the references behind it, not the vault
     * grant in force: a grant narrowed after the check leaves it unchanged, and
     * {@code access} (a session's, outside agent grants) would send the credential
     * anyway. A connection withheld from discovery is still sent unauthenticated,
     * with no grant read.
     *
     * @param grantedTo
     *            the access to check, or {@code null} for none
     * @throws ConnectionException
     *             {@code SECRET_NOT_GRANTED} when {@code grantedTo} is no longer
     *             admitted
     */
    public Optional<ResolvedCredential> resolveForDiscovery(String reference, URI targetUrl, SecretAccess access, String expectedBinding,
                                                            SecretAccess grantedTo) {
        ConnectionConfiguration connection = load(reference);
        Expansion expansion = new Expansion();
        if (expectedBinding != null) {
            requireUnchanged(expectedBinding, connection, expansion, reference);
        }
        if (connection != null && isWithheldFromDiscovery(connection.getBinding())) {
            return Optional.empty();
        }
        if (grantedTo != null) {
            requireCredentialsGranted(connection, expansion, grantedTo);
        }
        // Through the expansion just compared: the credential is the one the checked
        // fingerprint names, not whatever a variable holds by the time it is read.
        return Optional.of(resolveLoaded(connection, expansion, expectedBinding != null, targetUrl, null, access));
    }

    /**
     * Refuses {@code access} when any vault secret behind {@code connection}'s
     * credential has a grant that does not admit it.
     * <p>
     * Read before anything is resolved or looked up, because two of the auth types
     * never reach the vault on a warm path: an OAuth access token is served from
     * the grant store, minted with a client secret that was resolved once, possibly
     * for another agent. Checking only where a secret is decrypted would let a
     * cached token stand in for a secret the asking agent is not granted (#1179).
     * The fields checked are the ones the auth type sends, as dispatch selects
     * them: a stale field the type does not use carries no reference that matters.
     */
    private void requireCredentialsGranted(ConnectionConfiguration connection, SecretAccess access) {
        requireCredentialsGranted(connection, new Expansion(), access);
    }

    /**
     * {@link #requireCredentialsGranted(ConnectionConfiguration, SecretAccess)}
     * over {@code expansion}.
     */
    private void requireCredentialsGranted(ConnectionConfiguration connection, Expansion expansion, SecretAccess access) {
        if (connection == null) {
            return; // nothing to check: the lookup that follows fails on its own
        }
        StaticAuth staticAuth = connection.getStaticAuth();
        AuthType type = connection.getAuthType();
        if (staticAuth != null) {
            // Only the fields the auth type sends: a passwordRef retained on a STATIC
            // connection is never resolved, so it must not refuse an agent granted the
            // valueTemplate's secret. An unset type checks every field.
            if (type == null || type == AuthType.STATIC) {
                requireFieldGranted(staticAuth.getValueTemplate(), expansion, access, connection, "credential");
            }
            if (type == null || type == AuthType.BASIC) {
                requireFieldGranted(staticAuth.getUsername(), expansion, access, connection, "username");
                requireFieldGranted(staticAuth.getPasswordRef(), expansion, access, connection, "password");
            }
        }
        if (mintsTokens(connection)) {
            // The client secret, or for a JWT bearer connection the private key that
            // signs its assertion: whichever mints the token this agent is handed.
            requireMintingCredentialGranted(connection, expansion, access);
        }
    }

    private void requireFieldGranted(String template, Expansion expansion, SecretAccess access, ConnectionConfiguration connection,
                                     String what) {
        credentialReferenceResolver.requireGrantedExpanded(template, expansion.of(template), access, connection.getName(), what);
    }

    /**
     * Whether {@code connection}'s OAuth block mints the tokens it hands out: an
     * OAuth auth type, or an unset one (checked as if it did). A block retained on
     * a STATIC or BASIC connection after its type changed mints nothing, since
     * every token path refuses a non-OAuth type, so its client credential must not
     * refuse an agent granted the credential the connection does send, just as a
     * retained {@code passwordRef} does not on a STATIC connection.
     */
    private static boolean mintsTokens(ConnectionConfiguration connection) {
        AuthType type = connection.getAuthType();
        return connection.getOauth() != null && (type == null || type.isOAuth());
    }

    /**
     * The grant check of the credential that mints a connection's OAuth tokens. For
     * an OAuth auth type that credential must name one vault secret: a token is
     * served from the grant store without it being resolved again, so a check over
     * a credential that names none would pass for any agent (#1179). A connection
     * whose type is unset keeps the plain check; one retained on a STATIC or BASIC
     * connection is not checked at all (see {@link #mintsTokens}).
     */
    private void requireMintingCredentialGranted(ConnectionConfiguration connection, Expansion expansion, SecretAccess access) {
        AuthType authType = connection.getAuthType();
        String credential = connection.getOauth().clientCredentialReference(authType);
        String what = connection.getOauth().clientCredentialDescription(authType);
        if (authType != null && authType.isOAuth()) {
            credentialReferenceResolver.requireGrantedVaultBackedExpanded(credential, expansion.of(credential), access, connection.getName(),
                    what);
        } else {
            credentialReferenceResolver.requireGrantedExpanded(credential, expansion.of(credential), access, connection.getName(), what);
        }
    }

    /**
     * {@code connection} as an OAuth token is obtained for it, with the client
     * credential that {@code expansion} read: a copy whose client secret (or
     * private key) is that expansion, so the token service, which resolves the
     * credential itself, mints and binds the token for the very secret the
     * fingerprint names rather than for whatever the variable holds by then
     * (#1179). The connection itself when it mints nothing or its credential names
     * no variable. The registry's document is never changed.
     *
     * @throws ConnectionException
     *             {@code INVALID_CONFIGURATION} when the credential's variable does
     *             not expand to exactly one vault reference, which the token
     *             service refuses anyway
     */
    private ConnectionConfiguration pinClientCredential(ConnectionConfiguration connection, Expansion expansion) {
        if (connection == null || !mintsTokens(connection)) {
            return connection;
        }
        AuthType authType = connection.getAuthType();
        OAuthConfig oauth = connection.getOauth();
        String template = oauth.clientCredentialReference(authType);
        if (template == null || !template.contains("${vars:")) {
            return connection; // nothing a later read could expand differently
        }
        // A variable left unexpanded (missing) is refused here too: passed on, the
        // token service would expand it again and might read a value the fingerprint
        // never named.
        String expanded = expansion.of(template);
        credentialReferenceResolver.requireVaultBackedExpansion(template, expanded, connection.getName(),
                oauth.clientCredentialDescription(authType));
        OAuthConfig pinnedOAuth = copyOf(oauth);
        if (oauth.signsWithPrivateKey(authType)) {
            pinnedOAuth.setPrivateKey(expanded);
            // The token service signs with the expansion but compares the connection
            // with the stored document: the identity stays the key as it was written.
            pinnedOAuth.pinIdentityPrivateKey(oauth.identityPrivateKey());
        } else {
            pinnedOAuth.setClientSecret(expanded);
        }
        ConnectionConfiguration pinned = copyOf(connection);
        pinned.setOauth(pinnedOAuth);
        return pinned;
    }

    /** A shallow copy of every field of {@code source}. */
    static ConnectionConfiguration copyOf(ConnectionConfiguration source) {
        var copy = new ConnectionConfiguration();
        copy.setName(source.getName());
        copy.setTenantId(source.getTenantId());
        copy.setDescription(source.getDescription());
        copy.setAuthType(source.getAuthType());
        copy.setBinding(source.getBinding());
        copy.setAllowUnverifiedPrincipal(source.isAllowUnverifiedPrincipal());
        copy.setStaticAuth(source.getStaticAuth());
        copy.setOauth(source.getOauth());
        copy.setSmimeSigning(source.getSmimeSigning());
        copy.setBaseUrlAllowlist(source.getBaseUrlAllowlist());
        copy.setTimeoutMs(source.getTimeoutMs());
        return copy;
    }

    /** A shallow copy of every field of {@code source}. */
    static OAuthConfig copyOf(OAuthConfig source) {
        var copy = new OAuthConfig();
        copy.setAuthorizationUrl(source.getAuthorizationUrl());
        copy.setTokenUrl(source.getTokenUrl());
        copy.setClientId(source.getClientId());
        copy.setClientSecret(source.getClientSecret());
        copy.setScopes(source.getScopes());
        copy.setExtraAuthParams(source.getExtraAuthParams());
        copy.setUsePkce(source.isUsePkce());
        copy.setClientAuthMethod(source.getClientAuthMethod());
        copy.setDiscoveryUrl(source.getDiscoveryUrl());
        copy.setPrivateKey(source.getPrivateKey());
        copy.pinIdentityPrivateKey(source.identityPrivateKey() == source.getPrivateKey() ? null : source.identityPrivateKey());
        copy.setPrivateKeyId(source.getPrivateKeyId());
        copy.setAudience(source.getAudience());
        copy.setCertificateThumbprint(source.getCertificateThumbprint());
        copy.setCertificateThumbprintHeader(source.getCertificateThumbprintHeader());
        copy.setClientAssertionAlgorithm(source.getClientAssertionAlgorithm());
        copy.setAccountCheck(source.getAccountCheck());
        return copy;
    }

    /**
     * Reads the grant of the credential that mints an OAuth token again, after the
     * token supplier returned and before the token leaves this class.
     * <p>
     * The check before the lookup reads the client credential's {@code ${vars:…}}
     * expansion as it was then; a mint resolves it again, outside agent grants,
     * since one mint is shared by every agent asking at once. A variable repointed
     * in between would otherwise hand the asking agent a token minted from a secret
     * its grant leaves out. Read after the supplier, the expansion is the one the
     * mint used or a later one, so the token is released only for a credential the
     * agent is granted (#1179). A no-op for a connection that mints no OAuth token.
     * <p>
     * The grant check reads the credential the connection names now, which by
     * itself does not establish which credential minted the token: a variable
     * repointed during the acquisition and pointed back before this check would
     * pass it with a token from the other secret. So the token's own credential
     * binding (the fingerprint of reference, revision and grant it was obtained
     * under, {@code tokenBinding}) must also be the fingerprint of the expansion
     * this check read; see
     * {@link CredentialReferenceResolver#requireGrantedVaultBackedFor}. Together
     * the two release a token only to an agent granted the credential that actually
     * minted it.
     */
    private void requireMintingCredentialStillGranted(ConnectionConfiguration connection, SecretAccess access, String tokenBinding) {
        if (!mintsTokens(connection) || access == null || !access.checksGrant()) {
            return;
        }
        AuthType authType = connection.getAuthType();
        if (authType != null && authType.isOAuth()) {
            credentialReferenceResolver.requireGrantedVaultBackedFor(connection.getOauth().clientCredentialReference(authType), access,
                    connection.getName(), connection.getOauth().clientCredentialDescription(authType), tokenBinding);
        } else {
            // A fresh expansion: this check exists to read the credential again.
            requireMintingCredentialGranted(connection, new Expansion(), access);
        }
    }

    /**
     * Acquisitions {@link #acquireToken} makes before a changing credential is
     * reported.
     */
    private static final int TOKEN_ATTEMPTS = 2;

    /**
     * An OAuth access token for {@code principal}, released only to an agent
     * granted the credential that minted it (see
     * {@link #requireMintingCredentialStillGranted}). A token minted under a
     * credential that changed during the acquisition is withheld and acquired
     * again: the supplier renews a token whose credential is no longer the current
     * one. A credential that keeps changing is a transient failure.
     */
    private String acquireToken(ConnectionConfiguration connection, String principal, SecretAccess access) {
        return acquireToken(connection, principal, access, false);
    }

    /**
     * {@link #acquireToken(ConnectionConfiguration, String, SecretAccess)}, and,
     * when {@code pinned}, a token is released only if it was minted with the
     * client credential {@code connection} pins ({@link #pinClientCredential}),
     * whether or not the agent grant is checked: see
     * {@link #requireMintedWithPinnedCredential}.
     */
    private String acquireToken(ConnectionConfiguration connection, String principal, SecretAccess access, boolean pinned) {
        for (int attempt = 1;; attempt++) {
            AccessTokenSupplier.BoundAccessToken token = accessTokenSupplier.boundAccessToken(connection, principal);
            try {
                if (pinned) {
                    requireMintedWithPinnedCredential(connection, token);
                }
                requireMintingCredentialStillGranted(connection, access, token == null ? null : token.credentialBinding());
                return token == null ? null : token.value();
            } catch (CredentialReferenceResolver.CredentialNotTheTokens e) {
                if (attempt >= TOKEN_ATTEMPTS) {
                    throw e;
                }
            }
        }
    }

    /**
     * Refuses a token that was not minted with the client credential a pinned
     * resolution named. The token service joins concurrent acquisitions for one
     * connection and principal into one flight, whatever client credential each
     * caller pinned, so a joiner can be handed a token the leader minted with
     * another credential: one a cache keyed on the joiner's fingerprint must not
     * hold. The grant check after the acquisition compares the same binding, but
     * only for an access the grant governs, under {@code enforce}; a pinned
     * resolution outside agent grants (A2A and MCP discovery) is held to it here.
     * <p>
     * Thrown as {@link CredentialReferenceResolver.CredentialNotTheTokens}, so
     * {@link #acquireToken} acquires again: the token service then finds the stored
     * grant bound to another credential than the one this connection names, and
     * renews it under this one. A credential that keeps losing to another fails
     * closed. Only a credential that binds nothing on <em>either</em> side (it
     * names no vault secret, or the vault is not available, and the token carries
     * no binding either) is not compared: a token that carries a binding when the
     * pinned credential has none now (its secret was deleted, or its reference is
     * reserved) was minted with some other credential, and is refused like any
     * other mismatch (#1179). So is one whose pinned credential cannot be bound
     * because the vault is unavailable: a pinned discovery then fails closed until
     * the vault is back, rather than sending a token it cannot tie to the pin.
     */
    private void requireMintedWithPinnedCredential(ConnectionConfiguration connection, AccessTokenSupplier.BoundAccessToken token) {
        if (!mintsTokens(connection)) {
            return;
        }
        AuthType authType = connection.getAuthType();
        if (authType == null || !authType.isOAuth()) {
            return;
        }
        String template = connection.getOauth().clientCredentialReference(authType);
        String what = connection.getOauth().clientCredentialDescription(authType);
        String expected = credentialReferenceResolver.credentialBinding(template, connection.getName(), what, false);
        String minted = token == null ? null : token.credentialBinding();
        if (expected == null && minted == null) {
            return; // binds nothing on either side
        }
        if ((expected != null && expected.equals(minted))
                || (minted != null && minted.equals(credentialReferenceResolver.credentialBinding(template, connection.getName(), what, true)))) {
            return;
        }
        throw new CredentialReferenceResolver.CredentialNotTheTokens("The access token of connection '" + connection.getName()
                + "' was not obtained with the " + what + " this request is bound to: a concurrent acquisition with another credential "
                + "answered it. It is not used; the next request obtains one under the current credential.");
    }

    private ResolvedCredential resolveCredential(ConnectionConfiguration connection, Expansion expansion, boolean pinned,
                                                 String principalOverride, URI targetUrl, SecretAccess access) {
        // Binding decides before authType does: CALLER_SUPPLIED is always STATIC, but
        // its value comes from the turn rather than from the document, so it must not
        // reach the STATIC branch below — that one resolves a valueTemplate this
        // connection is forbidden to have.
        if (connection.getBinding() == Binding.CALLER_SUPPLIED) {
            return callerSuppliedCredential(connection);
        }
        return switch (connection.getAuthType()) {
            // The two whose vault plaintext goes to targetUrl itself: the secrets
            // behind them are held to their own allowedHosts as well as to the
            // connection's baseUrlAllowlist. An OAuth access token is not a vault
            // secret; its client secret goes to the token endpoint, not here.
            case STATIC -> staticCredential(connection, expansion, targetUrl, access);
            case BASIC -> basicCredential(connection, expansion, targetUrl, access);
            case OAUTH2_CLIENT_CREDENTIALS, OAUTH2_AUTHORIZATION_CODE, OAUTH2_JWT_BEARER ->
                oauthCredential(connection, principalOverride, access, pinned);
            // A signing key is never a header value: resolving one here would put the
            // private key into an outbound request.
            case SMIME_SIGNING -> throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is SMIME_SIGNING: it holds a mail signing certificate, which only an email "
                            + "integration's transport may use (emailControl.smime.connection). It cannot authenticate an HTTP, MCP or "
                            + "mail login.");
        };
    }

    /**
     * The certificate and key material of an {@code SMIME_SIGNING} connection, as
     * resolved from the vault. {@link #toString()} prints neither value.
     *
     * @param certificate
     *            a base64 PKCS#12 keystore, or PEM text with the key and chain
     * @param password
     *            the keystore or key password, or null
     */
    public record SmimeMaterial(String connectionName, String certificate, String password) {
        @Override
        public String toString() {
            return "SmimeMaterial[connection=" + connectionName + "]";
        }
    }

    /**
     * Resolves the signing material of an {@code SMIME_SIGNING} connection for mail
     * submitted to {@code smtpOrigin} — the one path that may resolve this type.
     * The connection's {@code baseUrlAllowlist} must name that SMTP origin, and the
     * vault secrets behind it are held to their own {@code allowedHosts} with the
     * relay as the destination, exactly as a mail login's password is.
     *
     * @param access
     *            on whose behalf the material is resolved, checked against the
     *            secrets' grants as on every other resolve path; the email channel
     *            passes {@link SecretAccess#outsideAgentGrants}
     * @throws ConnectionException
     *             on every failure; never returns null
     */
    public SmimeMaterial resolveSmimeSigning(String reference, URI smtpOrigin, SecretAccess access) {
        ConnectionReference parsed = ConnectionReference.parse(reference);
        ConnectionConfiguration connection;
        try {
            connection = connectionRegistry.require(parsed);
        } catch (ConnectionException e) {
            countLookupFailure(e);
            throw e;
        }
        Timer.Sample sample = meterRegistry == null ? null : Timer.start(meterRegistry);
        try {
            requireSmimeSigning(connection);
            requireTargetAllowed(connection, smtpOrigin);
            var smime = connection.getSmimeSigning();
            String destination = smtpOrigin.toString();
            String certificate = credentialReferenceResolver.resolveVaultBackedFor(smime.getCertificate(), destination, connection.getName(),
                    "smimeSigning.certificate", access);
            String password = smime.getPassword() == null || smime.getPassword().isBlank()
                    ? null
                    : credentialReferenceResolver.resolveVaultBackedFor(smime.getPassword(), destination, connection.getName(),
                            "smimeSigning.password", access);
            record(connection, "success", sample);
            return new SmimeMaterial(connection.getName(), certificate, password);
        } catch (ConnectionException e) {
            record(connection, e.getReason().name().toLowerCase(Locale.ROOT), sample);
            throw e;
        }
    }

    /**
     * Save-time check of a signing connection, without resolving any secret: it
     * exists, is {@code SMIME_SIGNING} with a certificate reference, and its
     * {@code baseUrlAllowlist} names {@code smtpOrigin}.
     *
     * @throws ConnectionException
     *             naming the rule that failed
     */
    public void requireSmimeSigningTarget(String reference, URI smtpOrigin) {
        ConnectionConfiguration connection = connectionRegistry.require(ConnectionReference.parse(reference));
        requireSmimeSigning(connection);
        requireTargetAllowed(connection, smtpOrigin);
    }

    private static void requireSmimeSigning(ConnectionConfiguration connection) {
        if (connection.getAuthType() != AuthType.SMIME_SIGNING) {
            throw new ConnectionException(ConnectionException.Reason.UNSUPPORTED_PLACEMENT,
                    "Connection '" + connection.getName() + "' is " + connection.getAuthType() + ", not SMIME_SIGNING, so it holds no mail "
                            + "signing certificate.");
        }
        if (connection.getSmimeSigning() == null || connection.getSmimeSigning().getCertificate() == null
                || connection.getSmimeSigning().getCertificate().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is SMIME_SIGNING but has no smimeSigning.certificate. Re-save the connection "
                            + "to apply the current validation rules.");
        }
    }

    /**
     * The STATIC header, guarded the way the CALLER_SUPPLIED branch is.
     * <p>
     * The registry serves cached documents and never re-runs {@code validate()}, so
     * a document written before the validation rules existed — or straight into the
     * store — can lack {@code staticAuth} entirely. Dereferenced unguarded that was
     * an NPE, which is not a {@link ConnectionException}: the MCP manager's failure
     * classifier could not recognise it as a credential problem and fed it to the
     * circuit breaker, which then told the operator the server was down and
     * suppressed discovery for everybody configured against it.
     */
    private ResolvedCredential staticCredential(ConnectionConfiguration connection, Expansion expansion, URI targetUrl, SecretAccess access) {
        StaticAuth staticAuth = requireStaticAuth(connection, "STATIC");
        if (staticAuth.getValueTemplate() == null || staticAuth.getValueTemplate().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is STATIC but has no staticAuth.valueTemplate, so there is no credential to "
                            + "send. Re-save the connection to apply the current validation rules.");
        }
        return new ResolvedCredential(staticAuth.getHeaderName(),
                resolveReferences(staticAuth.getValueTemplate(), expansion, connection, targetUrl, access));
    }

    private static StaticAuth requireStaticAuth(ConnectionConfiguration connection, String authType) {
        StaticAuth staticAuth = connection.getStaticAuth();
        if (staticAuth == null || staticAuth.getHeaderName() == null || staticAuth.getHeaderName().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is " + authType + " but names no staticAuth.headerName, so there is no "
                            + "header to send the credential in. Re-save the connection to apply the current validation rules.");
        }
        return staticAuth;
    }

    /**
     * The credential the caller attached to this request, for a connection whose
     * whole point is that EDDI stores nothing.
     * <p>
     * Fails closed when there is none. The tempting alternative — send the call
     * unauthenticated and let the target answer — produces a 401 from a third party
     * with nothing anywhere naming the cause, which is the same failure mode the
     * missing-grant path was fixed for in {@code oauthCredential}.
     * <p>
     * The message distinguishes the two ways this happens, because the fix differs
     * and neither is visible from the other end: a turn that never carried the
     * credential (the calling system did not attach it) and a HITL resume that did
     * not carry it again (the credential lives for one request, and the resume is a
     * new one — see {@code docs/connections.md}).
     */
    private ResolvedCredential callerSuppliedCredential(ConnectionConfiguration connection) {
        // The registry serves cached documents and does not re-run validate(), so the
        // save-time rules are not a guarantee at this point: a document written before
        // those rules existed, or straight into the store, can still arrive here with
        // no staticAuth at all. Left unguarded that is an NPE, which reaches the caller
        // as a 500 saying nothing — where the document really is the problem and
        // INVALID_CONFIGURATION says so.
        if (connection.getStaticAuth() == null || connection.getStaticAuth().getHeaderName() == null
                || connection.getStaticAuth().getHeaderName().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is CALLER_SUPPLIED but names no staticAuth.headerName, so there is no "
                            + "header to send the caller's credential in. Re-save the connection to apply the current validation rules.");
        }
        // Before anything about a missing header: attaching one would not help.
        if (TeamLibraryEnvironment.refusesPersonalCredentials(teamLibraryEnvironment,
                resolutionPrincipalContext == null ? null : resolutionPrincipalContext.current())) {
            throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                    "Connection '" + connection.getName() + "' uses the credential that came with a person's own request (CALLER_SUPPLIED), "
                            + "and other people take part in this discussion: that credential is not used on what others wrote, nor is what "
                            + "it opens shown to them. That person can ask for this in a private chat with the agent; an administrator can "
                            + "bind the connection to a service account if the whole team should use it.");
        }
        CallerIdentity caller = callerIdentityContext == null ? null : callerIdentityContext.current();
        String value = caller == null ? null : caller.connectionCredential(connection.getName());
        if (value == null) {
            if (!authorizationEnabled) {
                // The header may well have been sent. CallerIdentityContext.capture()
                // drops every connection credential on an anonymous request, correctly:
                // a caller that has not authenticated must not make EDDI spend a
                // credential on its behalf. With authorization disabled EVERY request is
                // anonymous, so "this request carried no credential" sends the operator
                // to check a header that is going out fine.
                throw new ConnectionException(ConnectionException.Reason.NO_CALLER_CREDENTIAL,
                        "Connection '" + connection.getName() + "' is CALLER_SUPPLIED, but this deployment cannot accept a caller-supplied "
                                + "credential: authorization.enabled=false, so no caller is authenticated and any '"
                                + CallerIdentityContext.CONNECTION_CREDENTIAL_HEADER + "' header is dropped as unauthenticated input. "
                                + "Enable OIDC (authorization.enabled=true) so the calling system is authenticated, or bind the "
                                + "connection to a SERVICE credential instead.");
            }
            if (caller != null && caller.credentialsWithheld()) {
                // The calling system may well have sent it; this turn is not allowed to use it.
                throw new ConnectionException(ConnectionException.Reason.NO_CALLER_CREDENTIAL, "Connection '" + connection.getName()
                        + "' is CALLER_SUPPLIED, but " + CallerTokenChainPolicy.WITHHELD_EXPLANATION);
            }
            throw new ConnectionException(ConnectionException.Reason.NO_CALLER_CREDENTIAL,
                    "Connection '" + connection.getName() + "' is CALLER_SUPPLIED, but this request carried no credential for it. "
                            + "The calling system must send a '" + CallerIdentityContext.CONNECTION_CREDENTIAL_HEADER + ": "
                            + connection.getName() + " <value>' header — on every request, including a "
                            + "POST /agents/{conversationId}/resume that releases an approved tool call, because the credential is "
                            + "never stored and does not survive the pause.");
        }
        return new ResolvedCredential(connection.getStaticAuth().getHeaderName(), value);
    }

    /**
     * Builds the Basic header, doing the base64 here rather than making the author
     * vault a pre-encoded blob.
     * <p>
     * That is the whole point of {@link AuthType#BASIC} existing as a type: a
     * pre-encoded {@code user:pass} cannot be rotated field by field, cannot be
     * read back to check which account it belongs to, and hides a password inside
     * something that does not look like one.
     */
    private ResolvedCredential basicCredential(ConnectionConfiguration connection, Expansion expansion, URI targetUrl, SecretAccess access) {
        StaticAuth staticAuth = requireStaticAuth(connection, "BASIC");
        // A null username would be sent as the literal "null:password" — an
        // authentication failure with no visible cause. Refused instead.
        if (staticAuth.getUsername() == null || staticAuth.getUsername().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is BASIC but has no staticAuth.username. Re-save the connection to apply the "
                            + "current validation rules.");
        }
        if (staticAuth.getPasswordRef() == null || staticAuth.getPasswordRef().isBlank()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' is BASIC but has no staticAuth.passwordRef. Re-save the connection to apply "
                            + "the current validation rules.");
        }
        credentialReferenceResolver.requireHostsAllowedExpanded(staticAuth.getUsername(), expansion.of(staticAuth.getUsername()),
                targetUrl.toString(), connection.getName(), "username");
        String password = credentialReferenceResolver.resolveVaultBackedExpanded(staticAuth.getPasswordRef(),
                expansion.of(staticAuth.getPasswordRef()), connection.getName(), "password", targetUrl, access);
        String encoded = Base64.getEncoder()
                .encodeToString((staticAuth.getUsername() + ":" + password).getBytes(StandardCharsets.UTF_8));
        return new ResolvedCredential(staticAuth.getHeaderName(), "Basic " + encoded);
    }

    private ResolvedCredential oauthCredential(ConnectionConfiguration connection, String principalOverride, SecretAccess access,
                                               boolean pinned) {
        String principal = resolvePrincipal(connection, principalOverride);
        String accessToken = acquireToken(connection, principal, access, pinned);
        return new ResolvedCredential("Authorization", BEARER + accessToken);
    }

    /**
     * Decides whose grant to use, and refuses rather than guessing.
     * <p>
     * The one input is the {@link ResolutionPrincipal} bound to this thread: the
     * owner of the conversation whose turn is executing, together with how that
     * owner's user id was established. Never the thread's {@link CallerIdentity} —
     * on a HITL resume that is the APPROVER, often an administrator by design, and
     * resolving there ran the approved call against the approver's SaaS account.
     * Never the request either, since a cached MCP client's request has no
     * conversation at all.
     * <p>
     * {@link Binding#PER_USER} needs a <em>verified</em> principal, not merely a
     * present one. {@code authorization.enabled=true} is not that proof: the
     * OpenAI-compatible {@code /v1} adapter, in api-key mode with
     * {@code trust-user-headers} (its default), believes a caller-supplied
     * {@code X-OpenWebUI-User-Id} verbatim, so a holder of the shared key can open
     * a conversation as anyone and would otherwise resolve that person's live
     * tokens. A deployment that deliberately delegates authentication to such a
     * proxy says so per connection, and says it about that connection only.
     * <p>
     * The startup guard reports the same conditions at boot but does not refuse —
     * it logs, because refusing cost a cluster its next rolling restart over one
     * config document. This is where the refusal actually happens.
     */
    private String resolvePrincipal(ConnectionConfiguration connection, String principalOverride) {
        // Every public entry point refuses MAILBOX first; this is the backstop for one
        // added later that forgets to, so it can never resolve the service principal.
        refuseMailbox(connection, "a conversation or service credential");
        if (connection.getBinding() != Binding.PER_USER) {
            return SERVICE_PRINCIPAL;
        }
        ResolutionPrincipal principal = resolutionPrincipalContext == null ? null : resolutionPrincipalContext.current();
        if (principal == null || !principal.hasUserId()) {
            throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                    "Connection '" + connection.getName() + "' is PER_USER and no conversation principal is bound to this turn — a "
                            + "scheduled run, a trigger, or an outbound call made outside the conversation pipeline"
                            + (hasBoundCaller()
                                    ? " (a request caller IS bound here, but the caller of a request is not the owner of the conversation)"
                                    : "")
                            + ". Refusing rather than falling back to the service grant.");
        }
        // Cross-check, not a second source. The override is the conversation's own
        // userId read from template data, so it agrees with the bound principal on
        // every path that has both; a disagreement means the two disagree about
        // whose call this is, and that is never a question to answer by picking one.
        // ... except that a turn in a discussion other people take part in uses
        // nobody's own account, whoever's call it is.
        if (TeamLibraryEnvironment.refusesPersonalCredentials(teamLibraryEnvironment, principal)) {
            throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                    "Connection '" + connection.getName() + "' uses each user's own linked account (PER_USER), and other people take part "
                            + "in this discussion: the account of the person who started it is not used on what others wrote, nor shown "
                            + "to them. That person can ask for this in a private chat with the agent; an administrator can bind the "
                            + "connection to a service account if the whole team should use it.");
        }
        if (principalOverride != null && !principalOverride.isBlank() && !principalOverride.equals(principal.userId())) {
            throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                    "Connection '" + connection.getName() + "' is PER_USER and the turn's bound principal does not match the user the "
                            + "call was built for. Refusing rather than choosing one of two disagreeing identities.");
        }
        if (!principal.isVerified() && !allowsUnverifiedPrincipal(connection)) {
            throw new ConnectionException(ConnectionException.Reason.NO_VERIFIED_PRINCIPAL,
                    "Connection '" + connection.getName() + "' is PER_USER, but nothing authenticated this conversation's user id"
                            + (authorizationEnabled
                                    ? " — it was self-asserted by the surface that opened the conversation, or the conversation predates "
                                            + "provenance being recorded and must be started again."
                                    : ", because authorization.enabled=false and no identity in this deployment is verified.")
                            + " Resolving it would hand that user's tokens to whoever claimed to be them. Enable OIDC, make the connection "
                            + "SERVICE-bound, or — if a trusted proxy authenticates these users — allow an unverified principal on this "
                            + "connection deliberately.");
        }
        return principal.userId();
    }

    /**
     * Reads who takes part in a group discussion: the source the tool gates use.
     * Field-injected like {@link #resolutionPrincipalContext}; a resolver built
     * without a container has none, and a turn in a discussion then counts as read
     * by other people.
     */
    @Inject
    Instance<TeamLibraryEnvironment> teamLibraryEnvironment;

    /**
     * Whether a request identity is bound here at all.
     * <p>
     * Never an input to the decision — a request caller is not the conversation's
     * owner, which is the whole reason this class stopped reading it. It only tells
     * the refusal apart from the one raised on a scheduled run, where the answer to
     * "why is nobody here" is a completely different piece of advice.
     */
    private boolean hasBoundCaller() {
        CallerIdentity caller = callerIdentityContext == null ? null : callerIdentityContext.current();
        return caller != null;
    }

    /**
     * Whether this connection's owner has accepted that its users are authenticated
     * somewhere other than EDDI.
     * <p>
     * The escape hatch exists because delegating authentication to a front proxy is
     * a legitimate deployment, not a mistake — but it has to be stated per
     * connection, default off, so that turning it on is a decision about one
     * provider's tokens rather than a global posture.
     */
    private static boolean allowsUnverifiedPrincipal(ConnectionConfiguration connection) {
        return connection.isAllowUnverifiedPrincipal();
    }

    /**
     * The generalisation of {@code ${caller:token}}'s same-origin rule: a
     * connection names the origins its credential may reach, so a config edit
     * cannot redirect a Google token to an attacker's host.
     */
    private void requireTargetAllowed(ConnectionConfiguration connection, URI targetUrl) {
        if (targetUrl == null) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED,
                    "Connection '" + connection.getName() + "' cannot be resolved without a target URL to check against its allowlist.");
        }
        String origin = originOf(targetUrl, connection);
        List<String> allowlist = connection.getBaseUrlAllowlist();
        if (allowlist == null || allowlist.isEmpty()) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' has an empty baseUrlAllowlist, so it may not be sent anywhere.");
        }
        for (String allowed : allowlist) {
            // Canonicalised on both sides rather than string-compared: a stored
            // "https://API.Example.com/" and a target "https://api.example.com" are the
            // same origin, and a comparison that says otherwise looks like a working
            // allowlist that blocks everything.
            if (canonicalise(allowed, connection).equals(origin)) {
                requireEncryptedUnlessPermitted(connection, origin);
                return;
            }
        }
        throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "Connection '" + connection.getName() + "' may not be sent to "
                + origin + ". Add that origin to its baseUrlAllowlist if it is intended.");
    }

    /**
     * An allowlisted origin is still refused when it would carry the credential in
     * the clear to another host, unless the deployment has said that is acceptable.
     * <p>
     * Checked here as well as at the write boundary, because a document written
     * before the property existed — or imported, or written straight to the store —
     * never faced that check. Loopback is exempt: it never leaves the machine.
     */
    private void requireEncryptedUnlessPermitted(ConnectionConfiguration connection, String canonicalOrigin) {
        if (!ConnectionConfiguration.isPlaintextRemoteOrigin(canonicalOrigin)
                || (connectionsConfig != null && connectionsConfig.isAllowPlaintextRemoteOrigins())) {
            return;
        }
        throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED, "Connection '" + connection.getName() + "' may not be sent to "
                + canonicalOrigin + ": that is plaintext http to a host other than this one, so the credential would cross the network "
                + "unencrypted. The origin is on the connection's baseUrlAllowlist, but allowPlaintextRemoteOrigins is off — "
                + ConnectionsConfig.describe("allowPlaintextRemoteOrigins", ConnectionsConfig.ALLOW_PLAINTEXT_REMOTE_ORIGINS)
                + ". Use an https origin, or turn it on to accept an unencrypted credential deliberately.");
    }

    private static String originOf(URI targetUrl, ConnectionConfiguration connection) {
        if (targetUrl.getScheme() == null || targetUrl.getHost() == null) {
            throw new ConnectionException(ConnectionException.Reason.TARGET_NOT_ALLOWED,
                    "Connection '" + connection.getName() + "' was given a target that is not an absolute URL: " + targetUrl);
        }
        return ConnectionConfiguration.canonicalOrigin(targetUrl);
    }

    private static String canonicalise(String allowedOrigin, ConnectionConfiguration connection) {
        try {
            return ConnectionConfiguration.requireCanonicalAllowlistOrigin(allowedOrigin, "baseUrlAllowlist");
        } catch (IllegalArgumentException e) {
            // Stored documents predate, or bypass, the write-time validator (import,
            // a direct database write). A malformed entry must not silently match
            // nothing OR silently match everything — it is a configuration error and
            // says so.
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION,
                    "Connection '" + connection.getName() + "' has a malformed baseUrlAllowlist entry: " + e.getMessage(), e);
        }
    }

    /**
     * Resolves {@code ${vars:…}} then {@code ${vault:…}} inside a template.
     * <p>
     * Order matters and matches the rest of the codebase: a global variable may
     * expand to a vault reference, and the reverse is never intended. Every vault
     * secret the template names is checked against {@code targetUrl} first.
     */
    private String resolveReferences(String template, Expansion expansion, ConnectionConfiguration connection, URI targetUrl,
                                     SecretAccess access) {
        return credentialReferenceResolver.resolveRequiredExpanded(template, expansion.of(template), connection.getName(), "credential",
                targetUrl, access);
    }

    /**
     * Counts a failure that happened before the connection could be read, so its
     * {@code authType} and {@code binding} are genuinely unknown rather than
     * omitted.
     */
    private void countLookupFailure(ConnectionException failure) {
        countLookupFailure(failure, PURPOSE_CALL);
    }

    private void countLookupFailure(ConnectionException failure, String purpose) {
        if (meterRegistry == null) {
            return;
        }
        meterRegistry.counter("eddi.connection.resolve.count", "authType", "unknown", "binding", "unknown", "outcome",
                failure.getReason().name().toLowerCase(Locale.ROOT), "purpose", purpose).increment();
    }

    /**
     * Every emission carries {@code purpose}: a meter whose tag names differ
     * between emissions is dropped by the Prometheus registry.
     */
    private static final String PURPOSE_CALL = "call";
    private static final String PURPOSE_INGESTION = "ingestion";

    private void record(ConnectionConfiguration connection, String outcome, Timer.Sample sample) {
        record(connection, outcome, sample, PURPOSE_CALL);
    }

    private void record(ConnectionConfiguration connection, String outcome, Timer.Sample sample, String purpose) {
        if (meterRegistry == null) {
            return;
        }
        // Tags are bounded categoricals only. A connection name is author-supplied
        // and unbounded, so tagging with it would let a config author mint Micrometer
        // series without limit and publish provider names to anyone who can read
        // /q/metrics.
        String authType = connection.getAuthType() == null ? "unknown" : connection.getAuthType().name();
        String binding = connection.getBinding() == null ? "unknown" : connection.getBinding().name();
        meterRegistry.counter("eddi.connection.resolve.count", "authType", authType, "binding", binding, "outcome", outcome, "purpose", purpose)
                .increment();
        if (sample != null) {
            sample.stop(meterRegistry.timer("eddi.connection.resolve.time", "authType", authType, "binding", binding));
        }
        if ("not_connected".equals(outcome)) {
            meterRegistry.counter("eddi.connection.grant.missing.count", "binding", binding).increment();
        }
        if (LOGGER.isDebugEnabled()) {
            LOGGER.debugf("Connection '%s' resolve outcome: %s", connection.getName(), outcome);
        }
    }
}
