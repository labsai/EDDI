/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("RenderExecutor: renders run on their own threads and are abandoned at their timeout")
class RenderExecutorTest {

    /** Longer than any test runs: a limit that must not be the one that ends it. */
    private static final Duration NEVER_REACHED = Duration.ofHours(1);

    /**
     * Only a caller that waits for something it must not wait for takes this long.
     */
    private static final Duration HANGS = Duration.ofSeconds(60);

    /** Ends what a test left running, whether it passed or not. */
    private final CountDownLatch release = new CountDownLatch(1);

    @AfterEach
    void releaseThreads() {
        release.countDown();
    }

    @Test
    @DisplayName("a finished render returns its value")
    void done() {
        var executor = new RenderExecutor(1, 1);
        var outcome = executor.run(stop -> "rendered", NEVER_REACHED);
        assertEquals("rendered", assertInstanceOf(RenderExecutor.Done.class, outcome).value());
    }

    @Test
    @DisplayName("a render that ignores its flag and its interrupt is abandoned: the caller returns although it never ends")
    void uncooperativeRenderIsAbandoned() {
        CountDownLatch begun = new CountDownLatch(1);
        var executor = new RenderExecutor(handingOverOnce(begun));
        var outcome = assertTimeoutPreemptively(HANGS, () -> executor.run(stop -> {
            begun.countDown();
            // checks nothing and swallows interrupts: only abandonment frees the caller
            while (true) {
                try {
                    release.await();
                    return "late";
                } catch (InterruptedException ignored) {
                    // a render stuck in native code would not see it either
                }
            }
        }, Duration.ofMillis(300)));
        assertInstanceOf(RenderExecutor.TimedOut.class, outcome);
    }

