/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.changes;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ChangeContextCodec: the signed loopback header")
class ChangeContextCodecTest {

    private static final Instant NOW = Instant.parse("2026-12-06T10:00:00Z");
    private static final byte[] KEY = new byte[32];
    private static final byte[] OTHER_KEY = new byte[32];

    static {
        Arrays.fill(KEY, (byte) 7);
        Arrays.fill(OTHER_KEY, (byte) 9);
    }

    private static final ChangeContext MCP = new ChangeContext("alice", ChangeOrigin.MCP, "manager", "update_resource", "fix the prompt",
            "cs-1", 3, Boolean.TRUE);

    private static ChangeContextCodec codec(byte[] key, Instant at) {
        return new ChangeContextCodec(key, Clock.fixed(at, ZoneOffset.UTC));
    }

    @Test
    void aSignedContextRoundTripsWithoutTheRequestOnlyCompatibleFlag() {
        String header = codec(KEY, NOW).encode(MCP);

        Optional<ChangeContext> decoded = codec(KEY, NOW.plusSeconds(1)).decode(header);

        assertEquals(Optional.of(new ChangeContext("alice", ChangeOrigin.MCP, "manager", "update_resource", "fix the prompt", "cs-1", 3, null)),
                decoded, "compatible belongs to the inner request, so it is not carried");
    }

    @Test
    void theAdmissionTimeCrossesTheLoopbackUnchangedNotAsTheIssueTime() {
        Instant admitted = NOW.minusSeconds(90).plusMillis(123);
        String header = codec(KEY, NOW).encode(MCP.withAdmittedAt(admitted));

        Optional<ChangeContext> decoded = codec(KEY, NOW.plusSeconds(1)).decode(header);

        assertEquals(admitted, decoded.orElseThrow().admittedAt(), "the outer request's admission, not when the header was signed");
        assertNull(codec(KEY, NOW.plusSeconds(1)).decode(codec(KEY, NOW).encode(MCP)).orElseThrow().admittedAt(),
                "an unknown admission stays unknown");
    }

    @Test
    void aHeaderIsAcceptedOnceAndRefusedWhenReplayed() {
        ChangeContextCodec codec = codec(KEY, NOW);
        String header = codec.encode(MCP);

        assertTrue(codec.decode(header).isPresent());
        assertTrue(codec.decode(header).isEmpty(), "a captured header cannot be used again");
        assertTrue(codec.decode(codec.encode(MCP)).isPresent(), "every encode is a fresh header");
    }

