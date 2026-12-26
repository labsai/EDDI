/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack.rest;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.engine.org.OrgBound;
import ai.labs.eddi.integrations.channels.ChannelTargetRouter;
import ai.labs.eddi.integrations.slack.SlackEventHandler;
import ai.labs.eddi.integrations.slack.SlackInteractivityHandler;
import ai.labs.eddi.integrations.slack.SlackSignatureVerifier;
import ai.labs.eddi.integrations.slack.SlackWorkspaceVerifier;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.security.PermitAll;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.*;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.eclipse.microprofile.openapi.annotations.tags.Tag;
import org.jboss.logging.Logger;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * JAX-RS webhook endpoint for the Slack Events API and for Slack interactivity
 * ({@code POST /integrations/slack/events} and
 * {@code POST /integrations/slack/interactive}).
 * <p>
 * {@code /events} handles:
 * <ul>
 * <li><b>URL Verification</b> — Slack sends a challenge on app setup; we echo
 * it back.</li>
 * <li><b>Event Callbacks</b> — {@code app_mention} and {@code message} events
 * are delegated to {@link SlackEventHandler} for async processing.</li>
 * </ul>
 * <p>
 * {@code /interactive} receives the HITL Approve/Reject button and modal
 * payloads; see {@link #handleInteractive}.
 * <p>
 * Signing secrets are resolved from {@link ChannelTargetRouter}. Verification
 * is two-stage: the pooled set of all known secrets first rejects anything no
 * configured app signed, then — once the event's channel has been read — the
 * signature must match the secret of the integration that OWNS that channel. A
 * holder of one integration's secret therefore cannot drive another
 * integration's channel. An event whose channel nobody owns (a DM) is routed to
 * the integration whose secret actually signed it.
 * <p>
 * Critical: Slack expects HTTP 200 within 3 seconds. This endpoint responds
 * immediately and processes events asynchronously.
 *
 * @since 6.0.0
 */
@ApplicationScoped
@Path("/integrations/slack")
@Produces(MediaType.APPLICATION_JSON)
@Tag(name = "Integrations / Slack Webhook", description = "Slack Events API webhook receiver")
// Explicitly public: Slack calls these with no EDDI credential, and each
// request is authenticated by its Slack signature in the handler (the HTTP
// policy permits the path). quarkus.security.jaxrs.deny-unannotated-endpoints
// denies anything unannotated.
@PermitAll
@OrgBound
public class RestSlackWebhook {

    private static final Logger LOGGER = Logger.getLogger(RestSlackWebhook.class);
    private static final String CHANNEL_TYPE_SLACK = "slack";
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {
    };

    /** Default of {@code eddi.slack.max-body-bytes}. */
    static final int DEFAULT_MAX_BODY_BYTES = 1024 * 1024;

    private static final String INVALID_SIGNATURE = "{\"error\":\"Invalid signature\"}";

    private final ChannelTargetRouter channelTargetRouter;
    private final SlackSignatureVerifier signatureVerifier;
    private final SlackEventHandler eventHandler;
    private final SlackInteractivityHandler interactivityHandler;
    private final ObjectMapper objectMapper;
    private final SlackWorkspaceVerifier workspaceVerifier;
    private final int maxBodyBytes;

    @Inject
    public RestSlackWebhook(ChannelTargetRouter channelTargetRouter,
            SlackSignatureVerifier signatureVerifier,
            SlackEventHandler eventHandler,
            SlackInteractivityHandler interactivityHandler,
            ObjectMapper objectMapper,
            SlackWorkspaceVerifier workspaceVerifier,
            @ConfigProperty(name = "eddi.slack.max-body-bytes", defaultValue = "1048576") int maxBodyBytes) {
        this.channelTargetRouter = channelTargetRouter;
        this.signatureVerifier = signatureVerifier;
        this.eventHandler = eventHandler;
        this.interactivityHandler = interactivityHandler;
        this.objectMapper = objectMapper;
        this.workspaceVerifier = workspaceVerifier;
        this.maxBodyBytes = maxBodyBytes > 0 ? maxBodyBytes : DEFAULT_MAX_BODY_BYTES;
    }

    /** With the default body limit. */
    public RestSlackWebhook(ChannelTargetRouter channelTargetRouter,
            SlackSignatureVerifier signatureVerifier,
            SlackEventHandler eventHandler,
            SlackInteractivityHandler interactivityHandler,
            ObjectMapper objectMapper,
            SlackWorkspaceVerifier workspaceVerifier) {
        this(channelTargetRouter, signatureVerifier, eventHandler, interactivityHandler, objectMapper, workspaceVerifier,
                DEFAULT_MAX_BODY_BYTES);
    }

    /**
     * Receive Slack Events API webhooks. The body is read as a stream, at most
     * {@code eddi.slack.max-body-bytes} of it (413 above): the endpoint is public
     * and answers before any signature is known, so it must not buffer whatever an
     * anonymous caller sends.
     *
     * @return 200 OK (immediately) for valid requests; 403 for invalid signatures;
     *         413 for a body over the limit
     */
    @POST
    @Path("/events")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response handleEvents(InputStream body,
                                 @Context HttpHeaders httpHeaders,
                                 @HeaderParam("X-Slack-Signature") String signature,
                                 @HeaderParam("X-Slack-Request-Timestamp") String timestamp) {
        String rawBody = readBounded(body, httpHeaders);
        if (rawBody == null) {
            return tooLarge();
        }
        return handleEvents(rawBody, signature, timestamp);
    }

    /**
     * The events endpoint after the body has been read.
     *
     * @param rawBody
     *            the raw request body (needed for signature verification)
     * @param signature
     *            the X-Slack-Signature header
     * @param timestamp
     *            the X-Slack-Request-Timestamp header
     * @return 200 OK (immediately) for valid requests; 403 for invalid signatures
     */
    public Response handleEvents(String rawBody, String signature, String timestamp) {
        if (rawBody != null && rawBody.length() > maxBodyBytes) {
            return tooLarge();
        }

        // Step 1: Verify signature against all known signing secrets
        Set<String> signingSecrets = channelTargetRouter.getSigningSecrets("slack");
        if (!signatureVerifier.verify(timestamp, rawBody, signature, signingSecrets)) {
            LOGGER.warnf("Slack signature verification failed (timestamp=%s)", sanitize(timestamp));
            return Response.status(Response.Status.FORBIDDEN)
                    .entity("{\"error\":\"Invalid signature\"}")
                    .build();
        }

        try {
            Map<String, Object> payload = objectMapper.readValue(rawBody, MAP_TYPE);
            String type = (String) payload.get("type");

            // Step 2: URL Verification (Slack sends this once during app setup)
            if ("url_verification".equals(type)) {
                String challenge = (String) payload.get("challenge");
                LOGGER.infof("Slack URL verification challenge received");
                return Response.ok()
                        .type(MediaType.APPLICATION_JSON)
                        .entity(objectMapper.writeValueAsString(Map.of("challenge", challenge != null ? challenge : "")))
                        .build();
            }

            // Step 3: Event callbacks
            if ("event_callback".equals(type)) {
                String eventId = (String) payload.get("event_id");
                @SuppressWarnings("unchecked")
                Map<String, Object> event = (Map<String, Object>) payload.get("event");

                if (event != null) {
                    String eventType = (String) event.get("type");
                    LOGGER.debugf("Slack event received: type=%s, event_id=%s", sanitize(eventType), sanitize(eventId));

                    // Step 3a: bind the signature to the integration that owns the
                    // routed channel (or, for an unowned channel, find which one
                    // signed it).
                    var origin = verifyOrigin(event, rawBody, signature, timestamp);
                    if (origin == null) {
                        return Response.status(Response.Status.FORBIDDEN)
                                .entity("{\"error\":\"Invalid signature\"}")
                                .build();
                    }

                    // The workspace of every user id this event creates is the one Slack
                    // vouches for, never one the event or the integration merely claims.
                    // A declared teamId is the integration editor's word: honoured only
                    // when Slack says the integration's bot token belongs to that
                    // workspace. Without a declaration the workspace is the one Slack
                    // names for the token: the signing secret identifies the
                    // integration, not the workspace, and an id without a workspace
                    // would be shared by every integration that declares none.
                    String teamId = origin.pinnedTeamId();
                    if (teamId != null) {
                        switch (workspaceVerifier.verify(origin.botToken(), teamId)) {
                            case VERIFIED -> {
                                // the declaration holds
                            }
                            case UNAVAILABLE -> {
                                // Slack redelivers an event that was not answered 2xx.
                                return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
                            }
                            case REFUSED -> {
                                LOGGER.warnf("Slack integration declares workspace %s, but its bot token does not belong to it "
                                        + "(auth.test) — rejecting the event", sanitize(teamId));
                                return Response.status(Response.Status.FORBIDDEN)
                                        .entity("{\"error\":\"Invalid signature\"}")
                                        .build();
                            }
                        }
                    } else if (origin.signingSecret() != null) {
                        SlackWorkspaceVerifier.Workspace workspace = workspaceVerifier.workspaceOf(origin.botToken());
                        switch (workspace.outcome()) {
                            case VERIFIED -> teamId = workspace.team();
                            case UNAVAILABLE -> {
                                return Response.status(Response.Status.SERVICE_UNAVAILABLE).build();
                            }
                            case REFUSED -> {
                                LOGGER.warnf("A Slack event was rejected: the integration%s that signed it declares no workspace "
                                        + "(platformConfig.teamId), and Slack does not confirm one for its bot token (auth.test) — the "
                                        + "token is missing, revoked or not this app's. Set a valid platformConfig.botToken on the "
                                        + "integration (or the legacy connector); the workspace is then taken from it.",
                                        origin.signingIntegrationName() == null ? "" : " '" + sanitize(origin.signingIntegrationName()) + "'");
                                return Response.status(Response.Status.FORBIDDEN)
                                        .entity("{\"error\":\"Invalid signature\"}")
                                        .build();
                            }
                        }
                    }

                    // A validly-signed event whose claimed workspace disagrees with the
                    // integration's — declared or derived — is forged: reject it.
                    String payloadTeam = stringOrNull(payload.get("team_id"));
                    String eventTeam = stringOrNull(event.get("team"));
                    if (teamId != null
                            && ((payloadTeam != null && !teamId.equals(payloadTeam))
                                    || (eventTeam != null && !teamId.equals(eventTeam)))) {
                        LOGGER.warnf("Slack event claims a workspace the signing integration does not belong to "
                                + "— rejecting");
                        return Response.status(Response.Status.FORBIDDEN)
                                .entity("{\"error\":\"Invalid signature\"}")
                                .build();
                    }
                    var admission = eventHandler.handleEventAsync(eventId, event, botUserId(payload),
                            new SlackEventHandler.EventOrigin(teamId, origin.signingIntegrationName(),
                                    origin.signingSecret()));
                    // At capacity: refuse with a retryable status rather than take the
                    // event and drop it. Slack redelivers an event it got no 2xx for
                    // (up to three times, backing off over minutes), and the handler
                    // claims an event_id only once it has admitted the event, so the
                    // redelivery is processed rather than skipped as a duplicate.
                    if (admission == SlackEventHandler.Admission.OVERLOADED) {
                        return Response.status(Response.Status.SERVICE_UNAVAILABLE)
                                .header("Retry-After", "1")
                                .entity("{\"error\":\"Busy\"}")
                                .type(MediaType.APPLICATION_JSON)
                                .build();
                    }
                }
            }

            // Always respond 200 immediately (Slack's 3-second requirement)
            return Response.ok().build();

        } catch (Exception e) {
            LOGGER.errorf("Failed to parse Slack event payload: %s", e.getMessage());
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"Invalid payload\"}")
                    .build();
        }
    }

    /**
     * What the second verification stage established about an event.
     *
     * @param signingIntegrationName
     *            for an event in a channel nobody owns, the integration whose
     *            secret signed it ({@code null} for a legacy connector, or when the
     *            channel is owned and routing goes by channel)
     * @param pinnedTeamId
     *            the workspace the signing/owning integration declares
     *            ({@code platformConfig.teamId}), or {@code null} when it declares
     *            none — then the workspace Slack names for {@code botToken} is
     *            used; the payload {@code team_id} never is
     * @param signingSecret
     *            the secret that verified the event — the channel owner's, or the
     *            signer's for an unowned channel; {@code null} for an event with no
     *            channel. The handler holds every route the event takes to it. A
     *            resolved secret: never logged
     */
    private record VerifiedOrigin(String signingIntegrationName, String pinnedTeamId, String signingSecret, String botToken) {
        @Override
        public String toString() {
            return "VerifiedOrigin[signingIntegrationName=" + signingIntegrationName + ", pinnedTeamId="
                    + pinnedTeamId + "]";
        }
    }

    /**
     * Second verification stage, after the pooled check: bind the signature to the
     * event's channel.
     * <ul>
     * <li>A channel owned by an integration (or legacy connector) must be signed
     * with THAT owner's secret. An owner with no secret cannot be verified and is
     * refused — never re-admitted through the pool.</li>
     * <li>A channel nobody owns — a DM, whose D-prefixed id is never configured —
     * is attributed to the integration whose secret signed it, and the handler
     * routes the DM to that integration's default target.</li>
     * </ul>
     *
     * @return the verified origin, or {@code null} to reject with 403
     */
    private VerifiedOrigin verifyOrigin(Map<String, Object> event, String rawBody, String signature,
                                        String timestamp) {
        String channel = stringOrNull(event.get("channel"));
        if (channel == null) {
            // Nothing channel-bound to act on: the handler drops events without a
            // channel, so the pooled check is all there is to bind.
            return new VerifiedOrigin(null, null, null, null);
        }
        if (channelTargetRouter.isChannelOwned(CHANNEL_TYPE_SLACK, channel)) {
            var ownerSecret = channelTargetRouter.getSigningSecretForChannel(CHANNEL_TYPE_SLACK, channel);
            if (ownerSecret.isEmpty()
                    || !signatureVerifier.verifyWithSecret(timestamp, rawBody, signature, ownerSecret.get())) {
                LOGGER.warnf("Slack event for channel %s was not signed by the integration that owns it — rejecting",
                        sanitize(channel));
                return null;
            }
            var owner = channelTargetRouter.getIntegration(CHANNEL_TYPE_SLACK, channel).orElse(null);
            // A legacy connector has no integration document: its token is the
            // channel's, and the workspace of its users is taken from it.
            String ownerToken = owner != null ? botTokenOf(owner) : stringOrNull(channelTargetRouter.getBotToken(CHANNEL_TYPE_SLACK, channel));
            return new VerifiedOrigin(null, configuredTeamId(owner), ownerSecret.get(), ownerToken);
        }
        for (var identity : channelTargetRouter.getSigningIdentities(CHANNEL_TYPE_SLACK)) {
            if (signatureVerifier.verifyWithSecret(timestamp, rawBody, signature, identity.signingSecret())) {
                var config = channelTargetRouter.getIntegrationByName(CHANNEL_TYPE_SLACK, identity.integrationName())
                        .orElse(null);
                // The signing app's own token, a legacy connector's included (which has
                // no integration document, and no token when several connectors share
                // the secret with different ones).
                String signerToken = config != null
                        ? botTokenOf(config)
                        : stringOrNull(channelTargetRouter.getBotTokenForSigner(CHANNEL_TYPE_SLACK, identity.integrationName(),
                                identity.signingSecret()));
                return new VerifiedOrigin(identity.integrationName(), configuredTeamId(config),
                        identity.signingSecret(), signerToken);
            }
        }
        // The pooled check passed a moment ago, so this is a refresh racing the
        // request. Refuse rather than guess.
        LOGGER.warnf("Slack event for unowned channel %s matched no signing identity — rejecting", sanitize(channel));
        return null;
    }

    /**
     * The integration's declared workspace id, or {@code null} when it declares
     * none.
     */
    private static String configuredTeamId(ChannelIntegrationConfiguration config) {
        if (config == null || config.getPlatformConfig() == null) {
            return null;
        }
        String teamId = config.getPlatformConfig().get("teamId");
        return teamId != null && !teamId.isBlank() ? teamId : null;
    }

    /** The integration's resolved bot token, or {@code null}. */
    private static String botTokenOf(ChannelIntegrationConfiguration config) {
        return config == null || config.getPlatformConfig() == null ? null : stringOrNull(config.getPlatformConfig().get("botToken"));
    }

    private static String stringOrNull(Object value) {
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * Receive Slack interactivity payloads (block_actions from HITL Approve/Reject
     * buttons). Slack sends {@code application/x-www-form-urlencoded} with a single
     * {@code payload} parameter containing a JSON string.
     * <p>
     * Unlike {@code /events} (which may verify against the pooled set of signing
     * secrets), a HITL decision is bound to the integration that OWNS it: we
     * resolve the owning integration from the button value first, then verify the
     * RAW body against ONLY that integration's signing secret. This prevents a
     * holder of any one Slack secret from forging an approval on another
     * integration's paused conversation (cross-integration IDOR). Legacy per-agent
     * ChannelConnector secrets are excluded — a decision that cannot be bound to a
     * new-style integration is rejected.
     * <p>
     * Nothing of the body is decoded or parsed before a signature is known to be
     * genuine: missing headers and a stale timestamp are refused first, then the
     * raw body must verify against one of the configured signing secrets (the pool,
     * as {@code /events} checks first) — only then is the payload read to find the
     * owning integration, whose secret alone must verify it again.
     * <p>
     * Responds 200 within Slack's 3-second window and processes the decision
     * asynchronously. The body is read as a stream, at most
     * {@code eddi.slack.max-body-bytes} of it (413 above).
     *
     * @return 200 OK for valid requests; 403 for invalid/unbindable signatures; 400
     *         for a missing/malformed payload; 413 for a body over the limit
     */
    @POST
    @Path("/interactive")
    @Consumes(MediaType.APPLICATION_FORM_URLENCODED)
    public Response handleInteractive(InputStream body,
                                      @Context HttpHeaders httpHeaders,
                                      @HeaderParam("X-Slack-Signature") String signature,
                                      @HeaderParam("X-Slack-Request-Timestamp") String timestamp) {
        String rawBody = readBounded(body, httpHeaders);
        if (rawBody == null) {
            return tooLarge();
        }
        return handleInteractive(rawBody, signature, timestamp);
    }

    /**
     * The interactivity endpoint after the body has been read.
     *
     * @param rawBody
     *            the raw request body (needed for signature verification)
     * @param signature
     *            the X-Slack-Signature header
     * @param timestamp
     *            the X-Slack-Request-Timestamp header
     */
    public Response handleInteractive(String rawBody, String signature, String timestamp) {
        if (rawBody != null && rawBody.length() > maxBodyBytes) {
            return tooLarge();
        }
        // Step 0: before any decoding — the headers, their freshness, and a signature
        // by SOME configured Slack app. No configured secret at all: nothing can be
        // genuine.
        if (signature == null || timestamp == null || !signatureVerifier.isTimestampFresh(timestamp)) {
            return Response.status(Response.Status.FORBIDDEN).entity(INVALID_SIGNATURE).build();
        }
        Set<String> signingSecrets = channelTargetRouter.getSigningSecrets(CHANNEL_TYPE_SLACK);
        if (signingSecrets.isEmpty() || !signatureVerifier.verify(timestamp, rawBody, signature, signingSecrets)) {
            LOGGER.warnf("Slack interactive signature verification failed (timestamp=%s)", sanitize(timestamp));
            return Response.status(Response.Status.FORBIDDEN).entity(INVALID_SIGNATURE).build();
        }

        // Step 1: Extract the "payload" form parameter (URL-encoded JSON string).
        String payloadJson = extractPayloadParam(rawBody);
        if (payloadJson == null || payloadJson.isBlank()) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity("{\"error\":\"Missing payload\"}")
                    .build();
        }

        // Step 2: Resolve the owning integration's signing secret from the payload
        // (button value carries the integration name). A null secret means the
        // decision cannot be bound to a new-style integration (legacy/unknown) —
        // reject rather than accepting a pooled secret.
        String owningSecret = interactivityHandler.resolveSigningSecretForDecision(payloadJson);
        if (owningSecret == null) {
            LOGGER.warn("Slack interactive decision could not be bound to an owning integration — rejecting");
            return Response.status(Response.Status.FORBIDDEN)
                    .entity("{\"error\":\"Invalid signature\"}")
                    .build();
        }

        // Step 3: Verify the RAW body against ONLY the owning integration's secret.
        if (!signatureVerifier.verifyWithSecret(timestamp, rawBody, signature, owningSecret)) {
            LOGGER.warnf("Slack interactive signature verification failed (timestamp=%s)", sanitize(timestamp));
            return Response.status(Response.Status.FORBIDDEN)
                    .entity("{\"error\":\"Invalid signature\"}")
                    .build();
        }

        // Step 3b (6.7): a modal submission must be answered synchronously when it is
        // refused — Slack shows the errors in the modal and keeps it open. The check
        // is the same authorization plus a dry run of the decision; nothing is
        // consumed here.
        Map<String, String> submissionErrors = interactivityHandler.validateSubmission(payloadJson);
        if (submissionErrors != null && !submissionErrors.isEmpty()) {
            return Response.ok(Map.of("response_action", "errors", "errors", submissionErrors), MediaType.APPLICATION_JSON).build();
        }

        // Step 4: Process async (Slack's 3-second requirement) and ack immediately.
        interactivityHandler.handlePayloadAsync(payloadJson);
        return Response.ok().build();
    }

    /**
     * The body as UTF-8 text, or null when it is (or declares to be) larger than
     * {@code eddi.slack.max-body-bytes}. A body that cannot be read is empty, which
     * no signature verifies.
     */
    private String readBounded(InputStream body, HttpHeaders httpHeaders) {
        long declared = httpHeaders != null ? httpHeaders.getLength() : -1;
        if (declared > maxBodyBytes) {
            return null;
        }
        byte[] raw;
        try {
            raw = body == null ? new byte[0] : body.readNBytes(maxBodyBytes + 1);
        } catch (IOException e) {
            return "";
        }
        if (raw.length > maxBodyBytes) {
            return null;
        }
        return new String(raw, StandardCharsets.UTF_8);
    }

    private Response tooLarge() {
        return Response.status(413).type(MediaType.APPLICATION_JSON)
                .entity("{\"error\":\"The request body exceeds " + maxBodyBytes + " bytes.\"}").build();
    }

    /**
     * Extract and URL-decode the {@code payload} parameter from an
     * {@code x-www-form-urlencoded} body. Returns {@code null} if absent.
     */
    static String extractPayloadParam(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            return null;
        }
        for (String pair : rawBody.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = pair.substring(0, eq);
            if ("payload".equals(key)) {
                try {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    // malformed percent-encoding — treat as a bad payload (handleInteractive
                    // maps null -> 400) rather than letting it become a 500. This runs
                    // before signature verification, so fail as a client error.
                    return null;
                }
            }
        }
        return null;
    }
    /**
     * This app's own Slack user id, from the event envelope.
     *
     * Slack puts it on {@code authorizations[].user_id} for the entry whose
     * {@code is_bot} is true, on every {@code event_callback}. Taking it from here
     * rather than calling {@code auth.test} means no extra request, no cache to
     * invalidate on reinstall, and a value that is correct per workspace in a
     * multi-workspace install.
     *
     * {@code null} when the envelope does not carry one — an older payload shape,
     * or a user-token authorization. Callers must degrade rather than depend on it.
     */
    private static String botUserId(Map<String, Object> payload) {
        Object authorizations = payload.get("authorizations");
        if (!(authorizations instanceof List<?> list)) {
            return null;
        }
        for (Object entry : list) {
            if (entry instanceof Map<?, ?> auth
                    && Boolean.TRUE.equals(auth.get("is_bot"))
                    && auth.get("user_id") instanceof String userId
                    && !userId.isBlank()) {
                return userId;
            }
        }
        return null;
    }

}
