/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.pricing;

import ai.labs.eddi.engine.pricing.ConfiguredPrices;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Every price an LLM task carries, checked against {@link ConfiguredPrices}'
 * range: the task's, its cascade's, each step's, the judge's, its guardrails'
 * and its tools'. The {@code pricing} objects are
 * {@code ModelPricingValidator}'s, the {@code documents} block is
 * {@code DocumentsConfigValidator}'s.
 */
public final class TaskPriceRanges {

    private TaskPriceRanges() {
    }

    /**
     * One message per price above its range (or not a number), naming the field.
     *
     * @param path
     *            where the task is, such as {@code tasks[0]}
     */
    public static List<String> problems(LlmConfiguration.Task task, String path) {
        List<String> problems = new ArrayList<>();
        if (task == null) {
            return problems;
        }
        check(path, task.getInputPricePer1M(), task.getOutputPricePer1M(), problems);
        LlmConfiguration.ModelCascadeConfig cascade = task.getModelCascade();
        if (cascade != null) {
            String at = path + ".modelCascade";
            check(at, cascade.getInputPricePer1M(), cascade.getOutputPricePer1M(), problems);
            if (cascade.getJudgeModel() != null) {
                check(at + ".judgeModel", cascade.getJudgeModel().getInputPricePer1M(), cascade.getJudgeModel().getOutputPricePer1M(), problems);
            }
            for (int i = 0; cascade.getSteps() != null && i < cascade.getSteps().size(); i++) {
                LlmConfiguration.CascadeStep step = cascade.getSteps().get(i);
                if (step != null) {
                    check(at + ".steps[" + i + "]", step.getInputPricePer1M(), step.getOutputPricePer1M(), problems);
                }
            }
        }
        checkGuardrails(path + ".inputGuardrails", task.getInputGuardrails(), problems);
        checkGuardrails(path + ".outputGuardrails", task.getOutputGuardrails(), problems);
        checkGuardrails(path + ".toolCallGuardrails", task.getToolCallGuardrails(), problems);
        if (task.getToolPricing() != null) {
            task.getToolPricing().forEach((tool, price) -> ConfiguredPrices.checkUnitPrice(price, path + ".toolPricing." + tool, problems));
        }
        return problems;
    }

    private static void check(String at, Double input, Double output, List<String> problems) {
        ConfiguredPrices.checkTokenPrice(input, at + ".inputPricePer1M", problems);
        ConfiguredPrices.checkTokenPrice(output, at + ".outputPricePer1M", problems);
    }

    private static void checkGuardrails(String at, List<? extends LlmConfiguration.GuardrailConfig> guardrails, List<String> problems) {
        for (int i = 0; guardrails != null && i < guardrails.size(); i++) {
            Map<String, String> parameters = guardrails.get(i) == null ? null : guardrails.get(i).getParameters();
            if (parameters != null) {
                String parameterPath = at + "[" + i + "].parameters";
                check(parameterPath, number(parameters.get("inputPricePer1M")), number(parameters.get("outputPricePer1M")), problems);
            }
        }
    }

    /**
     * A guardrail's parameters are text. One that is not a number (a template
     * included) is not a price at run time either.
     */
    private static Double number(String value) {
        try {
            return value == null ? null : Double.valueOf(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
