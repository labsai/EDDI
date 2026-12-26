/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RenderExecutor: renders run on their own threads and are abandoned at their timeout")
class RenderExecutorTest {

    @Test
    @DisplayName("a finished render returns its value")
    void done() {
        var executor = new RenderExecutor(1, 1);
        var outcome = executor.run(stop -> "rendered", Duration.ofSeconds(5));
        assertEquals("rendered", assertInstanceOf(RenderExecutor.Done.class, outcome).value());
    }

    @Test
    @DisplayName("a render that ignores its flag and its interrupt is abandoned: the caller returns within twice the timeout")
    void uncooperativeRenderIsAbandoned() {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        Duration timeout = Duration.ofMillis(300);
        long started = System.nanoTime();
        var outcome = assertTimeoutPreemptively(Duration.ofSeconds(5), () -> executor.run(stop -> {
            // checks nothing and swallows interrupts: only abandonment frees the caller
            while (true) {
                try {
                    if (release.await(50, TimeUnit.MILLISECONDS)) {
                        return "late";
                    }
                } catch (InterruptedException ignored) {
                    // a render stuck in native code would not see it either
                }
            }
        }, timeout));
        long took = System.nanoTime() - started;
        release.countDown();
        assertInstanceOf(RenderExecutor.TimedOut.class, outcome);
        assertTrue(took < 2 * timeout.toNanos(), "returned after " + took / 1_000_000 + " ms");
    }

    @Test
    @DisplayName("on timeout the render's flag is set, so a cooperating render ends and frees its thread")
    void flagStopsCooperatingRender() throws Exception {
        var executor = new RenderExecutor(1, 1);
        AtomicBoolean sawStop = new AtomicBoolean();
        var outcome = executor.run(stop -> {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (System.nanoTime() < until) {
                if (stop.getAsBoolean()) {
                    sawStop.set(true);
                    return null;
                }
                Thread.onSpinWait();
            }
            return null;
        }, Duration.ofMillis(200));
        assertInstanceOf(RenderExecutor.TimedOut.class, outcome);
        awaitIdle(executor);
        assertTrue(sawStop.get());
    }

