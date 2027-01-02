/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.LenientConfigWrite;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each refusal names the runtime code that fails on the refused value; each
 * "passes" test pins a value the runtime tolerates (M4 of the 2026-11-18
 * review).
 */
@DisplayName("LlmConfigSaveValidator")
class LlmConfigSaveValidatorTest {

    private final ObjectMapper mapper = new ObjectMapper().configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    private LlmConfiguration read(String json) throws Exception {
        return mapper.readValue(json, LlmConfiguration.class);
    }

    private static String task(String type, String parameters) {
        return "{\"tasks\":[{\"id\":\"t\",\"type\":" + (type == null ? "null" : "\"" + type + "\"") + ",\"parameters\":" + parameters + "}]}";
    }

    private List<String> problems(String json) throws Exception {
        return LlmConfigSaveValidator.findProblems(read(json));
    }

    @Test
    @DisplayName("a config without tasks is not refused: an empty document is a legal starting point")
    void emptyConfigPasses() throws Exception {
        assertTrue(problems("{}").isEmpty());
    }

    @Test
    @DisplayName("an unknown provider is refused: ChatModelRegistry.getOrCreate throws UnsupportedLlmTaskException on every turn")
    void unknownProvider() throws Exception {
        List<String> problems = problems(task("nonexistent-provider", "{}"));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("tasks[0].type 'nonexistent-provider' is not a known LLM provider"), problems.getFirst());
        assertTrue(problems.getFirst().contains("openai"), "the message lists the providers: " + problems.getFirst());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1000000000000", "1e308", "1e400", "1000.01", "\"1e12\"", "\"NaN\"", "\"Infinity\""})
    @DisplayName("M9/L9: a price above the maximum, one that overflows, NaN and Infinity are refused, naming the field and the range")
    void priceAboveTheRange(String price) throws Exception {
        LlmConfiguration config = json("{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},\"inputPricePer1M\":" + price + "}]}");
        var e = assertThrows(IllegalArgumentException.class, () -> LlmConfigSaveValidator.validate(config));
        assertTrue(e.getMessage().contains("tasks[0].inputPricePer1M must be a number between 0 and 1000 "), e.getMessage());
        assertDoesNotThrow(() -> LenientConfigWrite.call(() -> {
            LlmConfigSaveValidator.validate(config);
            return null;
        }), "an import of an old configuration is logged, not refused");
    }

    @Test
    @DisplayName("every price of a task is checked, a disabled cascade's included")
    void everyPriceField() throws Exception {
        List<String> problems = problems("""
                {"tasks":[{"id":"t","type":"openai","parameters":{},"outputPricePer1M":1e12,
                  "toolPricing":{"websearch":10.5,"calculator":10},
                  "inputGuardrails":[{"type":"classifier","parameters":{"inputPricePer1M":"1e12","outputPricePer1M":"{vars.price}"}}],
                  "outputGuardrails":[{"type":"judge","parameters":{"outputPricePer1M":"1e308"}}],
                  "modelCascade":{"enabled":false,"inputPricePer1M":1e12,
                    "judgeModel":{"type":"openai","outputPricePer1M":1e12},
                    "steps":[{"type":"openai","inputPricePer1M":1e12}]}}]}""");
        for (String field : List.of("outputPricePer1M", "toolPricing.websearch", "inputGuardrails[0].parameters.inputPricePer1M",
                "outputGuardrails[0].parameters.outputPricePer1M", "modelCascade.inputPricePer1M",
                "modelCascade.judgeModel.outputPricePer1M", "modelCascade.steps[0].inputPricePer1M")) {
            assertEquals(1, problems.stream().filter(p -> p.startsWith("tasks[0]." + field + " must be a number between 0 and ")).count(),
                    field + " in " + problems);
        }
        assertEquals(7, problems.size(), problems.toString());
    }

    @Test
    @DisplayName("the limits themselves and a price sent as text pass; a variable is not a number and is refused when it is read")
    void pricesInRange() throws Exception {
        assertTrue(problems("{\"tasks\":[{\"type\":\"openai\",\"parameters\":{},\"inputPricePer1M\":1000,\"outputPricePer1M\":\"12\"}]}").isEmpty());
        assertThrows(JsonProcessingException.class,
                () -> json("{\"tasks\":[{\"type\":\"openai\",\"inputPricePer1M\":\"${vars:price}\"}]}"));
    }

    /** Read as the REST layer reads it. */
    private static LlmConfiguration json(String json) throws Exception {
        return SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false).readValue(json, LlmConfiguration.class);
    }

    @Test
    @DisplayName("a missing provider is refused when no cascade is configured: the registry has no default type")
    void missingProvider() throws Exception {
        assertTrue(problems(task(null, "{}")).getFirst().startsWith("tasks[0].type is required"));
    }

    @Test
    @DisplayName("named OpenAI-compatible providers and the built-in types are known; the lookup is exact")
    void knownProviders() {
        assertTrue(LlmConfigSaveValidator.isKnownProvider("openai"));
        assertTrue(LlmConfigSaveValidator.isKnownProvider("anthropic"));
        assertTrue(LlmConfigSaveValidator.isKnownProvider("openai-compatible"));
        assertTrue(LlmConfigSaveValidator.isKnownProvider("deepseek"), "a catalog preset is a provider too");
        assertFalse(LlmConfigSaveValidator.isKnownProvider("OpenAI"), "lookup is exact, like the model registry's");
    }

    @Test
    @DisplayName("a provider type or parameter that is still a template is left for run time")
    void templatesAreNotChecked() throws Exception {
        assertTrue(problems(task("{vars.provider}", "{\"temperature\":\"${vars:temp}\"}")).isEmpty());
        assertTrue(problems(task("openai", "{\"temperature\":\"{properties.t}\"}")).isEmpty());
    }

    @Test
    @DisplayName("a value outside the catalog's range is refused: the builder sends it unchanged and the provider refuses it")
    void outOfRange() throws Exception {
        List<String> problems = problems(task("openai", "{\"modelName\":\"gpt-4o\",\"temperature\":\"5\"}"));
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("tasks[0].parameters.temperature must be between 0 and 2"), problems.getFirst());
    }

    @Test
    @DisplayName("NaN is refused (Double.valueOf accepts it and the request carries it); a number inside the range passes")
    void nan() throws Exception {
        assertEquals(1, problems(task("openai", "{\"temperature\":\"NaN\"}")).size());
        assertTrue(problems(task("openai", "{\"temperature\":\"0.7\",\"modelName\":\"gpt-4o\"}")).isEmpty());
    }

    @Test
    @DisplayName("a value that does not parse passes: ModelParameterValues ignores it and the provider default applies")
    void unparsableValuesPass() throws Exception {
        assertTrue(problems(task("openai", "{\"temperature\":\"hot\"}")).isEmpty());
        assertTrue(problems(task("openai", "{\"maxTokens\":\"1.5\"}")).isEmpty(), "Integer.valueOf drops a fraction");
        assertTrue(problems(task("openai", "{\"maxTokens\":\"-5.0\"}")).isEmpty(), "and a whole number written as a double");
    }

    @Test
    @DisplayName("M4b: a blank model key passes, for any key and any provider — every builder treats it as the provider default")
    void blankModelPasses() throws Exception {
        assertTrue(problems(task("openai", "{\"modelName\":\"\"}")).isEmpty());
        assertTrue(problems(task("openai", "{\"modelName\":\"gpt-4o\",\"deploymentName\":\"\"}")).isEmpty());
        assertTrue(problems(task("anthropic", "{\"model\":\" \"}")).isEmpty());
    }

    @Test
    @DisplayName("M4a: a cascade step without a type inherits the task's (CascadingModelExecutor.resolveStepModel) and passes")
    void cascadeStepWithoutTypePasses() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"parameters\":{\"modelName\":\"gpt-4o-mini\"}},"
                + "{\"type\":\"anthropic\",\"parameters\":{\"model\":\"claude-sonnet-4-5\"}}]}}]}";
        assertTrue(problems(json).isEmpty(), problems(json).toString());
    }

    @Test
    @DisplayName("an inherited step type is range-checked against the task's provider")
    void inheritedTypeIsRangeChecked() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"parameters\":{\"temperature\":\"9\"}}]}}]}";
        assertTrue(problems(json).stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[0].parameters.temperature")),
                problems(json).toString());
    }

    @Test
    @DisplayName("a step with an unknown or blank type, or a timeout <= 0, can never answer and is refused")
    void cascadeSteps() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"bogus\",\"parameters\":{}},"
                + "{\"type\":\"\",\"parameters\":{}},{\"type\":\"openai\",\"timeoutMs\":0,\"parameters\":{}}]}}]}";
        List<String> problems = problems(json);
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[0].type 'bogus'")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[1].type is required")), problems.toString());
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[2].timeoutMs")), problems.toString());
    }

    @Test
    @DisplayName("a cascade step on another provider is checked with the task parameters it inherits")
    void inheritedParametersAreCheckedUnderTheStepsProvider() throws Exception {
        // 1.5 is a valid OpenAI temperature (0-2) but out of Anthropic's range (0-1).
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\",\"temperature\":\"1.5\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"anthropic\",\"parameters\":{}}]}}]}";
        List<String> problems = problems(json);
        assertTrue(problems.stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[0].parameters.temperature")), problems.toString());
    }

    /**
     * Across providers the runtime inherits only vendor-neutral task parameters
     * (CascadingModelExecutor.mergeParams, CascadeCredentialPolicy). gemini's
     * thinkingBudget 0 (valid there) never reaches a qwen step, whose minimum is 1,
     * so it must not be checked there; a qwen step's own 0 still is.
     */
    @Test
    @DisplayName("a vendor-specific task parameter the step never inherits is not checked under the step's provider")
    void parametersTheStepDoesNotInheritAreNotChecked() throws Exception {
        String inherited = "{\"tasks\":[{\"id\":\"t\",\"type\":\"gemini\",\"parameters\":{\"modelName\":\"gemini-2.5-flash\",\"thinkingBudget\":\"0\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"qwen\",\"parameters\":{\"apiKey\":\"k\"}}]}}]}";
        List<String> problems = problems(inherited);
        assertTrue(problems.stream().noneMatch(p -> p.contains("steps[0].parameters.thinkingBudget")), problems.toString());

        String own = "{\"tasks\":[{\"id\":\"t\",\"type\":\"gemini\",\"parameters\":{\"modelName\":\"gemini-2.5-flash\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"qwen\",\"parameters\":{\"apiKey\":\"k\",\"thinkingBudget\":\"0\"}}]}}]}";
        List<String> ownProblems = problems(own);
        assertTrue(ownProblems.stream().anyMatch(p -> p.startsWith("tasks[0].modelCascade.steps[0].parameters.thinkingBudget")),
                ownProblems.toString());
    }

    @Test
    @DisplayName("a disabled cascade never runs, so its steps are not checked: the same steps pass with enabled=false")
    void disabledCascadeIsNotChecked() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\"},"
                + "\"modelCascade\":{\"enabled\":false,\"steps\":[{\"type\":\"bogus\",\"parameters\":{}},"
                + "{\"type\":\"openai\",\"timeoutMs\":0,\"parameters\":{}}]}}]}";
        assertEquals(List.of(), problems(json));
    }

    @Test
    @DisplayName("with a configured cascade the task's own type is not refused: the task model is built only on tool turns")
    void cascadeCoversTheTaskType() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"parameters\":{},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"openai\",\"parameters\":{}}]}}]}";
        assertTrue(problems(json).isEmpty(), problems(json).toString());
    }

    @Test
    @DisplayName("the judge model is not checked: an unknown judge falls back to the heuristic")
    void judgeIsNotChecked() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"openai\",\"parameters\":{}}],"
                + "\"judgeModel\":{\"type\":\"bogus\",\"parameters\":{\"temperature\":\"99\"}}}}]}";
        assertTrue(problems(json).isEmpty(), problems(json).toString());
    }

    @ParameterizedTest(name = "retry.maxAttempts {0} passes")
    @ValueSource(strings = {"0", "-3", "1"})
    @DisplayName("retry: any maxAttempts passes (effectiveMaxAttempts clamps <= 0 to one attempt); negative delays are clamped and pass")
    void retryIsNotChecked(String maxAttempts) throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},"
                + "\"retry\":{\"maxAttempts\":" + maxAttempts + ",\"backoffDelayMs\":-5,\"maxBackoffDelayMs\":-1,\"backoffMultiplier\":0.5}}]}";
        assertEquals(List.of(), problems(json));
    }

    @Test
    @DisplayName("retry: a retry block without maxAttempts passes")
    void retryWithoutMaxAttempts() throws Exception {
        assertEquals(List.of(), problems("{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{},\"retry\":{\"backoffDelayMs\":10}}]}"));
    }

    @Test
    @DisplayName("a parameter the model rejects is checked on what is sent: dropped by default (passes), sent with drop-rejected=false (refused)")
    void rejectedParameterIsCheckedAfterAdaptation() throws Exception {
        LlmConfiguration config = read(task("openai", "{\"modelName\":\"o3\",\"temperature\":\"3\"}"));
        assertEquals(List.of(), LlmConfigSaveValidator.findProblems(config, true), "ChatModelRegistry removes it before the request");
        List<String> sent = LlmConfigSaveValidator.findProblems(config, false);
        assertEquals(1, sent.size(), sent.toString());
        assertTrue(sent.getFirst().startsWith("tasks[0].parameters.temperature must be between 0 and 2"), sent.getFirst());
        // A model the rule does not match still sends it, so it is still refused.
        assertEquals(1, problems(task("openai", "{\"modelName\":\"gpt-4o\",\"temperature\":\"3\"}")).size());
    }

    @Test
    @DisplayName("a task value every cascade step overrides is not refused while the cascade always runs (enableInAgentMode, the default)")
    void taskValueOverriddenByEveryStepPasses() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"openai\",\"parameters\":{\"temperature\":\"0.7\"}}]}}]}";
        assertEquals(List.of(), problems(json));
    }

    @Test
    @DisplayName("a task value a cascade step inherits is refused under the step's path while the task model never runs")
    void inheritedTaskValueIsRefusedForTheStep() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"steps\":[{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o-mini\"}}]}}]}";
        List<String> problems = problems(json);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("tasks[0].modelCascade.steps[0].parameters.temperature"), problems.getFirst());
    }

    @Test
    @DisplayName("with enableInAgentMode off the task model runs on tool turns, so its own value is refused once, at task level")
    void taskModelThatCanRunIsChecked() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"enableInAgentMode\":false,"
                + "\"steps\":[{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o-mini\"}}]}}]}";
        List<String> problems = problems(json);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("tasks[0].parameters.temperature"), problems.getFirst());
    }

    @Test
    @DisplayName("a task value the task's model drops is still checked for a step whose model keeps it")
    void inheritedValueDroppedByTheTaskModelIsCheckedForTheStep() throws Exception {
        // o3 drops temperature, so the task check never sees 3; the gpt-4o step
        // receives it (resolveStepModel merges the original task parameters).
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"o3\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"enableInAgentMode\":false,"
                + "\"steps\":[{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\"}}]}}]}";
        List<String> problems = problems(json);
        assertEquals(1, problems.size(), problems.toString());
        assertTrue(problems.getFirst().startsWith("tasks[0].modelCascade.steps[0].parameters.temperature"), problems.getFirst());
    }

    @Test
    @DisplayName("the same o3 task passes when the step overrides the value, or its own model drops it too")
    void inheritedValueOverriddenOrDroppedByTheStepPasses() throws Exception {
        String overridden = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"o3\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"enableInAgentMode\":false,"
                + "\"steps\":[{\"type\":\"openai\",\"parameters\":{\"modelName\":\"gpt-4o\",\"temperature\":\"0.7\"}}]}}]}";
        assertEquals(List.of(), problems(overridden));
        String droppedByStep = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"parameters\":{\"modelName\":\"o3\",\"temperature\":\"3\"},"
                + "\"modelCascade\":{\"enabled\":true,\"enableInAgentMode\":false,"
                + "\"steps\":[{\"type\":\"openai\",\"parameters\":{\"modelName\":\"o3-mini\"}}]}}]}";
        assertEquals(List.of(), problems(droppedByStep));
    }

    @Test
    @DisplayName("interactive save throws IllegalArgumentException (400); inside LenientConfigWrite it only logs")
    void strictVersusLenient() throws Exception {
        LlmConfiguration config = read(task("nonexistent-provider", "{}"));

        var refused = assertThrows(IllegalArgumentException.class, () -> LlmConfigSaveValidator.validate(config));
        assertTrue(refused.getMessage().contains("tasks[0].type"), refused.getMessage());

        assertDoesNotThrow(() -> LenientConfigWrite.call(() -> {
            LlmConfigSaveValidator.validate(config);
            return null;
        }));
        assertEquals(List.of("LLM configuration: " + LlmConfigSaveValidator.findProblems(config).getFirst()),
                LlmConfigSaveValidator.problems(config), "problems() is what a lenient caller collects, prefixed with the kind");
    }

    @Test
    @DisplayName("an image bridge type without a builder is refused on an interactive save, and only logged for a config that exists")
    void imageBridgeProvider() throws Exception {
        String json = "{\"tasks\":[{\"id\":\"t\",\"type\":\"openai\",\"documents\":{\"bridge\":{\"images\":{\"type\":\"%s\"}}}}]}";

        for (String unknown : List.of("opneai", "${vars:provider}")) {
            LlmConfiguration config = read(json.formatted(unknown));
            var refused = assertThrows(IllegalArgumentException.class, () -> LlmConfigSaveValidator.validate(config));
            assertTrue(refused.getMessage().contains("tasks[0].documents.bridge.images.type '" + unknown + "' is not a known LLM provider"),
                    refused.getMessage());
            assertDoesNotThrow(() -> LenientConfigWrite.call(() -> {
                LlmConfigSaveValidator.validate(config);
                return null;
            }));
        }
        assertTrue(problems(json.formatted("anthropic")).isEmpty());
        assertTrue(problems(json.formatted(" openai ")).isEmpty(), "the bridge strips the type");
    }

    @Test
    @DisplayName("the shipped reference config (written by an earlier release) passes unchanged")
    void shippedFixturePasses() throws Exception {
        Path fixture = Path.of("docs", "agent-configs", "google-workspace-tools", "bbb000000000000000000001", "1",
                "bbb000000000000000000005.langchain.json");
        LlmConfiguration stored = read(Files.readString(fixture));
        assertTrue(LlmConfigSaveValidator.findProblems(stored).isEmpty(), LlmConfigSaveValidator.findProblems(stored).toString());
        assertDoesNotThrow(() -> LlmConfigSaveValidator.validate(stored));
    }
}
