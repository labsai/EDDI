/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.mcp;

import ai.labs.eddi.engine.org.OrgNeutral;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.filters.Filters;
import io.quarkus.vertx.http.runtime.security.QuarkusHttpUser;
import io.quarkus.vertx.http.runtime.security.SecurityHandlerPriorities;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.time.Duration;
import java.util.List;
import java.util.Locale;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * Keeps an MCP session with the account that opened it.
 * <p>
 * The MCP server hands out a session id ({@code Mcp-Session-Id}) and keeps the
 * session's state — its event stream above all — under that id alone. Every
 * request is authenticated and every tool call is authorized by its own token;
 * the id itself carries no owner. This filter records who opened each session
 * and answers a request from anybody else as if the session did not exist.
 *
 * <h3>What "the same caller" means</h3> The principal name, not the token: a
 * client that renews its access token keeps its session, and so does a second
 * token of the same account.
 *
 * <h3>Why 404</h3> It is what the server answers for a session it does not
 * know, and what the protocol tells a client to react to by starting a new
 * session. A caller therefore learns nothing about whether somebody else's id
 * is live, and a well-behaved client that somehow holds a foreign id recovers
 * by itself.
 *
 * <h3>Scope</h3> Sessions live in the memory of the node that created them, and
 * so does this record; both are lost together on a restart. The record expires
 * a little after the server's own idle timeout, and a session whose record is
 * gone is refused rather than let through, so it can never outlive its owner
 * check. The older SSE transport names its session in the path
 * ({@code …/messages/<id>}) and announces the id only inside the event stream,
 * where this filter cannot see it; there the first request that uses an id
 * claims it, which is the stream's opener unless the unguessable id has leaked
 * before its first use.
 * <p>
 * With authorization off every caller is the same anonymous caller, so the
 * filter is not registered at all.
 */
@ApplicationScoped
@OrgNeutral("matches an MCP session id against the principal that opened it; reads no org data")
public class McpSessionOwnership {

    private static final Logger LOGGER = Logger.getLogger(McpSessionOwnership.class);

    /** The header the MCP server names a session with. */
    static final String SESSION_HEADER = "Mcp-Session-Id";

    /** Below authentication and authorization, so the caller is known. */
    static final int PRIORITY = SecurityHandlerPriorities.AUTHORIZATION - 50;

    /** Sessions refused because another account named them. */
    static final String REFUSED_METRIC = "eddi.mcp.session.refused";

    /** How long a record outlives the server's idle timeout. */
    private static final Duration MARGIN = Duration.ofMinutes(5);

    private static final long MAX_SESSIONS = 200_000;

    /** The principal of a request nobody signed. */
    static final String ANONYMOUS = "";

    private static final String NOT_FOUND_BODY = "{\"jsonrpc\":\"2.0\",\"error\":{\"code\":-32001,\"message\":\"Session not found\"},\"id\":null}";

    private final boolean active;
    /** The MCP endpoint's path as configured, and the same below the HTTP root. */
    private final String rootPath;
    private final String prefixedRootPath;
    private final String messagesPrefix;
    private final Cache<String, String> owners;
    private final Counter refused;

    @Inject
    public McpSessionOwnership(@ConfigProperty(name = "authorization.enabled", defaultValue = "false") boolean authorizationEnabled,
            @ConfigProperty(name = "eddi.mcp.bind-sessions-to-caller", defaultValue = "true") boolean bindSessions,
            @ConfigProperty(name = "quarkus.mcp.server.http.root-path", defaultValue = "/mcp") String rootPath,
            @ConfigProperty(name = "quarkus.http.root-path", defaultValue = "/") String httpRootPath,
            @ConfigProperty(name = "quarkus.mcp.server.connection-idle-timeout", defaultValue = "30m") Duration idleTimeout,
            MeterRegistry meterRegistry) {
        this.active = authorizationEnabled && bindSessions;
        this.rootPath = segmentPath(rootPath, "/mcp");
        // The router sees the whole path, so under quarkus.http.root-path=/eddi the
        // endpoint is /eddi/mcp. Both spellings are matched: a request that reaches
        // the endpoint by either must not pass unchecked.
        String httpRoot = segmentPath(httpRootPath, "");
        this.prefixedRootPath = httpRoot.isEmpty() ? this.rootPath : httpRoot + this.rootPath;
        this.messagesPrefix = this.rootPath + "/messages/";
        Duration keep = (idleTimeout == null || idleTimeout.isNegative() || idleTimeout.isZero() ? Duration.ofMinutes(30) : idleTimeout).plus(MARGIN);
        this.owners = Caffeine.newBuilder().expireAfterAccess(keep).maximumSize(MAX_SESSIONS).build();
        this.refused = meterRegistry.counter(REFUSED_METRIC);
    }

    /** {@code path} with one leading slash and no trailing one; "" for "/". */
    private static String segmentPath(String path, String fallback) {
        String value = path == null || path.isBlank() ? fallback : path.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value.isEmpty() || value.startsWith("/") ? value : "/" + value;
    }

    /**
     * The request path as the MCP endpoint's own path ({@code /mcp…}), with the
     * HTTP root taken off; null when the request is not for the endpoint.
     */
    String endpointPath(String path) {
        if (path == null) {
            return null;
        }
        for (String root : List.of(prefixedRootPath, rootPath)) {
            if (path.equals(root)) {
                return rootPath;
            }
            if (path.startsWith(root + "/")) {
                return rootPath + path.substring(root.length());
            }
        }
        return null;
    }

