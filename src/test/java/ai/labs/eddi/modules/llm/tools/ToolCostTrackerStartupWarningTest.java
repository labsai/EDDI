/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.tools;

import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.event.Observes;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * rt681 llm F5: an invalid {@code eddi.tools.websearch.price-per-call} is
 * reported at startup, as docs/configuration-reference.md promises — not by the
 * {@code @PostConstruct} of a bean that is created at the first tool call.
 */
class ToolCostTrackerStartupWarningTest {

    @Test
    void theWarningIsLoggedByAStartupObserver() throws Exception {
        Method observer = ToolCostTracker.class.getDeclaredMethod("logConfigurationWarnings", StartupEvent.class);
        Parameter event = observer.getParameters()[0];
        assertTrue(event.isAnnotationPresent(Observes.class), "the method must observe StartupEvent");
    }

    @Test
    void anInvalidPriceIsWarnedAbout() {
        String warning = ToolCostTracker.invalidWebSearchPriceWarning("abc");
        assertNotNull(warning);
        assertTrue(warning.startsWith("eddi.tools.websearch.price-per-call=abc is not a finite, non-negative number"), warning);
        assertNotNull(ToolCostTracker.invalidWebSearchPriceWarning("-1"));
        assertNotNull(ToolCostTracker.invalidWebSearchPriceWarning("NaN"));
    }

    @Test
    void anUnsetOrValidPriceIsNot() {
        assertNull(ToolCostTracker.invalidWebSearchPriceWarning(""));
        assertNull(ToolCostTracker.invalidWebSearchPriceWarning("0.004"));
        assertNull(ToolCostTracker.invalidWebSearchPriceWarning("0"));
    }
}
