/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.model;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("multimodal settings: defaults, capability and validation")
class MultimodalSettingsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    static MultimodalSettings.CompanionText companion() {
        var companion = new MultimodalSettings.CompanionText();
        companion.setProvider("gemini");
        companion.setParameters(Map.of("modelName", "gemini-2.5-flash", "apiKey", "${vault:gemini}"));
        return companion;
    }

    static RagConfiguration knowledgeBase(String provider, String model, MultimodalSettings multimodal) {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setEmbeddingProvider(provider);
        config.setEmbeddingParameters(model == null ? null : Map.of("model", model));
        config.setMultimodal(multimodal);
        return config;
    }

    static MultimodalSettings enabled(MultimodalSettings.CompanionText companion) {
        var multimodal = new MultimodalSettings();
        multimodal.setEnabled(true);
        multimodal.setCompanionText(companion);
        return multimodal;
    }

    @Nested
    @DisplayName("vectors")
    class Vectors {

        @Test
        @DisplayName("absent means BOTH for every modality — two vectors per media segment")
        void defaultIsBoth() {
            for (MediaModality modality : MediaModality.values()) {
                assertEquals(MediaVectors.Mode.BOTH, new MultimodalSettings().vectorsOrDefault().configured(modality));
            }
        }

        @Test
        @DisplayName("one value or a per-modality map, and written back in the shape it was read in")
        void stringOrMap() throws Exception {
            var single = MAPPER.readValue("{\"vectors\":\"MEDIA\"}", MultimodalSettings.class);
            assertEquals(MediaVectors.Mode.MEDIA, single.getVectors().configured(MediaModality.IMAGE));
            assertEquals("{\"vectors\":\"MEDIA\"}",
                    MAPPER.writeValueAsString(Map.of("vectors", single.getVectors())));

            var map = MAPPER.readValue("{\"vectors\":{\"default\":\"CAPTION\",\"image\":\"both\"}}",
                    MultimodalSettings.class);
            assertEquals(MediaVectors.Mode.BOTH, map.getVectors().configured(MediaModality.IMAGE));
            assertEquals(MediaVectors.Mode.CAPTION, map.getVectors().configured(MediaModality.VIDEO));
            var reread = MAPPER.readValue(MAPPER.writeValueAsString(map), MultimodalSettings.class);
            assertEquals(map.getVectors(), reread.getVectors());
        }

        @Test
        @DisplayName("an unknown mode or modality is refused by name")
        void unknownRefused() {
            assertThrows(Exception.class, () -> MAPPER.readValue("{\"vectors\":\"TWO\"}", MultimodalSettings.class));
            assertThrows(Exception.class,
                    () -> MAPPER.readValue("{\"vectors\":{\"hologram\":\"BOTH\"}}", MultimodalSettings.class));
        }
    }

    @Nested
    @DisplayName("capability")
    class Capability {

        @Test
        @DisplayName("gemini-embedding-2 declares images; every other configuration declares nothing")
        void declared() {
            assertEquals(Set.of(MediaModality.IMAGE), MultimodalSettings.declaredNativeModalities("gemini", null));
            assertEquals(Set.of(MediaModality.IMAGE),
                    MultimodalSettings.declaredNativeModalities("gemini", Map.of("model", "gemini-embedding-2")));
            assertTrue(MultimodalSettings.declaredNativeModalities("gemini", Map.of("model", "text-embedding-004"))
                    .isEmpty());
            assertTrue(MultimodalSettings.declaredNativeModalities("openai", Map.of()).isEmpty());
        }

        @Test
        @DisplayName("without native support a modality takes the text path, or nothing without a companion")
        void effectiveMode() {
            var multimodal = enabled(companion());
            multimodal.setVectors(MediaVectors.of(MediaVectors.Mode.MEDIA));
            assertEquals(MediaVectors.Mode.CAPTION, multimodal.effectiveMode(MediaModality.IMAGE, false));
            assertEquals(MediaVectors.Mode.MEDIA, multimodal.effectiveMode(MediaModality.IMAGE, true));
            assertNull(enabled(null).effectiveMode(MediaModality.IMAGE, false));
            assertEquals(MediaVectors.Mode.BOTH, enabled(companion()).effectiveMode(MediaModality.IMAGE, true));
        }
    }

    @Nested
    @DisplayName("validation")
    class Validation {

        @Test
        @DisplayName("the BOTH default on gemini-embedding-2 with a companion model saves")
        void defaultSaves() {
            assertDoesNotThrow(() -> knowledgeBase("gemini", "gemini-embedding-2", enabled(companion())).validate());
        }

        @Test
        @DisplayName("BOTH without a companion model is refused, naming both fixes")
        void bothNeedsCompanion() {
            var error = assertThrows(IllegalArgumentException.class,
                    () -> knowledgeBase("gemini", "gemini-embedding-2", enabled(null)).validate());
            assertTrue(error.getMessage().contains("companionText"), error.getMessage());
            assertTrue(error.getMessage().contains("MEDIA"), error.getMessage());
        }

        @Test
        @DisplayName("MEDIA alone on a native model needs no companion")
        void mediaOnlyNeedsNoCompanion() {
            var multimodal = enabled(null);
            multimodal.setVectors(MediaVectors.of(MediaVectors.Mode.MEDIA));
            assertDoesNotThrow(() -> knowledgeBase("gemini", "gemini-embedding-2", multimodal).validate());
        }

        @Test
        @DisplayName("a text-only embedding model with no companion model is refused")
        void textModelWithoutCompanion() {
            var multimodal = enabled(null);
            multimodal.setVectors(MediaVectors.of(MediaVectors.Mode.MEDIA));
            var error = assertThrows(IllegalArgumentException.class,
                    () -> knowledgeBase("openai", "text-embedding-3-small", multimodal).validate());
            assertTrue(error.getMessage().contains("natively"), error.getMessage());
        }

        @Test
        @DisplayName("MEDIA on a model that cannot embed images is refused; BOTH there saves and falls back")
        void mediaOnTextModel() {
            var media = enabled(companion());
            media.setVectors(MediaVectors.of(MediaVectors.Mode.MEDIA));
            assertThrows(IllegalArgumentException.class,
                    () -> knowledgeBase("openai", "text-embedding-3-small", media).validate());
            assertDoesNotThrow(() -> knowledgeBase("openai", "text-embedding-3-small", enabled(companion()))
                    .validate());
        }

        @Test
        @DisplayName("modalities of later phases are refused, not silently ignored")
        void laterModalitiesRefused() {
            var multimodal = enabled(companion());
            multimodal.setModalities(List.of(MediaModality.IMAGE, MediaModality.VIDEO));
            var error = assertThrows(IllegalArgumentException.class,
                    () -> knowledgeBase("gemini", null, multimodal).validate());
            assertTrue(error.getMessage().contains("video"), error.getMessage());
        }

        @Test
        @DisplayName("mediaMinScore and maxOutputTokens are bounded")
        void bounds() {
            var score = enabled(companion());
            score.setMediaMinScore(1.5);
            assertThrows(IllegalArgumentException.class, () -> knowledgeBase("gemini", null, score).validate());
            var tokens = enabled(companion());
            tokens.getCompanionText().setMaxOutputTokens(0);
            assertThrows(IllegalArgumentException.class, () -> knowledgeBase("gemini", null, tokens).validate());
        }
    }

    @Nested
    @DisplayName("a source's settings.media")
    class SourceMedia {

        private IngestionSource upload(MediaSourceSettings media) {
            var source = new IngestionSource();
            source.setName("files");
            source.setType(IngestionSource.TYPE_UPLOAD);
            var settings = new IngestionSource.IngestionSettings();
            settings.setMedia(media);
            source.setSettings(settings);
            return source;
        }

        private MediaSourceSettings media(boolean acknowledged) {
            var media = new MediaSourceSettings();
            media.setEnabled(true);
            media.setAcknowledgeProviderProcessing(acknowledged);
            return media;
        }

        private RagConfiguration withSource(MultimodalSettings multimodal, IngestionSource source) {
            var config = knowledgeBase("gemini", null, multimodal);
            config.setSources(List.of(source));
            return config;
        }

        @Test
        @DisplayName("off by default: a source without a media block reads no media")
        void offByDefault() {
            var source = upload(null);
            assertTrue(source.settings().mediaOrDefault().modalitiesWithin(enabled(companion())).isEmpty());
        }

        @Test
        @DisplayName("needs the knowledge base's multimodal block and the acknowledgement")
        void needsKnowledgeBaseAndAcknowledgement() {
            assertThrows(IllegalArgumentException.class, () -> withSource(null, upload(media(true))).validate());
            var error = assertThrows(IllegalArgumentException.class,
                    () -> withSource(enabled(companion()), upload(media(false))).validate());
            assertTrue(error.getMessage().contains("acknowledgeProviderProcessing"), error.getMessage());
            assertDoesNotThrow(() -> withSource(enabled(companion()), upload(media(true))).validate());
            assertEquals(Set.of(MediaModality.IMAGE),
                    upload(media(true)).settings().mediaOrDefault().modalitiesWithin(enabled(companion())));
        }

        @Test
        @DisplayName("a source type that does not read media reads none at run time, whatever its settings say")
        void webSourceReadsNoMediaAtRunTime() {
            var web = upload(media(true));
            web.setType(IngestionSource.TYPE_WEB);
            assertTrue(web.mediaModalities(enabled(companion()), false).isEmpty());
            assertEquals(Set.of(MediaModality.IMAGE), upload(media(true)).mediaModalities(enabled(companion()), false));
        }

        @Test
        @DisplayName("the paid-tier acknowledgement, when required, is needed at run time")
        void paidTierAtRunTime() {
            var source = upload(media(true));
            assertTrue(source.mediaModalities(enabled(companion()), true).isEmpty());
            source.settings().getMedia().setAcknowledgePaidTier(true);
            assertEquals(Set.of(MediaModality.IMAGE), source.mediaModalities(enabled(companion()), true));
        }

        @Test
        @DisplayName("without the acknowledgement no media is read at run time either, whatever bypassed validation")
        void unacknowledgedReadsNothing() {
            assertTrue(upload(media(false)).settings().mediaOrDefault().modalitiesWithin(enabled(companion()))
                    .isEmpty());
        }

        @Test
        @DisplayName("a web source and the audio/video window settings are refused")
        void refusals() {
            var web = upload(media(true));
            web.setType(IngestionSource.TYPE_WEB);
            var webConfig = new IngestionSource.WebSource();
            webConfig.setStartUrl("https://example.com/");
            web.setWeb(webConfig);
            assertThrows(IllegalArgumentException.class, () -> withSource(enabled(companion()), web).validate());

            var windows = media(true);
            windows.setWindowSeconds(Map.of("video", 30));
            assertThrows(IllegalArgumentException.class,
                    () -> withSource(enabled(companion()), upload(windows)).validate());
        }
    }
}