    @Test
    @DisplayName("on timeout the render's flag is set, so a cooperating render ends and frees its thread")
    void flagStopsCooperatingRender() throws Exception {
        CountDownLatch begun = new CountDownLatch(1);
        var executor = new RenderExecutor(handingOverOnce(begun));
        AtomicBoolean sawStop = new AtomicBoolean();
        var outcome = executor.run(stop -> {
            begun.countDown();
            while (release.getCount() > 0) {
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
        hold(executor);
        Thread.ofPlatform().daemon().start(() -> executor.run(stop -> null, NEVER_REACHED));
        await(() -> executor.queued() == 1, "one waits behind the holder");
        // It would wait for an hour: only a refusal comes back.
        var outcome = assertTimeoutPreemptively(HANGS, () -> executor.run(stop -> "ran", NEVER_REACHED));
        assertInstanceOf(RenderExecutor.Busy.class, outcome);
    }

    @Test
    @DisplayName("a caller that can wait only briefly for a thread is told so then, not after a whole render timeout")
    void queueWaitIsItsOwnLimit() throws Exception {
        var executor = new RenderExecutor(1, 1);
        hold(executor);
        var outcome = assertTimeoutPreemptively(HANGS,
                () -> executor.run((stop, waited) -> "ran", waited -> NEVER_REACHED, Duration.ofMillis(50)));
        assertInstanceOf(RenderExecutor.Busy.class, outcome);
    }

    @Test
    @DisplayName("once it has a thread, a render keeps its whole timeout, also past the queue wait")
    void queueWaitDoesNotLimitTheWork() {
        CountDownLatch begun = new CountDownLatch(1);
        var executor = new RenderExecutor(handingOverOnce(begun));
        Thread caller = Thread.currentThread();
        var outcome = executor.run((stop, waited) -> {
            begun.countDown();
            // A queue wait of zero ends without waiting. So once the caller waits with a
            // limit, that limit is the render's own.
            while (caller.getState() != Thread.State.TIMED_WAITING && release.getCount() > 0) {
                Thread.onSpinWait();
            }
            return "ran";
        }, waited -> NEVER_REACHED, Duration.ZERO);
        assertEquals("ran", assertInstanceOf(RenderExecutor.Done.class, outcome).value());
    }

    @Test
    @DisplayName("a render its caller gave up on leaves the queue at once: the next one can wait in its place")
    void withdrawnRenderFreesItsPlace() throws Exception {
        var executor = new RenderExecutor(1, 1);
        hold(executor);

        // Given up after its wait.
        assertInstanceOf(RenderExecutor.Busy.class,
                executor.run((stop, waited) -> "ran", waited -> NEVER_REACHED, Duration.ofMillis(50)));
        assertEquals(0, executor.queued(), "withdrawn");

        // Given up because its caller was interrupted.
        Thread.currentThread().interrupt();
        var interrupted = executor.run(stop -> "ran", NEVER_REACHED);
        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertInstanceOf(RenderExecutor.Failed.class, interrupted);
        assertEquals(0, executor.queued(), "interrupted");

        AtomicReference<RenderExecutor.Outcome<String>> outcome = new AtomicReference<>();
        Thread.ofPlatform().daemon().start(() -> outcome.set(executor.run(stop -> "ran", NEVER_REACHED)));
        await(() -> executor.queued() == 1, "the next render waits");
        release.countDown();
        await(() -> outcome.get() != null, "the next render ends");
        assertInstanceOf(RenderExecutor.Done.class, outcome.get());
    }

    @Test
    @DisplayName("work gets what its wait left: it is told how long it waited, and stopped after the rest")
    void workGetsWhatTheWaitLeft() throws Exception {
        var executor = new RenderExecutor(1, 1);
        hold(executor);
        Duration held = Duration.ofMillis(300);
        Thread.ofPlatform().daemon().start(() -> {
            await(() -> executor.queued() == 1, "the measured render waits");
            long until = System.nanoTime() + held.toNanos();
            while (System.nanoTime() < until) {
                LockSupport.parkNanos(until - System.nanoTime()); // may return early
            }
            release.countDown();
        });
        AtomicReference<Duration> asked = new AtomicReference<>();
        AtomicReference<Duration> told = new AtomicReference<>();
        // It ends only when stopped, and only the rest is short enough to stop it.
        var outcome = assertTimeoutPreemptively(HANGS, () -> executor.run((stop, waited) -> {
            told.set(waited);
            while (!stop.getAsBoolean()) {
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
            return null;
        }, waited -> {
            asked.set(waited);
            return Duration.ofMillis(100);
        }, NEVER_REACHED));
        Duration waited = assertInstanceOf(RenderExecutor.TimedOut.class, outcome).waited();
        assertTrue(waited.compareTo(held) >= 0, "waited " + waited);
        assertEquals(waited, asked.get(), "the rest is worked out from the wait");
        assertEquals(waited, told.get(), "the work is told the same");
    }

    @Test
    @DisplayName("an error a render throws comes back as Failed, never as a throw")
    void errorIsFailed() {
        var executor = new RenderExecutor(1, 1);
        var outcome = executor.run(stop -> {
            throw new StackOverflowError();
        }, NEVER_REACHED);
        assertInstanceOf(StackOverflowError.class, assertInstanceOf(RenderExecutor.Failed.class, outcome).cause());
    }

    @Test
    @DisplayName("a render that waits a whole timeout for a thread is withdrawn as Busy, never reported as timed out, and never runs")
    void queuedPastTimeoutIsBusy() throws Exception {
        var executor = new RenderExecutor(1, 1);
        hold(executor);
        AtomicBoolean ran = new AtomicBoolean();
        var outcome = executor.run(stop -> {
            ran.set(true);
            return "ran";
        }, Duration.ofMillis(300));
        assertInstanceOf(RenderExecutor.Busy.class, outcome);
        release.countDown();
        // The one thread takes work in order: what comes after it has run by then.
        assertInstanceOf(RenderExecutor.Done.class, executor.run(stop -> "next", NEVER_REACHED));
        assertFalse(ran.get(), "a withdrawn render must not run later");
    }

    /** Takes the executor's one thread until {@link #release}. */
    private void hold(RenderExecutor executor) throws InterruptedException {
        CountDownLatch holding = new CountDownLatch(1);
        Thread.ofPlatform().daemon().start(() -> executor.run(stop -> {
            holding.countDown();
            awaitQuietly(release);
            return null;
        }, NEVER_REACHED));
        holding.await();
    }

    /**
     * One thread that hands work over only once the work has {@code begun}. The
     * queue wait then starts with the work running, however late the thread was: it
     * never ends as {@link RenderExecutor.Busy}.
     */
    private static ThreadPoolExecutor handingOverOnce(CountDownLatch begun) {
        return new ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(1), Thread.ofPlatform().daemon().factory()) {
            @Override
            public void execute(Runnable work) {
                super.execute(work);
                awaitQuietly(begun);
            }
        };
    }

    /** A caller has its answer before the thread is free for the next render. */
    private static void awaitIdle(RenderExecutor executor) {
        await(() -> executor.active() == 0, "the thread is free");
    }

    private static void await(BooleanSupplier reached, String what) {
        long until = System.nanoTime() + HANGS.toNanos();
        while (!reached.getAsBoolean()) {
            assertTrue(System.nanoTime() < until, "not reached: " + what);
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(2));
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
