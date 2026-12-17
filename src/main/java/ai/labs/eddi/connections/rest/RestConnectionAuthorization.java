/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.rest;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;
import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.configs.connections.model.Binding;
import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.CredentialReferenceResolver;
import ai.labs.eddi.connections.ConnectionsConfig;
import ai.labs.eddi.connections.MailboxGrants;
import ai.labs.eddi.connections.grants.ConnectionGrant;
import ai.labs.eddi.connections.grants.IConnectionGrantStore;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.connections.oauth.CredentialEndpointAllowlist;
import ai.labs.eddi.connections.oauth.IOAuthStateStore;
import ai.labs.eddi.connections.oauth.MailboxAccountCheck;
import ai.labs.eddi.connections.oauth.OAuthState;
import ai.labs.eddi.connections.oauth.OAuthTokenClient;
import ai.labs.eddi.connections.oauth.OAuthTokenService;
import ai.labs.eddi.connections.oauth.TokenResponse;
import ai.labs.eddi.secrets.SecretAccess;
import ai.labs.eddi.secrets.SecretResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.audit.AuditLedgerService;
import ai.labs.eddi.engine.audit.model.AuditEntry;
import ai.labs.eddi.engine.mail.AddressNormalizer;
import ai.labs.eddi.engine.org.OrgBound;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.InternalServerErrorException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.NewCookie;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * The per-user grant lifecycle.
 *
 * <h3>The callback is the interesting part</h3> It is a {@code permit} path
 * because it has to be, and it is guarded by two things that must both hold: a
 * single-use, server-stored, short-TTL {@code state} that binds the tenant, the
 * connection (by resource id) and the principal, and a nonce cookie proving the
 * callback reached the browser that started the flow.
 * <p>
 * Both are needed. The state binds a principal, but the ATTACKER chooses that
 * principal: they start a flow under their own account, keep the state, and
 * send the victim the provider's consent link built around it. The victim
 * consents with their own account and the tokens are filed under the attacker's
 * principal — every field in the row exactly as intended, and the attacker
 * reading the victim's mail on their next turn. The cookie is what the attacker
 * cannot put in the victim's browser.
 * <p>
 * Four consequences follow, and all four are enforced below:
 * <ul>
 * <li>the claim is the FIRST thing that happens, as one conditional write;</li>
 * <li>identity comes from the claimed row, never from a query parameter;</li>
 * <li>the browser is told nothing that distinguishes "unknown state" from
 * "expired" from "already used" — that distinction is a state-guessing
 * oracle;</li>
 * <li>a missing or mismatched binding cookie is answered exactly as an invalid
 * state is, for the same reason.</li>
 * </ul>
 *
 * <h3>Mailbox links ride the same flow</h3> An {@code eddi-admin} links a
 * dedicated mailbox to a {@code MAILBOX}-bound connection through
 * {@link #authorizeMailbox}; its state row carries the mailbox address, and
 * this one callback branches on it. The row's principal stays the administrator
 * (so an erasure of the administrator withdraws the pending link like any
 * other), while the grant is filed under {@code mailbox:<address>} — and only
 * after two checks: the provider account is the address
 * ({@link MailboxAccountCheck}), and the address is not the administrator's
 * own.
 */
@ApplicationScoped
@OrgBound
public class RestConnectionAuthorization implements IRestConnectionAuthorization {

    private static final Logger LOGGER = Logger.getLogger(RestConnectionAuthorization.class);

    /** How long a user has to complete the provider's consent screen. */
    static final Duration STATE_TTL = Duration.ofMinutes(10);

    /**
     * Cookie name prefix for the browser-binding nonce. The state token is appended
     * so concurrent flows in two tabs do not clobber one another.
     */
    static final String COOKIE_PREFIX = "eddi_oauth_nonce_";

    /** Scoped as narrowly as the flow allows: nothing else needs to see it. */
    private static final String COOKIE_PATH = "/connections";

    private static final SecureRandom RANDOM = new SecureRandom();

    /** Uncached, for the post-write re-read the registry's cache cannot serve. */
    private final IConnectionStore connectionStore;
    private final IOAuthStateStore stateStore;
    private final IConnectionGrantStore grantStore;
    private final OAuthTokenClient tokenClient;
    private final OAuthTokenService tokenService;
    private final CredentialEndpointAllowlist endpointAllowlist;
    private final ConnectionsConfig connectionsConfig;
    private final SecurityIdentity securityIdentity;
    private final CredentialReferenceResolver credentialReferenceResolver;
    private final MeterRegistry meterRegistry;

    /**
     * Verifies a mailbox link's account. Field-injected, like the two below, so the
     * constructor the tests use is unchanged; without it every mailbox link is
     * refused rather than stored unverified.
     */
    @Inject
    MailboxAccountCheck mailboxAccountCheck;

    @Inject
    MailboxGrants mailboxGrants;

    /** Where a mailbox link and unlink are recorded. Optional, as everywhere. */
    @Inject
    Instance<AuditLedgerService> auditLedger;

    /** The trail an administrator's mailbox link and unlink are recorded on. */
    static final String AUDIT_TRAIL = "connection-admin";

    @Inject
    public RestConnectionAuthorization(IOAuthStateStore stateStore, IConnectionGrantStore grantStore,
            OAuthTokenClient tokenClient, OAuthTokenService tokenService, CredentialEndpointAllowlist endpointAllowlist,
            ConnectionsConfig connectionsConfig, SecurityIdentity securityIdentity, CredentialReferenceResolver credentialReferenceResolver,
            MeterRegistry meterRegistry, IConnectionStore connectionStore) {
        this.connectionStore = connectionStore;
        this.stateStore = stateStore;
        this.grantStore = grantStore;
        this.tokenClient = tokenClient;
        this.tokenService = tokenService;
        this.endpointAllowlist = endpointAllowlist;
        this.connectionsConfig = connectionsConfig;
        this.securityIdentity = securityIdentity;
        this.credentialReferenceResolver = credentialReferenceResolver;
        this.meterRegistry = meterRegistry;
    }

    @Override
    public Response authorize(String name, String returnTo) {
        requireEnabled();
        String principal = requirePrincipal();
        requirePublicBaseUrl();
        CurrentConnection current = requireCurrentConnection(name);
        ConnectionConfiguration connection = current.configuration();

        // The same shape the callback insists on before it redeems the code. A write
        // can no longer store an authorization-code connection on another binding, but
        // one saved before that rule still loads, and letting it through here sent the
        // user across the provider's consent screen only to come back to
        // exchange_failed.
        if (!takesPerUserGrants(connection)) {
            throw new BadRequestException(connection.getAuthType() != AuthType.OAUTH2_AUTHORIZATION_CODE
                    ? "Connection '" + name + "' is " + connection.getAuthType()
                            + ", which needs no per-user authorization. Only OAUTH2_AUTHORIZATION_CODE connections are linked by a user."
                    : "Connection '" + name + "' is OAUTH2_AUTHORIZATION_CODE with binding " + connection.getBinding()
                            + ", so an account linked to it could never be used. Set binding PER_USER to link accounts.");
        }
        endpointAllowlist.require(connection.getOauth().getAuthorizationUrl(), "oauth.authorizationUrl");
        endpointAllowlist.require(connection.getOauth().getTokenUrl(), "oauth.tokenUrl");
        String connectionId = current.id();

        String codeVerifier = randomUrlSafe(64);
        String nonce = randomUrlSafe(32);
        var state = new OAuthState();
        state.setState(randomUrlSafe(32));
        state.setTenantId(ConnectionConfiguration.effectiveTenant(connection));
        state.setConnectionName(connection.getName());
        state.setConnectionId(connectionId);
        state.setPrincipal(principal);
        state.setCodeVerifier(codeVerifier);
        state.setRedirectUri(connectionsConfig.redirectUri());
        state.setReturnTo(connectionsConfig.isAllowedReturnTo(returnTo) ? returnTo : connectionsConfig.defaultReturnTo());
        state.setNonceHash(sha256(nonce));
        state.setCreatedAt(Instant.now());
        state.setExpiresAt(Instant.now().plus(STATE_TTL));
        stateStore.create(state);

        increment("eddi.connection.oauth.authorize.count", "outcome", "issued", connection);
        return Response.ok(Map.of("authorizationUrl", buildAuthorizationUrl(connection, state, codeVerifier, Map.of())))
                .cookie(bindingCookie(state.getState(), nonce, (int) STATE_TTL.toSeconds())).build();
    }

    @Override
    public Response authorizeMailbox(String name, MailboxRequest request, String returnTo) {
        requireEnabled();
        String admin = requireAdmin();
        requirePublicBaseUrl();
        String address = requireMailboxAddress(request);
        String linkerEmail = linkerEmail();
        if (address.equals(linkerEmail)) {
            // Refused here, where the admin is still looking, and again at the callback
            // from the hash in the row.
            throw new BadRequestException("The address is your own mailbox. Only a dedicated mailbox (one that is not a person's) can be "
                    + "linked to a MAILBOX connection.");
        }
        CurrentConnection current = requireCurrentConnection(name);
        ConnectionConfiguration connection = current.configuration();
        if (!takesMailboxGrants(connection)) {
            throw new BadRequestException("Connection '" + name + "' is " + connection.getAuthType() + " / " + connection.getBinding()
                    + ". Mailboxes are linked only to an OAUTH2_AUTHORIZATION_CODE connection bound MAILBOX.");
        }
        endpointAllowlist.require(connection.getOauth().getAuthorizationUrl(), "oauth.authorizationUrl");
        endpointAllowlist.require(connection.getOauth().getTokenUrl(), "oauth.tokenUrl");

        String codeVerifier = randomUrlSafe(64);
        String nonce = randomUrlSafe(32);
        var state = new OAuthState();
        state.setState(randomUrlSafe(32));
        state.setTenantId(ConnectionConfiguration.effectiveTenant(connection));
        state.setConnectionName(connection.getName());
        state.setConnectionId(current.id());
        // The administrator, not the mailbox: the row is theirs (an erasure of them
        // withdraws it), the grant is the mailbox's.
        state.setPrincipal(admin);
        state.setMailboxAddress(address);
        state.setLinkerEmailHash(linkerEmail == null ? null : sha256(linkerEmail));
        state.setCodeVerifier(codeVerifier);
        state.setRedirectUri(connectionsConfig.redirectUri());
        state.setReturnTo(connectionsConfig.isAllowedReturnTo(returnTo) ? returnTo : connectionsConfig.defaultReturnTo());
        state.setNonceHash(sha256(nonce));
        state.setCreatedAt(Instant.now());
        state.setExpiresAt(Instant.now().plus(STATE_TTL));
        stateStore.create(state);

        increment("eddi.connection.oauth.authorize.count", "outcome", "issued", connection);
        return Response.ok(Map.of("authorizationUrl", buildAuthorizationUrl(connection, state, codeVerifier, mailboxLinkParams(connection, address))))
                .cookie(bindingCookie(state.getState(), nonce, (int) STATE_TTL.toSeconds())).build();
    }

    /**
     * What the provider needs to hand out a refresh token for the right account.
     * Google: {@code login_hint} pre-selects the mailbox on the sign-in screen (a
     * hint only — the account check is what enforces it), and a refresh token is
     * issued only with {@code access_type=offline}, and on a repeat consent only
     * with {@code prompt=consent}. They win over {@code extraAuthParams}, which
     * cannot turn them off.
     */
    private static Map<String, String> mailboxLinkParams(ConnectionConfiguration connection, String address) {
        if (OAuthConfig.ACCOUNT_CHECK_GOOGLE_GMAIL_PROFILE.equals(connection.getOauth().getAccountCheck())) {
            var params = new LinkedHashMap<String, String>();
            params.put("login_hint", address);
            params.put("access_type", "offline");
            params.put("prompt", "consent");
            return params;
        }
        return Map.of("login_hint", address);
    }

    @Override
    public Response unlinkMailbox(String name, MailboxRequest request) {
        requireEnabled();
        String admin = requireAdmin();
        if (name == null || name.isBlank()) {
            throw new BadRequestException("A connection name is required.");
        }
        String address = requireMailboxAddress(request);
        // By name, without requiring the connection to exist — for the reason
        // disconnect gives: unlinking must never be harder than linking was.
        boolean deleted = mailboxGrants.delete(name, address);
        audit("connection.mailbox.unlink", admin, name, address, Map.of("existed", deleted));
        LOGGER.infof("Mailbox unlinked from connection '%s' by an administrator (existing grant: %s)", sanitize(name), deleted);
        return Response.noContent().build();
    }

    @Override
    public List<Map<String, Object>> listMailboxGrants(String name) {
        requireEnabled();
        requireAdmin();
        if (name == null || name.isBlank()) {
            throw new BadRequestException("A connection name is required.");
        }
        var results = new ArrayList<Map<String, Object>>();
        for (ConnectionGrant grant : mailboxGrants.list(name)) {
            // Enumerated, never serialized from the entity — see listMine.
            var view = new LinkedHashMap<String, Object>();
            view.put("address", MailboxGrants.addressOf(grant.getPrincipal()).orElse(null));
            view.put("status", grant.getStatus().name());
            view.put("usable", MailboxGrants.isUsable(grant));
            view.put("expiresAt", grant.getExpiresAt() == null ? null : grant.getExpiresAt().toString());
            view.put("lastRefreshAt", grant.getLastRefreshAt() == null ? null : grant.getLastRefreshAt().toString());
            view.put("scopes", grant.getScopes());
            view.put("connectedAt", grant.getCreatedAt() == null ? null : grant.getCreatedAt().toString());
            results.add(view);
        }
        return results;
    }

    /**
     * The cookie that ties this flow to this browser.
     * <p>
     * Named per state so two tabs linking two connections do not overwrite each
     * other — a single shared name would silently break whichever flow the user
     * started first, and "try again in one tab at a time" is not a thing anyone
     * would ever work out.
     * <p>
     * {@code SameSite=Lax} rather than {@code Strict}: the callback arrives as a
     * top-level GET navigation from the provider's origin, which Lax allows and
     * Strict does not — Strict here would refuse every legitimate link.
     * {@code Secure} follows the deployment's own base URL, so a plain-HTTP
     * development instance still works while a real one never sends the nonce in
     * clear.
     * <p>
     * Issuing and expiring share this one builder: the attributes a browser matches
     * a cookie on have to agree, and {@code Secure} in particular is derived rather
     * than literal, so two chains would be two chances to drift.
     */
    private NewCookie bindingCookie(String state, String value, int maxAge) {
        return new NewCookie.Builder(nonceCookieName(state)).value(value).path(COOKIE_PATH).httpOnly(true)
                .secure(connectionsConfig.redirectUri().regionMatches(true, 0, "https:", 0, 6)).maxAge(maxAge)
                .sameSite(NewCookie.SameSite.LAX).build();
    }

    /** Expires the binding cookie once its flow is over, win or lose. */
    private NewCookie expiredBindingCookie(String state) {
        return bindingCookie(state, "", 0);
    }

    private static String nonceCookieName(String state) {
        return COOKIE_PREFIX + state;
    }

    private String buildAuthorizationUrl(ConnectionConfiguration connection, OAuthState state, String codeVerifier,
                                         Map<String, String> flowParams) {
        var oauth = connection.getOauth();
        var params = new LinkedHashMap<String, String>();
        params.put("response_type", "code");
        params.put("client_id", oauth.getClientId());
        params.put("redirect_uri", state.getRedirectUri());
        params.put("state", state.getState());
        params.put("code_challenge", sha256(codeVerifier));
        params.put("code_challenge_method", "S256");
        if (oauth.getScopes() != null && !oauth.getScopes().isEmpty()) {
            params.put("scope", String.join(" ", oauth.getScopes()));
        }
        // The flow's own parameters (a mailbox link's login_hint, access_type and
        // prompt) before the author's, so extraAuthParams cannot override them.
        flowParams.forEach(params::putIfAbsent);
        if (oauth.getExtraAuthParams() != null) {
            // Validated at write time to carry no credential-shaped names; put last so
            // it cannot overwrite response_type, redirect_uri, state or the PKCE
            // challenge, each of which is load-bearing.
            oauth.getExtraAuthParams().forEach((key, value) -> {
                if (!params.containsKey(key)) {
                    params.put(key, value);
                }
            });
        }
        var url = new StringBuilder(oauth.getAuthorizationUrl());
        url.append(oauth.getAuthorizationUrl().contains("?") ? '&' : '?');
        boolean first = true;
        for (var entry : params.entrySet()) {
            if (!first) {
                url.append('&');
            }
            url.append(encode(entry.getKey())).append('=').append(encode(entry.getValue()));
            first = false;
        }
        return url.toString();
    }

    @Override
    public Response callback(String code, String state, String error, HttpHeaders headers) {
        if (!connectionsConfig.isEnabled()) {
            return Response.status(Response.Status.NOT_FOUND).build();
        }

        // FIRST: claim. Not "validate, then mark consumed" — that is a
        // read-then-write, and two concurrent callbacks would both observe the row
        // unconsumed and both redeem the authorization code.
        var claimed = stateStore.claim(state);
        if (claimed.isEmpty()) {
            // Unknown, expired and already-used are answered identically. Telling them
            // apart is a state-guessing oracle, and none of the three is actionable by
            // the user beyond "start again".
            increment("eddi.connection.oauth.callback.count", "outcome", "bad_state", null);
            LOGGER.warn("An OAuth callback arrived with a state that is unknown, expired or already used");
            return redirect(connectionsConfig.defaultReturnTo(), "error", "invalid_state");
        }
        OAuthState oauthState = claimed.get();

        // SECOND: prove the callback reached the browser that started the flow.
        // After the claim, deliberately — the state is single-use whichever way this
        // check goes, so a failed binding cannot be retried with the same state.
        if (!bindingMatches(oauthState, headers, state)) {
            increment("eddi.connection.oauth.callback.count", "outcome", "binding_mismatch", null);
            LOGGER.warnf("An OAuth callback for connection '%s' arrived without the browser binding that started the flow. The state was "
                    + "valid, so this is either a link followed in a different browser or an attempt to file somebody else's tokens "
                    + "under another principal.", sanitize(oauthState.getConnectionName()));
            return redirect(oauthState.getReturnTo(), "error", "invalid_state", expiredBindingCookie(state));
        }

        if (oauthState.getConnectionId() == null || oauthState.getConnectionId().isBlank()) {
            // A row written before states carried the connection id. Refused rather
            // than grandfathered, like a row without a nonce hash: it lives at most
            // STATE_TTL past an upgrade, and without the id the callback cannot tell the
            // connection the flow was started for from a new one that took its name.
            // The user starts again.
            increment("eddi.connection.oauth.callback.count", "outcome", "bad_state", null);
            LOGGER.warnf("An OAuth callback for connection '%s' carried a state written before states were bound to a connection id; the "
                    + "user must start the link again", sanitize(oauthState.getConnectionName()));
            return redirect(oauthState.getReturnTo(), "error", "invalid_state", expiredBindingCookie(state));
        }

        if (error != null && !error.isBlank()) {
            // The user declined, or the provider refused. The provider's own
            // error_description is not bound at all, let alone echoed onward: it is
            // attacker-influenceable text heading for a browser. Only the short
            // error code is logged, sanitized.
            increment("eddi.connection.oauth.callback.count", "outcome", "provider_error", null);
            LOGGER.warnf("The provider refused an authorization for connection '%s' (%s)", sanitize(oauthState.getConnectionName()),
                    sanitize(error));
            return redirect(oauthState.getReturnTo(), "error", "authorization_declined", expiredBindingCookie(state));
        }
        if (code == null || code.isBlank()) {
            increment("eddi.connection.oauth.callback.count", "outcome", "bad_state", null);
            return redirect(oauthState.getReturnTo(), "error", "missing_code", expiredBindingCookie(state));
        }

        // BEFORE anything is exchanged: the connection this flow was started for must
        // still be the one holding the name. Grants are filed under the name, so a
        // connection deleted and re-created under it while the user sat on the consent
        // screen would otherwise be handed a token issued for its predecessor's
        // client — and its own allowlist decides where that token is sent. The
        // document is read by the bound id at its current version, uncached: the
        // registry is keyed by name, and on another replica its TTL can still serve
        // the predecessor.
        ConnectionConfiguration connection;
        try {
            connection = boundConnection(oauthState);
        } catch (Exception e) {
            increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", null);
            LOGGER.warnf("Could not read connection '%s' before redeeming an authorization code (%s); nothing was exchanged",
                    sanitize(oauthState.getConnectionName()), e.getClass().getSimpleName());
            return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
        }
        if (connection == null) {
            increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", null);
            LOGGER.warnf("Connection '%s' was deleted, or replaced by another connection of the same name, while an account was being linked "
                    + "to it; the authorization code is not redeemed", sanitize(oauthState.getConnectionName()));
            return redirect(oauthState.getReturnTo(), "error", "connection_removed", expiredBindingCookie(state));
        }
        // Same connection, but no longer the shape a grant of THIS flow belongs to: an
        // update changed its authType or binding while the user was on the consent
        // screen. Redeeming the code anyway mints a refresh token only to discard it
        // below, and a provider that counts or notifies linked apps has already seen
        // one. Keyed on the row's kind: a mailbox link never falls back to filing the
        // grant under the administrator, nor a user link under a mailbox.
        if (!takesGrantsOf(connection, oauthState)) {
            increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", null);
            LOGGER.warnf("Connection '%s' stopped being %s while an account was being linked to it; the authorization code is not redeemed",
                    sanitize(oauthState.getConnectionName()), expectedShape(oauthState));
            return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
        }
        if (oauthState.isMailboxLink() && isLinkersOwnMailbox(oauthState)) {
            // Checked at authorize too; repeated here, before anything is exchanged,
            // because the row is what the grant is built from.
            increment("eddi.connection.oauth.callback.count", "outcome", "own_mailbox", connection);
            LOGGER.warnf("A mailbox link for connection '%s' named the linking administrator's own address; nothing was exchanged",
                    sanitize(oauthState.getConnectionName()));
            return redirect(oauthState.getReturnTo(), "error", "mailbox_is_own", expiredBindingCookie(state));
        }

        return redeemAndStore(oauthState, connection, code, state);
    }

    /**
     * Redeems the authorization code of a claimed, verified state and stores the
     * grant: the part of {@link #callback} after every refusal that needs no
     * provider call. {@code code} is non-blank and {@code connection} is the one
     * the state was issued for, still taking grants of its kind; every outcome is a
     * redirect.
     */
    private Response redeemAndStore(OAuthState oauthState, ConnectionConfiguration connection, String code, String state) {
        try {
            // The client credential with its fingerprint, from one resolution: the grant
            // is bound to it, so a token obtained with a credential that is later
            // rotated, repointed or re-granted is refreshed rather than served (#1179).
            SecretResolver.BoundValue clientCredential = resolveClientCredential(connection);
            String credentialBinding = clientCredential.binding();
            TokenResponse token = tokenClient.authorizationCode(connection, clientCredential.value(), code, oauthState.getCodeVerifier(),
                    oauthState.getRedirectUri());
            if (oauthState.isMailboxLink()) {
                String refusal = refuseUnverifiedMailbox(connection, oauthState, token);
                if (refusal != null) {
                    return redirect(oauthState.getReturnTo(), "error", refusal, expiredBindingCookie(state));
                }
            }
            String binding = confirmedBinding(connection, credentialBinding);
            if (binding == null && (token.refreshToken() == null || token.refreshToken().isBlank())) {
                // Unbound, a grant is renewed on its first use, and renewing needs a
                // refresh token. Without one it would be stored only to fail that first
                // use as REFRESH_FAILED, after the user was told the link succeeded.
                increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", connection);
                LOGGER.warnf("The client credential of connection '%s' changed, or could not be read, while an authorization code was "
                        + "redeemed, and the provider issued no refresh token to renew the token with; nothing is stored and the user "
                        + "must link again", sanitize(connection.getName()));
                return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
            }
            // The principal comes from the CLAIMED ROW. Reading it from a query
            // parameter would let anyone who obtains a state install a grant under
            // somebody else's name.
            ConnectionGrant stored = tokenService.persistNew(connection, oauthState.getTenantId(), grantPrincipal(oauthState), token,
                    token.refreshToken(), binding);
            if (!connectionStillTakesTheGrant(oauthState) || !principalNotErasedMeanwhile(oauthState)) {
                // An update changed the connection's authType or binding after the
                // check above, or the user was erased during the exchange. See
                // RestConnectionStore.deleteGrantsLinkedDuringTheUpdate for why
                // re-reading HERE, after the grant is written, is what closes the race.
                discardGrant(oauthState, stored);
                increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", connection);
                return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
            }
            increment("eddi.connection.oauth.callback.count", "outcome", "success", connection);
            if (oauthState.isMailboxLink()) {
                audit("connection.mailbox.link", oauthState.getPrincipal(), connection.getName(), oauthState.getMailboxAddress(), Map.of());
                LOGGER.infof("A mailbox was linked to connection '%s' by an administrator", sanitize(connection.getName()));
                return redirect(oauthState.getReturnTo(), "mailboxLinked", connection.getName(), expiredBindingCookie(state));
            }
            return redirect(oauthState.getReturnTo(), "connected", connection.getName(), expiredBindingCookie(state));
        } catch (ConnectionException e) {
            increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", connection);
            LOGGER.warnf("Token exchange failed for connection '%s': %s", connection.getName(), e.getReason());
            return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
        } catch (RuntimeException e) {
            // Everything else, once the state is claimed. A token host refused by URL
            // validation (IllegalArgumentException), a grant store that cannot write
            // (IllegalStateException): each used to escape as a 500 to a browser the
            // provider just redirected, with the single-use state consumed and a
            // provider token possibly minted but never stored. The contract is a 303
            // in every outcome. Class name only — the message can quote the request,
            // and this is an ERROR line.
            increment("eddi.connection.oauth.callback.count", "outcome", "exchange_failed", connection);
            LOGGER.errorf("Token exchange for connection '%s' failed unexpectedly (%s); the user must start the link again",
                    sanitize(connection.getName()), e.getClass().getSimpleName());
            return redirect(oauthState.getReturnTo(), "error", "exchange_failed", expiredBindingCookie(state));
        }
    }

    @Override
    public List<Map<String, Object>> listMine() {
        requireEnabled();
        String principal = requirePrincipal();
        var results = new ArrayList<Map<String, Object>>();
        // The same tenant resolution disconnect uses. Hardcoding "default" here made
        // a grant under any other tenant invisible on the linked-accounts page while
        // the agent resolved it happily and disconnect deleted it — three views of
        // one grant that did not agree.
        for (ConnectionGrant grant : grantStore.findByPrincipal(callerTenant(), principal)) {
            // Explicitly enumerated, not serialized from the entity. A field list is
            // a decision; serializing an object that happens to hold ciphertext is an
            // accident waiting for someone to add a getter.
            var view = new LinkedHashMap<String, Object>();
            view.put("connection", grant.getConnectionName());
            view.put("status", grant.getStatus().name());
            view.put("expiresAt", grant.getExpiresAt() == null ? null : grant.getExpiresAt().toString());
            view.put("scopes", grant.getScopes());
            view.put("connectedAt", grant.getCreatedAt() == null ? null : grant.getCreatedAt().toString());
            results.add(view);
        }
        return results;
    }

    @Override
    public Response disconnect(String name) {
        requireEnabled();
        String principal = requirePrincipal();
        if (name == null || name.isBlank()) {
            throw new BadRequestException("A connection name is required.");
        }
        // By NAME, without requiring the connection to still exist. Grants are filed
        // under the name, and the case that matters most is exactly the one where the
        // connection is gone: an admin deletes it while automatic cleanup is failing,
        // and the user is left holding a live refresh token with no way to revoke it
        // because unlinking insisted on a 404 first. Unlinking must never be harder
        // than linking was.
        boolean deleted = grantStore.delete(callerTenant(), name, principal);
        // Deliberately the same answer either way: whether a given user had linked a
        // given connection is not something a caller needs to learn by probing.
        LOGGER.infof("Disconnect for connection '%s' (existing grant: %s)", sanitize(name), deleted);
        return Response.noContent().build();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /**
     * Whether the connection this grant was just stored for still reads grants of
     * this kind — re-read from the store AFTER the grant was written.
     * <p>
     * The other half of
     * {@code RestConnectionStore.deleteGrantsLinkedDuringTheUpdate}, whose comment
     * carries the interleaving argument: an update that counted zero grants and
     * then changed {@code authType} or {@code binding} would otherwise leave this
     * refresh token under a shape the resolver never reads. So the read must see
     * that update if it landed first, which rules out the registry: it is cached,
     * and on another replica its TTL is the only invalidation. The name must still
     * resolve to the id the state was bound to — a connection deleted and
     * re-created under the same name after the pre-exchange check would otherwise
     * inherit this grant — and the document is read by that id at its CURRENT
     * version, because the descriptor a name lookup follows may still point at the
     * version before the update.
     * <p>
     * A read that fails answers false. Not knowing is not evidence the grant is
     * usable, and the cost of being wrong is a live refresh token nothing will ever
     * read or revoke; the cost of the other mistake is the user linking again.
     */
    private boolean connectionStillTakesTheGrant(OAuthState oauthState) {
        try {
            String id = connectionStore.idOfName(oauthState.getTenantId(), oauthState.getConnectionName());
            if (!oauthState.getConnectionId().equals(id)) {
                LOGGER.warnf("Connection '%s' was deleted, or replaced by another connection of the same name, while an account was being "
                        + "linked to it; the grant just stored is discarded", sanitize(oauthState.getConnectionName()));
                return false;
            }
            IResourceStore.IResourceId current = connectionStore.getCurrentResourceId(id);
            ConnectionConfiguration connection = connectionStore.read(id, current.getVersion());
            if (takesGrantsOf(connection, oauthState)) {
                return true;
            }
            LOGGER.warnf("Connection '%s' stopped being %s while an account was being linked to it; the grant just stored could never be "
                    + "resolved and is discarded", sanitize(oauthState.getConnectionName()), expectedShape(oauthState));
            return false;
        } catch (IResourceStore.ResourceNotFoundException e) {
            LOGGER.warnf("Connection '%s' was deleted while an account was being linked to it; the grant just stored is discarded",
                    sanitize(oauthState.getConnectionName()));
            return false;
        } catch (Exception e) {
            LOGGER.warnf("Could not re-read connection '%s' after linking an account (%s), so the grant just stored cannot be shown to be "
                    + "usable and is discarded; the user must link again", sanitize(oauthState.getConnectionName()), e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Whether the claimed state row is still there — re-read AFTER the grant was
     * written.
     * <p>
     * GDPR erasure deletes the principal's state rows (claimed ones included) and
     * only then their grants. A callback whose token exchange was in flight across
     * that cascade wrote its grant after the grant sweep, leaving a live refresh
     * token for an erased identity. The order argument mirrors
     * {@link #connectionStillTakesTheGrant}: either the state delete precedes this
     * read, which then finds no row and the grant is discarded here; or it follows
     * this read, hence the grant write, and the grant sweep after it deletes the
     * grant. A claimed row is kept until it expires, so its absence is evidence.
     * <p>
     * A read that fails answers false, for the reason the other re-read gives.
     */
    private boolean principalNotErasedMeanwhile(OAuthState oauthState) {
        try {
            if (stateStore.exists(oauthState.getState())) {
                return true;
            }
            LOGGER.warnf("The pending link for connection '%s' was withdrawn (the user was erased, or the flow purged) while its code was "
                    + "being redeemed; the grant just stored is discarded", sanitize(oauthState.getConnectionName()));
            return false;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not re-read the pending link for connection '%s' after linking an account (%s), so the grant just stored is "
                    + "discarded; the user must link again", sanitize(oauthState.getConnectionName()), e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * The connection the state is bound to, provided it still holds the state's
     * name: read by that id at its current version, from the uncached store.
     *
     * @return {@code null} when the name is free, belongs to a different
     *         connection, or its document is gone
     */
    private ConnectionConfiguration boundConnection(OAuthState oauthState)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceNotFoundException {
        String holder = connectionStore.idOfName(oauthState.getTenantId(), oauthState.getConnectionName());
        if (!oauthState.getConnectionId().equals(holder)) {
            return null;
        }
        IResourceStore.IResourceId current;
        try {
            current = connectionStore.getCurrentResourceId(holder);
        } catch (IResourceStore.ResourceNotFoundException e) {
            return null;
        }
        return connectionStore.read(holder, current.getVersion());
    }

    /**
     * The connection {@code authorize} starts a flow for, read the way the callback
     * reads it: the id from the store, then the document by that id at its current
     * version, uncached.
     * <p>
     * The name-keyed registry is a cache cleared only on the replica that wrote the
     * change, so right after a delete and re-create it can still return the
     * predecessor. Building the consent URL from that document while binding the
     * state to the replacement's id sends the user to the wrong client's consent
     * screen, and the link can only fail at the callback.
     */
    private CurrentConnection requireCurrentConnection(String name) {
        try {
            String id = connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, name);
            if (id != null) {
                IResourceStore.IResourceId version = connectionStore.getCurrentResourceId(id);
                ConnectionConfiguration connection = connectionStore.read(id, version.getVersion());
                if (connection != null) {
                    return new CurrentConnection(id, connection);
                }
            }
        } catch (IResourceStore.ResourceNotFoundException e) {
            // Deleted between the name lookup and the read: the same answer as no such
            // name.
        } catch (IResourceStore.ResourceStoreException e) {
            throw new InternalServerErrorException("Could not look up connection '" + name + "'.", e);
        }
        throw new NotFoundException("No connection named '" + name + "'.");
    }

    /** A connection document together with the resource id it was read under. */
    private record CurrentConnection(String id, ConnectionConfiguration configuration) {
    }

    /**
     * Whether a connection is the shape a user's authorization-code grant is filed
     * and read under.
     */
    private static boolean takesPerUserGrants(ConnectionConfiguration connection) {
        return connection != null && connection.getAuthType() == AuthType.OAUTH2_AUTHORIZATION_CODE && connection.getBinding() == Binding.PER_USER;
    }

    /**
     * Whether a connection is the shape a dedicated mailbox's grant is filed under.
     */
    private static boolean takesMailboxGrants(ConnectionConfiguration connection) {
        return connection != null && connection.getAuthType() == AuthType.OAUTH2_AUTHORIZATION_CODE && connection.getBinding() == Binding.MAILBOX;
    }

    /** The shape check for the kind of flow a state row started. */
    private static boolean takesGrantsOf(ConnectionConfiguration connection, OAuthState oauthState) {
        return oauthState.isMailboxLink() ? takesMailboxGrants(connection) : takesPerUserGrants(connection);
    }

    private static String expectedShape(OAuthState oauthState) {
        return oauthState.isMailboxLink() ? "a MAILBOX authorization-code connection" : "a PER_USER authorization-code connection";
    }

    /**
     * Whom the grant of this flow is filed under: the mailbox on a mailbox link,
     * the user who started it otherwise. One helper, so the write and the discard
     * that may take it back can never name two different principals.
     */
    private static String grantPrincipal(OAuthState oauthState) {
        return oauthState.isMailboxLink() ? MailboxGrants.principalOf(oauthState.getMailboxAddress()) : oauthState.getPrincipal();
    }

    /** Whether a mailbox link's address is the linking administrator's own. */
    private static boolean isLinkersOwnMailbox(OAuthState oauthState) {
        String hash = oauthState.getLinkerEmailHash();
        return hash != null && MessageDigest.isEqual(hash.getBytes(StandardCharsets.US_ASCII),
                sha256(oauthState.getMailboxAddress()).getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * The account check of a mailbox link, run on the freshly exchanged token
     * before anything is stored.
     *
     * @return the {@code error} code to redirect with, or {@code null} when the
     *         account is the mailbox
     */
    private String refuseUnverifiedMailbox(ConnectionConfiguration connection, OAuthState oauthState, TokenResponse token) {
        MailboxAccountCheck.Outcome outcome;
        try {
            outcome = mailboxAccountCheck == null
                    ? MailboxAccountCheck.Outcome.UNAVAILABLE
                    : mailboxAccountCheck.check(connection, token.accessToken(), oauthState.getMailboxAddress());
        } catch (ConnectionException e) {
            LOGGER.warnf("The account of a mailbox link for connection '%s' could not be checked: %s", sanitize(connection.getName()),
                    e.getMessage());
            outcome = MailboxAccountCheck.Outcome.UNAVAILABLE;
        }
        if (outcome == MailboxAccountCheck.Outcome.MATCH) {
            return null;
        }
        if (outcome == MailboxAccountCheck.Outcome.MISMATCH) {
            increment("eddi.connection.oauth.callback.count", "outcome", "account_mismatch", connection);
            LOGGER.warnf("[SECURITY] A mailbox link for connection '%s' was completed by a provider account that is not the requested "
                    + "mailbox; nothing was stored. Sign in as the mailbox itself.", sanitize(connection.getName()));
            return "mailbox_account_mismatch";
        }
        increment("eddi.connection.oauth.callback.count", "outcome", "account_unverified", connection);
        return "mailbox_account_unverified";
    }

    /**
     * The administrator a mailbox route acts for, or a refusal. The role is checked
     * in code too: {@code @RolesAllowed} is a no-op with authorization disabled,
     * and there the identity is anonymous and {@link #requirePrincipal} refuses
     * first.
     */
    private String requireAdmin() {
        String principal = requirePrincipal();
        if (!securityIdentity.hasRole("eddi-admin")) {
            throw new ForbiddenException("Linking and unlinking a dedicated mailbox requires the eddi-admin role.");
        }
        return principal;
    }

    private static String requireMailboxAddress(MailboxRequest request) {
        String raw = request == null ? null : request.address();
        String address = AddressNormalizer.tryNormalize(raw)
                .orElseThrow(() -> new BadRequestException("'address' must be the dedicated mailbox's plain email address."));
        if (address.length() > MailboxGrants.MAX_ADDRESS_LENGTH) {
            // Refused before a state row or a provider round trip, not as a store
            // failure after the provider has issued a refresh token.
            throw new BadRequestException("'address' may be at most " + MailboxGrants.MAX_ADDRESS_LENGTH + " characters for a mailbox grant.");
        }
        return address;
    }

    /**
     * The linking administrator's own address — the token's {@code email} claim,
     * normalised — or {@code null} when the token carries none. Without one the
     * own-mailbox refusal cannot apply; the account check still binds the grant to
     * the requested address.
     * <p>
     * {@code email_verified} is deliberately not consulted: this value only ever
     * causes a refusal, so reading an unverified claim refuses more, never less.
     * The check guards against an administrator linking their own mailbox by
     * mistake; the account check is the security boundary.
     */
    private String linkerEmail() {
        if (securityIdentity == null || !(securityIdentity.getPrincipal() instanceof JsonWebToken jwt)) {
            return null;
        }
        Object email = jwt.getClaim("email");
        return email == null ? null : AddressNormalizer.tryNormalize(email.toString()).orElse(null);
    }

    /**
     * One audit-ledger record of an administrator's mailbox link or unlink. Never
     * throws: an action's outcome must not depend on whether it was written down.
     * The address is a dedicated mailbox's, not a person's.
     */
    private void audit(String action, String admin, String connectionName, String address, Map<String, Object> outcome) {
        if (auditLedger == null || !auditLedger.isResolvable()) {
            return;
        }
        try {
            AuditLedgerService ledger = auditLedger.get();
            if (!ledger.isEnabled()) {
                return;
            }
            var input = new LinkedHashMap<String, Object>();
            input.put("action", action);
            input.put("connection", connectionName);
            input.put("mailbox", address);
            ledger.submit(new AuditEntry(UUID.randomUUID().toString(), AUDIT_TRAIL, null, null, admin, null, 0, "ai.labs.connections.mailbox",
                    "connection-admin", 0, 0, input, new LinkedHashMap<>(outcome), null, null, List.of(action), 0.0, Instant.now(), null, null));
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not write the audit entry of %s for connection '%s': %s", action, sanitize(connectionName),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Takes back the grant this callback stored — and only that write. The
     * principal comes from the claimed state row, as it did for the write, and the
     * delete is conditional on the IV the write was sealed with: a later link of
     * the same account that replaced this grant in the meantime is one the user
     * still expects to have, and a delete by key alone would remove it.
     */
    private void discardGrant(OAuthState oauthState, ConnectionGrant stored) {
        try {
            boolean discarded = grantStore.deleteIfSealedWith(oauthState.getTenantId(), oauthState.getConnectionName(), grantPrincipal(oauthState),
                    stored == null ? null : stored.getAccessTokenIv());
            if (!discarded) {
                LOGGER.infof("The grant just stored for connection '%s' had already been replaced or removed; nothing was discarded",
                        sanitize(oauthState.getConnectionName()));
            }
        } catch (RuntimeException e) {
            LOGGER.errorf("A grant for connection '%s' that can never be resolved could not be deleted (%s); its refresh token remains at rest "
                    + "until the user disconnects or the connection is deleted", sanitize(oauthState.getConnectionName()),
                    e.getClass().getSimpleName());
        }
    }

    /**
     * Refuses every route on this resource when the feature is off.
     * <p>
     * A 404, matching what {@link #callback} answers in the same state: one
     * disabled feature that gives two different answers is a puzzle for whoever is
     * turning it on. It is also the status whose body actually arrives —
     * {@code ClientErrorExceptionMapper} copies a message into the response only
     * for 4xx, so the 503 this used to throw delivered an empty body and left the
     * one sentence naming the setting to fix in the server log.
     */
    private void requireEnabled() {
        if (!connectionsConfig.isEnabled()) {
            throw new NotFoundException(
                    "Connections are disabled. Turn them on with " + ConnectionsConfig.describe("enabled", ConnectionsConfig.ENABLED) + ".");
        }
    }

    /**
     * Refuses to start a flow whose {@code redirect_uri} the provider could not
     * match.
     * <p>
     * Checked here rather than at boot. The base URL is a runtime setting now, and
     * refusing the boot over it turned one missing value into an outage — although
     * every connection type except this one works without it. A 400 rather than the
     * disabled feature's 404: the feature is on, the deployment's configuration is
     * incomplete, and the message names the setting that completes it.
     */
    private void requirePublicBaseUrl() {
        connectionsConfig.publicBaseUrlProblem().ifPresent(problem -> {
            throw new BadRequestException(problem + " Linking an account needs it: it becomes the OAuth redirect_uri.");
        });
    }

    /**
     * The verified caller, or a refusal.
     * <p>
     * {@code @Authenticated} is a no-op when {@code authorization.enabled=false},
     * so this is checked in code as well. The startup guard only logs about that
     * combination; enforcement is this method, together with the 400
     * {@code RestConnectionStore} returns when a {@code PER_USER} connection is
     * written to a deployment with authorization disabled. Between them a grant can
     * never be minted for a self-asserted principal.
     */
    private String requirePrincipal() {
        if (securityIdentity == null || securityIdentity.isAnonymous() || securityIdentity.getPrincipal() == null) {
            throw new ForbiddenException("Linking an account requires an authenticated user. With authorization disabled there is no verified "
                    + "identity, and a grant minted for a self-asserted principal belongs to whoever asked for it.");
        }
        String name = securityIdentity.getPrincipal().getName();
        if (name == null || name.isBlank()) {
            throw new ForbiddenException("The authenticated identity has no principal name.");
        }
        if (ConnectionResolver.SERVICE_PRINCIPAL.equals(name)) {
            // Service grants share the grant namespace under this name: a user the IdP
            // happened to call that could list, link over or disconnect them.
            throw new ForbiddenException("The principal name '" + name + "' is reserved for service grants.");
        }
        return name;
    }

    /**
     * {@code before} if the client credential still has it after the exchange,
     * otherwise {@code null}. A credential that changed while the code was redeemed
     * leaves the grant unbound rather than failing the link: the user's consent is
     * kept, and the first use refreshes the token under the current credential. A
     * read that fails afterwards does the same, since the code is already spent.
     * Only when the provider issued a refresh token: without one an unbound grant
     * cannot be renewed, and the link is refused instead (see
     * {@link #redeemAndStore}).
     */
    private String confirmedBinding(ConnectionConfiguration connection, String before) {
        if (before == null) {
            return null;
        }
        try {
            return before.equals(tokenService.credentialBinding(connection)) ? before : null;
        } catch (RuntimeException e) {
            // Not only a ConnectionException: whatever the read throws, the code is
            // spent and the tokens are to be kept.
            return null;
        }
    }

    /**
     * The authorization-code exchange a user starts from the Manager: no agent is
     * involved, and the client credential goes only to the token endpoint. Agents
     * meet the grant when they use the connection (see {@code ConnectionResolver}).
     */
    private static final SecretAccess TOKEN_ENDPOINT = SecretAccess.outsideAgentGrants("OAuth authorization of a connection");

    private SecretResolver.BoundValue resolveClientCredential(ConnectionConfiguration connection) {
        // Checked against the token endpoint, where the client secret — or an
        // assertion signed by the private key — is sent. Read with its fingerprint
        // from the vault, not from the plaintext cache: see
        // CredentialReferenceResolver#resolveVaultBackedWithBindingFor.
        return credentialReferenceResolver.resolveVaultBackedWithBindingFor(connection.getOauth().clientCredentialReference(connection.getAuthType()),
                connection.getOauth().getTokenUrl(), connection.getName(),
                connection.getOauth().clientCredentialDescription(connection.getAuthType()), TOKEN_ENDPOINT);
    }

    /**
     * Redirects the browser, tolerating a state row that carries no destination —
     * or one whose destination cannot be turned into a URI at all.
     * <p>
     * {@code authorize} stores only a destination {@code isAllowedReturnTo}
     * accepted, but a row written by an earlier version or by a direct database
     * write carries whatever it carries — and by the time the callback gets here it
     * has already claimed the state and may have stored the grant, so throwing
     * would leave the user with a 500 and no way to retry (their state is
     * consumed). Every failure therefore degrades to the default page instead.
     */
    private Response redirect(String returnTo, String key, String value, NewCookie... cookies) {
        var response = Response.seeOther(destination(returnTo, key, value));
        for (NewCookie cookie : cookies) {
            response.cookie(cookie);
        }
        return response.build();
    }

    private URI destination(String returnTo, String key, String value) {
        String requested = (returnTo == null || returnTo.isBlank()) ? connectionsConfig.defaultReturnTo() : returnTo;
        URI target = buildDestination(requested, key, value);
        if (target == null) {
            LOGGER.warn("A stored returnTo could not be turned into a redirect target; sending the browser to the default page instead");
            target = buildDestination(connectionsConfig.defaultReturnTo(), key, value);
        }
        // A misconfigured public base URL would take the default page down with it,
        // and there is still a browser waiting. Relative is fine: the Manager sends
        // relative returnTo values already, and JAX-RS resolves them.
        return target == null ? URI.create("/") : target;
    }

    /**
     * The destination with the outcome appended, or {@code null} if it will not
     * parse. A fragment is dropped rather than appended past, since a query
     * appended after a fragment is not a query.
     */
    private static URI buildDestination(String destination, String key, String value) {
        if (destination == null || destination.isBlank()) {
            return null;
        }
        String base = destination;
        int fragment = base.indexOf('#');
        if (fragment >= 0) {
            base = base.substring(0, fragment);
        }
        String separator = base.contains("?") ? "&" : "?";
        try {
            return URI.create(base + separator + encode(key) + "=" + encode(value));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Whether the callback carries the nonce this flow was started with.
     * <p>
     * A row written before this check existed has no {@code nonceHash}, and is
     * refused rather than grandfathered: such a row lives at most
     * {@link #STATE_TTL} past an upgrade, so accepting it buys ten minutes of
     * convenience in exchange for leaving the hole open on exactly the deployments
     * that just patched it. The user retries and the retry is bound.
     */
    private boolean bindingMatches(OAuthState oauthState, HttpHeaders headers, String state) {
        if (oauthState.getNonceHash() == null || oauthState.getNonceHash().isBlank()) {
            return false;
        }
        if (headers == null || state == null || state.isBlank()) {
            return false;
        }
        var cookie = headers.getCookies() == null ? null : headers.getCookies().get(nonceCookieName(state));
        if (cookie == null || cookie.getValue() == null || cookie.getValue().isBlank()) {
            return false;
        }
        // Constant time. The comparison is over a hash rather than the nonce, but a
        // byte-at-a-time equals on a value an attacker can resend is a timing oracle
        // for the stored hash, and there is no reason to leave one lying around.
        return MessageDigest.isEqual(sha256(cookie.getValue()).getBytes(StandardCharsets.US_ASCII),
                oauthState.getNonceHash().getBytes(StandardCharsets.US_ASCII));
    }

    /**
     * base64url(sha256(value)), unpadded.
     * <p>
     * Both the PKCE challenge (RFC 7636 {@code S256}) and the stored form of the
     * browser-binding nonce are exactly this, so they share one implementation.
     * SHA-256 is mandated by the platform; if it is genuinely absent neither
     * guarantee can be honoured, and the flow must not quietly continue without
     * them.
     */
    private static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable, so PKCE cannot be applied and the OAuth flow cannot be bound to a browser",
                    e);
        }
    }

    /**
     * Records one outcome.
     * <p>
     * Named {@code increment} and called with the meter name as a string literal at
     * every site, on purpose: {@code MetricsDashboardCoverageTest} discovers meters
     * by scanning for {@code counter("…")}/{@code increment("…")} registrations,
     * and a helper under any other name hid these four from it. Every meter carries
     * the {@code eddi.} prefix for the same reason.
     * <p>
     * The tag KEYS are fixed whether or not a connection is in hand, because a
     * meter name registered with two different tag shapes is a registration failure
     * and Quarkus builds the Prometheus registry with
     * {@code throwExceptionOnRegistrationFailure}. The callback emits this same
     * meter both with a connection and without one, so the two shapes would have
     * collided in production and not in any test that exercised one path.
     * <p>
     * The whole body is guarded for the same reason the redirect is: by the time
     * the success counter is reached the grant is already stored, and no
     * instrumentation failure may turn a completed link into a 500 the user cannot
     * retry — their state is consumed.
     */
    private void increment(String metric, String tagName, String tagValue, ConnectionConfiguration connection) {
        if (meterRegistry == null) {
            return;
        }
        try {
            // The connection NAME is never a tag — author-supplied and unbounded.
            String authType = connection != null && connection.getAuthType() != null ? connection.getAuthType().name() : "unknown";
            meterRegistry.counter(metric, tagName, tagValue, "authType", authType).increment();
        } catch (RuntimeException e) {
            LOGGER.debugf(e, "Could not record metric '%s'", metric);
        }
    }

    /**
     * The tenant a listing is scoped to.
     * <p>
     * A single method rather than a literal at each call site, so the multi-tenancy
     * work has one place to change. Until {@code TenantContext} lands this is the
     * default tenant, which is also what every connection document defaults to.
     * <p>
     * It does not move alone. {@link #requireCurrentConnection} looks the
     * connection up under the same default and must take its tenant from the same
     * source; {@code ConnectionConfiguration.tenantId} has to be populated from the
     * tenant context rather than from the stored document; and
     * {@code RestConnectionStore.requireDefaultTenant()}, which today refuses any
     * other tenant at the write boundary precisely because this method cannot see
     * one, comes out at that point. Changing any one of the four on its own files a
     * grant under a tenant another of them cannot find.
     */
    private static String callerTenant() {
        return ConnectionReference.DEFAULT_TENANT;
    }

    private static String randomUrlSafe(int bytes) {
        byte[] buffer = new byte[bytes];
        RANDOM.nextBytes(buffer);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buffer);
    }

    private static String encode(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

}
