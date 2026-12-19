/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.org.OrgPropagation;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The threads page renders run on: a fixed, small number of platform daemon
 * threads behind a short queue, so that a render that hangs holds one of them
 * and never the caller.
 *
 * <p>
 * Rendering executes a page's content, which the document's author wrote. A
 * render is therefore never trusted to end:
 * <ul>
 * <li>a render gets its timeout from the moment a thread takes it. One that
 * waits in the queue for a whole timeout is withdrawn and reported
 * {@link Busy}, not timed out — it never ran, so nothing about the document is
 * learnt from it. The caller therefore waits at most twice the timeout;</li>
 * <li>on timeout the work is <b>abandoned</b>: the caller returns at once, the
 * task's cancel flag is set and its thread interrupted. The renderer checks the
 * flag every few operators and stops; a render stuck inside a single operator
 * keeps its thread until it ends, and with every thread held new renders are
 * refused ({@link Busy}) rather than queued behind it;</li>
 * <li>when the queue is full, a render is refused at once ({@link Busy}), never
 * waited for.</li>
 * </ul>
 * Errors a render throws — a {@code StackOverflowError} from a deeply nested
 * page among them — come back as {@link Failed}; they never reach the caller's
 * thread as a throw.
 */
public final class RenderExecutor {

    /** Threads of the shared executor. */
    static final int SHARED_THREADS = 2;

    /** Renders waiting for a thread of the shared executor, at most. */
    static final int SHARED_QUEUE = 4;

    private static final RenderExecutor SHARED = new RenderExecutor(SHARED_THREADS, SHARED_QUEUE);

    private static final int QUEUED = 0;
    private static final int RUNNING = 1;
    private static final int WITHDRAWN = 2;

    private final ThreadPoolExecutor executor;

    /**
     * @param threads
     *            renders that run at once
     * @param queue
     *            renders that may wait for a thread; more are refused
     */
    RenderExecutor(int threads, int queue) {
        if (threads < 1 || queue < 1) {
            throw new IllegalArgumentException("threads and queue must be positive");
        }
        AtomicInteger number = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(queue),
                runnable -> {
                    Thread thread = new Thread(runnable, "eddi-pdf-render-" + number.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    /** The executor every page render of this process runs on. */
    public static RenderExecutor shared() {
        return SHARED;
    }

    /** What became of one render. */
    public sealed interface Outcome<T> permits Done, TimedOut, Busy, Failed {
    }

    /** The render ended in time with {@code value}. */
    public record Done<T>(T value) implements Outcome<T> {
    }

    /** The render did not end in time and was abandoned. */
    public record TimedOut<T>() implements Outcome<T> {
    }

    /** Every thread is taken and the queue is full: nothing was run. */
    public record Busy<T>() implements Outcome<T> {
    }

    /** The render threw. */
    public record Failed<T>(Throwable cause) implements Outcome<T> {
    }

    /**
     * Runs {@code work} on a render thread and waits for it, at most
     * {@code timeout}.
     *
     * @param work
     *            the render; it is handed a flag that turns true once it has been
     *            abandoned, and must check it often
     */
    public <T> Outcome<T> run(Function<BooleanSupplier, T> work, Duration timeout) {
        Objects.requireNonNull(work, "work");
        Objects.requireNonNull(timeout, "timeout");
        long budget = Math.max(0, timeout.toNanos());
        // QUEUED → RUNNING when a thread takes the task, QUEUED → WITHDRAWN when the
        // caller gives up first: a task that never started is never run, and never
        // reported as a timeout.
        AtomicInteger state = new AtomicInteger(QUEUED);
        AtomicLong startedAt = new AtomicLong();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicBoolean late = new AtomicBoolean();
        BooleanSupplier stop = () -> cancelled.get() || System.nanoTime() - startedAt.get() > budget;
        Future<T> future;
        try {
            // The caller's org binding rides along: the render itself is pure CPU on
            // bytes, but a hook it calls must never run unscoped on a pooled thread.
            future = executor.submit(OrgPropagation.wrap((Callable<T>) () -> {
                startedAt.set(System.nanoTime());
                if (!state.compareAndSet(QUEUED, RUNNING)) {
                    return null; // withdrawn while it waited
                }
                T value = work.apply(stop);
                if (stop.getAsBoolean()) {
                    late.set(true); // it ended because it was stopped, or after its time
                }
                return value;
            }));
        } catch (RejectedExecutionException e) {
            return new Busy<>();
        }
        try {
            T value;
            try {
                value = future.get(budget, TimeUnit.NANOSECONDS);
            } catch (TimeoutException waited) {
                if (state.compareAndSet(QUEUED, WITHDRAWN)) {
                    future.cancel(false);
                    return new Busy<>(); // every thread was busy for the whole timeout
                }
                // Running: it gets its whole timeout from the moment it started.
                long left = startedAt.get() + budget - System.nanoTime();
                value = future.get(Math.max(0, left), TimeUnit.NANOSECONDS);
            }
            return late.get() ? new TimedOut<>() : new Done<>(value);
        } catch (TimeoutException e) {
            abandon(cancelled, future);
            return new TimedOut<>();
        } catch (InterruptedException e) {
            abandon(cancelled, future);
            Thread.currentThread().interrupt();
            return new Failed<>(e);
        } catch (ExecutionException e) {
            if (late.get() || cancelled.get() || System.nanoTime() - startedAt.get() > budget) {
                return new TimedOut<>(); // it threw because it was stopped
            }
            return new Failed<>(e.getCause() != null ? e.getCause() : e);
        }
    }

    private static void abandon(AtomicBoolean cancelled, Future<?> future) {
        cancelled.set(true);
        future.cancel(true);
    }

    /** Renders waiting for a thread now, for tests. */
    int queued() {
        return executor.getQueue().size();
    }

    /** Renders running now, for tests. */
    int active() {
        return executor.getActiveCount();
    }
}
