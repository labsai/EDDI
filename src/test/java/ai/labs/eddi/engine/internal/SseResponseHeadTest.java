/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.memory.descriptor.IConversationDescriptorStore;
import ai.labs.eddi.configs.groups.model.GroupConversation;
import ai.labs.eddi.configs.groups.model.GroupConversation.GroupConversationState;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.api.IConversationService;
import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import ai.labs.eddi.engine.api.IGroupConversationService;
import ai.labs.eddi.engine.api.IRestGroupConversation.DiscussRequest;
import ai.labs.eddi.engine.cluster.admin.ClusterActivityLog;
import ai.labs.eddi.engine.cluster.admin.ClusterAdminService;
import ai.labs.eddi.engine.lifecycle.model.HitlDecision;
import ai.labs.eddi.engine.model.InputData;
import ai.labs.eddi.engine.model.LogEntry;
import ai.labs.eddi.engine.runtime.BoundedLogStore;
import ai.labs.eddi.engine.runtime.IConversationCoordinator;
import ai.labs.eddi.engine.runtime.IDatabaseLogs;
import ai.labs.eddi.engine.runtime.InstanceIdProducer;
import ai.labs.eddi.engine.security.CallerIdentityContext;
import ai.labs.eddi.engine.security.ConversationAccessGuard;
import ai.labs.eddi.engine.hitl.HitlAccessGuard;
import ai.labs.eddi.engine.security.OwnershipValidator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import io.quarkus.security.ForbiddenException;
import io.quarkus.security.identity.SecurityIdentity;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.Future;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.sse.OutboundSseEvent;
import jakarta.ws.rs.sse.Sse;
import jakarta.ws.rs.sse.SseEventSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The request thread writes the response head before any other thread can write
 * to the stream. Without it that thread and the request thread could both write
 * the head, and the loser's "Response head already sent" lost the whole reply.
 * <p>
 * What these tests cannot show: that a head written here really makes RESTEasy
 * Reactive skip its own. That is a property of the server
 * ({@code SseEventSinkImpl.sendInitialResponse} and {@code SseUtil.setHeaders}
 * check {@code headWritten()}), which no test double has.
 */
@DisplayName("SSE response head is written by the request thread")
class SseResponseHeadTest {

    /** Records, in order, the head and each frame, and who wrote the head. */
    static final class ThreadSink extends FakeSse.Sink {
        private final List<String> log = new ArrayList<>();
        private Thread headWriter;

        ThreadSink() {
            super(false);
        }

        synchronized void head() {
            log.add("head");
            headWriter = Thread.currentThread();
        }

        @Override
        public synchronized CompletionStage<?> send(OutboundSseEvent event) {
            var frame = (FakeSse.Event) event;
            log.add(frame.comment() != null ? ":" + frame.comment() : frame.name());
            return super.send(event);
        }

        synchronized List<String> frames() {
            return List.copyOf(log);
        }

        synchronized void assertOpenedByThisThread() {
            assertTrue(!log.isEmpty(), "nothing was written");
            assertEquals("head", log.get(0));
            assertEquals(Thread.currentThread(), headWriter);
        }
    }

    /** Stands in for the request: notes on the sink when the head is written. */
    private static final SseResponseHead HEAD = new SseResponseHead() {
        @Override
        void open(SseEventSink sink, Sse sse) {
            ((ThreadSink) sink).head();
        }
    };

    private static final FakeSse SSE = new FakeSse();

