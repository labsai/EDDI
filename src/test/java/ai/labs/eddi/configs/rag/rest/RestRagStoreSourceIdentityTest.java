/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.rest;

import ai.labs.eddi.configs.descriptors.IDocumentDescriptorStore;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.configs.schema.IJsonSchemaCreator;
import ai.labs.eddi.engine.security.spaces.ResourceAccessGuard;
import ai.labs.eddi.modules.ingestion.RagSourceIngestionService;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Which stored source a source of an update body is.
 *
 * <p>
 * The documented body of {@code PUT /ragstore/rags/{id}} carries no source id.
 * Every source of such a body used to get a fresh id before the stored version
 * was read, so the stored source counted as removed: the save answered 200 and
 * deleted its vectors, its run history and - for an upload source - its files.
 */
class RestRagStoreSourceIdentityTest {

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String STORED_ID = "0f6f7f0e-3b5c-4f0e-9a52-2f3d1c9b7a10";

    private IRagStore ragStore;
    private RagSourceIngestionService sourceIngestionService;
    private RestRagStore restRagStore;

    @BeforeEach
    void setUp() throws Exception {
        ragStore = mock(IRagStore.class);
        sourceIngestionService = mock(RagSourceIngestionService.class);
        restRagStore = new RestRagStore(ragStore, mock(IDocumentDescriptorStore.class), mock(IJsonSchemaCreator.class),
                mock(ResourceAccessGuard.class), sourceIngestionService, mock(EmbeddingStoreFactory.class));
        when(ragStore.update(eq(KB_ID), anyInt(), any(RagConfiguration.class))).thenReturn(2);
    }

    @Nested
    @DisplayName("updateRag")
    class Update {

        @Test
        @DisplayName("a body without source ids keeps the stored source, so nothing it ingested is removed")
        void bodyWithoutIdsKeepsTheStoredSource() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(upload(STORED_ID, "files")));

            restRagStore.updateRag(KB_ID, 1, knowledgeBase(upload(null, "files")));

