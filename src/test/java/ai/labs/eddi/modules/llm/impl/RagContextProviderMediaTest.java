/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import ai.labs.eddi.configs.agents.IAgentStore;
import ai.labs.eddi.configs.agents.model.AgentConfiguration;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.MultimodalSettings;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.workflows.IWorkflowStore;
import ai.labs.eddi.configs.workflows.model.WorkflowConfiguration;
import ai.labs.eddi.engine.memory.IConversationMemory;
import ai.labs.eddi.engine.memory.IData;
import ai.labs.eddi.engine.memory.IDataFactory;
import ai.labs.eddi.engine.runtime.client.configuration.IResourceClientLibrary;
import ai.labs.eddi.modules.ingestion.FolderScopeRetrievalFilter;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore;
import ai.labs.eddi.modules.ingestion.IngestionPipeline;
import ai.labs.eddi.modules.ingestion.connector.SourceMetadataKeys;
import ai.labs.eddi.modules.ingestion.media.MediaMetadataKeys;
import ai.labs.eddi.modules.llm.model.LlmConfiguration;
import ai.labs.eddi.modules.rag.VectorSpaceGuard;
import ai.labs.eddi.utils.RestUtilities;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.output.Response;
import dev.langchain4j.store.embedding.EmbeddingSearchRequest;
import dev.langchain4j.store.embedding.EmbeddingSearchResult;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.inmemory.InMemoryEmbeddingStore;
import org.mockito.ArgumentCaptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * An agent's retrieval over a knowledge base holding images under {@code BOTH}:
 * the image is handed over once however many of its entries match, and a Drive
 * source's folder scope keeps an out-of-scope image out like any other chunk.
 */
@DisplayName("RAG retrieval over media entries")
class RagContextProviderMediaTest {

    private static final String KB_ID = "65f0aa11bb22cc33dd44ee55";
    private static final String HEADER = "[Image: bike.png] https://drive.google.com/open?id=img1";

    private IResourceClientLibrary resourceClientLibrary;
    private EmbeddingStoreFactory embeddingStoreFactory;
    private RagContextProvider provider;
    private IConversationMemory memory;
    private final InMemoryEmbeddingStore<TextSegment> store = new InMemoryEmbeddingStore<>();

