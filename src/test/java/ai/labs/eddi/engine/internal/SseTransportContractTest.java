/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * The buffering, terminal and capacity contract of the shared SSE transport
 * ({@link SseChannel}, {@link SseStreams}): byte budgets counted at the size on
 * the wire, one atomic per-stream reservation for data and keep-alive frames, a
 * terminal frame owned by its claimant, a slot whose body start competes with
 * its expiry, and a bounded disconnect queue.
 */
@DisplayName("SSE transport contract")
class SseTransportContractTest {

    private static final long KEEPALIVE_SECONDS = 15;

    private final AtomicLong now = new AtomicLong(1_000_000L);
    private final List<Runnable> ticks = new ArrayList<>();
    private final List<Runnable> guards = new ArrayList<>();
    private final List<Runnable> goneTasks = new ArrayList<>();
    private final FakeSse sse = new FakeSse();

    private SseStreams streams(int maxPendingEvents, long maxPendingBytes) {
        var streams = new SseStreams(100, maxPendingEvents, maxPendingBytes, null);
        streams.shutdown();
        streams.clock = now::get;
        streams.clientGoneExecutor = goneTasks::add;
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            ticks.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());
        doAnswer(invocation -> {
            guards.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any());
        streams.scheduler = scheduler;
        return streams;
    }

    @BeforeEach
    void reset() {
        ticks.clear();
        guards.clear();
        goneTasks.clear();
    }

    private void tickAfterSilence() {
        now.addAndGet(TimeUnit.SECONDS.toMillis(KEEPALIVE_SECONDS));
        List.copyOf(ticks).forEach(Runnable::run);
    }

    // ─── byte accounting ───

    @Test
    @DisplayName("a frame is counted at its UTF-8 size plus the SSE framing, not its String length")
    void framesAreCountedAtTheirWireSize() {
        assertEquals(1, SseChannel.utf8Length("a"));
        assertEquals(2, SseChannel.utf8Length("é"));
        assertEquals(3, SseChannel.utf8Length("中"));
        assertEquals(4, SseChannel.utf8Length("😀"), "a surrogate pair is one four-byte code point");
        // "event: token" (13) + "data: hi" (10) with their line breaks, and the blank
        // line (1): 24 bytes; the bound may only be higher.
        assertTrue(SseChannel.frameBytes("token", " hi") >= 24);
        // Every line of a multi-line payload gets its own "data: " field.
        long oneLine = SseChannel.frameBytes("token", " ab");
        long twoLines = SseChannel.frameBytes("token", " a\n b");
        assertTrue(twoLines >= oneLine + "data: ".length(), "a second data line costs its field name");

        String cjk = "中".repeat(400_000);
        assertTrue(SseChannel.frameBytes("token", cjk) > 1_200_000L, "400,000 CJK chars are 1.2 MB of UTF-8 on the wire");
    }

    @Test
    @DisplayName("a payload under the byte limit in chars but over it in UTF-8 closes the stream instead of being buffered")
    void cjkPayloadOverTheLimitIsRefused() {
        var streams = streams(512, 1_048_576L);
        var gone = new AtomicInteger();
        var sink = new FakeSse.Sink(true);
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, 0, 0, gone::incrementAndGet, null);
        assertTrue(channel.send("token", "first"));

        assertFalse(channel.send("token", "中".repeat(400_000)), "1.2 MB of UTF-8 does not fit a 1 MiB stream budget");

