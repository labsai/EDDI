/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.slack;

import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.io.IOException;

/**
 * Lightweight Slack Web API client over {@link OutboundHttp}. No external SDK
 * dependency — Slack's API is just REST.
 * <p>
 * Currently supports:
 * <ul>
 * <li>{@code chat.postMessage} — post a plain-text message to a
 * channel/thread</li>
 * <li>{@code chat.postMessage} with Block Kit blocks — interactive messages
 * (HITL approval notifications with Approve/Reject buttons)</li>
 * <li>{@code chat.update} — replace an existing message's text/blocks (used to
 * finalize an approval message once a reviewer decides)</li>
 * <li>{@code views.open} — open an approval edit / reject-with-reason
 * modal</li>
 * </ul>
 * <p>
 * Error handling policy:
 * <ul>
 * <li><b>Retryable failures</b> (network, HTTP 429/500/502/503/504) throw
 * {@link SlackDeliveryException} so callers can implement retry logic.</li>
 * <li><b>Non-retryable API failures</b> (e.g., {@code ok:false} with
 * {@code channel_not_found}) return {@code null} and log a warning.</li>
 * </ul>
 *
 * @since 6.0.0
 */
@ApplicationScoped
public class SlackWebApiClient {

    private static final Logger LOGGER = Logger.getLogger(SlackWebApiClient.class);

    /** HTTP status codes that are worth retrying. */
    private static final Set<Integer> RETRYABLE_STATUS_CODES = Set.of(429, 500, 502, 503, 504);

    /**
     * Ceiling on a Slack API answer; a {@code chat.postMessage} reply is a few KB.
     */
    static final long MAX_RESPONSE_BYTES = 1024L * 1024;

    /**
     * How long {@link #workspaceOf} waits for Slack. The webhook calls it before it
     * answers an event, and Slack wants that answer within three seconds, so a slow
     * {@code auth.test} becomes a retryable 503 rather than a missed deadline.
     */
    static final Duration WORKSPACE_LOOKUP_TIMEOUT = Duration.ofSeconds(2);

    private final OutboundHttp http;
    private final ObjectMapper objectMapper;
    private final SlackConfig slackConfig;

    /** Against the real Slack API. */
    public SlackWebApiClient(ObjectMapper objectMapper, OutboundHttp http) {
        this(objectMapper, http, new SlackConfig(SlackConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
                SlackConfig.DEFAULT_GROUP_COMPLETION_TIMEOUT_SECONDS, SlackConfig.DEFAULT_API_MAX_RETRIES,
                SlackConfig.DEFAULT_API_RETRY_BASE_MS));
    }

    /**
     * @param slackConfig
     *            names the API base URL ({@code eddi.slack.api-base-url}) — the
     *            same value the channel router checks a vaulted bot token's
     *            {@code allowedHosts} against; the outbound policy is the same
     *            whatever it is
     */
    @Inject
    public SlackWebApiClient(ObjectMapper objectMapper, OutboundHttp http, SlackConfig slackConfig) {
        this.objectMapper = objectMapper;
        this.http = http;
        this.slackConfig = slackConfig;
    }

    /**
     * Post a message to a Slack channel or thread.
     *
     * @param authToken
     *            the Bearer token (e.g., "Bearer xoxb-...")
     * @param channelId
     *            the Slack channel ID
     * @param threadTs
     *            thread timestamp for threaded replies (null for top-level)
     * @param text
     *            the message text (Slack mrkdwn format)
     * @return the message timestamp (ts) on success, or null for non-retryable API
     *         errors
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     */
    public String postMessage(String authToken, String channelId, String threadTs, String text) {
        // Convert standard Markdown to Slack mrkdwn format
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channel", channelId);
        body.put("text", convertMarkdownToSlackMrkdwn(text));
        if (threadTs != null) {
            body.put("thread_ts", threadTs);
        }
        body.put("mrkdwn", true);

        JsonNode responseJson = callSlackApi("chat.postMessage", authToken, body);
        if (responseJson == null) {
            return null;
        }
        // Extract "ts" — the posted message's timestamp (used for threading)
        return responseJson.has("ts") ? responseJson.get("ts").asText() : null;
    }

    /**
     * Post an interactive Block Kit message to a Slack channel or thread. Used for
     * HITL approval notifications (Approve/Reject buttons).
     * <p>
     * {@code blocks} is the raw Slack blocks array (as a {@code List} of block
     * maps). {@code fallbackText} is the plain-text accessibility fallback shown in
     * notifications and by clients that cannot render blocks.
     *
     * @return the posted message's ts on success, or {@code null} on non-retryable
     *         API errors
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     */
    public String postBlocksMessage(String authToken, String channelId, String threadTs,
                                    List<?> blocks, String fallbackText) {
        return postBlocksMessage(authToken, channelId, threadTs, blocks, fallbackText, true);
    }

