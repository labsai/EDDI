/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.AgentSigningKeyIT;
import ai.labs.eddi.integration.PostgresIntegrationTestProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * Runs the signing-key endpoint tests against PostgreSQL: the key algorithm,
 * the superseded state and the minimum signature algorithm go through the JSONB
 * resource store instead of MongoDB.
 */
@QuarkusTest
@TestProfile(PostgresIntegrationTestProfile.class)
class PostgresAgentSigningKeyIT extends AgentSigningKeyIT {
}