    @Test
    @DisplayName("with every thread taken and the queue full, a render is refused at once")
    void saturatedIsBusy() throws Exception {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch holding = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            holding.countDown();
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(10)));
        Thread queued = null;
        try {
            // the worker holds a render and one waits behind it, before anything is probed
            assertTrue(holding.await(5, TimeUnit.SECONDS), "the holder never started");
            queued = Thread.ofPlatform().start(() -> executor.run(stop -> null, Duration.ofSeconds(10)));
            long filled = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (executor.queued() < 1 && System.nanoTime() < filled) {
                Thread.sleep(5);
            }
            assertEquals(1, executor.queued());
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            RenderExecutor.Outcome<Object> outcome;
            do {
                long started = System.nanoTime();
                // longer than the refusal bound: a queue expiry cannot pass for a refusal
                outcome = executor.run(stop -> "ran", Duration.ofMillis(1500));
                if (outcome instanceof RenderExecutor.Busy) {
                    assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "refusal waited");
                    break;
                }
            } while (System.nanoTime() < until);
            assertInstanceOf(RenderExecutor.Busy.class, outcome);
        } finally {
            release.countDown();
            joinQuietly(holder);
            if (queued != null) {
                joinQuietly(queued);
            }
        }
    }

    @Test
    @DisplayName("a caller that can wait only briefly for a thread is told so then, not after a whole render timeout")
    void queueWaitIsItsOwnLimit() throws Exception {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch holding = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            holding.countDown();
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(30)));
        try {
            assertTrue(holding.await(5, TimeUnit.SECONDS), "the holder never started");
            long started = System.nanoTime();
            var outcome = executor.run((stop, waited) -> "ran", waited -> Duration.ofSeconds(8), Duration.ofMillis(200));
            assertInstanceOf(RenderExecutor.Busy.class, outcome);
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(4), "it waited for the render's own timeout");
        } finally {
            release.countDown();
            joinQuietly(holder);
        }
        awaitIdle(executor);
        // Once it has a thread, a render keeps its whole timeout, also past the queue
        // wait.
        var done = executor.run((stop, waited) -> {
            long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(2_500);
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(until - System.nanoTime()); // may return early
            }
            return "ran";
        }, waited -> Duration.ofSeconds(30), Duration.ofSeconds(2));
        assertInstanceOf(RenderExecutor.Done.class, done);
    }

    @Test
    @DisplayName("a render its caller gave up on leaves the queue at once: the next one can wait in its place")
    void withdrawnRenderFreesItsPlace() throws Exception {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch holding = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            holding.countDown();
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(30)));
        Thread next = null;
        try {
            assertTrue(holding.await(5, TimeUnit.SECONDS), "the holder never started");

            // Given up after its wait.
            assertInstanceOf(RenderExecutor.Busy.class,
                    executor.run((stop, waited) -> "ran", waited -> Duration.ofSeconds(8), Duration.ofMillis(50)));
            assertEquals(0, executor.queued(), "withdrawn");

            // Given up because its caller was interrupted.
            Thread.currentThread().interrupt();
            var interrupted = executor.run(stop -> "ran", Duration.ofSeconds(8));
            assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
            assertInstanceOf(RenderExecutor.Failed.class, interrupted);
            assertEquals(0, executor.queued(), "interrupted");

            AtomicReference<RenderExecutor.Outcome<String>> outcome = new AtomicReference<>();
            next = Thread.ofPlatform().start(() -> outcome.set(executor.run(stop -> "ran", Duration.ofSeconds(30))));
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (executor.queued() < 1 && System.nanoTime() < until) {
                Thread.sleep(5);
            }
            assertEquals(1, executor.queued(), "the next render waits");
            release.countDown();
            joinQuietly(next);
            assertInstanceOf(RenderExecutor.Done.class, outcome.get());
        } finally {
            release.countDown();
            joinQuietly(holder);
            if (next != null) {
                joinQuietly(next);
            }
        }
    }

    @Test
    @DisplayName("work gets what its wait left: it is told how long it waited, and stopped after the rest")
    void workGetsWhatTheWaitLeft() throws Exception {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch calling = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            holding.countDown();
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(30)));
        // Releases the holder only once the measured call has waited behind it.
        Thread caller = Thread.currentThread();
        Thread releaser = Thread.ofPlatform().unstarted(() -> {
            awaitQuietly(calling);
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (caller.getState() != Thread.State.TIMED_WAITING && System.nanoTime() < until) {
                Thread.onSpinWait();
            }
            long held = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            while (System.nanoTime() < held) {
                LockSupport.parkNanos(held - System.nanoTime()); // may return early
            }
            release.countDown();
        });
        Duration total = Duration.ofSeconds(2);
        RenderExecutor.Outcome<Object> outcome;
        long took;
        try {
            assertTrue(holding.await(5, TimeUnit.SECONDS), "the holder never started");
            releaser.start();
            long started = System.nanoTime();
            calling.countDown();
            outcome = executor.run((stop, waited) -> {
                while (!stop.getAsBoolean()) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
                }
                return null;
            }, total::minus, total);
            took = System.nanoTime() - started;
        } finally {
            release.countDown();
            joinQuietly(holder);
        }
        Duration waited = assertInstanceOf(RenderExecutor.TimedOut.class, outcome).waited();
        assertTrue(waited.toMillis() >= 300 && waited.compareTo(total) < 0, "waited " + waited);
        // Well under a whole timeout after the wait, with room for a loaded machine.
        assertTrue(took < total.plusMillis(900).toNanos(), "waiting and working together: " + took / 1_000_000 + " ms");
    }

    @Test
    @DisplayName("an error a render throws comes back as Failed, never as a throw")
    void errorIsFailed() {
        var executor = new RenderExecutor(1, 1);
        var outcome = executor.run(stop -> {
            throw new StackOverflowError();
        }, Duration.ofSeconds(5));
        assertInstanceOf(StackOverflowError.class, assertInstanceOf(RenderExecutor.Failed.class, outcome).cause());
    }

    @Test
    @DisplayName("a render that waits a whole timeout for a thread is withdrawn as Busy, never reported as timed out, and never runs")
    void queuedPastTimeoutIsBusy() throws Exception {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(10)));
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (executor.active() == 0 && System.nanoTime() < until) {
                Thread.sleep(10);
            }
            AtomicBoolean ran = new AtomicBoolean();
            var outcome = executor.run(stop -> {
                ran.set(true);
                return "ran";
            }, Duration.ofMillis(300));
            assertInstanceOf(RenderExecutor.Busy.class, outcome);
            release.countDown();
            joinQuietly(holder);
            Thread.sleep(200);
            assertFalse(ran.get(), "a withdrawn render must not run later");
        } finally {
            release.countDown();
            joinQuietly(holder);
        }
    }

    /** A caller has its answer before the thread is free for the next render. */
    private static void awaitIdle(RenderExecutor executor) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (executor.active() > 0 && System.nanoTime() < until) {
            Thread.sleep(5);
        }
        assertEquals(0, executor.active());
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinQuietly(Thread thread) {
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
