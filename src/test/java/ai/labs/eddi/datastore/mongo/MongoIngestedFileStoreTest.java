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
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shared {@link IngestedFileStoreContract} against MongoDB GridFS. */
@DisplayName("MongoIngestedFileStore")
class MongoIngestedFileStoreTest extends MongoTestBase implements IngestedFileStoreContract {

    private MongoIngestedFileStore store;

    @BeforeEach
    void setUp() {
        dropCollections("rag_ingested_files.files", "rag_ingested_files.chunks");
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
        GridFSBuckets.create(getDatabase(), "rag_ingested_files").uploadFromStream("handbook.pdf",
                new ByteArrayInputStream("newer".getBytes(StandardCharsets.UTF_8)),
                new GridFSUploadOptions().metadata(new Document("sourceKey", SOURCE).append("fileId", older.fileId())
                        .append("mimeType", "application/pdf").append("contentHash", "h")));
        var listed = store.list(SOURCE).get(0);
        assertNotEquals(older.version(), listed.version());

        assertTrue(store.deleteVersion(SOURCE, listed));

        assertTrue(store.find(SOURCE, older.fileId()).isEmpty(), "the older copy must not resurface");
    }
}
