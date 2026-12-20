/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.library;

import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("LibraryRetention — what a saved document keeps")
class LibraryRetentionTest {

    @Test
    @DisplayName("a designer value only shortens the deployment's retention")
    void onlyShortens() {
        assertEquals(30, LibraryRetention.forDocument(30, 365, false));
        assertNull(LibraryRetention.forDocument(365, 365, false), "equal: the deployment's");
        assertNull(LibraryRetention.forDocument(500, 365, false), "longer: the deployment's");
        assertNull(LibraryRetention.forDocument(null, 365, true), "unset: the deployment's");
        assertNull(LibraryRetention.forDocument(-3, 365, true));
        assertEquals(500, LibraryRetention.forDocument(500, 0, false), "against an unlimited deployment any positive value shortens");
    }

    @Test
    @DisplayName("0 (keep until removed) lengthens, so it applies only when the operator allows it")
    void zeroNeedsTheOperator() {
        assertNull(LibraryRetention.forDocument(0, 365, false));
        assertEquals(0, LibraryRetention.forDocument(0, 365, true));
    }

    @Test
    @DisplayName("defaults: unlimited not allowed, grace 30 days")
    void defaults() {
        assertFalse(LibraryRetention.unlimitedAllowed());
        assertEquals(30, LibraryRetention.removalGraceDays());
        assertFalse(DocumentSettings.none().libraryUnlimitedRetentionAllowed());
        assertTrue(DocumentSettings.none().withUnlimitedRetention().libraryUnlimitedRetentionAllowed());
        assertFalse(new DocumentSettings().libraryUnlimitedRetentionAllowed(), "not set in the test configuration");
        assertEquals(30, new DocumentSettings().libraryRemovalGraceDays());
        assertEquals(30, DocumentSettings.none().libraryRemovalGraceDays());
    }

    @Test
    @DisplayName("libraryRetentionFor applies the rule against the deployment's retention (365)")
    void settingsApplyTheRule() {
        DocumentSettings settings = DocumentSettings.none();
        assertEquals(7, settings.libraryRetentionFor(7));
        assertNull(settings.libraryRetentionFor(400));
        assertNull(settings.libraryRetentionFor(0));
        assertEquals(0, settings.withUnlimitedRetention().libraryRetentionFor(0));
    }

    private static EffectiveDocumentsConfig resolve(Integer retentionDays, DocumentSettings settings) {
        DocumentsConfig config = new DocumentsConfig();
        DocumentsConfig.Library library = new DocumentsConfig.Library();
        library.setRetentionDays(retentionDays);
        config.setLibrary(library);
        return EffectiveDocumentsConfig.resolve(config, settings);
    }

    @Test
    @DisplayName("deploy: a stored 0 the operator does not allow becomes the deployment's, with a warning, never a throw")
    void resolveIgnoresDisallowedZero() {
        EffectiveDocumentsConfig refused = resolve(0, DocumentSettings.none());
        assertNull(refused.library().retentionDays());
        assertTrue(refused.clampWarnings().stream().anyMatch(w -> w.contains("retentionDays is 0")), refused.clampWarnings().toString());

        EffectiveDocumentsConfig allowed = resolve(0, DocumentSettings.none().withUnlimitedRetention());
        assertEquals(0, allowed.library().retentionDays());
        assertTrue(allowed.clampWarnings().isEmpty(), allowed.clampWarnings().toString());
    }

    @Test
    @DisplayName("deploy: a value above the bound is clamped to it with a warning")
    void resolveClamps() {
        EffectiveDocumentsConfig clamped = resolve(900,
                DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("library.retentionDays", 730))));
        assertEquals(730, clamped.library().retentionDays());
        assertFalse(clamped.clampWarnings().isEmpty());
        assertEquals(30, resolve(30, DocumentSettings.none()).library().retentionDays());
        assertNull(resolve(null, DocumentSettings.none()).library().retentionDays());
    }

    @Test
    @DisplayName("deploy: a positive retention clamped to a bound below one day never becomes unlimited")
    void resolveNeverTurnsFiniteIntoUnlimited() {
        EffectiveDocumentsConfig e = resolve(7,
                DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("library.retentionDays", 0))).withUnlimitedRetention());
        assertNull(e.library().retentionDays());
        assertTrue(e.clampWarnings().stream().anyMatch(w -> w.contains("no whole day")), e.clampWarnings().toString());
    }
}
