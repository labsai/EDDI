/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.cluster;

import ai.labs.eddi.engine.cluster.ClusterMessageSigner.Rejection;
import ai.labs.eddi.engine.cluster.ClusterMessageSigner.Verdict;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.nats.client.impl.Headers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The replay cache used to be bounded by entry count with eviction, and kept
 * every nonce for two hours whatever its window: once it held that many, a
 * nonce whose message was still fresh could be evicted, and a captured message
 * carrying it was accepted a second time.
 */
@DisplayName("ClusterMessageSigner — the nonce cache never forgets a replayable nonce")
class ClusterNonceCapacityTest {

    private static final String KEY = "fixturefixturefixturefixturefixture-nonce-key";
    private static final String SUBJECT = "eddi.rpc.admin-drain";
    private static final Duration WINDOW = Duration.ofSeconds(60);

    private final AtomicLong now = new AtomicLong(1_000_000_000L);
    /**
     * Milliseconds the clock moves on after every read by the test thread; 0 is a
     * frozen clock. Reads from Caffeine's maintenance threads never move it, so the
     * reads inside one verify call are the only ones that do.
     */
    private volatile long step;
    private final Thread testThread = Thread.currentThread();

    private ClusterMessageSigner signer(long maxNonces) {
        return new ClusterMessageSigner(
                ClusterSigningConfig.of(KEY, List.of(), true, WINDOW).withMaxRememberedNonces(maxNonces), new SimpleMeterRegistry())
                .withClock(() -> Thread.currentThread() == testThread ? now.getAndAdd(step) : now.get());
    }

    private static Signed sign(ClusterMessageSigner signer, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return new Signed(signer.sign(SUBJECT, bytes, new Headers(), 1), bytes);
    }

    private static Verdict verify(ClusterMessageSigner signer, Signed message) {
        return signer.verify("rpc", SUBJECT, message.headers(), message.body(), WINDOW, true);
    }

    private record Signed(Headers headers, byte[] body) {
    }

    @Test
    @DisplayName("a full cache refuses a new message instead of evicting a nonce that could still be replayed")
    void fullCacheFailsClosed() {
        ClusterMessageSigner signer = signer(3);
        Signed captured = sign(signer, "first");
        assertTrue(verify(signer, captured).accepted());
        assertTrue(verify(signer, sign(signer, "second")).accepted());
        assertTrue(verify(signer, sign(signer, "third")).accepted());

        Verdict overflow = verify(signer, sign(signer, "fourth"));

        assertFalse(overflow.accepted(), "a nonce that cannot be remembered must not be accepted");
        assertEquals(Rejection.NONCE_CAPACITY, overflow.rejection());
        assertEquals(Rejection.REPLAYED, verify(signer, captured).rejection(), "the captured message is still refused");
    }

    @Test
    @DisplayName("events cannot take the share of the capacity kept for RPCs")
    void eventsLeaveRoomForRpcs() {
        ClusterMessageSigner signer = signer(20); // 2 of 20 kept for RPCs
        for (int i = 0; i < 18; i++) {
            Signed event = sign(signer, "event-" + i);
            assertTrue(signer.verify("event", SUBJECT, event.headers(), event.body(), WINDOW, true).accepted(), "event " + i);
        }
        Signed overflow = sign(signer, "event-18");

        assertEquals(Rejection.NONCE_CAPACITY, signer.verify("event", SUBJECT, overflow.headers(), overflow.body(), WINDOW, true).rejection(),
                "events stop at the capacity less the RPC reserve");
        assertTrue(verify(signer, sign(signer, "drain")).accepted(), "an RPC still finds room");
        assertTrue(verify(signer, sign(signer, "stop")).accepted());
        assertEquals(Rejection.NONCE_CAPACITY, verify(signer, sign(signer, "third")).rejection(), "and RPCs stop at the full capacity");
    }

    @Test
    @DisplayName("a restarted node refuses a message signed before it started, although the message's own window is still open")
    void restartedNodeRefusesMessagesSignedBeforeItStarted() {
        Duration eventWindow = Duration.ofMinutes(61);
        ClusterMessageSigner previousRun = signer(10);
        Signed captured = sign(previousRun, "deployment.changed");
        assertTrue(previousRun.verify("event", SUBJECT, captured.headers(), captured.body(), eventWindow, true).accepted());

        now.addAndGet(Duration.ofMinutes(10).toMillis());
        ClusterMessageSigner restarted = signer(10); // its memory of nonces is empty

        Verdict replay = restarted.verify("event", SUBJECT, captured.headers(), captured.body(), eventWindow, true);
        assertEquals(Rejection.EXPIRED, replay.rejection(), "signed ten minutes before this run began");
        Signed fresh = sign(restarted, "deployment.changed again");
        assertTrue(restarted.verify("event", SUBJECT, fresh.headers(), fresh.body(), eventWindow, true).accepted());

        // A peer whose clock is a little behind still gets through.
        now.addAndGet(-WINDOW.toMillis() + 1);
        Signed skewed = sign(restarted, "from a peer behind by almost the RPC window");
        now.addAndGet(WINDOW.toMillis() - 1);
        assertTrue(restarted.verify("event", SUBJECT, skewed.headers(), skewed.body(), eventWindow, true).accepted());
    }

