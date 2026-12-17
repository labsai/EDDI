/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatastoreTypeGuardTest {

    @Test
    void consistentConfigurationsStart() {
        assertDoesNotThrow(() -> DatastoreTypeGuard.check("mongodb", false));
        assertDoesNotThrow(() -> DatastoreTypeGuard.check(null, false));
        assertDoesNotThrow(() -> DatastoreTypeGuard.check("postgres", true));
    }

    @Test
    void aSpellingOfPostgresThatUsedToSelectMongoStopsTheStartup() {
        assertThrows(IllegalArgumentException.class, () -> DatastoreTypeGuard.check("Postgres", true));
        assertThrows(IllegalArgumentException.class, () -> DatastoreTypeGuard.check("postgresql", false));
    }

    @Test
    void anUnknownTypeStopsTheStartup() {
        assertThrows(IllegalArgumentException.class, () -> DatastoreTypeGuard.check("postgre", false));
        assertThrows(IllegalArgumentException.class, () -> DatastoreTypeGuard.check("postgre", true));
    }

    /**
     * What .env.example shipped to docker-compose.postgres-only.yml: the profile
     * says postgres, the variable says mongodb.
     */
    @Test
    void thePostgresProfileWithAMongoTypeStopsTheStartup() {
        var failure = assertThrows(IllegalStateException.class, () -> DatastoreTypeGuard.check("mongodb", true));
        assertTrue(failure.getMessage().contains("EDDI_DATASTORE_TYPE"), failure.getMessage());
        assertThrows(IllegalStateException.class, () -> DatastoreTypeGuard.check(null, true));
    }

    /**
     * The postgres-only compose file must not override an operator's datastore
     * type: a literal "postgres" there switched a deployment whose .env says
     * mongodb to an empty PostgreSQL. Read from the environment, the conflict
     * reaches the guard above and stops the startup instead.
     */
    @Test
    void thePostgresOnlyComposeFileDoesNotOverrideTheOperatorsType() throws IOException {
        String compose = Files.readString(Path.of("docker-compose.postgres-only.yml"));
        assertTrue(compose.contains("EDDI_DATASTORE_TYPE: \"${EDDI_DATASTORE_TYPE:-postgres}\""), "docker-compose.postgres-only.yml");
        assertFalse(compose.contains("EDDI_DATASTORE_TYPE: \"postgres\""), "docker-compose.postgres-only.yml");
        assertTrue(compose.contains("QUARKUS_PROFILE: \"${QUARKUS_PROFILE:-postgres}\""), "docker-compose.postgres-only.yml");
    }
}