    void register(@Observes Filters filters) {
        if (active) {
            filters.register(this::handle, PRIORITY);
        }
    }

    void handle(RoutingContext context) {
        String path = endpointPath(context.normalizedPath());
        if (path == null) {
            context.next();
            return;
        }
        if (context.user() instanceof QuarkusHttpUser user) {
            proceed(context, path, principalOf(user.getSecurityIdentity()));
            return;
        }
        // No identity on the request yet: authentication is lazy, or the request is
        // unsigned. The deferred identity is resolved rather than read as "nobody",
        // or every signed caller would be the same anonymous owner.
        QuarkusHttpUser.getSecurityIdentity(context, null).subscribe().with(identity -> {
            if (identity == null && context.request().getHeader("Authorization") != null) {
                // Credentials that nothing has resolved: not an owner, and not anonymous.
                proceed(context, path, null);
            } else {
                proceed(context, path, principalOf(identity));
            }
        }, context::fail);
    }

    /**
     * @param path
     *            the request path as {@link #endpointPath} gives it
     * @param caller
     *            the principal name, {@link #ANONYMOUS} for an unsigned request, or
     *            null when the request carries credentials nobody resolved: such a
     *            request owns nothing and opens nothing this filter records
     */
    private void proceed(RoutingContext context, String path, String caller) {
        String session = context.request().getHeader(SESSION_HEADER);
        boolean named = session != null && !session.isBlank();
        // The old transport names its session in the path. Checked whenever the path
        // names one, with or without the header: a caller's own header must not
        // carry them past the owner check of somebody else's path session.
        String legacySession = legacySession(path);
        if (caller == null) {
            String claimed = named ? session : legacySession;
            if (claimed != null) {
                refuse(context, claimed, "an unresolved caller", false);
                return;
            }
            context.next();
            return;
        }
        if (named && !isOwner(session, caller, false)) {
            refuse(context, session, caller, owners.getIfPresent(session) != null);
            return;
        }
        if (legacySession != null && !isOwner(legacySession, caller, true)) {
            refuse(context, legacySession, caller, true);
            return;
        }
        if (named && path.equals(rootPath) && "DELETE".equals(context.request().method().name().toUpperCase(Locale.ROOT))) {
            // The owner ends the session. The record goes only once the endpoint has
            // really ended it: a DELETE that is refused, or that never reaches the
            // endpoint, leaves the session open, and its owner must keep it.
            context.addHeadersEndHandler(done -> {
                int status = context.response().getStatusCode();
                if (status >= 200 && status < 300) {
                    owners.invalidate(session);
                }
            });
        }
        if (!named && legacySession == null) {
            // Names no session, so it may be the request that opens one. The id appears
            // on the answer, and whoever sent this request is its owner.
            context.addHeadersEndHandler(done -> {
                String opened = context.response().headers().get(SESSION_HEADER);
                if (opened != null && !opened.isBlank()) {
                    owners.asMap().putIfAbsent(opened, caller);
                }
            });
        }
        context.next();
    }

    /**
     * Whether {@code caller} opened {@code session}.
     *
     * @param firstUseClaims
     *            for a session whose opening this filter cannot observe: an id seen
     *            for the first time then belongs to whoever presents it. Otherwise
     *            an unrecorded session is nobody's.
     */
    boolean isOwner(String session, String caller, boolean firstUseClaims) {
        String owner = owners.getIfPresent(session);
        if (owner == null && firstUseClaims) {
            owner = owners.asMap().putIfAbsent(session, caller);
            if (owner == null) {
                return true;
            }
        }
        return owner != null && owner.equals(caller);
    }

    /** Records {@code caller} as the one who opened {@code session}. */
    void recordOpened(String session, String caller) {
        owners.asMap().putIfAbsent(session, caller);
    }

    /** The session id of an old-transport message path, or {@code null}. */
    private String legacySession(String path) {
        if (!path.startsWith(messagesPrefix)) {
            return null;
        }
        String id = path.substring(messagesPrefix.length());
        int slash = id.indexOf('/');
        if (slash >= 0) {
            id = id.substring(0, slash);
        }
        return id.isBlank() ? null : id;
    }

    /**
     * The principal name of {@code identity}, {@link #ANONYMOUS} when nobody
     * signed.
     */
    static String principalOf(SecurityIdentity identity) {
        if (identity != null && !identity.isAnonymous() && identity.getPrincipal() != null && identity.getPrincipal().getName() != null) {
            return identity.getPrincipal().getName();
        }
        return ANONYMOUS;
    }

    private void refuse(RoutingContext context, String session, String caller, boolean belongsToAnother) {
        // The id is a bearer-like value: only a short prefix is logged.
        String shown = sanitize(session.length() > 8 ? session.substring(0, 8) : session);
        if (belongsToAnother) {
            refused.increment();
            LOGGER.warnf("[SECURITY] MCP session %s… was named by '%s', who did not open it; answered 404 like an unknown session.", shown,
                    sanitize(caller));
        } else {
            LOGGER.debugf("MCP session %s… is not known here (expired, or opened before a restart); answered 404.", shown);
        }
        context.response().setStatusCode(404).putHeader("Content-Type", "application/json").end(NOT_FOUND_BODY);
    }
}
