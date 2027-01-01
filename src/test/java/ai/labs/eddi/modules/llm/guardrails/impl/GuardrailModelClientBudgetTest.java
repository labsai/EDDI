/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails.impl;

import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.configs.shared.TurnDeadline;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.modules.llm.guardrails.GuardrailContext;
import ai.labs.eddi.modules.llm.guardrails.GuardrailPhase;
import ai.labs.eddi.modules.llm.guardrails.GuardrailUndecidedException;
import ai.labs.eddi.modules.llm.guardrails.GuardrailVerdict;
import ai.labs.eddi.modules.llm.guardrails.PaidCallGate;
import ai.labs.eddi.modules.llm.impl.ChatModelRegistry;
import ai.labs.eddi.modules.llm.impl.RestrictedProviderPointing;
import ai.labs.eddi.modules.llm.impl.UnpricedCallPolicy;
import dev.langchain4j.data.message.UserMessage;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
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

    @Test
    @DisplayName("a plaintext key whose endpoint an editor's variable decides: no model is looked up, and the guardrail is undecided")
    void literalCredentialBesideASteeredEndpoint() throws Exception {
        ChatModelRegistry registry = mock(ChatModelRegistry.class);
        doThrow(new RestrictedProviderPointing.SteerableException("refused")).when(registry).requireLiteralCredentialStays(eq("openai"),
                argThat(parameters -> "${vars:llm}".equals(parameters.get("baseUrl"))));
        var client = new GuardrailModelClient("Test guardrail", "eddi-guardrail-test-", () -> Timer.builder("eddi.test.guardrail.duration"),
                "unavailable", "unparseable", registry, null, new SimpleMeterRegistry());
        var context = new GuardrailContext(GuardrailPhase.INPUT, "task", "conv", "agent",
                Map.of("provider", "openai", "apiKey", "LITERAL-KEY-0123456789", "baseUrl", "${vars:llm}"), List.of(), null, null);
        var call = new GuardrailModelClient.Call(Set.of(), 5_000, () -> List.of(UserMessage.from("screened")), null,
                (answer, cost) -> new GuardrailModelClient.Interpretation("ok", GuardrailVerdict.allow()));

        assertThrows(GuardrailUndecidedException.class, () -> client.evaluate(context, call));
        verify(registry, never()).getOrCreate(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({"true", "false"})
    @DisplayName("REFUSE_WHEN_BUDGETED: a guardrail model without a price is refused exactly when the conversation has a ceiling")
    void unpricedModelUnderACeiling(boolean ceiling) throws Exception {
        ModelPriceCatalogs.publish(
                PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.REFUSE_WHEN_BUDGETED, null, null, List.of()), UnpricedPolicy.ALLOW));
        try {
            ChatModelRegistry registry = mock(ChatModelRegistry.class);
            var model = ClassifierGuardrailTest.StubModel.answering("fine");
            when(registry.getOrCreate(eq("ollama"), any(), any())).thenReturn(model);
            var client = new GuardrailModelClient("Test guardrail", "eddi-guardrail-test-", () -> Timer.builder("eddi.test.guardrail.duration"),
                    "unavailable", "unparseable", registry, null, new SimpleMeterRegistry());
            var spend = new PaidCallGate() {
                @Override
                public PaidCall begin(double expectedUsd) {
                    return PaidCall.ADMITTED;
                }

                @Override
                public boolean ceilingApplies() {
                    return ceiling;
                }
            };
            var context = new GuardrailContext(GuardrailPhase.INPUT, "task", "conv", "agent",
                    Map.of("provider", "ollama", "model", "no-price-known", "baseUrl", "http://classifier.guardrails.svc:11434"), List.of(), null,
                    null).withSpend(spend);
            var call = new GuardrailModelClient.Call(Set.of(), 5_000, () -> List.of(UserMessage.from("screened")), null,
                    (answer, cost) -> new GuardrailModelClient.Interpretation("ok", GuardrailVerdict.allow()));

            if (ceiling) {
                var undecided = assertThrows(GuardrailUndecidedException.class, () -> client.evaluate(context, call));
                assertEquals(UnpricedCallPolicy.REASON, undecided.getMessage());
                assertTrue(model.requests.isEmpty());
            } else {
                assertEquals(GuardrailVerdict.Kind.ALLOW, client.evaluate(context, call).kind());
            }
        } finally {
            ModelPriceCatalogs.publish(null);
        }
    }
}
