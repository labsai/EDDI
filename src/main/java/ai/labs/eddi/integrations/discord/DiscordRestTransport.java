/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import ai.labs.eddi.connections.ResolvedCredential;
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
import com.fasterxml.jackson.databind.node.MissingNode;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Every HTTP call the Discord adapter makes, over {@link OutboundHttp}: one
 * fixed host ({@link DiscordChannelType#API_BASE}), no redirects, a capped
 * answer, Discord's per-route rate limits and the per-integration
 * {@link DiscordCircuitBreaker}.
 * <p>
 * <b>Rate limits.</b> Each answer's {@code X-RateLimit-Remaining} and
 * {@code X-RateLimit-Reset-After} are remembered per bucket key (route plus its
 * major parameter, chosen by the caller); a call to a bucket with nothing
 * remaining waits for its reset when that is at most {@link #MAX_WAIT}, else
 * fails without being sent. A 429 is retried once after its {@code Retry-After}
 * when that is short enough, and every 429 holds its bucket back until the
 * {@code Retry-After} has passed (a later answer never shortens that). A global
 * 429 pauses the calls of the bot that met it, not other bots', and never an
 * interaction-webhook call: Discord counts the global limit per bot token and
 * leaves interaction endpoints out of it. The bucket table is bounded
 * ({@link #MAX_BUCKETS}, least recently used first out), because every thread
 * is a new major parameter.
 * <p>
 * <b>Secrets.</b> The credential is a header resolved by the caller per call
 * and never kept. An interaction token travels in the URL path, so neither
 * paths nor bucket keys are ever logged or used as metric tags: logs name the
 * route only.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class DiscordRestTransport {

    private static final Logger LOGGER = Logger.getLogger(DiscordRestTransport.class);

    /** Ceiling on a Discord answer; message and channel objects are a few KB. */
    static final long MAX_RESPONSE_BYTES = 256L * 1024;

    /** The longest a call waits for a rate-limit reset before giving up. */
    static final Duration MAX_WAIT = Duration.ofSeconds(5);

    static final int MAX_BUCKETS = 2_000;

    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);

    /**
     * What a path may contain: built by this adapter from snowflakes, the command
     * name and interaction tokens, never from free text.
     */
    private static final Pattern SAFE_PATH = Pattern.compile("^(/[A-Za-z0-9@._-]+)+$");

    /**
     * An answer: the HTTP status, the parsed body ({@code MissingNode} when it is
     * empty or not JSON) and Discord's JSON error {@code code} (0 when absent).
     */
    public record DiscordResponse(int status, JsonNode body, int errorCode) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    /** One call. {@code credential} is {@code null} for an interaction webhook. */
    public record Call(String route, String breakerKey, String bucketKey, String method, String path, Object jsonBody) {
    }

    /**
     * {@code remaining} is what Discord last reported less the calls admitted since
     * (each holds one place, counted in {@code inFlight}, until its answer comes).
     */
    private record Bucket(int remaining, Instant resetAt, Instant blockedUntil, int inFlight) {
    }

    /** How often a call waits again while the probe of a reset bucket is out. */
    private static final Duration PROBE_POLL = Duration.ofMillis(50);

    /** Most bots whose global pause is kept; expired ones go first. */
    static final int MAX_PRINCIPALS = 1_000;

    private final OutboundHttp http;
    private final ObjectMapper objectMapper;
    private final DiscordMetrics metrics;
    private final Clock clock;
    private final Sleeper sleeper;
    private final DiscordCircuitBreaker breaker;
    private final Map<String, Bucket> buckets = new LinkedHashMap<>(64, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Bucket> eldest) {
            return size() > MAX_BUCKETS;
        }
    };
    /**
     * Global pause per bot, keyed by a digest of its credential (the secret is
     * never kept).
     */
    private final Map<String, Instant> globalPauseUntil = new ConcurrentHashMap<>();

    /** Waits; replaced in tests. */
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    @Inject
    public DiscordRestTransport(OutboundHttp http, ObjectMapper objectMapper, DiscordMetrics metrics) {
        this(http, objectMapper, metrics, Clock.systemUTC(), d -> Thread.sleep(d.toMillis()));
    }

    DiscordRestTransport(OutboundHttp http, ObjectMapper objectMapper, DiscordMetrics metrics, Clock clock, Sleeper sleeper) {
        this.http = http;
        this.objectMapper = objectMapper;
        this.metrics = metrics != null ? metrics : DiscordMetrics.none();
        this.clock = clock;
        this.sleeper = sleeper;
        this.breaker = new DiscordCircuitBreaker(clock, this.metrics);
    }

    /** The absolute URI of an API path. */
    public static URI uri(String path) {
        if (path == null || !SAFE_PATH.matcher(path).matches() || path.contains("..")) {
            throw new IllegalArgumentException("Not a Discord API path");
        }
        return URI.create(DiscordChannelType.API_BASE + path);
    }

    /** Whether the integration's breaker lets bot-token calls out now. */
    public boolean allows(String breakerKey) {
        return breaker.allows(breakerKey);
    }

    /**
     * Sends one call.
     *
     * @param credential
     *            resolves the {@code Authorization} header for the call's URI, or
     *            {@code null} for an interaction-webhook call, which the token in
     *            its path authenticates
     * @return the answer, 4xx included
     * @throws DiscordDeliveryException
     *             when the call was not sent (open breaker, long rate limit) or did
     *             not complete (network, 5xx, a second 429)
     */
    public DiscordResponse send(Call call, Function<URI, ResolvedCredential> credential) {
        // The breaker guards bot-token calls only: a revoked token or a lost channel
        // shows there, and an interaction-webhook call (its token in the path) still
        // works when the bot token does not.
        boolean botToken = credential != null;
        if (botToken && !breaker.admit(call.breakerKey())) {
            metrics.apiRequest(call.route(), "circuit_open");
            throw DiscordDeliveryException.circuitOpen(call.breakerKey());
        }
        URI uri = uri(call.path());
        for (int attempt = 0;; attempt++) {
            ResolvedCredential header = credential == null ? null : credential.apply(uri);
            String principal = principal(header);
            boolean reserved = awaitCapacity(call, principal);
            OutboundResponse<String> response;
            try {
                response = exchange(call, uri, header);
            } catch (RuntimeException e) {
                if (reserved) {
                    release(call.bucketKey());
                }
                throw e;
            }
            updateBucket(call.bucketKey(), response, reserved);
            int status = response.status();
            if (botToken) {
                breaker.record(call.breakerKey(), status);
            }
            if (status == 429) {
                Duration retryAfter = retryAfter(response);
                if (response.firstHeader("X-RateLimit-Global").map("true"::equalsIgnoreCase).orElse(false)) {
                    // the later deadline wins, whichever of two in-flight 429s is recorded last
                    if (principal != null) {
                        pauseGlobally(principal, clock.instant().plus(retryAfter));
                    }
                } else {
                    // a resource limit: its bucket may still report capacity, but not before the
                    // Retry-After
                    blockBucket(call.bucketKey(), clock.instant().plus(retryAfter));
                }
                metrics.apiRequest(call.route(), "rate_limited");
                if (attempt == 0 && retryAfter.compareTo(MAX_WAIT) <= 0) {
                    pause(retryAfter);
                    continue;
                }
                throw DiscordDeliveryException.notApplied("Discord rate-limited " + call.route() + " for " + retryAfter.toMillis() + " ms");
            }
            if (status >= 500) {
                metrics.apiRequest(call.route(), "server_error");
                throw new DiscordDeliveryException("Discord answered " + call.route() + " with HTTP " + status);
            }
            DiscordResponse parsed = parse(status, response.body());
            metrics.apiRequest(call.route(), outcome(status));
            if (!parsed.ok()) {
                LOGGER.debugf("[DISCORD] %s answered HTTP %d (code %d)", call.route(), status, parsed.errorCode());
            }
            return parsed;
        }
    }

    private static String outcome(int status) {
        if (status >= 200 && status < 300) {
            return "ok";
        }
        return status == 401 || status == 403 ? "unauthorized" : "client_error";
    }

    private OutboundResponse<String> exchange(Call call, URI uri, ResolvedCredential header) {
        try {
            // A fixed host: no SSRF check, and no redirect is followed — a 3xx is a
            // client error here, never replayed with the bot token.
            var builder = OutboundRequest.builder(Profile.DEFAULT, uri)
                    .ssrf(SsrfPolicy.NONE)
                    .redirects(RedirectPolicy.NEVER)
                    .timeout(REQUEST_TIMEOUT)
                    .header("Accept", "application/json")
                    .header("User-Agent", "DiscordBot (https://eddi.technology, 6)");
            if (header != null) {
                builder.header(header.headerName(), header.headerValue());
            }
            if (call.jsonBody() != null) {
                builder.header("Content-Type", "application/json")
                        .method(call.method(), new RequestBody.StringBody(objectMapper.writeValueAsString(call.jsonBody()),
                                StandardCharsets.UTF_8));
            } else {
                builder.method(call.method());
            }
            return http.send(builder.build(), BodyMode.string(MAX_RESPONSE_BYTES, BodyMode.OnOverflow.TRUNCATE));
        } catch (IOException e) {
            metrics.apiRequest(call.route(), "network");
            // No cause attached: an interaction-webhook URI carries the interaction token
            // in its path, and OutboundHttp's exceptions name the URI.
            throw new DiscordDeliveryException("Network error calling Discord " + call.route() + ": " + e.getClass().getSimpleName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DiscordDeliveryException("Interrupted calling Discord " + call.route());
        } catch (RuntimeException e) {
            // Same reason, for the facade's unchecked refusals (an SSRF block names the
            // URI too): neither the message nor the cause leaves this method.
            metrics.apiRequest(call.route(), "network");
            throw new DiscordDeliveryException("Error calling Discord " + call.route() + ": " + e.getClass().getSimpleName());
        }
    }

    private DiscordResponse parse(int status, String body) {
        JsonNode node = MissingNode.getInstance();
        if (body != null && !body.isBlank()) {
            try {
                node = objectMapper.readTree(body);
            } catch (IOException e) {
                node = MissingNode.getInstance();
            }
        }
        int code = node.path("code").isInt() ? node.path("code").asInt() : 0;
        return new DiscordResponse(status, node, code);
    }

    /**
     * Waits until neither the global pause nor the call's bucket holds it back,
     * {@link #MAX_WAIT} at most in all, and takes one place in the bucket in the
     * same step: two calls cannot both be admitted on the last remaining request.
     * Both deadlines are read again after every wait: another call can meet a
     * global 429 while this one sleeps.
     *
     * @return whether a place in the bucket is held (released by the answer)
     */
    private boolean awaitCapacity(Call call, String principal) {
        Instant limit = clock.instant().plus(MAX_WAIT);
        while (true) {
            Instant now = clock.instant();
            Instant until;
            boolean reserved = false;
            synchronized (buckets) {
                until = blockedUntil(call, principal);
                if (!until.isAfter(now)) {
                    Bucket bucket = call.bucketKey() == null ? null : buckets.get(call.bucketKey());
                    if (bucket == null) {
                        return false;
                    }
                    if (bucket.remaining() > 0) {
                        buckets.put(call.bucketKey(),
                                new Bucket(bucket.remaining() - 1, bucket.resetAt(), bucket.blockedUntil(), bucket.inFlight() + 1));
                        return true;
                    }
                    if (bucket.inFlight() == 0) {
                        // The window has reset and nobody knows the new capacity: one call goes
                        // out to learn it, the rest wait for its answer.
                        buckets.put(call.bucketKey(), new Bucket(0, bucket.resetAt(), bucket.blockedUntil(), 1));
                        return true;
                    }
                    until = now.plus(PROBE_POLL);
                }
            }
            if (until.isAfter(limit)) {
                metrics.apiRequest(call.route(), "rate_limited");
                throw DiscordDeliveryException.notApplied(
                        "Discord bucket for " + call.route() + " is exhausted for " + Duration.between(now, until).toMillis() + " ms");
            }
            pause(Duration.between(now, until));
        }
    }

    /** Called with {@code buckets} held. */
    private Instant blockedUntil(Call call, String principal) {
        Instant until = principal == null ? Instant.EPOCH : globalPauseUntil.getOrDefault(principal, Instant.EPOCH);
        Bucket bucket = call.bucketKey() == null ? null : buckets.get(call.bucketKey());
        if (bucket != null && bucket.remaining() <= 0 && bucket.resetAt().isAfter(until)) {
            until = bucket.resetAt();
        }
        if (bucket != null && bucket.blockedUntil().isAfter(until)) {
            until = bucket.blockedUntil();
        }
        return until;
    }

    /** Gives back the place of a call that got no answer. */
    private void release(String bucketKey) {
        if (bucketKey == null) {
            return;
        }
        synchronized (buckets) {
            Bucket current = buckets.get(bucketKey);
            if (current != null && current.inFlight() > 0) {
                buckets.put(bucketKey, new Bucket(current.remaining(), current.resetAt(), current.blockedUntil(), current.inFlight() - 1));
            }
        }
    }

    private void pauseGlobally(String principal, Instant until) {
        globalPauseUntil.merge(principal, until, (current, next) -> next.isAfter(current) ? next : current);
        if (globalPauseUntil.size() > MAX_PRINCIPALS) {
            Instant now = clock.instant();
            globalPauseUntil.values().removeIf(deadline -> !deadline.isAfter(now));
        }
    }

    private void blockBucket(String bucketKey, Instant until) {
        if (bucketKey == null) {
            return;
        }
        synchronized (buckets) {
            Bucket current = buckets.get(bucketKey);
            if (current == null) {
                buckets.put(bucketKey, new Bucket(1, Instant.EPOCH, until, 0));
            } else if (until.isAfter(current.blockedUntil())) {
                buckets.put(bucketKey, new Bucket(current.remaining(), current.resetAt(), until, current.inFlight()));
            }
        }
    }

    /**
     * Who Discord counts a call against: the bot token, as a digest; {@code null}
     * for an interaction-webhook call, which the global bot limit does not cover.
     */
    private static String principal(ResolvedCredential header) {
        if (header == null || header.headerValue() == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(header.headerValue().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void pause(Duration wait) {
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new DiscordDeliveryException("Interrupted waiting for a Discord rate limit", e);
        }
    }

    private void updateBucket(String bucketKey, OutboundResponse<String> response, boolean reserved) {
        if (bucketKey == null) {
            return;
        }
        Integer remaining = intHeader(response, "X-RateLimit-Remaining");
        Double resetAfter = doubleHeader(response, "X-RateLimit-Reset-After");
        if (remaining == null || resetAfter == null) {
            if (reserved) {
                release(bucketKey);
            }
            return;
        }
        Instant resetAt = clock.instant().plusMillis((long) Math.ceil(resetAfter * 1000));
        synchronized (buckets) {
            Bucket current = buckets.get(bucketKey);
            // this call's place is given back; the others still out hold theirs
            int others = current == null ? 0 : Math.max(0, current.inFlight() - (reserved ? 1 : 0));
            // a Retry-After deadline already held is never shortened by a later answer
            Instant held = current == null ? Instant.EPOCH : current.blockedUntil();
            Instant now = clock.instant();
            if (current != null && current.remaining() <= 0 && current.resetAt().isAfter(now)) {
                // An older answer that overlapped the one which exhausted the bucket: the
                // window has not reset, so the exhaustion stands until its own deadline. An
                // answer that reports zero as well keeps the later of the two deadlines.
                if (remaining > 0 || !resetAt.isAfter(current.resetAt())) {
                    buckets.put(bucketKey, new Bucket(current.remaining(), current.resetAt(), held, others));
                    return;
                }
            }
            buckets.put(bucketKey, new Bucket(Math.max(0, remaining - others), resetAt, held, others));
        }
    }

    /** {@code Retry-After} in seconds (may be fractional), else one second. */
    static Duration retryAfter(OutboundResponse<String> response) {
        Double seconds = doubleHeader(response, "Retry-After");
        if (seconds == null || seconds < 0) {
            return Duration.ofSeconds(1);
        }
        return Duration.ofMillis((long) Math.ceil(Math.min(seconds, 86_400) * 1000));
    }

    private static Integer intHeader(OutboundResponse<String> response, String name) {
        try {
            return response.firstHeader(name).map(String::trim).map(Integer::parseInt).orElse(null);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Double doubleHeader(OutboundResponse<String> response, String name) {
        try {
            Double value = response.firstHeader(name).map(String::trim).map(Double::parseDouble).orElse(null);
            return value == null || value.isNaN() || value.isInfinite() ? null : value;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
