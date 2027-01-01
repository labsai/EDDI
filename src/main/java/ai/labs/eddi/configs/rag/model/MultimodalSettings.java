/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * How a knowledge base indexes media — the {@code multimodal} block.
 *
 * <pre>
 * "multimodal": {
 *   "enabled": true,
 *   "modalities": ["image"],
 *   "vectors": "BOTH",
 *   "mediaMinScore": null,
 *   "companionText": {
 *     "provider": "gemini",
 *     "parameters": { "modelName": "gemini-2.5-flash", "apiKey": "${vault:tenant/gemini}" },
 *     "instructions": "Describe this image for search.",
 *     "maxOutputTokens": 512
 *   }
 * }
 * </pre>
 *
 * <p>
 * One embedding model serves the whole index, text and media alike: the query
 * vector comes from it, so a native media vector is only comparable to a query
 * when the same model made both. A source opts in on its own with
 * {@code settings.media} ({@link MediaSourceSettings}); this block alone
 * ingests nothing.
 *
 * <p>
 * <b>Vectors.</b> {@link MediaVectors.Mode#BOTH} by default: every media
 * segment is stored twice, as its native embedding and as its companion text
 * embedded as text, under one {@code mediaSegmentId}; retrieval returns the
 * segment once. A modality the embedding model cannot embed natively falls back
 * to the text path ({@link MediaVectors.Mode#CAPTION}) whatever is configured,
 * and is skipped and counted when there is no companion model either.
 */
public class MultimodalSettings {

    /** What the companion model is asked when no instructions are configured. */
    public static final String DEFAULT_IMAGE_INSTRUCTIONS = "Describe this image for search. Transcribe any visible text "
            + "verbatim, then describe the subject, the setting and anything a person might search for. Do not "
            + "identify or name people from their appearance.";

    public static final int DEFAULT_MAX_OUTPUT_TOKENS = 512;
    public static final int MAX_OUTPUT_TOKENS_CEILING = 4096;

    /**
     * The longest companion text kept, whatever the model returned: it is stored on
     * both entries of the segment and repeated in every retrieval that hits it.
     */
    public static final int MAX_COMPANION_CHARACTERS = 4_000;

    private boolean enabled;

    /**
     * The modalities this knowledge base indexes; absent means every available one.
     */
    private List<MediaModality> modalities = new ArrayList<>();

    private MediaVectors vectors;

    /**
     * Threshold for native media entries; null uses the knowledge base's
     * {@code minScore}. Cross-modal similarity is not documented to share the
     * text-to-text range, so it is tuned on its own (with {@code /evaluate}).
     */
    private Double mediaMinScore;

    private CompanionText companionText;

    /** The chat model that writes a segment's caption, transcript or OCR. */
    public static class CompanionText {

        /**
         * A {@code ChatModelRegistry} type, such as {@code gemini} or {@code openai}.
         */
        private String provider;

        /**
         * The model's parameters, as an LLM task's: {@code modelName}, {@code apiKey}
         * (a {@code ${vault:…}} reference), {@code baseUrl}, {@code timeout}.
         */
        private Map<String, String> parameters;

        /** What the model is asked; null uses {@link #DEFAULT_IMAGE_INSTRUCTIONS}. */
        private String instructions;

        private Integer maxOutputTokens;

        public boolean configured() {
            return provider != null && !provider.isBlank();
        }

        public int maxOutputTokensOrDefault() {
            return maxOutputTokens == null ? DEFAULT_MAX_OUTPUT_TOKENS : maxOutputTokens;
        }

        public String instructionsOrDefault() {
            return instructions == null || instructions.isBlank() ? DEFAULT_IMAGE_INSTRUCTIONS : instructions;
        }

        /** The model name, for metadata and the change key; null when unset. */
        public String modelName() {
            if (parameters == null) {
                return null;
            }
            String model = parameters.get("modelName");
            return model != null ? model : parameters.get("model");
        }

        public String getProvider() {
            return provider;
        }

        public void setProvider(String provider) {
            this.provider = provider;
        }

        public Map<String, String> getParameters() {
            return parameters;
        }

        public void setParameters(Map<String, String> parameters) {
            this.parameters = parameters;
        }

        public String getInstructions() {
            return instructions;
        }

        public void setInstructions(String instructions) {
            this.instructions = instructions;
        }

        public Integer getMaxOutputTokens() {
            return maxOutputTokens;
        }

        public void setMaxOutputTokens(Integer maxOutputTokens) {
            this.maxOutputTokens = maxOutputTokens;
        }
    }

    /**
     * The modalities an embedding configuration can embed natively, judged from the
     * configuration alone — for the save-time check and the Manager's status, which
     * must not build a client.
     *
     * <p>
     * Mirrors langchain4j's own rule: {@code GoogleAiEmbeddingModel} declares
     * {@code IMAGE} support for a model whose name contains {@code embedding-2},
     * and every other EDDI embedding client declares text only. A run asks the
     * built model ({@code supportedContentTypes()}), which is the authority.
     */
    public static Set<MediaModality> declaredNativeModalities(String embeddingProvider,
                                                              Map<String, String> embeddingParameters) {
        String provider = embeddingProvider == null ? "" : embeddingProvider.trim();
        if (!"gemini".equals(provider)) {
            return EnumSet.noneOf(MediaModality.class);
        }
        String model = EmbeddingParameters.modelName(embeddingParameters == null ? Map.of() : embeddingParameters,
                "gemini-embedding-2");
        return model != null && model.contains("embedding-2")
                ? EnumSet.of(MediaModality.IMAGE)
                : EnumSet.noneOf(MediaModality.class);
    }

    /**
     * The vectors a segment of {@code modality} is stored with.
     *
     * @param nativeSupported
     *            whether the knowledge base's embedding model embeds the modality
     *            itself
     * @return the mode to use, or null when the segment cannot be indexed at all —
     *         no native support and no companion model
     */
    public MediaVectors.Mode effectiveMode(MediaModality modality, boolean nativeSupported) {
        boolean companion = companionText != null && companionText.configured();
        if (!nativeSupported) {
            // The text path: a model that cannot embed the media never receives it.
            return companion ? MediaVectors.Mode.CAPTION : null;
        }
        MediaVectors.Mode configured = vectorsOrDefault().configured(modality);
        // validate() refuses a text vector without a companion model; a stored
        // configuration that predates it keeps its native vector with header-only
        // text rather than failing every image.
        return configured.textVector() && !companion ? MediaVectors.Mode.MEDIA : configured;
    }

    /** The modalities indexed: the configured ones, or every available one. */
    public Set<MediaModality> modalitiesOrDefault() {
        return modalities == null || modalities.isEmpty()
                ? EnumSet.copyOf(MediaModality.availableModalities())
                : EnumSet.copyOf(modalities);
    }

    public MediaVectors vectorsOrDefault() {
        return vectors == null ? MediaVectors.defaults() : vectors;
    }

    /**
     * @param minScore
     *            the knowledge base's (or the task's) text threshold
     */
    public double mediaMinScoreOr(double minScore) {
        return mediaMinScore == null ? minScore : mediaMinScore;
    }

    /**
     * @throws IllegalArgumentException
     *             naming the field and the fix
     */
    void validate(String knowledgeBase, String embeddingProvider, Map<String, String> embeddingParameters) {
        if (!enabled) {
            return;
        }
        String prefix = "multimodal of knowledge base '" + knowledgeBase + "'";
        if (modalities != null) {
            for (MediaModality modality : modalities) {
                if (modality == null) {
                    throw new IllegalArgumentException(prefix + ": modalities contains a null entry");
                }
                if (!modality.available()) {
                    throw new IllegalArgumentException(prefix + ": modality '" + modality.id()
                            + "' is not supported yet (supported: " + availableIds() + ")");
                }
            }
        }
        if (mediaMinScore != null && (mediaMinScore.isNaN() || mediaMinScore < 0.0 || mediaMinScore > 1.0)) {
            throw new IllegalArgumentException(prefix + ": mediaMinScore must be between 0 and 1");
        }
        boolean companion = companionText != null && companionText.configured();
        if (companionText != null && companionText.maxOutputTokens != null
                && (companionText.maxOutputTokens < 1 || companionText.maxOutputTokens > MAX_OUTPUT_TOKENS_CEILING)) {
            throw new IllegalArgumentException(prefix + ": companionText.maxOutputTokens must be between 1 and "
                    + MAX_OUTPUT_TOKENS_CEILING);
        }
        Set<MediaModality> nativeModalities = declaredNativeModalities(embeddingProvider, embeddingParameters);
        for (MediaModality modality : modalitiesOrDefault()) {
            MediaVectors.Mode mode = vectorsOrDefault().configured(modality);
            boolean nativeSupported = nativeModalities.contains(modality);
            if (!nativeSupported && !companion) {
                throw new IllegalArgumentException(prefix + ": the embedding model cannot embed " + modality.id()
                        + " natively, and no companionText model is configured to describe it. Configure "
                        + "companionText, or use an embedding model with native " + modality.id()
                        + " support (gemini-embedding-2)");
            }
            if (!nativeSupported && mode == MediaVectors.Mode.MEDIA) {
                throw new IllegalArgumentException(prefix + ": vectors for " + modality.id() + " is MEDIA, but the "
                        + "embedding model cannot embed " + modality.id() + " natively. Use BOTH or CAPTION, or an "
                        + "embedding model with native " + modality.id() + " support (gemini-embedding-2)");
            }
            if (mode.textVector() && !companion) {
                throw new IllegalArgumentException(prefix + ": vectors for " + modality.id() + " is " + mode
                        + ", which embeds a companion text, but no companionText model is configured. Configure "
                        + "companionText, or set vectors to MEDIA");
            }
        }
    }

    private static String availableIds() {
        return MediaModality.availableModalities().stream().map(MediaModality::id).toList().toString();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<MediaModality> getModalities() {
        return modalities;
    }

    public void setModalities(List<MediaModality> modalities) {
        this.modalities = modalities == null ? new ArrayList<>() : modalities;
    }

    public MediaVectors getVectors() {
        return vectors;
    }

    public void setVectors(MediaVectors vectors) {
        this.vectors = vectors;
    }

    public Double getMediaMinScore() {
        return mediaMinScore;
    }

    public void setMediaMinScore(Double mediaMinScore) {
        this.mediaMinScore = mediaMinScore;
    }

    public CompanionText getCompanionText() {
        return companionText;
    }

    public void setCompanionText(CompanionText companionText) {
        this.companionText = companionText;
    }
}
