/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents;

import ai.labs.eddi.engine.documents.EffectiveDocumentsConfig.Bridge;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.DocumentsConfigValidator;
import ai.labs.eddi.modules.llm.model.DocumentsDesignJson;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WP-8.2: the {@code documents.bridge} block — what saves, what is refused, and
 * what it resolves to.
 */
@DisplayName("documents.bridge — save and resolution")
class DocumentsBridgeConfigTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PATH = "langchain.task[0].documents";

    private static DocumentsConfig parse(String json) throws Exception {
        return MAPPER.readValue(json, DocumentsConfig.class);
    }

    @Test
    @DisplayName("the bridge keys are live, and the full sample saves")
    void sampleSaves() throws Exception {
        assertTrue(DocumentsConfigValidator.LIVE_KEYS.containsAll(DocumentsDesignJson.BRIDGE_KEYS));
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(parse(DocumentsDesignJson.BRIDGE_SET), PATH));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sk-live-abcdefghijklmnop", "${vault:key} trailing", "prefix ${vault:key}"})
    @DisplayName("a credential that is not wholly a reference is refused at save")
    void literalCredentialIsRefused(String apiKey) throws Exception {
        var config = parse("{\"bridge\":{\"audio\":{\"type\":\"openai\",\"parameters\":{\"apiKey\":\"" + apiKey + "\"}}}}");
        var e = assertThrows(IllegalArgumentException.class, () -> DocumentsConfigValidator.validate(config, PATH));
        assertTrue(e.getMessage().startsWith(PATH + ".bridge.audio.parameters.apiKey must be a vault reference"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"${vault:openai-api-key}", "${eddivault:openai-api-key}", "${vars:openaiKey}"})
    @DisplayName("a vault reference or a variable is accepted as a credential")
    void referenceIsAccepted(String apiKey) throws Exception {
        var config = parse("{\"bridge\":{\"images\":{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o-mini\",\"apiKey\":\"" + apiKey
                + "\"}}}}");
        assertDoesNotThrow(() -> DocumentsConfigValidator.validate(config, PATH));
    }

    @Test
    @DisplayName("a model without a type, and a transcription provider that does not exist, are refused")
    void typeIsChecked() throws Exception {
        var noType = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"bridge\":{\"images\":{\"parameters\":{\"modelName\":\"x\"}}}}"), PATH));
        assertEquals(PATH + ".bridge.images.type is required", noType.getMessage());
        var unknown = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"bridge\":{\"audio\":{\"type\":\"anthropic\"}}}"), PATH));
        assertTrue(unknown.getMessage().contains("unknown value 'anthropic' (known: azure-openai, openai)"), unknown.getMessage());
    }

    @Test
    @DisplayName("bridge.maxCostPerTurn above its built-in bound of 1.00 is refused, naming the property")
    void costAboveTheBound() throws Exception {
        var e = assertThrows(IllegalArgumentException.class,
                () -> DocumentsConfigValidator.validate(parse("{\"bridge\":{\"maxCostPerTurn\":1.5}}"), PATH));
        assertEquals(PATH + ".bridge.maxCostPerTurn is 1.5, above the operator bound of 1 (eddi.documents.bridge.max-cost-per-turn.max)",
                e.getMessage());
    }

    @Test
    @DisplayName("the full sample resolves, prices and all")
    void resolves() throws Exception {
        Bridge bridge = EffectiveDocumentsConfig.resolve(parse(DocumentsDesignJson.BRIDGE_SET), DocumentSettings.none()).bridge();

        assertEquals(new Bridge.Model("openai", Map.of("modelName", "gpt-4o-mini", "apiKey", "${vault:openai-api-key}"), 0.15, 0.60, 300, null,
                "Describe the figure in German.", "Beschreibe die Abbildung."),
                bridge.images());
        assertEquals(new Bridge.Model("openai", Map.of("modelName", "whisper-1", "apiKey", "${vault:openai-api-key}"), null, null, 0, 0.006),
                bridge.audio());
        assertEquals(0.25, bridge.maxCostPerTurn());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"bridge\":null}", "{\"bridge\":{}}", "{\"bridge\":{\"maxCostPerTurn\":0.5}}"})
    @DisplayName("null, an empty block and a block that names no model are off")
    void off(String json) throws Exception {
        assertNull(EffectiveDocumentsConfig.resolve(parse(json), DocumentSettings.none()).bridge());
    }

    @Test
    @DisplayName("an operator default sets the per-turn cost, never a model")
    void operatorDefaults() throws Exception {
        var settings = DocumentSettings.of(Map.of("bridge.maxCostPerTurn", "0.10", "bridge.images.type", "openai"), DocumentBounds.none());
        assertNull(EffectiveDocumentsConfig.resolve(null, settings).bridge(), "no designer block, no bridge");

        Bridge bridge = EffectiveDocumentsConfig.resolve(parse("{\"bridge\":{\"images\":{\"type\":\"openai\"}}}"), settings).bridge();
        assertEquals(0.10, bridge.maxCostPerTurn());
        assertNull(bridge.audio());
    }

    @Test
    @DisplayName("an operator default sets the description prompts, a designer's own wins, unset means built-in")
    void promptDefaults() throws Exception {
        var settings = DocumentSettings.of(Map.of("bridge.images.instructions", "Operator text."), DocumentBounds.none());
        String unset = "{\"bridge\":{\"images\":{\"type\":\"openai\"}}}";
        String own = "{\"bridge\":{\"images\":{\"type\":\"openai\",\"instructions\":\"Mine.\"}}}";

        assertEquals("Operator text.", EffectiveDocumentsConfig.resolve(parse(unset), settings).bridge().images().instructions());
        assertEquals("Mine.", EffectiveDocumentsConfig.resolve(parse(own), settings).bridge().images().instructions());
        assertNull(EffectiveDocumentsConfig.resolve(parse(unset), DocumentSettings.none()).bridge().images().instructions());
    }

    @Test
    @DisplayName("a stored price above the range is not set, so the catalog or unpricedPolicy decides")
    void storedPriceAboveTheRangeIsNotSet() throws Exception {
        var tooHigh = EffectiveDocumentsConfig.resolve(parse("{\"bridge\":{\"images\":{\"type\":\"openai\",\"inputPricePer1M\":1e12},"
                + "\"audio\":{\"type\":\"openai\",\"pricePerMinute\":101}}}"), DocumentSettings.none());
        assertNull(tooHigh.bridge().images().inputPricePer1M());
        assertNull(tooHigh.bridge().audio().pricePerMinute());
    }

    @Test
    @DisplayName("a stored cost above a bound tightened later is clamped with a warning, never thrown")
    void storedCostIsClamped() throws Exception {
        var settings = DocumentSettings.of(Map.of(), DocumentBounds.of(Map.of("bridge.maxCostPerTurn", 0.05)));
        var resolved = EffectiveDocumentsConfig.resolve(parse("{\"bridge\":{\"images\":{\"type\":\"openai\"},\"maxCostPerTurn\":0.5}}"),
                settings);
        assertEquals(0.05, resolved.bridge().maxCostPerTurn(), 1e-12);
        assertEquals(1, resolved.clampWarnings().size(), resolved.clampWarnings().toString());
    }

    @Test
    @DisplayName("a stored audio type that is not a transcription provider leaves audio off, with a warning")
    void storedUnknownAudioType() throws Exception {
        var resolved = EffectiveDocumentsConfig.resolve(parse("{\"bridge\":{\"audio\":{\"type\":\"anthropic\"},\"images\":{\"type\":\"openai\"}}}"),
                DocumentSettings.none());
        assertNull(resolved.bridge().audio());
        assertEquals(List.of("documents.bridge.audio.type names no transcription provider; that bridge model is off"), resolved.clampWarnings());
    }

    @Test
    @DisplayName("while its keys are not live, a stored bridge resolves to off")
    void notLiveIsOff() throws Exception {
        var resolved = EffectiveDocumentsConfig.resolve(parse(DocumentsDesignJson.BRIDGE_SET), DocumentSettings.none(), Set.of());
        assertNull(resolved.bridge());
    }
}
