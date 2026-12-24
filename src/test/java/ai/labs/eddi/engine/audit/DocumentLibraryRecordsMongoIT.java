/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.audit;

import ai.labs.eddi.datastore.mongo.MongoTestBase;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

@DisplayName("Team library records are listed and verified on MongoDB")
class DocumentLibraryRecordsMongoIT extends MongoTestBase {

    @TempDir
    Path tempDir;

    @Test
    void listFilterVerify() throws Exception {
        DocumentLibraryRecordsRoundTrip.run(new AuditStore(getDatabase()), tempDir);
    }
}
