/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.openai;

import ai.labs.eddi.engine.org.OrgNeutral;
import ai.labs.eddi.integrations.channels.HmacSignatures;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.ext.Provider;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Authenticates callers of the {@code /v1} OpenAI-compatible surface and
 * resolves the EDDI {@code userId} the conversation runs as.
 * <p>
 * <b>Two modes, selected by {@code eddi.openai-compat.http-policy}:</b>
 * <ul>
 * <li><b>{@code permit}</b> (default) — Quarkus lets {@code /v1/*} through
 * unauthenticated and this filter enforces the shared API key. Necessary
 * because Open WebUI sends an opaque {@code sk-…} secret, which the OIDC
 * mechanism would reject as a malformed JWT long before any application code
 * ran. The {@code permit} permission alone does not prevent that, because
 * authentication is proactive; {@link OpenAiPermitModeAuthMechanism} is what
 * keeps OIDC from verifying the key.</li>
 * <li><b>{@code authenticated}</b> — Quarkus OIDC has already validated a real
 * bearer token; this filter requires it to hold one of
 * {@link #CONVERSING_ROLES} (with {@code authorization.enabled=true}) and reads
 * the resulting identity.</li>
 * </ul>
 * <p>
 * <b>On trusting {@code X-OpenWebUI-User-Id}:</b> the header is believed only
 * when the caller already proved possession of the API key, i.e. Open WebUI
 * acts as a trusted proxy that has authenticated its own users. This is a
 * deliberate delegation, not an oversight — but it means a leaked key permits
 * impersonating any Open WebUI user. Set {@code trust-user-headers=false} to
 * disable it.
 * <p>
 * The header value is namespaced to {@code openwebui:<id>}
 * ({@link OpenAiUserIdentity}) before it becomes the EDDI {@code userId}, so a
 * self-asserted header can never equal a bare OIDC principal — the leaked-key
 * reach stays within Open WebUI's own users and does not cross into OIDC-owned
 * identities. OIDC principals (in {@code authenticated} mode) are used as-is.
 *
 * @since 6.1.0
 */
@Provider
@OrgNeutral("compares the bearer with the configured /v1 key; reads no stored data (per-org keys: plan §7.1)")
public class OpenAiAuthFilter implements ContainerRequestFilter {

    private static final Logger LOGGER = Logger.getLogger(OpenAiAuthFilter.class);

    /**
     * First path segment this filter guards ({@code /v1} and everything below).
     * Everything else passes untouched.
     */
    private static final String GUARDED_SEGMENT = "v1";

    private static final String BEARER_PREFIX = "Bearer ";

    /** Open WebUI's per-chat identifier — the per-conversation session key. */
    public static final String HEADER_CHAT_ID = "X-OpenWebUI-Chat-Id";

    /** Open WebUI's authenticated user id. */
    public static final String HEADER_USER_ID = "X-OpenWebUI-User-Id";

    /** Request property under which the resolved EDDI userId is published. */
    public static final String PROP_USER_ID = "eddi.openai.userId";

    /**
     * The EDDI roles that may converse through {@code /v1} in OIDC mode — the tier
     * {@code POST /agents/{id}/start} and the A2A JSON-RPC endpoint require.
     */
    static final List<String> CONVERSING_ROLES = List.of("eddi-admin", "eddi-editor", "eddi-user");

    private final OpenAiCompatConfig config;
    private final SecurityIdentity securityIdentity;
    private final boolean authorizationEnabled;

    @Inject
    public OpenAiAuthFilter(OpenAiCompatConfig config, SecurityIdentity securityIdentity,
            @ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled) {
        this.config = config;
        this.securityIdentity = securityIdentity;
        this.authorizationEnabled = authorizationEnabled;
    }

    @Override
    public void filter(ContainerRequestContext requestContext) {
        String path = requestContext.getUriInfo().getPath();
        if (path == null || !isGuarded(path)) {
            return;
        }

        if (!config.isEnabled()) {
            // The disabled-endpoint error, the same one the resource gives, so the
            // reason is explicit rather than an authentication failure. Answered here
            // rather than left to the resource because a filter runs before the
            // request body is read: with the adapter off, nobody can make EDDI parse
            // and bind a /v1 body (into Jackson 2 trees, since Quarkus 4) for free.
            requestContext.abortWith(new OpenAiExceptionMapper().toResponse(RestOpenAiAdapter.disabledError()));
            return;
        }

        if (!config.isOidcMode() && !authenticateWithApiKey(requestContext)) {
            return;
        }

        if (config.isOidcMode() && authorizationEnabled && !holdsConversingRole()) {
            // OIDC mode had no role gate at all: any token the realm issues — a
            // service account, a user stripped of every EDDI role — could list the
            // deployed agents and converse with them, which /agents/{id}/start and A2A
            // refuse to the same token. The shared-key mode is unaffected: that caller
            // is Open WebUI acting for its own users, and holds no EDDI identity.
            LOGGER.debugf("Rejected /v1 request: the caller holds none of %s", CONVERSING_ROLES);
            requestContext.abortWith(Response.status(Response.Status.FORBIDDEN)
                    .entity(OpenAiApiException.forbidden("This token holds no EDDI role that may converse with agents (one of "
                            + String.join(", ", CONVERSING_ROLES) + ").").toErrorResponse())
                    .type(MediaType.APPLICATION_JSON)
                    .build());
            return;
        }

        String userId = resolveUserId(requestContext);
        if (userId == null) {
            abort(requestContext, Response.Status.UNAUTHORIZED.getStatusCode(),
                    "Could not determine the calling user. Send X-OpenWebUI-User-Id "
                            + "(with eddi.openai-compat.trust-user-headers=true), authenticate via OIDC, "
                            + "or set eddi.openai-compat.allow-anonymous=true.");
            return;
        }
        requestContext.setProperty(PROP_USER_ID, userId);
    }

    private boolean holdsConversingRole() {
        if (securityIdentity == null || securityIdentity.isAnonymous()) {
            // Anonymous reaches here only if the HTTP policy let it through; the
            // userId resolution below refuses it with a 401.
            return true;
        }
        for (String role : CONVERSING_ROLES) {
            if (securityIdentity.hasRole(role)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @return {@code true} when the request may proceed; {@code false} when this
     *         method has already aborted it
     */
    private boolean authenticateWithApiKey(ContainerRequestContext requestContext) {
        if (!config.hasApiKey()) {
            // No key configured. OpenAiStartupGuard refuses this combination when
            // authorization is on, so reaching here means an intentionally open
            // deployment (dev mode, or a network-isolated instance).
            return true;
        }

        String presented = bearerToken(requestContext.getHeaderString(HttpHeaders.AUTHORIZATION));
        if (presented == null || !HmacSignatures.constantTimeEquals(presented, config.getApiKey())) {
            LOGGER.debugf("Rejected /v1 request with %s API key",
                    presented == null ? "missing" : "invalid");
            abort(requestContext, Response.Status.UNAUTHORIZED.getStatusCode(),
                    "Incorrect API key provided.");
            return false;
        }
        return true;
    }

    /**
     * Resolve the EDDI userId, in precedence order: OIDC principal, then the
     * trusted Open WebUI header, then the anonymous default when explicitly
     * allowed. {@code null} means "refuse" — serving an unidentifiable caller would
     * merge every such caller into one shared conversation, and therefore one
     * shared memory.
     */
    private String resolveUserId(ContainerRequestContext requestContext) {
        if (config.isOidcMode()) {
            if (securityIdentity != null && !securityIdentity.isAnonymous()
                    && securityIdentity.getPrincipal() != null) {
                String name = securityIdentity.getPrincipal().getName();
                if (OpenAiUserIdentity.isNamespaced(name)) {
                    // openwebui: is reserved for header-derived ids. An OIDC principal
                    // carrying it would share an identity with the shared-key caller who
                    // names the rest of it in X-OpenWebUI-User-Id — refuse, never serve
                    // it as anonymous either.
                    LOGGER.warnf("Refusing an OIDC principal that carries the reserved '%s' prefix",
                            OpenAiUserIdentity.PREFIX);
                    return null;
                }
                if (isDefaultUser(name)) {
                    // The anonymous default is the owner of every unauthenticated /v1
                    // conversation (allow-anonymous=true). An OIDC account that happens
                    // to carry exactly that name would own all of them — and their
                    // memory. Refused, like the reserved prefix above.
                    LOGGER.warn("Refusing an OIDC principal whose name equals the /v1 anonymous default user "
                            + "(eddi.openai-compat.default-user)");
                    return null;
                }
                if (name != null && !name.isBlank()) {
                    return name;
                }
            }
        } else if (config.isTrustUserHeaders()) {
            String header = requestContext.getHeaderString(HEADER_USER_ID);
            if (header != null && !header.isBlank()) {
                // Namespace the self-asserted header value so it can never equal a
                // bare OIDC principal (or any other identity source). The /v1 trust
                // model is unchanged — a leaked key still impersonates any Open WebUI
                // user — but that reach no longer crosses into OIDC-owned users.
                return OpenAiUserIdentity.namespace(header.trim());
            }
        }

        return config.isAllowAnonymous() ? config.getDefaultUser() : null;
    }

    /**
     * Whether {@code name} is the configured anonymous default user, ignoring case
     * and padding.
     */
    private boolean isDefaultUser(String name) {
        String defaultUser = config.getDefaultUser();
        return name != null && defaultUser != null && !defaultUser.isBlank() && name.strip().equalsIgnoreCase(defaultUser.strip());
    }

    /**
     * Path matching, tolerant of the leading slash JAX-RS may or may not include.
     * <p>
     * <b>Why returning {@code false} here cannot bypass authentication.</b> CodeQL
     * reports {@code java/user-controlled-bypass} against the early return in
     * {@link #filter}, on the grounds that a user-controlled path decides whether
     * an authentication check runs. It does — but this filter is not the only thing
     * standing in front of those paths, and it is not the first.
     * <p>
     * {@code application.properties} ends with a catch-all,
     * {@code quarkus.http.auth.permission.authenticated.paths=/,/*} at policy
     * {@code authenticated}. Quarkus HTTP authorization runs <em>before</em> JAX-RS
     * request filters, so any path this method declines has already been required
     * to authenticate. The single exception is {@code /v1/*}, which has its own
     * permission entry at policy {@code permit} precisely so the shared API key can
     * be checked <em>here</em> instead of being rejected at the OIDC layer — and
     * {@code permit} is exactly the set this method returns {@code true} for.
     * <p>
     * So the guard does not choose between "authenticated" and "anonymous". It
     * chooses between "the adapter's key check" and "Quarkus' own check", and
     * declining is the safe branch. Narrowing it would only mean applying an
     * OpenAI-specific key check to endpoints that are not the OpenAI adapter.
     */
    static boolean isGuarded(String path) {
        int start = 0;
        while (start < path.length() && path.charAt(start) == '/') {
            start++;
        }
        int end = path.indexOf('/', start);
        String firstSegment = end < 0 ? path.substring(start) : path.substring(start, end);
        // JAX-RS routes on segments with their matrix parameters removed, so
        // "v1;x/chat/completions" reaches the adapter's resource. Compare the same
        // matrix-free segment here, or that spelling would skip the key check.
        int matrix = firstSegment.indexOf(';');
        if (matrix >= 0) {
            firstSegment = firstSegment.substring(0, matrix);
        }
        return GUARDED_SEGMENT.equals(firstSegment);
    }

    private static String bearerToken(String authorizationHeader) {
        if (authorizationHeader == null) {
            return null;
        }
        String value = authorizationHeader.trim();
        if (value.length() <= BEARER_PREFIX.length()
                || !value.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return null;
        }
        return value.substring(BEARER_PREFIX.length()).trim();
    }

    private static void abort(ContainerRequestContext requestContext, int status, String message) {
        requestContext.abortWith(Response.status(status)
                .entity(OpenAiApiException.unauthorized(message).toErrorResponse())
                .type(MediaType.APPLICATION_JSON)
                .build());
    }
}
