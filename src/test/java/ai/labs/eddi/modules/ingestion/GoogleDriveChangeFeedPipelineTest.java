/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.ingestion;

import ai.labs.eddi.configs.rag.model.IngestionSource;
import ai.labs.eddi.configs.rag.model.IngestionSource.DriveFolder;
import ai.labs.eddi.configs.rag.model.IngestionSource.GoogleDriveSource;
import ai.labs.eddi.configs.rag.model.KnowledgeBaseSizing;
import ai.labs.eddi.configs.rag.model.RagConfiguration;
import ai.labs.eddi.connections.ResolvedCredential;
import ai.labs.eddi.modules.ingestion.IIngestionStateStore.IngestionRun;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.IngestionReport;
import ai.labs.eddi.modules.ingestion.IngestionPipeline.Mode;
import ai.labs.eddi.modules.ingestion.connector.SourceConnectors;
import ai.labs.eddi.modules.ingestion.drive.FakeDrive;
import ai.labs.eddi.modules.ingestion.drive.GoogleDriveSourceConnector;
import ai.labs.eddi.modules.ingestion.extract.DocumentExtractors;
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

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A Google Drive source reading the change feed between full listings, through
 * the real pipeline, work table and state store against {@link FakeDrive}.
 *
 * <p>
 * The drive: {@code Sales} (with {@code Archive} below it) and {@code Legal}
 * are the scope; {@code HR} is outside it.
 */
class GoogleDriveChangeFeedPipelineTest {

    private static final String KB_RESOURCE_ID = "5a8b1c2d3e4f5a6b7c8d9e0f";
    private static final String DRIVE = "0AdriveAAA";

    private FakeDrive drive;
    private FlakyStateStore stateStore;
    private RecordingEmbeddingStore embeddingStore;
    private IngestionPipeline pipeline;
    private IngestionSource source;
    private GoogleDriveSource config;
    private GoogleDriveSourceConnector connector;
    private EmbeddingStoreFactory storeFactory;
    private EmbeddingModelFactory modelFactory;

    /** A state store whose work table can be made to fail, as a database would. */
    static final class FlakyStateStore extends InMemoryIngestionStateStore {
        boolean enqueueFails;
        /**
         * No row can be claimed: queued work stays queued, as behind a long backlog.
         */
        boolean claimsBlocked;
        /** Completing a queued row fails, as when the node is lost right there. */
        boolean completionFails;
        /** The fenced clear finds the run no longer owning the source. */
        boolean clearRefused;
        /** The next absence reconciliation fails, as a database briefly would. */
        boolean reconciliationFails;
        /** Another run has taken the source over. */
        boolean superseded;
        /** The source is taken over while the missing documents are counted. */
        boolean supersededWhileCounting;
        /** The source is taken over right after the listing's cursor is stored. */
        boolean supersededAtCursorSave;
        int withdrawals;
        /** Every document a deletion was ever queued for. */
        final Set<String> deletionsQueued = new HashSet<>();

        @Override
        public synchronized boolean saveCursor(String sourceId, String partitionId, String cursor, Instant listingStartedAt,
                                               String runId) {
            boolean saved = super.saveCursor(sourceId, partitionId, cursor, listingStartedAt, runId);
            superseded |= supersededAtCursorSave;
            return saved;
        }

        @Override
        public synchronized int cancelUnlistedWork(String sourceId, String runId) {
            withdrawals++;
            return super.cancelUnlistedWork(sourceId, runId);
        }

        @Override
        public synchronized List<DocumentState> bumpAndFindMissing(String sourceId, String runId, int threshold) {
            if (reconciliationFails) {
                reconciliationFails = false;
                throw new IngestionStateStoreException("the database went away", new RuntimeException());
            }
            if (supersededWhileCounting) {
                // A successor restamped the rows: the old run's count matches nothing.
                superseded = true;
                return List.of();
            }
            return super.bumpAndFindMissing(sourceId, runId, threshold);
        }

        @Override
        public synchronized Optional<IngestionRun> activeRun(String sourceId) {
            return superseded ? Optional.empty() : super.activeRun(sourceId);
        }

        @Override
        public synchronized boolean completeWork(String sourceId, String documentId, String claimer,
                                                 long workVersion) {
            if (completionFails) {
                throw new IngestionStateStoreException("the database went away", new RuntimeException());
            }
            return super.completeWork(sourceId, documentId, claimer, workVersion);
        }

        @Override
        public synchronized boolean clearCursorsOwnedBy(String sourceId, String runId) {
            return !clearRefused && super.clearCursorsOwnedBy(sourceId, runId);
        }

        @Override
        public synchronized List<WorkClaim> claimWork(String sourceId, String claimer, int limit, Instant now,
                                                      Instant claimUntil) {
            return claimsBlocked ? List.of() : super.claimWork(sourceId, claimer, limit, now, claimUntil);
        }

        @Override
        public synchronized List<EnqueueOutcome> enqueueWork(String sourceId, String runId,
                                                             List<WorkRequest> requests, Instant now) {
            requests.stream().filter(request -> IngestionWorkQueue.DELETE_TOKEN.equals(request.versionToken()))
                    .forEach(request -> deletionsQueued.add(request.documentId()));
            if (enqueueFails) {
                throw new IngestionStateStoreException("the database went away", new RuntimeException());
            }
            return super.enqueueWork(sourceId, runId, requests, now);
        }
    }

