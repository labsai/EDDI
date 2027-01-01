/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import io.quarkus.runtime.ShutdownDelayInitiatedEvent;
import io.quarkus.runtime.ShutdownEvent;
import jakarta.enterprise.inject.Vetoed;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Thousands of simulated streams through the shared SSE transport
 * ({@link SseStreams}, {@link SseChannel}), without sockets: fast readers,
 * readers that stall (their writes never complete), clients that vanish
 * mid-stream, and clients that never read at all. Clock and scheduler are
 * driven by hand, so nothing depends on wall time.
 */
@DisplayName("SSE transport under load")
class SseChannelLoadTest {

    private static final int STREAMS = 4_000;
    private static final int TOKENS = 200;
    private static final int MAX_PENDING_EVENTS = 64;
    private static final long KEEPALIVE_SECONDS = 15;

    private SseStreams streams;
    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final List<Runnable> ticks = new ArrayList<>();
    private final AtomicInteger liveTicks = new AtomicInteger();
    private final List<Runnable> goneTasks = new ArrayList<>();
    private final FakeSse sse = new FakeSse();

    @BeforeEach
    void setUp() {
        streams = new SseStreams(STREAMS + 10, MAX_PENDING_EVENTS, 1_000_000L, null);
        streams.shutdown();
        streams.clock = now::get;
        streams.clientGoneExecutor = goneTasks::add;
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            ticks.add(invocation.getArgument(0));
            liveTicks.incrementAndGet();
            ScheduledFuture<?> future = mock(ScheduledFuture.class);
            AtomicBoolean cancelled = new AtomicBoolean();
            doAnswer(c -> {
                if (cancelled.compareAndSet(false, true)) {
                    liveTicks.decrementAndGet();
                }
                return true;
            }).when(future).cancel(anyBoolean());
            return future;
        }).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());
        streams.scheduler = scheduler;
    }

    private SseChannel open(SseEventSink sink, Runnable onGone) {
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, KEEPALIVE_SECONDS, 0, onGone, null);
        channel.startKeepAlive();
        return channel;
    }

    @Test
    @DisplayName("thousands of streams: bounded buffers, no stream held up by another, nothing left behind")
    void thousandsOfStreams() {
        List<FakeSse.Sink> sinks = new ArrayList<>();
        List<SseChannel> channels = new ArrayList<>();
        var goneCalls = new AtomicInteger();
        for (int i = 0; i < STREAMS; i++) {
            // i % 4 — 0: healthy, 1: stalls, 2: leaves mid-stream, 3: never reads
            var sink = new FakeSse.Sink(i % 4 == 1 || i % 4 == 3);
            sinks.add(sink);
            channels.add(open(sink, goneCalls::incrementAndGet));
        }
        assertEquals(STREAMS, streams.active(SseStreams.Kind.AGENT));

        int maxPending = 0;
        for (int token = 0; token < TOKENS; token++) {
            for (int i = 0; i < STREAMS; i++) {
                if (i % 4 == 2 && token == TOKENS / 2) {
                    sinks.get(i).close();
                }
                channels.get(i).send("token", "t" + token);
                maxPending = Math.max(maxPending, channels.get(i).pendingEvents());
            }
        }
        assertTrue(maxPending <= MAX_PENDING_EVENTS, "no stream ever buffered more than the limit: " + maxPending);

        // Every healthy stream got every token: the stalled ones held up nobody.
        for (int i = 0; i < STREAMS; i += 4) {
            assertEquals(TOKENS, sinks.get(i).count("token"), "healthy stream " + i);
            assertFalse(channels.get(i).isReleased());
        }
        // Clients that stopped reading were cut off at the limit, not buffered further.
        for (int i = 1; i < STREAMS; i += 2) {
            assertTrue(channels.get(i).isReleased(), "slow stream " + i + " is closed for backpressure");
            assertEquals(MAX_PENDING_EVENTS, sinks.get(i).written());
        }

        // A heartbeat round after a silent interval reaches every live stream.
        now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
        List.copyOf(ticks).forEach(Runnable::run);
        for (int i = 0; i < STREAMS; i += 4) {
            assertEquals(1, sinks.get(i).comments(), "healthy stream " + i + " got its heartbeat");
        }

        for (int i = 0; i < STREAMS; i += 4) {
            channels.get(i).markTerminal();
            channels.get(i).send("done", "{}");
            channels.get(i).close(SseChannel.CloseReason.COMPLETED);
        }
        goneTasks.forEach(Runnable::run);

        assertEquals(0, streams.totalActive(), "every stream released its slot");
        assertTrue(streams.openChannels().isEmpty());
        assertEquals(0, liveTicks.get(), "every stream's tick was cancelled");
        assertEquals(STREAMS / 4 * 3, goneCalls.get(), "every stream that lost its client was reported, once");
    }

    @Test
    @DisplayName("a stream whose write is stuck never delays another stream's heartbeat or tokens")
    void stuckWriteDoesNotBlockOthers() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        SseEventSink stuck = new SseEventSink() {
            @Override
            public boolean isClosed() {
                return false;
            }

            @Override
            public CompletionStage<?> send(OutboundSseEvent event) {
                entered.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return CompletableFuture.completedFuture(null);
            }

            @Override
            public void close() {
            }
        };
        var stuckChannel = open(stuck, null);
        var healthySink = new FakeSse.Sink(false);
        var healthy = open(healthySink, null);
        var writer = Thread.ofVirtual().start(() -> stuckChannel.send("token", "x"));
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));

            // The shared tick thread runs every stream's tick in turn: the stuck one
            // must return at once (tryLock), so the healthy one gets its heartbeat.
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> List.copyOf(ticks).forEach(Runnable::run));
            healthy.send("token", "y");

            assertEquals(1, healthySink.comments());
            assertEquals(1, healthySink.count("token"));
        } finally {
            release.countDown();
            writer.join();
        }
        stuckChannel.close(SseChannel.CloseReason.COMPLETED);
        healthy.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(0, streams.totalActive());
    }

    @Test
    @DisplayName("every terminal path releases the stream exactly once")
    void everyTerminalPathCleansUp() {
        var paths = EnumSet.allOf(SseChannel.CloseReason.class);
        for (var reason : paths) {
            var sink = new FakeSse.Sink(false);
            var channel = open(sink, null);
            channel.close(reason);
            channel.close(reason);
            channel.close(SseChannel.CloseReason.FAILED);
            assertTrue(sink.isClosed(), reason + " closes the sink");
        }
        // A client that left, noticed by a send and by the tick.
        var gone = new FakeSse.Sink(false);
        var goneChannel = open(gone, null);
        goneChannel.send("token", "a");
        gone.close();
        goneChannel.send("token", "b");
        now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
        List.copyOf(ticks).forEach(Runnable::run);
        // A listener that throws while the stream ends.
        var throwing = open(new FakeSse.Sink(false), () -> {
            throw new IllegalStateException("listener failed");
        });
        throwing.send("token", "a");
        throwing.clientGone();
        assertThrows(IllegalStateException.class, () -> goneTasks.forEach(Runnable::run));

        assertEquals(0, streams.totalActive());
        assertTrue(streams.openChannels().isEmpty());
        assertEquals(0, liveTicks.get());
    }

    @Test
    @DisplayName("the node refuses a stream over its cap with 503 and Retry-After, before touching the sink")
    void capacityIsBounded() {
        var capped = new SseStreams(2, MAX_PENDING_EVENTS, 1_000_000L, null);
        capped.shutdown();
        capped.scheduler = streams.scheduler;
        var first = capped.open(SseStreams.Kind.AGENT, "a", new FakeSse.Sink(false), sse, 0, 0, null, null);
        capped.open(SseStreams.Kind.GROUP, "b", new FakeSse.Sink(false), sse, 0, 0, null, null);
        var refusedSink = new FakeSse.Sink(false);

        var refused = assertThrows(WebApplicationException.class,
                () -> capped.open(SseStreams.Kind.AGENT, "c", refusedSink, sse, 0, 0, null, null));

        assertEquals(503, refused.getResponse().getStatus());
        int retryAfter;
        try {
            retryAfter = Integer.parseInt(String.valueOf(refused.getResponse().getHeaders().getFirst("Retry-After")));
        } catch (NumberFormatException e) {
            throw new AssertionError("Retry-After is not a number", e);
        }
        assertTrue(retryAfter >= SseStreams.RETRY_AFTER_MIN_SECONDS
                && retryAfter < SseStreams.RETRY_AFTER_MIN_SECONDS + SseStreams.RETRY_AFTER_SPREAD_SECONDS,
                "Retry-After is spread so refused clients do not return together: " + retryAfter);
        assertEquals(0, refusedSink.written());
        first.close(SseChannel.CloseReason.COMPLETED);
        capped.open(SseStreams.Kind.AGENT, "d", new FakeSse.Sink(false), sse, 0, 0, null, null);
        assertEquals(2, capped.totalActive());

        // /v1 and A2A streams count against the same cap, through a slot.
        assertThrows(WebApplicationException.class, () -> capped.acquireSlot(SseStreams.Kind.OPENAI, 0));
    }

    @Test
    @DisplayName("a kind with its own cap is refused at that cap, gives the node-wide capacity back, and frees it on release")
    void kindCapIsBounded() {
        var first = streams.acquireSlot(SseStreams.Kind.A2A, 0, 2);
        streams.acquireSlot(SseStreams.Kind.A2A, 0, 2);

        var refused = assertThrows(WebApplicationException.class, () -> streams.acquireSlot(SseStreams.Kind.A2A, 0, 2));

        assertEquals(503, refused.getResponse().getStatus());
        assertEquals(2, streams.active(SseStreams.Kind.A2A));
        assertEquals(2, streams.totalActive(), "the refused slot took nothing of the node-wide cap");
        // Other kinds still open: the cap is the kind's own.
        streams.acquireSlot(SseStreams.Kind.OPENAI, 0).releaseCompleted();
        first.bodyStarted();
        first.releaseCompleted();
        streams.acquireSlot(SseStreams.Kind.A2A, 0, 2);
        assertEquals(2, streams.active(SseStreams.Kind.A2A));
    }

    @Test
    @DisplayName("S7: a /v1 or A2A slot is released once, by its owner or by the leak guard of a body that never ran")
    void slotsAreReleasedOnce() {
        List<Runnable> guards = new ArrayList<>();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            guards.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any());
        streams.scheduler = scheduler;

        var owned = streams.acquireSlot(SseStreams.Kind.OPENAI, 1_000);
        var orphaned = streams.acquireSlot(SseStreams.Kind.A2A, 1_000);
        assertEquals(1, streams.active(SseStreams.Kind.OPENAI));
        assertEquals(1, streams.active(SseStreams.Kind.A2A));

        owned.bodyStarted();
        owned.releaseCompleted();
        owned.releaseFailed();
        guards.forEach(Runnable::run); // the orphan's guard fires; the owned one's would be a no-op
        orphaned.releaseFailed();

        assertTrue(owned.isReleased());
        assertTrue(orphaned.isReleased());
        assertEquals(0, streams.totalActive());
        assertEquals(0, streams.active(SseStreams.Kind.OPENAI));
        assertEquals(0, streams.active(SseStreams.Kind.A2A));
    }

    @Test
    @DisplayName("the shared tick survives a sink that throws: that stream ends, every other keeps its heartbeat")
    void tickSurvivesAThrowingSink() {
        var broken = new AtomicBoolean();
        SseEventSink throwing = new FakeSse.Sink(false) {
            @Override
            public boolean isClosed() {
                if (broken.get()) {
                    throw new IllegalStateException("connection state unreadable");
                }
                return super.isClosed();
            }
        };
        var bad = open(throwing, null);
        bad.send("token", "a");
        var healthySink = new FakeSse.Sink(false);
        var healthy = open(healthySink, null);
        healthy.send("token", "a");
        broken.set(true);

        for (int round = 1; round <= 3; round++) {
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
            // Each tick is what the shared ticker thread runs; none may throw.
            for (Runnable tick : List.copyOf(ticks)) {
                tick.run();
            }
            assertEquals(round, healthySink.comments(), "the healthy stream got heartbeat " + round);
        }

        assertTrue(bad.isReleased(), "the stream whose sink threw was ended and released");
        assertFalse(healthy.isReleased());
        healthy.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(0, streams.totalActive());
    }

    @Test
    @DisplayName("S6: on shutdown every open stream gets a non-retryable server_shutdown error, then ends")
    void shutdownAnnouncesItself() {
        List<FakeSse.Sink> sinks = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            var sink = new FakeSse.Sink(false);
            sinks.add(sink);
            open(sink, null).send("token", "a");
        }
        var finished = new FakeSse.Sink(false);
        var done = open(finished, null);
        done.markTerminal();
        done.send("done", "{}");
        // The claimant of the terminal frame closes its own stream.
        done.close(SseChannel.CloseReason.COMPLETED);
        var groupSink = new FakeSse.Sink(false);
        streams.open(SseStreams.Kind.GROUP, "group", groupSink, sse, KEEPALIVE_SECONDS, 0, null, null).send("group_start", "{}");

        streams.shutdown();

        for (var sink : sinks) {
            assertEquals(1, sink.count("error"));
            String data = String.valueOf(sink.events.getLast().data());
            assertTrue(data.contains("\"code\":\"" + SseStreams.SERVER_SHUTDOWN_CODE + "\""), data);
            // M2: the runtime lets in-flight turns finish, so the turn may still be stored.
            assertTrue(data.contains("\"retryable\":false"), data);
            assertTrue(sink.isClosed());
        }
        String groupData = String.valueOf(groupSink.events.getLast().data());
        // The group stream is the request that started the discussion: sending it
        // again could start a second one, so it is not retryable either.
        assertTrue(groupData.contains("\"retryable\":false"), "resending could repeat the discussion: " + groupData);
        // A group client listens for group_error, not error; the payload carries its
        // error field.
        assertEquals(1, groupSink.count("group_error"));
        assertEquals(0, groupSink.count("error"));
        assertTrue(groupData.contains("\"error\":"), groupData);
        assertEquals(0, finished.count("error"), "a stream that already delivered its end gets nothing more");
        assertEquals(0, streams.totalActive());
    }

    @Test
    @DisplayName("the shutdown event is sent on Quarkus' pre-shutdown event, while HTTP still writes; the later hooks add nothing")
    void shutdownIsAnnouncedOnThePreShutdownEvent() {
        var sink = new FakeSse.Sink(false);
        open(sink, null).send("token", "a");

        streams.onShutdownInitiated(new ShutdownDelayInitiatedEvent());

        assertEquals(1, sink.count("error"));
        assertTrue(sink.isClosed());
        assertEquals(0, streams.totalActive());
        streams.onShutdown(new ShutdownEvent());
        streams.shutdown();
        assertEquals(1, sink.count("error"), "one shutdown event per stream");
    }

    @Test
    @DisplayName("a stream whose access check is still running is not announced: a 403 can still be answered")
    void aStreamNotYetAdmittedIsNotAnnounced() {
        var pending = new FakeSse.Sink(false);
        streams.open(SseStreams.Kind.GROUP, "pending", pending, sse, KEEPALIVE_SECONDS, 0, null, null);
        var admitted = new FakeSse.Sink(false);
        // Keep-alive off: the stream is admitted all the same.
        streams.open(SseStreams.Kind.GROUP, "admitted", admitted, sse, 0, 0, null, null).startKeepAlive();

        streams.onShutdownInitiated(new ShutdownDelayInitiatedEvent());

        assertTrue(pending.events.isEmpty(), "nothing may commit the response before the check answered");
        assertFalse(pending.isClosed());
        assertEquals(1, admitted.count("group_error"));

        streams.onShutdown(new ShutdownEvent());
        assertTrue(pending.isClosed(), "the later hook ends what is still open");
        assertEquals(0, streams.totalActive());
    }

    @Test
    @DisplayName("S1: a stream has exactly one terminal claim")
    void oneTerminalClaim() {
        var sink = new FakeSse.Sink(false);
        var channel = open(sink, null);

        assertTrue(channel.tryMarkTerminal());
        assertFalse(channel.tryMarkTerminal());
        // A shutdown that comes second adds no second terminal event, and does not
        // close either: the claimant is between its claim and its frame.
        streams.shutdown();
        assertEquals(0, sink.count("error"));
        assertFalse(channel.isReleased(), "the claimant owns the close");

        assertTrue(channel.send("done", "{}"), "the claimant's terminal frame still goes out");
        channel.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(1, sink.count("done"));
        assertTrue(channel.isReleased());
    }

    @Test
    @DisplayName("M1: keep-alives on thousands of silent streams leave the node-wide byte budget exactly where it was")
    void keepAlivesDoNotDriftTheNodeBudget() {
        List<SseChannel> channels = new ArrayList<>();
        for (int i = 0; i < 1_000; i++) {
            var channel = open(new FakeSse.Sink(false), null);
            channel.send("token", "x");
            channels.add(channel);
        }
        assertEquals(0L, streams.pendingBytesTotal());

        for (int round = 0; round < 20; round++) {
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
            List.copyOf(ticks).forEach(Runnable::run);
        }

        assertEquals(0L, streams.pendingBytesTotal(), "every keep-alive reserved what it released");
        channels.forEach(c -> c.close(SseChannel.CloseReason.COMPLETED));
    }

    @Test
    @DisplayName("M1: a keep-alive on a stalled stream holds its bytes in the node budget until it is written, then returns them")
    void stalledKeepAlivesAreReservedThenReleased() {
        var sink = new FakeSse.Sink(true);
        var channel = open(sink, null);
        channel.send("token", "x");

        for (int round = 0; round < 3; round++) {
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
            List.copyOf(ticks).forEach(Runnable::run);
        }
        long held = streams.pendingBytesTotal();
        assertEquals(channel.pendingBytes(), held, "the node budget holds exactly the stream's unsent bytes");
        assertTrue(held > 0);

        sink.unfinished.forEach(stage -> stage.complete(null));
        assertEquals(0L, streams.pendingBytesTotal());
        channel.close(SseChannel.CloseReason.COMPLETED);
    }

    @Test
    @DisplayName("an event larger than max-pending-bytes is sent on a stream with nothing unsent; the bound applies to the backlog behind it")
    void oversizedEventOnAnIdleStreamIsSent() {
        var bounded = new SseStreams(100, 1_000, 1_000L, 1_000_000L, 1, null);
        bounded.shutdown();
        bounded.scheduler = streams.scheduler;
        bounded.clientGoneExecutor = goneTasks::add;
        var gone = new AtomicInteger();
        var sink = new FakeSse.Sink(true);
        var channel = bounded.open(SseStreams.Kind.AGENT, "big", sink, sse, 0, 0, gone::incrementAndGet, null);

        assertTrue(channel.send("task_complete", "x".repeat(5_000)), "one event over the bound is not backpressure");
        assertFalse(channel.isReleased());
        assertTrue(channel.tryMarkTerminal());
        assertFalse(channel.send("done", "y".repeat(2_000)), "a second large event behind an unsent one is over the backlog bound");
        goneTasks.forEach(Runnable::run);
        assertTrue(channel.isReleased());
        assertEquals(0, gone.get(), "past the terminal claim a backpressure close cancels nothing");

        var reader = new FakeSse.Sink(false);
        var fast = bounded.open(SseStreams.Kind.AGENT, "fast", reader, sse, 0, 0, gone::incrementAndGet, null);
        assertTrue(fast.send("task_complete", "x".repeat(5_000)));
        assertTrue(fast.send("done", "y".repeat(5_000)), "a client that reads each event gets every one, however large");
        assertFalse(fast.isReleased());
        fast.close(SseChannel.CloseReason.COMPLETED);
    }

    @Test
    @DisplayName("an event larger than the whole node budget closes the stream without cancelling its still-running turn")
    void nodeBudgetRefusalDoesNotCancelTheTurn() {
        var budgeted = new SseStreams(100, 1_000, 1_000L, 600L, 1, null);
        budgeted.shutdown();
        budgeted.scheduler = streams.scheduler;
        budgeted.clientGoneExecutor = goneTasks::add;
        var gone = new AtomicInteger();
        var channel = budgeted.open(SseStreams.Kind.AGENT, "tight", new FakeSse.Sink(false), sse, 0, 0, gone::incrementAndGet, null);

        assertFalse(channel.send("task_complete", "x".repeat(700)), "larger than the node budget, though the stream has nothing unsent");
        goneTasks.forEach(Runnable::run);

        assertTrue(channel.isReleased());
        assertEquals(0, gone.get(), "the node budget refused the event, the client did not fall behind: the turn is not cancelled");
        assertEquals(0L, budgeted.pendingBytesTotal());
    }

    @Test
    @DisplayName("an event over max-pending-bytes takes the node budget as it stands: it sheds no other stream, and one larger than the budget is refused")
    void oversizedEventNeverShedsAnotherStream() {
        var budgeted = new SseStreams(100, 1_000, 300L, 600L, 1, null);
        budgeted.shutdown();
        budgeted.scheduler = streams.scheduler;
        budgeted.clientGoneExecutor = goneTasks::add;
        var hogGone = new AtomicInteger();
        var bigGone = new AtomicInteger();
        var hogSink = new FakeSse.Sink(true);
        var hog = budgeted.open(SseStreams.Kind.AGENT, "hog", hogSink, sse, 0, 0, hogGone::incrementAndGet, null);
        // 9 frames of 32 bytes on the wire, within the hog's own 300, none of it read.
        for (int i = 0; i < 9; i++) {
            hog.send("token", "0123456789");
        }
        assertEquals(288L, budgeted.pendingBytesTotal());

        var big = budgeted.open(SseStreams.Kind.AGENT, "big", new FakeSse.Sink(false), sse, 0, 0, bigGone::incrementAndGet, null);
        assertFalse(big.send("task_complete", "x".repeat(400)), "it does not fit what is left of the node budget");
        goneTasks.forEach(Runnable::run);

        assertFalse(hog.isReleased(), "no other stream is shed for an event over the per-stream bound");
        assertTrue(big.isReleased());
        assertEquals(0, bigGone.get(), "a budget close never cancels the turn");
        assertEquals(0, hogGone.get());
        assertEquals(288L, budgeted.pendingBytesTotal());

        hogSink.unfinished.forEach(stage -> stage.complete(null));
        hog.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(0L, budgeted.pendingBytesTotal());
        var fits = budgeted.open(SseStreams.Kind.AGENT, "fits", new FakeSse.Sink(false), sse, 0, 0, bigGone::incrementAndGet, null);
        assertTrue(fits.send("task_complete", "x".repeat(400)), "with the budget free, the same event is sent");
        assertFalse(fits.send("done", "y".repeat(700)), "an event larger than the whole node budget is refused");
        assertEquals(0L, budgeted.pendingBytesTotal());
    }

    @Test
    @DisplayName("S5: a silent stream whose client stopped reading is closed by the tick at its bound, and its turn cancelled once")
    void stalledSilentStreamIsClosedAtItsBound() {
        var sink = new FakeSse.Sink(true);
        var gone = new AtomicInteger();
        var channel = open(sink, gone::incrementAndGet);
        channel.send("token", "x");

        for (int round = 0; round < MAX_PENDING_EVENTS + 5; round++) {
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
            List.copyOf(ticks).forEach(Runnable::run);
        }
        goneTasks.forEach(Runnable::run);

        assertTrue(channel.isReleased(), "closed for backpressure, not held forever");
        assertEquals(MAX_PENDING_EVENTS, sink.written(), "never more than the bound handed to the connection");
        assertEquals(1, gone.get());
        assertEquals(0, streams.totalActive());
    }

    @Test
    @DisplayName("S6: a spent node budget sheds the stream holding the most, without cancelling its turn; the writer goes on")
    void nodeBudgetShedsTheLargestHolder() {
        var budgeted = new SseStreams(100, 1_000, 1_000_000L, 600L, 1, null);
        budgeted.shutdown();
        budgeted.scheduler = streams.scheduler;
        budgeted.clientGoneExecutor = goneTasks::add;
        var hogGone = new AtomicInteger();
        var writerGone = new AtomicInteger();
        var hogSink = new FakeSse.Sink(true);
        var hog = budgeted.open(SseStreams.Kind.AGENT, "hog", hogSink, sse, 0, 0, hogGone::incrementAndGet, null);
        var writerSink = new FakeSse.Sink(false);
        var writer = budgeted.open(SseStreams.Kind.AGENT, "writer", writerSink, sse, 0, 0, writerGone::incrementAndGet, null);
        // 18 frames of 32 bytes on the wire (UTF-8 plus SSE framing) = 576 of the 600
        // the
        // node may hold, none of it read by its client.
        for (int i = 0; i < 18; i++) {
            hog.send("token", "0123456789");
        }
        assertEquals(576L, budgeted.pendingBytesTotal());

        assertTrue(writer.send("token", "x".repeat(50)), "the healthy writer is not the one kicked");
        goneTasks.forEach(Runnable::run);

        assertTrue(hog.isReleased(), "the largest holder is shed");
        assertFalse(writer.isReleased());
        assertEquals(0, hogGone.get(), "a budget kick never cancels the turn");
        assertEquals(0, writerGone.get());
        assertEquals(0L, budgeted.pendingBytesTotal(), "the shed stream's bytes go back at once, not when its dead writes settle");
        hogSink.unfinished.forEach(stage -> stage.complete(null));
        writer.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(0L, budgeted.pendingBytesTotal());
        assertEquals(0, budgeted.totalActive());
    }

    @Test
    @DisplayName("S6b: two writes racing for a stream's last room never shed another stream for the one its own limit refuses")
    void racingWritesAtTheStreamLimitShedNoOne() throws Exception {
        long frame = SseChannel.frameBytes("token", " 0123456789");
        for (int round = 0; round < 300; round++) {
            // Per stream: 2 frames. Node: 4 frames. The hog holds 2, the writer 1: the
            // node has room for exactly the one write the writer's own limit allows.
            var budgeted = new SseStreams(100, 1_000, frame * 2, frame * 4, 1, null);
            budgeted.shutdown();
            budgeted.scheduler = streams.scheduler;
            budgeted.clientGoneExecutor = goneTasks::add;
            var hog = budgeted.open(SseStreams.Kind.AGENT, "hog", new FakeSse.Sink(true), sse, 0, 0, null, null);
            var writer = budgeted.open(SseStreams.Kind.AGENT, "writer", new FakeSse.Sink(true), sse, 0, 0, null, null);
            hog.send("token", "0123456789");
            hog.send("token", "0123456789");
            writer.send("token", "0123456789");

            var start = new CountDownLatch(1);
            List<Thread> racers = new ArrayList<>();
            for (int t = 0; t < 2; t++) {
                racers.add(Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    writer.send("token", "0123456789");
                }));
            }
            start.countDown();
            for (Thread racer : racers) {
                racer.join(10_000);
            }

            assertFalse(hog.isReleased(), "round " + round + ": the losing write was refused by its own stream's limit; "
                    + "it must not shed another stream first");
            goneTasks.clear();
        }
    }

    /** An {@link SseStreams} that holds one thread around its node reservation. */
    @Vetoed
    private static final class GatedStreams extends SseStreams {
        private final boolean holdAfter;
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch proceed = new CountDownLatch(1);
        final AtomicReference<Thread> gate = new AtomicReference<>();

        GatedStreams(long maxPendingBytes, long maxPendingBytesTotal, boolean holdAfter) {
            super(100, 1_000, maxPendingBytes, maxPendingBytesTotal, 1, null);
            this.holdAfter = holdAfter;
        }

        @Override
        boolean reservePendingBytes(long bytes) {
            if (!holdAfter) {
                hold();
            }
            boolean reserved = super.reservePendingBytes(bytes);
            if (holdAfter) {
                hold();
            }
            return reserved;
        }

        private void hold() {
            if (Thread.currentThread() != gate.get()) {
                return;
            }
            entered.countDown();
            try {
                proceed.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /**
         * Starts {@code send} on its own thread and waits until it reaches the gate.
         */
        Thread startHeld(SseChannel channel, AtomicReference<Boolean> result) throws InterruptedException {
            Thread racer = Thread.ofPlatform().unstarted(() -> result.set(channel.send("token", "0123456789")));
            gate.set(racer);
            racer.start();
            assertTrue(entered.await(10, TimeUnit.SECONDS), "the write reached the node reservation");
            return racer;
        }
    }

    private GatedStreams gatedStreams(long maxPendingBytes, long maxPendingBytesTotal, boolean holdAfter) {
        var gated = new GatedStreams(maxPendingBytes, maxPendingBytesTotal, holdAfter);
        gated.shutdown();
        gated.scheduler = streams.scheduler;
        gated.clientGoneExecutor = goneTasks::add;
        return gated;
    }

    @Test
    @DisplayName("S6c: a close between a write's own reservation and its node reservation returns only budgeted bytes and sheds no one")
    void closeBetweenTheTwoReservationsKeepsTheNodeTotalExact() throws Exception {
        long frame = SseChannel.frameBytes("token", " 0123456789");
        // Node: 2 frames. The writer's node reservation is held at the gate, after its
        // stream has counted the frame against its own limit.
        var budgeted = gatedStreams(frame * 2, frame * 2, false);
        var hog = budgeted.open(SseStreams.Kind.AGENT, "hog", new FakeSse.Sink(true), sse, 0, 0, null, null);
        var filler = budgeted.open(SseStreams.Kind.AGENT, "filler", new FakeSse.Sink(true), sse, 0, 0, null, null);
        var writer = budgeted.open(SseStreams.Kind.AGENT, "writer", new FakeSse.Sink(true), sse, 0, 0, null, null);
        assertTrue(hog.send("token", "0123456789"));
        assertEquals(frame, budgeted.pendingBytesTotal());

        var result = new AtomicReference<Boolean>();
        Thread racer = budgeted.startHeld(writer, result);
        assertEquals(frame, writer.pendingBytes(), "counted against the writer's own limit");
        assertEquals(0L, writer.budgetedBytes(), "but not yet in the node budget");

        writer.close(SseChannel.CloseReason.CLIENT_GONE);
        assertEquals(frame, budgeted.pendingBytesTotal(), "the close returns only what reached the node budget: none of the writer's");

        // The filler takes the last frame of the node budget, so the held write finds
        // it
        // spent when it resumes.
        assertTrue(filler.send("token", "0123456789"));
        assertEquals(frame * 2, budgeted.pendingBytesTotal());
        budgeted.proceed.countDown();
        racer.join(10_000);

        assertEquals(Boolean.FALSE, result.get(), "the closed stream's write is not made");
        assertFalse(hog.isReleased(), "a write of a closed stream sheds no other stream");
        assertFalse(filler.isReleased());
        assertEquals(frame * 2, budgeted.pendingBytesTotal(), "the node total is exactly what the open streams hold");
        hog.close(SseChannel.CloseReason.COMPLETED);
        filler.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(0L, budgeted.pendingBytesTotal());
    }

    @Test
    @DisplayName("S6d: a close after a write's node reservation and before it is recorded gives that write's bytes back exactly once")
    void closeAfterTheNodeReservationReturnsTheWritesBytesOnce() throws Exception {
        long frame = SseChannel.frameBytes("token", " 0123456789");
        var budgeted = gatedStreams(frame * 2, frame * 4, true);
        var writer = budgeted.open(SseStreams.Kind.AGENT, "writer", new FakeSse.Sink(true), sse, 0, 0, null, null);
        assertTrue(writer.send("token", "0123456789"));

        var result = new AtomicReference<Boolean>();
        Thread racer = budgeted.startHeld(writer, result);
        assertEquals(frame * 2, budgeted.pendingBytesTotal());

        writer.close(SseChannel.CloseReason.CLIENT_GONE);
        assertEquals(frame, budgeted.pendingBytesTotal(), "the close returns the frame already recorded; the held write still holds its own");
        budgeted.proceed.countDown();
        racer.join(10_000);

        assertEquals(Boolean.FALSE, result.get());
        assertEquals(0L, budgeted.pendingBytesTotal(), "the held write gave its frame back itself, once");
    }

    @Test
    @DisplayName("concurrent senders with writes completing on other threads, some exceptionally: counts and budgets settle to zero")
    void concurrentSendersAndOffThreadCompletions() throws Exception {
        int streamCount = 200;
        int senders = 8;
        int tokens = 100;
        var completer = Executors.newFixedThreadPool(4);
        var failures = new AtomicInteger();
        List<SseChannel> channels = new ArrayList<>();
        try {
            for (int i = 0; i < streamCount; i++) {
                int index = i;
                var sink = new FakeSse.Sink(false) {
                    private final AtomicInteger writes = new AtomicInteger();

                    @Override
                    public synchronized CompletionStage<?> send(OutboundSseEvent event) {
                        super.send(event);
                        var stage = new CompletableFuture<Void>();
                        int write = writes.incrementAndGet();
                        completer.execute(() -> {
                            // Every 50th write of every 10th stream fails, as a broken
                            // connection reports it.
                            if (index % 10 == 0 && write % 50 == 0) {
                                failures.incrementAndGet();
                                close();
                                stage.completeExceptionally(new IOException("connection reset"));
                            } else {
                                stage.complete(null);
                            }
                        });
                        return stage;
                    }
                };
                channels.add(open(sink, null));
            }
            var start = new CountDownLatch(1);
            // A sender that throws must fail the test, not die silently on its thread;
            // the simulated connection failures complete stages, they never throw here.
            var senderFailure = new AtomicReference<Throwable>();
            List<Thread> threads = new ArrayList<>();
            for (int s = 0; s < senders; s++) {
                int offset = s;
                threads.add(Thread.ofPlatform().start(() -> {
                    try {
                        start.await();
                        for (int t = 0; t < tokens; t++) {
                            for (int i = offset; i < streamCount; i += senders) {
                                channels.get(i).send("token", "t" + t);
                            }
                        }
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    } catch (Throwable t) {
                        senderFailure.compareAndSet(null, t);
                    }
                }));
            }
            start.countDown();
            for (Thread thread : threads) {
                thread.join(TimeUnit.SECONDS.toMillis(60));
                assertFalse(thread.isAlive(), "a sender did not finish");
            }
            assertNull(senderFailure.get(), () -> "a sender threw: " + senderFailure.get());
            completer.shutdown();
            assertTrue(completer.awaitTermination(60, TimeUnit.SECONDS));

            assertTrue(failures.get() > 0, "some writes failed");
            for (SseChannel channel : channels) {
                assertEquals(0, channel.pendingEvents(), "every write settled, failed ones included");
                assertEquals(0L, channel.pendingBytes());
            }
            assertEquals(0L, streams.pendingBytesTotal(), "the node-wide budget is whole again");
            goneTasks.forEach(Runnable::run);
            for (SseChannel channel : channels) {
                channel.close(SseChannel.CloseReason.COMPLETED);
            }
            assertEquals(0, streams.totalActive());
            assertEquals(0, liveTicks.get());
        } finally {
            completer.shutdownNow();
        }
    }

    @Test
    @DisplayName("a send that finds the sink closed by node-budget shedding does not cancel the turn shedding lets finish")
    void clientGoneAfterSheddingSignalsNothing() {
        var immediate = new AtomicInteger();
        var channel = open(new FakeSse.Sink(false), () -> {
        });
        channel.onClientGoneNow(immediate::incrementAndGet);
        assertTrue(channel.send("token", "x"));

        channel.shedForNodeBudget();
        // What a send racing the shed does once it sees the closed sink.
        channel.clientGone();

        assertEquals(0, immediate.get(), "the turn must not be signalled: shedding won the close");
        assertTrue(goneTasks.isEmpty());
    }

    @Test
    @DisplayName("a client gone before the stream's first event is released by the tick, cancelling nothing")
    void closedBeforeFirstEventIsReleased() {
        var immediate = new AtomicInteger();
        var sink = new FakeSse.Sink(false);
        var channel = open(sink, () -> {
        });
        channel.onClientGoneNow(immediate::incrementAndGet);
        sink.close();

        now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS) + 1);
        ticks.forEach(Runnable::run);

        assertTrue(channel.isReleased(), "the slot of a client that is gone is released");
        assertTrue(streams.openChannels().isEmpty());
        assertEquals(0, immediate.get());
        assertTrue(goneTasks.isEmpty());

        // The turn's own first event, once it runs: now its cancel is its own.
        assertFalse(channel.send("token", "late"));
        assertEquals(1, immediate.get());
        assertEquals(1, goneTasks.size());
    }

    @Test
    @DisplayName("a stream stalled on keep-alives before its first event is closed at its bound; the turn's first send signals the disconnect")
    void stalledBeforeFirstEventSignalsOnTheFirstSend() {
        var immediate = new AtomicInteger();
        var sink = new FakeSse.Sink(true);
        var channel = open(sink, () -> {
        });
        channel.onClientGoneNow(immediate::incrementAndGet);

        for (int round = 0; round < MAX_PENDING_EVENTS + 5; round++) {
            now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
            List.copyOf(ticks).forEach(Runnable::run);
        }

        assertTrue(channel.isReleased(), "closed for backpressure at its bound");
        assertEquals(0, immediate.get(), "nothing is cancelled while an earlier turn may own the conversation");
        assertTrue(goneTasks.isEmpty());

        // The queued turn's own first event: the disconnect is now its own.
        assertFalse(channel.send("token", "late"));
        assertEquals(1, immediate.get());
        assertEquals(1, goneTasks.size());
    }

    @Test
    @DisplayName("the backstop waits for the next tick while a producer holds the write lock, instead of blocking the ticker")
    void backstopDoesNotBlockTheTicker() throws Exception {
        var release = new CountDownLatch(1);
        var inWrite = new CountDownLatch(1);
        var block = new AtomicBoolean();
        var sink = new FakeSse.Sink(false) {
            @Override
            public synchronized CompletionStage<?> send(OutboundSseEvent event) {
                if (block.get() && event.getName() != null) {
                    inWrite.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return super.send(event);
            }
        };
        var backstops = new AtomicInteger();
        var holder = new AtomicReference<SseChannel>();
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, KEEPALIVE_SECONDS, 1, () -> {
        }, () -> {
            backstops.incrementAndGet();
            holder.get().send("error", "{}");
        });
        holder.set(channel);
        channel.startKeepAlive();
        assertTrue(channel.send("token", "x"));

        // A producer is mid-write (holding the write lock) when the backstop is due.
        block.set(true);
        var producer = Executors.newSingleThreadExecutor();
        try {
            producer.submit(() -> channel.send("token", "y"));
            assertTrue(inWrite.await(5, TimeUnit.SECONDS));
            now.addAndGet(2_000);
            assertTimeoutPreemptively(Duration.ofSeconds(5), () -> ticks.forEach(Runnable::run),
                    "the tick must not wait on the producer's lock");
            assertEquals(0, backstops.get(), "deferred to the next tick");
            assertFalse(channel.isReleased());
        } finally {
            block.set(false);
            release.countDown();
            producer.shutdown();
            assertTrue(producer.awaitTermination(5, TimeUnit.SECONDS));
        }

        // Still silent past the backstop on a later tick: now it fires.
        now.addAndGet(2_000);
        ticks.forEach(Runnable::run);
        assertEquals(1, backstops.get());
        assertTrue(channel.isReleased());
    }
}
