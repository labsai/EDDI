/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.api.IRestLogAdmin;
import ai.labs.eddi.engine.model.Deployment;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.runtime.InstanceIdProducer;
import ai.labs.eddi.utils.PageBounds;
import io.quarkus.security.identity.SecurityIdentity;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.jwt.JsonWebToken;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * REST implementation for log administration — provides real-time SSE streaming
 * from the in-memory ring buffer and historical queries from the database.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@OrgBound
public class RestLogAdmin implements IRestLogAdmin {

    private static final Logger log = Logger.getLogger(RestLogAdmin.class);

    private static final long HEARTBEAT_INTERVAL_MS = 15_000;

    /** The history page size, as {@code IRestLogAdmin}'s {@code @DefaultValue}. */
    static final int DEFAULT_HISTORY_LIMIT = 100;

    private final BoundedLogStore boundedLogStore;
    private final IDatabaseLogs databaseLogs;
    private final InstanceIdProducer instanceIdProducer;
    private final LongSupplier clock;

    /**
     * The caller, read when a stream opens. Field-injected so the constructors keep
     * their signatures; null in tests that build this class by hand.
     */
    @Inject
    SecurityIdentity identity;

    /** Writes a stream's response head on the request thread. */
    @Inject
    SseResponseHead responseHead = SseResponseHead.NONE;

    @Inject
    public RestLogAdmin(BoundedLogStore boundedLogStore, IDatabaseLogs databaseLogs, InstanceIdProducer instanceIdProducer) {
        this(boundedLogStore, databaseLogs, instanceIdProducer, System::currentTimeMillis);
    }

    // Package-private constructor for testing — allows injecting a controllable
    // time source
    RestLogAdmin(BoundedLogStore boundedLogStore, IDatabaseLogs databaseLogs, InstanceIdProducer instanceIdProducer, LongSupplier clock) {
        this.boundedLogStore = boundedLogStore;
        this.databaseLogs = databaseLogs;
        this.instanceIdProducer = instanceIdProducer;
        this.clock = clock;
    }

    @Override
    public List<LogEntry> getRecentLogs(String agentId, String conversationId, String level, int limit) {
        PageBounds.requireLimit(limit);
        return boundedLogStore.getEntries(agentId, conversationId, level, limit);
    }

    @Override
    public List<LogEntry> getHistoryLogs(Deployment.Environment environment, String agentId, Integer agentVersion, String conversationId,
                                         String userId, String instanceId, Integer skip, Integer limit) {
        PageBounds.require(skip, limit);
        // Both log stores read a non-positive limit as "no limit" and collect every
        // matching record into one list, so limit=0 loaded the whole history onto the
        // heap. It gets the endpoint's default page instead.
        int effectiveLimit = limit == null || limit < 1 ? DEFAULT_HISTORY_LIMIT : limit;
        return databaseLogs.getLogs(environment, agentId, agentVersion, conversationId, userId, instanceId, skip, effectiveLimit);
    }

    @Override
    public void streamLogs(String agentId, String conversationId, String level, SseEventSink eventSink, Sse sse) {

        AtomicLong lastEventTime = new AtomicLong(clock.getAsLong());
        // Read here: the identity is bound to the request, not to the threads below.
        // The stream must not outlive the access token it was opened with — admin-only
        // log records would otherwise keep flowing to a revoked or expired token for up
        // to the 24 h lifetime. The client reconnects with its refreshed token, which
        // is checked again.
        final long tokenExpiresAt = tokenExpiry();

        // This request thread writes the response head, before a log record can
        // reach the listener below from another thread.
        responseHead.open(eventSink, sse);

        // Send initial batch from ring buffer
        List<LogEntry> initial = boundedLogStore.getEntries(agentId, conversationId, level, 50);
        for (int i = initial.size() - 1; i >= 0; i--) {
            // The token can expire while the batch is read or sent: stop at once rather
            // than finish sending administrative records to an expired token.
            if (isExpired(tokenExpiresAt)) {
                break;
            }
            sendEvent(eventSink, sse, initial.get(i), lastEventTime);
        }

        // Register listener for live push
        String listenerId = boundedLogStore.addListener(entry -> {
            if (eventSink.isClosed() || isExpired(tokenExpiresAt))
                return;

            // Apply filters
            if (agentId != null && !agentId.equals(entry.agentId()))
                return;
            if (conversationId != null && !conversationId.equals(entry.conversationId()))
                return;
            if (level != null && !boundedLogStore.meetsMinimumLevel(entry.level(), level))
                return;

            sendEvent(eventSink, sse, entry, lastEventTime);
        });

        // Clean up when the client disconnects, the token expires or after max lifetime
        Thread.ofVirtual().name("sse-log-cleanup-" + listenerId).start(() -> {
            long maxLifetimeMs = TimeUnit.HOURS.toMillis(24);
            long start = clock.getAsLong();
            try {
                while (!eventSink.isClosed() && (clock.getAsLong() - start) < maxLifetimeMs && !isExpired(tokenExpiresAt)) {
                    Thread.sleep(2000);
                    if ((clock.getAsLong() - lastEventTime.get()) > HEARTBEAT_INTERVAL_MS) {
                        try {
                            OutboundSseEvent heartbeat = sse.newEventBuilder()
                                    .comment("heartbeat")
                                    .build();
                            eventSink.send(heartbeat).exceptionally(t -> {
                                log.debugv("Failed to send heartbeat: {0}", t.getMessage());
                                return null;
                            });
                            lastEventTime.set(clock.getAsLong());
                        } catch (Exception e) {
                            // Client likely disconnected — will be caught by isClosed() check
                            break;
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    boundedLogStore.removeListener(listenerId);
                    if (!eventSink.isClosed()) {
                        eventSink.close();
                    }
                    log.debugv("SSE log listener {0} removed (client disconnected or max lifetime reached)", listenerId);
                } catch (Exception e) {
                    // CDI container may already be shut down (e.g. during test teardown) —
                    // swallow to avoid noisy "ArC container not initialized" stacktraces
                }
            }
        });

        log.debugv("SSE log stream started (listenerId={0}, agentId={1}, level={2})", listenerId, sanitize(agentId),
                sanitize(level));
    }

    /** When the caller's access token expires (epoch millis), or 0 without one. */
    long tokenExpiry() {
        if (identity != null && identity.getPrincipal() instanceof JsonWebToken jwt && jwt.getExpirationTime() > 0) {
            return jwt.getExpirationTime() * 1000L;
        }
        return 0;
    }

    private boolean isExpired(long tokenExpiresAt) {
        return tokenExpiresAt > 0 && clock.getAsLong() >= tokenExpiresAt;
    }

    @Override
    public InstanceInfo getInstanceId() {
        return new InstanceInfo(instanceIdProducer.getInstanceId());
    }

    private void sendEvent(SseEventSink eventSink, Sse sse, LogEntry entry, AtomicLong lastEventTime) {
        try {
            OutboundSseEvent event = sse.newEventBuilder().name("log").mediaType(MediaType.APPLICATION_JSON_TYPE).data(LogEntry.class, entry).build();
            eventSink.send(event).exceptionally(t -> {
                log.debugv("Failed to send SSE log event: {0}", t.getMessage());
                return null;
            });
            lastEventTime.set(clock.getAsLong());
        } catch (Exception e) {
            log.debugv("Error sending SSE log event: {0}", e.getMessage());
        }
    }
}