    @Test
    void twoConcurrentRedemptionsOfOneHeaderAcceptExactlyOne() throws Exception {
        ChangeContextCodec codec = codec(KEY, NOW);
        for (int round = 0; round < 50; round++) {
            String header = codec.encode(MCP);
            CyclicBarrier start = new CyclicBarrier(2);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<Optional<ChangeContext>> a = pool.submit(() -> {
                    start.await();
                    return codec.decode(header);
                });
                Future<Optional<ChangeContext>> b = pool.submit(() -> {
                    start.await();
                    return codec.decode(header);
                });
                int accepted = (a.get(5, TimeUnit.SECONDS).isPresent() ? 1 : 0) + (b.get(5, TimeUnit.SECONDS).isPresent() ? 1 : 0);
                assertEquals(1, accepted, "round " + round);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    /**
     * A replay that stalls between reading the clock and redeeming its id must not
     * be let through because another request swept the id out meanwhile.
     */
    @Test
    void aSweepCannotReopenAConsumedHeaderToAStalledReplay() throws Exception {
        CountDownLatch replayReadTheClock = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicLong mainNow = new AtomicLong(NOW.toEpochMilli());
        Thread[] replayThread = new Thread[1];
        Clock clock = new Clock() {
            @Override
            public long millis() {
                if (Thread.currentThread() == replayThread[0]) {
                    long now = NOW.toEpochMilli();
                    replayReadTheClock.countDown();
                    try {
                        release.await(500, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return now;
                }
                return mainNow.get();
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis());
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        ChangeContextCodec codec = new ChangeContextCodec(KEY, clock);
        String consumed = codec.encode(MCP);
        assertTrue(codec.decode(consumed).isPresent());
        // Enough ids that a size-triggered sweep would run too.
        for (int i = 0; i <= 10_000; i++) {
            codec.decode(codec.encode(MCP));
        }

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<Optional<ChangeContext>> replay = pool.submit(() -> {
                replayThread[0] = Thread.currentThread();
                return codec.decode(consumed);
            });
            assertTrue(replayReadTheClock.await(5, TimeUnit.SECONDS));
            // Past the consumed header's lifetime: this decode sweeps expired ids.
            mainNow.set(NOW.plus(ChangeContextCodec.MAX_AGE).plusSeconds(60).toEpochMilli());
            assertTrue(codec.decode(codec.encode(MCP)).isPresent());
            release.countDown();

            assertTrue(replay.get(5, TimeUnit.SECONDS).isEmpty(), "a consumed header stays refused");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void expiredIdsAreSweptAndUnexpiredOnesKept() {
        AtomicLong now = new AtomicLong(NOW.toEpochMilli());
        Clock clock = new Clock() {
            @Override
            public long millis() {
                return now.get();
            }

            @Override
            public Instant instant() {
                return Instant.ofEpochMilli(millis());
            }

            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }
        };
        ChangeContextCodec codec = new ChangeContextCodec(KEY, clock);
        for (int i = 0; i < 3; i++) {
            assertTrue(codec.decode(codec.encode(MCP)).isPresent());
        }
        now.addAndGet(Duration.ofMinutes(4).toMillis());
        String young = codec.encode(MCP);
        assertTrue(codec.decode(young).isPresent());
        assertEquals(4, codec.rememberedIds(), "no sweep before a window has passed");

        now.addAndGet(Duration.ofMinutes(2).toMillis());
        assertTrue(codec.decode(codec.encode(MCP)).isPresent());

        assertEquals(2, codec.rememberedIds(), "the three expired ids are gone, the young one and the new one stay");
        assertFalse(codec.decode(young).isPresent(), "an unexpired id is never swept");
    }

    @Test
    void aContextSignedUnderAnotherKeyIsIgnored() {
        String header = codec(OTHER_KEY, NOW).encode(MCP);

        assertTrue(codec(KEY, NOW).decode(header).isEmpty());
    }

    @Test
    void aForgedPayloadWithTheOriginalSignatureIsIgnored() {
        String header = codec(KEY, NOW).encode(MCP);
        String[] parts = header.split("[.]");
        String forged = new String(Base64.getUrlDecoder().decode(parts[1]), StandardCharsets.UTF_8).replace("\"MCP\"", "\"IMPORT\"");
        String tampered = parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(forged.getBytes(StandardCharsets.UTF_8)) + "."
                + parts[2];

        assertTrue(codec(KEY, NOW).decode(tampered).isEmpty());
    }

    @Test
    void aClientWrittenHeaderWithoutSignatureIsIgnored() {
        String unsigned = "v1." + Base64.getUrlEncoder().withoutPadding()
                .encodeToString(("{\"iat\":" + NOW.toEpochMilli() + ",\"actor\":\"x\",\"origin\":\"IMPORT\"}").getBytes(StandardCharsets.UTF_8))
                + ".AAAA";

        assertTrue(codec(KEY, NOW).decode(unsigned).isEmpty());
    }

    @Test
    void anExpiredOrFutureContextIsIgnored() {
        String header = codec(KEY, NOW).encode(MCP);

        assertTrue(codec(KEY, NOW.plus(ChangeContextCodec.MAX_AGE).plus(Duration.ofSeconds(1))).decode(header).isEmpty(), "expired");
        assertTrue(codec(KEY, NOW.minus(Duration.ofMinutes(1))).decode(header).isEmpty(), "issued in the future");
        assertTrue(codec(KEY, NOW.plus(ChangeContextCodec.MAX_AGE).minusSeconds(1)).decode(header).isPresent(), "within the window");
    }

    @Test
    void malformedHeadersAreIgnored() {
        ChangeContextCodec codec = codec(KEY, NOW);
        for (String header : new String[]{null, "", "v1", "v1.a", "v2.a.b", "v1.!!!.???", "v1.a.b.c", "x".repeat(20_000)}) {
            assertTrue(codec.decode(header).isEmpty(), String.valueOf(header).length() > 40 ? "long header" : String.valueOf(header));
        }
    }

    @Test
    void twoCodecsWithFreshKeysDoNotTrustEachOther() {
        String header = new ChangeContextCodec().encode(MCP);

        assertTrue(new ChangeContextCodec().decode(header).isEmpty(), "every process generates its own key");
    }
}
