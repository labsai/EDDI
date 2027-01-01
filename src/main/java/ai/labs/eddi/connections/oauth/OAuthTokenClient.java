/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.connections.oauth;

import ai.labs.eddi.configs.connections.model.ConnectionConfiguration;
import ai.labs.eddi.configs.connections.model.OAuthConfig;
import ai.labs.eddi.connections.ConnectionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.modules.llm.tools.UrlValidationUtils;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Speaks to an OAuth 2.0 token endpoint. Nothing else.
 * <p>
 * Kept separate from {@code OAuthTokenService} because the two fail differently
 * and are tested differently: this one is about RFC 6749 wire format and
 * provider quirks, the service is about concurrency and storage.
 *
 * <h3>Every request goes through {@link OutboundHttp}, and follows no
 * redirect</h3> {@link RedirectPolicy#NEVER} is deliberate: ordinary redirect
 * following preserves method and body on a 307/308, and validates the target
 * only against the SSRF rules — never against the operator's
 * credential-endpoint allowlist. A token request carries the client secret in
 * an {@code Authorization} header or the form body, and always a refresh token
 * or a code plus verifier in the body, so a followed redirect would hand all of
 * that to whatever host an allowlisted endpoint pointed at. Any 3xx from a
 * token endpoint is therefore answered as a transient failure and never
 * followed.
 *
 * <h3>RSA key size of a signed assertion</h3> The private key is read from the
 * vault when it is used, never at save time, so this is where its size is
 * judged: below {@code eddi.connections.jwt.min-rsa-bits} (default
 * {@value SigningKey#MIN_RSA_BITS}, which is also the floor nothing can lower)
 * nothing is sent, and below {@value SigningKey#RECOMMENDED_RSA_BITS} bits a
 * WARN is logged once per connection and key size.
 */
@ApplicationScoped
public class OAuthTokenClient {

    private static final Logger LOGGER = Logger.getLogger(OAuthTokenClient.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Provider default when a connection sets no timeout. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);

    /**
     * Ceiling on a connection's configured {@code timeoutMs}.
     * <p>
     * Not arbitrary, and not a politeness limit: the refresh lease
     * ({@code OAuthTokenService.REFRESH_LEASE}) has to outlast this, or a slow
     * provider frees the lease while the claimant is still in flight and a second
     * replica performs the very second token request the claim protocol exists to
     * prevent. Validating the default alone left that hole open to any config that
     * set a longer timeout, which is exactly the config an operator writes after a
     * provider has been slow once.
     */
    static final Duration MAX_TIMEOUT = Duration.ofSeconds(45);

    /**
     * Ceiling on a token endpoint's answer. A token response is a few hundred
     * bytes; anything near this is not one, and is treated as the endpoint being
     * unavailable.
     */
    static final long MAX_RESPONSE_BYTES = 1024L * 1024;

    /**
     * OAuth errors that mean the grant is dead and the user must reconnect. Every
     * other error — and every transport failure — is treated as transient.
     * <p>
     * The distinction is the difference between "reconnect required" shown once and
     * every user being logged out by a provider's five-minute outage.
     */
    private static final List<String> TERMINAL_ERRORS = List.of("invalid_grant", "unauthorized_client", "invalid_client");

    /** Bounds the memory of which connections were already warned about. */
    static final int MAX_WARNED_KEYS = 1024;

    private final OutboundHttp http;
    private final CredentialEndpointAllowlist endpointAllowlist;
    private final int minRsaBits;
    private final Set<String> warnedKeys = ConcurrentHashMap.newKeySet();

    /** With the default RSA floor ({@value SigningKey#MIN_RSA_BITS} bits). */
    public OAuthTokenClient(OutboundHttp http, CredentialEndpointAllowlist endpointAllowlist) {
        this(http, endpointAllowlist, SigningKey.MIN_RSA_BITS);
    }

    /**
     * @param minRsaBits
     *            {@code eddi.connections.jwt.min-rsa-bits}: the shortest RSA key a
     *            signed assertion may use; a value below
     *            {@value SigningKey#MIN_RSA_BITS} is read as
     *            {@value SigningKey#MIN_RSA_BITS}
     */
    @Inject
    public OAuthTokenClient(OutboundHttp http, CredentialEndpointAllowlist endpointAllowlist,
            @ConfigProperty(name = "eddi.connections.jwt.min-rsa-bits", defaultValue = "2048") int minRsaBits) {
        this.http = http;
        this.endpointAllowlist = endpointAllowlist;
        this.minRsaBits = SigningKey.effectiveMinRsaBits(minRsaBits);
    }

    /**
     * Parses the signing key against the configured floor, and warns (once per
     * connection and key size) when it is below
     * {@value SigningKey#RECOMMENDED_RSA_BITS} bits.
     */
    SigningKey signingKey(String material, ConnectionConfiguration connection) {
        SigningKey key = SigningKey.parse(material, connection.getName(), minRsaBits);
        if (key.belowRecommended()) {
            if (warnedKeys.size() >= MAX_WARNED_KEYS) {
                warnedKeys.clear();
            }
            if (warnedKeys.add(connection.getName() + ":" + key.rsaBits())) {
                LOGGER.warnf("Connection '%s': this JWT assertion key is RSA-%d; %d bits or more are recommended where the provider "
                        + "accepts it (see docs/cryptography.md).", sanitize(connection.getName()), key.rsaBits(), SigningKey.RECOMMENDED_RSA_BITS);
            }
        }
        return key;
    }

    /**
     * RFC 6749 §4.4.2 — the service-account flow.
     *
     * @param clientCredential
     *            the resolved client secret, or — for a {@code private_key_jwt}
     *            client — the resolved private key material
     */
    public TokenResponse clientCredentials(ConnectionConfiguration connection, String clientCredential) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "client_credentials");
        addScopes(form, connection.getOauth());
        return exchange(connection, clientCredential, form, true);
    }

    /**
     * RFC 7523 §2.1 — a service account presenting a signed assertion as its grant.
     * <p>
     * No client authentication accompanies it: the assertion's signature is the
     * proof, and RFC 7523 §3.1 makes client authentication optional here. Google
     * expects none.
     *
     * @param keyMaterial
     *            the resolved {@code oauth.privateKey}: a PKCS#8 PEM or a
     *            service-account JSON key file
     */
    public TokenResponse jwtBearer(ConnectionConfiguration connection, String keyMaterial) {
        // The token URL is checked before anything is signed: an assertion is a
        // bearer credential for its lifetime, and minting one for an endpoint that
        // will be refused is minting one for nobody.
        requireUsableTokenEndpoint(connection);
        SigningKey key = signingKey(keyMaterial, connection);
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", JwtAssertions.JWT_BEARER_GRANT_TYPE);
        form.put("assertion", JwtAssertions.jwtBearerGrant(connection, key, Instant.now()));
        return exchange(connection, null, form, false);
    }

    /** RFC 6749 §4.1.3 plus RFC 7636 — redeeming an authorization code. */
    public TokenResponse authorizationCode(ConnectionConfiguration connection, String clientCredential, String code, String codeVerifier,
                                           String redirectUri) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("code", code);
        form.put("redirect_uri", redirectUri);
        form.put("code_verifier", codeVerifier);
        return exchange(connection, clientCredential, form, true);
    }

    /** RFC 6749 §6. */
    public TokenResponse refresh(ConnectionConfiguration connection, String clientCredential, String refreshToken) {
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        addScopes(form, connection.getOauth());
        return exchange(connection, clientCredential, form, true);
    }

    private static void addScopes(Map<String, String> form, OAuthConfig oauth) {
        if (oauth.getScopes() != null && !oauth.getScopes().isEmpty()) {
            form.put("scope", String.join(" ", oauth.getScopes()));
        }
    }

    /**
     * The token endpoint as a URI, once it has passed both checks a credential must
     * pass before it leaves the process: the operator's allowlist, and https (or
     * loopback http).
     */
    private URI requireUsableTokenEndpoint(ConnectionConfiguration connection) {
        OAuthConfig oauth = connection.getOauth();
        // Re-checked here, not only at write time. A document can reach the database
        // by import or by a direct write, and this is the last point before the
        // client secret leaves the process.
        endpointAllowlist.require(oauth.getTokenUrl(), "oauth.tokenUrl");
        // The allowlist is the access rule here, and it is stricter than the SSRF
        // check: an exact origin an operator wrote down, not "anything public". That
        // is what lets an on-premises identity provider on a private network be a
        // token endpoint at all — the SSRF address block would refuse it, and the
        // operator who listed it is precisely the person entitled to. Scheme and
        // host are still validated; only the address class is not. Validated BEFORE
        // the request is built, and the URI it parsed is the one fetched: a token
        // URL the allowlist accepts once trimmed but that will not parse (trailing
        // whitespace, say) used to surface as a raw IllegalArgumentException from
        // URI.create — not a ConnectionException, so the MCP failure classifier fed
        // it to the circuit breaker as a server outage.
        URI tokenUri;
        try {
            tokenUri = UrlValidationUtils.validateUrlSyntax(oauth.getTokenUrl());
        } catch (IllegalArgumentException e) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "oauth.tokenUrl of connection '"
                    + connection.getName() + "' is not a usable URL: " + e.getMessage(), e);
        }
        // Checked here, before the request is built, and not left to the allowlist:
        // the allowlist accepts an http origin, and a document that never ran
        // write-time validation can carry one. The client secret travels in this
        // request, so an http token URL to anything but loopback sends it in the clear.
        if (!ConnectionConfiguration.isSecureCredentialEndpoint(tokenUri)) {
            throw new ConnectionException(ConnectionException.Reason.INVALID_CONFIGURATION, "oauth.tokenUrl of connection '"
                    + connection.getName() + "' must use https: the client secret is sent to it, and plain http is accepted only for a "
                    + "loopback host (localhost, 127.0.0.1, [::1]). Nothing was sent. Got: " + tokenUri.getScheme() + "://"
                    + tokenUri.getHost());
        }
        return tokenUri;
    }

    /**
     * @param clientCredential
     *            the client secret, or the private key material of a
     *            {@code private_key_jwt} client; ignored when
     *            {@code authenticateClient} is false
     * @param authenticateClient
     *            false only for the JWT bearer grant, whose assertion already is
     *            the proof
     */
    private TokenResponse exchange(ConnectionConfiguration connection, String clientCredential, Map<String, String> form,
                                   boolean authenticateClient) {
        URI tokenUri = requireUsableTokenEndpoint(connection);

        // The allowlist above is the gate (it may name a private host the SSRF rules
        // would refuse), and no redirect is ever followed.
        OutboundRequest.Builder request = OutboundRequest.builder(Profile.DEFAULT, tokenUri)
                .ssrf(SsrfPolicy.NONE)
                .redirects(RedirectPolicy.NEVER)
                .timeout(effectiveTimeout(connection))
                .header("Content-Type", "application/x-www-form-urlencoded").header("Accept", "application/json");

        Map<String, String> body = new LinkedHashMap<>(form);
        if (authenticateClient) {
            authenticateClient(connection, clientCredential, body, request);
        }

        OutboundResponse<String> response;
        try {
            response = http.send(request.method("POST", RequestBody.ofString(encodeForm(body))).build(),
                    BodyMode.string(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.FAIL));
        } catch (IOException e) {
            // Transport failure. NOT terminal: the grant stays usable and the next
            // request retries. Conflating this with invalid_grant logs every user of
            // the connection out on a provider blip.
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                    "Token endpoint for connection '" + connection.getName() + "' is unreachable (" + e.getClass().getSimpleName()
                            + "). The grant is unchanged; the next request will retry.",
                    e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE,
                    "Interrupted while contacting the token endpoint for connection '" + connection.getName() + "'.", e);
        }

        if (response.status() >= 200 && response.status() < 300) {
            return parse(connection, response.body());
        }
        if (response.status() >= 300 && response.status() < 400) {
            // Never followed. The request that produced this carried the client
            // secret and a refresh token or authorization code, and the only thing a
            // redirect can mean is "send them somewhere else" — to a host the operator
            // never approved for them. The grant is untouched: a provider migrating
            // its token endpoint is a configuration change, not a dead grant.
            LOGGER.warnf("Token endpoint for connection '%s' answered HTTP %d with a redirect, which is never followed",
                    sanitize(connection.getName()), response.status());
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Token endpoint for connection '"
                    + connection.getName() + "' answered HTTP " + response.status()
                    + ". A token endpoint must not redirect: the request carries the client secret and the grant's refresh token, and "
                    + "following it would send them to a host the credential-endpoint allowlist never approved. Point oauth.tokenUrl at the "
                    + "endpoint's final address. The grant is unchanged.");
        }
        throw errorFor(connection, response);
    }

    /**
     * Adds the client's proof of identity: a signed assertion for
     * {@code private_key_jwt}, otherwise the client secret by HTTP Basic or in the
     * form body.
     */
    private void authenticateClient(ConnectionConfiguration connection, String clientCredential, Map<String, String> body,
                                    OutboundRequest.Builder request) {
        OAuthConfig oauth = connection.getOauth();
        if (oauth.usesPrivateKeyJwt()) {
            // RFC 7523 §2.2. A fresh assertion per request, so its jti is never reused;
            // client_id travels beside it because Entra requires it.
            SigningKey key = signingKey(clientCredential, connection);
            body.put("client_id", oauth.getClientId());
            body.put("client_assertion_type", JwtAssertions.CLIENT_ASSERTION_TYPE);
            body.put("client_assertion", JwtAssertions.clientAssertion(connection, key, Instant.now()));
        } else if (OAuthConfig.CLIENT_AUTH_POST.equals(oauth.getClientAuthMethod())) {
            body.put("client_id", oauth.getClientId());
            body.put("client_secret", clientCredential);
        } else {
            // HTTP Basic is the default because RFC 6749 §2.3.1 says servers MUST
            // support it, while client_secret_post is optional.
            String credentials = urlEncode(oauth.getClientId()) + ":" + urlEncode(clientCredential);
            request.header("Authorization", "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8)));
        }
    }

    /**
     * Maps a non-2xx token response onto terminal-versus-transient.
     * <p>
     * The response BODY is parsed for the OAuth {@code error} code and nothing else
     * is quoted back: a token endpoint's error body can echo request material, and
     * this message reaches logs and, for the callback, a browser.
     */
    private static ConnectionException errorFor(ConnectionConfiguration connection, OutboundResponse<String> response) {
        String errorCode = "unknown_error";
        try {
            JsonNode json = MAPPER.readTree(response.body());
            if (json.hasNonNull("error")) {
                errorCode = json.get("error").asText();
            }
        } catch (Exception ignored) {
            // A non-JSON error body is itself only worth its status code.
        }
        boolean terminal = TERMINAL_ERRORS.contains(errorCode);
        LOGGER.warnf("Token endpoint for connection '%s' returned HTTP %d (%s)", sanitize(connection.getName()), response.status(),
                sanitize(errorCode));
        if (terminal) {
            boolean serviceAccount = connection.getAuthType() != null && connection.getAuthType().isServiceAccount();
            return new ConnectionException(ConnectionException.Reason.GRANT_UNUSABLE, "The provider rejected the grant for connection '"
                    + connection.getName() + "' (" + errorCode + "). " + (serviceAccount
                            ? "This connection signs in as an application: check its client id and its secret or private key, and that the "
                                    + "account still exists at the provider. The next use tries again."
                            : "The user must reconnect."));
        }
        // 5xx and rate limiting are the provider having a bad day, not a dead grant.
        return new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Token endpoint for connection '"
                + connection.getName() + "' returned HTTP " + response.status() + " (" + errorCode + "). The grant is unchanged.");
    }

    /**
     * Reads a 2xx body as an RFC 6749 §5.1 token response.
     * <p>
     * A 2xx that is not a token response — an HTML maintenance page behind a
     * misbehaving load balancer, an empty body, JSON with no {@code access_token} —
     * is the endpoint being unavailable, not the grant being dead. Only a provider
     * error body naming {@code invalid_grant}, {@code invalid_client} or
     * {@code unauthorized_client} is terminal (see {@link #errorFor}); everything
     * else leaves the grant untouched for the next request to retry. Reporting it
     * as terminal wrote {@code REFRESH_FAILED} for every user of the connection
     * during a provider's bad minute.
     */
    private static TokenResponse parse(ConnectionConfiguration connection, String body) {
        try {
            JsonNode json = MAPPER.readTree(body);
            String accessToken = json.path("access_token").asText(null);
            if (accessToken == null || accessToken.isBlank()) {
                throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Token endpoint for connection '"
                        + connection.getName() + "' returned 200 with no access_token. The grant is unchanged; the next request will retry.");
            }
            String refreshToken = json.path("refresh_token").asText(null);
            Duration expiresIn = json.hasNonNull("expires_in")
                    ? Duration.ofSeconds(json.get("expires_in").asLong())
                    : TokenResponse.DEFAULT_LIFETIME;
            if (expiresIn.isNegative() || expiresIn.isZero()) {
                expiresIn = TokenResponse.DEFAULT_LIFETIME;
            }
            // Anything positive is passed through as the provider stated it, however
            // short. Rounding a legal expires_in=20 up to something comfortable would
            // mean sending a token the provider has already expired; the service side
            // absorbs a short lifetime by shrinking its expiry margin instead — see
            // OAuthTokenService.effectiveMargin.
            List<String> scopes = new ArrayList<>();
            String granted = json.path("scope").asText(null);
            if (granted != null && !granted.isBlank()) {
                scopes.addAll(List.of(granted.trim().split("\\s+")));
            }
            return new TokenResponse(accessToken, refreshToken, expiresIn, scopes);
        } catch (ConnectionException e) {
            throw e;
        } catch (Exception e) {
            throw new ConnectionException(ConnectionException.Reason.TOKEN_ENDPOINT_UNAVAILABLE, "Token endpoint for connection '"
                    + connection.getName() + "' returned a body that is not a token response. The grant is unchanged; the next request "
                    + "will retry.", e);
        }
    }

    /**
     * The connection's timeout, bounded by {@link #MAX_TIMEOUT}. Clamped rather
     * than rejected at write time so an existing config keeps working; the bound is
     * what keeps the refresh lease meaningful either way.
     */
    static Duration effectiveTimeout(ConnectionConfiguration connection) {
        if (connection.getTimeoutMs() == null || connection.getTimeoutMs() <= 0) {
            return DEFAULT_TIMEOUT;
        }
        Duration configured = Duration.ofMillis(connection.getTimeoutMs());
        if (configured.compareTo(MAX_TIMEOUT) > 0) {
            LOGGER.warnf("Connection '%s' sets timeoutMs=%d, above the %ds ceiling that keeps the refresh lease meaningful — clamping.",
                    sanitize(connection.getName()), connection.getTimeoutMs(), MAX_TIMEOUT.toSeconds());
            return MAX_TIMEOUT;
        }
        return configured;
    }

    private static String encodeForm(Map<String, String> form) {
        var encoded = new StringBuilder();
        form.forEach((key, value) -> {
            if (!encoded.isEmpty()) {
                encoded.append('&');
            }
            encoded.append(urlEncode(key)).append('=').append(urlEncode(value));
        });
        return encoded.toString();
    }

    private static String urlEncode(String value) {
        return value == null ? "" : URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
