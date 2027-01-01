/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord.rest;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.caching.CacheFactory;
import ai.labs.eddi.engine.caching.ICache;
import ai.labs.eddi.engine.caching.ICacheFactory;
import ai.labs.eddi.engine.cluster.ClusterUnavailableException;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.discord.DiscordApiClient;
import ai.labs.eddi.integrations.discord.DiscordAppEventHandler;
import ai.labs.eddi.integrations.discord.DiscordChannelType;
import ai.labs.eddi.integrations.discord.DiscordHitlSupport;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler;
import ai.labs.eddi.integrations.discord.DiscordKeyProofGate;
import ai.labs.eddi.integrations.discord.DiscordInteractionHandler.Triage;
import ai.labs.eddi.integrations.discord.DiscordMetrics;
import ai.labs.eddi.integrations.discord.DiscordSignatureVerifier;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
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
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * The HTTP endpoints of every Discord application: {@code POST
 * /integrations/discord/interactions/{applicationId}} (the Developer Portal's
 * "Interactions Endpoint URL") and {@code POST
 * /integrations/discord/events/{applicationId}} (its "Webhook Events URL").
 * <p>
 * Public at the HTTP layer; every request is verified before its body is read
 * as JSON:
 * <ol>
 * <li>The application is the path's. Its key is the {@code publicKey} its
 * integrations carry — the save-time proof made it Discord's own. Normally
 * there is exactly one; an application whose integrations disagree (a document
 * imported past the proof) is verified against at most {@link #MAX_KEYS}
 * distinct keys, the most common first, and the routed integration must then
 * hold the key that verified the request, so one bad document cannot answer for
 * the others nor make the endpoint fail Discord's probes for all of them.</li>
 * <li>{@link DiscordSignatureVerifier}: Ed25519 over timestamp + raw bytes,
 * within five minutes. Discord probes the endpoint with invalid signatures and
 * removes it if they are not answered with 401; everything that does not verify
 * — a missing header, an unknown application, a malformed key — gets that
 * 401.</li>
 * <li>The body's {@code application_id} must be the path's.</li>
 * </ol>
 * Then a PING is answered with a PONG, an interaction is de-duplicated by its
 * id, triaged ({@link DiscordInteractionHandler#triage}) and either refused
 * with an ephemeral message or deferred (type 5) within Discord's 3 seconds and
 * processed in the background. A webhook event is answered 204 and handled in
 * the background ({@link DiscordAppEventHandler}).
 *
 * @since 6.7.0
 */
@ApplicationScoped
@Path("/integrations/discord")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Integrations / Discord", description = "Discord HTTP interactions and webhook events")
// Discord sends no EDDI credential; every request is authenticated by its
// Ed25519 signature here (the HTTP policy permits the path).
@PermitAll
@OrgBound
public class RestDiscordWebhook {

    private static final Logger LOGGER = Logger.getLogger(RestDiscordWebhook.class);

    static final Duration DEDUP_WINDOW = Duration.ofMinutes(10);

    /** The most distinct keys a request is verified against, most common first. */
    static final int MAX_KEYS = 3;

    static final int INTERACTION_PING = 1;
    static final int EVENT_PING = 0;
    static final int EVENT = 1;

    static final String SIGNATURE_HEADER = "X-Signature-Ed25519";
    static final String TIMESTAMP_HEADER = "X-Signature-Timestamp";

    private final ChannelTargetRouter router;
    private final DiscordSignatureVerifier verifier;
    private final DiscordInteractionHandler interactions;
    private final DiscordAppEventHandler events;
    private final DiscordHitlSupport hitl;
    private final DiscordKeyProofGate keyProofs;
    private final ObjectMapper objectMapper;
    private final ICache<String, Boolean> dedup;
    private final DiscordMetrics metrics;
    private final int maxBodyBytes;

    @Inject
    public RestDiscordWebhook(ChannelTargetRouter router, DiscordSignatureVerifier verifier, DiscordInteractionHandler interactions,
            DiscordAppEventHandler events, DiscordHitlSupport hitl, DiscordKeyProofGate keyProofs, ObjectMapper objectMapper,
            ICacheFactory cacheFactory, DiscordMetrics metrics,
            @ConfigProperty(name = "eddi.discord.max-body-bytes", defaultValue = "262144") int maxBodyBytes) {
        this.router = router;
        this.verifier = verifier;
        this.interactions = interactions;
        this.events = events;
        this.hitl = hitl;
        this.keyProofs = keyProofs;
        this.objectMapper = objectMapper;
        this.dedup = cacheFactory.getCache(CacheFactory.DISCORD_INTERACTION_DEDUP, DEDUP_WINDOW);
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
        this.maxBodyBytes = maxBodyBytes;
    }

    @POST
    @Path("/interactions/{applicationId}")
    @Consumes(MediaType.WILDCARD)
    public Response interactions(@PathParam("applicationId") String applicationId, @HeaderParam(SIGNATURE_HEADER) String signature,
                                 @HeaderParam(TIMESTAMP_HEADER) String timestamp, @HeaderParam(HttpHeaders.CONTENT_LENGTH) Long contentLength,
                                 InputStream body) {
        Optional<byte[]> raw = read(contentLength, body);
        return raw.map(bytes -> interactions(applicationId, signature, timestamp, bytes)).orElseGet(RestDiscordWebhook::tooLarge);
    }

    @POST
    @Path("/events/{applicationId}")
    @Consumes(MediaType.WILDCARD)
    public Response events(@PathParam("applicationId") String applicationId, @HeaderParam(SIGNATURE_HEADER) String signature,
                           @HeaderParam(TIMESTAMP_HEADER) String timestamp, @HeaderParam(HttpHeaders.CONTENT_LENGTH) Long contentLength,
                           InputStream body) {
        Optional<byte[]> raw = read(contentLength, body);
        return raw.map(bytes -> events(applicationId, signature, timestamp, bytes)).orElseGet(RestDiscordWebhook::tooLarge);
    }

    /** Everything after the body was read. Package-private for tests. */
    Response interactions(String applicationId, String signature, String timestamp, byte[] raw) {
        String verifyingKey = verify(applicationId, signature, timestamp, raw);
        if (verifyingKey == null) {
            return unauthorized();
        }
        JsonNode node = readJson(raw);
        if (node == null) {
            return Response.status(400).build();
        }
        if (!applicationId.equals(text(node, "application_id"))) {
            LOGGER.warnf("[DISCORD] Interaction for application %s carries another application_id — refusing", sanitize(applicationId));
            metrics.refused("application_mismatch");
            return unauthorized();
        }
        int type = node.path("type").asInt(-1);
        if (type == INTERACTION_PING) {
            metrics.interaction(DiscordMetrics.PING);
            return Response.ok("{\"type\":1}", MediaType.APPLICATION_JSON).build();
        }
        String interactionId = text(node, "id");
        Boolean first = interactionId == null ? Boolean.TRUE : firstDelivery("i|" + applicationId + "|" + interactionId);
        if (first == null) {
            return Response.status(503).build();
        }
        if (!first) {
            // Never processed twice. The answer is a no-op deferral: the first delivery
            // owns the reply.
            metrics.interaction(DiscordMetrics.DUPLICATE);
            return Response.ok("{\"type\":5}", MediaType.APPLICATION_JSON).build();
        }
        if ((type == DiscordInteractionHandler.TYPE_MESSAGE_COMPONENT || type == DiscordInteractionHandler.TYPE_MODAL_SUBMIT)
                && hitl != null && DiscordHitlSupport.isApprovalAction(node)) {
            // An approval button or the review modal: answered synchronously (a
            // modal, the updated card, or an ephemeral refusal).
            return json(hitl.handle(applicationId, verifyingKey, node));
        }
        Triage triage = interactions.triage(applicationId, verifyingKey, node);
        if (triage.accepted() == null) {
            return ephemeral(triage.ephemeralText());
        }
        if (!interactions.dispatch(triage.accepted())) {
            return ephemeral(DiscordInteractionHandler.BUSY_TEXT);
        }
        return Response.ok("{\"type\":5}", MediaType.APPLICATION_JSON).build();
    }

    /** Everything after the body was read. Package-private for tests. */
    Response events(String applicationId, String signature, String timestamp, byte[] raw) {
        String verifyingKey = verify(applicationId, signature, timestamp, raw);
        if (verifyingKey == null) {
            return unauthorized();
        }
        JsonNode node = readJson(raw);
        if (node == null) {
            return Response.status(400).build();
        }
        if (!applicationId.equals(text(node, "application_id"))) {
            metrics.refused("application_mismatch");
            return unauthorized();
        }
        int type = node.path("type").asInt(-1);
        Boolean first = type == EVENT ? firstDelivery("e|" + applicationId + "|" + signature.toLowerCase(Locale.ROOT)) : Boolean.FALSE;
        if (first == null) {
            return Response.status(503).build();
        }
        if (first) {
            // An event carries no id. The same signed delivery replayed is dropped; a
            // genuine retry by Discord (for up to ten minutes, until it sees a 2xx) is
            // signed anew and processed again, which the event handlers tolerate: they
            // count, log and erase, all idempotent.
            events.dispatch(applicationId, verifyingKey, node.path("event"));
        }
        return Response.noContent().build();
    }

    /**
     * The key that verified the request, or {@code null} — after counting why.
     */
    String verify(String applicationId, String signature, String timestamp, byte[] raw) {
        if (!DiscordChannelType.isSnowflake(applicationId)) {
            metrics.refused("unknown_application");
            return null;
        }
        // Each distinct key with the number of integrations carrying it.
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (ChannelIntegrationConfiguration integration : router.integrationsDeclaringApplication(DiscordChannelType.ID, applicationId)) {
            String key = DiscordChannelType.publicKey(integration.getPlatformConfig());
            if (key == null) {
                continue;
            }
            if (!keyProofs.keyProven(integration)) {
                // Imported (or edited behind the save) with a key never proven to be the
                // application's: it verifies nothing until an administrator saves it.
                LOGGER.debugf("[DISCORD] Integration '%s' of application %s carries a public key that is not proven to be the "
                        + "application's; it is not used to verify requests until it is saved", sanitize(integration.getName()),
                        sanitize(applicationId));
                metrics.refused("key_not_proven");
                continue;
            }
            counts.merge(key, 1, Integer::sum);
        }
        if (counts.isEmpty()) {
            metrics.refused("unknown_application");
            return null;
        }
        if (counts.size() > 1) {
            // Only possible past the save-time proof (an import). The most common keys
            // are tried first, so a few odd documents cannot push Discord's key out of
            // the bounded set.
            LOGGER.warnf("[DISCORD] Application %s's integrations carry %d different public keys; only the integrations holding "
                    + "the key that verifies a request answer it", sanitize(applicationId), counts.size());
            metrics.keyDisagreement();
        }
        List<String> keys = counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder()))
                .limit(MAX_KEYS)
                .map(Map.Entry::getKey)
                .toList();
        DiscordSignatureVerifier.Outcome outcome = DiscordSignatureVerifier.Outcome.BAD_SIGNATURE;
        for (String key : keys) {
            outcome = verifier.verify(key, signature, timestamp, raw);
            if (outcome == DiscordSignatureVerifier.Outcome.VALID) {
                return key;
            }
            if (outcome != DiscordSignatureVerifier.Outcome.BAD_SIGNATURE) {
                // Missing headers, a stale timestamp: the same for every key.
                break;
            }
        }
        metrics.refused(outcome);
        return null;
    }

    private Optional<byte[]> read(Long contentLength, InputStream body) {
        if (contentLength != null && contentLength > maxBodyBytes) {
            metrics.refused("too_large");
            return Optional.empty();
        }
        byte[] raw;
        try {
            raw = body == null ? new byte[0] : body.readNBytes(maxBodyBytes + 1);
        } catch (IOException e) {
            raw = new byte[0];
        }
        if (raw.length > maxBodyBytes) {
            metrics.refused("too_large");
            return Optional.empty();
        }
        return Optional.of(raw);
    }

    private JsonNode readJson(byte[] raw) {
        try {
            JsonNode node = objectMapper.readTree(raw);
            return node != null && node.isObject() ? node : null;
        } catch (IOException e) {
            return null;
        }
    }

    private Response json(Map<String, Object> body) {
        try {
            return Response.ok(objectMapper.writeValueAsString(body), MediaType.APPLICATION_JSON).build();
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    private Response ephemeral(String text) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("content", text);
        data.put("flags", DiscordApiClient.FLAG_EPHEMERAL);
        data.put("allowed_mentions", Map.of("parse", List.of()));
        try {
            return Response.ok(objectMapper.writeValueAsString(Map.of("type", 4, "data", data)), MediaType.APPLICATION_JSON).build();
        } catch (IOException e) {
            return Response.serverError().build();
        }
    }

    /**
     * Whether this is the first delivery of {@code key}, or {@code null} when that
     * cannot be told. Clustered under the default
     * {@code eddi.cluster.degraded.nonces=reject}, the de-duplication fails closed
     * while NATS is unreachable: the caller answers 503 rather than trusting this
     * node's copy, which a redelivery reaching another node would pass. Discord
     * shows the user a failed interaction, and retries an event.
     */
    private Boolean firstDelivery(String key) {
        try {
            return dedup.putIfAbsent(key, Boolean.TRUE) == null;
        } catch (ClusterUnavailableException e) {
            metrics.refused("cluster_unavailable");
            LOGGER.warn("[DISCORD] Shared state is unreachable, so a delivery cannot be de-duplicated — refusing it (503)");
            return null;
        }
    }

    private static Response unauthorized() {
        return Response.status(401).entity("{\"error\":\"invalid request signature\"}").type(MediaType.APPLICATION_JSON).build();
    }

    private static Response tooLarge() {
        return Response.status(413).build();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
