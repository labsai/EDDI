/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.discord;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordCircuitBreakerTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-13T10:00:00Z"));
    private final Clock clock = new Clock() {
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
            return now.get();
        }
    };
    private final DiscordCircuitBreaker breaker = new DiscordCircuitBreaker(clock, new DiscordMetrics(new SimpleMeterRegistry()));

    private void open() {
        for (int i = 0; i < DiscordCircuitBreaker.FAILURE_THRESHOLD; i++) {
            breaker.record("k", 401);
        }
    }

    @Test
    void onlyOneCallProbesAfterTheCooldown() {
        open();
        assertFalse(breaker.admit("k"));
        now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
        assertTrue(breaker.admit("k"), "the first call after the cooldown is the probe");
        assertFalse(breaker.admit("k"), "no second probe while the first is out");
        assertFalse(breaker.admit("k"));
    }

    @Test
    void aProbeThatNeverAnswersIsRenewedAfterItsLease() {
        open();
        now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
        assertTrue(breaker.admit("k"));
        now.set(now.get().plus(DiscordCircuitBreaker.PROBE_LEASE).plusSeconds(1));
        assertTrue(breaker.admit("k"));
    }

    @Test
    void aSuccessfulProbeClosesTheCircuitAndAFailedOneReopensIt() {
        open();
        now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
        assertTrue(breaker.admit("k"));
        breaker.record("k", 403);
        assertFalse(breaker.admit("k"));
        now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
        assertTrue(breaker.admit("k"));
        breaker.record("k", 200);
        assertTrue(breaker.admit("k"));
        assertTrue(breaker.admit("k"));
    }

    @Test
    void allowsStaysReadOnly() {
        open();
        now.set(now.get().plus(DiscordCircuitBreaker.OPEN_FOR).plusSeconds(1));
        assertTrue(breaker.allows("k"));
        assertTrue(breaker.allows("k"));
        assertTrue(breaker.admit("k"));
    }
}
