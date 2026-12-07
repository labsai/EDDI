/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Lets tests outside this package drive an {@link SseStreams} registry's
 * scheduled work by hand — the slot leak guards of the {@code /v1} and A2A
 * endpoints, say.
 */
public final class SseStreamsTestSupport {

    private SseStreamsTestSupport() {
    }

    /**
     * A registry with default limits whose one-shot scheduled tasks (slot leak
     * guards) are collected into {@code guards} instead of run; run them to expire
     * every slot whose body has not started.
     */
    public static SseStreams withManualGuards(List<Runnable> guards) {
        return withManualGuards(guards, SseStreams.DEFAULT_MAX_CONCURRENT);
    }

    /**
     * As {@link #withManualGuards(List)}, accepting at most {@code maxConcurrent}
     * open streams: the next one is refused as a node at capacity refuses it.
     */
    public static SseStreams withManualGuards(List<Runnable> guards, int maxConcurrent) {
        SseStreams streams = new SseStreams(maxConcurrent, SseStreams.DEFAULT_MAX_PENDING_EVENTS, SseStreams.DEFAULT_MAX_PENDING_BYTES, null);
        streams.shutdown();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> {
            guards.add(invocation.getArgument(0));
            return mock(ScheduledFuture.class);
        }).when(scheduler).schedule(any(Runnable.class), anyLong(), any());
        streams.scheduler = scheduler;
        return streams;
    }

    /** A fresh list for {@link #withManualGuards}. */
    public static List<Runnable> guardList() {
        return new CopyOnWriteArrayList<>();
    }

    /** Open streams of every kind on {@code streams}. */
    public static int totalActive(SseStreams streams) {
        return streams.totalActive();
    }
}
