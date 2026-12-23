/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.modules.ingestion.media.MediaMetadataKeys;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@code /search} and {@code /evaluate} read through the inspector: they must
 * show what an agent gets — one hit per image, and nothing outside a Drive
 * source's folder scope.
 */
@DisplayName("knowledge-base search over media entries")
class KnowledgeBaseInspectorMediaTest {

    private static final String KB_ID = "65f0aa11bb22cc33dd44ee55";

    private InMemoryEmbeddingStore<TextSegment> vectorStore;
    private KnowledgeBaseInspector inspector;

    @BeforeEach
    void setUp() {
        vectorStore = new InMemoryEmbeddingStore<>();
        EmbeddingStoreFactory storeFactory = mock(EmbeddingStoreFactory.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(vectorStore);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{1f, 0f})));
        EmbeddingModelFactory modelFactory = mock(EmbeddingModelFactory.class);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        inspector = new KnowledgeBaseInspector(new InMemoryIngestionStateStore(), new InMemoryIngestedFileStore(),
                storeFactory, modelFactory);
    }

    private static IngestionSource drive(List<DriveFolder> folders) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection("google-drive-sa");
        drive.setSharedDriveId("0Adrive");
        drive.setFolders(folders);
        var source = new IngestionSource();
        source.setId("src-drive");
        source.setName("photos");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return source;
    }

    private static RagConfiguration knowledgeBase(IngestionSource source) {
        var config = new RagConfiguration();
        config.setName("kb");
        var multimodal = new MultimodalSettings();
        multimodal.setEnabled(true);
        config.setMultimodal(multimodal);
        config.setSources(List.of(source));
        return config;
    }

    private void imagePair(String sourceKey, String folders) {
        for (String modality : List.of("image", "caption")) {
            Metadata metadata = new Metadata().put(IngestionPipeline.METADATA_DOCUMENT_ID, "img1")
                    .put(SourceMetadataKeys.SOURCE_KEY, sourceKey).put(SourceMetadataKeys.FOLDER_IDS, folders)
                    .put(MediaMetadataKeys.MODALITY, modality).put(MediaMetadataKeys.MEDIA_SEGMENT_ID, "img1#whole");
            vectorStore.add(Embedding.from("image".equals(modality) ? new float[]{1f, 0f} : new float[]{0.9f, 0.1f}),
                    TextSegment.from("[Image: bike.png]\nA red bicycle", metadata));
        }
        vectorStore.add(Embedding.from(new float[]{0.7f, 0.3f}), TextSegment.from("Bikes live in the yard",
                new Metadata().put(SourceMetadataKeys.SOURCE_KEY, sourceKey).put(SourceMetadataKeys.FOLDER_IDS,
                        "/fIn/")));
    }

    @Test
    @DisplayName("search returns an image once, with its native entry's score")
    void oneHitPerImage() {
        IngestionSource source = drive(List.of());
        imagePair(IngestionPipeline.stateKey(KB_ID, source), "/fIn/");

        var hits = inspector.search(KB_ID, knowledgeBase(source), null, "bicycle", 5, 0.1);

        assertEquals(2, hits.size(), String.valueOf(hits));
        assertEquals("image", hits.getFirst().metadata().get(MediaMetadataKeys.MODALITY));
    }

    @Test
    @DisplayName("search drops an image outside the source's folder scope")
    void folderScopeApplies() {
        IngestionSource source = drive(List.of(DriveFolder.ofId("fIn")));
        imagePair(IngestionPipeline.stateKey(KB_ID, source), "/fOut/");

        var hits = inspector.search(KB_ID, knowledgeBase(source), null, "bicycle", 5, 0.1);

        assertEquals(List.of("Bikes live in the yard"), hits.stream().map(KnowledgeBaseInspector.Chunk::text).toList());
    }
}
