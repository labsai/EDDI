/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.pricing;

import ai.labs.eddi.utils.LogCaptureSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("ConfiguredPrices: the operator's maximums")
class ConfiguredPricesTest {

    @AfterEach
    void reset() {
        ConfiguredPrices.setMaximums(ConfiguredPrices.DEFAULT_MAX_PER_1M_TOKENS, ConfiguredPrices.DEFAULT_MAX_PER_UNIT);
    }

    @Test
    @DisplayName("1000 and 10 by default; a raised maximum is followed at save and at run time")
    void theMaximumIsASetting() {
        assertFalse(ConfiguredPrices.isOutOfRange(1_000.0));
        assertTrue(ConfiguredPrices.isOutOfRange(1_000.01));
        assertEquals(10.0, ConfiguredPrices.clampPerCall(10.5, "tool 'x'"));

        ConfiguredPrices.setMaximums(5_000, 50);
        assertFalse(ConfiguredPrices.isOutOfRange(5_000.0));
        assertEquals(10.5, ConfiguredPrices.clampPerCall(10.5, "tool 'x'"));
        List<String> violations = new ArrayList<>();
        ConfiguredPrices.checkTokenPrice(5_001.0, "f", violations);
        ConfiguredPrices.checkUnitPrice(50.5, "g", violations);
        ConfiguredPrices.checkUnitPrice(50.0, "h", violations);
        assertEquals(List.of("f must be a number between 0 and 5000 (USD per 1M tokens), got: 5001.0",
                "g must be a number between 0 and 50 (USD), got: 50.5"), violations);
    }

    @Test
    @DisplayName("a setting above its ceiling is lowered to it, an unusable one is the default, and both are logged")
    void theSettingIsBounded() {
        var logged = LogCaptureSupport.captureRecordsOf(ConfiguredPrices.class, () -> ConfiguredPrices.setMaximums(1e9, Double.NaN));
        assertEquals(10_000, ConfiguredPrices.maxPerMillionTokens());
        assertEquals(10, ConfiguredPrices.maxPerUnit());
        assertEquals(2, logged.size(), logged.toString());

        ConfiguredPrices.setMaximums(0, Double.POSITIVE_INFINITY);
        assertEquals(1_000, ConfiguredPrices.maxPerMillionTokens());
        assertEquals(100, ConfiguredPrices.maxPerUnit());
    }

    @Test
    @DisplayName("the log line for an ignored price names the document")
    void theIgnoredPriceIsNamed() {
        var logged = LogCaptureSupport.captureRecordsOf(ConfiguredPrices.class,
                () -> ConfiguredPrices.warnIgnored("userMemoryConfig.dream of agent a-42", 4_242.0, null));
        assertTrue(logged.getFirst().message().contains("userMemoryConfig.dream of agent a-42"), logged.toString());
    }
}
