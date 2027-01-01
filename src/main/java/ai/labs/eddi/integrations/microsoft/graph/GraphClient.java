/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.microsoft.graph;

import ai.labs.eddi.configs.connections.model.AuthType;
import ai.labs.eddi.connections.ConnectionException;
import ai.labs.eddi.connections.ConnectionResolver;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundBlockedException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.RequestBody;
import ai.labs.eddi.secrets.SecretAccess;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A small Microsoft Graph client over {@link OutboundHttp} (integrations plan
 * §7.1) — deliberately not the Graph SDK, so the SSRF policy, body caps and the
 * no-redirect rule stay in force. Shared by the Graph mail transport and,
 * later, the SharePoint connector and Teams file download.
 * <ul>
 * <li><b>One host.</b> Every request goes to the configured base
 * ({@code eddi.microsoft.graph.base-url}, default
 * {@code https://graph.microsoft.com/v1.0}; a national cloud changes it). An
 * absolute link Graph hands back ({@code @odata.nextLink},
 * {@code @odata.deltaLink}) is followed only when it is https on that host
 * under that path; anything else is refused before the token is attached.
 * Redirects are never followed.</li>
 * <li><b>Credentials</b> come from the EDDI connection a {@link GraphCall}
 * names ({@link ConnectionResolver}); the connection's {@code baseUrlAllowlist}
 * must name the Graph origin.</li>
 * <li><b>Throttling.</b> {@code 429} and {@code 503} are retried after
 * {@code Retry-After} (seconds or an HTTP date), never earlier, within a small
 * budget per call ({@code eddi.microsoft.graph.max-retries},
 * {@code eddi.microsoft.graph.max-retry-wait}); past it the call fails with
 * {@link GraphException.Kind#THROTTLED} carrying the wait, so a poller backs
 * off instead of failing the run.</li>
 * <li><b>Concurrency per key.</b> Calls with the same
 * {@link GraphCall#concurrencyKey()} share
 * {@code eddi.microsoft.graph.max-concurrent-per-key} permits (default 3, under
 * Graph's limit of 4 per app per mailbox). The limit is per node: a mailbox is
 * polled only on the node holding its poll claim, but replies sent from other
 * nodes add to it, and Graph's own 429 is the backstop for that.</li>
 * <li><b>User-Agent</b> {@code ISV|<company>|EDDI/<version>} on every call:
 * SharePoint deprioritises undecorated traffic.</li>
 * </ul>
 * Metrics: {@code eddi.microsoft.graph.requests{operation,outcome}} and
 * {@code eddi.microsoft.graph.throttled{operation}}.
 */
@ApplicationScoped
public class GraphClient {

    /** The default base: the global Microsoft cloud. */
    public static final String DEFAULT_BASE_URL = "https://graph.microsoft.com/v1.0";
    /** A JSON response is never larger than this. */
    static final long MAX_JSON_BYTES = 4L * 1024 * 1024;
    static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);
    /** The auth types an app-only call accepts: client credentials only. */
    public static final Set<AuthType> SERVICE_AUTH_TYPES = Set.of(AuthType.OAUTH2_CLIENT_CREDENTIALS);

    /** Waits; tests replace it. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    private final OutboundHttp http;
    private final Instance<ConnectionResolver> connectionResolver;
    private final ObjectMapper objectMapper;
    private final MeterRegistry meterRegistry;
    private final URI base;
    private final String userAgent;
    private final int maxRetries;
    private final Duration maxRetryWait;
    private final int permitsPerKey;
    private final Duration permitWait;
    private final Sleeper sleeper;
    private final Map<String, Semaphore> permits = new ConcurrentHashMap<>();

    @Inject
    public GraphClient(OutboundHttp http, Instance<ConnectionResolver> connectionResolver, ObjectMapper objectMapper, MeterRegistry meterRegistry,
            @ConfigProperty(name = "eddi.microsoft.graph.base-url", defaultValue = DEFAULT_BASE_URL) String baseUrl,
            @ConfigProperty(name = "eddi.microsoft.graph.user-agent-company", defaultValue = "LabsAI") String company,
            @ConfigProperty(name = "quarkus.application.version", defaultValue = "unknown") String version,
            @ConfigProperty(name = "eddi.microsoft.graph.max-retries", defaultValue = "2") int maxRetries,
            @ConfigProperty(name = "eddi.microsoft.graph.max-retry-wait", defaultValue = "30s") Duration maxRetryWait,
            @ConfigProperty(name = "eddi.microsoft.graph.max-concurrent-per-key", defaultValue = "3") int permitsPerKey) {
        this(http, connectionResolver, objectMapper, meterRegistry, baseUrl, company, version, maxRetries, maxRetryWait, permitsPerKey,
                Duration.ofSeconds(30), duration -> Thread.sleep(duration.toMillis()));
    }

    /** For tests: everything explicit. */
    public GraphClient(OutboundHttp http, Instance<ConnectionResolver> connectionResolver, ObjectMapper objectMapper, MeterRegistry meterRegistry,
            String baseUrl, String company, String version, int maxRetries, Duration maxRetryWait, int permitsPerKey, Duration permitWait,
            Sleeper sleeper) {
        this.http = http;
        this.connectionResolver = connectionResolver;
        this.objectMapper = objectMapper;
        this.meterRegistry = meterRegistry;
        this.base = parseBase(baseUrl);
        this.userAgent = "ISV|" + token(company, "LabsAI") + "|EDDI/" + token(version, "unknown");
        this.maxRetries = Math.max(0, maxRetries);
        this.maxRetryWait = maxRetryWait == null || maxRetryWait.isNegative() ? Duration.ZERO : maxRetryWait;
        this.permitsPerKey = Math.max(1, permitsPerKey);
        this.permitWait = permitWait;
        this.sleeper = sleeper;
    }

    /**
     * The base every call goes to, e.g. {@code https://graph.microsoft.com/v1.0}.
     */
    public URI base() {
        return base;
    }

    /** The origin a connection's {@code baseUrlAllowlist} has to name. */
    public URI origin() {
        return URI.create(base.getScheme() + "://" + base.getAuthority());
    }

    /** The User-Agent sent on every call. */
    public String userAgent() {
        return userAgent;
    }

    /** One path segment, percent-encoded (a mailbox, a folder id). */
    public static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** A query parameter value, percent-encoded. */
    public static String query(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * GET, JSON back.
     *
     * @param pathOrLink
     *            a path under the base ({@code /users/...}) or an absolute link
     *            Graph returned
     */
    public JsonNode getJson(GraphCall call, String pathOrLink) throws GraphException {
        return json(call, send(call, "GET", pathOrLink, RequestBody.EMPTY, null, BodyMode.string(MAX_JSON_BYTES, BodyMode.OnOverflow.FAIL)));
    }

    /** POST a JSON body, JSON back ({@code null} for an empty body). */
    public JsonNode postJson(GraphCall call, String path, Object body) throws GraphException {
        String content;
        try {
            content = objectMapper.writeValueAsString(body);
        } catch (IOException e) {
            throw new GraphException(GraphException.Kind.BAD_REQUEST, "Could not serialise the body of " + call.operation() + ".", e);
        }
        return json(call, send(call, "POST", path, RequestBody.ofString(content), "application/json",
                BodyMode.string(MAX_JSON_BYTES, BodyMode.OnOverflow.FAIL)));
    }

    /**
     * POST a text body (e.g. base64 MIME to {@code sendMail}).
     *
     * @return the status, a 2xx
     */
    public int postText(GraphCall call, String path, String body, String contentType) throws GraphException {
        return send(call, "POST", path, RequestBody.ofString(body), contentType, BodyMode.string(MAX_JSON_BYTES, BodyMode.OnOverflow.TRUNCATE))
                .status();
    }

    /**
     * GET raw bytes (e.g. {@code $value}), at most {@code maxBytes}; sent with
     * {@code Accept: *}{@code /*} unless the call names another.
     */
    public byte[] getBytes(GraphCall call, String pathOrLink, long maxBytes) throws GraphException {
        GraphCall raw = hasHeader(call, "Accept") ? call : call.withHeader("Accept", "*/*");
        return send(raw, "GET", pathOrLink, RequestBody.EMPTY, null, BodyMode.bytes(Math.max(1, maxBytes), BodyMode.OnOverflow.FAIL)).body();
    }

    /**
     * GET a file's content, following the one redirect Graph answers it with.
     *
     * <p>
     * {@code /drives/{d}/items/{i}/content} answers 302 to a pre-authenticated
     * download URL on another host (a SharePoint CDN). That hop is followed here,
     * once, and only it: with no {@code Authorization} header, since the URL
     * carries its own short-lived grant and the token is for Graph alone; with no
     * header of the call but {@code Accept}; over https only; and under the same
     * outbound SSRF policy as every other request, which refuses a private,
     * loopback or metadata address. Redirects of that hop are not followed. Graph
     * answering 200 directly is accepted too.
     *
     * @param maxBytes
     *            the body cap, for both answers
     */
    public byte[] downloadContent(GraphCall call, String pathOrLink, long maxBytes) throws GraphException {
        URI target = target(pathOrLink);
        // One permit for the whole download, the redirected transfer included: released
        // after the first request, a second download for the same drive would start
        // while this one's bytes are still arriving, past the configured bound.
        Semaphore semaphore = acquirePermit(call);
        try {
            return downloadContent(call, target, maxBytes);
        } finally {
            if (semaphore != null) {
                semaphore.release();
            }
        }
    }

    private byte[] downloadContent(GraphCall call, URI target, long maxBytes) throws GraphException {
        GraphCall raw = hasHeader(call, "Accept") ? call : call.withHeader("Accept", "*/*");
        BodyMode<byte[]> mode = BodyMode.bytes(Math.max(1, maxBytes), BodyMode.OnOverflow.FAIL);
        OutboundResponse<byte[]> first;
        try {
            // The download deadline from the first request on: from 2027-04-01 Graph
            // returns the bytes on this request itself instead of redirecting, and
            // already does for an app the tenant opted in early.
            first = sendWithRetries(raw, "GET", target, RequestBody.EMPTY, null, mode, true, downloadTimeout(maxBytes));
        } catch (GraphException e) {
            if (e.kind() == GraphException.Kind.CURSOR_INVALID) {
                // A 410 from /content is the file, not a delta token.
                throw new GraphException(GraphException.Kind.NOT_FOUND, e.status(), e.graphCode(), null,
                        "The content of " + call.operation() + " is gone (" + e.status() + ").", e);
            }
            throw e;
        }
        if (first.status() >= 200 && first.status() < 300) {
            return first.body();
        }
        URI hop = downloadTarget(call, first);
        OutboundRequest request = OutboundRequest.builder(Profile.DEFAULT, hop)
                .method("GET", RequestBody.EMPTY)
                .timeout(downloadTimeout(maxBytes))
                .redirects(RedirectPolicy.NEVER)
                .header("User-Agent", userAgent)
                .header("Accept", headerValue(raw, "Accept"))
                .build();
        OutboundResponse<byte[]> response = exchange(call, request, mode);
        int status = response.status();
        if (status >= 200 && status < 300) {
            count(call, "success");
            return response.body();
        }
        if (status == 429 || status == 503) {
            throttled(call);
            count(call, "throttled");
            Duration wait = retryAfter(response.firstHeader("Retry-After").orElse(null), Instant.now());
            throw new GraphException(GraphException.Kind.THROTTLED, status, null, wait,
                    "The download of " + call.operation() + " was throttled (" + status + ").", null);
        }
        if (status == 404 || status == 410) {
            // Graph itself just said the file exists, so a download URL that is not found
            // or gone has expired or hiccupped: worth another try (the queued row is
            // retried;
            // a file fetched while listing holds the cursor), never "the file is gone",
            // which would settle a changed file as deleted.
            count(call, "server");
            throw new GraphException(GraphException.Kind.SERVER, status, null, null,
                    "The download URL of " + call.operation() + " answered " + status + "; the next run asks Graph again.", null);
        }
        if (status == 401 || status == 403) {
            // The hop carries no credential on purpose. A download host that wants one is
            // most likely the retirement of pre-authenticated (tempauth) URLs, from
            // 2027-04-01: Graph is then expected to return the content directly instead.
            count(call, "policy");
            throw new GraphException(GraphException.Kind.POLICY, status, null, null,
                    "The download host refused " + call.operation() + " without credentials (" + status + "). Pre-authenticated "
                            + "download URLs are retiring (from 2027-04-01); the Graph token is never sent to another host.",
                    null);
        }
        throw failure(call, response);
    }

    /**
     * The whole-exchange deadline of a download: the request timeout, plus a second
     * for every 256 KB the body may be. A 25 MB file then has 130 seconds, about
     * 200 KB/s, instead of the 30 a JSON call gets.
     */
    static Duration downloadTimeout(long maxBytes) {
        return REQUEST_TIMEOUT.plusSeconds(Math.max(0, maxBytes) / (256 * 1024));
    }

    /**
     * Where a download redirect points, refused unless it is an absolute https URL
     * with no user info.
     */
    private static URI downloadTarget(GraphCall call, OutboundResponse<?> redirect) throws GraphException {
        String location = redirect.firstHeader("Location").orElse(null);
        if (location == null || location.isBlank()) {
            throw new GraphException(GraphException.Kind.SERVER, redirect.status(), null, null,
                    "Graph redirected " + call.operation() + " without a Location.", null);
        }
        URI hop;
        try {
            hop = URI.create(location.strip());
        } catch (IllegalArgumentException e) {
            throw new GraphException(GraphException.Kind.POLICY, "Graph redirected " + call.operation() + " to a Location that is not a URI.", e);
        }
        if (!"https".equalsIgnoreCase(hop.getScheme()) || hop.getHost() == null || hop.getRawUserInfo() != null) {
            throw new GraphException(GraphException.Kind.POLICY,
                    "Refused the download redirect of " + call.operation() + " to " + OutboundHttp.withoutQuery(hop) + ": https only.", null);
        }
        return hop;
    }

    private static String headerValue(GraphCall call, String name) {
        return call.headers().entrySet().stream().filter(header -> header.getKey().equalsIgnoreCase(name)).map(Map.Entry::getValue).findFirst()
                .orElse(null);
    }

    private JsonNode json(GraphCall call, OutboundResponse<String> response) throws GraphException {
        String body = response.body();
        if (body == null || body.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(body);
        } catch (IOException e) {
            throw new GraphException(GraphException.Kind.SERVER, response.status(), null, null,
                    "Graph answered " + call.operation() + " with a body that is not JSON.", e);
        }
    }

    /**
     * Resolves {@code pathOrLink} against the base, refusing any absolute link that
     * is not https on the base host under the base path.
     */
    URI target(String pathOrLink) throws GraphException {
        if (pathOrLink == null || pathOrLink.isBlank()) {
            throw new GraphException(GraphException.Kind.POLICY, "A Graph call needs a path.", null);
        }
        if (pathOrLink.startsWith("/")) {
            return URI.create(base + pathOrLink);
        }
        URI link;
        try {
            link = URI.create(pathOrLink);
        } catch (IllegalArgumentException e) {
            throw new GraphException(GraphException.Kind.POLICY, "Graph returned a link that is not a URI.", e);
        }
        String path = link.getRawPath() == null ? "" : link.getRawPath();
        boolean sameHost = "https".equalsIgnoreCase(link.getScheme()) && link.getRawUserInfo() == null
                && base.getHost().equalsIgnoreCase(link.getHost()) && link.getPort() == base.getPort();
        boolean underBase = path.equals(base.getRawPath()) || path.startsWith(base.getRawPath() + "/");
        if (!sameHost || !underBase || path.contains("/../") || path.endsWith("/..")) {
            throw new GraphException(GraphException.Kind.POLICY,
                    "Refused to follow a link outside " + base + " (" + OutboundHttp.withoutQuery(link) + ").", null);
        }
        return link;
    }

    /**
     * One call under its concurrency-key permit. {@link #downloadContent} holds the
     * permit itself, across its redirect, and calls {@link #sendWithRetries}.
     */
    private <T> OutboundResponse<T> send(GraphCall call, String method, String pathOrLink, RequestBody body, String contentType, BodyMode<T> mode)
            throws GraphException {
        URI target = target(pathOrLink);
        Semaphore semaphore = acquirePermit(call);
        try {
            return sendWithRetries(call, method, target, body, contentType, mode, false, REQUEST_TIMEOUT);
        } finally {
            if (semaphore != null) {
                semaphore.release();
            }
        }
    }

    /**
     * Takes one of the call's concurrency-key permits, waiting at most
     * {@code permitWait}.
     *
     * @return the semaphore to release, or null for a call without a key
     */
    private Semaphore acquirePermit(GraphCall call) throws GraphException {
        if (call.concurrencyKey() == null) {
            return null;
        }
        Semaphore semaphore = permits.computeIfAbsent(call.concurrencyKey().toLowerCase(Locale.ROOT), k -> new Semaphore(permitsPerKey, true));
        boolean acquired;
        try {
            acquired = semaphore.tryAcquire(permitWait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GraphException(GraphException.Kind.TRANSPORT, "Interrupted waiting to call Graph.", e);
        }
        if (!acquired) {
            count(call, "throttled");
            throttled(call);
            throw new GraphException(GraphException.Kind.THROTTLED, -1, null, null,
                    "Too many concurrent Graph calls for one mailbox or drive (" + call.operation() + "); try again later.", null);
        }
        return semaphore;
    }

    /**
     * @param redirectIsAnswer
     *            hand a 3xx back to the caller instead of failing on it — only
     *            {@link #downloadContent} asks
     * @param timeout
     *            the whole-exchange deadline of each attempt
     */
    private <T> OutboundResponse<T> sendWithRetries(GraphCall call, String method, URI target, RequestBody body, String contentType, BodyMode<T> mode,
                                                    boolean redirectIsAnswer, Duration timeout)
            throws GraphException {
        Duration waited = Duration.ZERO;
        boolean renewed = false;
        int attempt = 0;
        while (true) {
            ResolvedCredential credential = credential(call, target);
            OutboundResponse<T> response = sendOnce(call, credential, method, target, body, contentType, mode, timeout);
            int status = response.status();
            if (status >= 200 && status < 300) {
                count(call, "success");
                return response;
            }
            if (redirectIsAnswer && (status == 301 || status == 302 || status == 303 || status == 307 || status == 308)) {
                return response;
            }
            if (status == 429 || status == 503) {
                throttled(call);
                Duration retryAfter = retryAfter(response.firstHeader("Retry-After").orElse(null), Instant.now());
                Duration wait = retryAfter == null ? Duration.ofSeconds(1L << Math.min(attempt, 4)) : retryAfter;
                if (attempt < maxRetries && waited.plus(wait).compareTo(maxRetryWait) <= 0) {
                    try {
                        sleeper.sleep(wait);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new GraphException(GraphException.Kind.TRANSPORT, "Interrupted waiting out Graph throttling.", e);
                    }
                    waited = waited.plus(wait);
                    attempt++;
                    continue;
                }
                count(call, "throttled");
                ErrorBody error = errorBody(response);
                throw new GraphException(GraphException.Kind.THROTTLED, status, error.code(), wait,
                        "Graph throttled " + call.operation() + " (" + status + "); retry after " + wait.toSeconds() + "s.", null);
            }
            if (status == 401 && !renewed && !call.perUser()
                    && connectionResolver.get().discardRejectedServiceToken(call.reference(), credential)) {
                // The stored token was refused before it expired; once more with a new one.
                // Graph checks the token first, so nothing was sent or changed yet.
                renewed = true;
                continue;
            }
            throw failure(call, response);
        }
    }

    private <T> OutboundResponse<T> sendOnce(GraphCall call, ResolvedCredential credential, String method, URI target, RequestBody body,
                                             String contentType,
                                             BodyMode<T> mode, Duration timeout)
            throws GraphException {
        OutboundRequest.Builder request = OutboundRequest.builder(Profile.DEFAULT, target)
                .method(method, body)
                .timeout(timeout)
                .redirects(RedirectPolicy.NEVER)
                .header(credential.headerName(), credential.headerValue())
                .header("User-Agent", userAgent);
        if (!hasHeader(call, "Accept")) {
            request.header("Accept", "application/json");
        }
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        for (var header : call.headers().entrySet()) {
            request.header(header.getKey(), header.getValue());
        }
        return exchange(call, request.build(), mode);
    }

    /** One request, its transport failures translated. */
    private <T> OutboundResponse<T> exchange(GraphCall call, OutboundRequest request, BodyMode<T> mode) throws GraphException {
        try {
            return http.send(request, mode);
        } catch (BodyTooLargeException e) {
            count(call, "too_large");
            throw new GraphException(GraphException.Kind.TOO_LARGE, "The response of " + call.operation() + " is larger than " + e.maxBytes()
                    + " bytes.", e);
        } catch (OutboundBlockedException e) {
            count(call, "policy");
            throw new GraphException(GraphException.Kind.POLICY, "The outbound policy refused " + call.operation() + ": " + e.getMessage(), e);
        } catch (HttpTimeoutException e) {
            count(call, "timeout");
            throw new GraphException(GraphException.Kind.TRANSPORT, "Graph did not answer " + call.operation() + " in time.", e);
        } catch (IOException e) {
            count(call, "transport");
            throw new GraphException(GraphException.Kind.TRANSPORT, "Calling Graph for " + call.operation() + " failed: " + e.getMessage(), e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new GraphException(GraphException.Kind.TRANSPORT, "Interrupted calling Graph.", e);
        }
    }

    private static final SecretAccess PER_USER_SECRET_ACCESS = SecretAccess.withoutAgent("Microsoft Graph per-user call");

    private static final SecretAccess INGESTION_SECRET_ACCESS = SecretAccess.withoutAgent("Microsoft Graph ingestion of a user's own files");

    private ResolvedCredential credential(GraphCall call, URI target) throws GraphException {
        if (connectionResolver == null || !connectionResolver.isResolvable()) {
            throw new GraphException(GraphException.Kind.CREDENTIAL, "Connections are not available in this deployment.", null);
        }
        try {
            ConnectionResolver resolver = connectionResolver.get();
            if (call.source() != null) {
                return resolver.resolveForIngestion(call.reference(), target, call.source(), INGESTION_SECRET_ACCESS);
            }
            // No per-user caller exists yet, and none knows its agent: until one does, its
            // vault references resolve only where the grant is open to every agent.
            return call.perUser()
                    ? resolver.resolve(call.reference(), target, call.principal(), PER_USER_SECRET_ACCESS)
                    : resolver.resolveService(call.reference(), target, SERVICE_AUTH_TYPES);
        } catch (ConnectionException e) {
            count(call, "credential");
            throw new GraphException(GraphException.Kind.CREDENTIAL,
                    "The Graph credential of connection '" + call.connection() + "' could not be resolved: " + e.getMessage(), e);
        }
    }

    private GraphException failure(GraphCall call, OutboundResponse<?> response) {
        int status = response.status();
        ErrorBody error = errorBody(response);
        GraphException.Kind kind;
        if (status == 410 || isResyncCode(error.code())) {
            kind = GraphException.Kind.CURSOR_INVALID;
        } else if (status == 401) {
            kind = GraphException.Kind.UNAUTHORIZED;
        } else if (status == 403) {
            kind = GraphException.Kind.FORBIDDEN;
        } else if (status == 404) {
            kind = GraphException.Kind.NOT_FOUND;
        } else if (status >= 500) {
            kind = GraphException.Kind.SERVER;
        } else {
            kind = GraphException.Kind.BAD_REQUEST;
        }
        count(call, kind.name().toLowerCase(Locale.ROOT));
        String detail = error.message() == null ? "" : ": " + error.message();
        return new GraphException(kind, status, error.code(), null,
                "Graph refused " + call.operation() + " with " + status + (error.code() == null ? "" : " " + error.code()) + detail, null);
    }

    private static boolean hasHeader(GraphCall call, String name) {
        return call.headers().keySet().stream().anyMatch(name::equalsIgnoreCase);
    }

    /** Graph's codes for a delta or sync token that cannot be continued. */
    static boolean isResyncCode(String code) {
        if (code == null) {
            return false;
        }
        String lowered = code.toLowerCase(Locale.ROOT);
        return lowered.equals("resyncrequired") || lowered.equals("syncstatenotfound") || lowered.equals("syncstateinvalid")
                || lowered.equals("invalidsyncstate") || lowered.equals("resyncchangesapplydifferences")
                || lowered.equals("resyncchangesuploaddifferences");
    }

    record ErrorBody(String code, String message) {
    }

    private ErrorBody errorBody(OutboundResponse<?> response) {
        if (!(response.body() instanceof String text) || text.isBlank()) {
            return new ErrorBody(null, null);
        }
        try {
            JsonNode error = objectMapper.readTree(text).path("error");
            String code = error.path("code").isTextual() ? error.path("code").asText() : null;
            String message = error.path("message").isTextual() ? error.path("message").asText() : null;
            return new ErrorBody(bounded(code, 80), bounded(message, 300));
        } catch (IOException e) {
            return new ErrorBody(null, null);
        }
    }

    private static String bounded(String value, int max) {
        if (value == null) {
            return null;
        }
        String flat = value.replaceAll("[\\r\\n\\t]+", " ").strip();
        return flat.length() > max ? flat.substring(0, max) + "…" : flat;
    }

    /**
     * {@code Retry-After} as a wait: delay-seconds or an HTTP date; null when
     * absent or unreadable.
     */
    static Duration retryAfter(String header, Instant now) {
        if (header == null || header.isBlank()) {
            return null;
        }
        String value = header.strip();
        try {
            long seconds = Long.parseLong(value);
            return seconds < 0 ? null : Duration.ofSeconds(seconds);
        } catch (NumberFormatException notSeconds) {
            try {
                Instant at = ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
                Duration wait = Duration.between(now, at);
                return wait.isNegative() ? Duration.ZERO : wait;
            } catch (DateTimeParseException notDate) {
                return null;
            }
        }
    }

    private void count(GraphCall call, String outcome) {
        if (meterRegistry != null) {
            Counter.builder("eddi.microsoft.graph.requests").tag("operation", call.operation()).tag("outcome", outcome).register(meterRegistry)
                    .increment();
        }
    }

    private void throttled(GraphCall call) {
        if (meterRegistry != null) {
            Counter.builder("eddi.microsoft.graph.throttled").tag("operation", call.operation()).register(meterRegistry).increment();
        }
    }

    private static URI parseBase(String baseUrl) {
        String value = baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.strip();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        URI uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawQuery() != null || uri.getRawFragment() != null
                || uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("eddi.microsoft.graph.base-url must be an https URL without query, e.g. " + DEFAULT_BASE_URL);
        }
        return uri;
    }

    private static String token(String value, String fallback) {
        String cleaned = value == null ? "" : value.replaceAll("[^A-Za-z0-9._-]", "");
        return cleaned.isEmpty() ? fallback : cleaned;
    }
}
