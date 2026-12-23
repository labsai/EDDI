/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.image.Image;
import dev.langchain4j.data.message.ContentType;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInput;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;

import java.util.ArrayList;
import java.util.Base64;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Embeds media segments natively — the vector of the image itself, in the same
 * space as the knowledge base's text vectors.
 *
 * <p>
 * Only ever asked for a modality in {@link #supportedModalities()}: a model
 * that cannot embed a modality never receives it, and the pipeline takes the
 * text path instead. {@link #embedMedia} refuses one regardless, so a caller
 * that forgot to ask fails loudly rather than sending a provider media it
 * rejects or, worse, silently mis-embeds.
 *
 * <p>
 * Phase M1 has one implementation, {@link #over}, which uses langchain4j's own
 * multimodal request and so goes through the same decorators as the text path —
 * the throttle, the run's deadline and the shared provider cooldown. PDF pages,
 * audio and video (M2–M4) need an EDDI client over {@code OutboundHttp}, which
 * implements this same interface.
 */
public interface MultimodalEmbeddingModel {

    /** The modalities this model embeds natively. */
    Set<MediaModality> supportedModalities();

    /**
     * One vector per segment, in order.
     *
     * @throws IllegalArgumentException
     *             for a segment of a modality the model does not support
     */
    List<Embedding> embedMedia(List<MediaSegment> segments);

    /**
     * Native media embedding through a langchain4j model's
     * {@code embed(EmbeddingRequest)}: one request per segment, so each gets its
     * own vector rather than one aggregated over the parts (plan §16).
     *
     * @param model
     *            the knowledge base's ingestion model, with its decorators; its
     *            {@code supportedContentTypes()} decides what is native
     */
    static MultimodalEmbeddingModel over(EmbeddingModel model) {
        return over(model, (modality, segments) -> {
        });
    }

    /**
     * As above, saying after each request what was answered: a batch takes several
     * requests, and those answered before one fails, or with an answer that is
     * refused here, are paid for.
     */
    static MultimodalEmbeddingModel over(EmbeddingModel model, Answered answered) {
        return new LangchainMultimodalEmbeddingModel(model, answered);
    }

    /** Told of every request the provider answered. */
    @FunctionalInterface
    interface Answered {
        void answered(MediaModality modality, int segments);
    }

    /** See {@link MultimodalEmbeddingModel#over}. */
    final class LangchainMultimodalEmbeddingModel implements MultimodalEmbeddingModel {

        private final EmbeddingModel model;
        private final Answered answered;

        LangchainMultimodalEmbeddingModel(EmbeddingModel model, Answered answered) {
            this.model = model;
            this.answered = answered;
        }

        @Override
        public Set<MediaModality> supportedModalities() {
            Set<ContentType> types;
            try {
                types = model.supportedContentTypes();
            } catch (RuntimeException e) {
                return EnumSet.noneOf(MediaModality.class);
            }
            Set<MediaModality> modalities = EnumSet.noneOf(MediaModality.class);
            // Only the modalities this phase sends through langchain4j. A model that
            // declares PDF, audio or video gets them with their phase, not before.
            if (types != null && types.contains(ContentType.IMAGE)) {
                modalities.add(MediaModality.IMAGE);
            }
            return modalities;
        }

        @Override
        public List<Embedding> embedMedia(List<MediaSegment> segments) {
            Set<MediaModality> supported = supportedModalities();
            List<Embedding> embeddings = new ArrayList<>(segments.size());
            for (MediaSegment segment : segments) {
                if (!supported.contains(segment.modality())) {
                    throw new IllegalArgumentException("The embedding model cannot embed " + segment.modality().id()
                            + " natively");
                }
                Image image = Image.builder()
                        .base64Data(Base64.getEncoder().encodeToString(segment.bytes()))
                        .mimeType(segment.mimeType())
                        .build();
                EmbeddingRequest request = EmbeddingRequest.builder()
                        .input(EmbeddingInput.from(ImageContent.from(image)))
                        .inputType(EmbeddingInputType.DOCUMENT)
                        .build();
                EmbeddingResponse response = model.embed(request);
                answered.answered(segment.modality(), 1);
                if (response == null || response.embeddings() == null || response.embeddings().size() != 1) {
                    throw new IllegalStateException("The embedding model returned "
                            + (response == null || response.embeddings() == null ? 0 : response.embeddings().size())
                            + " vectors for one image");
                }
                embeddings.add(response.embeddings().getFirst());
            }
            return embeddings;
        }
    }
}
