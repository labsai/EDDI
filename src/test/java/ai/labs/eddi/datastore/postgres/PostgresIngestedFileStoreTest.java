/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.modules.ingestion.files.IIngestedFileStore;
import ai.labs.eddi.modules.ingestion.files.IngestedFileStoreContract;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The shared {@link IngestedFileStoreContract} against PostgreSQL. */
@DisplayName("PostgresIngestedFileStore")
class PostgresIngestedFileStoreTest extends PostgresTestBase implements IngestedFileStoreContract {

    private static PostgresIngestedFileStore store;
    private static DataSource dataSource;

    @BeforeAll
    static void init() {
        dataSource = createDataSource();
        store = new PostgresIngestedFileStore(createDataSourceInstance());
        store.ensureSchema();
    }

    @BeforeEach
    void clean() throws Exception {
        truncateTables(dataSource, "rag_ingested_files");
    }

    @Override
    public IIngestedFileStore store() {
        return store;
    }

    @Test
    @DisplayName("a row stored before versions were recorded is deleted by its listing, never after a replacement (#1179)")
    void deletesAnUnversionedRowOnlyWhileItIsCurrent() throws Exception {
        byte[] content = "legacy".getBytes(StandardCharsets.UTF_8);
        store.store(SOURCE, "legacy.txt", "text/plain", content);
        clearVersions();
        var listed = store.list(SOURCE).get(0);
        assertNull(listed.version());

        // Replaced since the listing, with identical bytes: the replacement has a
        // version.
        store.store(SOURCE, "legacy.txt", "text/plain", content);
        assertFalse(store.deleteVersion(SOURCE, listed));
        assertTrue(store.find(SOURCE, listed.fileId()).isPresent());

        clearVersions();
        assertTrue(store.deleteVersion(SOURCE, store.list(SOURCE).get(0)));
        assertTrue(store.find(SOURCE, listed.fileId()).isEmpty());
    }

    @Test
    @DisplayName("a row a previous-release node overwrote keeps its version but not its bytes: it is not deleted by the old listing")
    void doesNotDeleteARowAnOldNodeOverwroteInPlace() throws Exception {
        store.store(SOURCE, "mine.txt", "text/plain", "first".getBytes(StandardCharsets.UTF_8));
        var listed = store.list(SOURCE).get(0);
        assertTrue(listed.version() != null);

        // The old release's upsert replaces the content and its hash and never touches
        // the version column.
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE rag_ingested_files SET content_hash = 'replaced-by-an-old-node', content = '\\x00'::bytea");
        }

        assertFalse(store.deleteVersion(SOURCE, listed));
        assertTrue(store.find(SOURCE, listed.fileId()).isPresent());
    }

    private static void clearVersions() throws Exception {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE rag_ingested_files SET version = NULL");
        }
    }
}
