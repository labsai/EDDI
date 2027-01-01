/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion.files;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.MediaModality;
import ai.labs.eddi.modules.ingestion.InMemoryIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.media.ImageSegmenterTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@DisplayName("uploading images to an upload source")
class IngestedFileServiceMediaTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private InMemoryIngestedFileStore fileStore;
    private IngestedFileService service;

    @BeforeEach
    void setUp() {
        fileStore = new InMemoryIngestedFileStore();
        service = new IngestedFileService(fileStore, new DocumentExtractors(List.of(new PlainTextExtractor())),
                mock(IngestionPipeline.class), new InMemoryIngestionStateStore(), new SimpleMeterRegistry());
    }

    private static IngestionSource source() {
        var source = new IngestionSource();
        source.setId("src-files");
        source.setName("photos");
        source.setType(IngestionSource.TYPE_UPLOAD);
        return source;
    }

    @Test
    @DisplayName("an image on a source without media is refused with the fix, not stored to fail every run")
    void refusedWithoutMedia() throws Exception {
        var outcome = service.upload(KB_ID, source(),
                List.of(IngestedFileService.IncomingFile.of("bike.png", ImageSegmenterTest.image(8, 8, "png"))));

        assertTrue(outcome.accepted().isEmpty());
        assertTrue(outcome.rejected().getFirst().reason().contains("settings.media"),
                outcome.rejected().getFirst().reason());
    }

    @Test
    @DisplayName("an image on a source that reads images is stored, typed from its bytes, and listed as media")
    void storedWithMedia() throws Exception {
        var outcome = service.upload(KB_ID, source(),
                List.of(IngestedFileService.IncomingFile.of("bike.dat", ImageSegmenterTest.image(8, 8, "png"))),
                Set.of(MediaModality.IMAGE));

        assertEquals(1, outcome.accepted().size(), String.valueOf(outcome.rejected()));
        assertEquals("image/png", outcome.accepted().getFirst().mimeType());
    }

    @Test
    @DisplayName("a Markdown file that happens to start like a GIF stays a Markdown file")
    void textUnderItsNameStaysText() {
        var outcome = service.upload(KB_ID, source(), List.of(IngestedFileService.IncomingFile.of("gif8.md",
                "GIF89a is the name of a format, not this file.".getBytes(StandardCharsets.UTF_8))),
                Set.of(MediaModality.IMAGE));

        assertEquals(1, outcome.accepted().size(), String.valueOf(outcome.rejected()));
        assertEquals("text/markdown", outcome.accepted().getFirst().mimeType());
    }

    @Test
    @DisplayName("an image stored before the store failed is accepted, and not also listed as rejected")
    void aFailureAfterStoringListsTheFileOnce() throws Exception {
        var failing = new InMemoryIngestedFileStore() {
            @Override
            public <T> T withUploadAdmission(String sourceKey, Supplier<T> action) {
                super.withUploadAdmission(sourceKey, action);
                throw new IIngestedFileStore.IngestedFileStoreException("could not release the admission", null);
            }
        };
        var onFailing = new IngestedFileService(failing, new DocumentExtractors(List.of(new PlainTextExtractor())),
                mock(IngestionPipeline.class), new InMemoryIngestionStateStore(), new SimpleMeterRegistry());

        var outcome = onFailing.upload(KB_ID, source(),
                List.of(IngestedFileService.IncomingFile.of("bike.png", ImageSegmenterTest.image(8, 8, "png"))),
                Set.of(MediaModality.IMAGE));

        assertEquals(1, outcome.accepted().size());
        assertTrue(outcome.rejected().isEmpty(), String.valueOf(outcome.rejected()));
    }

    @Test
    @DisplayName("the 400-byte TIFF that ended the server is refused at upload")
    void tiffThatClaimsTooMuchRefused() throws Exception {
        byte[] evil;
        try (var in = getClass().getResourceAsStream("/fixtures/ingestion/evil.tif")) {
            evil = in.readAllBytes();
        }
        var outcome = service.upload(KB_ID, source(), List.of(IngestedFileService.IncomingFile.of("evil.tif", evil)),
                Set.of(MediaModality.IMAGE));

        assertTrue(outcome.accepted().isEmpty());
        assertTrue(outcome.rejected().getFirst().reason().contains("damaged"), outcome.rejected().getFirst().reason());
    }

    @Test
    @DisplayName("a decompression bomb is refused at upload")
    void bombRefused() {
        var outcome = service.upload(KB_ID, source(),
                List.of(IngestedFileService.IncomingFile.of("bomb.png", ImageSegmenterTest.pngHeaderOnly(50_000,
                        50_000))),
                Set.of(MediaModality.IMAGE));

        assertTrue(outcome.accepted().isEmpty());
        assertTrue(outcome.rejected().getFirst().reason().contains("megapixels"),
                outcome.rejected().getFirst().reason());
    }
}
