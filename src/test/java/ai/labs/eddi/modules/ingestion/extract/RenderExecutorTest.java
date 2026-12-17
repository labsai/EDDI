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
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (executor.active() > 0 && System.nanoTime() < until) {
            Thread.sleep(10);
        }
        assertEquals(0, executor.active());
        assertTrue(sawStop.get());
    }

    @Test
    @DisplayName("with every thread taken and the queue full, a render is refused at once")
    void saturatedIsBusy() {
        var executor = new RenderExecutor(1, 1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofPlatform().start(() -> executor.run(stop -> {
            awaitQuietly(release);
            return null;
        }, Duration.ofSeconds(10)));
        Thread queued = Thread.ofPlatform().start(() -> executor.run(stop -> null, Duration.ofSeconds(10)));
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            RenderExecutor.Outcome<Object> outcome;
            do {
                long started = System.nanoTime();
                outcome = executor.run(stop -> "ran", Duration.ofMillis(200));
                if (outcome instanceof RenderExecutor.Busy) {
                    assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(1), "refusal waited");
                    break;
                }
            } while (System.nanoTime() < until);
            assertInstanceOf(RenderExecutor.Busy.class, outcome);
        } finally {
            release.countDown();
            joinQuietly(holder);
            joinQuietly(queued);
        }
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
