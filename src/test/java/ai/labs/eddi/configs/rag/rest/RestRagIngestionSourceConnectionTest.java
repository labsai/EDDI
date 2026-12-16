/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.connections.IConnectionStore;
import ai.labs.eddi.configs.rag.IRestRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.connections.model.ConnectionReference;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.engine.security.spaces.SpaceReferenceGuard;
import ai.labs.eddi.modules.ingestion.KnowledgeBaseInspector;
import ai.labs.eddi.modules.ingestion.KnowledgeBaseReembedService;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.ingestion.SourceConnectionAccess;
import ai.labs.eddi.modules.ingestion.files.IngestedFileService;
import ai.labs.eddi.modules.rag.RagIngestionService;
import io.quarkus.security.ForbiddenException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Running or previewing a Google Drive source reads with its connection's
 * account on behalf of whoever asked, so the caller needs USE on that
 * connection — for the version asked for, which need not be the one last saved.
 */
class RestRagIngestionSourceConnectionTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String SOURCE_ID = "src-drive";
    private static final String ALLOWED = "drive-team-sa";
    private static final String FORBIDDEN = "drive-finance-sa";
    private static final String FORBIDDEN_ID = "c0ffee000000000000000002";

    private IRestRagStore restRagStore;
    private RagSourceIngestionService sourceIngestionService;
    private KnowledgeBaseReembedService reembedService;
    private RestRagIngestion rest;

    @BeforeEach
    void setUp() throws Exception {
        restRagStore = mock(IRestRagStore.class);
        sourceIngestionService = mock(RagSourceIngestionService.class);
        ResourceAccessGuard accessGuard = mock(ResourceAccessGuard.class);
        rest = new RestRagIngestion(restRagStore, mock(RagIngestionService.class), sourceIngestionService,
                mock(IngestedFileService.class), mock(KnowledgeBaseInspector.class), accessGuard,
                mock(SpaceReferenceGuard.class));
        IConnectionStore connectionStore = mock(IConnectionStore.class);
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, ALLOWED)).thenReturn("c0ffee000000000000000001");
        when(connectionStore.idOfName(ConnectionReference.DEFAULT_TENANT, FORBIDDEN)).thenReturn(FORBIDDEN_ID);
        doThrow(new ForbiddenException("Access denied")).when(accessGuard).requireUseAccess(FORBIDDEN_ID, "connection");
        rest.sourceConnectionAccess = new SourceConnectionAccess(connectionStore, accessGuard);
        reembedService = mock(KnowledgeBaseReembedService.class);
        rest.reembedService = reembedService;
        when(reembedService.reembed(anyString(), any())).thenReturn(
                new KnowledgeBaseReembedService.Result(null, List.of(), List.of()));

        // Version 1 is the one saved last, on a connection the caller may use;
        // version 2 names another.
        when(restRagStore.readRag(KB_ID, 1)).thenReturn(knowledgeBase(ALLOWED));
        when(restRagStore.readRag(KB_ID, 2)).thenReturn(knowledgeBase(FORBIDDEN));
        when(sourceIngestionService.runAsync(anyString(), any(), any())).thenReturn(Optional.of("run-key"));
    }

    private static RagConfiguration knowledgeBase(String connection) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection(connection);
        drive.setSharedDriveId("0AdriveAAA");
        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        var config = new RagConfiguration();
        config.setName("kb");
        config.setSources(List.of(source));
        return config;
    }

    @Test
    @DisplayName("a run on a connection the caller may use starts")
    void runOnUsableConnection() {
        Response response = rest.runSource(KB_ID, SOURCE_ID, 1);

        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus());
    }

    @Test
    @DisplayName("a run of a version naming a connection the caller may not use is a 403 and never starts")
    void runOnForbiddenConnectionIsRefused() {
        assertThrows(ForbiddenException.class, () -> rest.runSource(KB_ID, SOURCE_ID, 2));

        verify(sourceIngestionService, never()).runAsync(anyString(), any(), any());
    }

    @Test
    @DisplayName("retrying failed documents on a connection the caller may not use is a 403 and requeues nothing")
    void retryOnForbiddenConnectionIsRefused() {
        assertThrows(ForbiddenException.class, () -> rest.retryFailedDocuments(KB_ID, SOURCE_ID, 2));

        verify(sourceIngestionService, never()).retryFailed(anyString(), any());
    }

    @Test
    @DisplayName("retrying under an old, usable version while the current one names a forbidden connection is a 403")
    void retryChecksTheCurrentVersionToo() throws Exception {
        var current = mock(IResourceStore.IResourceId.class);
        when(current.getVersion()).thenReturn(2);
        when(restRagStore.getCurrentResourceId(KB_ID)).thenReturn(current);

        assertThrows(ForbiddenException.class, () -> rest.retryFailedDocuments(KB_ID, SOURCE_ID, 1));

        verify(sourceIngestionService, never()).retryFailed(anyString(), any());
    }

    @Test
    @DisplayName("a re-embed of a knowledge base whose source names a connection the caller may not use is a 403, "
            + "and nothing is removed")
    void reembedOnForbiddenConnectionIsRefused() {
        assertThrows(ForbiddenException.class, () -> rest.reembed(KB_ID, 2));

        verify(reembedService, never()).reembed(anyString(), any());
    }

    @Test
    @DisplayName("a re-embed on a connection the caller may use goes ahead")
    void reembedOnUsableConnection() {
        Response response = rest.reembed(KB_ID, 1);

        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus());
        verify(reembedService).reembed(anyString(), any());
    }

    @Test
    @DisplayName("a re-embed is not blocked by a disabled source on a connection the caller may not use")
    void reembedIgnoresDisabledSourceOnForbiddenConnection() throws Exception {
        RagConfiguration config = knowledgeBase(FORBIDDEN);
        config.getSources().get(0).setEnabled(false);
        when(restRagStore.readRag(KB_ID, 3)).thenReturn(config);

        Response response = rest.reembed(KB_ID, 3);

        assertEquals(Response.Status.ACCEPTED.getStatusCode(), response.getStatus());
        verify(reembedService).reembed(anyString(), any());
    }

    @Test
    @DisplayName("a preview on a connection the caller may not use is a 403 and lists nothing")
    void previewOnForbiddenConnectionIsRefused() {
        assertThrows(ForbiddenException.class, () -> rest.previewSource(KB_ID, SOURCE_ID, 2));

        verify(sourceIngestionService, never()).preview(anyString(), any(), any());
    }
}
