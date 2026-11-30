/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal;

import ai.labs.eddi.engine.api.IConversationService.StreamingResponseHandler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;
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
}
