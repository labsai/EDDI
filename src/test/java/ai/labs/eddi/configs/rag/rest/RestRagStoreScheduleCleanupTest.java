/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.descriptors.model.AccessLevel;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import jakarta.ws.rs.BadRequestException;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.WebApplicationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * What deleting a knowledge base does to its sources' schedules.
 *
 * <p>
 * Schedules belong to the knowledge base, not to one version of it, so they go
 * only when no current version is left — removing them for any delete stopped a
 * still-deployed knowledge base from crawling. And the check must cost one
 * lookup: an earlier version probed every version number up to the one in the
 * request, so {@code ?version=2000000000} asked the server for two billion
 * reads.
 */
class RestRagStoreScheduleCleanupTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";

    private IRagStore ragStore;
    private RagSourceIngestionService sourceIngestionService;
    private RestRagStore restRagStore;
    private ResourceAccessGuard accessGuard;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        sourceIngestionService = mock(RagSourceIngestionService.class);
        accessGuard = mock(ResourceAccessGuard.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                accessGuard, sourceIngestionService, mock(EmbeddingStoreFactory.class));

        when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBaseWithScheduledSource());
    }

    private static RagConfiguration knowledgeBaseWithScheduledSource() {
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/");
        var source = new IngestionSource();
        source.setId("src-1");
        source.setName("docs");
        source.setWeb(web);
        source.setCron("0 2 * * *");

        var config = new RagConfiguration();
        config.setName("product-docs");
        config.setSources(List.of(source));
        return config;
    }

    private static IResourceStore.IResourceId currentVersion(int version) {
        return new IResourceStore.IResourceId() {
            @Override
            public String getId() {
                return KB_ID;
            }

            @Override
            public Integer getVersion() {
                return version;
            }
        };
    }

    @Test
    @DisplayName("deleting the last current version removes the schedules")
    void removesSchedulesWhenNothingIsLeft() throws Exception {
        when(ragStore.getCurrentResourceId(KB_ID)).thenThrow(new IResourceStore.ResourceNotFoundException("gone"));

        restRagStore.deleteRag(KB_ID, 1, false);

        verify(sourceIngestionService).removeSchedules(eq(KB_ID), any(RagConfiguration.class), any());
    }

    @Test
    @DisplayName("deleting an older version leaves the live version's schedules alone")
    void keepsSchedulesWhileACurrentVersionRemains() throws Exception {
        // Both halves matter, and they answer differently: a soft delete of an older
        // version is allowed, and it is the hasCurrentVersion check that stops it
        // taking the deployed version's schedules with it. A permanent delete of a
        // version that is not current is refused by the store before that check is
        // ever reached.
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion(3));

        restRagStore.deleteRag(KB_ID, 1, false);
        verify(sourceIngestionService, never()).removeSchedules(any(), any(), any());

        assertThrows(WebApplicationException.class, () -> restRagStore.deleteRag(KB_ID, 1, true));
        verify(sourceIngestionService, never()).removeSchedules(any(), any(), any());
    }

    @Test
    @DisplayName("a huge version number costs a bounded number of reads, not one per version")
    void hugeVersionDoesNotLoopOverVersions() throws Exception {
        // The previous check looped `for candidate <= version + 1`, reading each
        // version. With a request-supplied version that is a denial of service, and
        // CodeQL flagged the arithmetic. It must now be a constant number of reads.
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion(3));

        restRagStore.deleteRag(KB_ID, Integer.MAX_VALUE - 1, false);

        verify(ragStore, atMost(2)).read(eq(KB_ID), anyInt());
    }

    @Test
    @DisplayName("the configuration eddi.documents.index.default-rag names cannot be deleted: no node would start again")
    void theDefaultDocumentIndexIsNotDeleted() throws Exception {
        restRagStore.defaultIndexRag = () -> Optional.of(KB_ID);
        assertThrows(BadRequestException.class, () -> restRagStore.deleteRag(KB_ID, 1, false));
        verify(ragStore, never()).delete(eq(KB_ID), anyInt());

        // Pinned to version 2: another version may go.
        restRagStore.defaultIndexRag = () -> Optional.of("eddi://ai.labs.rag/ragstore/rags/" + KB_ID + "?version=2");
        assertThrows(BadRequestException.class, () -> restRagStore.deleteRag(KB_ID, 2, false));
        assertThrows(BadRequestException.class, () -> restRagStore.deleteRag(KB_ID, 1, true), "a permanent delete takes every version");
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion(2));
        assertDoesNotThrow(() -> restRagStore.deleteRag(KB_ID, 1, false), "another version may go");
    }

    @Test
    @DisplayName("version 0 names the current version: when that is the pinned default it is refused like the version itself")
    void theDefaultIndexIsNotDeletedThroughTheCurrentVersionAlias() throws Exception {
        restRagStore.defaultIndexRag = () -> Optional.of("eddi://ai.labs.rag/ragstore/rags/" + KB_ID + "?version=2");
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(currentVersion(2));

        assertThrows(BadRequestException.class, () -> restRagStore.deleteRag(KB_ID, 0, false), "0 is version 2 here");
        assertThrows(BadRequestException.class, () -> restRagStore.deleteRag(KB_ID, 2, false));
        verify(ragStore, never()).delete(eq(KB_ID), anyInt());
        assertDoesNotThrow(() -> restRagStore.deleteRag(KB_ID, 1, false), "another version may go");
        verify(ragStore).delete(KB_ID, 1);
    }

    @Test
    @DisplayName("a caller who may not delete the configuration is refused for that, and is not told it is the default index")
    void theDefaultIndexRefusalComesAfterTheAccessCheck() throws Exception {
        restRagStore.defaultIndexRag = () -> Optional.of(KB_ID);
        when(accessGuard.requireAccess(eq(KB_ID), eq(AccessLevel.OWN), any())).thenThrow(new ForbiddenException("no access"));

        assertThrows(ForbiddenException.class, () -> restRagStore.deleteRag(KB_ID, 1, false));
        verify(ragStore, never()).delete(eq(KB_ID), anyInt());
    }
}
