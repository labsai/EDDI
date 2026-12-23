/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.documents.search;

import ai.labs.eddi.datastore.mongo.GridFsAttachmentStore;
import ai.labs.eddi.datastore.mongo.GridFsBlobBackend;
import ai.labs.eddi.datastore.mongo.MongoTestBase;
import ai.labs.eddi.datastore.postgres.PgChunksBlobBackend;
import ai.labs.eddi.datastore.postgres.PostgresAttachmentStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.engine.attachments.Derivation;
import ai.labs.eddi.engine.attachments.IAttachmentStore;
import ai.labs.eddi.engine.attachments.IAttachmentStore.AttachmentStoreException;
import ai.labs.eddi.engine.attachments.QuotaMode;
import ai.labs.eddi.engine.attachments.blob.BlobBackendSelector;
import ai.labs.eddi.engine.documents.DocumentParts;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.Cut;
import ai.labs.eddi.engine.documents.search.DocumentSearchResult.PageSpan;
import ai.labs.eddi.modules.ingestion.extract.ExtractionLimits;
import ai.labs.eddi.modules.ingestion.extract.PdfFixtures;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor;
import ai.labs.eddi.modules.ingestion.extract.PdfStructureExtractor.WindowPart;
import ai.labs.eddi.modules.ingestion.extract.PdfWindowReader;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lexical search over text parts stored in the real attachment stores, on
 * MongoDB and PostgreSQL (Testcontainers, the containers shared by
 * {@link MongoTestBase} and {@link PostgresTestBase}). The parts are the ones a
 * background job's stage 1 writes — {@link PdfStructureExtractor#window} over a
 * real PDF, encoded and stored as the job stores them — for a root above the
 * memory guard, so nothing could load it whole.
 * <p>
 * Both databases must answer the same search with the same ranked passages and
 * the same coverage, cut at the scan cap at the same part, and refuse a
 * conversation that may not read the root.
 */
@DisplayName("lexical document search on MongoDB and PostgreSQL")
class LexicalDocumentSearchIT extends MongoTestBase {

    /** 23 pages: windows of 5, the last one short. */
    static final byte[] PDF = PdfFixtures.plain(23);
    static final int PAGES = 23;
    static final int WINDOW = 5;
    static final String USER = "user-search";
    /** Below the PDF: the root is a large file. */
    static final long GUARD = PDF.length - 1L;

    @TempDir
    Path dir;

    private static IAttachmentStore mongo() {
        var database = getDatabase();
        GridFsAttachmentStore attachments = new GridFsAttachmentStore(database);
        configure(attachments, BlobBackendSelector.of(new GridFsBlobBackend(database, 8 * 1024)));
        return attachments;
    }

    private static IAttachmentStore postgres() {
        Instance<DataSource> dataSource = PostgresTestBase.createDataSourceInstance();
        PostgresAttachmentStore attachments = new PostgresAttachmentStore(dataSource);
        configure(attachments, BlobBackendSelector.of(new PgChunksBlobBackend(dataSource::get, 8 * 1024)));
        return attachments;
    }

    private static void configure(IAttachmentStore store, BlobBackendSelector backends) {
        try {
            set(store, "maxSizeBytes", GUARD);
            set(store, "blobBackends", backends);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void set(Object target, String name, Object value) throws ReflectiveOperationException {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static String hex() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 24);
    }

    /**
     * Stores the root and the text and scan parts stage 1 writes for it; returns
     * the root.
     */
    private String storeWithParts(IAttachmentStore store, String conversation) throws Exception {
        String root = store.store(new ByteArrayInputStream(PDF), PDF.length, "application/pdf", "manual.pdf", conversation, null, USER, null,
                QuotaMode.LARGE_PER_USER).storageRef();
        Path pdf = dir.resolve(hex() + ".pdf");
        Files.write(pdf, PDF);
        PdfStructureExtractor extractor = new PdfStructureExtractor();
        PdfWindowReader.Options reading = PdfWindowReader.Options.of(dir, ExtractionLimits.defaults(), PdfWindowReader.DEFAULT_WINDOW_DEADLINE);
        for (int first = 1; first <= PAGES; first += WINDOW) {
            int last = Math.min(PAGES, first + WINDOW - 1);
            WindowPart window = extractor.window(pdf, PAGES, first, last, ExtractionLimits.defaults(), reading);
            store.storeDerived(DocumentParts.encodeText(window), DocumentParts.MIME, DocumentParts.textFileName(first, last),
                    Derivation.of(root, Derivation.Kind.TEXT_PART, DocumentParts.windowUnit(first, last)), conversation);
            store.storeDerived(DocumentParts.encodeScan(window), DocumentParts.MIME, DocumentParts.scanFileName(first, last),
                    Derivation.of(root, Derivation.Kind.MANIFEST_PART, DocumentParts.windowUnit(first, last)), conversation);
        }
        return root;
    }

    /** What a search answered, as the model would see it. */
    private record Answer(List<Integer> pages, List<String> snippets, int matching, List<PageSpan> searched, Cut cut) {
        static Answer of(DocumentSearchResult result) {
            return new Answer(result.passages().stream().map(p -> p.pages().from()).toList(),
                    result.passages().stream().map(DocumentSearchResult.Passage::snippet).toList(), result.matching(), result.searched(),
                    result.cut());
        }
    }

    private record Run(Answer whole, Answer range, Answer capped, long partBytes) {
    }

    private Run run(IAttachmentStore store) throws Exception {
        String conversation = hex();
        String root = storeWithParts(store, conversation);
        LexicalDocumentSearch search = new LexicalDocumentSearch(new SimpleMeterRegistry());

        Answer whole = Answer.of(search.searchStored(store, root, conversation, "page 17", null, Long.MAX_VALUE, 5, null));
        Answer range = Answer.of(search.searchStored(store, root, conversation, "page", new PageSpan(12, 14), Long.MAX_VALUE, 20, null));
        long partBytes = DocumentParts.textParts(store, root, conversation).getFirst().sizeBytes();
        DocumentSearchResult capped = search.searchStored(store, root, conversation, "page", null, partBytes * 2 + partBytes / 2, 20, null);
        assertTrue(capped.scannedBytes() <= partBytes * 2 + partBytes / 2, "the scan stays within its cap");

        String stranger = hex();
        assertThrows(AttachmentStoreException.class, () -> search.searchStored(store, root, stranger, "page", null, Long.MAX_VALUE, 5, null),
                "a conversation that may not read the root gets nothing");
        return new Run(whole, range, Answer.of(capped), partBytes);
    }

    @Test
    @DisplayName("the same search answers the same on both databases: ranking, range, scan cap and refusal")
    void sameOnBoth() throws Exception {
        Run mongo = run(mongo());
        Run postgres = run(postgres());

        assertEquals(17, mongo.whole().pages().getFirst(), "the page that names 17 ranks first: " + mongo.whole());
        assertEquals(List.of(new PageSpan(1, PAGES)), mongo.whole().searched());
        assertEquals(List.of(12, 13, 14), mongo.range().pages().stream().sorted().toList());
        assertEquals(List.of(new PageSpan(12, 14)), mongo.range().searched());
        assertEquals(Cut.SCAN_LIMIT, mongo.capped().cut());
        assertEquals(List.of(new PageSpan(1, 2 * WINDOW)), mongo.capped().searched());

        assertEquals(mongo.whole(), postgres.whole());
        assertEquals(mongo.range(), postgres.range());
        assertEquals(mongo.capped(), postgres.capped());
        assertEquals(mongo.partBytes(), postgres.partBytes(), "both stores report the same stored size for the same part");
    }
}