    @Test
    @DisplayName("a nonce is forgotten once its message has expired, which makes room again")
    void expiredNoncesFreeCapacity() {
        ClusterMessageSigner signer = signer(2);
        Signed old = sign(signer, "first");
        assertTrue(verify(signer, old).accepted());
        assertTrue(verify(signer, sign(signer, "second")).accepted());

        now.addAndGet(WINDOW.toMillis() + 1);

        assertTrue(verify(signer, sign(signer, "third")).accepted(), "expired nonces do not count against the capacity");
        assertEquals(Rejection.EXPIRED, verify(signer, old).rejection(), "the forgotten message is refused by its age");
    }

    @Test
    @DisplayName("a replay at the last millisecond of the window is still refused by its nonce")
    void nonceOutlivesTheWholeWindow() {
        ClusterMessageSigner signer = signer(10);
        Signed captured = sign(signer, "first");
        assertTrue(verify(signer, captured).accepted());

        now.addAndGet(WINDOW.toMillis());

        assertEquals(Rejection.REPLAYED, verify(signer, captured).rejection());
    }

    @Test
    @DisplayName("the nonce is kept to the end of the window even when the clock moves while it is recorded")
    void retentionIsNotShortenedByALaterClockRead() {
        ClusterMessageSigner signer = signer(10);
        long signedAt = now.get();
        Signed captured = sign(signer, "first");
        step = 1;
        assertTrue(verify(signer, captured).accepted());
        step = 0;

        now.set(signedAt + WINDOW.toMillis());

        assertEquals(Rejection.REPLAYED, verify(signer, captured).rejection(),
                "a replay at the last fresh millisecond must still meet its nonce");
    }

    @Test
    @DisplayName("a replay whose freshness ran out while its nonce was being recorded is refused as expired")
    void freshnessIsCheckedAgainAfterRecording() {
        ClusterMessageSigner signer = signer(10);
        long signedAt = now.get();
        Signed captured = sign(signer, "first");
        assertTrue(verify(signer, captured).accepted());

        // The first read (the freshness check) sees the last fresh millisecond; the
        // thread then stalls past it, so the remembered nonce has expired by the
        // time it is looked up.
        now.set(signedAt + WINDOW.toMillis());
        step = 2;
        Verdict replay = verify(signer, captured);

        assertFalse(replay.accepted(), "a stale replay must not be admitted");
        assertEquals(Rejection.EXPIRED, replay.rejection());
    }

    @Test
    @DisplayName("a forgotten nonce cannot be replayed after the clock steps back into its window")
    void backwardClockStepDoesNotReopenTheWindow() {
        ClusterMessageSigner signer = signer(10);
        long signedAt = now.get();
        Signed captured = sign(signer, "first");
        assertTrue(verify(signer, captured).accepted());

        // The message expires and its nonce is removed, not merely due.
        now.set(signedAt + WINDOW.toMillis() + 1);
        signer.forgetExpiredNonces();
        // Then the wall clock is corrected back, inside the captured message's window.
        now.set(signedAt + 1);

        Verdict replay = verify(signer, captured);

        // Refused by its age: the verifier's clock does not go back, so the message it
        // already saw expire is still expired, and its nonce is no longer needed.
        assertFalse(replay.accepted(), "a captured message must not be accepted twice");
        assertEquals(Rejection.EXPIRED, replay.rejection());
    }

    @Test
    @DisplayName("a step back of the wall clock does not change the time the signer stamps")
    void signingKeepsTheWallClock() {
        ClusterMessageSigner signer = signer(10);
        assertTrue(verify(signer, sign(signer, "first")).accepted());
        now.addAndGet(-5_000);

        Headers headers = sign(signer, "second").headers();

        assertTrue(headers.getFirst(ClusterMessageSigner.HEADER_SIGNATURE).contains(";t=" + now.get() + ";"),
                "peers judge this node's messages by its wall clock, not by the latest time it verified at");
    }

    @Test
    @DisplayName("unset, the capacity follows the event retention: never below 500,000, bounded above; a configured one is taken as it is")
    void capacityFollowsTheEventRetention() {
        ClusterSigningConfig config = ClusterSigningConfig.of(KEY, List.of(), true, WINDOW);
        assertEquals(500_000L, config.maxRememberedNonces(), "the default hour keeps the limit it had");
        assertEquals(500_000L, config.withEventsMaxAge(Duration.ofMinutes(5)).maxRememberedNonces(), "a short retention does not lower it");
        assertEquals(1_500_000L, config.withEventsMaxAge(Duration.ofHours(3)).maxRememberedNonces());
        assertEquals(ClusterSigningConfig.MAX_DERIVED_NONCES, config.withEventsMaxAge(Duration.ofDays(3650)).maxRememberedNonces());
        assertEquals(7L, config.withMaxRememberedNonces(7).maxRememberedNonces());
        assertEquals(5_000_000L, config.withMaxRememberedNonces(5_000_000L).maxRememberedNonces());
        assertEquals(1_500_000L, config.withEventsMaxAge(Duration.ofHours(3)).withMaxRememberedNonces(0).maxRememberedNonces());
    }

    @Test
    @DisplayName("the capacity defaults when it is not positive")
    void nonPositiveCapacityDefaults() {
        ClusterMessageSigner signer = signer(0);
        assertTrue(verify(signer, sign(signer, "first")).accepted());
        assertTrue(verify(signer, sign(signer, "second")).accepted());
    }
}
