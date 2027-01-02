/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.rest;

import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.integrations.teams.TeamsActivityHandler;
import ai.labs.eddi.integrations.teams.TeamsHitlSupport;
import ai.labs.eddi.integrations.teams.TeamsMetrics;
import ai.labs.eddi.integrations.teams.TeamsTokenVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The Bot Connector messaging endpoint of every Teams integration:
 * {@code POST /integrations/teams/messages}, the URL an Azure Bot's "Messaging
 * endpoint" names.
 * <p>
 * Public at the HTTP layer (the Bot Connector sends no EDDI credential); every
 * request is authenticated by its Bot Connector JWT
 * ({@link TeamsTokenVerifier}) before its body is acted on, and refused with
 * 401 (403 for a key not endorsed for the channel) otherwise. A verified
 * activity is de-duplicated by (app id, conversation, activity id),
 * acknowledged with 200 at once, and processed in the background — the Bot
 * Connector expects a prompt answer and retries a delivery it saw fail.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@Path("/integrations/teams")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Integrations / Teams", description = "Microsoft Teams (Bot Connector) messaging endpoint")
@PermitAll
@OrgBound
public class RestTeamsWebhook {

    private static final Logger LOGGER = Logger.getLogger(RestTeamsWebhook.class);
    private static final long REFUSAL_WARN_INTERVAL_MS = 60_000;

    static final Duration DEDUP_WINDOW = Duration.ofMinutes(10);

    private final TeamsTokenVerifier verifier;
    private final TeamsActivityHandler handler;
    private final ObjectMapper objectMapper;
    private final ICache<String, Boolean> dedup;
    private final int maxBodyBytes;
    private final TeamsMetrics metrics;
    private final AtomicLong lastRefusalWarnMs = new AtomicLong(Long.MIN_VALUE);
    private final TeamsHitlSupport hitl;

    /** Name of the invoke an Adaptive Card Action.Execute sends. */
    static final String INVOKE_CARD_ACTION = "adaptiveCard/action";

    @Inject
    public RestTeamsWebhook(TeamsTokenVerifier verifier, TeamsActivityHandler handler, TeamsHitlSupport hitl, ObjectMapper objectMapper,
            ICacheFactory cacheFactory, TeamsMetrics metrics,
            @ConfigProperty(name = "eddi.teams.max-body-bytes", defaultValue = "262144") int maxBodyBytes) {
        this.metrics = metrics != null ? metrics : TeamsMetrics.none();
        this.verifier = verifier;
        this.handler = handler;
        this.hitl = hitl;
        this.objectMapper = objectMapper;
        this.dedup = cacheFactory.getCache(CacheFactory.TEAMS_ACTIVITY_DEDUP, DEDUP_WINDOW);
        this.maxBodyBytes = maxBodyBytes;
    }

    @POST
    @Path("/messages")
    @Consumes(MediaType.WILDCARD)
    public Response messages(@HeaderParam(HttpHeaders.AUTHORIZATION) String authorization,
                             @HeaderParam(HttpHeaders.CONTENT_LENGTH) Long contentLength, InputStream body) {
        if (contentLength != null && contentLength > maxBodyBytes) {
            return Response.status(413).build();
        }
        byte[] raw;
        try {
            raw = body == null ? new byte[0] : body.readNBytes(maxBodyBytes + 1);
        } catch (IOException e) {
            return Response.status(400).build();
        }
        return messages(authorization, raw);
    }

    /**
     * Whether a refusal may be logged at WARN now: the first one, then at most one
     * a minute. Package-private for tests.
     */
    boolean refusalWarningDue() {
        long now = System.currentTimeMillis();
        long last = lastRefusalWarnMs.get();
        boolean due = last == Long.MIN_VALUE || now - last >= REFUSAL_WARN_INTERVAL_MS;
        return due && lastRefusalWarnMs.compareAndSet(last, now);
    }

