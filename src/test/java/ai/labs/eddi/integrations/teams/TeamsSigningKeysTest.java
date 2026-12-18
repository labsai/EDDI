/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The refresh schedule of {@link TeamsSigningKeys}: a failed scheduled refresh
 * is retried after minutes, and callers holding keys do not wait for a refresh
 * in flight.
 */
class TeamsSigningKeysTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Instant START = Instant.parse("2026-12-17T08:00:00Z");
    private static KeyPair key;

    private final AtomicInteger keyFetches = new AtomicInteger();
    private final AtomicBoolean failing = new AtomicBoolean();
    private volatile CountDownLatch fetchEntered;
    private volatile CountDownLatch fetchReleased;
    private MutableClock clock;
    private TeamsSigningKeys keys;

    @BeforeAll
    static void generate() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        key = generator.generateKeyPair();
    }

    @BeforeEach
    void setUp() {
        clock = new MutableClock(START);
        keys = new TeamsSigningKeys(this::fetch, MAPPER, clock);
    }

    private String fetch(URI uri) throws IOException, InterruptedException {
        if (uri.toString().equals(TeamsSigningKeys.OPENID_CONFIGURATION)) {
            return "{\"jwks_uri\":\"https://login.botframework.com/v1/.well-known/keys\"}";
        }
        keyFetches.incrementAndGet();
        CountDownLatch entered = fetchEntered;
        if (entered != null) {
            entered.countDown();
            assertTrue(fetchReleased.await(10, TimeUnit.SECONDS));
        }
        if (failing.get()) {
            throw new IOException("login.botframework.com unreachable");
        }
        RSAPublicKey publicKey = (RSAPublicKey) key.getPublic();
        Map<String, Object> jwk = Map.of("kty", "RSA", "use", "sig", "kid", "k1", "n", b64(publicKey.getModulus()), "e",
                b64(publicKey.getPublicExponent()), "endorsements", List.of("msteams"));
        return MAPPER.writeValueAsString(Map.of("keys", List.of(jwk)));
    }

    private static String b64(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    @Test
    @DisplayName("a failed scheduled refresh is tried again after minutes, not after another day")
    void failedRefreshIsRetriedSoon() {
        assertNotNull(keys.find("k1"));
        assertEquals(1, keyFetches.get());

        clock.advance(TeamsSigningKeys.REFRESH_INTERVAL.plusMinutes(1));
        failing.set(true);
        assertNotNull(keys.find("k1"), "the keys already held stay in use");
        assertEquals(2, keyFetches.get());

        clock.advance(TeamsSigningKeys.FAILED_REFRESH_RETRY.minusSeconds(1));
        keys.find("k1");
        assertEquals(2, keyFetches.get(), "not before the retry interval");

        clock.advance(Duration.ofSeconds(2));
        failing.set(false);
        keys.find("k1");
        assertEquals(3, keyFetches.get(), "retried once the interval has passed");

        clock.advance(TeamsSigningKeys.FAILED_REFRESH_RETRY.plusMinutes(1));
        keys.find("k1");
        assertEquals(3, keyFetches.get(), "a successful refresh holds for the full day again");
    }

    @Test
    @DisplayName("while a scheduled refresh is in flight, a caller holding keys goes on with them")
    void holdersDoNotWaitForARefresh() throws Exception {
        assertNotNull(keys.find("k1"));
        clock.advance(TeamsSigningKeys.REFRESH_INTERVAL.plusMinutes(1));
        fetchEntered = new CountDownLatch(1);
        fetchReleased = new CountDownLatch(1);
        Thread refresher = Thread.ofVirtual().start(() -> keys.find("k1"));
        try {
            assertTrue(fetchEntered.await(10, TimeUnit.SECONDS));
            long started = System.nanoTime();
            assertNotNull(keys.find("k1"));
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(5), "the second caller waited for the fetch");
        } finally {
            fetchReleased.countDown();
            refresher.join(10_000);
        }
        assertEquals(2, keyFetches.get());
    }

    @Test
    @DisplayName("a caller with no keys yet waits for the fetch in flight instead of refusing the token")
    void coldStartCallersWait() throws Exception {
        fetchEntered = new CountDownLatch(1);
        fetchReleased = new CountDownLatch(1);
        Thread first = Thread.ofVirtual().start(() -> keys.find("k1"));
        var second = new CompletableFuture<TeamsSigningKeys.SigningKey>();
        try {
            assertTrue(fetchEntered.await(10, TimeUnit.SECONDS));
            Thread.ofVirtual().start(() -> second.complete(keys.find("k1")));
            Thread.sleep(200);
            assertFalse(second.isDone(), "the second caller returned before the keys arrived");
        } finally {
            fetchReleased.countDown();
            first.join(10_000);
        }
        assertNotNull(second.get(10, TimeUnit.SECONDS));
        assertEquals(1, keyFetches.get());
    }

    /** A clock the test moves by hand. */
    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
