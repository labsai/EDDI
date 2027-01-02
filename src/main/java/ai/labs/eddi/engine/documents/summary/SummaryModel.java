/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.summary;

import ai.labs.eddi.configs.llm.ILlmStore;
import ai.labs.eddi.configs.variables.GlobalVariableResolver;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.modules.llm.impl.SummarizationService;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.utils.RestUtilities;

import java.net.URI;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * The model that writes a document summary, from the LLM configuration that
 * {@code documents.large.summary.llm} names (WP 4b.2): the configuration's
 * first task gives the provider ({@code type}) and the parameters, credentials
 * as vault references included. The parameters are handed to the summarizer as
 * they are stored; its model registry resolves the vault references with the
 * requesting agent's grants.
 *
 * @param llmConfigId
 *            {@code <id>@<version>} of the configuration read — the producer in
 *            the summary cache key, so a new version of the configuration never
 *            serves a summary another version wrote
 * @param provider
 *            the task's {@code type}, variables resolved
 * @param model
 *            the model the parameters name, or {@code default}
 * @param parameters
 *            the task's parameters
 * @param cacheModel
 *            {@code <type>/<model>} as the configuration writes them: what
 *            cache keys name, so that a variable changed later does not orphan
 *            the entries of a finished job
 * @since 6.8.0
 */
public record SummaryModel(String llmConfigId, String provider, String model, Map<String, String> parameters, String cacheModel) {

    /** The resource host of an LLM configuration URI. */
    public static final String LLM_RESOURCE_HOST = "ai.labs.llm";

    public SummaryModel {
        parameters = parameters == null ? Map.of() : Collections.unmodifiableMap(new HashMap<>(parameters));
    }

    /** A model written without variables. */
    public SummaryModel(String llmConfigId, String provider, String model, Map<String, String> parameters) {
        this(llmConfigId, provider, model, parameters, provider + "/" + model);
    }

    /**
     * An LLM configuration reference: its id, and the version named or {@code null}
     * for the current one.
     */
    public record Reference(String id, Integer version) {
    }

    /** A configuration as read, with the version it was read at. */
    public record Found(LlmConfiguration configuration, int version) {
    }

    /** Why a reference names no usable model; the message names the reason. */
    public static final class Unusable extends Exception {

        public Unusable(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * The configuration's URI at the version read: what a request stores, so that a
     * new version of the configuration is a new request (and a new job) rather than
     * a finished job whose cache entries no longer match.
     */
    public String pinnedReference() {
        int at = llmConfigId.lastIndexOf('@');
        return "eddi://" + LLM_RESOURCE_HOST + "/llmstore/llms/" + llmConfigId.substring(0, at) + "?version=" + llmConfigId.substring(at + 1);
    }

    /** {@code <provider>/<model>}, as prices name a model. */
    public String pricingModel() {
        return provider + "/" + model;
    }

    /**
     * Parses a reference: an LLM configuration URI
     * ({@code eddi://ai.labs.llm/llmstore/llms/<id>}, {@code ?version=<n>}
     * optional) or a bare id.
     *
     * @throws Unusable
     *             when it names no LLM configuration
     */
    public static Reference parse(String reference) throws Unusable {
        if (reference == null || reference.isBlank()) {
            throw new Unusable("no summary model is configured (documents.large.summary.llm)");
        }
        String trimmed = reference.strip();
        if (!trimmed.contains("://")) {
            if (!RestUtilities.isValidId(trimmed)) {
                throw new Unusable("'" + trimmed + "' is neither an LLM configuration id nor an LLM configuration URI");
            }
            return new Reference(trimmed, null);
        }
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            throw new Unusable("'" + trimmed + "' is not an LLM configuration URI");
        }
        if (!LLM_RESOURCE_HOST.equals(uri.getHost())) {
            throw new Unusable("'" + trimmed + "' does not name an LLM configuration (expected eddi://" + LLM_RESOURCE_HOST + "/llmstore/llms/<id>)");
        }
        IResourceStore.IResourceId id = RestUtilities.extractResourceId(uri);
        if (id == null || id.getId() == null) {
            throw new Unusable("'" + trimmed + "' names no LLM configuration id");
        }
        // extractResourceId reports an absent version as 0.
        return new Reference(id.getId(), id.getVersion() == null || id.getVersion() < 1 ? null : id.getVersion());
    }

    /** A lookup reading {@code store}: the version named, else the current one. */
    public static Function<Reference, Found> lookup(ILlmStore store) {
        return reference -> {
            try {
                int version = reference.version() != null ? reference.version() : store.getCurrentResourceId(reference.id()).getVersion();
                LlmConfiguration configuration = store.read(reference.id(), version);
                return configuration == null ? null : new Found(configuration, version);
            } catch (IResourceStore.ResourceNotFoundException e) {
                return null;
            } catch (IResourceStore.ResourceStoreException e) {
                throw new IllegalStateException("The summary model's LLM configuration could not be read", e);
            }
        };
    }

    /**
     * The task whose provider and parameters make the calls: the first one that
     * names a provider, or {@code null}.
     */
    public static LlmConfiguration.Task taskOf(LlmConfiguration configuration) {
        return configuration == null || configuration.tasks() == null
                ? null
                : configuration.tasks().stream().filter(t -> t != null && t.getType() != null && !t.getType().isBlank()).findFirst().orElse(null);
    }

    /**
     * The model {@code reference} names.
     *
     * @throws Unusable
     *             when the reference does not parse, the configuration does not
     *             exist or cannot be read, or it has no task with a provider
     */
    public static SummaryModel resolve(String reference, Function<Reference, Found> lookup) throws Unusable {
        return resolve(reference, lookup, null);
    }

    /**
     * As {@link #resolve(String, Function)}, with a {@code ${vars:...}} type and
     * model name resolved as an LLM task resolves them: a type that reaches a
     * restricted provider only through a variable is refused.
     */
    public static SummaryModel resolve(String reference, Function<Reference, Found> lookup, GlobalVariableResolver variables) throws Unusable {
        Reference parsed = parse(reference);
        Found found;
        try {
            found = lookup.apply(parsed);
        } catch (RuntimeException e) {
            throw new Unusable("the summary model's LLM configuration could not be read");
        }
        if (found == null || found.configuration() == null) {
            throw new Unusable(
                    "the summary model's LLM configuration " + parsed.id() + (parsed.version() == null ? "" : " version " + parsed.version())
                            + " does not exist, or this agent may not use it (the agent's owner needs view access to it)");
        }
        LlmConfiguration.Task task = taskOf(found.configuration());
        if (task == null) {
            throw new Unusable("the summary model's LLM configuration " + parsed.id() + " has no task with a provider type");
        }
        String type = task.getType().strip();
        String provider = type;
        if (variables != null) {
            provider = SummarizationService.resolveProviderType(variables, type).orElseThrow(() -> new Unusable("the summary model's type '" + type
                    + "' reaches a restricted provider only through a variable; name the provider literally"));
        }
        Map<String, String> parameters = task.getParameters() == null ? Map.of() : task.getParameters();
        String model = parameters.get(SummarizationService.modelParameterKey(provider));
        String written = model == null || model.isBlank() ? "default" : model.strip();
        String resolved = written;
        if (variables != null && GlobalVariableResolver.containsReference(written)) {
            String value = variables.resolveValue(written);
            resolved = value != null ? value.strip() : written;
        }
        return new SummaryModel(parsed.id() + "@" + found.version(), provider, resolved, parameters, type + "/" + written);
    }
}