    @BeforeEach
    void setUp() throws Exception {
        WorkflowTraversal.clearCache();
        var agentStore = mock(IAgentStore.class);
        var workflowStore = mock(IWorkflowStore.class);
        resourceClientLibrary = mock(IResourceClientLibrary.class);
        // The version a step pins is the current one.
        lenient().when(resourceClientLibrary.getCurrentResourceId(any(URI.class)))
                .thenAnswer(invocation -> RestUtilities.extractResourceId(invocation.getArgument(0)));
        var embeddingModelFactory = mock(EmbeddingModelFactory.class);
        embeddingStoreFactory = mock(EmbeddingStoreFactory.class);
        var dataFactory = mock(IDataFactory.class);
        @SuppressWarnings("unchecked")
        IData<Object> data = mock(IData.class);
        lenient().when(dataFactory.createData(anyString(), any())).thenReturn(data);

        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{1f, 0f})));
        when(embeddingModelFactory.getOrCreate(any(), any(), any())).thenReturn(model);
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(store);

        var step = new WorkflowConfiguration.WorkflowStep();
        step.setType(URI.create("eddi://ai.labs.rag"));
        step.setConfig(Map.of("uri", "eddi://ai.labs.rag/ragstore/rags/" + KB_ID + "?version=1"));
        var workflow = new WorkflowConfiguration();
        workflow.setWorkflowSteps(List.of(step));
        var agent = new AgentConfiguration();
        agent.setWorkflows(List.of(URI.create("eddi://ai.labs.workflow/workflowstore/workflows/wf-media?version=1")));
        when(agentStore.read("agent-media", 1)).thenReturn(agent);
        when(workflowStore.read("wf-media", 1)).thenReturn(workflow);

        provider = new RagContextProvider(agentStore, workflowStore, resourceClientLibrary, embeddingModelFactory,
                embeddingStoreFactory, dataFactory);
        IIngestionStateStore stateStore = mock(IIngestionStateStore.class);
        lenient().when(stateStore.resolvedScope(anyString())).thenReturn(Optional.empty());
        provider.folderScopes = new FolderScopeRetrievalFilter(stateStore);

        memory = mock(IConversationMemory.class);
        when(memory.getCurrentStep()).thenReturn(mock(IConversationMemory.IWritableConversationStep.class));
        when(memory.getAgentId()).thenReturn("agent-media");
        when(memory.getAgentVersion()).thenReturn(1);
    }

    @AfterEach
    void tearDown() {
        WorkflowTraversal.clearCache();
    }

    private static IngestionSource driveSource(List<DriveFolder> folders) {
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

    private RagConfiguration knowledgeBase(IngestionSource source) {
        var config = new RagConfiguration();
        config.setName("kb");
        config.setStoreType("in-memory");
        config.setMaxResults(5);
        config.setMinScore(0.5);
        var multimodal = new MultimodalSettings();
        multimodal.setEnabled(true);
        config.setMultimodal(multimodal);
        config.setSources(List.of(source));
        return config;
    }

    private void add(float[] vector, String text, Metadata metadata) {
        store.add(Embedding.from(vector), TextSegment.from(text, metadata));
    }

    /**
     * Both entries of one image, the native one scoring highest, under
     * {@code folders}.
     */
    private void image(String sourceKey, String folders) {
        String passage = HEADER + "\nA red bicycle leaning against a brick wall";
        add(new float[]{1f, 0f}, passage, entry(sourceKey, folders).put(MediaMetadataKeys.MODALITY, "image"));
        add(new float[]{0.95f, 0.05f}, passage, entry(sourceKey, folders).put(MediaMetadataKeys.MODALITY, "caption"));
    }

    private static Metadata entry(String sourceKey, String folders) {
        return new Metadata().put(IngestionPipeline.METADATA_DOCUMENT_ID, "img1")
                .put(SourceMetadataKeys.SOURCE_KEY, sourceKey)
                .put(SourceMetadataKeys.FOLDER_IDS, folders)
                .put(MediaMetadataKeys.MEDIA_SEGMENT_ID, "img1#whole");
    }

    private String retrieve(RagConfiguration config) throws Exception {
        when(resourceClientLibrary.getResource(any(URI.class), eq(RagConfiguration.class))).thenReturn(config);
        var task = new LlmConfiguration.Task();
        task.setEnableWorkflowRag(true);
        return provider.retrieveContext(memory, task, "bicycle");
    }

    private static int occurrences(String text, String needle) {
        int count = 0;
        for (int at = text.indexOf(needle); at >= 0; at = text.indexOf(needle, at + 1)) {
            count++;
        }
        return count;
    }

    @Test
    @DisplayName("an image whose native and caption entries both match is handed over once")
    void oneResultPerSegment() throws Exception {
        IngestionSource source = driveSource(List.of());
        image(IngestionPipeline.stateKey(KB_ID, source), "/fIn/");
        add(new float[]{0.8f, 0.2f}, "Bikes are stored in the yard.", entry(IngestionPipeline.stateKey(KB_ID, source),
                "/fIn/").put(MediaMetadataKeys.MEDIA_SEGMENT_ID, "txt1#chunk"));

        String context = retrieve(knowledgeBase(source));

        assertNotNull(context);
        assertEquals(1, occurrences(context, HEADER), context);
        assertTrue(context.contains("Bikes are stored"), context);
    }

    @Test
    @DisplayName("the store is sent the query text as well as its vector, as the content retriever sent it")
    void queryTextReachesTheStore() throws Exception {
        @SuppressWarnings("unchecked")
        EmbeddingStore<TextSegment> recording = mock(EmbeddingStore.class);
        when(recording.search(any())).thenReturn(new EmbeddingSearchResult<>(List.of()));
        when(embeddingStoreFactory.getOrCreate(anyString(), any(), any())).thenReturn(recording);

        retrieve(knowledgeBase(driveSource(List.of())));

        ArgumentCaptor<EmbeddingSearchRequest> request = ArgumentCaptor.forClass(EmbeddingSearchRequest.class);
        verify(recording).search(request.capture());
        assertEquals("bicycle", request.getValue().query());
        assertEquals(10, request.getValue().maxResults(), "room for pairs: twice maxResults");
    }

    @Test
    @DisplayName("an image in a folder outside the source's scope is not retrieved, whichever entry scores highest")
    void mediaRespectsFolderScope() throws Exception {
        IngestionSource source = driveSource(List.of(DriveFolder.ofId("fIn")));
        String sourceKey = IngestionPipeline.stateKey(KB_ID, source);
        image(sourceKey, "/fOut/");
        add(new float[]{0.8f, 0.2f}, "Bikes are stored in the yard.",
                new Metadata().put(IngestionPipeline.METADATA_DOCUMENT_ID, "txt1")
                        .put(SourceMetadataKeys.SOURCE_KEY, sourceKey)
                        .put(SourceMetadataKeys.FOLDER_IDS, "/fIn/"));

        String context = retrieve(knowledgeBase(source));

        assertNotNull(context);
        assertFalse(context.contains(HEADER), context);
        assertTrue(context.contains("Bikes are stored"), context);
    }

    @Test
    @DisplayName("a knowledge base whose every hit the folder scope drops is still pinned to its model")
    void adoptsTheModelEvenWhenTheScopeDropsEveryHit() throws Exception {
        VectorSpaceGuard guard = mock(VectorSpaceGuard.class);
        provider.vectorSpaceGuard = guard;
        IngestionSource source = driveSource(List.of(DriveFolder.ofId("fIn")));
        image(IngestionPipeline.stateKey(KB_ID, source), "/fOut/");

        retrieve(knowledgeBase(source));

        verify(guard).adoptAfterRetrieval(eq(KB_ID), any(RagConfiguration.class), any());
    }
}