    @BeforeEach
    void setUp() {
        drive = new FakeDrive(DRIVE);
        stateStore = new FlakyStateStore();
        embeddingStore = new RecordingEmbeddingStore();
        storeFactory = mock(EmbeddingStoreFactory.class);
        modelFactory = mock(EmbeddingModelFactory.class);
        EmbeddingModel model = mock(EmbeddingModel.class);
        when(model.embed(anyString())).thenReturn(Response.from(Embedding.from(new float[]{0.1f})));
        when(model.embedAll(any())).thenAnswer(invocation -> {
            List<TextSegment> segments = invocation.getArgument(0);
            return Response.from(segments.stream().map(segment -> Embedding.from(new float[]{0.1f})).toList());
        });
        when(storeFactory.getOrCreate(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(storeFactory.getOrCreateForIngestion(anyString(), any(RagConfiguration.class), any())).thenReturn(embeddingStore);
        when(modelFactory.getOrCreate(any(RagConfiguration.class), any(EmbeddingInputType.class), any())).thenReturn(model);

        connector = new GoogleDriveSourceConnector(drive,
                new DocumentExtractors(List.of(new PlainTextExtractor())));
        pipeline = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(), stateStore,
                new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry());
        pipeline.sourceCredentials = (name, url) -> new ResolvedCredential("Authorization", "Bearer fixture-token");

        config = new GoogleDriveSource();
        config.setConnection("google-drive-sa");
        config.setSharedDriveId(DRIVE);
        config.setFolders(List.of(DriveFolder.ofPath("Sales"), DriveFolder.ofPath("Legal")));
        source = new IngestionSource();
        source.setId("src-drive");
        source.setName("handbook");
        source.setType(IngestionSource.TYPE_GOOGLE_DRIVE);
        source.setGoogleDrive(config);
        var settings = new IngestionSource.IngestionSettings();
        settings.setTombstoneAfterMissedRuns(1);
        source.setSettings(settings);

        drive.folder("fSales", "Sales", DRIVE)
                .folder("fArchive", "Archive", "fSales")
                .folder("fLegal", "Legal", DRIVE)
                .folder("fHR", "HR", DRIVE)
                .file("s1", "offer.txt", "text/plain", "fSales", "The offer is valid for thirty days.")
                .file("s2", "old.txt", "text/plain", "fArchive", "An archived offer from last year.")
                .file("l1", "terms.txt", "text/plain", "fLegal", "Payment is due within fourteen days.")
                .file("h1", "salaries.txt", "text/plain", "fHR", "Salary bands are confidential.");
    }

    private static RagConfiguration knowledgeBase() {
        RagConfiguration config = new RagConfiguration();
        config.setName("kb");
        config.setChunkSize(400);
        config.setChunkOverlap(0);
        return config;
    }

    private IngestionReport run() {
        return pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);
    }

    private String key() {
        return IngestionPipeline.stateKey(KB_RESOURCE_ID, source);
    }

    private boolean live(String documentId) {
        return !embeddingStore.segmentsOf(documentId).isEmpty();
    }

    private IngestionRun lastRun() {
        return stateStore.listRuns(key(), 1).get(0);
    }

    private Optional<String> cursor() {
        return stateStore.cursors(key()).stream().map(IIngestionStateStore.PartitionCursor::cursor).findFirst();
    }

    private long listingRequestsSince(int from) {
        return drive.requests.subList(from, drive.requests.size()).stream()
                .filter(uri -> uri.getPath().equals("/drive/v3/files")).count();
    }

    /**
     * The first run, which lists everything and takes the feed's starting point.
     */
    private void backfill() {
        IngestionReport first = run();
        assertEquals(3, first.documentsIngested(), String.valueOf(first));
        assertEquals("STARTED", lastRun().changeFeed());
    }

    @Test
    @DisplayName("the first run takes the start token before it lists, and records the cursor")
    void startTokenBeforeTheBackfill() {
        backfill();

        int token = indexOf("/drive/v3/changes/startPageToken");
        int firstListing = indexOf("%27fSales%27%20in%20parents");
        assertTrue(token >= 0 && token < firstListing, "the token must be taken before the first listing page, "
                + "or a change made while the listing runs is lost: token at " + token + ", listing at "
                + firstListing);
        assertTrue(cursor().orElseThrow().contains(drive.currentToken()));
        assertFalse(live("h1"), "HR is outside the scope");
    }

    @Test
    @DisplayName("a file added while the backfill runs, to a folder it already listed, is ingested by the next run once")
    void changeDuringTheBackfillIsNotLost() {
        // Lands after the token was taken and after Sales was listed, before Legal is.
        drive.onFirstRequest("%27fLegal%27%20in%20parents", () -> drive.file("s3", "late.txt", "text/plain", "fSales",
                "A late price list."));
        backfill();
        assertFalse(live("s3"), "the backfill had already listed Sales");

        IngestionReport second = run();

        assertEquals("APPLIED", lastRun().changeFeed(), String.valueOf(second));
        assertEquals(1, second.documentsIngested(), String.valueOf(second));
        assertEquals(1, embeddingStore.segmentsOf("s3").size());

        IngestionReport third = run();
        assertEquals(0, third.documentsIngested(), "applied exactly once: " + third);
    }

