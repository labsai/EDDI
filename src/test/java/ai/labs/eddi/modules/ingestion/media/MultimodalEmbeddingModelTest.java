/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.media;

import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.llm.impl.ThrottledEmbeddingModel;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.message.ContentType;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingRequest;
import dev.langchain4j.model.embedding.response.EmbeddingResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("native media embedding through langchain4j")
class MultimodalEmbeddingModelTest {

    /** Declares image support, and answers 429 to its first image request. */
    static final class ImageModel implements EmbeddingModel {
        final List<EmbeddingRequest> requests = new ArrayList<>();
        int refusals;
        final boolean images;

        ImageModel(boolean images, int refusals) {
            this.images = images;
            this.refusals = refusals;
        }

        @Override
        public EmbeddingResponse embed(EmbeddingRequest request) {
            requests.add(request);
            if (refusals-- > 0) {
                throw new RateLimitException("429 RESOURCE_EXHAUSTED: retry in 2s");
            }
            return EmbeddingResponse.builder().embeddings(List.of(Embedding.from(new float[]{0.5f}))).build();
        }

        @Override
        public Set<ContentType> supportedContentTypes() {
            return images ? Set.of(ContentType.TEXT, ContentType.IMAGE) : Set.of(ContentType.TEXT);
        }
    }

    private static MediaSegment image() throws Exception {
        return ImageSegmenter.segment(ImageSegmenterTest.image(4, 4, "png"), "image/png").getFirst();
    }

    @Test
    @DisplayName("one request per image, carrying the image as base64 ImageContent")
    void oneRequestPerImage() throws Exception {
        ImageModel delegate = new ImageModel(true, 0);
        List<Embedding> vectors = MultimodalEmbeddingModel.over(delegate).embedMedia(List.of(image(), image()));

        assertEquals(2, vectors.size());
        assertEquals(2, delegate.requests.size());
        var contents = delegate.requests.getFirst().inputs().getFirst().contents();
        assertEquals(1, contents.size());
        assertTrue(contents.getFirst() instanceof ImageContent image && image.image().base64Data() != null
                && "image/png".equals(image.image().mimeType()));
    }

    @Test
    @DisplayName("the capability comes from the model, and an unsupported modality is refused, never sent")
    void capabilityFromTheModel() throws Exception {
        assertEquals(Set.of(MediaModality.IMAGE), MultimodalEmbeddingModel.over(new ImageModel(true, 0))
                .supportedModalities());
        ImageModel textOnly = new ImageModel(false, 0);
        var model = MultimodalEmbeddingModel.over(textOnly);
        assertTrue(model.supportedModalities().isEmpty());
        MediaSegment segment = image();
        assertThrows(IllegalArgumentException.class, () -> model.embedMedia(List.of(segment)));
        assertTrue(textOnly.requests.isEmpty(), "nothing reached the provider");
    }

    @Test
    @DisplayName("each answered request is reported as it returns, also when a later one fails or is answered wrongly")
    void answeredRequestsAreReported() throws Exception {
        List<MediaSegment> two = List.of(image(), image());
        List<Integer> answered = new ArrayList<>();
        for (boolean fails : new boolean[]{true, false}) {
            answered.clear();
            int[] calls = {0};
            EmbeddingModel secondGoesWrong = new EmbeddingModel() {
                @Override
                public EmbeddingResponse embed(EmbeddingRequest request) {
                    boolean second = ++calls[0] == 2;
                    if (second && fails) {
                        throw new IllegalStateException("connection reset");
                    }
                    return EmbeddingResponse.builder()
                            .embeddings(second ? List.of() : List.of(Embedding.from(new float[]{0.5f}))).build();
                }

                @Override
                public Set<ContentType> supportedContentTypes() {
                    return Set.of(ContentType.IMAGE);
                }
            };
            var model = MultimodalEmbeddingModel.over(secondGoesWrong, (modality, segments) -> answered.add(segments));

            assertThrows(IllegalStateException.class, () -> model.embedMedia(two));

            assertEquals(fails ? List.of(1) : List.of(1, 1), answered);
        }
    }

    @Test
    @DisplayName("an image request goes through the ingestion throttle: a 429 is waited out and repeated")
    void throttled() throws Exception {
        ImageModel delegate = new ImageModel(true, 1);
        List<Duration> slept = new ArrayList<>();
        Instant now = Instant.parse("2026-11-23T10:00:00Z");
        var throttled = ThrottledEmbeddingModel.of(delegate, "gemini", 3, true, null, slept::add, () -> now);

        var vectors = MultimodalEmbeddingModel.over(throttled).embedMedia(List.of(image()));

        assertEquals(1, vectors.size());
        assertEquals(2, delegate.requests.size(), "refused once, then repeated");
        assertEquals(1, slept.size());
    }
}
