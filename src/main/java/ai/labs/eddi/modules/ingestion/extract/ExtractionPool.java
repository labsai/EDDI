/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.extract;

import ai.labs.eddi.engine.org.OrgPropagation;
import org.jboss.logging.MDC;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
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
 * There are two: {@link #shared()} for knowledge bases and background work,
 * whose files may take minutes, and {@link #interactive()} for the PDFs of chat
 * turns and chat uploads, which would otherwise wait behind them. There one
 * user never has every thread, as long as there is more than one.
 *
 * <p>
 * The queue has no bound of its own because every entry has a caller blocked on
 * it: one per run in flight, and the few uploads that are admitted at once.
 */
public final class ExtractionPool {

    /** Most threads, whatever the machine: each may hold a whole unpacked file. */
    static final int MAX_THREADS = 4;

    /**
     * The most one file holds while it is read, itself not counted; docs/rag.md has
     * the sum for each format. {@link ExtractionBudget}, {@link BoundedHtml},
     * {@link PdfStructure} and the image limits keep to it.
     */
    static final long MAX_BYTES_PER_FILE = 320L * 1024 * 1024;

    /**
     * Half the processors, so that parsing leaves room for everything else, and no
     * more than hold half the heap between them.
     */
    static final int SHARED_THREADS = threads(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());

    /**
     * As {@link #SHARED_THREADS}, out of a further third of the heap. Only PDFs are
     * read on them.
     */
    static final int INTERACTIVE_THREADS = interactiveThreads(Runtime.getRuntime().availableProcessors(), Runtime.getRuntime().maxMemory());

    static int interactiveThreads(int processors, long heap) {
        return (int) Math.clamp(Math.min(processors / 2, heap / 3 / MAX_BYTES_PER_FILE), 1, MAX_THREADS);
    }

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

    private static final ExtractionPool INTERACTIVE = new ExtractionPool(INTERACTIVE_THREADS, GRACE, "eddi-pdf-");

    private final ThreadPoolExecutor executor;
    private final Duration grace;
    private final int perUser;
    /** Files each user has in hand here, on a thread or waiting for one. */
    private final Map<String, Integer> users = new HashMap<>();

    /** Marks the pool's own threads. */
    private static final class Worker extends Thread {
        private Worker(Runnable target, String name) {
            super(target, name);
            setDaemon(true);
        }
    }

    ExtractionPool(int threads, Duration grace) {
        this(threads, grace, "eddi-extraction-");
    }

    private ExtractionPool(int threads, Duration grace, String name) {
        AtomicInteger number = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>(),
                runnable -> new Worker(runnable, name + number.incrementAndGet()));
        this.grace = grace;
        this.perUser = Math.max(1, threads - 1);
    }

    /** The pool every extraction of this process runs on. */
    public static ExtractionPool shared() {
        return SHARED;
    }

    /** The pool PDFs are read on while someone waits for the answer. */
    public static ExtractionPool interactive() {
        return INTERACTIVE;
    }

    /**
     * {@link #run(Supplier, Duration, Duration, BooleanSupplier)} for a user, who
     * waits for their own earlier files before they wait for a thread.
     *
     * @param user
     *            whose file it is; null when nobody is known, which no limit
     *            applies to
     */
    public <T> T runFor(String user, Supplier<T> work, Duration limit, Duration wait) {
        if (user == null || Thread.currentThread() instanceof Worker) {
            return run(work, limit, wait, () -> true);
        }
        long end = System.nanoTime() + wait.toNanos();
        enter(user, end);
        // Left when the thread is free again, not when the caller stops waiting: a
        // parser that ignores its interrupt still takes the user's share.
        return run(work, limit, Duration.ofNanos(Math.max(0, end - System.nanoTime())), () -> true, () -> leave(user));
    }

    /** Set where work is handed to a thread the log context does not reach. */
    private static final ThreadLocal<String> USER = new ThreadLocal<>();

    /**
     * Whose turn the current thread works on, if it is known: the log context says
     * it on the turn's own thread, {@link #carryUser} on those it hands work to.
     */
    public static String currentUser() {
        Object user = USER.get() == null ? MDC.get("userId") : USER.get();
        return user == null ? null : user.toString();
    }

    /** {@code work}, which knows the user of this thread on any other. */
    public static <T> Callable<T> carryUser(Callable<T> work) {
        String user = currentUser();
        if (user == null) {
            return work;
        }
        return () -> {
            String before = USER.get();
            USER.set(user);
            try {
                return work.call();
            } finally {
                if (before == null) {
                    USER.remove();
                } else {
                    USER.set(before);
                }
            }
        };
    }

    private synchronized void enter(String user, long end) {
        try {
            while (users.getOrDefault(user, 0) >= perUser) {
                long left = end - System.nanoTime();
                if (left <= 0) {
                    throw new ExtractionBusyException("Other files of the same user are still being read");
                }
                TimeUnit.NANOSECONDS.timedWait(this, left);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ExtractionBusyException("Interrupted while waiting to read a file");
        }
        users.merge(user, 1, Integer::sum);
    }

    private synchronized void leave(String user) {
        users.computeIfPresent(user, (name, files) -> files == 1 ? null : files - 1);
        notifyAll();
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
        return run(work, limit, wait, wanted, () -> {
        });
    }

    /**
     * @param ended
     *            run once: when the work ends on its thread, or when it is taken
     *            back before it got one
     */
    private <T> T run(Supplier<T> work, Duration limit, Duration wait, BooleanSupplier wanted, Runnable ended) {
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
            try {
                // The XML and image readers are looked up through it.
                Thread.currentThread().setContextClassLoader(loader);
                return work.get();
            } finally {
                ended.run();
            }
        }));
        long runNanos = limit.plus(grace).toNanos();
        try {
            while (true) {
                try {
                    return future.get(POLL.toNanos(), TimeUnit.NANOSECONDS);
                } catch (TimeoutException stillGoing) {
                    if (!wanted.getAsBoolean()) {
                        giveUp(future, state, ended);
                        throw new ExtractionBusyException("The file was not read to its end: its result is not wanted any more");
                    }
                    if (state.get() == RUNNING) {
                        if (System.nanoTime() - startedAt.get() > runNanos) {
                            giveUp(future, state, ended);
                            throw new UnreadableDocumentException("This file took too long to read. Split it into smaller files and upload those.");
                        }
                    } else if (System.nanoTime() - submittedAt > wait.toNanos() && state.compareAndSet(QUEUED, WITHDRAWN)) {
                        giveUp(future, state, ended);
                        throw new ExtractionBusyException("Every thread that reads files stayed busy for " + wait.toSeconds() + " s");
                    }
                }
            }
        } catch (InterruptedException e) {
            giveUp(future, state, ended);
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
    private void giveUp(Future<?> future, AtomicInteger state, Runnable ended) {
        state.compareAndSet(QUEUED, WITHDRAWN);
        if (state.get() == WITHDRAWN) {
            ended.run();
        }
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