    @Test
    @DisplayName("a later run reads only the changes: an edit and a new file are ingested and nothing is listed")
    void feedOnlyRun() {
        backfill();
        drive.edit("l1", "Payment is due within thirty days.")
                .file("s3", "price.txt", "text/plain", "fSales", "The price list for the coming year.");
        int before = drive.requests.size();

        IngestionReport second = run();

        assertEquals("APPLIED", lastRun().changeFeed());
        assertEquals(2, lastRun().changesSeen());
        assertEquals(2, second.documentsIngested(), String.valueOf(second));
        assertEquals(0, listingRequestsSince(before), "the feed lists no folder");
        assertTrue(live("s3"));
        assertTrue(embeddingStore.segmentsOf("l1").get(0).text().contains("thirty"));
    }

    @Test
    @DisplayName("a change for a file outside the scope is never ingested")
    void outsideTheScopeIsNotIngested() {
        backfill();
        drive.edit("h1", "Salary bands changed.")
                .file("h2", "reviews.txt", "text/plain", "fHR", "Performance reviews are confidential.");

        IngestionReport second = run();

        assertEquals(0, second.documentsIngested(), String.valueOf(second));
        assertFalse(live("h1") || live("h2"));
        assertTrue(stateStore.lookup(key(), "h2").isEmpty(), "not even queued");
    }

    @Test
    @DisplayName("a change in an excluded subtree is never ingested, at any depth")
    void excludedSubtreeIsNotIngested() {
        config.setExcludeFolders(List.of(DriveFolder.ofPath("Sales/Archive")));
        IngestionReport first = run();
        assertEquals(2, first.documentsIngested(), String.valueOf(first));
        drive.folder("fDeep", "2025", "fArchive")
                .file("x1", "draft.txt", "text/plain", "fArchive", "A draft that must stay out.")
                .file("x2", "deep.txt", "text/plain", "fDeep", "A deep draft that must stay out.")
                .edit("s2", "An edited archived offer.");

        IngestionReport second = run();

        assertEquals("APPLIED", lastRun().changeFeed());
        assertEquals(0, second.documentsIngested(), String.valueOf(second));
        assertFalse(live("x1") || live("x2") || live("s2"));
    }

    @Test
    @DisplayName("a file moved out of the scope is removed, and one moved in is ingested")
    void fileMovesAcrossTheBoundary() {
        backfill();
        drive.move("s1", "fHR").move("h1", "fLegal");

        IngestionReport second = run();

        assertEquals("APPLIED", lastRun().changeFeed());
        assertFalse(live("s1"), "moved out of the scope: removed");
        assertTrue(stateStore.lookup(key(), "s1").orElseThrow().tombstoned());
        assertTrue(live("h1"), "moved into the scope: ingested");
        assertEquals(1, second.documentsTombstoned(), String.valueOf(second));
    }

    @Test
    @DisplayName("a file moved into the scope stays when its old folder is trashed later in the same page")
    void movedFileSurvivesItsOldFoldersTrashing() {
        backfill();
        assertTrue(live("s2"));
        drive.move("s2", "fLegal").trash("fArchive");

        IngestionReport second = run();

        assertEquals("APPLIED", lastRun().changeFeed());
        assertTrue(live("s2"), "still in scope under Legal: not removed with the folder it left");
        assertFalse(stateStore.lookup(key(), "s2").orElseThrow().tombstoned());
        assertEquals(0, second.documentsTombstoned(), String.valueOf(second));
    }

    @Test
    @DisplayName("a trashed file and a deleted file are removed")
    void trashAndDeleteRemove() {
        backfill();
        drive.trash("s1").delete("l1");

        IngestionReport second = run();

        assertEquals(2, second.documentsTombstoned(), String.valueOf(second));
        assertFalse(live("s1") || live("l1"));
        assertTrue(live("s2"));
    }

    @Test
    @DisplayName("a source refused for its size still finds the deletions behind a change it may not take in")
    void aRefusedSizeReadsTheWholeFeed() {
        backfill();
        String before = cursor().orElseThrow();
        drive.changePageSize = 1;
        drive.edit("l1", "Payment is due within thirty days.").delete("s1");
        // A second source too large for the in-memory store refuses the whole knowledge
        // base.
        var large = new IngestionSource();
        large.setId("large");
        large.setName("large");
        large.setWeb(new IngestionSource.WebSource());
        large.getWeb().setStartUrl("https://example.com/");
        large.getWeb().setMaxPages(KnowledgeBaseSizing.LARGE_SOURCE_DOCUMENTS + 1);
        RagConfiguration refused = knowledgeBase();
        refused.setSources(List.of(large));

        IngestionReport report = pipeline.run(KB_RESOURCE_ID, refused, source, Mode.INGEST);

        assertEquals(IngestionReport.Outcome.FAILED, report.outcome());
        assertFalse(live("s1"), "its deletion is on the second page");
        assertEquals(0, report.documentsIngested());
        assertTrue(embeddingStore.segmentsOf("l1").get(0).text().contains("fourteen"), "the refused run embeds nothing");
        assertEquals(before, cursor().orElseThrow(), "the edit is still to be read by a run that may embed");

        run();

        assertTrue(embeddingStore.segmentsOf("l1").get(0).text().contains("thirty"));
    }

    @Test
    @DisplayName("a folder moved out of the scope takes its documents with it, though Drive reports only the folder")
    void folderMovedOut() {
        backfill();
        drive.move("fArchive", "fHR");

        IngestionReport second = run();

        assertEquals(1, lastRun().changesSeen(), "only the folder is in the feed");
        assertFalse(live("s2"));
        assertTrue(live("s1"), "its sibling stays");
        assertEquals(1, second.documentsTombstoned(), String.valueOf(second));
    }