    /** Everything after the body was read. Package-private for tests. */
    Response messages(String authorization, byte[] raw) {
        if (raw.length > maxBodyBytes) {
            return Response.status(413).build();
        }
        JsonNode activity;
        try {
            activity = objectMapper.readTree(raw);
        } catch (IOException e) {
            activity = null;
        }
        // An unparseable body still has to be authenticated first, so a probe learns
        // nothing about it; it is refused like a missing token.
        String serviceUrl = activity == null ? null : text(activity, "serviceUrl");
        String channelId = activity == null ? null : text(activity, "channelId");
        TeamsTokenVerifier.Verification verification = verifier.verify(authorization, serviceUrl, channelId, handler::isKnownApp);
        if (!verification.valid()) {
            // Anyone can post here, so a refusal is logged at WARN at most once a
            // minute; every one is counted in eddi_teams_requests_refused_total.
            if (refusalWarningDue()) {
                LOGGER.warnf("Teams activity refused: %s. Further refusals in the next minute are counted in "
                        + "eddi_teams_requests_refused_total and logged at DEBUG.", verification.outcome());
            } else {
                LOGGER.debugf("Teams activity refused: %s", verification.outcome());
            }
            metrics.refused(verification.outcome());
            int status = switch (verification.outcome()) {
                case ENDORSEMENT -> 403;
                // Undecided, not refused: a redelivery may be verified.
                case KEYS_UNAVAILABLE -> 503;
                default -> 401;
            };
            return Response.status(status).build();
        }
        if (activity == null || !activity.isObject()) {
            return Response.status(400).build();
        }
        if ("invoke".equals(text(activity, "type"))) {
            // A card action is answered synchronously with the card that replaces it.
            // Not de-duplicated: the decision itself is idempotent (a card resolves only
            // the pause it was posted for), and a retry must get a card back.
            if (!INVOKE_CARD_ACTION.equals(text(activity, "name"))) {
                return Response.ok().build();
            }
            Map<String, Object> body;
            try {
                body = hitl.handleInvoke(verification.appId(), activity);
            } catch (RuntimeException e) {
                // Teams expects the {statusCode,type,value} body even on failure; a 500
                // shows the approver a generic error and loses the card's state.
                LOGGER.warnf("Teams card action failed: %s", e.getMessage());
                body = TeamsHitlSupport.messageResponse(TeamsHitlSupport.RETRY);
            }
            return Response.ok(body, MediaType.APPLICATION_JSON).build();
        }
        String activityId = text(activity, "id");
        String conversationId = text(activity.path("conversation"), "id");
        String key = null;
        if (activityId != null && conversationId != null) {
            key = verification.appId() + "|" + conversationId + "|" + activityId;
            Boolean claimed;
            try {
                claimed = dedup.putIfAbsent(key, Boolean.TRUE);
            } catch (ClusterUnavailableException e) {
                // Cluster mode, NATS unreachable, eddi.cluster.degraded.nonces=reject: the
                // claim cannot be checked cluster-wide, and a claim on this node only would
                // let a redelivery that another node already took run a second time.
                // Refused retryably; the Bot Connector delivers it again.
                if (refusalWarningDue()) {
                    LOGGER.warnf("Teams activity refused: de-duplication unavailable (NATS unreachable). Further refusals in the "
                            + "next minute are counted in eddi_teams_activities_total{outcome=\"dedup_unavailable\"} and logged at DEBUG.");
                } else {
                    LOGGER.debugf("Teams activity %s refused: de-duplication unavailable", sanitize(activityId));
                }
                metrics.activity(TeamsMetrics.DEDUP_UNAVAILABLE);
                return Response.status(503).build();
            }
            if (claimed != null) {
                LOGGER.debugf("Duplicate Teams activity %s — skipping", sanitize(activityId));
                metrics.activity(TeamsMetrics.DUPLICATE);
                return Response.ok().build();
            }
        }
        try {
            handler.handleAsync(verification.appId(), activity);
        } catch (RuntimeException e) {
            // Nothing took the activity (every processing slot is busy, or the node is
            // shutting down): release the key so a redelivery, perhaps on another
            // node, is handled, not dropped as a duplicate.
            if (key != null) {
                try {
                    dedup.remove(key, Boolean.TRUE);
                } catch (ClusterUnavailableException unavailable) {
                    // NATS went away after the claim: the shared claim stays until it
                    // expires, so a redelivery inside the window is answered as a duplicate.
                    LOGGER.debugf("Teams activity %s: claim not released, NATS unreachable", sanitize(activityId));
                }
            }
            if (e instanceof RejectedExecutionException) {
                // Busy: counted as such; one WARN per request would flood the log under load.
                LOGGER.debugf("Teams activity %s refused: %s", sanitize(activityId), e.getMessage());
            } else {
                LOGGER.warnf("Teams activity %s could not be handed on: %s", sanitize(activityId), e.getMessage());
            }
            return Response.status(503).build();
        }
        return Response.ok().build();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
