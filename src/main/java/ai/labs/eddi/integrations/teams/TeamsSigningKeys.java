/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.engine.httpclient.outbound.Profile;
import ai.labs.eddi.engine.httpclient.outbound.RedirectPolicy;
import ai.labs.eddi.engine.httpclient.outbound.SsrfPolicy;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.security.KeyFactory;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The Bot Connector's token-signing keys, read from its OpenID metadata
 * ({@value #OPENID_CONFIGURATION}) and the {@code jwks_uri} it names.
 * <p>
 * Fetches run in the background, one at a time, and a message waits for one at
 * most {@link #MAX_WAIT_FOR_FETCH}, so a slow key server cannot hold request
 * threads for longer:
 * <ul>
 * <li><b>Known key.</b> From {@link #BACKGROUND_REFRESH_AGE} on the keys are
 * renewed without anyone waiting. Past {@link #REFRESH_INTERVAL}, the interval
 * the Bot Connector documentation asks for, the message that starts the refresh
 * waits for it. A failed refresh keeps the keys already held and is repeated
 * after {@link #FAILED_REFRESH_RETRY_INTERVAL}.</li>
 * <li><b>Unknown key.</b> Keys may be added at any time, so it causes a fetch.
 * Anyone who can post to the public endpoint can cause it, before any
 * authentication, so it is limited to one per
 * {@link #UNKNOWN_KID_REFETCH_INTERVAL}, or one per
 * {@link #UNKNOWN_KID_RETRY_INTERVAL} while the last fetch failed.</li>
 * </ul>
 * At most {@link #MAX_WAITING} requests wait at the same time; the next one
 * goes on at once with the keys already held.
 * <p>
 * Only RSA keys are kept. The {@code jwks_uri} must be https on
 * {@value #KEYS_HOST}: the metadata document cannot redirect key retrieval
 * somewhere else.
 *
 * @since 6.8.0
 */
@ApplicationScoped
public class TeamsSigningKeys {

    private static final Logger LOGGER = Logger.getLogger(TeamsSigningKeys.class);

    public static final String OPENID_CONFIGURATION = "https://login.botframework.com/v1/.well-known/openidconfiguration";
    static final String KEYS_HOST = "login.botframework.com";
    static final Duration REFRESH_INTERVAL = Duration.ofHours(24);
    static final Duration BACKGROUND_REFRESH_AGE = Duration.ofHours(12);
    static final Duration FAILED_REFRESH_RETRY_INTERVAL = Duration.ofHours(1);
    static final Duration UNKNOWN_KID_REFETCH_INTERVAL = Duration.ofMinutes(5);
    static final Duration UNKNOWN_KID_RETRY_INTERVAL = Duration.ofMinutes(1);
    static final Duration MAX_WAIT_FOR_FETCH = Duration.ofSeconds(5);
    static final int MAX_WAITING = 20;
    /**
     * The keys document was 765 KB on 2026-12-23: it holds a few hundred keys, each
     * with its certificate chain. Too low a cap means no key loads and every
     * message is refused.
     */
    static final long MAX_DOCUMENT_BYTES = 4L * 1024 * 1024;

    /** A signing key and the channels it is endorsed for. */
    public record SigningKey(RSAPublicKey publicKey, Set<String> endorsements) {
    }

    /**
     * The key is not among those held, and whether the Bot Connector publishes it
     * could not be found out now: the last fetch failed or is still running.
     */
    public static class KeysUnavailableException extends Exception {
        KeysUnavailableException() {
            super("The Bot Connector signing keys could not be fetched");
        }
    }

    /** Fetches a document; a seam for tests. */
    @FunctionalInterface
    interface Fetcher {
        String get(URI uri) throws IOException, InterruptedException;
    }

    private final Fetcher fetcher;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    private final Executor background;

    /** Slots of requests waiting for a fetch; package-private for tests. */
    final Semaphore waiting = new Semaphore(MAX_WAITING);
    private volatile Map<String, SigningKey> keys = Map.of();
    private volatile Instant fetchedAt = Instant.EPOCH;
    private volatile Instant lastAttempt = Instant.EPOCH;
    private volatile boolean lastFetchFailed = true;
    /** The latest fetch; done when none is running. */
    private volatile CompletableFuture<Void> fetch = CompletableFuture.completedFuture(null);

    @Inject
    public TeamsSigningKeys(OutboundHttp http, ObjectMapper objectMapper) {
        this(uri -> fetchWith(http, uri), objectMapper, Clock.systemUTC(), Thread::startVirtualThread);
    }

    TeamsSigningKeys(Fetcher fetcher, ObjectMapper objectMapper, Clock clock, Executor background) {
        this.fetcher = fetcher;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.background = background;
    }

    /**
     * The key with id {@code kid}, or {@code null} when the last successful fetch
     * did not name it and no new one is due.
     *
     * @throws KeysUnavailableException
     *             when that could not be found out now
     */
    public SigningKey find(String kid) throws KeysUnavailableException {
        if (kid == null || kid.isBlank()) {
            return null;
        }
        if (keys.containsKey(kid)) {
            renewIfOld();
            return keys.get(kid);
        }
        if (startFetchIfDue(lastFetchFailed ? UNKNOWN_KID_RETRY_INTERVAL : UNKNOWN_KID_REFETCH_INTERVAL) || !fetch.isDone()) {
            awaitFetch();
        }
        // Read before the key: a fetch ending in between must not turn the key it
        // brought into an unknown one.
        boolean undecided = !fetch.isDone() || lastFetchFailed;
        SigningKey key = keys.get(kid);
        if (key == null && undecided) {
            throw new KeysUnavailableException();
        }
        return key;
    }

    private void renewIfOld() {
        Duration age = Duration.between(fetchedAt, clock.instant());
        if (age.compareTo(BACKGROUND_REFRESH_AGE) > 0 && startFetchIfDue(FAILED_REFRESH_RETRY_INTERVAL)
                && age.compareTo(REFRESH_INTERVAL) > 0) {
            awaitFetch();
        }
    }

    private boolean due(Duration minInterval) {
        return !lastAttempt.plus(minInterval).isAfter(clock.instant());
    }

    /**
     * Starts a fetch unless one is running or was attempted less than
     * {@code minInterval} ago.
     *
     * @return whether this call started it
     */
    private boolean startFetchIfDue(Duration minInterval) {
        if (!due(minInterval)) {
            return false;
        }
        CompletableFuture<Void> started = new CompletableFuture<>();
        synchronized (this) {
            if (!fetch.isDone() || !due(minInterval)) {
                return false;
            }
            lastAttempt = clock.instant();
            fetch = started;
        }
        boolean accepted = false;
        try {
            // Org hand-off: the keys are Microsoft's public ones, one set for the whole
            // instance, and one fetch serves every waiting request. It touches no
            // organisation data, so it needs no organisation binding
            // (OrgHandOffGuardTest lists this class).
            background.execute(() -> {
                try {
                    fetchKeys();
                } finally {
                    started.complete(null);
                }
            });
            accepted = true;
        } catch (RuntimeException e) {
            LOGGER.warnf("Could not start fetching the Bot Connector signing keys (%s).", e.getMessage());
        } finally {
            if (!accepted) {
                // Whatever was thrown: a fetch left open would block every later one.
                lastFetchFailed = true;
                started.complete(null);
            }
        }
        return true;
    }

    private void awaitFetch() {
        if (!waiting.tryAcquire()) {
            return;
        }
        try {
            fetch.get(MAX_WAIT_FOR_FETCH.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException | ExecutionException e) {
            LOGGER.debug("Still fetching the Bot Connector signing keys; going on with the keys already held.");
        } finally {
            waiting.release();
        }
    }

    private void fetchKeys() {
        Instant started = clock.instant();
        boolean failed = true;
        try {
            Map<String, SigningKey> loaded = load();
            if (loaded.isEmpty()) {
                LOGGER.warn("The Bot Connector published no usable RSA signing keys; keeping the keys already held.");
                return;
            }
            keys = Map.copyOf(loaded);
            fetchedAt = started;
            failed = false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            LOGGER.warn("Interrupted while fetching the Bot Connector signing keys; keeping the keys already held.");
        } catch (Exception e) {
            LOGGER.warnf("Could not fetch the Bot Connector signing keys (%s); keeping the keys already held.", e.getMessage());
        } finally {
            lastFetchFailed = failed;
            // Counted from the end, so a slow failing fetch is not repeated at once.
            lastAttempt = clock.instant();
        }
    }

    private Map<String, SigningKey> load() throws IOException, InterruptedException {
        JsonNode metadata = objectMapper.readTree(fetcher.get(URI.create(OPENID_CONFIGURATION)));
        String jwksUri = metadata.path("jwks_uri").asText(null);
        URI keysUri = jwksUri == null ? null : URI.create(jwksUri);
        if (keysUri == null || !"https".equalsIgnoreCase(keysUri.getScheme()) || !KEYS_HOST.equalsIgnoreCase(keysUri.getHost())
                || keysUri.getPort() != -1 || keysUri.getUserInfo() != null) {
            throw new IOException("the OpenID metadata names a jwks_uri outside https://" + KEYS_HOST);
        }
        JsonNode jwks = objectMapper.readTree(fetcher.get(keysUri));
        Map<String, SigningKey> loaded = new HashMap<>();
        for (JsonNode jwk : jwks.path("keys")) {
            String kid = jwk.path("kid").asText(null);
            if (kid == null || kid.isBlank() || !"RSA".equals(jwk.path("kty").asText(null))) {
                continue;
            }
            String use = jwk.path("use").asText(null);
            if (use != null && !"sig".equals(use)) {
                continue;
            }
            try {
                BigInteger modulus = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.path("n").asText("")));
                BigInteger exponent = new BigInteger(1, Base64.getUrlDecoder().decode(jwk.path("e").asText("")));
                if (modulus.bitLength() < 2048) {
                    continue;
                }
                RSAPublicKey publicKey = (RSAPublicKey) KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(modulus, exponent));
                Set<String> endorsements = new HashSet<>();
                for (JsonNode endorsement : jwk.path("endorsements")) {
                    if (endorsement.isTextual()) {
                        endorsements.add(endorsement.asText());
                    }
                }
                loaded.put(kid, new SigningKey(publicKey, Set.copyOf(endorsements)));
            } catch (Exception e) {
                LOGGER.debugf("Skipping an unreadable Bot Connector key %s: %s", kid, e.getMessage());
            }
        }
        return loaded;
    }

    private static String fetchWith(OutboundHttp http, URI uri) throws IOException, InterruptedException {
        var request = OutboundRequest.get(Profile.DEFAULT, uri)
                .ssrf(SsrfPolicy.STRICT)
                .redirects(RedirectPolicy.NEVER)
                .header("Accept", "application/json")
                .build();
        OutboundResponse<String> response = http.send(request, BodyMode.string(MAX_DOCUMENT_BYTES, BodyMode.OnOverflow.FAIL));
        if (response.status() != 200) {
            throw new IOException("HTTP " + response.status() + " from " + OutboundHttp.withoutQuery(uri));
        }
        return response.body();
    }
}