    private static SseStreams streams() {
        SseStreams streams = SseStreams.unmetered();
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doAnswer(invocation -> mock(ScheduledFuture.class)).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(),
                any());
        streams.scheduler = scheduler;
        streams.clientGoneExecutor = Runnable::run;
        streams.responseHead = HEAD;
        return streams;
    }

    /** Runs {@code turn} on a thread of its own, as a turn's thread would. */
    private static void onTurnThread(Runnable turn) {
        var failure = new Throwable[1];
        var thread = new Thread(() -> {
            try {
                turn.run();
            } catch (Throwable t) {
                failure[0] = t;
            }
        });
        thread.start();
        try {
            thread.join(10_000);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
        if (failure[0] != null) {
            throw new AssertionError(failure[0]);
        }
    }

    @Nested
    @DisplayName("a held stream")
    class Held {

        private final SseStreams streams = streams();
        private final ThreadSink sink = new ThreadSink();

        private SseChannel held() {
            var channel = streams.open(SseStreams.Kind.AGENT, "test", sink, SSE, 15, 0, null, null);
            channel.holdUntilOpened();
            return channel;
        }

        @Test
        @DisplayName("keeps another thread's events back until the request thread opens it, in order")
        void keepsEventsBack() {
            var channel = held();
            onTurnThread(() -> {
                channel.send("task_start", "{}");
                channel.send("token", "hi");
            });
            assertEquals(List.of(), sink.frames(), "nothing reaches the sink before the request thread opens it");
            assertEquals(2, channel.pendingEvents(), "held events count against the stream's limit");

            channel.openResponse();

            sink.assertOpenedByThisThread();
            assertEquals(List.of("head", "task_start", "token"), sink.frames());
            assertEquals(0, channel.pendingEvents());
            assertEquals(0, channel.pendingBytes());
            assertEquals(0, streams.pendingBytesTotal());

            channel.send("done", "{}");
            assertEquals(List.of("head", "task_start", "token", "done"), sink.frames());
        }

        @Test
        @DisplayName("loses and reorders nothing when a turn writes while the stream is opened")
        void openRacingAWriter() throws InterruptedException {
            for (int round = 0; round < 50; round++) {
                var roundSink = new ThreadSink();
                var channel = streams.open(SseStreams.Kind.AGENT, "test", roundSink, SSE, 15, 0, null, null);
                channel.holdUntilOpened();
                var started = new CountDownLatch(1);
                var writer = new Thread(() -> {
                    for (int i = 0; i < 40; i++) {
                        channel.send("e" + i, "x");
                        started.countDown();
                    }
                });
                writer.start();
                assertTrue(started.await(10, TimeUnit.SECONDS));

                channel.openResponse();
                writer.join(10_000);

                var expected = new ArrayList<String>();
                expected.add("head");
                IntStream.range(0, 40).forEach(i -> expected.add("e" + i));
                assertEquals(expected, roundSink.frames());
                assertEquals(0, channel.pendingBytes());
                channel.close(SseChannel.CloseReason.COMPLETED);
            }
        }

        @Test
        @DisplayName("defers the close of a turn that already ended, so the sink is not touched before the head")
        void defersClose() {
            var channel = held();
            onTurnThread(() -> {
                channel.send("done", "{}");
                channel.close(SseChannel.CloseReason.COMPLETED);
            });
            assertTrue(!sink.closed, "closing a sink writes the response head too");
            assertEquals(0, streams.totalActive(), "the slot is free at once");

            channel.openResponse();

            assertEquals(List.of("head", "done"), sink.frames());
            assertTrue(sink.closed);
            assertEquals(0, streams.pendingBytesTotal());
        }

        @Test
        @DisplayName("a refusal writes nothing, whatever the turn had produced")
        void refusalWritesNothing() {
            var channel = held();
            onTurnThread(() -> channel.send("task_start", "{}"));

            channel.releaseUnused();

            assertEquals(List.of(), sink.frames());
            assertTrue(!sink.closed);
            assertEquals(0, streams.totalActive());
            assertEquals(0, streams.pendingBytesTotal());
        }

        @Test
        @DisplayName("a refusal after the turn had already closed the held stream still writes nothing")
        void refusalAfterClose() {
            var channel = held();
            onTurnThread(() -> {
                channel.send("done", "{}");
                channel.close(SseChannel.CloseReason.COMPLETED);
            });

            channel.releaseUnused();

            assertEquals(List.of(), sink.frames());
            assertTrue(!sink.closed);
            assertEquals(0, streams.totalActive());
            assertEquals(0, streams.pendingBytesTotal());
        }

        @Test
        @DisplayName("delivers a turn cancelled while held, to the client that is still reading")
        void keepsFramesOfACancelledTurn() {
            var channel = held();
            onTurnThread(() -> {
                channel.send("cancelled", "{}");
                channel.send("done", "{}");
                channel.close(SseChannel.CloseReason.CANCELLED);
            });

            channel.openResponse();

            assertEquals(List.of("head", "cancelled", "done"), sink.frames());
            assertTrue(sink.closed);
            assertEquals(0, streams.pendingBytesTotal());
        }

        @Test
        @DisplayName("frees the frames of a stream closed for a client that fell behind")
        void dropsFramesOfASlowClient() {
            var channel = held();
            onTurnThread(() -> {
                channel.send("token", "a");
                channel.close(SseChannel.CloseReason.BACKPRESSURE);
            });

            channel.openResponse();

            assertEquals(List.of("head"), sink.frames());
            assertTrue(sink.closed);
        }

        @Test
        @DisplayName("a release after the response was opened closes the stream instead of leaving it open")
        void releaseAfterOpenCloses() {
            var channel = streams.open(SseStreams.Kind.AGENT, "test", sink, SSE, 15, 0, null, null);
            channel.openResponse();

            channel.releaseUnused();

            assertTrue(sink.closed);
            assertEquals(0, streams.totalActive());
        }
    }

    @Nested
    @DisplayName("the agent turn stream")
    class AgentStream {

        private final IConversationService conversationService = mock(IConversationService.class);
        private final ConversationAccessGuard guard = mock(ConversationAccessGuard.class);
        private final RestAgentEngine restAgentEngine = mock(RestAgentEngine.class);
        private final ThreadSink sink = new ThreadSink();
        private final RestAgentEngineStreaming rest = new RestAgentEngineStreaming(conversationService, guard, true, 15);

        AgentStream() {
            rest.sseStreams = streams();
            rest.restAgentEngine = restAgentEngine;
        }

        private void say() {
            var input = new InputData();
            input.setInput("hi");
            rest.sayStreaming("conv-1", false, true, List.of(), input, sink, SSE);
        }

        @Test
        @DisplayName("say: the head is written before the turn is handed over")
        void sayOpensBeforeTheHandOff() throws Exception {
            var seenAtHandOff = new ArrayList<String>();
            doAnswer(invocation -> {
                seenAtHandOff.addAll(sink.frames());
                StreamingResponseHandler handler = invocation.getArgument(5);
                onTurnThread(() -> handler.onToken("hello"));
                return null;
            }).when(conversationService).sayStreaming(anyString(), any(), any(), any(), any(), any());

            say();

            assertEquals(List.of("head"), seenAtHandOff);
            sink.assertOpenedByThisThread();
            assertEquals(List.of("head", "token"), sink.frames());
        }

        @Test
        @DisplayName("say: a refused caller gets a plain error and nothing on the stream")
        void sayRefusalWritesNothing() {
            doThrow(new ForbiddenException("not yours")).when(guard).requireConversationTurnAccess("conv-1");

            assertThrows(ForbiddenException.class, this::say);

            assertEquals(List.of(), sink.frames());
            assertTrue(!sink.closed);
        }

        @Test
        @DisplayName("say: a hand-over that throws after the opening ends the stream with an error event")
        void sayHandOffThrows() throws Exception {
            doThrow(new IllegalStateException("boom")).when(conversationService).sayStreaming(anyString(), any(), any(), any(), any(),
                    any());

            say();

            assertEquals(List.of("head", "error"), sink.frames());
            assertTrue(sink.closed);
        }

        private void resume() {
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            rest.resumeStreaming("conv-1", decision, false, true, List.of(), sink, SSE);
        }

        /** The service's answer: the resumed turn runs while the request is in it. */
        private void resumeAnswers(Response refusal, Consumer<StreamingResponseHandler> turn) {
            doAnswer(invocation -> {
                StreamingResponseHandler handler = invocation.getArgument(2);
                onTurnThread(() -> turn.accept(handler));
                assertEquals(List.of(), sink.frames(), "the turn's thread must not write the response head");
                return refusal;
            }).when(restAgentEngine).resumeStreaming(eq("conv-1"), any(), any(), any(), any(), any());
        }

        @Test
        @DisplayName("resume: events of the turn wait until the request thread has written the head")
        void resumeOpensFirst() {
            resumeAnswers(null, handler -> handler.onToken("resumed"));

            resume();

            sink.assertOpenedByThisThread();
            assertEquals(List.of("head", "token"), sink.frames());
        }

        @Test
        @DisplayName("resume: a turn that ended before the request returned is delivered and closed")
        void resumeFinishedBeforeReturn() {
            resumeAnswers(null, handler -> handler.onError(new IllegalStateException("boom")));

            resume();

            assertEquals(List.of("head", "error"), sink.frames());
            assertTrue(sink.closed);
        }

        @Test
        @DisplayName("resume: a refusal after the hand-over stays a plain HTTP error")
        void resumeRefusalWritesNothing() {
            resumeAnswers(Response.status(500).entity("Failed to resume conversation.").build(),
                    handler -> handler.onToken("never seen"));

            var refused = assertThrows(WebApplicationException.class, this::resume);

            assertEquals(500, refused.getResponse().getStatus());
            assertEquals(List.of(), sink.frames());
            assertTrue(!sink.closed);
            assertEquals(0, rest.sseStreams.totalActive());
        }

        @Test
        @DisplayName("resume: a refusal thrown by the service stays a plain HTTP error")
        void resumeThrowWritesNothing() {
            doAnswer(invocation -> {
                StreamingResponseHandler handler = invocation.getArgument(2);
                onTurnThread(() -> handler.onToken("never seen"));
                throw new ForbiddenException("not yours");
            }).when(restAgentEngine).resumeStreaming(eq("conv-1"), any(), any(), any(), any(), any());

            assertThrows(ForbiddenException.class, this::resume);

            assertEquals(List.of(), sink.frames());
            assertTrue(!sink.closed);
            assertEquals(0, rest.sseStreams.totalActive());
        }
    }

    @Nested
    @DisplayName("the group discussion streams")
    class GroupStreams {

        private final IGroupConversationService groupService = mock(IGroupConversationService.class);
        private final ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);
        private final ThreadSink sink = new ThreadSink();
        private final List<String> seenAtHandOff = new ArrayList<>();
        private final RestGroupConversation rest;

        GroupStreams() {
            var identity = mock(SecurityIdentity.class);
            var ownershipValidator = mock(OwnershipValidator.class);
            when(ownershipValidator.validateAndResolveUserId(any(), any())).thenAnswer(inv -> inv.getArgument(1));
            var hitlAccessGuard = new HitlAccessGuard(identity, ownershipValidator, mock(IConversationDescriptorStore.class),
                    mock(IConversationService.class), groupService);
            rest = new RestGroupConversation(groupService, mock(IJsonSerialization.class), identity, ownershipValidator, hitlAccessGuard,
                    accessGuard, new CallerIdentityContext(null, null));
            rest.sseStreams = streams();
        }

        private void stored(GroupConversationState state) throws Exception {
            var gc = new GroupConversation();
            gc.setId("gc-1");
            gc.setGroupId("group-1");
            gc.setUserId("user-1");
            gc.setState(state);
            when(groupService.readGroupConversation("gc-1")).thenReturn(gc);
        }

        @Test
        @DisplayName("start: the head is written before the discussion is handed over")
        void discuss() throws Exception {
            doAnswer(invocation -> {
                seenAtHandOff.addAll(sink.frames());
                return null;
            }).when(groupService).startAndDiscussAsync(anyString(), anyString(), anyString(), any());

            rest.discussStreaming("group-1", new DiscussRequest("Hello", "user-1"), sink, SSE);

            assertEquals(List.of("head"), seenAtHandOff);
            sink.assertOpenedByThisThread();
        }

        @Test
        @DisplayName("continue: the head is written before the round is submitted")
        void continueDiscussion() throws Exception {
            stored(GroupConversationState.COMPLETED);
            doAnswer(invocation -> {
                seenAtHandOff.addAll(sink.frames());
                return null;
            }).when(groupService).continueDiscussion(eq("gc-1"), anyString(), any());

            rest.continueDiscussionStreaming("group-1", "gc-1", new DiscussRequest("Q", "user-1"), sink, SSE);

            verify(groupService, timeout(5000)).continueDiscussion(eq("gc-1"), anyString(), any());
            sink.assertOpenedByThisThread();
            rest.shutdown();
            assertEquals(List.of("head"), seenAtHandOff);
        }

        @Test
        @DisplayName("approve: the head is written before the discussion is resumed")
        void approve() throws Exception {
            stored(GroupConversationState.AWAITING_APPROVAL);
            doAnswer(invocation -> {
                seenAtHandOff.addAll(sink.frames());
                return null;
            }).when(groupService).resumeDiscussion(eq("gc-1"), any(), any());
            var decision = new HitlDecision();
            decision.setVerdict(HitlDecision.HitlVerdict.APPROVED);
            var request = new GroupApprovalRequest();
            request.setDecision(decision);

            rest.approveGroupPhaseStreaming("group-1", "gc-1", request, sink, SSE);

            assertEquals(List.of("head"), seenAtHandOff);
            sink.assertOpenedByThisThread();
        }

        @Test
        @DisplayName("a refused caller gets a plain 403 and nothing on the stream")
        void refusalWritesNothing() {
            doThrow(new ForbiddenException("no use")).when(accessGuard).requireUseAccess(any(), any());

            assertThrows(ForbiddenException.class,
                    () -> rest.discussStreaming("group-1", new DiscussRequest("Hello", "user-1"), sink, SSE));

            assertEquals(List.of(), sink.frames());
        }
    }

    @Nested
    @DisplayName("the admin streams")
    class AdminStreams {

        private final ThreadSink sink = new ThreadSink();

        @Test
        @DisplayName("logs: the head is written before the live listener is registered, also with no history")
        @SuppressWarnings("unchecked")
        void logs() {
            var store = mock(BoundedLogStore.class);
            var seenAtRegistration = new ArrayList<String>();
            when(store.getEntries(any(), any(), any(), anyInt())).thenReturn(List.<LogEntry>of());
            when(store.addListener(any(Consumer.class))).thenAnswer(invocation -> {
                seenAtRegistration.addAll(sink.frames());
                return "listener-1";
            });
            var admin = new RestLogAdmin(store, mock(IDatabaseLogs.class), mock(InstanceIdProducer.class));
            admin.responseHead = HEAD;

            admin.streamLogs(null, null, null, sink, SSE);

            assertEquals(List.of("head"), seenAtRegistration);
            sink.assertOpenedByThisThread();
            sink.close();
        }

        @Test
        @DisplayName("coordinator: the head is written before anything else, also when the status cannot be read")
        void coordinator() {
            var coordinator = mock(IConversationCoordinator.class);
            when(coordinator.getStatus()).thenThrow(new IllegalStateException("down"));

            var admin = new RestCoordinatorAdmin(coordinator);
            admin.responseHead = HEAD;

            admin.streamEvents(sink, SSE);

            sink.assertOpenedByThisThread();
            sink.close();
        }

        @Test
        @DisplayName("cluster: the head is written before the activity listener is registered")
        @SuppressWarnings("unchecked")
        void cluster() {
            var activity = mock(ClusterActivityLog.class);
            var seenAtRegistration = new ArrayList<String>();
            when(activity.addListener(any(Consumer.class), anyBoolean())).thenAnswer(invocation -> {
                seenAtRegistration.addAll(sink.frames());
                return true;
            });
            var admin = new RestClusterAdmin(mock(ClusterAdminService.class), activity, mock(SecurityIdentity.class, RETURNS_DEEP_STUBS));
            admin.responseHead = HEAD;

            admin.streamActivity(sink, SSE);

            assertEquals(List.of("head"), seenAtRegistration);
            assertEquals(List.of("head", "ping"), sink.frames());
            sink.assertOpenedByThisThread();
            admin.close();
        }
    }

    @Nested
    @DisplayName("writing the head through the request")
    class Head {

        private final HttpServerResponse response = mock(HttpServerResponse.class);
        private final CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        private final FakeSse.Sink sink = new FakeSse.Sink(false);

        private void request() {
            var context = mock(RoutingContext.class);
            when(context.response()).thenReturn(response);
            when(current.getCurrent()).thenReturn(context);
        }

        @Test
        @DisplayName("writes the head RESTEasy Reactive would have written, and no frame")
        void writesHeadOnly() {
            request();
            when(response.headWritten()).thenReturn(false, true);
            when(response.writeHead()).thenReturn(Future.succeededFuture());

            new SseResponseHead(current).open(sink, SSE);

            var order = inOrder(response);
            order.verify(response).setStatusCode(200);
            order.verify(response).putHeader(HttpHeaders.CONTENT_TYPE, MediaType.SERVER_SENT_EVENTS);
            order.verify(response).setChunked(true);
            order.verify(response).writeHead();
            assertEquals(0, sink.written(), "a frame would reach the client as an event");
        }

        @Test
        @DisplayName("leaves a head that is already written alone")
        void headAlreadyWritten() {
            request();
            when(response.headWritten()).thenReturn(true);

            new SseResponseHead(current).open(sink, SSE);

            verify(response, never()).writeHead();
            assertEquals(0, sink.written());
        }

        @Test
        @DisplayName("falls back to a comment frame when there is no current request")
        void noRequest() {
            new SseResponseHead(current).open(sink, SSE);

            assertEquals(1, sink.comments());
        }

        @Test
        @DisplayName("falls back to a comment frame when the head cannot be written")
        void writeFails() {
            request();
            when(response.writeHead()).thenThrow(new IllegalStateException("closed"));

            new SseResponseHead(current).open(sink, SSE);

            assertEquals(1, sink.comments());
        }
    }
}
