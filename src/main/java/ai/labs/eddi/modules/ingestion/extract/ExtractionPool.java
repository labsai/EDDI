/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.org.OrgPropagation;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * The threads an uploaded or listed file is parsed on: a small, fixed number of
 * platform daemon threads, for every run and upload of this node together.
 *
 * <p>
 * An ingestion run lives on a virtual thread, and so does a chat turn. Parsing
 * is pure computation: it never blocks, so on a virtual thread it keeps the
 * carrier under it until it is done, and as many slow files as the machine has
 * processors stop every other virtual thread. Here they can take this pool and
 * nothing else; the run that waits is parked and costs no carrier. The same
 * number bounds the memory parsing takes, since a file is unpacked only once a
 * thread has it.
 *
 * <p>
 * The time a file may take starts when a thread takes it. The extractors keep
 * to it themselves ({@link ExtractionBudget}) and name the reason; work that
 * does not is interrupted and given up {@link #GRACE} later, so the caller
 * always gets an answer. Work nobody waits for any more is interrupted too.
 *
 * <p>
 * The queue has no bound of its own because every entry has a caller blocked on
 * it: one per run in flight, and the few uploads that are admitted at once.
 */
public final class ExtractionPool {

    /** Most threads, whatever the machine: each may hold a whole unpacked file. */
    static final int MAX_THREADS = 4;

    /**
     * The most one Office file, page, text or image holds while it is read;
     * docs/rag.md has the sum for each. {@link ExtractionBudget},
     * {@link BoundedHtml} and the image limits keep to it, and a PDF has limits of
     * its own of about that size.
     */
    static final long MAX_BYTES_PER_FILE = 320L * 1024 * 1024;

    /**
     * Half the processors, so that parsing leaves room for everything else, and no
     * more than hold half the heap between them.
     */
    static final int SHARED_THREADS = threads(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());

    static int threads(int processors, long heap) {
        return (int) Math.clamp(Math.min(processors / 2, heap / 2 / MAX_BYTES_PER_FILE), 1, MAX_THREADS);
    }

    /** What work gets on top of its limit to end by itself and say why. */
    static final Duration GRACE = Duration.ofSeconds(5);

    /** How often a waiting caller looks whether its result is still wanted. */
    private static final Duration POLL = Duration.ofMillis(250);

    private static final int QUEUED = 0;
    private static final int RUNNING = 1;
    private static final int WITHDRAWN = 2;

    private static final ExtractionPool SHARED = new ExtractionPool(SHARED_THREADS, GRACE);

    private final ThreadPoolExecutor executor;
    private final Duration grace;

    /** Marks the pool's own threads. */
    private static final class Worker extends Thread {
        private Worker(Runnable target, String name) {
            super(target, name);
            setDaemon(true);
        }
    }

    ExtractionPool(int threads, Duration grace) {
        AtomicInteger number = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                runnable -> new Worker(runnable, "eddi-extraction-" + number.incrementAndGet()));
        this.grace = grace;
    }

    /** The pool every extraction of this process runs on. */
    public static ExtractionPool shared() {
        return SHARED;
    }

    /**
     * Runs {@code work} on a thread of the pool and waits for it.
     *
     * @param limit
     *            how long the work may take once a thread has it
     * @param wait
     *            how long to wait for a thread
     * @param wanted
     *            asked on the calling thread while it waits; once false, the work
     *            is interrupted
     * @throws UnreadableDocumentException
     *             what the work threw, or that it did not end in time
     * @throws ExtractionBusyException
     *             when no thread came free in time, the result is not wanted any
     *             more, or the caller was interrupted
     */
    public <T> T run(Supplier<T> work, Duration limit, Duration wait, BooleanSupplier wanted) {
        Objects.requireNonNull(work, "work");
        if (Thread.currentThread() instanceof Worker) {
            // Already on a thread of the pool: waiting for another could be for ever.
            return work.get();
        }
        AtomicInteger state = new AtomicInteger(QUEUED);
        AtomicLong startedAt = new AtomicLong();
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        long submittedAt = System.nanoTime();
        Future<T> future = executor.submit(OrgPropagation.wrap((Callable<T>) () -> {
            startedAt.set(System.nanoTime());
            if (!state.compareAndSet(QUEUED, RUNNING)) {
                return null; // withdrawn while it waited
            }
            // The XML and image readers are looked up through it.
            Thread.currentThread().setContextClassLoader(loader);
            return work.get();
        }));
        long runNanos = limit.plus(grace).toNanos();
        try {
            while (true) {
                try {
                    return future.get(POLL.toNanos(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException stillGoing) {
                    if (!wanted.getAsBoolean()) {
                        giveUp(future, state);
                        throw new ExtractionBusyException("The file was not read to its end: its result is not wanted any more");
                    }
                    if (state.get() == RUNNING) {
                        if (System.nanoTime() - startedAt.get() > runNanos) {
                            giveUp(future, state);
                            throw new UnreadableDocumentException("This file took too long to read. Split it into smaller files and upload those.");
                        }
                    } else if (System.nanoTime() - submittedAt > wait.toNanos() && state.compareAndSet(QUEUED, WITHDRAWN)) {
                        giveUp(future, state);
                        throw new ExtractionBusyException("Every thread that reads files stayed busy for " + wait.toSeconds() + " s");
                    }
                }
            }
        } catch (InterruptedException e) {
            giveUp(future, state);
            Thread.currentThread().interrupt();
            throw new ExtractionBusyException("Interrupted while a file was read");
        } catch (ExecutionException e) {
            throw failure(e.getCause());
        }
    }

    private static RuntimeException failure(Throwable cause) {
        if (cause instanceof StackOverflowError) {
            return new UnreadableDocumentException("This file is nested too deeply to be read.", cause);
        }
        if (cause instanceof Error error) {
            throw error;
        }
        return cause instanceof RuntimeException runtime ? runtime : new IllegalStateException(cause);
    }

    /** Interrupts the work, or takes it out of the queue if it never started. */
    private void giveUp(Future<?> future, AtomicInteger state) {
        state.compareAndSet(QUEUED, WITHDRAWN);
        future.cancel(true);
        if (future instanceof Runnable queued) {
            executor.remove(queued);
        }
    }

    /** Extractions running now, for tests. */
    int active() {
        return executor.getActiveCount();
    }

    /** Extractions waiting for a thread, for tests. */
    int queued() {
        return executor.getQueue().size();
    }
}
