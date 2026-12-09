/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.mongo;

import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IngestedFileStoreContract;
import ai.labs.eddi.modules.ingestion.mongo.MongoIngestedFileStore;
import com.mongodb.client.gridfs.GridFSBuckets;
import com.mongodb.client.gridfs.model.GridFSUploadOptions;
import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Updates;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shared {@link IngestedFileStoreContract} against MongoDB GridFS. */
@DisplayName("MongoIngestedFileStore")
class MongoIngestedFileStoreTest extends MongoTestBase implements IngestedFileStoreContract {

    private MongoIngestedFileStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingested_files.files", "rag_ingested_files.chunks", "rag_ingested_files.seq");
        // Rebuilt per test: the constructor creates the index the queries rely on,
        // and dropping the collections drops it with them.
        store = new MongoIngestedFileStore(getDatabase());
    }

    @Override
    public IIngestedFileStore store() {
        return store;
    }

    @Test
    @DisplayName("deleting a version takes the spare copy it superseded too, so that copy never becomes current (#1179)")
    void deletingAVersionTakesTheSpareCopyItSuperseded() {
        // Two same-name uploads racing each leave the other's copy: a spare, older copy
        // under the same file id, hidden behind the newest.
        var older = store.store(SOURCE, "handbook.pdf", "application/pdf", "older".getBytes(StandardCharsets.UTF_8));
        uploadRaw(older.fileId(), "newer", 2L, null);
        var listed = store.list(SOURCE).get(0);
        assertNotEquals(older.version(), listed.version());

        assertTrue(store.deleteVersion(SOURCE, listed));

        assertTrue(store.find(SOURCE, older.fileId()).isEmpty(), "the older copy must not resurface");
    }

    @Test
    @DisplayName("a same-name upload that completes after the listing survives the removal even when its writer's clock runs behind")
    void aLaterUploadWithAnEarlierClockSurvivesTheRemoval() {
        var first = store.store(SOURCE, "handbook.pdf", "application/pdf", "one".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);
        // Another instance finishes a same-name upload after the listing; its clock is
        // an
        // hour behind, so its uploadDate sorts before the listed copy's.
        uploadRaw(first.fileId(), "two", 1_000L, new Date(listed.uploadedAt().toEpochMilli() - 3_600_000L));

        assertTrue(store.deleteVersion(SOURCE, listed));

        var current = store.find(SOURCE, first.fileId());
        assertTrue(current.isPresent(), "the later upload must survive");
        assertEquals("two".length(), current.get().sizeBytes());
    }

    private void uploadRaw(String fileId, String content, long seq, Date uploadDate) {
        ObjectId id = GridFSBuckets.create(getDatabase(), "rag_ingested_files").uploadFromStream("handbook.pdf",
                new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8)),
                new GridFSUploadOptions().metadata(new Document("sourceKey", SOURCE).append("fileId", fileId)
                        .append("mimeType", "application/pdf").append("contentHash", "h").append("seq", seq)));
        if (uploadDate != null) {
            getDatabase().getCollection("rag_ingested_files.files").updateOne(Filters.eq("_id", id),
                    Updates.set("uploadDate", uploadDate));
        }
    }
}
