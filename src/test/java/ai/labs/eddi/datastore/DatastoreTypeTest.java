/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DatastoreTypeTest {

    @Test
    void exactlyPostgresSelectsPostgres() {
        assertEquals(DatastoreType.POSTGRES, DatastoreType.parse("postgres"));
        assertTrue(DatastoreType.isPostgres("postgres"));
    }

    /**
     * Every one of these selected MongoDB before the type was parsed (the readers
     * compared with "postgres".equals). Selecting PostgreSQL for them now would
     * move a running deployment to another database on upgrade; refusing them keeps
     * every configuration that started before on the store it used.
     */
    @ParameterizedTest
    @ValueSource(strings = {"Postgres", "POSTGRES", " postgres ", "postgres\n", "postgresql", "PostgreSQL", "\tpostgresql\n"})
    void otherSpellingsOfPostgresAreRefusedBecauseTheySelectedMongoBefore(String raw) {
        var failure = assertThrows(IllegalArgumentException.class, () -> DatastoreType.parse(raw));
        assertTrue(failure.getMessage().contains("'" + raw + "'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("MongoDB") && failure.getMessage().contains("exactly 'postgres'"), failure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> DatastoreType.isPostgres(raw));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mongodb", "MongoDB", " MONGODB "})
    void mongoSpellings(String raw) {
        assertEquals(DatastoreType.MONGODB, DatastoreType.parse(raw));
        assertFalse(DatastoreType.isPostgres(raw));
    }

    @Test
    void unsetAndBlankMeanTheDefault() {
        assertEquals(DatastoreType.MONGODB, DatastoreType.parse(null));
        assertEquals(DatastoreType.MONGODB, DatastoreType.parse(""));
        assertEquals(DatastoreType.MONGODB, DatastoreType.parse("   "));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mongo", "pg", "postgre", "postgres-sql", "mysql", "redis", "postgres,mongodb", "true"})
    void anythingElseIsRefusedWithAMessageThatNamesTheAcceptedValues(String raw) {
        var failure = assertThrows(IllegalArgumentException.class, () -> DatastoreType.parse(raw));
        assertTrue(failure.getMessage().contains("'" + raw + "'"), failure.getMessage());
        assertTrue(failure.getMessage().contains("mongodb") && failure.getMessage().contains("postgres"), failure.getMessage());
        assertThrows(IllegalArgumentException.class, () -> DatastoreType.isPostgres(raw));
    }
}
