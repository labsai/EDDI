/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.lifecycle.ConversationEventSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@DisplayName("TextObservingEventSink")
class TextObservingEventSinkTest {

    @Test
    @DisplayName("overrides every method of ConversationEventSink, so no event is dropped for the wrapped stream")
    void overridesEveryEvent() {
        for (Method method : ConversationEventSink.class.getMethods()) {
            if (Modifier.isStatic(method.getModifiers())) {
                continue;
            }
            try {
                TextObservingEventSink.class.getDeclaredMethod(method.getName(), method.getParameterTypes());
            } catch (NoSuchMethodException e) {
                fail("TextObservingEventSink does not forward " + method);
            }
        }
    }

    @Test
    @DisplayName("remembers a forwarded token and passes it on")
    void remembersForwardedText() {
        var delegate = mock(ConversationEventSink.class);
        var sink = new TextObservingEventSink(delegate);

        sink.onToken("");
        assertFalse(sink.forwardedText(), "an empty token is no text");
        sink.onToken("hi");

        assertTrue(sink.forwardedText());
        verify(delegate).onToken("hi");
    }

    @Test
    @DisplayName("a fence reports whether text went out and stops every later event, so the answer cannot change afterwards")
    void fenceStopsLaterEvents() {
        var delegate = mock(ConversationEventSink.class);
        var sink = new TextObservingEventSink(delegate);

        assertFalse(sink.fence(), "nothing went out before the fence");
        sink.onToken("late");
        sink.onToolCall("tool");
        sink.onComplete();

        assertFalse(sink.forwardedText(), "a fenced token is not forwarded, so it is not text that reached the client");
        verify(delegate, never()).onToken("late");
        verify(delegate, never()).onToolCall("tool");
        verify(delegate, never()).onComplete();
    }

    @Test
    @DisplayName("a fence after a forwarded token reports it")
    void fenceAfterTextReportsIt() {
        var delegate = mock(ConversationEventSink.class);
        var sink = new TextObservingEventSink(delegate);

        sink.onToken("partial");

        assertTrue(sink.fence());
        verify(delegate).onToken("partial");
    }
    @Test
    @DisplayName("a fence does not wait behind a forward blocked on the client, reports its text, and stops every later token")
    void fenceDoesNotWaitForABlockedForward() throws Exception {
        var delegate = mock(ConversationEventSink.class);
        var writing = new CountDownLatch(1);
        var clientReads = new CountDownLatch(1);
        doAnswer(invocation -> {
            // A /v1 writer whose client stopped reading: the flush blocks.
            writing.countDown();
            clientReads.await(10, TimeUnit.SECONDS);
            return null;
        }).when(delegate).onToken("partial");
        var sink = new TextObservingEventSink(delegate);
        var forward = CompletableFuture.runAsync(() -> sink.onToken("partial"));
        assertTrue(writing.await(5, TimeUnit.SECONDS));
        try {
            boolean textWentOut = assertTimeoutPreemptively(Duration.ofSeconds(2), sink::fence,
                    "the fence must not wait for the blocked client write");
            assertTrue(textWentOut, "the admitted token counts as text that reached the client");
            sink.onToken("late");
            verify(delegate, never()).onToken("late");
        } finally {
            clientReads.countDown();
        }
        forward.get(5, TimeUnit.SECONDS);
    }
}
