/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.modules.llm.impl;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import javax.sql.DataSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A real pool against a real server that drops its connections, as a restart or
 * a failover does: every later borrow must work at once.
 * <p>
 * Needs Docker; CI runs it (it is an {@code *IT}, outside the unit-test run).
 */
@Testcontainers
@DisplayName("pgvector pools after the server dropped their connections (Testcontainers)")
class PgVectorConnectionRecoveryIT {

    private static final int POOL_SIZE = 3;

    @Container
    static final PostgreSQLContainer PG = new PostgreSQLContainer(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    private final PgVectorConnectionPools pools = new PgVectorConnectionPools();

    @AfterEach
    void closePools() {
        pools.closeAll();
    }

    private DataSource pool() {
        return pools.get(PG.getHost(), PG.getMappedPort(5432), PG.getDatabaseName(), PG.getUsername(), PG.getPassword(), POOL_SIZE);
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (Statement s = connection.createStatement(); ResultSet rs = s.executeQuery("SELECT pg_backend_pid()")) {
            rs.next();
            return rs.getInt(1);
        }
    }

    /**
     * Ends these backends and waits until they are gone: without the wait a check
     * could still succeed on a connection that dies right after it.
     */
    private static void terminate(List<Integer> pids) throws SQLException {
        try (Connection admin = DriverManager.getConnection(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
                PreparedStatement s = admin.prepareStatement("SELECT pg_terminate_backend(?, 10000)")) {
            for (int pid : pids) {
                s.setInt(1, pid);
                try (ResultSet rs = s.executeQuery()) {
                    rs.next();
                    assertTrue(rs.getBoolean(1), "backend " + pid + " must be gone for this test to mean anything");
                }
            }
        }
    }

    @Test
    @DisplayName("idle connections the server closed are replaced, not lent")
    void idleConnectionsAreReplaced() throws Exception {
        DataSource pool = pool();
        List<Connection> borrowed = new ArrayList<>();
        List<Integer> pids = new ArrayList<>();
        for (int i = 0; i < POOL_SIZE; i++) {
            Connection connection = pool.getConnection();
            pids.add(backendPid(connection));
            borrowed.add(connection);
        }
        for (Connection connection : borrowed) {
            connection.close();
        }
        assertEquals(POOL_SIZE, Set.copyOf(pids).size());
        terminate(pids);

        for (int i = 0; i < 2 * POOL_SIZE; i++) {
            try (Connection connection = pool.getConnection()) {
                backendPid(connection);
            }
        }
    }

    @Test
    @DisplayName("a connection that dies while it is borrowed fails that caller only")
    void borrowedConnectionFailsOnce() throws Exception {
        DataSource pool = pool();
        try (Connection connection = pool.getConnection()) {
            terminate(List.of(backendPid(connection)));
            assertThrows(SQLException.class, () -> backendPid(connection));
        }

        try (Connection connection = pool.getConnection()) {
            backendPid(connection);
        }
    }
}
