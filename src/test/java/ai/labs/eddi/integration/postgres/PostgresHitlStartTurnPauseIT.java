/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.HitlStartTurnPauseIT;
import ai.labs.eddi.integration.PostgresIntegrationTestProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;

/**
 * Runs the start-turn pause tests against PostgreSQL, whose conversation ids
 * are UUIDs created by its own insert.
 */
@QuarkusTest
@TestProfile(PostgresIntegrationTestProfile.class)
class PostgresHitlStartTurnPauseIT extends HitlStartTurnPauseIT {
}
