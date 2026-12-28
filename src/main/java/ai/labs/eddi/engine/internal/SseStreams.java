/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.lifecycle.GroupConversationEventSink;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

import java.util.EnumMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The registry of every server-sent-event stream on this node that carries a
 * conversation, and everything they share: one keep-alive scheduler thread, a
 * bounded disconnect executor, the limits, the capacity cap and the meters.
 * <p>
 * <strong>Capacity.</strong> {@code eddi.streaming.max-concurrent-streams}
 * (default {@value #DEFAULT_MAX_CONCURRENT}, {@code 0} = unlimited) bounds the
 * open streams of this node — agent turns, resumes, group discussions, the
 * OpenAI-compatible {@code /v1} streams and A2A streams together. One over it
 * is refused with {@code 503} and a jittered {@code Retry-After} before its
 * turn starts. The per-user event stream ({@code /me/events}) and the admin
 * streams (logs, cluster, coordinator) are outside it: they have their own
 * bounds.
 * <p>
 * <strong>Buffering.</strong> Besides each stream's own bound,
 * {@code eddi.streaming.max-pending-bytes-total} bounds what all streams
 * together may have handed to their connections unread; a stream that would
 * exceed it is closed for backpressure.
 * <p>
 * <strong>Meters</strong>, resolved once: {@code eddi.streaming.active{kind}}
 * (gauge), {@code eddi.streaming.closed{kind,reason}},
 * {@code eddi.streaming.refused{kind}} and
 * {@code eddi.streaming.first_token{kind}} (timer: stream open to first token).
 */
@ApplicationScoped
public class SseStreams {

    private static final Logger LOGGER = Logger.getLogger(SseStreams.class);

    static final int DEFAULT_MAX_CONCURRENT = 5_000;
    static final int DEFAULT_MAX_PENDING_EVENTS = 512;
    static final long DEFAULT_MAX_PENDING_BYTES = 1_048_576L;
    static final long DEFAULT_MAX_PENDING_BYTES_TOTAL = 268_435_456L;
    static final int DEFAULT_DISCONNECT_CONCURRENCY = 16;
    static final int DEFAULT_DISCONNECT_QUEUE_CAPACITY = 10_000;
    /** {@code Retry-After} of a stream refused for capacity: 3 to 8 seconds. */
    static final int RETRY_AFTER_MIN_SECONDS = 3;
    static final int RETRY_AFTER_SPREAD_SECONDS = 6;
    /** The {@code code} of the event every open stream gets when the node stops. */
    static final String SERVER_SHUTDOWN_CODE = "server_shutdown";
    /**
     * How long a {@link Slot} waits for the response body that owns it to start
     * before it frees itself: the body normally starts within milliseconds of the
     * resource method returning; one that never does (the client left first) must
     * not hold the slot.
     */
    public static final long SLOT_BODY_START_GRACE_MILLIS = 120_000L;

    /** Which endpoint family a stream belongs to — the {@code kind} tag. */
    public enum Kind {
        AGENT("agent"), GROUP("group"), OPENAI("openai"), A2A("a2a");

        final String tag;

        Kind(String tag) {
            this.tag = tag;
        }
    }

    /** Per-stream buffering limits. */
    record Limits(int maxPendingEvents, long maxPendingBytes) {
    }

    /** Monotonic milliseconds; replaceable in tests. */
    @FunctionalInterface
    interface Clock {
        long millis();
    }

    /**
     * A capacity slot of a stream whose transport is not an {@link SseChannel} (the
     * {@code /v1} and A2A writers). Released exactly once — by its owner, or by the
     * leak guard after its maximum lifetime, for a body that never ran.
     */
    public final class Slot {
        /** Taken; its body has not started. */
        private static final int PENDING = 0;
        /** Its body started and releases it. */
        private static final int STARTED = 1;
        /** Released, by its owner or by expiry. */
        private static final int RELEASED = 2;

        private final Kind kind;
        private final AtomicInteger state = new AtomicInteger(PENDING);
        private final AtomicBoolean expiryHandled = new AtomicBoolean();
        private volatile ScheduledFuture<?> leakGuard;
        private volatile boolean expired;
        private volatile Runnable onExpired;

        private Slot(Kind kind) {
            this.kind = kind;
        }

        /**
         * The response body that owns this slot starts. Body start and expiry are
         * competing transitions of one state: {@code true} — the body owns the slot
         * from now on and releases it in its own {@code finally}, and the leak guard
         * can no longer free it early; {@code false} — the slot already expired (or was
         * released), so the body must not write anything: its capacity may already be
         * someone else's, and {@link #onExpired} settles what the endpoint had set up.
         */
        public boolean bodyStarted() {
            if (!state.compareAndSet(PENDING, STARTED)) {
                return false;
            }
            ScheduledFuture<?> guard = leakGuard;
            if (guard != null) {
                guard.cancel(false);
            }
            return true;
        }

        /**
         * What settles the endpoint's work when the slot expires before its body starts
         * (a {@code /v1} stateless turn's conversation, say). Run once, off the shared
         * ticker thread; never when the body started.
         */
        public void onExpired(Runnable cleanup) {
            this.onExpired = cleanup;
            if (expired) {
                runExpiryCleanup();
            }
        }

        /** The leak guard fired: frees the slot of a body that never started. */
        void expire() {
            if (!state.compareAndSet(PENDING, RELEASED)) {
                return;
            }
            expired = true;
            releaseSlot(kind, SseChannel.CloseReason.FAILED);
            runExpiryCleanup();
        }

        private void runExpiryCleanup() {
            Runnable cleanup = onExpired;
            if (cleanup == null || !expiryHandled.compareAndSet(false, true)) {
                return;
            }
            // Never on the ticker every stream shares: the cleanup may touch the store. At
            // most one per slot, and slots are bounded by the capacity cap.
            Thread.ofVirtual().name("eddi-sse-slot-expiry").start(() -> {
                try {
                    cleanup.run();
                } catch (RuntimeException e) {
                    LOGGER.warnf("Cleanup of an expired %s stream slot failed: %s", kind.tag, e.getMessage());
                }
            });
        }

        /** The stream ended normally. */
        public void releaseCompleted() {
            release(SseChannel.CloseReason.COMPLETED);
        }

        /** The stream ended with an error. */
        public void releaseFailed() {
            release(SseChannel.CloseReason.FAILED);
        }

        /** The client went away before the stream's end. */
        public void releaseClientGone() {
            release(SseChannel.CloseReason.CLIENT_GONE);
        }

        void release(SseChannel.CloseReason reason) {
            while (true) {
                int current = state.get();
                if (current == RELEASED) {
                    return;
                }
                if (state.compareAndSet(current, RELEASED)) {
                    break;
                }
            }
            ScheduledFuture<?> guard = leakGuard;
            if (guard != null) {
                guard.cancel(false);
            }
            releaseSlot(kind, reason);
        }

        boolean isReleased() {
            return state.get() == RELEASED;
        }

        /** Whether the slot was freed because its body never started in time. */
        boolean isExpired() {
            return expired;
        }
    }

    private final int maxConcurrent;
    private final Limits limits;
    private final long maxPendingBytesTotal;
    private final Set<SseChannel> open = ConcurrentHashMap.newKeySet();
    /**
     * Open streams of every kind — the number the capacity cap compares against.
     */
    private final AtomicInteger total = new AtomicInteger();
    /** Bytes every channel together has handed to its connection, unread. */
    private final AtomicLong pendingBytesTotal = new AtomicLong();
    private final Map<Kind, AtomicInteger> active = new EnumMap<>(Kind.class);
    private final Map<Kind, Map<SseChannel.CloseReason, Counter>> closedCounters = new EnumMap<>(Kind.class);
    private final Map<Kind, Counter> refusedCounters = new EnumMap<>(Kind.class);
    private final Map<Kind, Timer> firstTokenTimers = new EnumMap<>(Kind.class);

    /**
     * Replaces the process-wide ticker ({@link SharedTicker}) — for tests, which
     * run the ticks by hand. {@code null} uses the shared one.
     */
    volatile ScheduledExecutorService scheduler;

    /**
     * Runs disconnect handling (a cancel's store compare-and-set). Bounded twice: a
     * proxy restart that drops thousands of streams at once queues their cancels
     * behind {@code eddi.streaming.disconnect-concurrency} workers instead of
     * hitting the datastore with all of them together, and the queue holds at most
     * {@code eddi.streaming.disconnect-queue-capacity} of them — a slow store must
     * not let closed streams pile up work without end. A cancel that finds the
     * queue full is dropped and counted
     * ({@code eddi.streaming.disconnect_dropped}): the turn's in-memory cancel flag
     * was already raised before the queue, so the turn still stops and settles its
     * own state (a say turn and a resume alike); what is lost is the withdrawal of
     * self-continuations an earlier turn had queued. Never run on the caller
     * instead: that is a provider callback or the shared ticker. Replaceable in
     * tests.
     */
    Executor clientGoneExecutor;

    /** Disconnect cancels dropped because the queue was full. */
    private final AtomicLong disconnectDropped = new AtomicLong();

    /** The bounded pool behind {@link #clientGoneExecutor}; stopped on shutdown. */
    private final ExecutorService disconnectPool;

    /** Monotonic clock; replaceable in tests. */
    Clock clock = () -> TimeUnit.NANOSECONDS.toMillis(System.nanoTime());

    /** Writes a stream's response head; see {@link SseChannel#openResponse()}. */
    @Inject
    SseResponseHead responseHead = SseResponseHead.NONE;

    @Inject
    public SseStreams(@ConfigProperty(name = "eddi.streaming.max-concurrent-streams", defaultValue = "" + DEFAULT_MAX_CONCURRENT) int maxConcurrent,
            @ConfigProperty(name = "eddi.streaming.max-pending-events", defaultValue = "" + DEFAULT_MAX_PENDING_EVENTS) int maxPendingEvents,
            @ConfigProperty(name = "eddi.streaming.max-pending-bytes", defaultValue = "" + DEFAULT_MAX_PENDING_BYTES) long maxPendingBytes,
            @ConfigProperty(name = "eddi.streaming.max-pending-bytes-total",
                            defaultValue = "" + DEFAULT_MAX_PENDING_BYTES_TOTAL) long maxPendingBytesTotal,
            @ConfigProperty(name = "eddi.streaming.disconnect-concurrency",
                            defaultValue = "" + DEFAULT_DISCONNECT_CONCURRENCY) int disconnectConcurrency,
            @ConfigProperty(name = "eddi.streaming.disconnect-queue-capacity",
                            defaultValue = "" + DEFAULT_DISCONNECT_QUEUE_CAPACITY) int disconnectQueueCapacity,
            MeterRegistry meterRegistry) {
        this.maxConcurrent = Math.max(0, maxConcurrent);
        this.limits = new Limits(Math.max(1, maxPendingEvents), Math.max(1L, maxPendingBytes));
        this.maxPendingBytesTotal = Math.max(1L, maxPendingBytesTotal);
        int workers = Math.max(1, disconnectConcurrency);
        Counter dropped = meterRegistry == null
                ? null
                : Counter.builder("eddi.streaming.disconnect_dropped")
                        .description("Disconnect cancels whose store part was dropped because eddi.streaming.disconnect-queue-capacity was full")
                        .register(meterRegistry);
        this.disconnectPool = new ThreadPoolExecutor(workers, workers, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>(Math.max(1, disconnectQueueCapacity)), Thread.ofVirtual().name("eddi-sse-client-gone-", 0).factory(),
                (task, pool) -> dropDisconnectWork(dropped, pool));
        this.clientGoneExecutor = disconnectPool;
        for (Kind kind : Kind.values()) {
            AtomicInteger count = new AtomicInteger();
            active.put(kind, count);
            Map<SseChannel.CloseReason, Counter> byReason = new EnumMap<>(SseChannel.CloseReason.class);
            if (meterRegistry != null) {
                Gauge.builder("eddi.streaming.active", count, AtomicInteger::get).tag("kind", kind.tag)
                        .description("Open conversation SSE streams on this node").register(meterRegistry);
                for (SseChannel.CloseReason reason : SseChannel.CloseReason.values()) {
                    byReason.put(reason, Counter.builder("eddi.streaming.closed").tag("kind", kind.tag).tag("reason", reason.tag)
                            .description("Conversation SSE streams ended, by reason").register(meterRegistry));
                }
                refusedCounters.put(kind, Counter.builder("eddi.streaming.refused").tag("kind", kind.tag)
                        .description("Streams refused because the node was at eddi.streaming.max-concurrent-streams").register(meterRegistry));
                firstTokenTimers.put(kind, Timer.builder("eddi.streaming.first_token").tag("kind", kind.tag)
                        .description("From stream open to its first token").register(meterRegistry));
            }
            closedCounters.put(kind, byReason);
        }
    }

    /** As the injected constructor, with the default total budget and executor. */
    SseStreams(int maxConcurrent, int maxPendingEvents, long maxPendingBytes, MeterRegistry meterRegistry) {
        this(maxConcurrent, maxPendingEvents, maxPendingBytes, DEFAULT_MAX_PENDING_BYTES_TOTAL, DEFAULT_DISCONNECT_CONCURRENCY,
                DEFAULT_DISCONNECT_QUEUE_CAPACITY, meterRegistry);
    }

    /** As the injected constructor, with the default disconnect queue capacity. */
    SseStreams(int maxConcurrent, int maxPendingEvents, long maxPendingBytes, long maxPendingBytesTotal, int disconnectConcurrency,
            MeterRegistry meterRegistry) {
        this(maxConcurrent, maxPendingEvents, maxPendingBytes, maxPendingBytesTotal, disconnectConcurrency, DEFAULT_DISCONNECT_QUEUE_CAPACITY,
                meterRegistry);
    }

    /**
     * The disconnect queue is full: the store part of this cancel is dropped (see
     * {@link #clientGoneExecutor}). Logged at the first drop and every thousandth
     * after, so a mass disconnect does not flood the log.
     */
    private void dropDisconnectWork(Counter counter, ThreadPoolExecutor pool) {
        if (pool.isShutdown()) {
            return;
        }
        long count = disconnectDropped.incrementAndGet();
        if (counter != null) {
            counter.increment();
        }
        if (count % 1_000 == 1) {
            LOGGER.warnf("The SSE disconnect queue is full (eddi.streaming.disconnect-queue-capacity): dropped the store part of a "
                    + "disconnect cancel (%d so far); the turn's cancel flag was already raised", count);
        }
    }

    /** Disconnect cancels dropped so far because the queue was full. */
    long disconnectDropped() {
        return disconnectDropped.get();
    }

    /**
     * A registry with the default limits and no meters — for tests and direct
     * construction.
     */
    public static SseStreams unmetered() {
        return new SseStreams(DEFAULT_MAX_CONCURRENT, DEFAULT_MAX_PENDING_EVENTS, DEFAULT_MAX_PENDING_BYTES, null);
    }

    /**
     * The shutdown event of an agent turn stream. Not retryable: the runtime lets
     * in-flight and queued turns finish ({@code shutdown()}, not
     * {@code shutdownNow()}), so the turn may still be stored after this event, and
     * sending it again elsewhere could run it twice.
     */
    static final String SHUTDOWN_EVENT_TURN = "{\"message\":\"The server is shutting down; the turn may still finish and be stored - "
            + "read the conversation before sending it again\",\"code\":\"" + SERVER_SHUTDOWN_CODE + "\",\"retryable\":false}";

    /**
     * The shutdown event of every other stream (a group discussion persists round
     * by round; reconnecting shows its state).
     */
    static final String SHUTDOWN_EVENT_RECONNECT = "{\"message\":\"The server is shutting down; reconnect to continue\",\"code\":\""
            + SERVER_SHUTDOWN_CODE + "\",\"retryable\":true}";

    /**
     * The shutdown event of a group discussion stream: a {@code group_error} — the
     * terminal event group clients listen for — in its {@code error} field shape.
     * Not retryable, for the reason the turn event is not: the stream is the POST
     * that started the discussion (or queued a continuation), closing it withdraws
     * nothing, and the discussion persists round by round. Sending the request
     * again could start a second discussion or repeat a round; reading the group
     * conversation shows how far it got.
     */
    static final String SHUTDOWN_EVENT_GROUP = "{\"error\":\"The server is shutting down; the discussion may have progressed and is stored "
            + "round by round - read the group conversation before sending the request again\",\"code\":\"" + SERVER_SHUTDOWN_CODE
            + "\",\"retryable\":false}";

    /**
     * Announces the shutdown to every stream still open while the HTTP server can
     * still write it: Quarkus fires this event before it stops any service.
     * {@link ShutdownEvent} and {@code @PreDestroy} come after it closed the
     * server, so an event sent from there never reaches a client. Ordered after the
     * graceful-shutdown drain ({@code GracefulShutdownService}, default priority),
     * so streams whose turns finish during the drain end normally first.
     * <p>
     * A stream whose request is still being checked is left out: the event would
     * commit its response as 200 before a 403 or 503 could be answered. Its request
     * answers it, or {@link #onShutdown} ends it.
     */
    void onShutdownInitiated(@Observes
    @Priority(Interceptor.Priority.APPLICATION + 1000) ShutdownDelayInitiatedEvent event) {
        announceShutdown(true);
    }

    /**
     * Ends the streams {@link #onShutdownInitiated} did not see: one opened after
     * it, or all of them in a build that does not fire that event.
     */
    void onShutdown(@Observes
    @Priority(Interceptor.Priority.APPLICATION + 1000) ShutdownEvent event) {
        announceShutdown(false);
    }

    /**
     * Ends every stream still open when the application stops — each with one
     * {@code error} event ({@value #SERVER_SHUTDOWN_CODE}) first, so a client is
     * told instead of seeing a bare end of stream — and stops the disconnect pool.
     * The streams were normally ended already by {@link #onShutdownInitiated}; a
     * stream that claimed its terminal frame is left alone. The shared ticker
     * thread is a daemon and ends by itself once idle.
     */
    @PreDestroy
    void shutdown() {
        announceShutdown(false);
        disconnectPool.shutdown();
    }

    private void announceShutdown(boolean admittedOnly) {
        for (SseChannel channel : openChannels()) {
            if (admittedOnly && !channel.admitted()) {
                continue;
            }
            switch (channel.kind()) {
                case AGENT -> channel.shutdown("error", SHUTDOWN_EVENT_TURN);
                case GROUP -> channel.shutdown(GroupConversationEventSink.EVENT_GROUP_ERROR, SHUTDOWN_EVENT_GROUP);
                default -> channel.shutdown("error", SHUTDOWN_EVENT_RECONNECT);
            }
        }
    }

    private ScheduledExecutorService scheduler() {
        ScheduledExecutorService current = scheduler;
        return current != null ? current : SharedTicker.INSTANCE;
    }

    /**
     * The one daemon thread that ticks every stream of the process, created on
     * first use. Shared by every registry instance, so directly constructed ones
     * (unit tests, the field defaults the beans are built with) start no thread of
     * their own. A daemon, so it never holds up shutdown; each stream cancels its
     * tick when it ends. Its thread ends after a minute with nothing scheduled and
     * is started again by the next stream, so a dev-mode reload or a test restart
     * does not keep one thread (and the class loader behind it) per application
     * start alive.
     */
    private static final class SharedTicker {
        static final long IDLE_THREAD_SECONDS = 60L;
        static final ScheduledExecutorService INSTANCE = create();

        private static ScheduledExecutorService create() {
            var executor = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "eddi-sse-keepalive");
                t.setDaemon(true);
                return t;
            });
            executor.setKeepAliveTime(IDLE_THREAD_SECONDS, TimeUnit.SECONDS);
            executor.allowCoreThreadTimeOut(true);
            // A cancelled tick or slot guard leaves the queue at once, not when it would
            // have fired (a /v1 or A2A leak guard would otherwise sit there 120 s).
            executor.setRemoveOnCancelPolicy(true);
            return executor;
        }
    }

    /**
     * Opens a stream, or refuses it with {@code 503} and {@code Retry-After} when
     * the node is at capacity — thrown before anything is written, so the client
     * gets a plain HTTP error rather than an event on a 200 stream.
     *
     * @param onClientGone
     *            run once, on the bounded disconnect executor, when the client
     *            vanished or fell too far behind before the stream's terminal
     *            frame; may be {@code null}
     * @param onBackstop
     *            writes the terminal event of a stream silent for longer than
     *            {@code backstopSeconds} after its first event; may be {@code null}
     */
    SseChannel open(Kind kind, String name, SseEventSink sink, Sse sse, long keepAliveSeconds, long backstopSeconds, Runnable onClientGone,
                    Runnable onBackstop) {
        takeCapacity(kind);
        var channel = new SseChannel(this, kind, name, sink, sse, keepAliveSeconds, backstopSeconds, onClientGone, onBackstop);
        open.add(channel);
        active.get(kind).incrementAndGet();
        return channel;
    }

    /**
     * Takes a capacity slot for a stream with its own transport, or refuses it with
     * {@code 503} as {@link #open} does.
     *
     * @param maxLifetimeMillis
     *            when the slot is released even if its owner never does (a response
     *            body that never ran) — unless {@link Slot#bodyStarted()} won
     *            first; a body that starts later finds it expired and must not
     *            write ({@link Slot#onExpired}); {@code 0} = no guard
     */
    public Slot acquireSlot(Kind kind, long maxLifetimeMillis) {
        return acquireSlot(kind, maxLifetimeMillis, 0);
    }

    /**
     * {@link #acquireSlot(Kind, long)} with a cap of its own for the kind: at most
     * {@code kindLimit} slots of {@code kind} are held at once ({@code 0} = only
     * the node-wide cap). For a stream written through a blocking response body,
     * whose slot outlives the turn while a client that stopped reading holds the
     * write: the kind's own cap keeps such writers from taking the node-wide
     * capacity (and a thread each) away from every other stream.
     */
    public Slot acquireSlot(Kind kind, long maxLifetimeMillis, int kindLimit) {
        takeCapacity(kind);
        AtomicInteger ofKind = active.get(kind);
        if (kindLimit > 0) {
            while (true) {
                int current = ofKind.get();
                if (current >= kindLimit) {
                    total.decrementAndGet();
                    throw refuse(kind, current + " " + kind.tag + " streams are open on this node (its own limit is " + kindLimit + ")");
                }
                if (ofKind.compareAndSet(current, current + 1)) {
                    break;
                }
            }
        } else {
            ofKind.incrementAndGet();
        }
        Slot slot = new Slot(kind);
        if (maxLifetimeMillis > 0) {
            try {
                slot.leakGuard = scheduler().schedule(slot::expire, maxLifetimeMillis, TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                LOGGER.debugf("SSE slot leak guard not scheduled: %s", e.getMessage());
            }
        }
        return slot;
    }

    private void takeCapacity(Kind kind) {
        while (true) {
            int current = total.get();
            if (maxConcurrent > 0 && current >= maxConcurrent) {
                throw refuse(kind, current + " streams are open on this node (eddi.streaming.max-concurrent-streams)");
            }
            if (total.compareAndSet(current, current + 1)) {
                return;
            }
        }
    }

    private WebApplicationException refuse(Kind kind, String why) {
        Counter refused = refusedCounters.get(kind);
        if (refused != null) {
            refused.increment();
        }
        LOGGER.warnf("Refusing a %s stream: %s", kind.tag, why);
        return new WebApplicationException(Response.status(Response.Status.SERVICE_UNAVAILABLE)
                .header("Retry-After", retryAfterSeconds()).type(MediaType.APPLICATION_JSON)
                .entity("{\"code\":\"streams_at_capacity\",\"retryable\":true,"
                        + "\"message\":\"Too many open streams on this server; retry shortly\"}")
                .build());
    }

    /**
     * Spread out, so the clients a full node refused do not all come back in the
     * same second.
     */
    static int retryAfterSeconds() {
        return RETRY_AFTER_MIN_SECONDS + ThreadLocalRandom.current().nextInt(RETRY_AFTER_SPREAD_SECONDS);
    }

    /** Called by {@link SseChannel#close} exactly once per stream. */
    void release(SseChannel channel, Kind kind, SseChannel.CloseReason reason) {
        if (open.remove(channel)) {
            releaseSlot(kind, reason);
        }
    }

    private void releaseSlot(Kind kind, SseChannel.CloseReason reason) {
        active.get(kind).decrementAndGet();
        total.decrementAndGet();
        Counter counter = closedCounters.get(kind).get(reason);
        if (counter != null) {
            counter.increment();
        }
    }

    /**
     * Reserves {@code bytes} of the node-wide pending budget.
     *
     * @return {@code false} when the budget is spent: the asking stream is closed
     *         for backpressure
     */
    boolean reservePendingBytes(long bytes) {
        // Compare-and-set: a refused reservation never shows in the total, so another
        // stream checking meanwhile does not see a budget its own write would fit in
        // as spent (and shed someone for it).
        while (true) {
            long held = pendingBytesTotal.get();
            long next = held + bytes;
            if (next > maxPendingBytesTotal) {
                return false;
            }
            if (pendingBytesTotal.compareAndSet(held, next)) {
                return true;
            }
        }
    }

    /**
     * The node budget refused {@code bytes} for {@code requester}: sheds the open
     * stream that holds the most unsent data instead of failing whoever happened to
     * write next, and admits the write. {@code false} when the requester is itself
     * the largest holder (it is then the one to shed). The budget is therefore soft
     * by the writes in flight: a shed stream's bytes are returned as its pending
     * writes settle.
     * <p>
     * The requester has already counted {@code bytes} against its own limit
     * ({@code SseChannel} does that first, so a write its stream refuses never
     * sheds another). Streams are compared by what they hold in the node budget
     * ({@code SseChannel.budgetedBytes}), which leaves out this write and any other
     * not yet reserved here: what shedding one would give back.
     */
    boolean makeRoomFor(SseChannel requester, long bytes) {
        long requesterHeld = requester.budgetedBytes();
        SseChannel largest = null;
        long most = -1;
        for (SseChannel channel : open) {
            if (channel == requester) {
                continue;
            }
            long held = channel.budgetedBytes();
            if (held > most) {
                most = held;
                largest = channel;
            }
        }
        if (largest == null || most <= requesterHeld) {
            return false;
        }
        largest.shedForNodeBudget();
        pendingBytesTotal.addAndGet(bytes);
        return true;
    }

    /**
     * The node-wide pending budget in bytes
     * ({@code eddi.streaming.max-pending-bytes-total}).
     */
    long maxPendingBytesTotal() {
        return maxPendingBytesTotal;
    }

    void releasePendingBytes(long bytes) {
        pendingBytesTotal.addAndGet(-bytes);
    }

    long pendingBytesTotal() {
        return pendingBytesTotal.get();
    }

    void recordFirstToken(Kind kind, long nanos) {
        Timer timer = firstTokenTimers.get(kind);
        if (timer != null) {
            timer.record(nanos, TimeUnit.NANOSECONDS);
        }
    }

    ScheduledFuture<?> schedule(Runnable tick, long periodMillis) {
        try {
            return scheduler().scheduleAtFixedRate(tick, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            // Shutting down: a stream without a keep-alive still works.
            LOGGER.debugf("SSE keep-alive not scheduled: %s", e.getMessage());
            return null;
        }
    }

    Limits limits() {
        return limits;
    }

    Clock clock() {
        return clock;
    }

    Executor clientGoneExecutor() {
        return clientGoneExecutor;
    }

    /** Open streams on this node, all kinds. */
    int totalActive() {
        return total.get();
    }

    /** Open streams of one kind. */
    int active(Kind kind) {
        return active.get(kind).get();
    }

    /** The open streams — for tests that assert cleanup. */
    Set<SseChannel> openChannels() {
        return Set.copyOf(open);
    }
}
