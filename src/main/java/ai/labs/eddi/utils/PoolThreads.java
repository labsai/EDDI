/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.utils;

import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The threads of every pool EDDI keeps, and every platform thread it starts.
 * <p>
 * {@code new Thread(…)} copies the inheritable thread-locals of the thread that
 * happens to create it, and a pool creates its threads on first use, often from
 * a conversation's turn. The logging context (MDC) is one of them: the worker
 * then logged everything it ever did under that first conversation's id, and
 * the owner of that conversation could read those lines through
 * {@code read_agent_logs}. Threads made here inherit none. Work that should log
 * under a conversation sets the MDC itself and clears it in a {@code finally}.
 * The same goes for the org: this class makes threads and hands no work over,
 * so whoever submits work wraps it with {@code OrgPropagation}.
 * <p>
 * A thread per task (a virtual-thread-per-task executor) needs none of this: it
 * lives as long as the work it inherited its context for.
 */
public final class PoolThreads {

    private PoolThreads() {
    }

    /** Daemon platform threads, all called {@code name}. */
    public static ThreadFactory named(String name) {
        return task -> daemon(task, name);
    }

    /** Daemon platform threads called {@code prefix1}, {@code prefix2}, … */
    public static ThreadFactory numbered(String prefix) {
        AtomicInteger threads = new AtomicInteger();
        return task -> daemon(task, prefix + threads.incrementAndGet());
    }

    /**
     * Virtual threads called {@code prefix0}, {@code prefix1}, … for a pool that
     * keeps them.
     */
    public static ThreadFactory virtual(String prefix) {
        ThreadFactory factory = Thread.ofVirtual().name(prefix, 0).inheritInheritableThreadLocals(false).factory();
        return task -> withCallersClassLoader(factory.newThread(task));
    }

    private static Thread daemon(Runnable task, String name) {
        return withCallersClassLoader(Thread.ofPlatform().name(name).daemon(true).inheritInheritableThreadLocals(false).unstarted(task));
    }

    /**
     * A thread that inherits nothing also starts with the system class loader,
     * which does not see the application in a Quarkus process. This is what
     * {@code new Thread} would have given it.
     */
    private static Thread withCallersClassLoader(Thread thread) {
        thread.setContextClassLoader(Thread.currentThread().getContextClassLoader());
        return thread;
    }
}
