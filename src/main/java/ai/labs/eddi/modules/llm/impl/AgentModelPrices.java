/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.engine.memory.ConversationMemory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.llm.pricing.PriceOverride;
import ai.labs.eddi.utils.LogSanitizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Map;
import java.util.Optional;

/**
 * The prices an agent's model is charged at, read from its configuration
 * without running it — what a cost estimate made before any model call needs
 * (the {@code documentSplit} pre-flight estimate, WP 3.2).
 * <p>
 * The agent's first LLM task decides: its own {@code inputPricePer1M} /
 * {@code outputPricePer1M} / {@code pricing}, and the catalog key
 * {@code <type>/<model>} through which {@code ModelPriceResolver} fills what
 * the configuration leaves out. An agent with no readable LLM task has no
 * prices.
 *
 * @since 6.7.0
 */
@ApplicationScoped
public class AgentModelPrices {

    private static final Logger LOGGER = Logger.getLogger(AgentModelPrices.class);

    private static final String LLM_TYPE = "eddi://ai.labs.llm";

    /**
     * @param override
     *            the task's own prices
     * @param pricingModel
     *            {@code <type>/<model>}, or {@code null} when the model is not
     *            named
     */
    public record Prices(PriceOverride override, String pricingModel) {
    }

    private final IAgentStore agentStore;
    private final IWorkflowStore workflowStore;
    private final IResourceClientLibrary resourceClientLibrary;

    @Inject
    public AgentModelPrices(IAgentStore agentStore, IWorkflowStore workflowStore, IResourceClientLibrary resourceClientLibrary) {
        this.agentStore = agentStore;
        this.workflowStore = workflowStore;
        this.resourceClientLibrary = resourceClientLibrary;
    }

    /**
     * The prices of {@code agentId} at {@code agentVersion}; empty when unknown.
     */
    public Optional<Prices> of(String agentId, Integer agentVersion) {
        if (agentId == null || agentVersion == null) {
            return Optional.empty();
        }
        try {
            var probe = new ConversationMemory(agentId, agentVersion, null);
            for (var step : WorkflowTraversal.discoverConfigs(probe, LLM_TYPE, LlmConfiguration.class, agentStore, workflowStore,
                    resourceClientLibrary)) {
                if (step.config() == null || step.config().tasks() == null) {
                    continue;
                }
                for (var task : step.config().tasks()) {
                    if (task != null) {
                        return Optional.of(pricesOf(task));
                    }
                }
            }
        } catch (RuntimeException e) {
            LOGGER.debugf("Prices of agent %s v%d could not be read: %s", LogSanitizer.sanitize(agentId), agentVersion, e.getClass().getSimpleName());
        }
        return Optional.empty();
    }

    static Prices pricesOf(LlmConfiguration.Task task) {
        Map<String, String> parameters = task.getParameters() != null ? task.getParameters() : Map.of();
        String type = task.getType();
        String model = LlmTask.resolveModelName(parameters, type);
        String pricingModel = model == null || model.isBlank() ? null : (type == null ? "" : type) + "/" + model;
        return new Prices(new PriceOverride(task.getInputPricePer1M(), task.getOutputPricePer1M(), task.getPricing()), pricingModel);
    }
}
