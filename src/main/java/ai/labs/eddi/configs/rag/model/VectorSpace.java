/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.Locale;
import java.util.Map;

/**
 * The geometry a knowledge base's vectors live in: which embedding model made
 * them, and how many numbers each one has. Two vectors are only comparable when
 * they come from the same space, so this is what must match between what a
 * vector store holds and what a knowledge base is configured to write and
 * search with.
 *
 * <h2>What counts</h2>
 * <ul>
 * <li>the embedding provider and the model it is asked for — the model, or for
 * Azure OpenAI the deployment (which stands for one model);</li>
 * <li>the output size: {@code dimensions} or Gemini's
 * {@code outputDimensionality} when configured, and the size actually measured
 * from the first embedding an ingestion makes;</li>
 * <li>Gemini's {@code taskType}, which changes the vector a given text gets.
 * </li>
 * </ul>
 * Credentials, endpoints, timeouts and retries are not part of it: moving a
 * model to another host, or rotating a key, does not change a vector. No
 * embedding provider here exposes a normalisation switch; if one is added, it
 * belongs in this record.
 *
 * <p>
 * The record has a short text form ({@link #encode}) because that is what is
 * kept next to the vector store's location, and a client-safe description
 * ({@link #describe}) because the same text is shown to operators.
 *
 * @param dimension
 *            the vector size, or {@code null} while it is not known (a
 *            configuration that does not fix it, before anything was embedded)
 */
public record VectorSpace(String provider, String model, String deployment, String taskType, Integer dimension) {

    private static final String VERSION = "v1";
    private static final String DEFAULT_PROVIDER = "openai";

    public VectorSpace {
        provider = normalize(provider).isEmpty() ? DEFAULT_PROVIDER : normalize(provider);
        // The model the provider's builder really uses: an omitted model and its
        // default written out are one model. Applied on decode too, so a record
        // written with the model omitted (as every one before this was) reads as the
        // default and an equivalent edit is not taken for a model change.
        model = normalize(model).isEmpty() ? normalize(EmbeddingParameters.defaultModel(provider)) : normalize(model);
        deployment = normalize(deployment).isEmpty() && "azure-openai".equals(provider)
                ? normalize(EmbeddingParameters.AZURE_DEFAULT_DEPLOYMENT)
                : normalize(deployment);
        taskType = normalize(taskType);
        if (dimension != null && dimension <= 0) {
            dimension = null;
        }
    }

    /**
     * The space a knowledge base is configured for. {@code params} are the
     * knowledge base's embedding parameters with global variables already resolved
     * (an unresolved reference compares as the reference).
     */
    public static VectorSpace of(RagConfiguration config, Map<String, String> params) {
        Map<String, String> p = params == null ? Map.of() : params;
        String sizeKey = sizeParameter(config.getEmbeddingProvider());
        Integer dimension = sizeKey == null ? null : firstInt(p.get(sizeKey), null);
        return new VectorSpace(config.getEmbeddingProvider(), EmbeddingParameters.modelName(p, ""),
                p.get("deploymentName"), p.get("taskType"), dimension);
    }

    /**
     * {@link #of}, or {@code null} when a parameter that decides the space still
     * holds a global-variable reference ({@code ${...}}) after resolution: a space
     * judged or recorded on text that is not the configuration's real value would
     * be wrong either way.
     * <p>
     * Only the parameters {@link #of} reads count: the model key it takes
     * ({@code model}, else {@code modelName}), {@code deploymentName},
     * {@code taskType} and the provider's own size parameter. A size parameter the
     * provider ignores — a leftover {@code dimensions} on a Gemini configuration —
     * does not decide the space, so a reference in it left unresolved refuses
     * nothing.
     */
    public static VectorSpace ofResolved(RagConfiguration config, Map<String, String> resolved) {
        if (resolved != null) {
            String modelKey = isBlank(resolved.get("model")) ? "modelName" : "model";
            String sizeKey = sizeParameter(config.getEmbeddingProvider());
            for (String key : new String[]{modelKey, "deploymentName", "taskType", sizeKey}) {
                String value = key == null ? null : resolved.get(key);
                if (value != null && value.contains("${")) {
                    return null;
                }
            }
        }
        return of(config, resolved);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * The parameter the provider's model builder reads the vector size from, or
     * {@code null} where it reads none: a size given anyway is not what the vectors
     * get, so it is left unknown and measured on the first embedding.
     */
    static String sizeParameter(String provider) {
        return switch (provider == null ? "" : provider.strip().toLowerCase(Locale.ROOT)) {
            case "openai", "azure-openai", "bedrock" -> "dimensions";
            case "gemini" -> "outputDimensionality";
            default -> null;
        };
    }

    /** The same space with a measured vector size. */
    public VectorSpace withDimension(Integer measured) {
        return new VectorSpace(provider, model, deployment, taskType, measured);
    }

    /**
     * Whether vectors of {@code other} cannot be searched together with vectors of
     * this space. A vector size that is unknown on either side is not a conflict:
     * it is checked when it becomes known.
     */
    public boolean conflictsWith(VectorSpace other) {
        if (other == null) {
            return false;
        }
        return !sameModelAs(other) || (dimension != null && other.dimension != null && !dimension.equals(other.dimension));
    }

    /**
     * Whether the same embedding model made, or would make, the vectors — size
     * aside.
     */
    public boolean sameModelAs(VectorSpace other) {
        return other != null && provider.equalsIgnoreCase(other.provider) && model.equalsIgnoreCase(other.model)
                && deployment.equalsIgnoreCase(other.deployment) && taskType.equalsIgnoreCase(other.taskType);
    }

    /** A readable, secret-free description for messages shown to operators. */
    public String describe() {
        StringBuilder text = new StringBuilder(provider);
        String name = !deployment.isEmpty() ? deployment : model;
        text.append(" / ").append(name.isEmpty() ? "default model" : name);
        if (!taskType.isEmpty()) {
            text.append(" (").append(taskType).append(')');
        }
        text.append(dimension == null ? ", dimension not yet known" : ", " + dimension + " dimensions");
        return text.toString();
    }

    /** The text form that is stored. */
    public String encode() {
        return String.join("|", VERSION, provider, model, deployment, taskType, dimension == null ? "" : dimension.toString());
    }

    /**
     * Reads {@link #encode}'s output; {@code null} for anything else, including
     * text written by a later version that this one cannot read.
     */
    public static VectorSpace decode(String encoded) {
        if (encoded == null) {
            return null;
        }
        String[] parts = encoded.split("\\|", -1);
        if (parts.length != 6 || !VERSION.equals(parts[0])) {
            return null;
        }
        return new VectorSpace(parts[1], parts[2], parts[3], parts[4], firstInt(parts[5], null));
    }

    private static String normalize(String value) {
        // The separator cannot occur in a stored component, and case is not
        // significant for a provider or model name.
        return value == null ? "" : value.trim().replace('|', '/').toLowerCase(Locale.ROOT);
    }

    private static Integer firstInt(String first, String second) {
        for (String candidate : new String[]{first, second}) {
            if (candidate != null && !candidate.isBlank()) {
                try {
                    int parsed = Integer.parseInt(candidate.trim());
                    return parsed > 0 ? parsed : null;
                } catch (NumberFormatException e) {
                    // Not a number — a reference that did not resolve, say. The size is
                    // simply unknown until it is measured.
                    return null;
                }
            }
        }
        return null;
    }
}
