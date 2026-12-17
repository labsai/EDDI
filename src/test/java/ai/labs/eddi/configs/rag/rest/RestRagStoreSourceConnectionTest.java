/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.BadRequestException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Saving a Google Drive source names a service connection whose account the
 * source then reads with, on its schedule. EDIT on the knowledge base does not
 * make that the editor's to use: the save needs USE on the connection.
 */
class RestRagStoreSourceConnectionTest {

    private static final String RAG_ID = "aabbccddee1122334455";
    private static final String ALLOWED = "drive-team-sa";
    private static final String FORBIDDEN = "drive-finance-sa";
    private static final String FORBIDDEN_ID = "c0ffee000000000000000002";

    private IRagStore ragStore;
    private RestRagStore restRagStore;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                accessGuard, mock(RagSourceIngestionService.class), mock(EmbeddingStoreFactory.class));
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, ALLOWED)).thenReturn("c0ffee000000000000000001");
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, FORBIDDEN)).thenReturn(FORBIDDEN_ID);
        doThrow(new ForbiddenException("Access denied")).when(accessGuard).requireUseAccess(FORBIDDEN_ID, "connection");
        restRagStore.useSourceConnectionAccess(new SourceConnectionAccess(connectionStore, accessGuard));

        when(ragStore.create(any())).thenReturn(resourceId(RAG_ID, 1));
        when(ragStore.update(anyString(), anyInt(), any())).thenReturn(2);
    }

    private static RagConfiguration knowledgeBase(String connection) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection(connection);
        drive.setSharedDriveId("0AdriveAAA");
        var source = new IngestionSource();
        source.setId("src-drive");
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        var config = new RagConfiguration();
        config.setName("kb");
        config.setSources(List.of(source));
        return config;
    }

    @Test
    @DisplayName("creating a Drive source on a connection the caller may not use is refused, and nothing is stored")
    void createWithForbiddenConnectionIsRefused() throws Exception {
        var thrown = assertThrows(BadRequestException.class, () -> restRagStore.createRag(knowledgeBase(FORBIDDEN)));

        assertTrue(thrown.getMessage().contains(FORBIDDEN), thrown.getMessage());
        verify(ragStore, never()).create(any());
    }

    @Test
    @DisplayName("updating to a connection the caller may not use is refused, and nothing is stored")
    void updateWithForbiddenConnectionIsRefused() throws Exception {
        assertThrows(BadRequestException.class, () -> restRagStore.updateRag(RAG_ID, 1, knowledgeBase(FORBIDDEN)));

        verify(ragStore, never()).update(anyString(), anyInt(), any());
    }

    @Test
    @DisplayName("a connection the caller may use is saved")
    void createWithUsableConnection() throws Exception {
        restRagStore.createRag(knowledgeBase(ALLOWED));

        verify(ragStore).create(any());
    }

    @Test
    @DisplayName("duplicating a knowledge base whose source names a connection the caller may not use is refused")
    void duplicateWithForbiddenConnectionIsRefused() throws Exception {
        when(ragStore.read(RAG_ID, 1)).thenReturn(knowledgeBase(FORBIDDEN));

        assertThrows(BadRequestException.class, () -> restRagStore.duplicateRag(RAG_ID, 1));

        verify(ragStore, never()).create(any());
    }

    @Test
    @DisplayName("duplicating a knowledge base on a connection the caller may use is allowed")
    void duplicateWithUsableConnection() throws Exception {
        when(ragStore.read(RAG_ID, 1)).thenReturn(knowledgeBase(ALLOWED));

        restRagStore.duplicateRag(RAG_ID, 1);

        verify(ragStore).create(any());
    }

    private static IResourceStore.IResourceId resourceId(String id, Integer version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return id;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }
}
