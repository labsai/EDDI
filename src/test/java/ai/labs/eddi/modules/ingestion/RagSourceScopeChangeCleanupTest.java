/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.PersistenceMapperProducer;
import ai.labs.eddi.configs.rag.IRagStore;
import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseAudience;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.engine.schedule.IScheduleStore;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.connector.SourceConnector;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.ingestion.files.InMemoryIngestedFileStore;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * A Google Drive source narrowed or redirected while a run of its old scope is
 * in flight. The source keeps its id, its type and its vector location, so only
 * the scope tells the two configurations apart — and the run, which lists with
 * the scope it started with, keeps publishing files the new scope never lists.
 * Its cleanup has to take those back.
 */
class RagSourceScopeChangeCleanupTest {

    private static final IJsonSerialization JSON = new JsonSerialization(new PersistenceMapperProducer().persistenceMapper());

    private static final String KB_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String SOURCE_ID = "drive-1";

    private InMemoryIngestionStateStore stateStore;
    private RecordingEmbeddingStore chunks;
    private IRagStore ragStore;
    private RagSourceIngestionService service;
    private EmbeddingStoreFactory storeFactory;

    @BeforeEach
    void setUp() throws Exception {
        // A spy, so a test can make forgetting the content fail.
        stateStore = spy(new InMemoryIngestionStateStore());
        chunks = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(chunks);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(chunks);
        var connector = mock(SourceConnector.class);
        when(connector.type()).thenReturn(IngestionSource.TYPE_GOOGLE_DRIVE);
        var pipeline = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), mock(EmbeddingModelFactory.class),
                storeFactory, new SimpleMeterRegistry());
        ragStore = mock(IRagStore.class);
        service = new RagSourceIngestionService(pipeline, stateStore, mock(IScheduleStore.class), ragStore,
                new InMemoryIngestedFileStore(), JSON);
        when(ragStore.getCurrentResourceId(KB_ID)).thenReturn(resourceId(2));
    }

    private static IngestionSource driveSource(Consumer<IngestionSource.GoogleDriveSource> scope) {
        var drive = new IngestionSource.GoogleDriveSource();
        drive.setConnection("drive-reader");
        drive.setSharedDriveId("0AbCdEfGhIjKlMnOp");
        drive.setFolderIds(List.of("folderHandbooks", "folderPolicies"));
        scope.accept(drive);
        var source = new IngestionSource();
        source.setId(SOURCE_ID);
        source.setName("company drive");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(drive);
        return source;
    }

    private static IngestionSource oldScope() {
        return driveSource(drive -> {
        });
    }

    private static RagConfiguration knowledgeBase(IngestionSource source) {
        var config = new RagConfiguration();
        config.setName("company-docs");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        config.setSources(List.of(source));
        return config;
    }

    private static String key() {
        return IngestionPipeline.stateKey(KB_ID, oldScope());
    }

    private void chunkWrittenBy(String runId, String documentId) {
        Metadata metadata = Metadata.from(IngestionPipeline.METADATA_DOCUMENT_ID, documentId)
                .put(IngestionPipeline.METADATA_SOURCE_KEY, key())
                .put(IngestionPipeline.METADATA_RUN_ID, runId);
        chunks.addAll(List.of(Embedding.from(new float[]{0.1f})), List.of(TextSegment.from("text of " + documentId, metadata)));
    }

    private void ingested(String runId, String documentId, String hash) {
        chunkWrittenBy(runId, documentId);
        stateStore.recordIngested(key(), documentId, hash, null, null, runId);
    }

    private void finished(String runId) {
        stateStore.finishRun(new IngestionRun(runId, key(), IngestionRun.Status.COMPLETED, null, Instant.now(),
                0, 0, 0, 0, 0, 0, 0.0, null));
    }

    /**
     * An earlier run of the old scope, then a run of the old scope that the save
     * outlives: it publishes one file under each folder, the second of which the
     * new scope no longer lists. Returns the second run's id.
     */
    private String oldScopeRunOutlivesTheSave(IngestionSource savedAs) throws Exception {
        String earlier = stateStore.startRun(key()).orElseThrow();
        ingested(earlier, "handbook-2025", "h0");
        finished(earlier);

        String run = stateStore.startRun(key()).orElseThrow();
        when(ragStore.read(KB_ID, 2)).thenReturn(knowledgeBase(savedAs));
        ingested(run, "handbook-2026", "h1");
        ingested(run, "policy-travel", "h2");
        finished(run);
        return run;
    }

    @Test
    @DisplayName("a narrowed Drive scope takes back what the run in flight wrote, and has it embedded again")
    void narrowedScopeWithdrawsTheRunsChunks() throws Exception {
        IngestionSource narrowed = driveSource(drive -> drive.setFolderIds(List.of("folderHandbooks")));
        String run = oldScopeRunOutlivesTheSave(narrowed);

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldScope()), oldScope(), run);

        assertTrue(chunks.segmentsOf("policy-travel").isEmpty(),
                "a file of the folder taken out of the source is no longer retrievable");
        assertTrue(chunks.segmentsOf("handbook-2026").isEmpty(), "everything the run wrote is taken back");
        assertEquals(1, chunks.segmentsOf("handbook-2025").size(), "what earlier runs wrote is left to reconciliation");
        assertTrue(stateStore.lookup(key(), "handbook-2026").orElseThrow().hasChanged("h1"),
                "a file the new scope still lists is not called unchanged over the chunks just removed");
    }

    @Test
    @DisplayName("a run that outlives a move takes its chunks out of the old store of one person's knowledge base only")
    void movedPersonalKnowledgeBase() throws Exception {
        for (boolean personal : new boolean[]{true, false}) {
            setUp();
            RagConfiguration before = knowledgeBase(oldScope());
            RagConfiguration after = knowledgeBase(oldScope());
            for (RagConfiguration config : List.of(before, after)) {
                config.setStoreNamespace("id");
                config.setAudience(personal ? KnowledgeBaseAudience.OWNER : null);
            }
            before.setStoreType("qdrant");
            after.setStoreType("pgvector");
            // The new store is another one: cleaning that instead must not pass.
            when(storeFactory.getOrCreate(anyString(), same(after), any())).thenReturn(new RecordingEmbeddingStore());
            String run = stateStore.startRun(key()).orElseThrow();
            ingested(run, "late", "h1");
            finished(run);
            when(ragStore.read(KB_ID, 2)).thenReturn(after);

            service.cleanUpAfterRun(KB_ID, before, oldScope(), run);

            assertEquals(personal ? 0 : 1, chunks.segmentsOf("late").size());
        }
    }

    @Test
    @DisplayName("when the documents' content cannot be forgotten, the run's chunks are kept rather than removed")
    void failedInvalidationKeepsTheRunsChunks() throws Exception {
        IngestionSource narrowed = driveSource(drive -> drive.setFolderIds(List.of("folderHandbooks")));
        String run = oldScopeRunOutlivesTheSave(narrowed);
        doThrow(new IllegalStateException("state store unavailable")).when(stateStore).invalidateContent(anyString());

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldScope()), oldScope(), run);

        // Removing them under rows that still call handbook-2026 unchanged would leave
        // a file the new scope lists out of the store for good.
        assertEquals(1, chunks.segmentsOf("handbook-2026").size(), "the chunks stay while their rows vouch for them");
        assertEquals(1, chunks.segmentsOf("policy-travel").size());
        assertFalse(stateStore.lookup(key(), "handbook-2026").orElseThrow().hasChanged("h1"));
    }

    @Test
    @DisplayName("a Drive source pointed at another format list is withdrawn the same way")
    void changedFormatsWithdrawTheRunsChunks() throws Exception {
        IngestionSource redirected = driveSource(drive -> drive.setMimeTypes(List.of("pdf")));
        String run = oldScopeRunOutlivesTheSave(redirected);

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldScope()), oldScope(), run);

        assertTrue(chunks.segmentsOf("policy-travel").isEmpty());
        assertTrue(chunks.segmentsOf("handbook-2026").isEmpty());
    }

    @Test
    @DisplayName("a save that keeps the scope — schedule, limits, folder order — leaves the run's work alone")
    void unchangedScopeKeepsTheRunsChunks() throws Exception {
        IngestionSource rescheduled = driveSource(drive -> {
            drive.setFolderIds(List.of("folderPolicies", "folderHandbooks", "folderPolicies"));
            drive.setMimeTypes(List.copyOf(IngestionSource.GoogleDriveSource.FORMATS));
            drive.setMaxFiles(100);
        });
        rescheduled.setCron("0 3 * * *");
        rescheduled.setName("renamed drive");
        String run = oldScopeRunOutlivesTheSave(rescheduled);

        service.cleanUpAfterRun(KB_ID, knowledgeBase(oldScope()), oldScope(), run);

        assertEquals(1, chunks.segmentsOf("policy-travel").size());
        assertEquals(1, chunks.segmentsOf("handbook-2026").size());
        assertFalse(stateStore.lookup(key(), "handbook-2026").orElseThrow().hasChanged("h1"),
                "nothing has to be embedded again");
    }

    @Nested
    @DisplayName("sameScopeAs")
    class SameScope {

        @Test
        @DisplayName("each field that decides what a Drive source lists is scope")
        void driveScopeFields() {
            IngestionSource base = oldScope();
            assertTrue(base.sameScopeAs(oldScope()));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setSharedDriveId("0AzYxWvUtSrQpOnMl"))));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setFolderIds(List.of()))));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setIncludeSubfolders(false))));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setMimeTypes(List.of("pdf", "docx")))));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setExcludeNamePatterns(List.of("*DRAFT*")))));
            assertFalse(base.sameScopeAs(driveSource(drive -> drive.setConnection("other-reader"))));
        }

        @Test
        @DisplayName("excluded name patterns are compared the way the connector matches them, ignoring case")
        void patternCaseIsNotScope() {
            IngestionSource upper = driveSource(drive -> drive.setExcludeNamePatterns(List.of("*DRAFT*")));
            assertTrue(upper.sameScopeAs(driveSource(drive -> drive.setExcludeNamePatterns(List.of("*draft*")))));
            assertFalse(upper.sameScopeAs(driveSource(drive -> drive.setExcludeNamePatterns(List.of("*final*")))));
            // A run of stars matches what one does.
            assertTrue(upper.sameScopeAs(driveSource(drive -> drive.setExcludeNamePatterns(List.of("**draft***")))));
        }

        @Test
        @DisplayName("limits, order and the empty format list standing for all of them are not")
        void notScope() {
            IngestionSource base = oldScope();
            assertTrue(base.sameScopeAs(driveSource(drive -> drive.setMaxFiles(10))));
            assertTrue(base.sameScopeAs(driveSource(drive -> drive.setMaxFileBytes(1024L))));
            assertTrue(base.sameScopeAs(driveSource(drive -> drive.setFolderIds(List.of("folderPolicies", "folderHandbooks")))));
            assertTrue(base.sameScopeAs(driveSource(drive -> drive.setMimeTypes(List.copyOf(IngestionSource.GoogleDriveSource.FORMATS)))));
            assertTrue(driveSource(drive -> drive.setFolderIds(List.of())).sameScopeAs(
                    driveSource(drive -> drive.setFolderIds(List.of("0AbCdEfGhIjKlMnOp")))),
                    "no folders and the drive's own id are the same root");
        }

        private IngestionSource sharePoint(Consumer<IngestionSource.Microsoft365FilesSource> change) {
            var library = new IngestionSource.Microsoft365FilesSource();
            library.setConnection("graph-app");
            library.setSite("contoso.sharepoint.com:/sites/HR");
            change.accept(library);
            var source = new IngestionSource();
            source.setId(SOURCE_ID);
            source.setName("policies");
            source.setType(IngestionSource.TYPE_MICROSOFT_365_FILES);
            source.setMicrosoft365Files(library);
            return source;
        }

        @Test
        @DisplayName("a SharePoint source's connection, site, library and drive id are scope; its limits are not")
        void sharePointScopeFields() {
            IngestionSource base = sharePoint(library -> {
            });
            assertTrue(base.sameScopeAs(sharePoint(library -> {
            })));
            assertFalse(base.sameScopeAs(sharePoint(library -> library.setConnection("other-app"))));
            assertFalse(base.sameScopeAs(sharePoint(library -> library.setSite("contoso.sharepoint.com:/sites/Legal"))));
            assertFalse(base.sameScopeAs(sharePoint(library -> library.setDriveName("Policies"))));
            assertFalse(base.sameScopeAs(sharePoint(library -> {
                library.setSite(null);
                library.setDriveId("b!AbCdEf");
            })));
            IngestionSource byDriveId = sharePoint(library -> {
                library.setSite(null);
                library.setDriveId("b!AbCdEf");
            });
            assertFalse(byDriveId.sameScopeAs(sharePoint(library -> {
                library.setSite(null);
                library.setDriveId("b!ZyXwVu");
            })), "another drive id is another library");
            assertTrue(base.sameScopeAs(sharePoint(library -> library.setSite("Contoso.SharePoint.com:/sites//hr/"))),
                    "the site is read ignoring case and empty path segments, as the connector addresses it");
            assertTrue(base.sameScopeAs(sharePoint(library -> library.setDriveName(" documents "))),
                    "blank means Documents, and the library is looked up ignoring case");
            assertTrue(base.sameScopeAs(sharePoint(library -> library.setMaxFiles(10))));
            assertTrue(base.sameScopeAs(sharePoint(library -> library.setMaxFileBytes(1024L))));
            assertFalse(base.sameScopeAs(oldScope()));
        }

        @Test
        @DisplayName("the per-file size cap is read from the block of the source's own type")
        void maxFileBytesOfTheOwnType() {
            assertEquals(1024L, sharePoint(library -> library.setMaxFileBytes(1024L)).maxFileBytesOrNull());
            assertEquals(2048L, driveSource(drive -> drive.setMaxFileBytes(2048L)).maxFileBytesOrNull());
            IngestionSource switched = sharePoint(library -> library.setMaxFileBytes(1024L));
            switched.setType(IngestionSource.TYPE_UPLOAD);
            assertNull(switched.maxFileBytesOrNull(), "a leftover block is not read");
        }

        @Test
        @DisplayName("another type is another scope; a web source compares by type alone")
        void otherTypes() {
            var web = new IngestionSource();
            web.setId(SOURCE_ID);
            web.setName("site");
            var site = new IngestionSource.WebSource();
            site.setStartUrl("https://example.com/");
            web.setWeb(site);
            var otherSite = new IngestionSource();
            otherSite.setId(SOURCE_ID);
            otherSite.setName("site");
            var elsewhere = new IngestionSource.WebSource();
            elsewhere.setStartUrl("https://example.org/");
            otherSite.setWeb(elsewhere);

            assertFalse(oldScope().sameScopeAs(web));
            assertFalse(oldScope().sameScopeAs(null));
            assertTrue(web.sameScopeAs(otherSite));
        }
    }

    private static IResourceStore.IResourceId resourceId(int version) {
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
}
