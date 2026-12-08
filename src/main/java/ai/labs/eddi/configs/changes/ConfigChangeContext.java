/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import java.util.concurrent.ConcurrentHashMap;
import java.util.Set;
import ai.labs.eddi.engine.security.CallerIdentity;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * The {@link ChangeContext} of the code running now.
 * <p>
 * Two places hold one, and the thread binding wins:
 * <ul>
 * <li><b>The thread</b>, bound with {@link #with(ChangeContext, Callable)} by
 * whatever writes configuration outside a plain REST request: an MCP tool call,
 * an import, a sync, a migration, a dynamic agent. The binding is restored in a
 * {@code finally}, so a pooled thread never carries one request's actor into
 * the next. This is the {@code CallerIdentityContext} pattern.</li>
 * <li><b>The HTTP request</b>, attached by {@code ConfigChangeRequestFilter}
 * before the resource method runs. It lives on the Vert.x routing context
 * rather than a {@link ThreadLocal}, so the response filters that write
 * descriptors read the same context whichever thread they run on.</li>
 * </ul>
 */
@ApplicationScoped
public class ConfigChangeContext {

    private static final Logger LOGGER = Logger.getLogger(ConfigChangeContext.class);

    /** Key of the request's context on the Vert.x routing context. */
    static final String REQUEST_KEY = "eddi.configChangeContext";

    private static final ThreadLocal<ChangeContext> BOUND = new ThreadLocal<>();

    private final Instance<CurrentVertxRequest> currentVertxRequest;
    private final Instance<SecurityIdentity> securityIdentity;
    private final Instance<CallerIdentityContext> callerIdentityContext;

    @Inject
    public ConfigChangeContext(Instance<CurrentVertxRequest> currentVertxRequest, Instance<SecurityIdentity> securityIdentity,
            Instance<CallerIdentityContext> callerIdentityContext) {
        this.currentVertxRequest = currentVertxRequest;
        this.securityIdentity = securityIdentity;
        this.callerIdentityContext = callerIdentityContext;
    }

    /** The bound context, else the request's, else {@code null}. */
    public ChangeContext current() {
        ChangeContext bound = BOUND.get();
        return bound != null ? bound : fromRequest();
    }

    /**
     * A context for work this process does on someone's behalf: an MCP tool call,
     * the cascade, an import, a dynamic agent. It keeps the actor, client, note and
     * changeset of the context in effect, so a cascade still carries the note its
     * request was saved with, and replaces origin and {@code via}. It keeps the
     * admission time too, so the erasure check of a write the cascade makes on
     * behalf of a request is measured from that request; with nothing in effect,
     * the work is admitted now.
     * <p>
     * With nothing in effect, the actor is the authenticated principal of the
     * active request, else the caller bound to this thread by
     * {@code CallerIdentityContext} (a conversation turn), else {@code system}.
     */
    public ChangeContext derive(ChangeOrigin origin, String via) {
        ChangeContext current = current();
        if (current != null) {
            // restoredFrom is left behind: it names a version of the resource the
            // request addressed, not of the others the derived work writes.
            return new ChangeContext(current.actor(), origin, current.client(), via, current.note(), current.changesetId(), null, null,
                    current.admittedAt() != null ? current.admittedAt() : ChangeContext.admittedNow());
        }
        return new ChangeContext(currentActor(), origin, null, via, null, UUID.randomUUID().toString(), null, null,
                ChangeContext.admittedNow());
    }

    private String currentActor() {
        // An anonymous request (authentication off) is still a person acting, not
        // EDDI: it is recorded as anonymous, as the request filter and the ledger do,
        // unless a bound caller says who it is.
        boolean anonymousRequest = false;
        try {
            if (securityIdentity != null && securityIdentity.isResolvable()) {
                SecurityIdentity identity = securityIdentity.get();
                if (identity != null && !identity.isAnonymous() && identity.getPrincipal() != null) {
                    String name = identity.getPrincipal().getName();
                    if (name != null && !name.isBlank()) {
                        return name;
                    }
                }
                anonymousRequest = identity != null;
            }
        } catch (RuntimeException e) {
            // No request context on this thread; fall through to the bound caller.
        }
        try {
            if (callerIdentityContext != null && callerIdentityContext.isResolvable()) {
                CallerIdentity caller = callerIdentityContext.get().current();
                if (caller != null && caller.userId() != null && !caller.userId().isBlank()) {
                    return caller.userId();
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("No bound caller to attribute a change to: %s", e.getMessage());
        }
        return anonymousRequest ? ChangeContext.ANONYMOUS_ACTOR : ChangeContext.SYSTEM_ACTOR;
    }

    /** Key of the set of events already recorded for the request. */
    static final String RECORDED_KEY = "eddi.configChangesRecorded";

    /**
     * Whether {@code key} is seen for the first time in the active HTTP request,
     * and remembers it. Without a request (a worker thread, a startup task) every
     * call is a first one.
     */
    @SuppressWarnings("unchecked")
    public boolean firstInRequest(String key) {
        try {
            if (currentVertxRequest == null || !currentVertxRequest.isResolvable()) {
                return true;
            }
            var routingContext = currentVertxRequest.get().getCurrent();
            if (routingContext == null) {
                return true;
            }
            Set<String> seen = routingContext.get(RECORDED_KEY);
            if (seen == null) {
                seen = ConcurrentHashMap.newKeySet();
                routingContext.put(RECORDED_KEY, seen);
            }
            return seen.add(key);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Attaches a context to the active HTTP request. */
    public void attachToRequest(ChangeContext context) {
        try {
            var routingContext = currentVertxRequest.get().getCurrent();
            if (routingContext != null) {
                routingContext.put(REQUEST_KEY, context);
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("No request to attach a change context to: %s", e.getMessage());
        }
    }

    private ChangeContext fromRequest() {
        try {
            if (currentVertxRequest == null || !currentVertxRequest.isResolvable()) {
                return null;
            }
            var routingContext = currentVertxRequest.get().getCurrent();
            return routingContext == null ? null : routingContext.get(REQUEST_KEY);
        } catch (RuntimeException e) {
            // No active request context: a worker thread, a startup task.
            return null;
        }
    }

    /**
     * Runs {@code work} with {@code context} bound to this thread, restoring the
     * previous binding afterwards.
     */
    public static <T> T with(ChangeContext context, Callable<T> work) throws Exception {
        ChangeContext previous = BOUND.get();
        bind(context);
        try {
            return work.call();
        } finally {
            bind(previous);
        }
    }

    /**
     * {@link #with(ChangeContext, Callable)} for work that throws nothing checked.
     */
    public static void run(ChangeContext context, Runnable work) {
        ChangeContext previous = BOUND.get();
        bind(context);
        try {
            work.run();
        } finally {
            bind(previous);
        }
    }

    /**
     * {@link #with(ChangeContext, Callable)} for work that returns a value and
     * throws nothing checked.
     */
    public static <T> T supply(ChangeContext context, Supplier<T> work) {
        ChangeContext previous = BOUND.get();
        bind(context);
        try {
            return work.get();
        } finally {
            bind(previous);
        }
    }

    /** The context bound to this thread, ignoring the request's. */
    public static ChangeContext bound() {
        return BOUND.get();
    }

    private static void bind(ChangeContext context) {
        if (context == null) {
            BOUND.remove();
        } else {
            BOUND.set(context);
        }
    }
}