            RagConfiguration written = written();
            assertEquals(STORED_ID, written.getSources().get(0).getId(),
                    "the source must be written under the id its files and state are keyed by");
            // What the cleanup is handed decides what is deleted: a stored source the
            // new body does not contain loses its vectors, its state and its files.
            var updated = ArgumentCaptor.forClass(RagConfiguration.class);
            verify(sourceIngestionService).discardRemovedSources(eq(KB_ID), any(RagConfiguration.class), updated.capture(), any(), any());
            assertNotNull(updated.getValue().findSource(STORED_ID),
                    "the stored source must still be found in the new body, or its uploaded files are deleted");
        }

        @Test
        @DisplayName("a body carrying another instance's source id keeps the stored source of that name")
        void bodyWithAForeignIdKeepsTheStoredSource() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(web(STORED_ID, "docs")));

            restRagStore.updateRag(KB_ID, 1, knowledgeBase(web("id-from-the-archive", "docs")));

            assertEquals(STORED_ID, written().getSources().get(0).getId());
        }

        @Test
        @DisplayName("removals are on record before the update that causes them is stored")
        void removalsAreAnnouncedBeforeTheWrite() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(web(STORED_ID, "docs")));

            restRagStore.updateRag(KB_ID, 1, knowledgeBase(web(null, "blog")));

            var order = inOrder(sourceIngestionService, ragStore);
            order.verify(sourceIngestionService).requireRemovalAuthorized(any(), any(), any());
            order.verify(sourceIngestionService).announceRemovals(eq(KB_ID), eq(1), any(), any(), any());
            order.verify(ragStore).update(eq(KB_ID), anyInt(), any(RagConfiguration.class));
            order.verify(sourceIngestionService).discardRemovedSources(eq(KB_ID), any(), any(), any(), any());
        }

        @Test
        @DisplayName("a source stored without an id keeps the name it is keyed by as its id")
        void legacySourceKeepsItsNameKey() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(web(null, "docs")));

            restRagStore.updateRag(KB_ID, 1, knowledgeBase(web(null, "docs")));

            assertEquals("docs", written().getSources().get(0).getId(),
                    "its state is stored under the name; a fresh id would orphan it");
        }

        @Test
        @DisplayName("a source of another name is a new one, and the stored one is removed")
        void anotherNameIsANewSource() throws Exception {
            when(ragStore.read(eq(KB_ID), anyInt())).thenReturn(knowledgeBase(web(STORED_ID, "docs")));

            restRagStore.updateRag(KB_ID, 1, knowledgeBase(web(null, "blog")));

            String id = written().getSources().get(0).getId();
            assertNotNull(id);
            assertNotEquals(STORED_ID, id);
            var updated = ArgumentCaptor.forClass(RagConfiguration.class);
            verify(sourceIngestionService).discardRemovedSources(eq(KB_ID), any(RagConfiguration.class), updated.capture(), any(), any());
            assertNull(updated.getValue().findSource(STORED_ID), "a source the body no longer has is still removed");
        }
    }

    @Nested
    @DisplayName("IngestionSourceIdentity.keep")
    class Keep {

        @Test
        @DisplayName("a source that carries its stored id is left alone, also when it was renamed")
        void renamedSourceKeepsItsId() {
            var updated = knowledgeBase(web(STORED_ID, "renamed"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web(STORED_ID, "docs")), updated);

            assertTrue(kept.isEmpty());
            assertEquals(STORED_ID, updated.getSources().get(0).getId());
        }

        @Test
        @DisplayName("a source of the same name but another type is not the stored one")
        void anotherTypeIsNotTheStoredSource() {
            var updated = knowledgeBase(web("new-id", "files"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(upload(STORED_ID, "files")), updated);

            assertTrue(kept.isEmpty(), "a file source that became a crawl does not own the files' vectors");
            assertEquals("new-id", updated.getSources().get(0).getId());
        }

        @Test
        @DisplayName("a website switched to a sitemap source keeps its stored id: the two are one family")
        void sitemapKeepsTheWebsiteId() {
            var sitemap = web("new-id", "docs");
            sitemap.setType(IngestionSource.TYPE_SITEMAP);
            var updated = knowledgeBase(sitemap);

            IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web(STORED_ID, "docs")), updated);

            assertEquals(STORED_ID, updated.getSources().get(0).getId());
        }

        @Test
        @DisplayName("same-named sources keep their own ids by type, whatever order the body lists them in")
        void sameNamedSourcesKeepTheirIdsByType() {
            var storedSitemap = web("S", "docs");
            storedSitemap.setType(IngestionSource.TYPE_SITEMAP);
            var sitemap = web(null, "docs");
            sitemap.setType(IngestionSource.TYPE_SITEMAP);
            var updated = knowledgeBase(sitemap, web(null, "docs"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web("W", "docs"), storedSitemap), updated);

            assertEquals(List.of("S", "W"), ids(updated), "the family fallback would have swapped them");
            assertEquals(List.of(sitemap, updated.getSources().get(1)), kept, "in the order of the body");
        }

        @Test
        @DisplayName("a stored source another source of the body names by id is not taken twice")
        void claimedSourceIsNotTakenAgain() {
            var updated = knowledgeBase(web(STORED_ID, "docs"), web("new-id", "docs"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web(STORED_ID, "docs")), updated);

            assertTrue(kept.isEmpty());
            assertEquals(List.of(STORED_ID, "new-id"), ids(updated));
        }

        @Test
        @DisplayName("stored sources that share a name are matched in order, each once")
        void sameNamedSourcesAreMatchedInOrder() {
            var updated = knowledgeBase(web("x", "docs"), web("y", "docs"), web("z", "docs"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web("first", "docs"), web("second", "docs")), updated);

            assertEquals(2, kept.size());
            assertEquals(List.of("first", "second", "z"), ids(updated));
        }

        @Test
        @DisplayName("same-named sources of different types keep their own ids when the save lists them in another order")
        void exactTypeBeatsListOrder() {
            var storedWebsite = web("W", "docs");
            var storedSitemap = web("S", "docs");
            storedSitemap.setType(IngestionSource.TYPE_SITEMAP);
            var sitemap = web("n1", "docs");
            sitemap.setType(IngestionSource.TYPE_SITEMAP);
            var updated = knowledgeBase(sitemap, web("n2", "docs"));

            var kept = IngestionSourceIdentity.keep(KB_ID, knowledgeBase(storedWebsite, storedSitemap), updated);

            assertEquals(2, kept.size());
            assertEquals(List.of("S", "W"), ids(updated));
        }

        @Test
        @DisplayName("nothing changes without a previous version or without sources")
        void nothingToMatchAgainst() {
            var updated = knowledgeBase(web("new-id", "docs"));

            assertTrue(IngestionSourceIdentity.keep(KB_ID, null, updated).isEmpty());
            assertTrue(IngestionSourceIdentity.keep(KB_ID, knowledgeBase(), updated).isEmpty());
            assertTrue(IngestionSourceIdentity.keep(KB_ID, knowledgeBase(web(STORED_ID, "docs")), null).isEmpty());
            assertEquals("new-id", updated.getSources().get(0).getId());
        }
    }

    private RagConfiguration written() throws Exception {
        var written = ArgumentCaptor.forClass(RagConfiguration.class);
        verify(ragStore).update(eq(KB_ID), anyInt(), written.capture());
        return written.getValue();
    }

    private static List<String> ids(RagConfiguration configuration) {
        return configuration.getSources().stream().map(IngestionSource::getId).toList();
    }

    private static RagConfiguration knowledgeBase(IngestionSource... sources) {
        var configuration = new RagConfiguration();
        configuration.setName("kb");
        configuration.setStoreType("in-memory");
        configuration.setEmbeddingProvider("ollama");
        configuration.setSources(new ArrayList<>(List.of(sources)));
        return configuration;
    }

    private static IngestionSource upload(String id, String name) {
        var source = new IngestionSource();
        source.setId(id);
        source.setName(name);
        source.setType(IngestionSource.TYPE_UPLOAD);
        return source;
    }

    private static IngestionSource web(String id, String name) {
        var source = new IngestionSource();
        source.setId(id);
        source.setName(name);
        source.setType(IngestionSource.TYPE_WEB);
        var web = new IngestionSource.WebSource();
        web.setStartUrl("https://example.com/" + name);
        source.setWeb(web);
        return source;
    }
}