    /**
     * As {@link #postBlocksMessage(String, String, String, List, String)}, with
     * control over link and media unfurling. An approval card that carries
     * conversation text passes {@code unfurl=false}: a URL a model chose must not
     * make Slack fetch it and paste a preview into the approval channel.
     */
    public String postBlocksMessage(String authToken, String channelId, String threadTs,
                                    List<?> blocks, String fallbackText, boolean unfurl) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channel", channelId);
        // text acts as the notification/accessibility fallback for block messages
        body.put("text", fallbackText != null ? fallbackText : "");
        body.put("blocks", blocks);
        if (threadTs != null) {
            body.put("thread_ts", threadTs);
        }
        if (!unfurl) {
            body.put("unfurl_links", false);
            body.put("unfurl_media", false);
        }

        JsonNode responseJson = callSlackApi("chat.postMessage", authToken, body);
        if (responseJson == null) {
            return null;
        }
        return responseJson.has("ts") ? responseJson.get("ts").asText() : null;
    }

    /**
     * Update an existing message via {@code chat.update} — replaces its text and
     * (optionally) blocks. Used to finalize a HITL approval message once a reviewer
     * decides (e.g. remove the buttons and show "Approved by …").
     *
     * @param blocks
     *            new blocks, or {@code null} to clear blocks and show plain text
     * @return {@code true} if the update succeeded, {@code false} on non-retryable
     *         API errors
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     */
    public boolean updateMessage(String authToken, String channelId, String ts,
                                 String text, List<?> blocks) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("channel", channelId);
        body.put("ts", ts);
        body.put("text", convertMarkdownToSlackMrkdwn(text));
        // Explicitly send an empty blocks array to remove existing blocks (buttons)
        body.put("blocks", blocks != null ? blocks : List.of());

        return callSlackApi("chat.update", authToken, body) != null;
    }

    /**
     * Open a modal via {@code views.open} for the interaction that carried
     * {@code triggerId} (Slack expires it after three seconds).
     *
     * @return {@code true} if Slack opened the view
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     * @since 6.7.0
     */
    public boolean openView(String authToken, String triggerId, Map<String, Object> view) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("trigger_id", triggerId);
        body.put("view", view);
        return callSlackApi("views.open", authToken, body) != null;
    }

    /**
     * The workspace a bot token belongs to, by {@code auth.test}: Slack's own word,
     * where {@code platformConfig.teamId} is only what the integration's editor
     * typed. Bounded by {@link #WORKSPACE_LOOKUP_TIMEOUT}.
     *
     * @return the token's {@code team_id}, or empty when Slack refuses the token
     *         ({@code invalid_auth}, a revoked token) or answers without one
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     */
    public Optional<String> workspaceOf(String authToken) {
        JsonNode response = callSlackApi("auth.test", authToken, Map.of(), WORKSPACE_LOOKUP_TIMEOUT);
        String teamId = response == null ? "" : response.path("team_id").asText("");
        return teamId.isBlank() ? Optional.empty() : Optional.of(teamId);
    }

    /**
     * Send a JSON POST to a Slack Web API method and parse the response.
     * Centralizes retry classification and {@code ok:false} handling shared by
     * {@code chat.postMessage}, {@code chat.update} and {@code views.open}.
     *
     * @return the parsed response JSON on success ({@code ok:true}), or
     *         {@code null} on any non-retryable failure (HTTP != 200, {@code
     *         ok:false}, or an unexpected deterministic error)
     * @throws SlackDeliveryException
     *             on retryable failures (network, HTTP 429/500/502/503/504)
     */
    private JsonNode callSlackApi(String endpoint, String authToken, Map<String, Object> body) {
        return callSlackApi(endpoint, authToken, body, null);
    }

    private JsonNode callSlackApi(String endpoint, String authToken, Map<String, Object> body, Duration timeout) {
        try {
            String jsonBody = objectMapper.writeValueAsString(body);

            // A host the operator chose (eddi.slack.api-base-url, https or a loopback
            // literal, checked at startup), not one a user or a model supplied. Private
            // and loopback addresses stay reachable (a proxy, a local test double), but
            // never the cloud metadata service or a link-local address, whatever the
            // name resolves to at call time. No redirect is followed — a 3xx is
            // answered like any other non-200 status, never replayed with the bot
            // token.
            var builder = OutboundRequest.builder(Profile.DEFAULT, URI.create(slackConfig.getApiBaseUrl() + endpoint))
                    .ssrf(SsrfPolicy.METADATA_ONLY)
                    .redirects(RedirectPolicy.NEVER)
                    .header("Content-Type", "application/json; charset=utf-8")
                    .header("Authorization", authToken)
                    .method("POST", new RequestBody.StringBody(jsonBody, StandardCharsets.UTF_8));
            if (timeout != null) {
                builder.timeout(timeout);
            }
            var request = builder.build();

            OutboundResponse<String> response = http.send(request, BodyMode.string(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.FAIL));

            // Retryable HTTP errors — throw so caller can retry
            if (RETRYABLE_STATUS_CODES.contains(response.status())) {
                throw new SlackDeliveryException(
                        "Slack API returned retryable HTTP " + response.status(), retryAfterMillis(response));
            }

            // Non-retryable HTTP errors — log and return null
            if (response.status() != 200) {
                LOGGER.warnf("Slack %s returned HTTP %d: %s", endpoint, response.status(),
                        truncateForLog(response.body()));
                return null;
            }

            // Parse response with Jackson for robust field extraction
            JsonNode responseJson = objectMapper.readTree(response.body());

            if (!responseJson.path("ok").asBoolean(false)) {
                String error = responseJson.path("error").asText("unknown");
                LOGGER.warnf("Slack %s returned ok=false: error=%s", endpoint, error);
                return null;
            }

            return responseJson;

        } catch (SlackDeliveryException e) {
            throw e; // re-throw — don't wrap in another exception
        } catch (IOException e) {
            throw new SlackDeliveryException("Network error calling Slack API: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SlackDeliveryException("Slack API call interrupted", e);
        } catch (Exception e) {
            // Unexpected errors (e.g., JSON serialization) are deterministic — retrying
            // won't help. Log and return null (non-retryable), consistent with API errors.
            LOGGER.errorf(e, "Unexpected non-retryable error calling Slack API: %s", e.getMessage());
            return null;
        }
    }

    /**
     * What Slack's {@code Retry-After} header asks for, in milliseconds: a rate
     * limited call (HTTP 429) names the seconds to wait. A number too long to parse
     * is clamped to {@link #MAX_RETRY_AFTER_SECONDS} — it asks for a very long
     * wait, not for none. Anything but a plain non-negative number of seconds —
     * absent, an HTTP date, garbage — is 0, and the caller falls back to its own
     * backoff. Callers cap the wait they actually take.
     */
    static long retryAfterMillis(OutboundResponse<?> response) {
        String value = response.firstHeader("Retry-After").map(String::trim).orElse("");
        if (value.isEmpty()) {
            return 0;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i))) {
                return 0;
            }
        }
        if (value.length() > 9) {
            return MAX_RETRY_AFTER_SECONDS * 1000L;
        }
        return Math.min(Long.parseLong(value), MAX_RETRY_AFTER_SECONDS) * 1000L;
    }

    /** The longest {@code Retry-After} that is read as such: one day. */
    static final long MAX_RETRY_AFTER_SECONDS = 86_400L;

    /**
     * Convert standard Markdown to Slack mrkdwn format.
     * <p>
     * Key differences handled:
     * <ul>
     * <li>{@code **bold**} → {@code *bold*}</li>
     * <li>{@code # Heading} → {@code *Heading*} (bold, no heading support)</li>
     * <li>{@code ~~strike~~} → {@code ~strike~}</li>
     * <li>Markdown tables → code blocks (Slack has no table support)</li>
     * <li>Horizontal rules ({@code ---}) → Unicode line</li>
     * </ul>
     * Code blocks (``` fenced) are preserved untouched.
     */
    static String convertMarkdownToSlackMrkdwn(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }

        String[] lines = text.split("\n", -1);
        var result = new StringBuilder();
        boolean inCodeBlock = false;
        boolean inTable = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];

            // Toggle code block state — preserve code blocks untouched
            if (line.trim().startsWith("```")) {
                if (inTable) {
                    // Close the table-as-code-block wrapper before the real code block
                    result.append("```\n");
                    inTable = false;
                }
                inCodeBlock = !inCodeBlock;
                result.append(line).append("\n");
                continue;
            }

            if (inCodeBlock) {
                result.append(line).append("\n");
                continue;
            }

            // Detect markdown table rows (| col | col |)
            if (line.trim().startsWith("|") && line.trim().endsWith("|")) {
                // Skip separator rows (|---|---|)
                if (line.matches("^\\s*\\|[-:\\s|]+\\|\\s*$")) {
                    continue;
                }
                if (!inTable) {
                    inTable = true;
                    result.append("```\n");
                }
                // Clean up the table row for monospace display
                String cleaned = line.replaceAll("\\*\\*(.+?)\\*\\*", "$1"); // remove bold in tables
                result.append(cleaned).append("\n");
                continue;
            } else if (inTable) {
                // End of table
                inTable = false;
                result.append("```\n");
            }

            // Convert headings: # Heading → *Heading*
            if (line.matches("^#{1,6}\\s+.*")) {
                line = line.replaceFirst("^#{1,6}\\s+", "");
                line = "*" + line.trim() + "*";
            }

            // Convert bold: **text** → *text*
            line = line.replaceAll("\\*\\*(.+?)\\*\\*", "*$1*");

            // Convert strikethrough: ~~text~~ → ~text~
            line = line.replaceAll("~~(.+?)~~", "~$1~");

            // Convert horizontal rules
            if (line.matches("^\\s*[-*_]{3,}\\s*$")) {
                line = "───────────────────────────";
            }

            result.append(line).append("\n");
        }

        // Close any dangling table block
        if (inTable) {
            result.append("```\n");
        }

        // Remove trailing newline
        if (!result.isEmpty() && result.charAt(result.length() - 1) == '\n') {
            result.setLength(result.length() - 1);
        }

        return result.toString();
    }

    private static String truncateForLog(String text) {
        if (text == null)
            return "";
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }
}
