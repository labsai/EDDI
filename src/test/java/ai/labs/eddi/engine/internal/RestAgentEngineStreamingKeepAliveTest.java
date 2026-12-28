/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.lifecycle.TaskId;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.lang.annotation.Annotation;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.mockito.Mockito.clearInvocations;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

/**
 * The SSE keep-alive of {@link RestAgentEngineStreaming}: a turn stream that
 * stays silent for the interval gets a {@code : keep-alive} comment line, so a
 * load balancer's idle timeout does not cut a turn whose model is still
 * thinking. The scheduler is replaced so each test runs the tick by hand.
 */
class RestAgentEngineStreamingKeepAliveTest {

    private static final int INTERVAL_SECONDS = 15;
    private static final long INTERVAL_MS = TimeUnit.SECONDS.toMillis(INTERVAL_SECONDS);

    private IConversationService conversationService;
    private ScheduledExecutorService scheduler;
    private ScheduledFuture<?> future;
    private final AtomicLong now = new AtomicLong(1_000_000L);
    /**
     * Disconnect handling handed off by a tick, run by the test when it chooses.
     */
    private final List<Runnable> clientGone = new ArrayList<>();

    private SseEventSink eventSink;
    private Sse sse;
    private OutboundSseEvent.Builder eventBuilder;
    private OutboundSseEvent event;

    @BeforeEach
    void setUp() throws Exception {
        conversationService = mock(IConversationService.class);
        scheduler = mock(ScheduledExecutorService.class);
        future = mock(ScheduledFuture.class);
        doReturn(future).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());

