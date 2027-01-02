/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import ai.labs.eddi.engine.pricing.PriceCatalogSnapshot;
import ai.labs.eddi.engine.pricing.model.ModelPriceCatalog;
import ai.labs.eddi.engine.pricing.model.ModelPriceEntry;
import ai.labs.eddi.engine.pricing.model.UnpricedPolicy;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PricingLintTest {

    private static PriceCatalogSnapshot catalog(UnpricedPolicy policy) {
        return PriceCatalogSnapshot.of(new ModelPriceCatalog(1, policy, null, null, List.of(ModelPriceEntry.of("openai", "gpt-4o*", 2.5, 10.0))),
                UnpricedPolicy.ALLOW);
    }

    private static LlmConfiguration.Task task(String type, String model) {
        var task = new LlmConfiguration.Task();
        task.setId("t");
        task.setType(type);
        Map<String, String> params = new HashMap<>();
        params.put("modelName", model);
        task.setParameters(params);
        return task;
    }

    @Test
    void cataloguedOrExplicitlyPricedModelsAreClean() {
        assertEquals(List.of(), PricingLint.lint(task("openai", "gpt-4o-mini"), catalog(UnpricedPolicy.ALLOW)));
        var priced = task("openai", "my-finetune");
        priced.setInputPricePer1M(1.5);
        assertEquals(List.of(), PricingLint.lint(priced, catalog(UnpricedPolicy.ALLOW)));
        // A zero on a local provider is the normal case: no warning.
        var local = task("ollama", "llama3");
        local.setInputPricePer1M(0.0);
        local.setOutputPricePer1M(0.0);
        assertEquals(List.of(), PricingLint.lint(local, catalog(UnpricedPolicy.ALLOW)));
    }

    @Test
    void aStoredPriceAboveTheRangeIsReportedAndTheModelCountsAsUnpriced() {
        var task = task("openai", "my-finetune");
        task.setInputPricePer1M(1e12);
        List<String> warnings = PricingLint.lint(task, catalog(UnpricedPolicy.REFUSE));
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("has no price"), warnings.toString());
        assertTrue(warnings.get(1).startsWith("task.inputPricePer1M must be a number between 0 and 1000 "), warnings.toString());
    }

    @Test
    void anExplicitZeroOnAHostedProviderIsWarnedAbout() {
        var free = task("openai", "my-finetune");
        free.setInputPricePer1M(0.0);
        free.setOutputPricePer1M(0.0);
        List<String> warnings = PricingLint.lint(free, catalog(UnpricedPolicy.ALLOW));
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().contains("explicit 0"), warnings.getFirst());
    }

    @Test
    void anUnpricedModelIsReportedWithThePolicyConsequence() {
        List<String> allow = PricingLint.lint(task("openai", "my-finetune"), catalog(UnpricedPolicy.ALLOW));
        assertEquals(1, allow.size());
        assertTrue(allow.getFirst().contains("openai/my-finetune"), allow.getFirst());
        List<String> refuse = PricingLint.lint(task("openai", "my-finetune"), catalog(UnpricedPolicy.REFUSE));
        assertTrue(refuse.getFirst().contains("refused"), refuse.getFirst());
    }

    @Test
    void aTemplatedModelIsCheckedPerCall() {
        List<String> warnings = PricingLint.lint(task("openai", "{context.model}"), catalog(UnpricedPolicy.ALLOW));
        assertEquals(1, warnings.size());
        assertTrue(warnings.getFirst().contains("checked per call"));
    }

    @Test
    void cascadeStepsAndASummaryOnAnotherModelAreChecked() {
        var task = task("openai", "gpt-4o");
        var step = new LlmConfiguration.CascadeStep();
        step.setType("anthropic");
        step.setParameters(new HashMap<>(Map.of("modelName", "claude-x")));
        var cascade = new LlmConfiguration.ModelCascadeConfig();
        cascade.setEnabled(true);
        cascade.setSteps(List.of(step));
        task.setModelCascade(cascade);
        var summary = new LlmConfiguration.ConversationSummaryConfig();
        summary.setEnabled(true);
        summary.setLlmModel("cheap-model");
        task.setConversationSummary(summary);

        List<String> warnings = PricingLint.lint(task, catalog(UnpricedPolicy.ALLOW));
        assertEquals(2, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("cascade step 0"));
        assertTrue(warnings.get(1).contains("conversation summary"));
    }
}
