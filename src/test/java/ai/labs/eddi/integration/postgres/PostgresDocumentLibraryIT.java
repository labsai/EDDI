/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.DocumentLibraryIT;
import ai.labs.eddi.integration.PostgresDocumentLibraryTestProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * Runs the document library tests against PostgreSQL.
 */
@QuarkusTest
@TestProfile(PostgresDocumentLibraryTestProfile.class)
class PostgresDocumentLibraryIT extends DocumentLibraryIT {
}
