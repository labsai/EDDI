/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.rag.IRestRagIngestion.KnowledgeBaseSearch;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.PersonalKnowledgeBases;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.modules.ingestion.files.IngestedFileService;
import ai.labs.eddi.modules.ingestion.KnowledgeBaseInspector;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.rag.RagIngestionService;
import jakarta.ws.rs.ForbiddenException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * No endpoint that runs, fills or reads a knowledge base with audience
 * {@code OWNER} answers somebody else, whatever their access to it.
 */
class PersonalKnowledgeBaseEndpointsTest {

    private static final String KB = "aabbccddee1122334455";
    private static final String SOURCE = PersonalKnowledgeBases.SOURCE_ID;

    private final RagIngestionService documents = mock(RagIngestionService.class);
    private final RagSourceIngestionService sources = mock(RagSourceIngestionService.class);
    private final KnowledgeBaseInspector inspector = mock(KnowledgeBaseInspector.class);
    private RestRagIngestion rest;
    private IRestRagStore configs;

    @BeforeEach
    void setUp() {
        IRestRagStore store = mock(IRestRagStore.class);
        configs = store;
        when(store.readRag(eq(KB), anyInt())).thenAnswer(invocation -> PersonalKnowledgeBases.ownedBy("alice"));
        rest = new RestRagIngestion(store, documents, sources, mock(IngestedFileService.class), inspector,
                mock(ResourceAccessGuard.class), mock(SpaceReferenceGuard.class));
    }

    @Test
    @DisplayName("run, preview, search, documents, chunks, files, purge, re-embed and direct ingestion are the owner's")
    void othersAreRefused() {
        for (Executable call : List.<Executable>of(
                () -> rest.runSource(KB, SOURCE, 1),
                () -> rest.previewSource(KB, SOURCE, 1),
                () -> rest.searchKnowledgeBase(KB, 1, new KnowledgeBaseSearch("x", null, null, null)),
                () -> rest.searchKnowledgeBase(KB, 1, new KnowledgeBaseSearch("x", null, null, SOURCE)),
                () -> rest.readSourceDocuments(KB, SOURCE, 1, null, 0, 50),
                () -> rest.readSourceRuns(KB, SOURCE, 1, 5),
                () -> rest.readSourceFiles(KB, SOURCE, 1),
                () -> rest.purgeSource(KB, SOURCE, 1),
                () -> rest.deleteDocument(KB, 1, "notes.txt"),
                () -> rest.ingestDocument(KB, 1, null, "notes.txt", false, "text"))) {
            assertThrows(ForbiddenException.class, call);
        }
        verifyNoInteractions(documents, sources, inspector);
    }

    @Test
    @DisplayName("an erased knowledge base takes no document and runs no source, and the answer says to create a new one")
    void erasedTakesNothing() {
        when(configs.readRag(eq(KB), anyInt())).thenAnswer(invocation -> PersonalKnowledgeBases.ownedBy(null));

        for (Executable call : List.<Executable>of(
                () -> rest.ingestDocument(KB, 1, null, "notes.txt", false, "text"),
                () -> rest.runSource(KB, SOURCE, 1),
                () -> rest.previewSource(KB, SOURCE, 1))) {
            var refused = assertThrows(ForbiddenException.class, call);
            assertTrue(refused.getMessage().contains("Create a new knowledge base"), refused.getMessage());
        }
        verifyNoInteractions(documents, sources, inspector);
    }

    @Test
    @DisplayName("the status of a direct ingestion, warning included, is the owner's")
    void statusIsTheOwners() throws Exception {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(1);
        when(configs.getCurrentResourceId(KB)).thenReturn(current);

        assertThrows(ForbiddenException.class, () -> rest.getIngestionStatus(KB, "ing-1"));
        verifyNoInteractions(documents);
    }
}
