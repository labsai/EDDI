/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One open server-sent-event stream: the single transport every native SSE
 * endpoint that streams a turn or a discussion writes through (the agent turn,
 * its resume, and the group discussion streams).
 * <p>
 * <strong>What one open stream costs.</strong> No thread: writes are
 * non-blocking ({@link SseEventSink#send} returns a stage), and the keep-alive,
 * the silence backstop and disconnect detection run as one fixed-rate entry on
 * the scheduler every stream shares ({@link SseStreams}). The state is a few
 * atomics, a lock and one scheduled-task handle. Disconnect handling, which
 * reads and writes the store, runs on a virtual thread started only when a
 * client actually leaves.
 * <p>
 * <strong>Bounded buffering.</strong> {@code send} does not wait for the
 * client; Vert.x buffers what the socket cannot take. A client that stops
 * reading — a phone in a tunnel — would otherwise make the server buffer the
 * whole answer, and thousands of them the heap. Every write is counted until
 * its stage completes; past {@link SseStreams.Limits#maxPendingEvents()} events
 * or {@link SseStreams.Limits#maxPendingBytes()} bytes in flight the stream is
 * closed as {@link CloseReason#BACKPRESSURE} and treated as a vanished client
 * (the endpoint's disconnect policy applies), instead of buffering more. The
 * byte limit bounds the backlog, not one event: a stream with nothing unsent
 * admits a single event of any size. A write is counted at what it puts on the
 * wire ({@link #frameBytes}): its UTF-8 size plus the SSE framing, an upper
 * bound, never its {@code String} length, which under-counts anything outside
 * ASCII up to threefold. Data events and keep-alive comments take the same
 * reservation ({@link #reserve}): one compare-and-set against the per-stream
 * limit, before the node budget. The stream's count also records which of its
 * bytes have reached the node budget, so a close returns exactly those and
 * never bytes a write has counted here but not yet reserved there.
 * <p>
 * <strong>One terminal frame, written by whoever claims it.</strong>
 * {@link #tryMarkTerminal()} decides which path (completion, error, the
 * backstop, shutdown) ends the stream; that path writes its terminal event and
 * closes. A path that loses the claim neither writes nor closes, so it can
 * never cut the winner off between its claim and its frame. Only a transport
 * failure (a sink that closed or throws) closes a stream regardless: there is
 * nothing left to write to.
 * <p>
 * <strong>No head-of-line coupling.</strong> The write lock is held only for
 * the non-blocking hand-over to the sink, never across a wait; the shared
 * keep-alive tick only {@code tryLock}s it, so one stream whose write is in
 * progress never delays another stream's heartbeat, backstop or close.
 * <p>
 * <strong>One thread writes the response head.</strong> RESTEasy Reactive
 * writes it with the first frame, or when the resource method returns. Both are
 * check-then-act, so a first frame written by the turn's thread while the
 * request thread returns can fail with "Response head already sent" and lose
 * the whole stream. So the request thread writes an SSE comment first
 * ({@link #openResponse()}), after the endpoint's last refusal. Where the last
 * refusal is only known after the hand-off (a resume), the stream is held
 * meanwhile ({@link #holdUntilOpened()}): frames wait in memory, within the
 * per-stream limits, and a close is deferred, until the request thread opens
 * the response.
 * <p>
 * <strong>Certain cleanup.</strong> {@link #close(CloseReason)} runs its
 * release — the scheduled tick, the registry slot, the sink — exactly once,
 * whichever path gets there first: completion, error, cancel, disconnect,
 * backpressure, the backstop, or an exception in a listener.
 */
final class SseChannel {

    private static final Logger LOGGER = Logger.getLogger(SseChannel.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** The SSE comment text of a keep-alive frame ({@code : keep-alive}). */
    static final String KEEPALIVE_COMMENT = "keep-alive";

    /**
     * The SSE comment text of the frame that opens a response ({@code : open}).
     */
    static final String OPENING_COMMENT = "open";

    /**
     * Why a stream ended — the {@code reason} tag of {@code eddi.streaming.closed}.
     */
    enum CloseReason {
        COMPLETED("completed"), FAILED("failed"), CANCELLED("cancelled"), CLIENT_GONE("client_gone"), IDLE_TIMEOUT("idle_timeout"), BACKPRESSURE(
                "backpressure"),
        /**
         * Opened, then refused before anything was written (a plain HTTP error answered
         * instead).
         */
        REFUSED("refused");

        final String tag;

        CloseReason(String tag) {
            this.tag = tag;
        }
    }

    private final SseStreams streams;
    private final SseStreams.Kind kind;
    private final String name;
    private final SseEventSink sink;
    private final Sse sse;
    private final SseStreams.Clock clock;
    private final long keepAliveMillis;
    private final long backstopMillis;
    private final Runnable onClientGone;
    private final Runnable onBackstop;

    private final ReentrantLock writeLock = new ReentrantLock();
    /**
     * The tick released this stream because its client left before the stream's
     * first event; the turn's first send then signals the disconnect.
     */
    private volatile boolean goneBeforeFirstEvent;
    private final AtomicInteger pendingEvents = new AtomicInteger();
    /**
     * The stream's byte accounting in one word, so every transition is a single
     * compare-and-set: bits 0–30 count the bytes of every write counted against the
     * per-stream limit and not yet settled; bits 31–61 count which of those have
     * not reached the node budget yet (a write between {@link #reserve} and
     * {@link #commit}). Negative once the stream is closed ({@link #CLOSED_MARK}).
     */
    private final AtomicLong pendingBytes = new AtomicLong();
    private final AtomicBoolean terminal = new AtomicBoolean();
    private final AtomicBoolean released = new AtomicBoolean();
    private final AtomicBoolean goneSignalled = new AtomicBoolean();
    private final long openedNanos = System.nanoTime();
    private final AtomicBoolean firstTokenSeen = new AtomicBoolean();

    private volatile long lastWriteMillis;
    private volatile long lastEventMillis;
    private volatile boolean eventSent;
    private volatile boolean admitted;
    private volatile ScheduledFuture<?> tick;
    private volatile Runnable onClientGoneNow;
    /**
     * The request thread wrote the opening frame: no plain HTTP answer any more.
     */
    private volatile boolean responseOpened;
    /**
     * Non-null while the stream is held: the frames waiting for the request thread
     * to open the response. Changed only under {@link #writeLock}.
     */
    private volatile List<HeldFrame> held;
    /** A held stream was closed: the sink is closed once the response is open. */
    private boolean sinkCloseDeferred;

    private record HeldFrame(OutboundSseEvent event, long bytes) {
    }

    SseChannel(SseStreams streams, SseStreams.Kind kind, String name, SseEventSink sink, Sse sse, long keepAliveSeconds, long backstopSeconds,
            Runnable onClientGone, Runnable onBackstop) {
        this.streams = streams;
        this.kind = kind;
        this.name = name;
        this.sink = sink;
        this.sse = sse;
        this.clock = streams.clock();
        this.keepAliveMillis = TimeUnit.SECONDS.toMillis(Math.max(0L, keepAliveSeconds));
        this.backstopMillis = keepAliveSeconds > 0 && backstopSeconds > 0 ? TimeUnit.SECONDS.toMillis(backstopSeconds) : 0L;
        this.onClientGone = onClientGone;
        this.onBackstop = onBackstop;
        this.lastWriteMillis = clock.millis();
    }

    /**
     * Writes the comment frame that puts the response head on the wire. The one way
     * a resource method may do it: on the request thread, before it returns and
     * before another thread can write to {@code sink}. A sink that already failed
     * is left to the stream's own disconnect handling.
     */
    static void writeOpeningFrame(SseEventSink sink, Sse sse) {
        try {
            CompletionStage<?> stage = sink.send(sse.newEventBuilder().comment(OPENING_COMMENT).build());
            if (stage != null) {
                stage.exceptionally(failure -> {
                    LOGGER.debugf("Failed to open an SSE response: %s", failure.getMessage());
                    return null;
                });
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Failed to open an SSE response: %s", e.getMessage());
        }
    }

    /**
     * Holds every frame and close until {@link #openResponse()}, for an endpoint
     * that hands its stream to another thread while it can still refuse with a
     * plain HTTP status. Call before that hand-off.
     */
    void holdUntilOpened() {
        held = new ArrayList<>();
    }

    /** Whether frames still wait for {@link #openResponse()}. */
    boolean isHeld() {
        return held != null;
    }

    /**
     * Writes the response head from the calling request thread, then whatever a
     * held stream collected. Call once the endpoint's last refusal is behind it
     * and, unless the stream is held, before another thread gets hold of it.
     * <p>
     * The opening comment is not an event of the stream (it proves nothing about
     * the turn) and is never refused for a buffer limit: without it the race this
     * closes would return under load.
     */
    void openResponse() {
        writeLock.lock();
        try {
            responseOpened = true;
            writeOpeningFrame(sink, sse);
            lastWriteMillis = clock.millis();
            List<HeldFrame> frames = held;
            if (frames == null) {
                return;
            }
            for (HeldFrame frame : frames) {
                CompletionStage<?> stage = null;
                try {
                    stage = sink.send(frame.event());
                } catch (RuntimeException e) {
                    LOGGER.debugf("Failed to send a held SSE event on %s: %s", name, e.getMessage());
                }
                settleWhenWritten(stage, frame.bytes());
            }
            held = null;
            if (sinkCloseDeferred) {
                closeSink();
            }
        } finally {
            writeLock.unlock();
        }
    }

    /**
     * Starts the shared tick for this stream, unless keep-alive is off. The tick
     * runs every quarter interval and writes a comment only after a whole silent
     * interval, so the longest gap is about 1.25 intervals.
     * <p>
     * Called once the caller passed its checks, so it also marks the stream
     * {@link #admitted()}.
     */
    void startKeepAlive() {
        admitted = true;
        if (keepAliveMillis <= 0 || released.get()) {
            return;
        }
        long tickMillis = Math.max(1L, keepAliveMillis / 4);
        tick = streams.schedule(this::safeTick, tickMillis);
        if (released.get()) {
            stopTick();
        }
    }

    /**
     * Marks the stream as finishing normally: a sink closing from now on is our own
     * doing.
     */
    void markTerminal() {
        terminal.set(true);
    }

    /**
     * Claims the stream's one terminal event: {@code true} for the first caller
     * only. Every path that writes a terminal frame (completion, error, the
     * backstop, shutdown) claims it first, so a stream never ends with two. The
     * claimant writes its frame and closes the stream in a {@code finally}; a loser
     * does neither, since closing would cut the claimant's frame off.
     */
    boolean tryMarkTerminal() {
        return terminal.compareAndSet(false, true);
    }

    /**
     * Runs on the thread that notices the client is gone, before the queued
     * {@code onClientGone}: for the cheap, in-memory part of a disconnect (raising
     * the turn's cancel flag), so the turn stops spending at once even when the
     * queued store work waits behind thousands of others. Must not block.
     */
    void onClientGoneNow(Runnable now) {
        this.onClientGoneNow = now;
    }

    SseStreams.Kind kind() {
        return kind;
    }

    boolean isTerminal() {
        return terminal.get();
    }

    /**
     * Whether the stream has written one of its own events (proof the turn runs).
     */
    boolean eventSent() {
        return eventSent;
    }

    /**
     * Whether the stream may be written to by something other than its request: its
     * caller passed the access checks, or its request already wrote an event. Until
     * then a write would commit the response as 200 and hide a 403.
     */
    boolean admitted() {
        return admitted || eventSent;
    }

    /** Events handed to the sink whose write has not completed. */
    int pendingEvents() {
        return pendingEvents.get();
    }

    /**
     * Bytes counted against this stream's own limit: handed to the sink and not yet
     * written, or about to be.
     */
    long pendingBytes() {
        long state = pendingBytes.get();
        return state < 0 ? 0L : counted(state);
    }

    /**
     * The part of {@link #pendingBytes} that is reserved in the node budget: what
     * closing this stream gives back to it.
     */
    long budgetedBytes() {
        long state = pendingBytes.get();
        return state < 0 ? 0L : counted(state) - unbudgeted(state);
    }

    /**
     * {@link #pendingBytes} once the stream is closed: its budgeted bytes were
     * returned to the node budget at once, and the writes that settle later must
     * not return them again.
     */
    private static final long CLOSED_MARK = Long.MIN_VALUE;
    /** Width of each of the two counts packed into {@link #pendingBytes}. */
    private static final int FIELD_BITS = 31;
    private static final long FIELD_MASK = (1L << FIELD_BITS) - 1;

    private static long counted(long state) {
        return state & FIELD_MASK;
    }

    private static long unbudgeted(long state) {
        return (state >>> FIELD_BITS) & FIELD_MASK;
    }

    /** What {@link #reserve} did. */
    private enum Reservation {
        RESERVED, OVER_LIMIT, NODE_BUDGET, CLOSED
    }

    /**
     * Counts {@code bytes} as unsent in one compare-and-set against the per-stream
     * limit, so two concurrent writes cannot both pass a check made against the
     * same count. They are counted as not yet in the node budget: the caller
     * reserves them there next, then calls {@link #commit}, or {@link #unreserve}
     * when the budget refuses. (A limit above 2 GiB is treated as 2 GiB.)
     */
    private Reservation reserve(long bytes) {
        long limit = Math.min(streams.limits().maxPendingBytes(), FIELD_MASK);
        // Nothing upstream bounds one event, so the exemption below stops at the node
        // budget: a larger event could never be held, and the packed counts would
        // overflow past FIELD_MASK.
        if (bytes > Math.min(streams.maxPendingBytesTotal(), FIELD_MASK)) {
            return Reservation.NODE_BUDGET;
        }
        while (true) {
            long current = pendingBytes.get();
            if (current < 0) {
                return Reservation.CLOSED;
            }
            // The limit bounds the backlog, not one event: a stream with nothing unsent
            // admits any single event up to the node budget (checked above), or an event
            // larger than the limit (a task_complete with a long tool trace, a full done
            // snapshot) could never be sent to a client that reads everything.
            if (counted(current) > 0 && bytes > limit - counted(current)) {
                return Reservation.OVER_LIMIT;
            }
            if (pendingBytes.compareAndSet(current, current + bytes + (bytes << FIELD_BITS))) {
                return Reservation.RESERVED;
            }
        }
    }

    /**
     * Records that a {@link #reserve reserved} write's bytes are now in the node
     * budget. {@code false} when the stream closed in between: that close returned
     * only the bytes already in the budget, so the caller gives these back itself.
     */
    private boolean commit(long bytes) {
        while (true) {
            long current = pendingBytes.get();
            if (current < 0) {
                return false;
            }
            if (pendingBytes.compareAndSet(current, current - (bytes << FIELD_BITS))) {
                return true;
            }
        }
    }

    /** Whether the stream's byte accounting is closed. */
    private boolean accountingClosed() {
        return pendingBytes.get() < 0;
    }

    /** {@code "event: "} and its line break, plus the blank line ending a frame. */
    private static final int EVENT_FIELD_OVERHEAD = 9;
    /** {@code "data: "} and its line break, per data line. */
    private static final int DATA_LINE_OVERHEAD = 7;
    /** {@code ": "}, its line break and the blank line ending the frame. */
    private static final int COMMENT_OVERHEAD = 4;

    /**
     * An upper bound of the bytes one event puts on the wire: the UTF-8 size of its
     * name and of its (already padded) data, plus the SSE field names and line
     * breaks the serializer adds, one {@code data:} line per line of the payload.
     */
    static long frameBytes(String eventName, String paddedData) {
        String data = paddedData != null ? paddedData : "";
        long lines = 1;
        for (int i = 0, n = data.length(); i < n; i++) {
            if (data.charAt(i) == '\n') {
                lines++;
            }
        }
        // The line breaks are counted twice (in the payload and as line ends): an upper
        // bound, by one byte per line.
        return EVENT_FIELD_OVERHEAD + utf8Length(eventName) + utf8Length(data) + lines * DATA_LINE_OVERHEAD;
    }

    /** The wire size of a comment frame ({@code : text}). */
    static long commentBytes(String comment) {
        return COMMENT_OVERHEAD + utf8Length(comment);
    }

    /**
     * The UTF-8 size of {@code text}, without encoding it: one byte per ASCII char,
     * two below U+0800, four per surrogate pair, three otherwise. A lone surrogate,
     * written as a one-byte replacement, is over-counted, which keeps it a bound.
     */
    static long utf8Length(String text) {
        if (text == null) {
            return 0;
        }
        long bytes = 0;
        for (int i = 0, n = text.length(); i < n; i++) {
            char c = text.charAt(i);
            if (c < 0x80) {
                bytes++;
            } else if (c < 0x800) {
                bytes += 2;
            } else if (Character.isHighSurrogate(c) && i + 1 < n && Character.isLowSurrogate(text.charAt(i + 1))) {
                bytes += 4;
                i++;
            } else {
                bytes += 3;
            }
        }
        return bytes;
    }

    /**
     * Takes a {@link #commit committed} write's {@code bytes} off the unsent count;
     * {@code false} when the stream was closed meanwhile (its bytes already went
     * back to the node budget).
     */
    private boolean takePending(long bytes) {
        while (true) {
            long current = pendingBytes.get();
            if (current < 0) {
                return false;
            }
            if (pendingBytes.compareAndSet(current, current - bytes)) {
                return true;
            }
        }
    }

    /**
     * Undoes a {@link #reserve} whose bytes the node budget then refused. Nothing
     * to do once the stream is closed: the close returned only budgeted bytes, and
     * these never were.
     */
    private void unreserve(long bytes) {
        while (true) {
            long current = pendingBytes.get();
            if (current < 0) {
                return;
            }
            if (pendingBytes.compareAndSet(current, current - bytes - (bytes << FIELD_BITS))) {
                return;
            }
        }
    }

    /**
     * Returns what this stream holds in the node budget — at close, not when the
     * dead connection's writes eventually settle, so a closed slow stream stops
     * counting against every other stream at once. Bytes a write has counted here
     * but not yet reserved in the node budget are not returned: that write finds
     * the stream closed at {@link #commit} and gives them back itself, so the node
     * total is never under-counted in between.
     */
    private void returnPendingBytes() {
        long state = pendingBytes.getAndSet(CLOSED_MARK);
        if (state > 0) {
            long held = counted(state) - unbudgeted(state);
            if (held > 0) {
                streams.releasePendingBytes(held);
            }
        }
    }

    boolean isReleased() {
        return released.get();
    }

    /**
     * Writes one named event. Never blocks on the client. Returns {@code false}
     * when the event was not written: the client is gone, the stream is closed, or
     * the client fell so far behind that the stream was closed for backpressure.
     */
    boolean send(String eventName, String data) {
        if (released.get()) {
            // The client left before this stream's first event and the tick released
            // the slot (keepAliveTick): the turn's own first event is the moment its
            // cancel can no longer hit an earlier turn of the conversation.
            if (goneBeforeFirstEvent && !terminal.get()) {
                signalGone();
            }
            return false;
        }
        if (sink.isClosed()) {
            clientGone();
            return false;
        }
        String padded = RestAgentEngineStreaming.padDataLines(data);
        long bytes = frameBytes(eventName, padded);
        int events = pendingEvents.incrementAndGet();
        SseStreams.Limits limits = streams.limits();
        // The per-stream limits first, so a write this stream must refuse anyway never
        // sheds another stream from the node budget. The byte limit is taken atomically
        // (reserve) BEFORE the node budget: two writes racing for this stream's last
        // room cannot both pass, so the loser never reaches makeRoomFor and sheds
        // another stream for a write it is then refused. It bounds the backlog: with
        // nothing unsent, any single event is admitted (see reserve).
        if (events > limits.maxPendingEvents()) {
            pendingEvents.decrementAndGet();
            fellBehind(events - 1);
            return false;
        }
        Reservation reservation = reserve(bytes);
        if (reservation != Reservation.RESERVED) {
            pendingEvents.decrementAndGet();
            if (reservation == Reservation.OVER_LIMIT) {
                fellBehind(events - 1);
            } else if (reservation == Reservation.NODE_BUDGET) {
                // The node budget refuses this event, not a backlog of this client's:
                // close without cancelling the turn, which continues and is stored.
                LOGGER.infof("SSE %s: a %d-byte event is larger than the node-wide buffer budget — closing the stream; "
                        + "its turn continues and is stored", name, bytes);
                close(CloseReason.BACKPRESSURE);
            }
            return false;
        }
        if (!streams.reservePendingBytes(bytes)) {
            // A stream closed meanwhile sheds no one for a write it will not make.
            boolean closed = accountingClosed();
            // An event over the per-stream limit got this far only because its stream
            // had nothing unsent (see reserve). It takes the node budget as it stands:
            // shedding another stream returns at most that stream's share, which can be
            // far less than this write, so it never sheds one.
            boolean oversized = bytes > limits.maxPendingBytes();
            if (closed || oversized || !streams.makeRoomFor(this, bytes)) {
                pendingEvents.decrementAndGet();
                unreserve(bytes);
                if (!closed && oversized) {
                    LOGGER.infof("SSE %s: a %d-byte event does not fit what is left of the node-wide buffer budget — closing the stream; "
                            + "its turn continues and is stored", name, bytes);
                    close(CloseReason.BACKPRESSURE);
                } else if (!closed) {
                    // This stream is itself the largest holder of the spent node budget: it
                    // is shed, without cancelling its turn (see shedForNodeBudget).
                    shedForNodeBudget();
                }
                return false;
            }
        }
        if (!commit(bytes)) {
            // Closed between the two reservations: the close returned only what was in
            // the node budget, so this write's share goes back here.
            pendingEvents.decrementAndGet();
            streams.releasePendingBytes(bytes);
            return false;
        }
        boolean written = false;
        boolean queued = false;
        CompletionStage<?> stage = null;
        writeLock.lock();
        try {
            OutboundSseEvent event = sse.newEventBuilder().name(eventName).data(String.class, padded).build();
            List<HeldFrame> frames = held;
            if (frames != null) {
                // Stays counted as pending until openResponse writes it.
                frames.add(new HeldFrame(event, bytes));
                queued = true;
            } else {
                stage = sink.send(event);
            }
            written = true;
            long now = clock.millis();
            lastWriteMillis = now;
            lastEventMillis = now;
            eventSent = true;
        } catch (RuntimeException e) {
            // RESTEasy Reactive throws IllegalStateException when the sink closed
            // between the check and the write. Any other failure (a broken payload)
            // is not a disconnect and must not cancel a turn whose client still reads.
            LOGGER.debugf("Failed to send SSE event '%s' on %s: %s", eventName, name, e.getMessage());
        } finally {
            writeLock.unlock();
        }
        if (!queued) {
            settleWhenWritten(stage, bytes);
        }
        if (!written) {
            if (sink.isClosed()) {
                clientGone();
            }
            return false;
        }
        if ("token".equals(eventName) && firstTokenSeen.compareAndSet(false, true)) {
            streams.recordFirstToken(kind, System.nanoTime() - openedNanos);
        }
        return true;
    }

    /**
     * {@link #send} of a payload serialized by Jackson; an unserializable payload
     * sends {@code {}}.
     */
    boolean sendJson(String eventName, Object payload) {
        String data;
        try {
            data = MAPPER.writeValueAsString(payload);
        } catch (Exception e) {
            LOGGER.warnf("Failed to serialize '%s' event payload: %s", eventName, e.getMessage());
            data = "{}";
        }
        return send(eventName, data);
    }

    /**
     * Releases the pending count when the sink finished the write. A sink that
     * returns no stage (some test doubles) counts as written at once.
     */
    private void settleWhenWritten(CompletionStage<?> stage, long bytes) {
        if (stage == null) {
            settle(bytes);
            return;
        }
        stage.whenComplete((_, failure) -> {
            settle(bytes);
            if (failure != null) {
                try {
                    if (sink.isClosed()) {
                        clientGone();
                    }
                } catch (Throwable t) {
                    close(CloseReason.FAILED);
                }
            }
        });
    }

    private void settle(long bytes) {
        pendingEvents.decrementAndGet();
        if (takePending(bytes)) {
            streams.releasePendingBytes(bytes);
        }
    }

    private void fellBehind(int events) {
        LOGGER.infof("SSE %s: the client fell behind (%d events / %d bytes unsent) — closing the stream instead of buffering more", name,
                events, pendingBytes());
        overflow();
    }

    private void overflow() {
        boolean beforeTerminal = !terminal.get();
        // Only if this path closed the stream: one that node-budget shedding already
        // closed must let its turn finish.
        if (close(CloseReason.BACKPRESSURE) && beforeTerminal) {
            signalGone();
        }
    }

    /**
     * The client is no longer reading. Signals the endpoint once, off this thread —
     * and only when this call is the one that closed the stream: a send that saw
     * the sink closed by node-budget shedding must not cancel the turn shedding
     * lets finish.
     */
    void clientGone() {
        boolean beforeTerminal = !terminal.get();
        if (close(beforeTerminal ? CloseReason.CLIENT_GONE : CloseReason.COMPLETED) && beforeTerminal) {
            signalGone();
        }
    }

    /**
     * Hands the endpoint's disconnect handling to the shared executor — once, and
     * only for a stream that had not reached its terminal frame.
     */
    private void signalGone() {
        if (!goneSignalled.compareAndSet(false, true)) {
            return;
        }
        Runnable now = onClientGoneNow;
        if (now != null) {
            try {
                now.run();
            } catch (Throwable t) {
                LOGGER.debugf("Immediate disconnect handling of %s failed: %s", name, t.getMessage());
            }
        }
        if (onClientGone != null) {
            streams.clientGoneExecutor().execute(onClientGone);
        }
    }

    /**
     * Ends this stream because the node-wide buffer budget is spent and it holds
     * the most of it: closed like a reader that fell behind, but its turn is NOT
     * cancelled — the budget is a property of the node, not a verdict on this
     * client, and the turn finishes and is stored as usual.
     */
    void shedForNodeBudget() {
        LOGGER.infof("SSE %s: holds the most unsent data (%d bytes) while the node-wide buffer budget is spent — closing it; "
                + "its turn continues and is stored", name, pendingBytes());
        close(CloseReason.BACKPRESSURE);
    }

    /**
     * The scheduled tick: one stream's failure — a sink that throws from
     * {@code isClosed()} or {@code send}, say — ends that stream properly
     * (released, counted) instead of silently leaving it without keep-alive,
     * backstop and disconnect detection; the shared ticker thread never sees it.
     */
    void safeTick() {
        try {
            keepAliveTick();
        } catch (Throwable t) {
            LOGGER.debugf("SSE tick of %s failed; closing the stream: %s", name, t.getMessage());
            close(CloseReason.FAILED);
        }
    }

    /**
     * Ends the stream with one last event — the node is shutting down — unless it
     * already delivered its terminal frame.
     */
    void shutdown(String eventName, String errorEventData) {
        if (!terminal.compareAndSet(false, true)) {
            // Another path claimed the terminal frame and closes the stream once it has
            // written it; closing here could cut that frame off.
            return;
        }
        try {
            send(eventName, errorEventData);
        } catch (Throwable t) {
            LOGGER.debugf("Shutdown event of %s failed: %s", name, t.getMessage());
        } finally {
            close(CloseReason.FAILED);
        }
    }

    void keepAliveTick() {
        if (released.get() || terminal.get()) {
            stopTick();
            return;
        }
        long now = clock.millis();
        if (backstopMillis > 0 && eventSent && now - lastEventMillis > backstopMillis) {
            // The error frame is a non-blocking send like any other, so it is written
            // from the tick itself; the turn was already abandoned by the watchdog. But
            // only with the write lock in hand (the send re-enters it): a producer that
            // holds it must not stall the shared ticker, so the timeout waits for the
            // next tick — and is checked again then, since that write may have been one.
            if (!writeLock.tryLock()) {
                return;
            }
            boolean claimed = false;
            try {
                if (now - lastEventMillis <= backstopMillis) {
                    return;
                }
                // A path that already claimed the terminal frame writes it and closes; the
                // backstop then leaves the stream alone.
                claimed = terminal.compareAndSet(false, true);
                if (claimed && onBackstop != null) {
                    try {
                        onBackstop.run();
                    } catch (RuntimeException e) {
                        LOGGER.debugf("Backstop event of %s failed: %s", name, e.getMessage());
                    }
                }
            } finally {
                writeLock.unlock();
                if (claimed) {
                    close(CloseReason.IDLE_TIMEOUT);
                }
            }
            return;
        }
        if (now - lastWriteMillis < keepAliveMillis) {
            return;
        }
        if (sink.isClosed()) {
            stopTick();
            // Before the stream's first own event the turn may still be queued behind
            // another turn of the same conversation: a cancel now would hit that turn.
            // So the stream is closed and its slot released, but nothing is cancelled; a
            // silent or queued turn no longer keeps the slot of a client that is gone.
            if (eventSent) {
                clientGone();
            } else if (close(CloseReason.CLIENT_GONE)) {
                // The turn's own first send signals the disconnect (see send).
                goneBeforeFirstEvent = true;
            }
            return;
        }
        // tryLock: a write in progress already keeps the connection warm, and a
        // stalled stream must never hold up the shared tick thread.
        if (!writeLock.tryLock()) {
            return;
        }
        CompletionStage<?> stage = null;
        long bytes = commentBytes(KEEPALIVE_COMMENT);
        boolean counted = false;
        boolean stalled = false;
        try {
            if (pendingEvents.incrementAndGet() > streams.limits().maxPendingEvents()) {
                // A silent stream whose client stopped reading: no send() will ever find
                // it over the bound, so the tick ends it at the bound.
                pendingEvents.decrementAndGet();
                stalled = true;
                return;
            }
            // The same reservation as a data event: a heartbeat never takes a stream past
            // its own byte limit either.
            Reservation reservation = reserve(bytes);
            if (reservation != Reservation.RESERVED) {
                pendingEvents.decrementAndGet();
                stalled = reservation == Reservation.OVER_LIMIT;
                return;
            }
            if (!streams.reservePendingBytes(bytes)) {
                // The node budget is spent: skip this heartbeat (the next tick retries).
                // A keep-alive frame is released from the budget when it settles, so it
                // must be reserved in it too.
                pendingEvents.decrementAndGet();
                unreserve(bytes);
                return;
            }
            if (!commit(bytes)) {
                pendingEvents.decrementAndGet();
                streams.releasePendingBytes(bytes);
                return;
            }
            counted = true;
            stage = sink.send(sse.newEventBuilder().comment(KEEPALIVE_COMMENT).build());
            lastWriteMillis = clock.millis();
        } catch (RuntimeException e) {
            LOGGER.debugf("Failed to send SSE keep-alive on %s: %s", name, e.getMessage());
        } finally {
            writeLock.unlock();
            if (stalled) {
                LOGGER.infof("SSE %s: %d events unsent on a silent stream — the client stopped reading; closing it", name,
                        pendingEvents.get());
                if (eventSent) {
                    overflow();
                } else {
                    // Before the stream's first own event its turn may still be queued
                    // behind another turn of the conversation: close, but cancel nothing
                    // yet — the turn's own first send signals the disconnect (see send),
                    // as for a client that left before the first event.
                    if (close(CloseReason.BACKPRESSURE)) {
                        goneBeforeFirstEvent = true;
                    }
                }
            }
        }
        if (counted) {
            settleWhenWritten(stage, bytes);
        }
        if (sink.isClosed() && eventSent) {
            clientGone();
        }
    }

    private void stopTick() {
        ScheduledFuture<?> future = tick;
        if (future != null) {
            future.cancel(false);
        }
    }

    /**
     * Frees the registry slot of a stream that was refused before it wrote
     * anything, without closing the sink: the endpoint answers a plain HTTP error
     * on it. Frames a held stream collected are dropped. A response that was
     * already opened can carry no HTTP error, so its stream is closed instead.
     */
    void releaseUnused() {
        if (responseOpened) {
            close(CloseReason.FAILED);
            return;
        }
        if (!released.compareAndSet(false, true)) {
            return;
        }
        stopTick();
        returnPendingBytes();
        streams.release(this, kind, CloseReason.REFUSED);
    }

    /**
     * Ends the stream: stops its tick, frees its registry slot and closes the sink
     * — exactly once, whoever calls it first. Safe from any thread and from inside
     * a send.
     */
    /**
     * Closes the stream and releases its slot, once.
     *
     * @return whether this call closed it ({@code false} when another path already
     *         had)
     */
    boolean close(CloseReason reason) {
        if (!released.compareAndSet(false, true)) {
            return false;
        }
        try {
            stopTick();
            if (!deferSinkClose(reason)) {
                closeSink();
            }
        } catch (Throwable t) {
            // Whatever the sink throws, the slot below is released.
            LOGGER.debugf("Error closing SSE sink of %s: %s", name, t.getMessage());
        } finally {
            returnPendingBytes();
            streams.release(this, kind, reason);
        }
        return true;
    }

    /**
     * Closing a sink writes the response head too, so a held stream leaves it to
     * {@link #openResponse()}. Its frames are kept only for a stream that ended of
     * itself: one closed for a vanished or slow client frees them at once.
     */
    private boolean deferSinkClose(CloseReason reason) {
        if (held == null) {
            return false;
        }
        writeLock.lock();
        try {
            List<HeldFrame> frames = held;
            if (frames == null) {
                return false;
            }
            if (reason != CloseReason.COMPLETED && reason != CloseReason.FAILED) {
                frames.clear();
            }
            sinkCloseDeferred = true;
            return true;
        } finally {
            writeLock.unlock();
        }
    }

    private void closeSink() {
        try {
            if (!sink.isClosed()) {
                sink.close();
            }
        } catch (Throwable t) {
            LOGGER.debugf("Error closing SSE sink of %s: %s", name, t.getMessage());
        }
    }
}
