/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.configs.channels.model.ChannelIntegrationConfiguration;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import ai.labs.eddi.integrations.channels.ChannelConnectionCredentials;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.net.ssl.SSLHandshakeException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpConnectTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;

/**
 * Sends messages through the Bot Connector REST API, over {@link OutboundHttp}.
 * <ul>
 * <li><b>Credential per send.</b> The token comes from the integration's
 * connection through {@link ChannelConnectionCredentials#resolve} with the
 * activity's {@code serviceUrl} as the target, so the connection's
 * {@code baseUrlAllowlist} decides where it may go, and nothing is cached
 * here.</li>
 * <li><b>Pacing.</b> Teams allows a bot 7 messages a second, 8 in 2 seconds, 60
 * in 30 seconds and 1800 an hour in one conversation. A send waits for a slot
 * when the wait is at most {@link #MAX_PACING_WAIT}; beyond that (the hourly
 * cap) it is refused.</li>
 * <li><b>Retries.</b> 429, 412, 502 and 504 are retried with exponential
 * backoff and jitter (2 s to 20 s, at most three retries). A
 * {@code Retry-After} is a floor: the retry waits at least that long, and when
 * the wait would end past the delivery deadline the send gives up instead of
 * retrying early. A network failure is retried only when the request cannot
 * have reached Teams — the connection was refused, the host did not resolve,
 * the connect or the TLS handshake failed ({@link #failedBeforeSending}). A
 * read timeout or a dropped connection after the request went out is not
 * retried: Teams may have posted the message, and a POST to the Bot Connector
 * is not idempotent, so a retry would post it twice.</li>
 * <li><b>Deadline.</b> Delivering one activity — pacing waits, attempts and
 * backoffs together — takes at most {@link #DELIVERY_BUDGET}. A wait that would
 * end past it is not started; the send fails instead. Each chunk of a long text
 * is one activity with its own budget.</li>
 * <li><b>Size.</b> Text longer than {@link #MAX_CHUNK_CHARS} UTF-16 units (at
 * most 80 KB whether Teams counts UTF-8 or UTF-16 bytes; 80 KB is what it
 * guarantees to deliver) is split into several messages, at a line break where
 * there is one.</li>
 * <li>Messages are sent with {@code textFormat: extendedmarkdown}.</li>
 * </ul>
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class TeamsConnectorClient {

    private static final Logger LOGGER = Logger.getLogger(TeamsConnectorClient.class);

    static final int MAX_CHUNK_CHARS = 20_000;
    static final Duration MAX_PACING_WAIT = Duration.ofSeconds(30);
    static final int MAX_RETRIES = 3;
    static final long MIN_BACKOFF_MS = 2_000;
    static final long MAX_BACKOFF_MS = 20_000;
    /**
     * The longest Retry-After waited for; a longer one gives up. It equals
     * {@link #DELIVERY_BUDGET}, which bounds the wait in any case.
     */
    static final long MAX_RETRY_AFTER_SECONDS = 60;
    /** The most time one activity's delivery may take, waits included. */
    static final Duration DELIVERY_BUDGET = Duration.ofSeconds(60);
    static final Set<Integer> RETRYABLE = Set.of(429, 412, 502, 504);
    static final long MAX_RESPONSE_BYTES = 64L * 1024;

    /** Per-conversation windows: {window length ms, max sends}. */
    static final long[][] WINDOWS = {{1_000, 7}, {2_000, 8}, {30_000, 60}, {3_600_000, 1_800}};

    /** Where the backoff jitter comes from, in [0, 1); a seam for tests. */
    DoubleSupplier jitter = () -> ThreadLocalRandom.current().nextDouble();

    /** Waits; a seam for tests. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    private final OutboundHttp http;
    private final ChannelConnectionCredentials credentials;
    private final ObjectMapper objectMapper;
    private final LongSupplier clockMillis;
    private final Sleeper sleeper;
    private final Cache<String, Deque<Long>> sendTimes = Caffeine.newBuilder()
            .expireAfterAccess(Duration.ofHours(1))
            .maximumSize(50_000)
            .build();

    @Inject
    public TeamsConnectorClient(OutboundHttp http, ChannelConnectionCredentials credentials, ObjectMapper objectMapper) {
        this(http, credentials, objectMapper, System::currentTimeMillis, Thread::sleep);
    }

    TeamsConnectorClient(OutboundHttp http, ChannelConnectionCredentials credentials, ObjectMapper objectMapper, LongSupplier clockMillis,
            Sleeper sleeper) {
        this.http = http;
        this.credentials = credentials;
        this.objectMapper = objectMapper;
        this.clockMillis = clockMillis;
        this.sleeper = sleeper;
    }

    /**
     * Sends {@code text} into a conversation, as a reply to {@code replyToId} when
     * given, split into as many messages as needed.
     *
     * @return the id of the last message sent, or {@code null} when the service
     *         returned none
     * @throws TeamsDeliveryException
     *             when a message could not be delivered
     */
    public String sendText(ChannelIntegrationConfiguration integration, String serviceUrl, String conversationId, String replyToId,
                           String text) {
        String lastId = null;
        for (String chunk : chunk(text)) {
            Map<String, Object> activity = new LinkedHashMap<>();
            activity.put("type", "message");
            activity.put("text", chunk);
            activity.put("textFormat", "extendedmarkdown");
            lastId = send(integration, serviceUrl, conversationId, replyToId, activity);
        }
        return lastId;
    }

    /**
     * Sends one activity. Package-private and general so later tiers (cards, typing
     * indicators) reuse the pacing and retries.
     */
    String send(ChannelIntegrationConfiguration integration, String serviceUrl, String conversationId, String replyToId,
                Map<String, Object> activity) {
        URI target = activityUri(serviceUrl, conversationId, replyToId);
        String body;
        try {
            body = objectMapper.writeValueAsString(activity);
        } catch (IOException e) {
            throw new TeamsDeliveryException("Could not serialize the activity", e);
        }
        String integrationName = integration == null ? null : integration.getName();
        String paceKey = paceKey(integration, conversationId);
        long givesUpAt = clockMillis.getAsLong() + DELIVERY_BUDGET.toMillis();
        for (int attempt = 0;; attempt++) {
            // Every attempt is a request Teams counts against the conversation, a retry
            // as much as the first send.
            pace(paceKey, givesUpAt);
            ResolvedCredential credential;
            try {
                credential = credentials.resolve(integration, target);
            } catch (ConnectionException e) {
                throw new TeamsDeliveryException("The connection of Teams integration '" + integrationName + "' could not be resolved: "
                        + e.getMessage(), e);
            }
            // Measured after the credential, whose token fetch spends the same budget.
            long remaining = givesUpAt - clockMillis.getAsLong();
            if (remaining <= 0) {
                throw new TeamsDeliveryException("The Teams delivery deadline passed before the message could be sent");
            }
            OutboundResponse<String> response;
            try {
                var request = OutboundRequest.builder(Profile.DEFAULT, target)
                        .ssrf(SsrfPolicy.STRICT)
                        .redirects(RedirectPolicy.NEVER)
                        .timeout(Duration.ofMillis(Math.min(remaining, OutboundHttp.DEFAULT_REQUEST_TIMEOUT.toMillis())))
                        .header("Content-Type", "application/json; charset=utf-8")
                        .header(credential.headerName(), credential.headerValue())
                        .method("POST", new RequestBody.StringBody(body, StandardCharsets.UTF_8))
                        .build();
                response = http.send(request, BodyMode.string(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.TRUNCATE));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TeamsDeliveryException("Interrupted while sending to Teams", e);
            } catch (IOException e) {
                if (failedBeforeSending(e) && attempt < MAX_RETRIES) {
                    backoff(attempt, null, givesUpAt);
                    continue;
                }
                throw new TeamsDeliveryException("Network error sending to Teams: " + e.getMessage(), e);
            }
            int status = response.status();
            if (status >= 200 && status < 300) {
                return idOf(response.body());
            }
            if (RETRYABLE.contains(status) && attempt < MAX_RETRIES) {
                backoff(attempt, response.firstHeader("Retry-After").orElse(null), givesUpAt);
                continue;
            }
            LOGGER.warnf("Teams integration '%s': the Bot Connector answered HTTP %d", integrationName, status);
            throw new TeamsDeliveryException("The Bot Connector answered HTTP " + status);
        }
    }

    /**
     * Whether a network failure happened before any byte of the request reached
     * Teams, so that sending again cannot post the message twice. The engines
     * sometimes wrap the cause in a plain {@link IOException}, so the whole cause
     * chain is checked. A timeout is never such a failure, except a connect
     * timeout: the deadline type is the same before and after the request went out.
     */
    static boolean failedBeforeSending(IOException failure) {
        // Bounded, so a cyclic cause chain cannot loop.
        Throwable cause = failure;
        for (int depth = 0; cause != null && depth < 16; depth++, cause = cause.getCause()) {
            if (cause instanceof ConnectException || cause instanceof UnknownHostException || cause instanceof NoRouteToHostException
                    || cause instanceof HttpConnectTimeoutException || cause instanceof SSLHandshakeException) {
                return true;
            }
        }
        return false;
    }

    /** {@code {serviceUrl}v3/conversations/{id}/activities[/{replyToId}]}. */
    static URI activityUri(String serviceUrl, String conversationId, String replyToId) {
        if (serviceUrl == null || conversationId == null || conversationId.isBlank()) {
            throw new TeamsDeliveryException("No serviceUrl or conversation id to send to");
        }
        URI base;
        try {
            base = URI.create(serviceUrl);
        } catch (IllegalArgumentException e) {
            throw new TeamsDeliveryException("Malformed serviceUrl");
        }
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null || base.getQuery() != null
                || base.getFragment() != null) {
            throw new TeamsDeliveryException("The serviceUrl must be a plain https URL");
        }
        String prefix = serviceUrl.endsWith("/") ? serviceUrl : serviceUrl + "/";
        String path = prefix + "v3/conversations/" + encode(conversationId) + "/activities";
        if (replyToId != null && !replyToId.isBlank()) {
            path += "/" + encode(replyToId);
        }
        return URI.create(path);
    }

    private static String encode(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }

    static String paceKey(ChannelIntegrationConfiguration integration, String conversationId) {
        String appId = integration == null || integration.getPlatformConfig() == null
                ? ""
                : String.valueOf(integration.getPlatformConfig().get(TeamsChannelType.KEY_APP_ID));
        return appId + "|" + conversationId;
    }

    /** {@link #pace(String, long)} with no delivery deadline. */
    void pace(String key) {
        pace(key, Long.MAX_VALUE);
    }

    /**
     * Waits until every window has room for one more send, then records it. A wait
     * longer than {@link #MAX_PACING_WAIT}, or one that would end after
     * {@code givesUpAt}, is refused.
     */
    void pace(String key, long givesUpAt) {
        Deque<Long> times = sendTimes.get(key, k -> new ArrayDeque<>());
        while (true) {
            long wait;
            synchronized (times) {
                long now = clockMillis.getAsLong();
                while (!times.isEmpty() && times.peekFirst() <= now - WINDOWS[WINDOWS.length - 1][0]) {
                    times.pollFirst();
                }
                wait = 0;
                for (long[] window : WINDOWS) {
                    wait = Math.max(wait, waitFor(times, now, window[0], (int) window[1]));
                }
                if (wait == 0) {
                    times.addLast(now);
                    return;
                }
            }
            if (wait > MAX_PACING_WAIT.toMillis()) {
                throw new TeamsDeliveryException("The Teams per-conversation rate limit is reached; try again later");
            }
            if (clockMillis.getAsLong() + wait > givesUpAt) {
                throw new TeamsDeliveryException("The Teams per-conversation rate limit would hold the message past its delivery deadline");
            }
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new TeamsDeliveryException("Interrupted while pacing Teams sends", e);
            }
        }
    }

    /**
     * How long until a window of {@code length} ms holds fewer than {@code max}
     * sends; 0 when it already does.
     */
    private static long waitFor(Deque<Long> times, long now, long length, int max) {
        int inWindow = 0;
        Long oldestInWindow = null;
        var iterator = times.descendingIterator();
        while (iterator.hasNext()) {
            long time = iterator.next();
            if (time <= now - length) {
                break;
            }
            inWindow++;
            oldestInWindow = time;
            if (inWindow >= max) {
                break;
            }
        }
        if (inWindow < max || oldestInWindow == null) {
            return 0;
        }
        return oldestInWindow + length - now + 1;
    }

    /**
     * A Retry-After header in milliseconds from {@code nowMillis}: delay-seconds or
     * an HTTP date (RFC 9110). An ask past {@link #MAX_RETRY_AFTER_SECONDS},
     * however large, comes back as one second past it, so it fails the deadline
     * check rather than being shortened or overflowing. -1 when the value is
     * neither.
     */
    static long retryAfterMillis(String retryAfter, long nowMillis) {
        long cap = (MAX_RETRY_AFTER_SECONDS + 1) * 1000;
        String value = retryAfter.trim();
        if (!value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9')) {
            // Digits too many for a long are still an ask past the cap; the cap applies
            // in seconds, before the multiplication could overflow.
            return value.length() > 18 ? cap : Math.min(MAX_RETRY_AFTER_SECONDS + 1, Long.parseLong(value)) * 1000;
        }
        try {
            long at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli();
            return Math.min(cap, Math.max(0, at - nowMillis));
        } catch (DateTimeParseException e) {
            return -1;
        }
    }

    private void backoff(int attempt, String retryAfter, long givesUpAt) {
        long delay = Math.min(MAX_BACKOFF_MS, MIN_BACKOFF_MS << attempt);
        boolean told = false;
        long asked = retryAfter == null ? -1 : retryAfterMillis(retryAfter, clockMillis.getAsLong());
        if (asked >= 0) {
            delay = asked;
            told = true;
        }
        // Retry-After is a floor: jitter only ever adds to it. The computed backoff
        // spreads both ways.
        double spread = jitter.getAsDouble();
        long jitter = (long) (delay * 0.2 * (told ? spread : spread * 2 - 1));
        long wait = Math.max(0, delay + jitter);
        // Retry-After is a floor, so a retry is never sent early: when the wait would
        // end past the deadline, the send gives up now.
        if (clockMillis.getAsLong() + wait > givesUpAt) {
            throw new TeamsDeliveryException("Teams asked to retry later than the delivery deadline allows");
        }
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new TeamsDeliveryException("Interrupted while waiting to retry a Teams send", e);
        }
    }

    private String idOf(String body) {
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(body);
            JsonNode id = node.get("id");
            return id != null && id.isTextual() ? id.asText() : null;
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Splits text into chunks of at most {@link #MAX_CHUNK_CHARS} UTF-16 units,
     * preferring a line break in the second half of a chunk and never splitting a
     * surrogate pair. Blank text gives no chunk.
     */
    static List<String> chunk(String text) {
        List<String> chunks = new ArrayList<>();
        if (text == null || text.isBlank()) {
            return chunks;
        }
        int start = 0;
        while (text.length() - start > MAX_CHUNK_CHARS) {
            int end = start + MAX_CHUNK_CHARS;
            int newline = text.lastIndexOf('\n', end - 1);
            if (newline > start + MAX_CHUNK_CHARS / 2) {
                end = newline + 1;
            } else if (Character.isHighSurrogate(text.charAt(end - 1))) {
                end--;
            }
            chunks.add(text.substring(start, end));
            start = end;
        }
        chunks.add(text.substring(start));
        return chunks;
    }
}
