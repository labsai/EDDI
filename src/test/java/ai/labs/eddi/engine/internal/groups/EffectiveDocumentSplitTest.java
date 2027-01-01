/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.internal.groups;

import ai.labs.eddi.configs.groups.DocumentSplitConfigValidator;
import ai.labs.eddi.configs.groups.model.AgentGroupConfiguration.DocumentSplitConfig;
import ai.labs.eddi.engine.documents.DocumentBounds;
import ai.labs.eddi.engine.documents.DocumentSettings;
import ai.labs.eddi.engine.internal.groups.EffectiveDocumentSplit.AssignmentKind;
import ai.labs.eddi.engine.internal.groups.EffectiveDocumentSplit.MergeStrategy;
import ai.labs.eddi.engine.internal.groups.EffectiveDocumentSplit.UnitFailure;
import ai.labs.eddi.modules.ingestion.extract.document.SplitConfig;
import ai.labs.eddi.modules.ingestion.extract.document.SplitStrategy;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("EffectiveDocumentSplit — the group defaults of D§14")
class EffectiveDocumentSplitTest {

    private static DocumentSplitConfig enabledOnly() {
        return new DocumentSplitConfig(true, null, null, null, null, null, null, null, null, null, null);
    }

    @Test
    @DisplayName("null → does not run; it is a switch, not a defaults block")
    void nullBlock_doesNotRun() {
        assertFalse(EffectiveDocumentSplit.resolve(null, DocumentSettings.none()).runs());
        assertFalse(EffectiveDocumentSplit.off().runs());
    }

    @Test
    @DisplayName("a block with enabled false or unset does not run")
    void enabledNotTrue_doesNotRun() {
        assertFalse(EffectiveDocumentSplit.resolve(new DocumentSplitConfig(false, null, null, null, null, null, null, null, null, null, null),
                DocumentSettings.none()).runs());
        assertFalse(EffectiveDocumentSplit.resolve(new DocumentSplitConfig(null, null, null, null, null, null, null, null, null, null, null),
                DocumentSettings.none()).runs());
    }

    @Test
    @DisplayName("every default of the D§14 group JSON")
    void everyDefault() {
        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(enabledOnly(), DocumentSettings.none());

        assertTrue(split.runs());
        assertEquals(new SplitConfig(SplitStrategy.AUTO, 10, 12_000, 500, 40), split.split());
        assertEquals("Summarize '{unit.title}' (pages {unit.pages}) of {document.name} in at most 200 words.", split.perUnitInstruction());
        assertEquals(AssignmentKind.ROUND_ROBIN, split.assignment().kind());
        assertEquals(6, split.maxUnitsPerMember());
        assertEquals(4, split.maxParallelUnits());
        assertTrue(split.waitForStructure());
        assertEquals(MergeStrategy.MODERATOR_SYNTHESIS, split.mergeStrategy());
        assertEquals(60_000, split.mergeMaxInputTokens());
        assertEquals(0.40, split.maxCostPerUnit());
        assertEquals(UnitFailure.NOTE_GAP, split.onUnitFailure());
        assertTrue(split.retryOnOtherMember());
        assertTrue(split.warnings().isEmpty(), split.warnings().toString());
    }

    @Test
    @DisplayName("designer values win")
    void designerValuesWin() {
        var block = new DocumentSplitConfig(true, new DocumentSplitConfig.Split("PAGES", 5, 8_000, 100, 20), "Read {unit.pages}.",
                "ROLE:analyst", 3, 2, false, null, null, null, null);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none());

