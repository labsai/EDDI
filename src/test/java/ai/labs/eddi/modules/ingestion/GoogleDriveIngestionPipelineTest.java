/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.drive.FakeDrive;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
import ai.labs.eddi.modules.ingestion.extract.DocumentTextExtractor;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PlainTextExtractor;
import ai.labs.eddi.modules.llm.impl.EmbeddingModelFactory;
import ai.labs.eddi.modules.llm.impl.EmbeddingStoreFactory;
import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.request.EmbeddingInputType;
import dev.langchain4j.model.output.Response;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The Drive connector through the real pipeline and state store: what a second
 * run costs, what a version bump costs, and what an outage does to the
 * knowledge base. The connector's own tests feed it stored versions by hand;
 * these read them back from where the pipeline wrote them.
 */
class GoogleDriveIngestionPipelineTest {

    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String DRIVE = "0AdriveAAA";

    private FakeDrive drive;
    private MarkFailingStateStore stateStore;
    private EmbeddingModel model;
    private RecordingEmbeddingStore embeddingStore;
    private IngestionPipeline pipeline;
    private IngestionSource source;

    @BeforeEach
    void setUp() {
        drive = new FakeDrive(DRIVE);
        stateStore = new MarkFailingStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        EmbeddingStoreFactory storeFactory = mock(EmbeddingStoreFactory.class);
        EmbeddingModelFactory modelFactory = mock(EmbeddingModelFactory.class);
        model = mock(EmbeddingModel.class);
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(Collections.nCopies(segments.size(), Embedding.from(new float[]{0.1f})));
        });

        var connector = new GoogleDriveSourceConnector(drive,
                new DocumentExtractors(List.of(new PlainTextExtractor())));
        pipeline = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor(), new StubPdfExtractor())), modelFactory,
                storeFactory,
                new SimpleMeterRegistry());
        pipeline.sourceCredentials = (name, url) -> new ResolvedCredential("Authorization", "Bearer fixture-token");

        var config = new GoogleDriveSource();
        config.setConnection("google-drive-sa");
        config.setSharedDriveId(DRIVE);
        // What these runs test is the full listing on every run; the change feed
        // between listings has its own suite (GoogleDriveChangeFeedPipelineTest).
        config.setChangeFeed(false);
        source = new IngestionSource();
        source.setId("src-drive");
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(config);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        source.setSettings(settings);

        drive.file("f1", "notes.txt", "text/plain", DRIVE, "Travel is booked through the portal.")
                .nativeFile("d1", "Leave policy", FakeDrive.DOC, DRIVE, 4,
                        Map.of("text/markdown", utf8("# Leave\n\nTwenty-five days a year.")));
    }

    /**
     * Reads any PDF as one fixed line: these tests are about which files are read,
     * not how.
     */
    private static final class StubPdfExtractor implements DocumentTextExtractor {
        @Override
        public boolean supports(String mimeType) {
            return "application/pdf".equals(mimeType);
        }

        @Override
        public String extract(byte[] content, ExtractionLimits limits) {
            return "A scanned page.";
        }
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private IngestionReport run(Mode mode) {
        return pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, mode);
    }

    @Test
    @DisplayName("a second run over an unchanged drive downloads and exports nothing")
    void unchangedDriveCostsOnlyTheListing() {
        IngestionReport first = run(Mode.INGEST);
        assertEquals(2, first.documentsIngested(), String.valueOf(first));
        int exports = drive.countRequests("/export");
        int downloads = drive.countRequests("alt=media");

        IngestionReport second = run(Mode.INGEST);

        assertEquals(0, second.documentsIngested());
        assertEquals(2, second.documentsUnchanged());
        assertEquals(exports, drive.countRequests("/export"));
        assertEquals(downloads, drive.countRequests("alt=media"));
    }

    @Test
    @DisplayName("a native version bump with the same content exports once, embeds nothing, then rests")
    void versionBumpWithoutContentChange() {
        run(Mode.INGEST);
        int segments = embeddingStore.segments().size();
        drive.nativeFile("d1", "Leave policy (renamed)", FakeDrive.DOC, DRIVE, 5,
                Map.of("text/markdown", utf8("# Leave\n\nTwenty-five days a year.")));
        int exports = drive.countRequests("/export");

        int embeddings = embedCalls();

        IngestionReport bumped = run(Mode.INGEST);
        assertEquals(exports + 1, drive.countRequests("/export"));
        assertEquals(0, bumped.documentsIngested());
        assertEquals(segments, embeddingStore.segments().size());
        assertEquals(embeddings, embedCalls(), "the embedding model was not called");

        assertEquals("Leave policy (renamed)", titleOf("d1"), "the rename reached the citation");

        IngestionReport after = run(Mode.INGEST);
        assertEquals(exports + 1, drive.countRequests("/export"), "the new version was recorded");
        assertEquals(2, after.documentsUnchanged());
    }

    @Test
    @DisplayName("a stored file renamed without a byte change gets its new title, and is neither downloaded nor embedded")
    void renamedStoredFileGetsItsNewTitle() {
        run(Mode.INGEST);
        int segments = embeddingStore.segments().size();
        int downloads = drive.countRequests("alt=media");
        drive.file("f1", "travel-policy.txt", "text/plain", DRIVE, "Travel is booked through the portal.");
        int embeddings = embedCalls();

        IngestionReport renamed = run(Mode.INGEST);

        assertEquals(0, renamed.documentsIngested());
        assertEquals(downloads, drive.countRequests("alt=media"), "the checksum still says unchanged");
        assertEquals(segments, embeddingStore.segments().size());
        assertEquals(embeddings, embedCalls(), "the embedding model was not called");
        assertEquals("travel-policy.txt", titleOf("f1"));
    }

    private int embedCalls() {
        return (int) Mockito.mockingDetails(model).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("embedAll")).count();
    }

    @Test
    @DisplayName("a citation state write that fails does not stop the rest of the run's documents")
    void citationStateWriteFailureDoesNotStopDiscovery() {
        drive.file("f0", "first.txt", "text/plain", DRIVE, "The first document.");
        drive.file("f2", "last.txt", "text/plain", DRIVE, "The last document.");
        run(Mode.INGEST);
        drive.file("f0", "first-renamed.txt", "text/plain", DRIVE, "The first document.");
        drive.file("f2", "last-renamed.txt", "text/plain", DRIVE, "The last document.");
        stateStore.failCitations = true;

        run(Mode.INGEST);

        assertEquals("first-renamed.txt", titleOf("f0"));
        assertEquals("last-renamed.txt", titleOf("f2"), "the failed write did not end discovery");
    }

    @Test
    @DisplayName("a rename whose citation is written to the chunks but not to the state is not believed when renamed back")
    void citationStateWriteFailureIsRecoveredOnARenameBack() {
        run(Mode.INGEST);
        drive.file("f1", "travel-policy.txt", "text/plain", DRIVE, "Travel is booked through the portal.");
        stateStore.failCitations = true;

        run(Mode.INGEST);
        assertEquals("travel-policy.txt", titleOf("f1"), "the chunks were rewritten");
        stateStore.failCitations = false;
        drive.file("f1", "notes.txt", "text/plain", DRIVE, "Travel is booked through the portal.");

        run(Mode.INGEST);

        assertEquals("notes.txt", titleOf("f1"), "the state still vouched for the old title, so the chunks kept the new one");
    }

    @Test
    @DisplayName("a file indexed because its bytes were a format the source read is read again when that format is dropped")
    void droppingAFormatRechecksFilesWithAnUnchangedChecksum() {
        byte[] pdf = "%PDF-1.4\n%\u0000\u0001binary\n".getBytes(StandardCharsets.ISO_8859_1);
        drive.file("p1", "scan.txt", "text/plain", DRIVE, pdf);
        source.getGoogleDrive().setMimeTypes(List.of("text", "pdf", "google-docs"));
        run(Mode.INGEST);
        assertFalse(embeddingStore.segmentsOf("p1").isEmpty(), "indexed as a PDF");
        int downloads = drive.countRequests("alt=media");

        source.getGoogleDrive().setMimeTypes(List.of("text", "google-docs"));
        run(Mode.INGEST);

        assertEquals(downloads + 2, drive.countRequests("alt=media"),
                "both stored files are read once under the new filter, though their checksums did not change");
        assertTrue(embeddingStore.segmentsOf("p1").isEmpty(), "the PDF is no longer indexed");

        run(Mode.INGEST);
        assertEquals(downloads + 2 + 1, drive.countRequests("alt=media"),
                "then only the skipped file, which records no version, is read again");
    }

    @Test
    @DisplayName("a stored file edited between listing and download, then edited back, is read again next run")
    void editDuringTheRunIsNotRecordedUnderTheListedChecksum() {
        drive.editOnNextDownload("f1", "Travel is booked by email.");
        run(Mode.INGEST);
        assertTrue(textOf("f1").contains("by email"), "the run indexed what it downloaded");
        // Back to the bytes the first listing reported: that checksum must not read
        // as "unchanged", since those bytes were never indexed.
        drive.file("f1", "notes.txt", "text/plain", DRIVE, "Travel is booked through the portal.");
        int downloads = drive.countRequests("alt=media");

        IngestionReport reverted = run(Mode.INGEST);

        assertEquals(downloads + 1, drive.countRequests("alt=media"), "downloaded again");
        assertEquals(1, reverted.documentsIngested());
        assertTrue(textOf("f1").contains("through the portal"), textOf("f1"));
    }

    private String textOf(String documentId) {
        List<TextSegment> segments = embeddingStore.segmentsOf(documentId);
        assertEquals(1, segments.size());
        return segments.getFirst().text().trim();
    }

    @Test
    @DisplayName("a Google Doc rename whose citation update fails is exported and embedded again once its retry is due")
    void failedCitationUpdateIsRetried() {
        run(Mode.INGEST);
        drive.nativeFile("d1", "Leave policy (renamed)", FakeDrive.DOC, DRIVE, 5,
                Map.of("text/markdown", utf8("# Leave\n\nTwenty-five days a year.")));
        embeddingStore.failNextMetadataUpdate();

        run(Mode.INGEST);
        assertEquals("Leave policy", titleOf("d1"), "the update failed");
        int exports = drive.countRequests("/export");
        // The drain left the queued row to the work table's retry, a minute later.
        pipeline.clock = () -> Instant.now().plus(Duration.ofMinutes(2));

        IngestionReport retried = run(Mode.INGEST);

        assertEquals(exports + 1, drive.countRequests("/export"), "the new version was not recorded as seen");
        assertEquals(1, retried.documentsIngested(), "a failed update says nothing about the chunks: embedded again");
        assertEquals("Leave policy (renamed)", titleOf("d1"));
    }

    @Test
    @DisplayName("a rename whose citation update fails in the drain leaves its queued row to be retried, not settled")
    void failedCitationUpdateInTheDrainKeepsTheWork() {
        run(Mode.INGEST);
        drive.nativeFile("d1", "Leave policy (renamed)", FakeDrive.DOC, DRIVE, 5,
                Map.of("text/markdown", utf8("# Leave\n\nTwenty-five days a year.")));
        embeddingStore.failNextMetadataUpdate();

        run(Mode.INGEST);

        var counts = stateStore.workCounts(IngestionPipeline.stateKey(KB_RESOURCE_ID, source), Instant.now());
        assertEquals(1, counts.outstanding(), "a change feed reports the rename once: the row is all that is left of it");
    }

    @Test
    @DisplayName("a citation update applied but answered with an error is not believed undone when the title returns")
    void citationUpdateWithLostAcknowledgementIsNotTrusted() {
        run(Mode.INGEST);
        drive.file("f1", "travel-policy.txt", "text/plain", DRIVE, "Travel is booked through the portal.");
        embeddingStore.failAfterNextMetadataUpdate();

        run(Mode.INGEST);
        assertEquals("travel-policy.txt", titleOf("f1"), "the update was applied before the store failed");
        drive.file("f1", "notes.txt", "text/plain", DRIVE, "Travel is booked through the portal.");

        run(Mode.INGEST);

        assertEquals("notes.txt", titleOf("f1"), "the state vouched for the old title, so the chunks kept the new one");
    }

    @Test
    @DisplayName("a content invalidation that lands during a citation update survives it")
    void invalidationDuringACitationUpdateSurvives() {
        run(Mode.INGEST);
        drive.file("f1", "travel-policy.txt", "text/plain", DRIVE, "Travel is booked through the portal.");
        String sourceKey = IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
        embeddingStore.beforeNextMetadataUpdate(() -> stateStore.invalidateContent(sourceKey));

        run(Mode.INGEST);

        assertNull(stateStore.lookup(sourceKey, "f1").orElseThrow().contentHash(),
                "the run put back the hash a cleanup had cleared");
        int downloads = drive.countRequests("alt=media");
        IngestionReport next = run(Mode.INGEST);
        assertEquals(downloads + 1, drive.countRequests("alt=media"), "the cleared document is read again");
        assertEquals(1, next.documentsIngested(), "f1, whose hash the run had put back, is embedded again");
    }

    private String titleOf(String documentId) {
        return embeddingStore.segmentsOf(documentId).getFirst().metadata().getString(IngestionPipeline.METADATA_TITLE);
    }

    @Test
    @DisplayName("a changed file Drive answers 404 for keeps its chunks until a complete listing omits it")
    void fileAnswering404IsKeptUntilTheListingOmitsIt() {
        run(Mode.INGEST);
        int chunks = embeddingStore.segmentsOf("f1").size();
        assertTrue(chunks > 0);
        drive.file("f1", "notes.txt", "text/plain", DRIVE, "Travel is booked by email.")
                .script("files/f1?alt=media", FakeDrive.error(404, "notFound", "File not found: f1"));

        IngestionReport denied = run(Mode.INGEST);

        assertEquals(0, denied.documentsTombstoned(), String.valueOf(denied));
        assertEquals(chunks, embeddingStore.segmentsOf("f1").size(), "still listed, so still indexed");

        drive.trash("f1");
        IngestionReport gone = run(Mode.INGEST);

        assertEquals(1, gone.documentsTombstoned(), String.valueOf(gone));
        assertTrue(embeddingStore.segmentsOf("f1").isEmpty());
    }

    @Test
    @DisplayName("a service account removed from the drive fails the run and deletes nothing")
    void lostAccessDeletesNothing() {
        run(Mode.INGEST);
        int segments = embeddingStore.segments().size();
        drive.driveVisible = false;

        IngestionReport first = run(Mode.INGEST);
        IngestionReport second = run(Mode.INGEST);

        assertEquals(IngestionReport.Outcome.FAILED, first.outcome());
        assertEquals(IngestionReport.Outcome.FAILED, second.outcome());
        assertEquals(0, first.documentsTombstoned() + second.documentsTombstoned());
        assertEquals(segments, embeddingStore.segments().size());
        assertTrue(second.message().contains("not a member"), second.message());
    }

    @Test
    @DisplayName("a listed file that failed to embed, and whose seen-mark could not be written, is not reconciled away")
    void lostSeenMarkSuppressesReconciliation() {
        run(Mode.INGEST);
        int leaveChunks = embeddingStore.segmentsOf("d1").size();
        assertTrue(leaveChunks > 0);
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, DRIVE, 5,
                Map.of("text/markdown", utf8("# Leave\n\nThirty days a year.")));
        doThrow(new IllegalStateException("embedding provider is down")).when(model).embedAll(any());
        stateStore.failMarks = true;

        IngestionReport report = run(Mode.INGEST);

        // The listing queued the document in the work table, which stamps it as seen in
        // the same write as the queueing, so a lost seen-mark cannot make it look
        // missing; the failed embedding is retried from the table.
        assertEquals(1, report.documentsFailed(), String.valueOf(report));
        assertEquals(0, report.documentsTombstoned());
        assertEquals(leaveChunks, embeddingStore.segmentsOf("d1").size(), "Drive still lists it");
    }

    /** A state store whose "looked at, not missing" marks can be made to fail. */
    private static final class MarkFailingStateStore extends InMemoryIngestionStateStore {
        boolean failMarks;
        boolean failCitations;

        @Override
        public synchronized void recordCitation(String sourceId, String documentId, String runId,
                                                String citationHash) {
            // Only the final write: marking the row pending before the chunks change is
            // what makes this failure recoverable.
            if (failCitations && !IngestionPipeline.CITATION_PENDING.equals(citationHash)) {
                throw new IllegalStateException("state store is unwell");
            }
            super.recordCitation(sourceId, documentId, runId, citationHash);
        }

        @Override
        public synchronized void recordUnreachable(String sourceId, String documentId, String runId) {
            if (failMarks) {
                throw new IllegalStateException("state store is unwell");
            }
            super.recordUnreachable(sourceId, documentId, runId);
        }
    }

    @Test
    @DisplayName("a preview lists, downloads nothing, and says what it found")
    void previewIsAListingPass() {
        IngestionReport preview = run(Mode.PREVIEW);

        assertEquals(IngestionReport.Outcome.PREVIEW, preview.outcome());
        assertEquals(2, preview.documentsIngested());
        assertTrue(preview.message().startsWith("Google Drive listing: 2 file(s) to read"), preview.message());
        assertEquals(0, drive.countRequests("/export"));
        assertEquals(0, drive.countRequests("alt=media"));
        assertTrue(embeddingStore.segments().isEmpty());
    }

    @Test
    @DisplayName("an export over Google's limit and an unreadable type are skipped, not failed")
    void skipsAreNotFailures() {
        drive.file("img", "diagram.png", "image/png", DRIVE, "png")
                .script("/files/d1/export", FakeDrive.error(403, "exportSizeLimitExceeded",
                        "This file is too large to be exported."));

        IngestionReport report = run(Mode.INGEST);

        assertEquals(2, report.documentsSkipped(), String.valueOf(report));
        assertEquals(0, report.documentsFailed());
        assertEquals(1, report.documentsIngested());
        assertFalse(report.tombstoningSkipped());
    }
}
