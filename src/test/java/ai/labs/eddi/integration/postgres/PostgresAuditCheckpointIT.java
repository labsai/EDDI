/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.AuditCheckpointIT;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/** {@link AuditCheckpointIT} on PostgreSQL. */
@QuarkusTest
@TestProfile(PostgresAuditCheckpointTestProfile.class)
class PostgresAuditCheckpointIT extends AuditCheckpointIT {
}
