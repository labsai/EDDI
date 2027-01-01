/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams;

import ai.labs.eddi.engine.httpclient.outbound.BodyMode;
import ai.labs.eddi.engine.httpclient.outbound.BodyTooLargeException;
import ai.labs.eddi.engine.httpclient.outbound.OutboundHttp;
import ai.labs.eddi.engine.httpclient.outbound.OutboundRequest;
import ai.labs.eddi.engine.httpclient.outbound.OutboundResponse;
import ai.labs.eddi.integrations.teams.TeamsSigningKeys.KeysUnavailableException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link TeamsSigningKeys} over {@link OutboundHttp}, with the size cap of each
 * request enforced as the HTTP layer does.
 */
class TeamsSigningKeysTest {

    /**
     * What login.botframework.com served on 2026-12-23: 217 keys, each with its
     * certificate chain.
     */
    private static final int PUBLISHED_BYTES = 765_063;
    private static final int PUBLISHED_KEYS = 217;
    private static final String KID = "key-1";
    private static final long WAIT_MS = TeamsSigningKeys.MAX_WAIT_FOR_FETCH.toMillis();
    private static final Instant START = Instant.parse("2026-12-24T08:00:00Z");

    private final ObjectMapper mapper = new ObjectMapper();
    private String keysDocument;
    private TeamsSigningKeys keys;

    @BeforeEach
    void setUp() throws Exception {
        OutboundHttp http = mock(OutboundHttp.class);
        when(http.send(any(), any())).thenAnswer(invocation -> {
            OutboundRequest request = invocation.getArgument(0);
            BodyMode<?> mode = invocation.getArgument(1);
            String body = document(request.uri());
            assertEquals(BodyMode.OnOverflow.FAIL, mode.onOverflow());
            if (body.getBytes(StandardCharsets.UTF_8).length > mode.maxBytes()) {
                throw new BodyTooLargeException(mode.maxBytes());
            }
            return new OutboundResponse<>(200, "OK", Map.of(), request.uri(), List.<URI>of(), body, false);
        });
        keys = new TeamsSigningKeys(http, mapper);
    }

    @Test
    @DisplayName("a key document twice the size Microsoft publishes today is loaded")
    void loadsADocumentOfPublishedSize() throws Exception {
        keysDocument = documentOf(2 * PUBLISHED_BYTES);
        assertTrue(keysDocument.length() >= 2 * PUBLISHED_BYTES);

        TeamsSigningKeys.SigningKey key = keys.find(KID);

        assertNotNull(key);
        assertTrue(key.endorsements().contains("msteams"));
    }

    @Test
    @DisplayName("a document over the cap is refused, not read in part")
    void refusesADocumentOverTheCap() throws Exception {
        keysDocument = documentOf((int) TeamsSigningKeys.MAX_DOCUMENT_BYTES + 1);

        assertThrows(KeysUnavailableException.class, () -> keys.find(KID));
    }

    @Test
    @DisplayName("while a renewal hangs, a known key is served at once; an unknown one is undecided after one bounded wait")
    void slowKeyServerDoesNotHoldMessages() throws Exception {
        HangingServer server = new HangingServer();
        assertNotNull(server.keys.find(KID));
        server.hang();
        server.now.set(START.plus(Duration.ofHours(13)));
        try {
            assertTrue(millis(() -> assertNotNull(server.keys.find(KID))) < WAIT_MS - 1000, "the renewal is not waited for");
            assertTrue(server.started.await(10, TimeUnit.SECONDS), "the renewal runs in the background");
            long waited = millis(() -> assertThrows(KeysUnavailableException.class, () -> server.keys.find("unknown")));
            assertTrue(waited >= WAIT_MS - 200 && waited < 2 * WAIT_MS - 500, "waited " + waited + " ms");
        } finally {
            server.release.countDown();
        }
    }

    @Test
    @DisplayName("past 24 hours the message that starts the refresh waits, bounded; the others with a known key do not")
    void expiredKeysWaitOnce() throws Exception {
        HangingServer server = new HangingServer();
        assertNotNull(server.keys.find(KID));
        server.hang();
        server.now.set(START.plus(Duration.ofHours(25)));
        try {
            long first = millis(() -> assertNotNull(server.keys.find(KID)));
            assertTrue(first >= WAIT_MS - 200 && first < 2 * WAIT_MS - 500, "waited " + first + " ms");
            assertTrue(millis(() -> assertNotNull(server.keys.find(KID))) < WAIT_MS - 1000, "only the first one waits");
        } finally {
            server.release.countDown();
        }
    }

