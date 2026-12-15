/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.health.postgres;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("PostgresHealthOutcomeStore — SQL shape")
class PostgresHealthOutcomeStoreTest {

    @Test
    @DisplayName("the refs column check looks at the health_outcomes the search path resolves, not a namesake in another schema")
    void refsColumnOnResolvedTable() {
        String sql = PostgresHealthOutcomeStore.HAS_REFS_COLUMN;
        assertTrue(sql.contains("attrelid = to_regclass('health_outcomes')"), sql);
        assertTrue(sql.contains("NOT attisdropped"), sql);
        assertFalse(sql.contains("information_schema"), sql);
    }

    @Test
    @DisplayName("findByRefs picks each conversation's first carrying session before the start bound and the cap")
    void byRefsPicksTheSettingSession() {
        String sql = PostgresHealthOutcomeStore.BY_REFS;
        assertTrue(sql.contains("SELECT DISTINCT ON (conversation_id) conversation_id, session_no"), sql);
        assertTrue(sql.indexOf("ORDER BY conversation_id, session_no") < sql.indexOf("started_at_ms <= ?"), sql);
        assertTrue(sql.endsWith("LIMIT ?"), sql);
    }
}