        assertEquals(new SplitConfig(SplitStrategy.PAGES, 5, 8_000, 100, 20), split.split());
        assertEquals("Read {unit.pages}.", split.perUnitInstruction());
        assertEquals(AssignmentKind.ROLE, split.assignment().kind());
        assertEquals("analyst", split.assignment().role());
        assertEquals(3, split.maxUnitsPerMember());
        assertEquals(2, split.maxParallelUnits());
        assertFalse(split.waitForStructure());
    }

    @Test
    @DisplayName("an operator default for split.* wins over the group's built-in and loses to the designer; a bound clamps both")
    void operatorDefaultsAndBounds() {
        var settings = DocumentSettings.of(Map.of("split.maxUnitTokens", "8000", "split.maxUnits", "25"), DocumentBounds.none());
        EffectiveDocumentSplit fromDefault = EffectiveDocumentSplit.resolve(enabledOnly(), settings);
        assertEquals(8_000, fromDefault.split().maxUnitTokens());
        assertEquals(25, fromDefault.split().maxUnits(), "the operator's maxUnits replaces the group's 40");

        var designer = new DocumentSplitConfig(true, new DocumentSplitConfig.Split(null, null, 9_000, null, null), null, null, null, null,
                null, null, null, null, null);
        assertEquals(9_000, EffectiveDocumentSplit.resolve(designer, settings).split().maxUnitTokens());

        var bounded = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("split.maxUnitTokens", 6_000)));
        EffectiveDocumentSplit clamped = EffectiveDocumentSplit.resolve(designer, bounded);
        assertEquals(6_000, clamped.split().maxUnitTokens());
        assertTrue(clamped.warnings().stream().anyMatch(w -> w.startsWith("documentSplit.split.maxUnitTokens")), clamped.warnings().toString());
    }

    @Test
    @DisplayName("a stored value whose key is not available resolves to its default, with a warning")
    void nonLiveKeys_resolveToTheirDefaults() {
        var block = new DocumentSplitConfig(true, null, null, "BID", null, null, null, new DocumentSplitConfig.Merge("HIERARCHICAL", 1_000), null,
                null, null);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none());

        assertEquals(AssignmentKind.ROUND_ROBIN, split.assignment().kind());
        assertEquals(MergeStrategy.MODERATOR_SYNTHESIS, split.mergeStrategy());
        assertEquals(60_000, split.mergeMaxInputTokens());
        assertEquals(3, split.warnings().size(), split.warnings().toString());
    }

    @Test
    @DisplayName("WP 3.3's keys are read from the stored block")
    void wp33Keys_areRead() {
        var block = new DocumentSplitConfig(true, null, null, null, null, null, null, new DocumentSplitConfig.Merge("CONCATENATE", null), 9.0,
                "FAIL", false);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none());

        assertEquals(MergeStrategy.CONCATENATE, split.mergeStrategy());
        assertEquals(9.0, split.maxCostPerUnit());
        assertEquals(UnitFailure.FAIL, split.onUnitFailure());
        assertFalse(split.retryOnOtherMember());
        assertTrue(split.warnings().isEmpty(), split.warnings().toString());
    }

    @Test
    @DisplayName("a stored maxCostPerUnit of zero or less resolves to the default, with a warning")
    void nonPositiveCost_default() {
        var block = new DocumentSplitConfig(true, null, null, null, null, null, null, null, 0.0, null, null);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none());

        assertEquals(EffectiveDocumentSplit.DEFAULT_MAX_COST_PER_UNIT, split.maxCostPerUnit());
        assertTrue(split.warnings().stream().anyMatch(w -> w.contains("maxCostPerUnit must be above 0")), split.warnings().toString());
    }

    @Test
    @DisplayName("once WP 3.3 makes its keys live, the designer's values are read")
    void liveSeam_readsTheWp33Keys() {
        Set<String> live = new HashSet<>(DocumentSplitConfigValidator.LIVE_KEYS);
        live.addAll(Set.of("merge.strategy=CONCATENATE", "merge.maxInputTokens", "maxCostPerUnit", "onUnitFailure=FAIL", "retryOnOtherMember"));
        var block = new DocumentSplitConfig(true, null, null, null, null, null, null, new DocumentSplitConfig.Merge("CONCATENATE", 1_000), 0.1,
                "FAIL", false);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none(), live);

        assertEquals(MergeStrategy.CONCATENATE, split.mergeStrategy());
        assertEquals(1_000, split.mergeMaxInputTokens());
        assertEquals(0.1, split.maxCostPerUnit());
        assertEquals(UnitFailure.FAIL, split.onUnitFailure());
        assertFalse(split.retryOnOtherMember());
    }

    @Test
    @DisplayName("stored counts below 1 or above the ceiling never break a run")
    void outOfRangeCounts_areRepairedAtRunTime() {
        var block = new DocumentSplitConfig(true, null, null, null, 0, 1_000, null, null, null, null, null);

        EffectiveDocumentSplit split = EffectiveDocumentSplit.resolve(block, DocumentSettings.none());

        assertEquals(6, split.maxUnitsPerMember());
        assertEquals(DocumentSplitConfigValidator.MAX_PARALLEL_UNITS, split.maxParallelUnits());
    }
}
