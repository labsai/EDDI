/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails.impl;

import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.modules.llm.guardrails.GuardrailContext;
import ai.labs.eddi.modules.llm.guardrails.GuardrailPhase;
import ai.labs.eddi.modules.llm.guardrails.GuardrailVerdict;
import ai.labs.eddi.modules.llm.impl.ChatModelRegistry;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The call's deadline is the guardrail's own timeout, with the turn's deadline
 * applied at each wait: time spent preparing the messages is taken off once.
 */
@DisplayName("GuardrailModelClient — the budget survives message preparation")
class GuardrailModelClientBudgetTest {

    @Test
    @DisplayName("slow message preparation does not use up the model lookup's budget twice when the turn's deadline is the binding limit")
    void preparationTimeIsTakenOffOnce() throws Exception {
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        var model = ClassifierGuardrailTest.StubModel.answering("fine");
        when(registry.getOrCreate(eq("ollama"), any(), any())).thenReturn(model);
        var client = new GuardrailModelClient("Test guardrail", "eddi-guardrail-test-", () -> Timer.builder("eddi.test.guardrail.duration"),
                "unavailable", "unparseable", registry, null, new SimpleMeterRegistry());
        // A turn with 3 s left; preparing the messages takes 1.7 s, more than half of
        // it.
        TurnDeadline deadline = TurnDeadline.of(Clock.systemUTC(), System.currentTimeMillis(), 3_000L, 0L);
        var context = new GuardrailContext(GuardrailPhase.INPUT, "task", "conv", "agent",
                Map.of("provider", "ollama", "model", "shieldgemma:2b", "baseUrl", "http://classifier.guardrails.svc:11434"), List.of(), null,
                deadline);
        var call = new GuardrailModelClient.Call(Set.of(), 5_000, () -> {
            try {
                Thread.sleep(1_700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of(UserMessage.from("screened"));
        }, null, (answer, cost) -> new GuardrailModelClient.Interpretation("ok", GuardrailVerdict.allow()));

        GuardrailVerdict verdict = client.evaluate(context, call);

        assertEquals(GuardrailVerdict.Kind.ALLOW, verdict.kind());
        assertFalse(model.requests.isEmpty(), "the provider was reached: the lookup was not refused for a budget it still had");
    }
}