    @Test
    @DisplayName("a trashed folder takes its documents with it")
    void folderTrashed() {
        backfill();
        drive.trash("fArchive");

        run();

        assertFalse(live("s2"));
        assertTrue(live("s1"));
    }

    @Test
    @DisplayName("a folder moved into the scope is listed, and what it holds is ingested with its new chain")
    void folderMovedIn() {
        drive.folder("fPolicies", "Policies", "fHR")
                .file("p1", "travel.txt", "text/plain", "fPolicies", "Travel is booked through the portal.");
        backfill();
        drive.move("fPolicies", "fLegal");

        IngestionReport second = run();

        assertEquals(1, second.documentsIngested(), String.valueOf(second));
        assertEquals("/fLegal/fPolicies/",
                embeddingStore.segmentsOf("p1").get(0).metadata().getString("folderIds"));
    }

    @Test
    @DisplayName("a folder renamed in place lists nothing and re-embeds nothing")
    void folderRenamedInPlace() {
        backfill();
        drive.rename("fArchive", "Archive 2024");
        int before = drive.requests.size();

        IngestionReport second = run();

        assertEquals(0, listingRequestsSince(before));
        assertEquals(0, second.documentsIngested() + second.documentsTombstoned(), String.valueOf(second));
        assertTrue(live("s2"));
    }

