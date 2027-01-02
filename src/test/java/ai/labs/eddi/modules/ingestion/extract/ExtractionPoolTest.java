/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Where files are parsed: on a few platform threads, so that files written to
 * be slow take those and nothing chat runs on.
 */
@DisplayName("ExtractionPool")
@Timeout(60)
class ExtractionPoolTest {

    private static final Duration LONG = Duration.ofSeconds(30);

    private final ExtractionPool pool = new ExtractionPool(2, Duration.ofMillis(100));
    private final ExecutorService virtual = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean release = new AtomicBoolean();

    @AfterEach
    void tearDown() {
        release.set(true);
        virtual.shutdownNow();
    }

    /** Computes without ever blocking, as a parser does, until told to stop. */
    private String spin() {
        while (!release.get() && !Thread.currentThread().isInterrupted()) {
            Thread.onSpinWait();
        }
        return "spun";
    }

    private static void await(AtomicBoolean done) throws InterruptedException {
        for (int i = 0; i < 400 && !done.get(); i++) {
            Thread.sleep(25);
        }
    }

    @Test
    @DisplayName("more slow files than processors leave the virtual threads chat runs on free")
    void slowFilesDoNotPinTheCarriers() throws Exception {
        int slow = Runtime.getRuntime().availableProcessors() + 1;
        List<Future<String>> runs = new ArrayList<>();
        for (int i = 0; i < slow; i++) {
            runs.add(virtual.submit(() -> pool.run(this::spin, LONG, LONG, () -> true)));
        }
        while (pool.active() < 2 || pool.queued() < slow - 2) {
            Thread.sleep(10);
        }

        // The chat path's executor: virtual threads over the same carriers.
        assertEquals("answered", virtual.submit(() -> "answered").get(5, TimeUnit.SECONDS));
        assertEquals(2, pool.active(), "no more than the pool runs at once");

        release.set(true);
        for (Future<String> run : runs) {
            assertEquals("spun", run.get(20, TimeUnit.SECONDS));
        }
    }

    @Test
    @DisplayName("as many threads as half the processors and half the heap allow, one to four")
    void size() {
        long gb = 1024L * 1024 * 1024;
        assertEquals(1, ExtractionPool.threads(1, 8 * gb));
        assertEquals(2, ExtractionPool.threads(4, 8 * gb));
        assertEquals(4, ExtractionPool.threads(64, 8 * gb));
        assertEquals(3, ExtractionPool.threads(64, 2304L * 1024 * 1024), "the default heap");
        assertEquals(1, ExtractionPool.threads(64, gb));
    }

    @Test
    @DisplayName("work runs on a platform daemon thread and its result or refusal comes back")
    void resultsComeBack() {
        AtomicReference<Thread> worker = new AtomicReference<>();
        assertEquals("text", pool.run(() -> {
            worker.set(Thread.currentThread());
            return "text";
        }, LONG, LONG, () -> true));
        assertFalse(worker.get().isVirtual());
        assertTrue(worker.get().isDaemon());

        var refusal = new UnreadableDocumentException("damaged");
        assertSame(refusal, assertThrows(UnreadableDocumentException.class, () -> pool.run(() -> {
            throw refusal;
        }, LONG, LONG, () -> true)));
        assertTrue(assertThrows(UnreadableDocumentException.class, () -> pool.run(() -> {
            throw new StackOverflowError();
        }, LONG, LONG, () -> true)).getMessage().contains("nested too deeply"));
    }

    @Test
    @DisplayName("work that ignores its limit is interrupted and the caller told it took too long")
    void overdueWorkIsInterrupted() throws Exception {
        AtomicBoolean ended = new AtomicBoolean();
        var error = assertThrows(UnreadableDocumentException.class, () -> pool.run(() -> {
            String result = spin();
            ended.set(true);
            return result;
        }, Duration.ofMillis(50), LONG, () -> true));

        assertTrue(error.getMessage().contains("took too long"), error.getMessage());
        await(ended);
        assertTrue(ended.get(), "its thread is free again");
    }

    @Test
    @DisplayName("work nobody wants any more is interrupted, without a verdict about the file")
    void unwantedWorkIsInterrupted() throws Exception {
        AtomicBoolean ended = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        assertThrows(ExtractionBusyException.class, () -> pool.run(() -> {
            started.countDown();
            String result = spin();
            ended.set(true);
            return result;
        }, LONG, LONG, () -> started.getCount() > 0));

        await(ended);
        assertTrue(ended.get());
    }

    @Test
    @DisplayName("an interrupted caller takes its work with it")
    void interruptedCaller() throws Exception {
        AtomicBoolean ended = new AtomicBoolean();
        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread caller = Thread.ofVirtual().start(() -> {
            try {
                pool.run(() -> {
                    started.countDown();
                    String result = spin();
                    ended.set(true);
                    return result;
                }, LONG, LONG, () -> true);
            } catch (RuntimeException e) {
                thrown.set(e);
            }
        });
        started.await();
        caller.interrupt();
        caller.join();

        assertEquals(ExtractionBusyException.class, thrown.get().getClass());
        await(ended);
        assertTrue(ended.get());
    }

    @Test
    @DisplayName("a caller that gets no thread in time is told so, and its work never runs")
    void noThreadInTime() {
        for (int i = 0; i < 2; i++) {
            virtual.submit(() -> pool.run(this::spin, LONG, LONG, () -> true));
        }
        while (pool.active() < 2) {
            Thread.onSpinWait();
        }
        AtomicBoolean ran = new AtomicBoolean();

        assertThrows(ExtractionBusyException.class, () -> pool.run(() -> {
            ran.set(true);
            return "";
        }, LONG, Duration.ofMillis(50), () -> true));

        assertFalse(ran.get());
        assertEquals(0, pool.queued());
    }
}
