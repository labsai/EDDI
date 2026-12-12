/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.engine.org.OrgContext;
import ai.labs.eddi.engine.org.OrgId;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * {@link MaintenanceClaimLease} — when the holder of a maintenance claim may
 * still write under it (#1179). Driven by hand: the heartbeat's ticks and the
 * clock are the test's, so nothing waits.
 */
class MaintenanceClaimLeaseTest {

    private static final Instant T0 = Instant.parse("2026-12-08T10:00:00Z");
    private static final Duration LEASE = Duration.ofMinutes(25);

    /** A clock the test moves. */
    private static final class MovableClock extends Clock {

        private Instant now = T0;

        void advance(Duration by) {
            now = now.plus(by);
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

    /** A heartbeat whose ticks the test runs. */
    private static final class ManualHeartbeat implements MaintenanceClaimLease.Heartbeat {

        final List<Runnable> ticks = new ArrayList<>();
        Duration interval;

        @Override
        public AutoCloseable every(Duration interval, Runnable tick) {
            this.interval = interval;
            ticks.add(tick);
            return () -> ticks.remove(tick);
        }

        void tick() {
            List.copyOf(ticks).forEach(Runnable::run);
        }
    }

    private final MovableClock clock = new MovableClock();
    private final ManualHeartbeat heartbeat = new ManualHeartbeat();

    private MaintenanceClaimLease lease(Supplier<Optional<Instant>> renewal) {
        return new MaintenanceClaimLease("claim-1", T0, LEASE, renewal, heartbeat, clock, "source s of knowledge base k");
    }

    /** A renewal as the store gives it: one full lease from now. */
    private Optional<Instant> renewed() {
        return Optional.of(clock.instant().plus(LEASE));
    }

    @Test
    @DisplayName("is held from the claim until shortly before the deadline the claim was taken with")
    void heldUntilShortlyBeforeTheClaimedDeadline() {
        var lease = lease(this::renewed);

        assertTrue(lease.held());
        clock.advance(LEASE.minus(MaintenanceClaimLease.SAFETY_MARGIN).minusSeconds(1));
        assertTrue(lease.held());
        clock.advance(Duration.ofSeconds(1));
        assertFalse(lease.held(), "no renewal confirmed it past the margin");
        assertFalse(lease.isLost(), "not known to be reaped — only no longer counted on");
    }

    @Test
    @DisplayName("every tick moves the deadline it counts on a full lease ahead")
    void aTickExtendsTheLease() {
        var lease = lease(this::renewed);
        assertEquals(MaintenanceClaimLease.RENEW_EVERY, heartbeat.interval);

        for (int minute = 0; minute < 60; minute++) {
            clock.advance(MaintenanceClaimLease.RENEW_EVERY);
            heartbeat.tick();
        }

        assertTrue(lease.held(), "an hour in, twice the lease the claim was taken with");
    }

    @Test
    @DisplayName("a renewal the store cannot answer is not a loss: the lease runs on to the last confirmed deadline")
    void aFailedRenewalLeavesTheLeaseToRunOut() {
        var lease = lease(() -> {
            throw new IngestionStateStoreException("state store unwell", new IllegalStateException());
        });

        clock.advance(Duration.ofMinutes(10));
        heartbeat.tick();

        assertTrue(lease.held());
        assertFalse(lease.isLost());
        clock.advance(LEASE);
        assertFalse(lease.confirm(), "never confirmed again, and past its deadline");
    }

    @Test
    @DisplayName("a renewal that finds the claim gone ends the lease for good")
    void aClaimFoundGoneIsLostForGood() {
        AtomicInteger calls = new AtomicInteger();
        var answers = new ArrayList<Optional<Instant>>(List.of(Optional.empty()));
        var lease = lease(() -> {
            calls.incrementAndGet();
            return answers.isEmpty() ? renewed() : answers.removeFirst();
        });

        heartbeat.tick();

        assertTrue(lease.isLost());
        assertFalse(lease.held(), "well inside the deadline, and still not held");
        heartbeat.tick();
        assertFalse(lease.confirm(), "a later renewal does not revive it");
        assertEquals(1, calls.get(), "nothing more is asked of the store");
    }

    @Test
    @DisplayName("confirm renews right away, so a long call is followed by a fresh answer")
    void confirmRenewsNow() {
        AtomicInteger calls = new AtomicInteger();
        var lease = lease(() -> {
            calls.incrementAndGet();
            return renewed();
        });
        clock.advance(LEASE);
        assertFalse(lease.held(), "the delete outlasted the claim's own deadline");

        assertTrue(lease.confirm(), "but the claim is still held: renewed now");
        assertEquals(1, calls.get());
    }

    @Test
    @DisplayName("closing stops the heartbeat")
    void closeStopsTheHeartbeat() {
        var lease = lease(this::renewed);
        assertEquals(1, heartbeat.ticks.size());

        lease.close();

        assertTrue(heartbeat.ticks.isEmpty());
    }

    @Test
    @DisplayName("the scheduled heartbeat ticks are cancelled by closing the lease")
    void theScheduledHeartbeatIsCancelled() throws Exception {
        var executor = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        doReturn(future).when(executor).scheduleWithFixedDelay(any(Runnable.class), anyLong(), anyLong(), any(TimeUnit.class));

        var handle = MaintenanceClaimLease.scheduleOn(executor, Duration.ofHours(1), () -> {
        });
        verify(executor).scheduleWithFixedDelay(any(Runnable.class), eq(3_600_000L), eq(3_600_000L), eq(TimeUnit.MILLISECONDS));
        verify(future, never()).cancel(anyBoolean());

        handle.close();

        // Without it the heartbeat would keep renewing a claim nobody holds any more.
        verify(future).cancel(false);
    }

    @Test
    @DisplayName("a scheduled tick runs under the org that was bound when it was scheduled")
    void theScheduledTickCarriesTheOrg() throws Exception {
        var executor = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> future = mock(ScheduledFuture.class);
        var captured = ArgumentCaptor.forClass(Runnable.class);
        doReturn(future).when(executor).scheduleWithFixedDelay(captured.capture(), anyLong(), anyLong(), any(TimeUnit.class));
        var seen = new AtomicReference<Optional<OrgId>>();

        OrgContext.runAs(OrgId.DEFAULT,
                () -> MaintenanceClaimLease.scheduleOn(executor, Duration.ofMinutes(1), () -> seen.set(OrgContext.current())));
        Thread heartbeatThread = new Thread(captured.getValue());
        heartbeatThread.start();
        heartbeatThread.join();

        assertEquals(Optional.of(OrgId.DEFAULT), seen.get());
    }

    @Test
    @DisplayName("the process-wide scheduled heartbeat hands back a handle that closes without error")
    void theSharedHeartbeatHandleCloses() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        var handle = MaintenanceClaimLease.SCHEDULED.every(Duration.ofHours(1), calls::incrementAndGet);

        handle.close();

        assertEquals(0, calls.get(), "an hour's interval: nothing ran before it was cancelled");
    }
}
