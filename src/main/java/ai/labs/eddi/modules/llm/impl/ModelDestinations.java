/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.agents.model.TitleGeneration;
import ai.labs.eddi.modules.llm.impl.builder.ILanguageModelBuilder;
import ai.labs.eddi.modules.llm.impl.builder.ModelParameterCatalog;
import ai.labs.eddi.modules.llm.model.DocumentsConfig;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.EndpointParameters;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Every model an agent can send text of a conversation to, and where that model
 * is, for a person who decides on it.
 *
 * <p>
 * Which parameters a call gets is asked of the code that makes the call, and
 * where it goes of the provider's own builder, so that neither is kept in a
 * second place. {@code ModelDestinationsTest} fails when a configuration gets a
 * field that names a model and is not read here.
 */
@ApplicationScoped
public class ModelDestinations {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CONNECTION = "connection";
    /**
     * JSON objects a request carries besides the text. They can direct it, at a
     * gateway for example, but can hold a credential too: only their names are
     * shown.
     */
    private static final List<String> SENT_ALONG = List.of("customHeaders", "customQueryParams", "customParameters",
            "additionalModelRequestFields");

    private final Map<String, Provider<ILanguageModelBuilder>> builders;

    @Inject
    public ModelDestinations(Map<String, Provider<ILanguageModelBuilder>> builders) {
        this.builders = builders;
    }

    /**
     * One model.
     *
     * @param model
     *            null for the provider's default
     * @param address
     *            where its requests go, as configured or as the provider's builder
     *            has it; null when that cannot be told
     * @param settings
     *            what else decides where the text is processed, a region for
     *            example
     * @param ignored
     *            parameters that name an address or a model and that this provider
     *            does not use
     */
    public record Target(String provider, String model, String address, List<String> settings, List<String> ignored) {
    }

    /** Of the tasks of a language-model configuration, values filled in. */
    public List<Target> of(LlmConfiguration configuration) {
        Set<Target> found = new LinkedHashSet<>();
        if (configuration != null && configuration.tasks() != null) {
            configuration.tasks().stream().filter(task -> task != null).forEach(task -> addTask(task, found));
        }
        return List.copyOf(found);
    }

    /** Of the agent itself: what names a conversation, and what sorts memories. */
    public List<Target> of(AgentConfiguration agent) {
        Set<Target> found = new LinkedHashSet<>();
        TitleGeneration title = agent.getTitleGeneration();
        if (title != null && title.isEnabled()) {
            add(title.getLlmProvider(), title.getParameters(), title.getLlmModel(), found);
        }
        AgentConfiguration.DreamConfig dream = agent.getUserMemoryConfig() == null ? null : agent.getUserMemoryConfig().getDream();
        if (dream != null && dream.isEnabled() && dream.isSummarizeInteractions()) {
            add(dream.getLlmProvider(), dream.getParameters(), dream.getLlmModel(), found);
        }
        return List.copyOf(found);
    }

    private void addTask(LlmConfiguration.Task task, Set<Target> found) {
        String type = task.getType();
        Map<String, String> parameters = task.getParameters() == null ? Map.of() : task.getParameters();
        add(type, parameters, null, found);

        LlmConfiguration.ModelCascadeConfig cascade = task.getModelCascade();
        if (cascade != null && cascade.isEnabled()) {
            for (LlmConfiguration.CascadeStep step : cascade.getSteps() == null ? List.<LlmConfiguration.CascadeStep>of() : cascade.getSteps()) {
                add(isBlank(step.getType()) ? type : step.getType(),
                        CascadingModelExecutor.mergeParams(parameters, step.getParameters(), type, step.getType()), null, found);
            }
            if (cascade.getJudgeModel() != null) {
                add(cascade.getJudgeModel().getType(), cascade.getJudgeModel().getParameters(), null, found);
            }
        }

        LlmConfiguration.ConversationSummaryConfig summary = task.getConversationSummary();
        if (summary != null && summary.isEnabled()) {
            var effective = LlmTask.resolveEffectiveSummaryConfig(summary, type, LlmTask.resolveModelName(parameters, type));
            add(effective.getLlmProvider(),
                    LlmTask.inheritedSummaryParameters(parameters, type, effective.getLlmProvider(), new ArrayList<>()),
                    effective.getLlmModel(), found);
        }
        if (task.getToolResponseLimits() != null && "summarize".equalsIgnoreCase(task.getToolResponseLimits().getTruncationStrategy())
                && !isBlank(task.getToolResponseLimits().getSummarizerModel())) {
            add(type, parameters, task.getToolResponseLimits().getSummarizerModel(), found);
        }
        addGuardrails(task.getInputGuardrails(), found);
        addGuardrails(task.getOutputGuardrails(), found);
        addGuardrails(task.getToolCallGuardrails(), found);

        DocumentsConfig.Bridge bridge = task.getDocuments() == null ? null : task.getDocuments().getBridge();
        if (bridge != null && bridge.getImages() != null) {
            add(bridge.getImages().getType(), bridge.getImages().getParameters(), null, found);
        }
        if (bridge != null && bridge.getAudio() != null) {
            add(bridge.getAudio().getType(), bridge.getAudio().getParameters(), null, found);
        }
    }