    @Test
    @DisplayName("an expired token falls back to a full listing, and a partial one deletes nothing")
    void invalidTokenNeverDeletes() {
        backfill();
        drive.expiredTokens.add(drive.currentToken());
        drive.delete("l1");
        // The fallback listing cannot read Sales: it is partial. (A refusal, not a
        // 5xx, so the test does not sleep through retries.)
        drive.script("%27fSales%27", FakeDrive.error(400, "badRequest", "Bad Request"));

        IngestionReport second = run();

        assertEquals("RESET", lastRun().changeFeed(), String.valueOf(second));
        assertEquals(0, second.documentsTombstoned(), "a token error must never delete");
        assertTrue(live("s1") && live("s2") && live("l1"), "nothing is concluded gone from a partial listing");
        assertFalse(cursor().orElseThrow().contains("\"" + drive.expiredTokens.iterator().next() + "\""),
                "the expired token is replaced");

        IngestionReport third = run();
        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), "the listing is still owed: " + third);
        assertFalse(live("l1"), "the next complete listing reconciles it");
        assertTrue(live("s1") && live("s2"));
    }

    @Test
    @DisplayName("a feed page that cannot be placed in the drive is applied not at all, and read again")
    void erroredPageAppliesNothing() {
        backfill();
        drive.folder("fNew", "New", "fSales");
        String beforeEdits = cursor().orElseThrow();
        drive.trash("l1").move("s1", "fNew");
        // Placing s1 needs fNew's ancestry, which Drive will not answer for now: a rate
        // limit longer than any retry waits.
        drive.script("/drive/v3/files/fNew?", FakeDrive.error(429, "rateLimitExceeded", "Rate limit", "600"));

        IngestionReport second = run();

        assertEquals("STOPPED", lastRun().changeFeed(), String.valueOf(second));
        assertEquals(0, second.documentsTombstoned(), "nothing from the page is acted on");
        assertTrue(live("l1") && live("s1"));
        assertEquals(beforeEdits, cursor().orElseThrow(), "the cursor stays before the page");

        IngestionReport third = run();

        assertEquals("APPLIED", lastRun().changeFeed(), String.valueOf(third));
        assertFalse(live("l1"), "read again, the trash is applied");
        assertTrue(live("s1"), "and the move within the scope keeps the file");
        assertEquals("/fSales/fNew/", embeddingStore.segmentsOf("s1").get(0).metadata().getString("folderIds"));
    }

    @Test
    @DisplayName("an entry that fails the same way every time is set aside with a listing owed, not the feed reset")
    void deterministicFailureSkipsTheEntry() {
        backfill();
        drive.folder("fNew", "New", "fSales");
        drive.move("s1", "fNew");
        drive.trash("l1");
        // A refusal repeats on every run: reading the page again would never get past
        // it.
        for (int i = 0; i < 3; i++) {
            drive.script("/drive/v3/files/fNew?", FakeDrive.error(400, "badRequest", "Bad Request"));
        }

        IngestionReport second = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), "the entries that could be placed are "
                + "applied, and a listing settles the rest: " + second);
        assertFalse(live("l1"), "the other entry of the page is applied");
        assertTrue(live("s1"), "nothing is concluded from the refused one");
        drive.edit("s2", "An edited archived offer.");

        IngestionReport third = run();

        assertEquals("APPLIED", lastRun().changeFeed(), "the feed reads on, without a reset: " + third);
        assertTrue(embeddingStore.segmentsOf("s2").get(0).text().contains("edited"));
    }

    @Test
    @DisplayName("a folder too large to list within maxFiles owes a full listing and does not stall the feed")
    void oversizedFolderDoesNotStall() {
        config.setMaxFiles(3);
        drive.folder("fBig", "Big", "fHR");
        for (int i = 1; i <= 5; i++) {
            drive.file("b" + i, "big-" + i + ".txt", "text/plain", "fBig", "Bulk document number " + i + ".");
        }
        backfill();
        drive.move("fBig", "fLegal");
        // One entry a page, so the edit below is on a page of its own after the move.
        drive.changePageSize = 1;

        drive.edit("l1", "Payment is due within thirty days.");

        for (int i = 0; i < 3; i++) {
            run();
            assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), "a full listing is owed, and the feed "
                    + "is read past the folder: " + lastRun());
            assertTrue(cursor().orElseThrow().contains("\"t\":\"" + drive.currentToken() + "\""),
                    "the feed reached the end of the changes: " + cursor());
        }
        assertTrue(embeddingStore.segmentsOf("l1").get(0).text().contains("thirty"));
    }

    @Test
    @DisplayName("a subtree that runs out of time owes a listing and moves the cursor on, rather than being walked again")
    void subtreeOutOfTimeDoesNotStall() {
        drive.folder("fBig", "Big", "fHR");
        drive.file("b1", "big-1.txt", "text/plain", "fBig", "Bulk document number one.");
        backfill();
        drive.move("fBig", "fLegal");
        String beforeMove = cursor().orElseThrow();
        // The subtree's listing takes longer than the whole run may.
        IngestionPipeline slow = pipelineWithBudget(Duration.ofMillis(800));
        drive.onFirstRequest("%27fBig%27%20in%20parents", () -> {
            try {
                Thread.sleep(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });

        slow.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.INGEST);

        String after = cursor().orElseThrow();
        assertFalse(after.equals(beforeMove), "the page with the folder must be committed, not read again");
        assertTrue(after.contains("\"r\":true"), "with a full listing owed: " + after);

        run();
        assertTrue(live("b1"), "which ingests what the folder brought in: " + lastRun());
    }

    /**
     * A Google Doc renamed with its text unchanged: it is queued, and the drain
     * finds only its citation to refresh — which fails.
     */
    private void renameADocWhoseCitationUpdateFails() {
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, "fSales", 1,
                Map.of("text/markdown", "Twenty-five days a year.".getBytes(StandardCharsets.UTF_8)));
        run();
        assertTrue(cursor().isPresent());
        drive.nativeFile("d1", "Leave policy (renamed)", FakeDrive.DOC, "fSales", 2,
                Map.of("text/markdown", "Twenty-five days a year.".getBytes(StandardCharsets.UTF_8)));
        embeddingStore.failNextMetadataUpdate();
    }

    @Test
    @DisplayName("a drained citation failure drops the cursors before the row is completed")
    void citationFailureDropsTheCursorsBeforeTheRowCompletes() {
        renameADocWhoseCitationUpdateFails();
        stateStore.completionFails = true;

        run();

        assertEquals("FAILED", lastRun().status().name());
        assertTrue(cursor().isEmpty(), "the next listing is owed although the run never got further");
    }

    @Test
    @DisplayName("a run that lost its source clears no cursors and leaves the citation work queued")
    void staleRunKeepsTheWorkAndTheCursors() {
        renameADocWhoseCitationUpdateFails();
        stateStore.clearRefused = true;

        run();

        assertTrue(cursor().isPresent());
        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @Test
    @DisplayName("a listing whose reconciliation failed stays owed: the next run lists again and removes what is gone")
    void aListingStaysOwedUntilItIsReconciled() {
        backfill();
        // Gone without the feed saying so, as when its token expired.
        drive.expiredTokens.add(drive.currentToken());
        drive.trash("s1");
        stateStore.reconciliationFails = true;
        run();
        assertEquals("FAILED", lastRun().status().name());
        assertTrue(live("s1"));

        run();

        assertFalse(live("s1"), "the next run listed again: " + lastRun().changeFeed());
    }

    @Test
    @DisplayName("a removal that failed keeps the listing owed, and the next run removes the document")
    void aFailedRemovalKeepsTheListingOwed() {
        backfill();
        drive.expiredTokens.add(drive.currentToken());
        drive.trash("s1");
        embeddingStore.withFailingRemoval();
        run();
        assertTrue(live("s1"), "the removal failed");
        embeddingStore.withWorkingRemoval();

        run();

        assertFalse(live("s1"), "the next run listed again: " + lastRun().changeFeed());
    }

    @Test
    @DisplayName("a document missed once keeps the listing owed until the missed-run threshold removes it")
    void aMissBelowTheThresholdKeepsTheListingOwed() {
        source.getSettings().setTombstoneAfterMissedRuns(2);
        backfill();
        drive.expiredTokens.add(drive.currentToken());
        drive.trash("s1");
        run();
        assertTrue(live("s1"), "missed once");

        run();

        assertFalse(live("s1"), "listed again and missed twice: " + lastRun().changeFeed());
        run();
        assertEquals("APPLIED", lastRun().changeFeed(), "then the feed alone again");
    }

    @Test
    @DisplayName("a run that lost its source before removing the superseded chunks leaves the work queued")
    void aRunThatLostItsSourceMidDocumentKeepsTheWork() {
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, "fSales", 1,
                Map.of("text/markdown", "Twenty-five days a year.".getBytes(StandardCharsets.UTF_8)));
        run();
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, "fSales", 2,
                Map.of("text/markdown", "Thirty days a year.".getBytes(StandardCharsets.UTF_8)));
        embeddingStore.afterNextAdd(() -> stateStore.superseded = true);

        run();

        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding());
    }

    @Test
    @DisplayName("a refused removal of a file that no longer has text leaves its work queued")
    void aRefusedRemovalKeepsTheWork() {
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, "fSales", 1,
                Map.of("text/markdown", "Twenty-five days a year.".getBytes(StandardCharsets.UTF_8)));
        run();
        drive.nativeFile("d1", "Leave policy", FakeDrive.DOC, "fSales", 2,
                Map.of("text/markdown", new byte[0]));
        embeddingStore.withRefusedRemoval();

        run();

        assertEquals(1, stateStore.workCounts(key(), Instant.now()).outstanding(), String.valueOf(lastRun()));
    }

    @Test
    @DisplayName("a run superseded while counting does not record the changed scope as applied")
    void aSupersededRunDoesNotApplyTheScope() {
        backfill();
        String applied = stateStore.scopeSignature(key()).orElseThrow();
        config.setFolders(List.of(DriveFolder.ofPath("Sales")));
        stateStore.supersededWhileCounting = true;

        run();

        assertEquals(applied, stateStore.scopeSignature(key()).orElseThrow());
    }

    @Test
    @DisplayName("a run superseded before its reconciliation withdraws no queued work")
    void aSupersededRunWithdrawsNothing() {
        stateStore.supersededAtCursorSave = true;

        run();

        assertEquals(0, stateStore.withdrawals);
    }

    @Test
    @DisplayName("a folder reached directly and through a shortcut stays indexed when it leaves the roots")
    void aShortcutKeepsADirectlyListedFolderReachable() {
        drive.folder("fBoth", "Both", "fSales")
                .file("b1", "both.txt", "text/plain", "fBoth", "Reached by two paths.")
                .shortcut("sc1", "Both", "fLegal", "fBoth", "application/vnd.google-apps.folder");
        run();
        assertTrue(live("b1"));

        drive.move("fBoth", "fHR");
        run();

        assertTrue(live("b1"), "the shortcut still reaches it: " + lastRun().changeFeed());
    }

    @Test
    @DisplayName("a shortcut met by the feed's own folder listing protects what it reaches")
    void aShortcutFoundByASubtreeListingIsRemembered() {
        drive.folder("fTarget", "Target", "fHR")
                .file("t1", "target.txt", "text/plain", "fTarget", "Reached through a shortcut.")
                .folder("fNew", "New", "fHR")
                .shortcut("sc1", "Target", "fNew", "fTarget", "application/vnd.google-apps.folder");
        backfill();
        drive.move("fNew", "fSales");
        run();
        assertTrue(live("t1"), "brought in through the shortcut");

        drive.edit("t1", "Edited, and still reached through the shortcut.");
        run();

        assertTrue(live("t1"), String.valueOf(lastRun().changeFeed()));
    }

    @Test
    @DisplayName("a folder moved out of another before that one leaves the scope queues no deletion")
    void aFolderMovedOutFirstIsNotDeletedWithItsOldParent() {
        drive.folder("fA", "A", "fSales")
                .folder("fB", "B", "fA")
                .file("b1", "b.txt", "text/plain", "fB", "A document two folders down.");
        run();
        drive.move("fB", "fSales");
        drive.move("fA", "fHR");

        run();

        assertTrue(live("b1"));
        assertFalse(stateStore.deletionsQueued.contains("b1"), "never queued, so no partial listing can apply it");
    }

    @Test
    @DisplayName("two nested folder moves read before a run keep both in the chain of a file edited on the next page")
    void nestedFolderMovesKeepBothInTheChain() {
        drive.folder("fA", "A", "fSales")
                .folder("fB", "B", "fA")
                .folder("fD", "D", "fA")
                .file("x1", "x.txt", "text/plain", "fB", "A document two folders down.");
        run();
        // The two folder moves fill one page; the edit is on the next.
        drive.changePageSize = 2;
        drive.move("fB", "fD").move("fA", "fLegal").edit("x1", "The document, corrected.");

        run();

        assertEquals("/fLegal/fA/fD/fB/", stateStore.lookup(key(), "x1").orElseThrow().folderChain());
        assertEquals("/fLegal/fA/fD/fB/",
                embeddingStore.segmentsOf("x1").get(0).metadata().getString("folderIds"));
    }

    @Test
    @DisplayName("a file too large to queue records its folder chain, so its folder leaving the scope removes it")
    void inlineFileIsFoundByItsFolder() {
        // The name goes into the payload twice over, which puts it past the work
        // table's limit.
        drive.file("big", "n".repeat(20_000) + ".txt", "text/plain", "fArchive", "A file with a very long name.");
        run();
        assertTrue(live("big"));
        assertEquals("/fSales/fArchive/", stateStore.lookup(key(), "big").orElseThrow().folderChain());

        // Moved with the same bytes: processed inline again, and the chain follows.
        drive.move("big", "fLegal");
        run();
        assertEquals("/fLegal/", stateStore.lookup(key(), "big").orElseThrow().folderChain());

        drive.folder("fBox", "Box", "fLegal").move("big", "fBox");
        run();
        drive.move("fBox", "fHR");
        run();

        assertFalse(live("big"), "its folder left the scope: " + lastRun());
    }

    @Test
    @DisplayName("a file too large to queue, fetched again and found unchanged, records its new folder chain")
    void inlineUnchangedFileRecordsItsNewChain() {
        var export = Map.of("text/markdown", "The same text.".getBytes(StandardCharsets.UTF_8));
        String name = "n".repeat(20_000);
        drive.nativeFile("big", name, FakeDrive.DOC, "fArchive", 4, export);
        run();
        assertEquals("/fSales/fArchive/", stateStore.lookup(key(), "big").orElseThrow().folderChain());

        // A new version and folder with the same export: fetched, and judged unchanged.
        drive.nativeFile("big", name, FakeDrive.DOC, "fLegal", 5, export);
        IngestionReport moved = run();

        assertEquals(0, moved.documentsIngested(), String.valueOf(moved));
        assertEquals("/fLegal/", stateStore.lookup(key(), "big").orElseThrow().folderChain());
    }

    @Test
    @DisplayName("a file trashed and restored before the drain removed it stays ingested")
    void restoreBeforeTheDrainKeepsTheFile() {
        backfill();
        drive.trash("s1");
        stateStore.claimsBlocked = true;
        run();
        assertTrue(stateStore.lookup(key(), "s1").orElseThrow().deletionPending(), "the deletion is queued");
        stateStore.claimsBlocked = false;
        drive.restore("s1");

        IngestionReport third = run();

        assertTrue(live("s1"), "the restore replaces the queued deletion: " + third);
        assertFalse(stateStore.lookup(key(), "s1").orElseThrow().deletionPending());
    }

    @Test
    @DisplayName("a folder trashed and restored before the drain keeps its documents")
    void folderRestoreBeforeTheDrainKeepsItsDocuments() {
        backfill();
        drive.trash("fArchive");
        stateStore.claimsBlocked = true;
        run();
        assertTrue(stateStore.lookup(key(), "s2").orElseThrow().deletionPending());
        stateStore.claimsBlocked = false;
        drive.restore("fArchive");

        IngestionReport third = run();

        assertTrue(live("s2"), "the folder is listed again and the deletion replaced: " + third);
    }

    @Test
    @DisplayName("a file edited on the page that then moves its folder out of the scope leaves with the folder")
    void editedFileLeavesWithItsMovedFolder() {
        backfill();
        assertTrue(live("s2"));
        // The edit comes first on the page, so the file is buffered with the chain it
        // had.
        drive.edit("s2", "An archived offer, corrected.").move("fArchive", "fHR");

        IngestionReport second = run();

        assertEquals(2, lastRun().changesSeen(), "the edit comes before the move on the page: " + lastRun());
        assertFalse(live("s2"), "its folder left the scope, so it did: " + second);
        assertTrue(live("s1"), "its sibling in Sales stays");
    }

    @Test
    @DisplayName("a live folder whose place cannot be read keeps its documents and owes a listing")
    void unreadableFolderKeepsItsDocuments() {
        // The listing that follows tombstones only after three misses, so a document it
        // cannot
        // reach is not removed by it either: what is asserted below is the feed's own
        // restraint.
        source.getSettings().setTombstoneAfterMissedRuns(3);
        backfill();
        drive.folder("fGone", "Gone", DRIVE);
        drive.move("fArchive", "fGone").delete("fGone");

        IngestionReport second = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), "a listing settles it, not the feed alone: " + lastRun());
        assertFalse(stateStore.lookup(key(), "s2").orElseThrow().deletionPending(),
                "nothing was concluded about the document: " + second);
        assertTrue(live("s2"), "the vectors are not removed on a guess: " + second);
    }

    @Test
    @DisplayName("a deletion whose removal throws leaves the indexed version cleared, so a returning file is embedded again")
    void failedRemovalKeepsTheVersionCleared() {
        backfill();
        assertNotNull(stateStore.lookup(key(), "s1").orElseThrow().contentHash());
        embeddingStore.withFailingRemoval();
        drive.trash("s1");

        run();

        var after = stateStore.lookup(key(), "s1").orElseThrow();
        assertNull(after.contentHash(), "the delete may have reached the store: " + after);
        assertTrue(live("s1"), "the vectors are still there");
        assertTrue(after.deletionPending(), "the deletion stays queued for a retry");

        // The store recovers and the file comes back with the same content: it must be
        // embedded again.
        embeddingStore.withWorkingRemoval();
        drive.restore("s1");
        IngestionReport third = run();
        assertEquals(1, third.documentsIngested(), "the returning file is embedded again, not judged unchanged: " + third);
    }

    @Test
    @DisplayName("a folder reached through a shortcut is not judged by its real place: its changes owe a listing")
    void shortcutReachedFolderOwesAListing() {
        drive.folder("fShared", "Shared", "fHR")
                .file("x1", "playbook.txt", "text/plain", "fShared", "The shared playbook.")
                .shortcut("sc1", "Shared", "fSales", "fShared", FakeDrive.FOLDER);
        IngestionReport first = run();
        assertEquals(4, first.documentsIngested(), String.valueOf(first));
        assertTrue(live("x1"));

        drive.rename("fShared", "Shared 2026")
                .file("x2", "checklist.txt", "text/plain", "fShared", "The shared checklist.");
        IngestionReport second = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), String.valueOf(second));
        assertTrue(live("x1"), "renaming the target deletes nothing: " + second);
        assertTrue(live("x2"), "and a file added to it is ingested by the listing");
        assertEquals(0, second.documentsTombstoned());
    }

    @Test
    @DisplayName("a changed file filter lists in full, so newly excluded files go")
    void filterChangeLists() {
        backfill();
        config.setExcludeNamePatterns(List.of("terms*"));

        IngestionReport second = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), String.valueOf(second));
        assertFalse(live("l1"), "excluded by the new pattern");
        run();
        assertEquals("APPLIED", lastRun().changeFeed(), "the new filters are recorded");
    }

    private IngestionPipeline pipelineWithBudget(Duration budget) {
        IngestionPipeline slow = new IngestionPipeline(SourceConnectors.of(connector), new HtmlToMarkdownConverter(),
                stateStore, new DocumentExtractors(List.of(new PlainTextExtractor())), modelFactory, storeFactory,
                new SimpleMeterRegistry()) {
            @Override
            Instant uploadDeadline(Instant start, IngestionSource source) {
                return start.plus(budget);
            }
        };
        slow.sourceCredentials = pipeline.sourceCredentials;
        return slow;
    }

    @Test
    @DisplayName("the cursor moves only once the changes before it are queued: a failed write loses nothing")
    void cursorOnlyAfterTheWorkIsDurable() {
        backfill();
        String beforeEdit = cursor().orElseThrow();
        drive.edit("l1", "Payment is due within thirty days.");
        stateStore.enqueueFails = true;

        IngestionReport failed = run();

        assertEquals(beforeEdit, cursor().orElseThrow(), "the change was never queued, so the cursor must not "
                + "have moved past it: " + failed);

        stateStore.enqueueFails = false;
        IngestionReport retried = run();

        assertEquals(1, retried.documentsIngested(), String.valueOf(retried));
        assertTrue(embeddingStore.segmentsOf("l1").get(0).text().contains("thirty"));
    }

    @Test
    @DisplayName("the periodic full listing comes back after fullRelistEveryDays")
    void periodicRelist() {
        backfill();
        String stored = cursor().orElseThrow();
        // Make the last complete listing 31 days old.
        String aged = stored.replaceFirst("\"l\":\\d+", "\"l\":" + Instant.now().minusSeconds(31L * 86_400)
                .toEpochMilli());
        var partition = stateStore.cursors(key()).getFirst();
        String claimed = stateStore.startRun(key()).orElseThrow();
        assertTrue(stateStore.saveCursor(key(), partition.partitionId(), aged, partition.listingStartedAt(), claimed));
        stateStore.finishRun(new IngestionRun(claimed, key(), IngestionRun.Status.COMPLETED, Instant.EPOCH, Instant.EPOCH, 0, 0, 0, 0, 0, 0,
                0.0, null));

        // The claim above is a run row of its own: let the clock move so the real run
        // sorts after it.
        try {
            Thread.sleep(20);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        IngestionReport relist = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), String.valueOf(relist) + " / " + stateStore.cursors(key()));
        assertFalse(cursor().orElseThrow().equals(aged));
        run();
        assertEquals("APPLIED", lastRun().changeFeed(), "and the clock restarts");
    }

    @Test
    @DisplayName("googleDrive.changeFeed false lists in full on every run, as before the feed")
    void feedOff() {
        config.setChangeFeed(false);
        run();
        run();

        assertEquals(null, lastRun().changeFeed());
        assertTrue(cursor().isEmpty());
        assertEquals(0, drive.countRequests("/drive/v3/changes"));
    }

    @Test
    @DisplayName("switching the feed off over a stored cursor still reconciles deletions: the full listing keeps its coverage")
    void feedSwitchedOffStillReconciles() {
        backfill();
        assertTrue(cursor().isPresent());
        config.setChangeFeed(false);
        drive.delete("l1");

        IngestionReport report = run();

        assertEquals(1, report.documentsTombstoned(), String.valueOf(report));
        assertFalse(live("l1"), "the file deleted in Drive is no longer retrievable");
    }

    @Test
    @DisplayName("a preview takes no token and records no cursor")
    void previewKeepsNoCursor() {
        pipeline.run(KB_RESOURCE_ID, knowledgeBase(), source, Mode.PREVIEW);

        assertEquals(0, drive.countRequests("/drive/v3/changes"));
        assertTrue(cursor().isEmpty());
    }

    @Test
    @DisplayName("a changed scope reads the old token on under the new scope, then lists")
    void scopeChangeReadsOnThenLists() {
        backfill();
        drive.edit("s1", "The offer is valid for ninety days.");
        config.setFolders(List.of(DriveFolder.ofPath("Sales")));

        IngestionReport second = run();

        assertEquals("APPLIED_THEN_LISTED", lastRun().changeFeed(), String.valueOf(second));
        assertEquals(1, lastRun().changesSeen(), "the change made before the scope change is read");
        assertTrue(embeddingStore.segmentsOf("s1").get(0).text().contains("ninety"));
        assertFalse(live("l1"), "the folder taken out goes at once, as with scoping alone: " + second);
        run();
        assertEquals("APPLIED", lastRun().changeFeed(), "and the new scope is the cursor's");
    }

    @Test
    @DisplayName("a folder taken out of the scope has its documents deleted even when the listing is partial")
    void scopeChangeDeletesWithoutACompleteListing() {
        backfill();
        config.setFolders(List.of(DriveFolder.ofPath("Sales")));
        // The listing of the new scope cannot complete.
        drive.script("%27fSales%27%20in%20parents", FakeDrive.error(400, "badRequest", "Bad Request"));

        IngestionReport second = run();

        assertFalse(live("l1"), "Legal left the scope: its documents are queued for deletion by the scope "
                + "change itself, not by a reconciliation the partial listing never reaches: " + second);
        assertTrue(live("s1") && live("s2"), "and nothing else is removed");
    }

    private int indexOf(String fragment) {
        List<URI> requests = drive.requests;
        for (int i = 0; i < requests.size(); i++) {
            if (requests.get(i).toString().contains(fragment)) {
                return i;
            }
        }
        return -1;
    }
}