        assertTrue(channel.isReleased(), "closed for backpressure");
        assertEquals(1, sink.written(), "the oversized frame was never handed to the connection");
        assertEquals(0L, streams.pendingBytesTotal());
    }

    @Test
    @DisplayName("keep-alive frames take the per-stream byte limit like data: a silent stalled stream is closed at its byte bound")
    void keepAlivesRespectThePerStreamByteLimit() {
        long firstFrame = SseChannel.frameBytes("token", " 0123456789");
        long comment = SseChannel.commentBytes(SseChannel.KEEPALIVE_COMMENT);
        // Room for the first frame and exactly two heartbeats; the event bound is far
        // away, so only the byte limit can stop the third.
        long limit = firstFrame + 2 * comment;
        var streams = streams(10_000, limit);
        var gone = new AtomicInteger();
        var sink = new FakeSse.Sink(true);
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, KEEPALIVE_SECONDS, 0, gone::incrementAndGet, null);
        channel.startKeepAlive();
        assertTrue(channel.send("token", "0123456789"));

        tickAfterSilence();
        tickAfterSilence();
        assertFalse(channel.isReleased());
        assertEquals(limit, channel.pendingBytes(), "two heartbeats reserved, the stream is full");

        tickAfterSilence();

        assertTrue(channel.isReleased(), "the heartbeat that does not fit closes the stream for backpressure");
        assertEquals(3, sink.written(), "never more than the byte bound handed to the connection");
        goneTasks.forEach(Runnable::run);
        assertEquals(1, gone.get(), "a client that stopped reading after its turn's first event is treated as gone");
        assertEquals(0L, streams.pendingBytesTotal());
    }

    @Test
    @DisplayName("concurrent writers never take a stream past its byte limit")
    void concurrentWritesStayWithinTheLimit() throws Exception {
        long frame = SseChannel.frameBytes("token", " 0123456789");
        long limit = frame * 50;
        var streams = streams(100_000, limit);
        var sink = new FakeSse.Sink(true);
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, 0, 0, null, null);
        int threads = 8;
        var start = new CountDownLatch(1);
        List<Thread> writers = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
            writers.add(Thread.ofPlatform().start(() -> {
                try {
                    start.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                for (int i = 0; i < 40; i++) {
                    channel.send("token", "0123456789");
                }
            }));
        }
        start.countDown();
        for (Thread writer : writers) {
            writer.join(10_000);
        }

        assertTrue(sink.written() * frame <= limit, "handed to the connection: " + sink.written() * frame + " of " + limit + " bytes");
        assertTrue(channel.isReleased(), "the writes past the limit closed the stream");
        assertEquals(0L, streams.pendingBytesTotal());
    }

    // ─── terminal ownership ───

    @Test
    @DisplayName("a backstop that loses the terminal claim neither writes nor closes; the claimant's frame still goes out")
    void backstopLosingTheClaimLeavesTheStreamToItsClaimant() {
        var streams = streams(512, 1_048_576L);
        var backstops = new AtomicInteger();
        var sink = new FakeSse.Sink(false);
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, KEEPALIVE_SECONDS, 30, null, backstops::incrementAndGet);
        channel.startKeepAlive();
        assertTrue(channel.send("token", "a"));

        assertTrue(channel.tryMarkTerminal(), "completion claims the terminal frame");
        now.addAndGet(TimeUnit.SECONDS.toMillis(60));
        List.copyOf(ticks).forEach(Runnable::run);

        assertEquals(0, backstops.get());
        assertFalse(channel.isReleased(), "the backstop lost the claim and must not close");
        assertTrue(channel.send("done", "{}"));
        channel.close(SseChannel.CloseReason.COMPLETED);
        assertEquals(1, sink.count("done"));
    }

    @Test
    @DisplayName("a backstop that wins the claim writes its frame and closes")
    void backstopWinningTheClaimCloses() {
        var streams = streams(512, 1_048_576L);
        var sink = new FakeSse.Sink(false);
        var holder = new SseChannel[1];
        var channel = streams.open(SseStreams.Kind.AGENT, "stream", sink, sse, KEEPALIVE_SECONDS, 30, null,
                () -> holder[0].send("error", "{}"));
        holder[0] = channel;
        channel.startKeepAlive();
        assertTrue(channel.send("token", "a"));

        now.addAndGet(TimeUnit.SECONDS.toMillis(60));
        List.copyOf(ticks).forEach(Runnable::run);

        assertEquals(1, sink.count("error"));
        assertTrue(channel.isReleased());
        assertFalse(channel.tryMarkTerminal(), "a completion arriving now finds the claim taken");
    }

    // ─── slots ───

    @Test
    @DisplayName("a slot that expired before its body started: the body loses, writes nothing, and the endpoint's cleanup runs once")
    void expiredSlotStopsTheBody() throws Exception {
        var streams = streams(512, 1_048_576L);
        var slot = streams.acquireSlot(SseStreams.Kind.OPENAI, 1_000);
        var cleanedUp = new CountDownLatch(1);
        var cleanups = new AtomicInteger();
        slot.onExpired(() -> {
            cleanups.incrementAndGet();
            cleanedUp.countDown();
        });

        guards.forEach(Runnable::run);

        assertTrue(cleanedUp.await(5, TimeUnit.SECONDS), "the endpoint's cleanup ran");
        assertTrue(slot.isExpired());
        assertEquals(0, streams.active(SseStreams.Kind.OPENAI), "the expired slot's capacity is free");
        assertFalse(slot.bodyStarted(), "a body that starts after expiry must not write");
        slot.releaseCompleted();
        assertEquals(0, streams.totalActive(), "a late owner release does not free capacity a second time");
        assertEquals(1, cleanups.get());
    }

    @Test
    @DisplayName("a slot whose body started first: expiry is a no-op, and the body releases it")
    void startedBodyWinsOverExpiry() {
        var streams = streams(512, 1_048_576L);
        var slot = streams.acquireSlot(SseStreams.Kind.A2A, 1_000);
        var cleanups = new AtomicInteger();
        slot.onExpired(cleanups::incrementAndGet);

        assertTrue(slot.bodyStarted());
        guards.forEach(Runnable::run);

        assertFalse(slot.isReleased(), "a running body keeps its slot");
        assertEquals(1, streams.active(SseStreams.Kind.A2A));
        slot.releaseCompleted();
        assertEquals(0, streams.totalActive());
        assertEquals(0, cleanups.get());
    }

    // ─── disconnect queue ───

    @Test
    @DisplayName("the disconnect queue is bounded: work past it is dropped and counted, never run on the caller")
    void disconnectQueueIsBounded() throws Exception {
        var streams = new SseStreams(100, 512, 1_048_576L, SseStreams.DEFAULT_MAX_PENDING_BYTES_TOTAL, 1, 2, null);
        try {
            Executor executor = streams.clientGoneExecutor();
            var release = new CountDownLatch(1);
            var running = new CountDownLatch(1);
            var ran = new AtomicInteger();
            executor.execute(() -> {
                running.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                ran.incrementAndGet();
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            Thread caller = Thread.currentThread();
            var ranOnCaller = new AtomicInteger();
            for (int i = 0; i < 5; i++) {
                executor.execute(() -> {
                    if (Thread.currentThread() == caller) {
                        ranOnCaller.incrementAndGet();
                    }
                    ran.incrementAndGet();
                });
            }

            assertEquals(3, streams.disconnectDropped(), "two queued, three dropped");
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (ran.get() < 3 && System.nanoTime() < deadline) {
                Thread.onSpinWait();
            }
            assertEquals(3, ran.get(), "the running one and the two queued ones");
            assertEquals(0, ranOnCaller.get());
        } finally {
            streams.shutdown();
        }
    }
}