        eventSink = mock(SseEventSink.class);
        sse = mock(Sse.class);
        eventBuilder = mock(OutboundSseEvent.Builder.class);
        event = mock(OutboundSseEvent.class);
        when(eventSink.isClosed()).thenReturn(false);
        when(sse.newEventBuilder()).thenReturn(eventBuilder);
        when(eventBuilder.name(anyString())).thenReturn(eventBuilder);
        when(eventBuilder.data(any(Class.class), anyString())).thenReturn(eventBuilder);
        when(eventBuilder.comment(anyString())).thenReturn(eventBuilder);
        when(eventBuilder.build()).thenReturn(event);
    }

    private RestAgentEngineStreaming streaming(boolean cancelOnDisconnect, int intervalSeconds) {
        var streaming = new RestAgentEngineStreaming(conversationService, mock(ConversationAccessGuard.class),
                cancelOnDisconnect, intervalSeconds);
        streaming.sseStreams = SseStreams.unmetered();
        streaming.sseStreams.scheduler = scheduler;
        streaming.sseStreams.clock = now::get;
        streaming.sseStreams.clientGoneExecutor = clientGone::add;
        return streaming;
    }

    /** The handle the service reports for the turn a stream follows. */
    private static final Object TURN = new Object();

    private IConversationService.StreamingResponseHandler startTurn(RestAgentEngineStreaming streaming) throws Exception {
        var input = new InputData();
        input.setInput("Hello");
        streaming.sayStreaming("conv-1", false, false, List.of(), input, eventSink, sse);
        var handler = ArgumentCaptor.forClass(IConversationService.StreamingResponseHandler.class);
        verify(conversationService).sayStreaming(eq("conv-1"), any(), any(), any(), any(), handler.capture());
        // The accepted stream opens with one comment, whatever the keep-alive
        // setting. The tests count what is written after it.
        verify(eventBuilder).comment(SseChannel.OPENING_COMMENT);
        verify(eventSink).send(event);
        clearInvocations(eventBuilder, eventSink);
        // As ConversationService does before the turn runs.
        handler.getValue().onTurnBound(TURN);
        return handler.getValue();
    }

    private Runnable scheduledTick() {
        var tick = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).scheduleAtFixedRate(tick.capture(), eq(INTERVAL_MS / 4), eq(INTERVAL_MS / 4),
                eq(TimeUnit.MILLISECONDS));
        return tick.getValue();
    }

    @Test
    @DisplayName("a stream silent for the whole interval gets one keep-alive comment")
    void silentStreamGetsComment() throws Exception {
        startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        now.addAndGet(INTERVAL_MS);
        tick.run();

        verify(eventBuilder).comment(RestAgentEngineStreaming.KEEPALIVE_COMMENT);
        verify(eventSink).send(event);
    }

    @Test
    @DisplayName("no comment while events are flowing: a recent event resets the silence")
    void recentEventSuppressesComment() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        now.addAndGet(INTERVAL_MS - 1);
        handler.onToken("Hel");
        now.addAndGet(INTERVAL_MS - 1);
        tick.run();

        verify(eventBuilder, never()).comment(anyString());
        verify(eventSink, times(1)).send(event);

        // A full interval after the token, the comment goes out.
        now.addAndGet(1);
        tick.run();
        verify(eventBuilder).comment(RestAgentEngineStreaming.KEEPALIVE_COMMENT);
    }

    @Test
    @DisplayName("the tick stops when the turn ends, and a late tick writes nothing")
    void stopsWhenTurnEnds() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        handler.onComplete(mock(SimpleConversationMemorySnapshot.class));
        verify(future).cancel(false);

        now.addAndGet(10 * INTERVAL_MS);
        tick.run();
        verify(eventBuilder, never()).comment(anyString());
    }

    @Test
    @DisplayName("a client that vanished during the silence is noticed by the tick and the turn is cancelled")
    void closedSinkDuringSilenceCancelsTurn() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();
        handler.onTaskStart(new TaskId("ai.labs.llm"), "llm", 0);

        when(eventSink.isClosed()).thenReturn(true);
        now.addAndGet(INTERVAL_MS);
        tick.run();

        // The tick only hands the cancel off: the store work must not run on the
        // one thread that ticks every stream.
        verify(conversationService, never()).cancelLocalTurn(anyString(), any(), anyString());
        assertEquals(1, clientGone.size());
        clientGone.forEach(Runnable::run);

        verify(conversationService).cancelLocalTurn("conv-1", TURN,
                RestAgentEngineStreaming.CANCELLED_BY_CLIENT_DISCONNECT);
        verify(future, atLeastOnce()).cancel(false);
        verify(eventBuilder, never()).comment(anyString());
    }

    @Test
    @DisplayName("a stream still queued behind another turn is not cancelled by the tick; its own first event cancels it")
    void closedSinkBeforeTurnStartedDoesNotCancelOtherTurn() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        when(eventSink.isClosed()).thenReturn(true);
        now.addAndGet(INTERVAL_MS);
        tick.run();

        // No event of this turn was written yet: it may be queued, and a
        // conversation-wide cancel would hit the turn that is running.
        assertEquals(0, clientGone.size());
        verify(conversationService, never()).cancelLocalTurn(anyString(), any(), anyString());
        verify(future, atLeastOnce()).cancel(false);

        // When this turn starts, its first event finds the sink closed and cancels it —
        // off the sending thread (B11), so the handed-off task is run here.
        handler.onTaskStart(new TaskId("ai.labs.llm"), "llm", 0);
        assertEquals(1, clientGone.size());
        clientGone.forEach(Runnable::run);
        verify(conversationService).cancelLocalTurn("conv-1", TURN,
                RestAgentEngineStreaming.CANCELLED_BY_CLIENT_DISCONNECT);
    }

    @Test
    @DisplayName("with cancel-on-client-disconnect off, a vanished client stops the tick but not the turn")
    void closedSinkWithoutCancelKeepsTurn() throws Exception {
        var handler = startTurn(streaming(false, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();
        handler.onTaskStart(new TaskId("ai.labs.llm"), "llm", 0);

        when(eventSink.isClosed()).thenReturn(true);
        now.addAndGet(INTERVAL_MS);
        tick.run();
        clientGone.forEach(Runnable::run);

        verify(conversationService, never()).cancelLocalTurn(anyString(), any(), anyString());
        verify(future, atLeastOnce()).cancel(false);
    }

    @Test
    @DisplayName("the interval is bound to eddi.streaming.keepalive-interval-seconds, default 15; the backstop to the agent timeout")
    void intervalIsBoundToAConfigProperty() throws Exception {
        var constructor = RestAgentEngineStreaming.class.getDeclaredConstructor(
                IConversationService.class, ConversationAccessGuard.class, boolean.class, int.class, int.class);

        String defaultValue = null;
        boolean agentTimeoutBound = false;
        for (Annotation[] parameterAnnotations : constructor.getParameterAnnotations()) {
            for (Annotation annotation : parameterAnnotations) {
                if (annotation instanceof ConfigProperty configProperty
                        && "eddi.streaming.keepalive-interval-seconds".equals(configProperty.name())) {
                    defaultValue = configProperty.defaultValue();
                }
                if (annotation instanceof ConfigProperty configProperty
                        && "systemRuntime.agentTimeoutInSeconds".equals(configProperty.name())) {
                    agentTimeoutBound = true;
                }
            }
        }

        assertEquals("15", defaultValue, "operators tune or disable the keep-alive through this property");
        assertTrue(agentTimeoutBound, "the turn-timeout backstop follows the watchdog's own timeout");
    }

    // --- RT-2: a turn whose body hung past the watchdog
    // ---------------------------

    /** The backstop's limit for the default 60 s agent timeout. */
    private static final long TURN_SILENCE_LIMIT_MS = TimeUnit.SECONDS.toMillis(60) + INTERVAL_MS;

    private List<String> sentEventNames() {
        var names = ArgumentCaptor.forClass(String.class);
        verify(eventBuilder, atLeast(0)).name(names.capture());
        return names.getAllValues();
    }

    @Test
    @DisplayName("RT-2: a started turn silent for longer than the agent timeout plus one interval is ended with a turn_timeout error")
    void silentStartedTurnEndsWithTurnTimeout() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();
        handler.onTaskStart(new TaskId("ai.labs.llm"), "llm", 0);

        now.addAndGet(TURN_SILENCE_LIMIT_MS + 1);
        tick.run();

        assertEquals(List.of("task_start", "error"), sentEventNames());
        var data = ArgumentCaptor.forClass(String.class);
        verify(eventBuilder, times(2)).data(eq(String.class), data.capture());
        assertTrue(data.getValue().contains("\"code\":\"" + RestAgentEngineStreaming.TURN_TIMEOUT_CODE + "\""), data.getValue());
        // This layer cannot know whether the turn was stored: not retryable, read
        // first.
        assertTrue(data.getValue().contains("\"retryable\":false"), data.getValue());
        verify(eventSink).close();
        verify(future, atLeastOnce()).cancel(false);
        // The watchdog already abandoned the turn: the backstop only ends the stream.
        verify(conversationService, never()).cancelLocalTurn(anyString(), any(), anyString());

        // A terminal frame of the turn that arrives after that writes nothing more.
        when(eventSink.isClosed()).thenReturn(true);
        handler.onComplete(mock(SimpleConversationMemorySnapshot.class));
        assertEquals(List.of("task_start", "error"), sentEventNames());
    }

    @Test
    @DisplayName("RT-2: a stream whose turn is still queued is never cut by the backstop, however long it waits")
    void queuedTurnIsNotCutByTheBackstop() throws Exception {
        startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        now.addAndGet(10 * TURN_SILENCE_LIMIT_MS);
        tick.run();

        assertEquals(List.of(), sentEventNames());
        verify(eventBuilder).comment(RestAgentEngineStreaming.KEEPALIVE_COMMENT);
        verify(eventSink, never()).close();
    }

    @Test
    @DisplayName("RT-2: the limit counts from the turn's last event; keep-alive comments do not reset it")
    void limitCountsFromTheLastTurnEvent() throws Exception {
        var handler = startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();
        handler.onTaskStart(new TaskId("ai.labs.llm"), "llm", 0);
        now.addAndGet(TURN_SILENCE_LIMIT_MS);
        handler.onToken("still working");

        now.addAndGet(TURN_SILENCE_LIMIT_MS);
        tick.run();
        assertEquals(List.of("task_start", "token"), sentEventNames(), "exactly at the limit the stream stays open");
        verify(eventBuilder).comment(RestAgentEngineStreaming.KEEPALIVE_COMMENT);

        now.addAndGet(1);
        tick.run();
        assertEquals(List.of("task_start", "token", "error"), sentEventNames());
        verify(eventSink).close();
    }

    @Test
    @DisplayName("interval 0 turns the keep-alive off: nothing is scheduled")
    void zeroIntervalSchedulesNothing() throws Exception {
        startTurn(streaming(true, 0));

        verify(scheduler, never()).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("a send that throws on an open sink is not taken for a disconnect")
    void sendFailureOnOpenSinkKeepsTurn() throws Exception {
        startTurn(streaming(true, INTERVAL_SECONDS));
        Runnable tick = scheduledTick();

        doThrow(new IllegalStateException("boom")).when(eventSink).send(any(OutboundSseEvent.class));
        now.addAndGet(INTERVAL_MS);
        tick.run();

        verify(conversationService, never()).cancelLocalTurn(anyString(), any(), anyString());
        verify(future, never()).cancel(anyBoolean());
    }
}
