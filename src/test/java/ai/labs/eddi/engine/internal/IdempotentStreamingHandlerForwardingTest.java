/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import ai.labs.eddi.engine.memory.model.ConversationState;
import ai.labs.eddi.engine.memory.model.SimpleConversationMemorySnapshot;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("IdempotentStreamingHandler — event forwarding")
class IdempotentStreamingHandlerForwardingTest {

    @Test
    @DisplayName("llm_retry reaches the caller's stream for a keyed request too")
    void llmRetryIsForwarded() throws Exception {
        var delegate = mock(StreamingResponseHandler.class);
        var type = Class.forName("ai.labs.eddi.engine.internal.ConversationService$IdempotentStreamingHandler");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var handler = (StreamingResponseHandler) constructor.newInstance(delegate, mock(TurnIdempotencyService.class), "conv", "key");

        handler.onLlmRetry("invalid_json", 1);

        verify(delegate).onLlmRetry("invalid_json", 1);
    }

    @Test
    @DisplayName("guardrail_triggered reaches the caller's stream for a keyed request too")
    void guardrailTriggeredIsForwarded() throws Exception {
        var delegate = mock(StreamingResponseHandler.class);
        var type = Class.forName("ai.labs.eddi.engine.internal.ConversationService$IdempotentStreamingHandler");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var handler = (StreamingResponseHandler) constructor.newInstance(delegate, mock(TurnIdempotencyService.class), "conv", "key");

        handler.onGuardrailTriggered("prompt-injection", "input", "block", "support");

        verify(delegate).onGuardrailTriggered("prompt-injection", "input", "block", "support");
    }

    @Test
    @DisplayName("stream_retracted and the retract capability reach the caller's stream for a keyed request too")
    void streamRetractedIsForwarded() throws Exception {
        var delegate = mock(StreamingResponseHandler.class);
        when(delegate.canRetractStreamedText()).thenReturn(true);
        var type = Class.forName("ai.labs.eddi.engine.internal.ConversationService$IdempotentStreamingHandler");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        var handler = (StreamingResponseHandler) constructor.newInstance(delegate, mock(TurnIdempotencyService.class), "conv", "key");

        handler.onStreamRetracted("retry", "support", 3);

        verify(delegate).onStreamRetracted("retry", "support", 3);
        assertTrue(handler.canRetractStreamedText());
    }

    @Test
    @DisplayName("the turn handle reaches the caller's stream for a keyed request too")
    void turnBoundIsForwarded() throws Exception {
        var delegate = mock(StreamingResponseHandler.class);
        var handler = handler(delegate, mock(TurnIdempotencyService.class));
        var turn = new Object();

        handler.onTurnBound(turn);

        verify(delegate).onTurnBound(turn);
    }

    @Test
    @DisplayName("a cancelled turn's outcome carries the cancel to the requests waiting on its key")
    void cancelIsCarriedInTheOutcome() throws Exception {
        var delegate = mock(StreamingResponseHandler.class);
        var idempotency = mock(TurnIdempotencyService.class);
        var handler = handler(delegate, idempotency);
        var snapshot = new SimpleConversationMemorySnapshot();
        snapshot.setConversationState(ConversationState.EXECUTION_INTERRUPTED);

        handler.onCancelRequested();
        handler.onComplete(snapshot);

        verify(idempotency).complete(eq("conv"), eq("key"), argThat(outcome -> outcome.cancelRequested() && !outcome.skipped()));
        verify(delegate).onCancelRequested();
        verify(delegate).onComplete(snapshot);
    }

    @Test
    @DisplayName("a turn nobody cancelled completes its waiters without the cancel mark")
    void uncancelledOutcome() throws Exception {
        var idempotency = mock(TurnIdempotencyService.class);
        var handler = handler(mock(StreamingResponseHandler.class), idempotency);

        handler.onComplete(new SimpleConversationMemorySnapshot());

        verify(idempotency).complete(eq("conv"), eq("key"), argThat(outcome -> !outcome.cancelRequested()));
    }

    private static StreamingResponseHandler handler(StreamingResponseHandler delegate, TurnIdempotencyService idempotency)
            throws Exception {
        var type = Class.forName("ai.labs.eddi.engine.internal.ConversationService$IdempotentStreamingHandler");
        var constructor = type.getDeclaredConstructors()[0];
        constructor.setAccessible(true);
        return (StreamingResponseHandler) constructor.newInstance(delegate, idempotency, "conv", "key");
    }
}