    @Test
    @DisplayName("a message that waits for a fetch another one started gets the key from it")
    void waiterGetsTheKey() throws Exception {
        HangingServer server = new HangingServer();
        server.hang();
        FutureTask<Object> first = new FutureTask<>(() -> server.keys.find(KID));
        Thread.startVirtualThread(first);
        assertTrue(server.started.await(10, TimeUnit.SECONDS));
        FutureTask<Object> second = new FutureTask<>(() -> server.keys.find(KID));
        Thread.startVirtualThread(second);
        assertTrue(waitUntil(() -> server.keys.waiting.availablePermits() == TeamsSigningKeys.MAX_WAITING - 2));
        server.release.countDown();
        assertNotNull(first.get(10, TimeUnit.SECONDS));
        assertNotNull(second.get(10, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("only so many requests wait at a time; the next one is answered at once")
    void waitingRequestsAreCapped() throws Exception {
        HangingServer server = new HangingServer();
        server.hang();
        try {
            for (int i = 0; i < TeamsSigningKeys.MAX_WAITING; i++) {
                Thread.startVirtualThread(new FutureTask<>(() -> server.keys.find("unknown")));
            }
            assertTrue(waitUntil(() -> server.keys.waiting.availablePermits() == 0));
            assertTrue(millis(() -> assertThrows(KeysUnavailableException.class, () -> server.keys.find("unknown"))) < WAIT_MS - 1000);
        } finally {
            server.release.countDown();
        }
    }

    @Test
    @DisplayName("a refused background thread leaves the lookup undecided and the next fetch possible")
    void refusedBackgroundThread() throws Exception {
        keysDocument = documentOf(1000);
        AtomicReference<Instant> now = new AtomicReference<>(START);
        AtomicBoolean refuse = new AtomicBoolean(true);
        TeamsSigningKeys refused = new TeamsSigningKeys(this::document, mapper, clock(now), task -> {
            if (refuse.get()) {
                throw new RejectedExecutionException("shutting down");
            }
            task.run();
        });
        assertThrows(KeysUnavailableException.class, () -> refused.find(KID));
        refuse.set(false);
        now.set(START.plusSeconds(61));
        assertNotNull(refused.find(KID));
    }

    @Test
    @DisplayName("an Error on starting or during a fetch does not block the next one")
    void errorsDoNotBlockLaterFetches() throws Exception {
        keysDocument = documentOf(1000);
        AtomicReference<Instant> now = new AtomicReference<>(START);
        AtomicInteger calls = new AtomicInteger();
        TeamsSigningKeys broken = new TeamsSigningKeys(uri -> {
            if (calls.get() == 2) {
                throw new NoClassDefFoundError("during the fetch");
            }
            return document(uri);
        }, mapper, clock(now), task -> {
            if (calls.incrementAndGet() == 1) {
                throw new OutOfMemoryError("no thread");
            }
            task.run();
        });
        assertThrows(OutOfMemoryError.class, () -> broken.find(KID));
        now.set(START.plusSeconds(60));
        assertThrows(NoClassDefFoundError.class, () -> broken.find(KID));
        now.set(START.plusSeconds(120));
        assertNotNull(broken.find(KID));
    }

    @Test
    @DisplayName("the retry interval counts from the end of a failed fetch")
    void intervalCountsFromTheEnd() throws Exception {
        AtomicReference<Instant> now = new AtomicReference<>(START);
        AtomicInteger attempts = new AtomicInteger();
        TeamsSigningKeys slow = new TeamsSigningKeys(uri -> {
            attempts.incrementAndGet();
            now.set(now.get().plusSeconds(90));
            throw new IOException("timed out");
        }, mapper, clock(now), Runnable::run);
        assertThrows(KeysUnavailableException.class, () -> slow.find(KID));
        now.set(START.plusSeconds(90 + 59));
        assertThrows(KeysUnavailableException.class, () -> slow.find(KID));
        assertEquals(1, attempts.get());
        now.set(START.plusSeconds(90 + 60));
        assertThrows(KeysUnavailableException.class, () -> slow.find(KID));
        assertEquals(2, attempts.get());
    }

    @Test
    @DisplayName("keys are renewed from 12 hours on; a failed renewal is repeated after an hour, not before")
    void backgroundRefreshAndItsRetry() throws Exception {
        keysDocument = documentOf(1000);
        AtomicReference<Instant> now = new AtomicReference<>(START);
        AtomicBoolean down = new AtomicBoolean();
        AtomicInteger attempts = new AtomicInteger();
        TeamsSigningKeys renewing = counting(now, down, attempts);
        assertAttempts(1, renewing, attempts);
        now.set(START.plus(Duration.ofHours(12)));
        assertAttempts(1, renewing, attempts);

        down.set(true);
        now.set(START.plus(Duration.ofHours(13)));
        assertAttempts(2, renewing, attempts);
        now.set(START.plus(Duration.ofHours(13)).plusSeconds(3599));
        assertAttempts(2, renewing, attempts);
        now.set(START.plus(Duration.ofHours(14)));
        assertAttempts(3, renewing, attempts);
        // Past 24 hours the held keys stay in use and the hourly limit still holds.
        now.set(START.plus(Duration.ofHours(25)));
        assertAttempts(4, renewing, attempts);
        now.set(START.plus(Duration.ofHours(25)).plusSeconds(3599));
        assertAttempts(4, renewing, attempts);

        down.set(false);
        now.set(START.plus(Duration.ofHours(26)));
        assertAttempts(5, renewing, attempts);
        // Renewed: the next one is due 12 hours later.
        now.set(START.plus(Duration.ofHours(38)));
        assertAttempts(5, renewing, attempts);
        now.set(START.plus(Duration.ofHours(39)));
        assertAttempts(6, renewing, attempts);
    }

    private static void assertAttempts(int expected, TeamsSigningKeys keys, AtomicInteger attempts) throws Exception {
        assertNotNull(keys.find(KID));
        assertNotNull(keys.find(KID));
        assertEquals(expected, attempts.get());
    }

    @Test
    @DisplayName("an unknown key refetches at most every five minutes, every minute while the last fetch failed")
    void unknownKeyRefetchIsLimited() throws Exception {
        keysDocument = documentOf(1000);
        AtomicReference<Instant> now = new AtomicReference<>(START);
        AtomicBoolean down = new AtomicBoolean(true);
        AtomicInteger attempts = new AtomicInteger();
        TeamsSigningKeys limited = counting(now, down, attempts);
        assertThrows(KeysUnavailableException.class, () -> limited.find(KID));
        down.set(false);
        now.set(START.plusSeconds(59));
        assertThrows(KeysUnavailableException.class, () -> limited.find(KID));
        assertEquals(1, attempts.get());
        now.set(START.plusSeconds(60));
        assertNotNull(limited.find(KID));
        assertEquals(2, attempts.get());

        // The last fetch succeeded: a key it does not name is unknown, for five
        // minutes.
        now.set(START.plusSeconds(60 + 299));
        assertNull(limited.find("unknown"));
        assertEquals(2, attempts.get());
        down.set(true);
        now.set(START.plusSeconds(60 + 300));
        assertThrows(KeysUnavailableException.class, () -> limited.find("unknown"));
        assertThrows(KeysUnavailableException.class, () -> limited.find("another"));
        assertEquals(3, attempts.get());

        // It failed, with keys held: retried after a minute.
        down.set(false);
        now.set(START.plusSeconds(360 + 59));
        assertThrows(KeysUnavailableException.class, () -> limited.find("unknown"));
        assertEquals(3, attempts.get());
        now.set(START.plusSeconds(360 + 60));
        assertNull(limited.find("unknown"));
        assertEquals(4, attempts.get());
    }

    /** Keys whose server can be made to hang; fetches run on virtual threads. */
    private final class HangingServer {
        private final AtomicReference<Instant> now = new AtomicReference<>(START);
        private final AtomicBoolean hanging = new AtomicBoolean();
        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final TeamsSigningKeys keys;

        HangingServer() throws Exception {
            keysDocument = documentOf(1000);
            keys = new TeamsSigningKeys(uri -> {
                if (hanging.get()) {
                    started.countDown();
                    release.await();
                }
                return document(uri);
            }, mapper, clock(now), Thread::startVirtualThread);
        }

        void hang() {
            hanging.set(true);
        }
    }

    private static long millis(Executable action) throws Exception {
        long start = System.nanoTime();
        assertDoesNotThrow(action);
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private static boolean waitUntil(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                return false;
            }
            Thread.sleep(5);
        }
        return true;
    }

    /** Counts fetch attempts and runs background refreshes on the caller. */
    private TeamsSigningKeys counting(AtomicReference<Instant> now, AtomicBoolean down, AtomicInteger attempts) {
        return new TeamsSigningKeys(uri -> {
            if (uri.toString().equals(TeamsSigningKeys.OPENID_CONFIGURATION)) {
                attempts.incrementAndGet();
            }
            if (down.get()) {
                throw new IOException("down");
            }
            return document(uri);
        }, mapper, clock(now), Runnable::run);
    }

    private static Clock clock(AtomicReference<Instant> now) {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenAnswer(invocation -> now.get());
        return clock;
    }

    private String document(URI uri) {
        return uri.toString().equals(TeamsSigningKeys.OPENID_CONFIGURATION)
                ? "{\"jwks_uri\":\"https://login.botframework.com/v1/.well-known/keys\"}"
                : keysDocument;
    }

    /**
     * As many keys as Microsoft publishes, the last one with id {@link #KID}, their
     * certificate chains padded so the document has at least {@code size} bytes.
     */
    private String documentOf(int size) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        RSAPublicKey key = (RSAPublicKey) generator.generateKeyPair().getPublic();
        List<Map<String, Object>> published = new ArrayList<>();
        for (int i = PUBLISHED_KEYS; i >= 1; i--) {
            published.add(Map.of(
                    "kty", "RSA", "use", "sig", "kid", "key-" + i,
                    "n", unsigned(key.getModulus()), "e", unsigned(key.getPublicExponent()),
                    "x5c", List.of("A".repeat(size / PUBLISHED_KEYS + 1)),
                    "endorsements", List.of("msteams")));
        }
        return mapper.writeValueAsString(Map.of("keys", published));
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        int start = bytes.length > 1 && bytes[0] == 0 ? 1 : 0;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(Arrays.copyOfRange(bytes, start, bytes.length));
    }
}
