/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.model;

import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The {@code documents.large} keys WP-4.4a makes live: the thresholds (which a
 * designer may only lower), {@code processOnUpload} and {@code onReady}
 * ({@code CONTINUE} is not live).
 */
class LargeDocumentsConfigTest {

    private static final DocumentBounds BUILT_IN = DocumentBounds.of(Map.of("large.thresholdPages", 80, "large.thresholdBytes", 10_485_760L));

    private static DocumentsConfig large(Integer pages, Long bytes, Boolean processOnUpload, String onReady) {
        DocumentsConfig config = new DocumentsConfig();
        DocumentsConfig.Large large = new DocumentsConfig.Large();
        large.setThresholdPages(pages);
        large.setThresholdBytes(bytes);
        large.setProcessOnUpload(processOnUpload);
        large.setOnReady(onReady);
        config.setLarge(large);
        return config;
    }

    private static void validate(DocumentsConfig config, DocumentBounds bounds) {
        DocumentsConfigValidator.validate(config, "task.documents", DocumentsConfigValidator.LIVE_KEYS, bounds);
    }

    @Test
    void theLargeKeysAreLive() {
        assertDoesNotThrow(() -> validate(large(40, 5_000_000L, true, "NONE"), BUILT_IN));
        assertDoesNotThrow(() -> validate(large(null, null, false, "NOTE"), BUILT_IN));
    }

    @Test
    void onReadyContinueIsRefusedAtSave() {
        var e = assertThrows(IllegalArgumentException.class, () -> validate(large(null, null, null, "CONTINUE"), BUILT_IN));
        assertTrue(e.getMessage().contains("task.documents.large.onReady"), e.getMessage());
    }

    @Test
    void aDesignerMayOnlyLowerTheThresholds() {
        var pages = assertThrows(IllegalArgumentException.class, () -> validate(large(81, null, null, null), BUILT_IN));
        assertTrue(pages.getMessage().contains(DocumentBounds.LARGE_THRESHOLD_PAGES_PROPERTY), pages.getMessage());
        var bytes = assertThrows(IllegalArgumentException.class, () -> validate(large(null, 10_485_761L, null, null), BUILT_IN));
        assertTrue(bytes.getMessage().contains(DocumentBounds.LARGE_THRESHOLD_BYTES_PROPERTY), bytes.getMessage());
        assertDoesNotThrow(() -> validate(large(80, 10_485_760L, null, null), BUILT_IN));
    }

    @Test
    void theLiveSetHasNoContinue() {
        assertFalse(DocumentsConfigValidator.LIVE_KEYS.contains("large.onReady=CONTINUE"));
        assertFalse(DocumentsConfigValidator.LIVE_KEYS.contains("large.onReady"));
    }

    @Test
    void anAgentThatSetsNoThresholdGetsTheOperatorsRaisedValueWithoutAWarning() {
        var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.thresholdPages", 200, "large.thresholdBytes", 50_000_000L)));

        EffectiveDocumentsConfig effective = EffectiveDocumentsConfig.resolve(new DocumentsConfig(), settings);

        assertEquals(200, effective.large().thresholdPages());
        assertEquals(50_000_000L, effective.large().thresholdBytes());
        assertTrue(effective.clampWarnings().isEmpty(), effective.clampWarnings().toString());
    }

    @Test
    void anAgentThatSetsNoThresholdGetsTheOperatorsLoweredValueWithoutAWarning() {
        var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.thresholdPages", 40, "large.thresholdBytes", 1_000_000L)));

        EffectiveDocumentsConfig effective = EffectiveDocumentsConfig.resolve(null, settings);

        assertEquals(40, effective.large().thresholdPages());
        assertEquals(1_000_000L, effective.large().thresholdBytes());
        assertTrue(effective.clampWarnings().isEmpty(), effective.clampWarnings().toString());
    }

    @Test
    void aStoredThresholdAboveTheBoundIsClampedAtDeploy() {
        var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("large.thresholdPages", 40)));

        EffectiveDocumentsConfig effective = EffectiveDocumentsConfig.resolve(large(100, null, null, null), settings);

        assertEquals(40, effective.large().thresholdPages());
        assertFalse(effective.clampWarnings().isEmpty());
    }

    @Test
    void theDesignersValuesApply() {
        EffectiveDocumentsConfig effective = EffectiveDocumentsConfig.resolve(large(20, 2_000_000L, true, "NONE"),
                DocumentSettings.of(Map.of(), BUILT_IN));

        assertEquals(20, effective.large().thresholdPages());
        assertEquals(2_000_000L, effective.large().thresholdBytes());
        assertTrue(effective.large().processOnUpload());
        assertEquals(EffectiveDocumentsConfig.OnReady.NONE, effective.large().onReady());
    }

    @Test
    void theBuiltInsAreTheDesignsDefaults() {
        EffectiveDocumentsConfig effective = EffectiveDocumentsConfig.defaults();

        assertEquals(80, effective.large().thresholdPages());
        assertEquals(10_485_760L, effective.large().thresholdBytes());
        assertFalse(effective.large().processOnUpload());
        assertEquals(EffectiveDocumentsConfig.OnReady.NOTE, effective.large().onReady());
    }
}
