/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.guardrails;

import ai.labs.eddi.modules.llm.guardrails.impl.PiiRedactionGuardrail;
import ai.labs.eddi.modules.llm.guardrails.impl.RegexFilterGuardrail;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.GuardrailConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("GuardrailService — streaming: buffer | retract")
class GuardrailServiceStreamingModeTest {

    private final GuardrailService service = new GuardrailService(List.of(new RegexFilterGuardrail(), new PiiRedactionGuardrail()),
            new SimpleMeterRegistry());

    private static GuardrailConfig guardrail(String type, String action, String streaming) {
        var config = new GuardrailConfig();
        config.setType(type);
        config.setAction(action);
        config.setStreaming(streaming);
        config.setParameters(Map.of("patterns", "x+"));
        return config;
    }

    @Test
    @DisplayName("a retracting guardrail does not force buffering; a buffering one next to it still does")
    void buffering() {
        var retract = guardrail(RegexFilterGuardrail.TYPE, "redact", "retract");
        var buffer = guardrail(RegexFilterGuardrail.TYPE, "block", null);
        assertFalse(GuardrailService.requiresBuffering(List.of(retract)));
        assertTrue(GuardrailService.retractsStreamedText(List.of(retract)));
        assertTrue(GuardrailService.requiresBuffering(List.of(retract, buffer)));
        assertTrue(GuardrailService.requiresBuffering(List.of(guardrail(RegexFilterGuardrail.TYPE, "redact", "buffer"))));
        assertFalse(GuardrailService.retractsStreamedText(List.of(guardrail(RegexFilterGuardrail.TYPE, "warn", "retract"))),
                "a warn guardrail changes nothing, so there is nothing to retract");
    }

    @Test
    @DisplayName("an unknown value, or retract on an input guardrail, is refused at deploy")
    void validation() {
        assertEquals(List.of("outputGuardrails[0]: streaming must be 'buffer' or 'retract'"),
                service.validate("outputGuardrails", List.of(guardrail(RegexFilterGuardrail.TYPE, "block", "later"))));
        assertEquals(1, service.validate(GuardrailService.LIST_INPUT, List.of(guardrail(RegexFilterGuardrail.TYPE, "block", "retract"))).size());
        assertTrue(service.validate("outputGuardrails", List.of(guardrail(RegexFilterGuardrail.TYPE, "block", "RETRACT"))).isEmpty());
    }

    @Test
    @DisplayName("retract on a safety guardrail (PII) is refused at deploy; on a quality check it is allowed")
    void safetyRefused() {
        var pii = guardrail(PiiRedactionGuardrail.TYPE, "redact", "retract");
        pii.setParameters(Map.of());
        assertTrue(service.validate("outputGuardrails", List.of(pii)).stream().anyMatch(p -> p.contains("streaming 'retract' is not allowed")));
        var piiBuffered = guardrail(PiiRedactionGuardrail.TYPE, "redact", "buffer");
        piiBuffered.setParameters(Map.of());
        assertTrue(service.validate("outputGuardrails", List.of(piiBuffered)).isEmpty());
        assertTrue(service.validate("outputGuardrails", List.of(guardrail(RegexFilterGuardrail.TYPE, "redact", "retract"))).isEmpty());
    }
}
