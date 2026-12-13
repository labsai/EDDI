/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.engine.pricing.ModelPriceCatalogs;
import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * The tenant cost reservation for a model priced only by the catalog.
 *
 * <p>
 * The catalog is looked up by {@code "<type>/<model>"}. The bound passed a bare
 * model name for a single model and no name at all for a cascade step, so such
 * a model reserved {@code $0} while metering later charged it the catalog
 * price: concurrent turns all passed the "hard" ceiling. A cascade step's
 * output cap was also read from the step's own parameters only, so a
 * {@code maxTokens} set on the task was replaced by the default cap.
 */
@DisplayName("ModelCallBound - catalog prices and cascade step parameters")
class ModelCallBoundCatalogTest {

    /** $2 / $8 per million tokens in and out. */
    private static final double IN = 2.0;
    private static final double OUT = 8.0;

    @BeforeEach
    void publishCatalog() {
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.ALLOW, null, null,
                List.of(ModelPriceEntry.of("openai", "gpt-4o", IN, OUT), ModelPriceEntry.of("anthropic", "claude-x", 3.0, 15.0))),
                UnpricedPolicy.ALLOW));
    }

    @AfterEach
    void clearCatalog() {
        ModelPriceCatalogs.publish(null);
    }

    private static List<ChatMessage> prompt(int chars) {
        return List.of(UserMessage.from("x".repeat(chars)));
    }

    private static double expected(long promptTokens, int maxOut, double in, double out) {
        return promptTokens * in / 1_000_000 + maxOut * out / 1_000_000;
    }

    private static LlmConfiguration.Task cascadeTask(LlmConfiguration.CascadeStep... steps) {
        var task = new LlmConfiguration.Task();
        task.setType("openai");
        var cascade = new LlmConfiguration.ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setSteps(List.of(steps));
        task.setModelCascade(cascade);
        return task;
    }

    private static LlmConfiguration.CascadeStep step(String type, Map<String, String> parameters) {
        var step = new LlmConfiguration.CascadeStep();
        step.setType(type);
        step.setParameters(new HashMap<>(parameters));
        return step;
    }

    @Test
    @DisplayName("a single model with no price of its own is bounded at its catalog price")
    void singleModelUsesTheCatalog() {
        var task = new LlmConfiguration.Task();
        task.setType("openai");

        double bound = ModelCallBound.phaseMaxUsd(task, false, false, prompt(3000), Map.of("maxTokens", "500"), "openai", "gpt-4o", 4096);

        assertEquals(expected(ModelCallBound.promptTokens(prompt(3000)), 500, IN, OUT), bound, 1e-12);
    }

    @Test
    @DisplayName("each cascade step is bounded at its own model's catalog price, with the task's maxTokens")
    void cascadeStepsUseTheCatalogAndTheTaskCap() {
        // Step 1 inherits the task's model; step 2 names its own provider and model.
        var task = cascadeTask(step(null, Map.of()), step("anthropic", Map.of("modelName", "claude-x")));
        Map<String, String> taskParams = Map.of("modelName", "gpt-4o", "maxTokens", "300");

        double bound = ModelCallBound.phaseMaxUsd(task, true, false, prompt(3000), taskParams, "openai", "gpt-4o", 4096);

        long promptTokens = ModelCallBound.promptTokens(prompt(3000));
        assertEquals(expected(promptTokens, 300, IN, OUT) + expected(promptTokens, 300, 3.0, 15.0), bound, 1e-12,
                "each step costs its catalog price, with the 300-token cap it inherits from the task");
    }

    @Test
    @DisplayName("a step's own maxTokens wins over the task's")
    void stepCapWins() {
        var task = cascadeTask(step(null, Map.of("maxTokens", "100")));

        double bound = ModelCallBound.phaseMaxUsd(task, true, false, prompt(30), Map.of("modelName", "gpt-4o", "maxTokens", "300"), "openai",
                "gpt-4o", 4096);

        assertEquals(expected(ModelCallBound.promptTokens(prompt(30)), 100, IN, OUT), bound, 1e-12);
    }

    @Test
    @DisplayName("a resumed cascade step is bounded at that step's catalog price")
    void resumedCascadeStepUsesItsModel() {
        var task = cascadeTask(step(null, Map.of()), step("anthropic", Map.of("modelName", "claude-x", "maxTokens", "200")));
        task.setEnableBuiltInTools(true);
        task.setMaxToolIterations(1);
        task.setMaxToolContextTokens(1000);
        var batch = new PendingToolCallBatch();
        batch.setChatTranscriptJson("y".repeat(2999));
        batch.setIterationIndex(1);
        batch.setCascadeStepIndex(1);

        // What LlmTask passes for a paused cascade step: that step's templated
        // parameters, its resolved type and its resolved model name.
        double bound = ModelCallBound.resumeMaxUsd(task, batch, Map.of("modelName", "claude-x", "maxTokens", "200"), "anthropic", "claude-x",
                4096);

        // One round left: the transcript plus the tool context cap, at the step's
        // anthropic/claude-x price with its own 200-token cap.
        long in = 2999 / ModelCallBound.CHARS_PER_TOKEN + 1 + 1000;
        assertEquals(expected(in, 200, 3.0, 15.0), bound, 1e-12);
    }

    @Test
    @DisplayName("a step that inherits the task's model is priced at the model name the caller resolved")
    void stepInheritsTheResolvedTaskModel() {
        // The task names its model through a global variable; the caller passes the
        // resolved name, the raw parameters still hold the reference.
        var task = cascadeTask(step(null, Map.of()));
        Map<String, String> taskParams = Map.of("modelName", "${vars:default-model}", "maxTokens", "300");

        double bound = ModelCallBound.phaseMaxUsd(task, true, false, prompt(30), taskParams, "openai", "gpt-4o", 4096);

        assertEquals(expected(ModelCallBound.promptTokens(prompt(30)), 300, IN, OUT), bound, 1e-12,
                "openai/${vars:default-model} finds no catalog entry and reserved $0");
    }

    @Test
    @DisplayName("a step's own ${vars:...} model name is priced at the model it resolves to")
    void stepOwnVariableModelIsResolved() {
        var task = cascadeTask(step(null, Map.of("modelName", "${vars:cheap}", "maxTokens", "100")));

        double bound = ModelCallBound.phaseMaxUsd(task, true, false, prompt(30), Map.of("modelName", "gpt-4o"), "openai", "gpt-4o", 4096,
                name -> "gpt-4o");

        assertEquals(expected(ModelCallBound.promptTokens(prompt(30)), 100, IN, OUT), bound, 1e-12);
        assertEquals(0.0, ModelCallBound.phaseMaxUsd(task, true, false, prompt(30), Map.of("modelName", "gpt-4o"), "openai", "gpt-4o", 4096), 1e-12,
                "without a resolver the reference finds no catalog entry");
    }

    @Test
    @DisplayName("a Gemini step is capped by its maxOutputTokens, not by a maxTokens the task set for another provider")
    void geminiStepUsesItsOwnCapKey() {
        var task = cascadeTask(step("gemini", Map.of("modelName", "gem-x", "maxOutputTokens", "10000")));
        ModelPriceCatalogs.publish(PriceCatalogSnapshot.of(new ModelPriceCatalog(1, UnpricedPolicy.ALLOW, null, null,
                List.of(ModelPriceEntry.of("gemini", "gem-x", 1.0, 4.0))), UnpricedPolicy.ALLOW));

        double bound = ModelCallBound.phaseMaxUsd(task, true, false, prompt(30), Map.of("modelName", "gpt-4o", "maxTokens", "300"), "openai",
                "gpt-4o", 4096);

        assertEquals(expected(ModelCallBound.promptTokens(prompt(30)), 10000, 1.0, 4.0), bound, 1e-12);
        assertEquals(10000, ModelCallBound.outputCap(Map.of("maxTokens", "300", "maxOutputTokens", "10000"), "gemini", 4096));
        assertEquals(300, ModelCallBound.outputCap(Map.of("maxTokens", "300", "maxOutputTokens", "10000"), "openai", 4096));
        assertEquals(4096, ModelCallBound.outputCap(Map.of("maxTokens", "300"), "gemini", 4096),
                "a Gemini model never reads maxTokens, so a task's one is not its cap");
    }

    @Test
    @DisplayName("the catalog key is type/model, as metering builds it")
    void pricingKey() {
        assertEquals("openai/gpt-4o", ModelCallBound.pricingModel("openai", "gpt-4o"));
        assertEquals("/gpt-4o", ModelCallBound.pricingModel(null, "gpt-4o"));
        assertNull(ModelCallBound.pricingModel("openai", null));
        assertNull(ModelCallBound.pricingModel("openai", " "));
    }
}
