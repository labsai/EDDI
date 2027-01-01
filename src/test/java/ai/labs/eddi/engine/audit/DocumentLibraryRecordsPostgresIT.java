/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.datastore.postgres.PostgresAuditStore;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

@DisplayName("Team library records are listed and verified on PostgreSQL")
class DocumentLibraryRecordsPostgresIT extends PostgresTestBase {

    @TempDir
    Path tempDir;

    @Test
    void listFilterVerify() throws Exception {
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        DocumentLibraryRecordsRoundTrip.run(new PostgresAuditStore(createDataSourceInstance(), json), tempDir);
    }
}
