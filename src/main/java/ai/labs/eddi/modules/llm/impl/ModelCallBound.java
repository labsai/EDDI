/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.engine.memory.model.PendingToolCallBatch;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.CascadeStep;
import ai.labs.eddi.modules.llm.model.LlmConfiguration.Task;
import ai.labs.eddi.modules.llm.pricing.MeteredTokenUsage;
import ai.labs.eddi.modules.llm.impl.orchestration.ToolContextBudget;
import dev.langchain4j.data.message.ChatMessage;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * The most one LLM task can cost, for the opt-in tenant cost reservation
 * ({@code eddi.tenant.quota.cost-reservation.enabled}).
 * <p>
 * A model call costs at most {@code prompt tokens x input price + max output
 * tokens x output price}. A task is a single call, or - a task that runs the
 * tool loop - up to {@code 1 + maxToolIterations} rounds, each with a prompt
 * that can hold, at most, the opening prompt plus the in-turn tool context cap
 * ({@code maxToolContextTokens}). A cascade is every step, one after the other.
 * <p>
 * The prompt is sized from the messages that will be sent, at a deliberately
 * low {@value #CHARS_PER_TOKEN} characters per token so that an estimate errs
 * high. Only <em>priced</em> calls count, like metering itself: a model with no
 * price in the configuration or the catalog bounds to {@code 0}, and the
 * ordinary gate is then the only check.
 */
final class ModelCallBound {

    /** Characters per token assumed when sizing a prompt; low on purpose. */
    static final int CHARS_PER_TOKEN = 3;

    private ModelCallBound() {
    }

    /**
     * The most the task's model phase can cost.
     *
     * @param toolLoop
     *            whether the phase runs the tool loop: the task has tools this turn
     *            ({@link IAgentOrchestrator#offersTools}, which also sees the
     *            workflow's httpcall and mcpcall tools) or answers through the
     *            reply tool. {@link LlmConfiguration.Task#isAgentMode()} alone
     *            undercounts a task whose tools are the workflow's
     * @param messages
     *            what the first request carries (system, history, user)
     * @param params
     *            the task's processed model parameters, for its output-token cap
     * @param modelType
     *            the provider id, for the provider's default output cap
     * @param modelName
     *            the resolved model name, for a catalog price
     * @param defaultMaxOutputTokens
     *            the cap assumed for a model that sets none
     */
    static double phaseMaxUsd(Task task, boolean cascadeActive, boolean toolLoop, List<ChatMessage> messages, Map<String, String> params,
                              String modelType, String modelName, int defaultMaxOutputTokens) {
        return phaseMaxUsd(task, cascadeActive, toolLoop, messages, params, modelType, modelName, defaultMaxOutputTokens, null);
    }

    /**
     * As above, with the resolver a cascade step's own {@code ${vars:...}} model
     * name is resolved through - the same resolution execution applies - or
     * {@code null} to leave such a name as written.
     */
    static double phaseMaxUsd(Task task, boolean cascadeActive, boolean toolLoop, List<ChatMessage> messages, Map<String, String> params,
                              String modelType, String modelName, int defaultMaxOutputTokens, UnaryOperator<String> variableResolver) {
        long promptTokens = promptTokens(messages);
        int rounds = 1;
        long toolTokens = 0;
        if (toolLoop) {
            rounds += ToolLoopRunner.effectiveMaxToolIterations(task);
            toolTokens = toolContextTokens(task);
        }
        if (cascadeActive && task.getModelCascade() != null && task.getModelCascade().getSteps() != null) {
            double total = 0.0;
            for (CascadeStep step : task.getModelCascade().getSteps()) {
                // What the step runs with: the task's parameters with the step's on top,
                // and the step's type or else the task's - as CascadingModelExecutor
                // resolves it. Read from the step's own parameters alone, a maxTokens set
                // on the task was replaced by the default cap, and without a model name
                // the catalog could not price the step, so it reserved nothing.
                Map<String, String> stepParams = CascadingModelExecutor.mergeParams(params, step.getParameters());
                String stepType = step.getType() != null ? step.getType() : modelType;
                ModelPrices prices = ModelPrices.ofCascadeStep(step, task.getModelCascade());
                int maxOut = outputCap(stepParams, stepType, defaultMaxOutputTokens);
                total += usd(prices, pricingModel(stepType, stepModelName(step, stepParams, stepType, modelType, modelName, variableResolver)),
                        rounds,
                        promptTokens, toolTokens, maxOut);
            }
            return total;
        }
        return usd(ModelPrices.ofTask(task), pricingModel(modelType, modelName), rounds, promptTokens, toolTokens,
                outputCap(params, modelType, defaultMaxOutputTokens));
    }

    /**
     * The model a cascade step runs: its own model name, or - when it names none
     * and keeps the task's provider - the task's, as the caller resolved it (a
     * {@code ${vars:...}} reference included). A step's own reference is resolved
     * through {@code variableResolver}, as execution does; unresolved, the catalog
     * finds no entry for it and the step reserves nothing.
     */
    private static String stepModelName(CascadeStep step, Map<String, String> stepParams, String stepType, String taskType,
                                        String taskModelName, UnaryOperator<String> variableResolver) {
        String own = step.getParameters() == null ? null : LlmTask.resolveModelName(step.getParameters());
        if ((own == null || own.isBlank()) && Objects.equals(stepType, taskType) && taskModelName != null) {
            return taskModelName;
        }
        String name = LlmTask.resolveModelName(stepParams, stepType);
        if (variableResolver != null && name != null && GlobalVariableResolver.containsReference(name)) {
            try {
                String resolved = variableResolver.apply(name);
                return resolved != null ? resolved : name;
            } catch (RuntimeException e) {
                return name;
            }
        }
        return name;
    }

    /**
     * The key the price catalog is looked up by, {@code "<type>/<model>"}, as
     * metering builds it ({@code UsageNormalizer}). A bare model name matches no
     * catalog entry, so a model priced only by the catalog bounded to {@code 0} and
     * its turn reserved nothing against the tenant's ceiling. {@code null} without
     * a model name.
     */
    static String pricingModel(String modelType, String modelName) {
        if (modelName == null || modelName.isBlank()) {
            return null;
        }
        return (modelType == null ? "" : modelType) + "/" + modelName;
    }

    /**
     * The most the rest of a paused tool loop can cost once it is resumed: the
     * rounds the loop has left, each with the frozen transcript (sized from its
     * serialized JSON, which errs high) plus the tool context cap.
     */
    static double resumeMaxUsd(Task task, PendingToolCallBatch batch, Map<String, String> params, String modelType, String modelName,
                               int defaultMaxOutputTokens) {
        int rounds = Math.max(1, ToolLoopRunner.effectiveMaxToolIterations(task) - batch.getIterationIndex() + 1);
        long transcriptTokens = batch.getChatTranscriptJson() == null ? 0 : batch.getChatTranscriptJson().length() / CHARS_PER_TOKEN + 1;
        long toolTokens = toolContextTokens(task);
        ModelPrices prices = ModelPrices.forRun(task, batch.getCascadeStepIndex());
        // For a paused cascade step the caller already passes that step's templated
        // parameters, resolved type and resolved model name (LlmTask builds the
        // resumed model from them), so they are used as they are.
        return usd(prices, pricingModel(modelType, modelName), rounds, transcriptTokens + toolTokens, toolTokens,
                outputCap(params, modelType, defaultMaxOutputTokens));
    }

    /**
     * {@code rounds} calls: the first with the opening prompt, each later one with
     * the tool context cap added to it.
     */
    static double usd(ModelPrices prices, String modelName, int rounds, long promptTokens, long toolTokens, int maxOutputTokens) {
        double total = 0.0;
        for (int round = 0; round < rounds; round++) {
            long in = promptTokens + (round == 0 ? 0 : toolTokens);
            Map<String, Object> usage = new HashMap<>();
            usage.put("inputTokens", in);
            usage.put("outputTokens", (long) maxOutputTokens);
            if (modelName != null) {
                usage.put(MeteredTokenUsage.PRICING_MODEL, modelName);
            }
            total += prices.cost(usage);
        }
        // A bound that cannot be computed is "too expensive", never "nothing to hold".
        return Double.isFinite(total) ? total : Double.MAX_VALUE;
    }

    static long promptTokens(List<ChatMessage> messages) {
        long chars = 0;
        if (messages != null) {
            for (ChatMessage message : messages) {
                chars += String.valueOf(message).length();
            }
        }
        return chars / CHARS_PER_TOKEN + 1;
    }

    /**
     * The model's own output cap ({@code maxTokens} / {@code maxOutputTokens}, or
     * the provider's documented default), else {@code defaultMaxOutputTokens}.
     */
    static int outputCap(Map<String, String> params, String modelType, int defaultMaxOutputTokens) {
        Integer configured = FormatRetryRunner.resolveBaseMaxOutputTokens(forProvider(params, modelType), modelType);
        return configured != null && configured > 0 ? configured : Math.max(1, defaultMaxOutputTokens);
    }

    /**
     * The parameters with only the output-cap key the provider reads left in: a
     * Gemini model builds its request from {@code maxOutputTokens}, every other one
     * from {@code maxTokens}; neither reads the other's key. A task on one provider
     * and a cascade step on the other merge both keys, and the resolver takes
     * {@code maxTokens} first.
     */
    private static Map<String, String> forProvider(Map<String, String> params, String modelType) {
        if (params == null || !params.containsKey("maxTokens") && !params.containsKey("maxOutputTokens")) {
            return params;
        }
        Map<String, String> own = new HashMap<>(params);
        own.remove(modelType != null && modelType.toLowerCase(Locale.ROOT).startsWith("gemini") ? "maxTokens" : "maxOutputTokens");
        return own;
    }

    /**
     * The tool context each later round is sized with: the task's
     * {@code maxToolContextTokens}, or the default. {@code <= 0} switches the
     * loop's guard OFF (ToolLoopRunner) - the tool traffic is then not capped at
     * all, so it must not be sized as zero; the default cap stands in, which keeps
     * the hold well above the opening prompt alone (a bound, not a guarantee, for a
     * loop that is not capped).
     */
    static int toolContextTokens(LlmConfiguration.Task task) {
        Integer configured = task.getMaxToolContextTokens();
        return configured != null && configured > 0 ? configured : ToolContextBudget.DEFAULT_MAX_TOOL_CONTEXT_TOKENS;
    }
}
