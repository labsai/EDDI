/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.agents;

import ai.labs.eddi.datastore.postgres.PostgresAuditStore;
import ai.labs.eddi.datastore.postgres.PostgresResourceStorageFactory;
import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.datastore.serialization.JsonSerialization;
import ai.labs.eddi.datastore.serialization.SerializationCustomizer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AgentSigningPersistence} against a real PostgreSQL: the agent, the
 * group conversation and the audit ledger are read back from the database
 * before anything is verified, and the storage a signature of each algorithm
 * takes is measured there.
 */
@DisplayName("Agent signing through PostgreSQL")
class PostgresAgentSigningPersistenceIT extends PostgresTestBase {

    private DataSource dataSource;
    private AgentSigningPersistence scenarios;

    @BeforeEach
    void setUp() throws Exception {
        dataSource = createDataSource();
        var json = new JsonSerialization(SerializationCustomizer.configureObjectMapper(new ObjectMapper(), false));
        var dataSources = createDataSourceInstance();
        scenarios = new AgentSigningPersistence(new PostgresResourceStorageFactory(dataSources, json), null,
                new PostgresAuditStore(dataSources, json),
                new PostgresSizes(dataSource));
    }

    /**
     * Row bytes as PostgreSQL stores them ({@code pg_column_size}, after its own
     * compression of large values) and the bytes of the same data as text.
     */
    private static final class PostgresSizes implements AgentSigningPersistence.SizeProbe {

        private final DataSource dataSource;

        private PostgresSizes(DataSource dataSource) {
            this.dataSource = dataSource;
        }

        @Override
        public String database() {
            return "postgresql";
        }

        @Override
        public void clear() throws SQLException {
            // One at a time: a table a store has not created yet is simply empty.
            for (String table : new String[]{"resources", "resources_history", "audit_ledger"}) {
                try {
                    truncateTables(dataSource, table);
                } catch (SQLException e) {
                    if (!"42P01".equals(e.getSQLState())) {
                        throw e;
                    }
                }
            }
        }

        @Override
        public long[] groupConversationBytes() throws SQLException {
            return resourceBytes("groupconversations");
        }

        @Override
        public long[] agentBytes() throws SQLException {
            return resourceBytes("agents");
        }

        @Override
        public long[] auditBytes() throws SQLException {
            return query("SELECT COALESCE(SUM(pg_column_size(t.*)), 0), COALESCE(SUM(octet_length(t::text)), 0) FROM audit_ledger t", null);
        }

        private long[] resourceBytes(String collection) throws SQLException {
            return query("SELECT COALESCE(SUM(pg_column_size(t.*)), 0), COALESCE(SUM(octet_length(t.data::text)), 0) FROM resources t"
                    + " WHERE t.collection_name = ?", collection);
        }

        private long[] query(String sql, String parameter) throws SQLException {
            try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
                if (parameter != null) {
                    statement.setString(1, parameter);
                }
                try (ResultSet result = statement.executeQuery()) {
                    result.next();
                    return new long[]{result.getLong(1), result.getLong(2)};
                }
            }
        }
    }

    @Test
    @DisplayName("an agent's algorithm, superseded state and minimum algorithm survive a store and a load")
    void agentFieldsRoundTrip() throws Exception {
        scenarios.agentFieldsRoundTrip();
    }

    @Test
    @DisplayName("signed transcript entries of every algorithm verify after a load, and a stored supersession or minimum withholds them")
    void groupTranscriptRoundTripAndKeyStanding() throws Exception {
        scenarios.groupTranscriptRoundTripAndKeyStanding();
    }

    @Test
    @DisplayName("signed audit rows of every algorithm verify after a load, and a stored supersession makes them legacy")
    void auditRowsRoundTripAndKeyStanding() throws Exception {
        scenarios.auditRowsRoundTripAndKeyStanding();
    }

    @Test
    @DisplayName("measures what a signature of each algorithm costs in a transcript, an audit row and an agent document")
    void measuresStorage() throws Exception {
        Map<String, long[]> report = scenarios.measureStorage();

        assertTrue(report.get("audit row, ML-DSA-87")[1] > report.get("audit row, unsigned")[1] + 6172,
                "an ML-DSA-87 audit row carries its 6,172-character signature");
        assertEquals(8, report.keySet().stream().filter(what -> what.startsWith("transcript entry") || what.startsWith("audit row")).count());
    }

    /** The audit signature column has no length limit to overflow. */
    @Test
    @DisplayName("the agent_signature column is TEXT")
    void theSignatureColumnIsUnbounded() throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement("SELECT data_type, character_maximum_length FROM"
                        + " information_schema.columns WHERE table_name = 'audit_ledger' AND column_name = 'agent_signature'");
                ResultSet result = statement.executeQuery()) {
            assertTrue(result.next(), "the column exists");
            assertEquals("text", result.getString(1));
            assertEquals(0, result.getInt(2), "no maximum length");
        }
    }

    @Test
    @DisplayName("a transcript of 1,500 ML-DSA-87-signed entries stores and loads")
    void aLongMlDsa87TranscriptStoresAndLoads() throws Exception {
        scenarios.aLongMlDsa87TranscriptStoresAndLoads(1_500);
    }
}
