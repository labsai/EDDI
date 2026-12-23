/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.engine.org;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * For mocked JDBC tests of a store that calls {@link OrgSql#ensureOrgColumn}:
 * answers its catalog probe so the column reads as present and no
 * {@code ALTER TABLE} runs.
 */
public final class OrgSqlMocks {

    private OrgSqlMocks() {
    }

    /**
     * Stub after the test's own {@code prepareStatement(anyString())}: the probe's
     * SQL then gets its own statement, and the store's statements keep the test's.
     */
    public static void answerOrgColumnPresent(Connection connection) throws SQLException {
        PreparedStatement probe = mock(PreparedStatement.class);
        ResultSet present = mock(ResultSet.class);
        lenient().when(present.next()).thenReturn(true);
        lenient().when(probe.executeQuery()).thenReturn(present);
        lenient().when(connection.prepareStatement(contains("pg_attribute"))).thenReturn(probe);
    }
}
