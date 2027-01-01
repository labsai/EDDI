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

@DisplayName("A signature retained by an erasure verifies after a MongoDB round trip")
class AuditRetainedSignatureMongoIT extends MongoTestBase {

    @TempDir
    Path tempDir;

    @Test
    void eraseStoreReadVerify() throws Exception {
        RetainedSignatureRoundTrip.run(new AuditStore(getDatabase()), tempDir);
    }
}