    private void addGuardrails(List<? extends LlmConfiguration.GuardrailConfig> guardrails, Set<Target> found) {
        for (LlmConfiguration.GuardrailConfig guardrail : guardrails == null ? List.<LlmConfiguration.GuardrailConfig>of() : guardrails) {
            if (guardrail != null && guardrail.getParameters() != null) {
                add(guardrail.getParameters().get("provider"), guardrail.getParameters(), null, found);
            }
        }
    }

    private void add(String provider, Map<String, String> parameters, String model, Set<Target> found) {
        if (!isBlank(provider)) {
            found.add(targetOf(provider.trim(), isBlank(model) ? parameters : ModelParameterKeys.withModel(parameters, provider.trim(), model)));
        }
    }

    /** Where a model of this provider with these parameters is. */
    public Target targetOf(String provider, Map<String, String> configured) {
        Map<String, String> parameters = configured == null ? Map.of() : configured;
        Provider<ILanguageModelBuilder> known = builders.get(provider);
        if (known == null) {
            // Never called: the registry refuses an unknown provider.
            return new Target(provider, null, null, List.of(), notUsed(parameters, Set.of(), null));
        }
        ILanguageModelBuilder builder = known.get();
        String address;
        String model;
        try {
            address = builder.destination(parameters);
            model = builder.modelName(parameters);
        } catch (IllegalArgumentException e) {
            // Never called either, with an unknown region for example.
            address = null;
            model = null;
        }
        Set<String> read = builder.recognisedParameters();
        return new Target(provider, model, address, settingsOf(provider, parameters, read, builder.endpointParameters()),
                notUsed(parameters, read, address));
    }

    private static List<String> settingsOf(String provider, Map<String, String> parameters, Set<String> read, Set<String> endpoints) {
        List<String> settings = new ArrayList<>();
        for (ModelParameterCatalog.Param parameter : ModelParameterCatalog.defaultCatalog().params(provider)) {
            String value = parameters.get(parameter.key());
            if (CONNECTION.equals(parameter.group()) && read.contains(parameter.key()) && !endpoints.contains(parameter.key()) && !isBlank(value)) {
                settings.add(parameter.key() + ": " + value.trim());
            }
        }
        for (String key : SENT_ALONG) {
            if (read.contains(key) && !isBlank(parameters.get(key))) {
                String names = namesIn(parameters.get(key));
                settings.add(names.isEmpty() ? key : key + ": " + names);
            }
        }
        return settings;
    }

    private static String namesIn(String json) {
        try {
            JsonNode node = JSON.readTree(json);
            return node == null || !node.isObject()
                    ? ""
                    : String.join(", ", new TreeSet<>(node.properties().stream().map(Map.Entry::getKey).toList()));
        } catch (JsonProcessingException e) {
            return "";
        }
    }

    /**
     * The address parameters that are not where it goes, and the model parameters
     * that select nothing.
     */
    private static List<String> notUsed(Map<String, String> parameters, Set<String> read, String address) {
        Set<String> ignored = new TreeSet<>();
        parameters.forEach((key, value) -> {
            if (isBlank(value)) {
                return;
            }
            boolean used = read.contains(key);
            if (EndpointParameters.isEndpointKey(key)
                    ? !used || !value.trim().equals(address)
                    : ModelParameterCatalog.MODEL_KEYS.contains(key) && !used) {
                ignored.add(key);
            }
        });
        return List.copyOf(ignored);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
