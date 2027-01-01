/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.documents.job.DocumentJob.State;
import ai.labs.eddi.engine.documents.job.DocumentJobStoreContract;
import ai.labs.eddi.engine.documents.job.IDocumentJobStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresDocumentJobStore} against a real PostgreSQL (Testcontainers):
 * the shared {@link DocumentJobStoreContract} (idempotent create, a claim won
 * by exactly one of concurrent claimers, fenced heartbeats, stale recovery,
 * erasure) plus the schema.
 */
@DisplayName("PostgresDocumentJobStore")
class PostgresDocumentJobStoreIT extends PostgresTestBase implements DocumentJobStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private IDocumentJobStore store;

    @BeforeEach
    void setUp() {
        store = new PostgresDocumentJobStore(createDataSourceInstance());
    }

    @Override
    public IDocumentJobStore store() {
        return store;
    }

    @Test
    void createsTheUniqueKeyAndTheLookupIndexes() throws Exception {
        store.count(State.QUEUED); // creates the schema
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = 'document_jobs'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertTrue(indexes.containsAll(List.of("document_jobs_pkey", "uq_document_jobs_key", "idx_document_jobs_state_created",
                "idx_document_jobs_running", "idx_document_jobs_claimed", "idx_document_jobs_root", "idx_document_jobs_user",
                "idx_document_jobs_requester", "uq_document_jobs_user_place", "uq_document_jobs_team_place")), indexes.toString());
    }

    @Test
    @DisplayName("a job this release cannot read is passed over by a page, which still leads to the next one")
    void pagesOverUnreadableJobs() throws Exception {
        DocumentJobStoreContract.pagesOverUnreadableJobs(store, "owner_scope", PostgresDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("a sweep passes over jobs this release cannot read and leaves them as they are")
    void sweepsPastUnreadableJobs() throws Exception {
        DocumentJobStoreContract.sweepsPastUnreadableJobs(store, "owner_scope", PostgresDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("the cleanup of a deleted root leaves the jobs this release cannot read")
    void deletesOnlyReadableJobs() throws Exception {
        DocumentJobStoreContract.deletesOnlyReadableJobs(store, "owner_scope", PostgresDocumentJobStoreIT::writeRaw);
    }

    @Test
    @DisplayName("a job that leaves RUNNING gives up its places, so an older instance can run it again")
    void leavingRunningGivesUpThePlaces() throws Exception {
        DocumentJobStoreContract.leavingRunningGivesUpThePlaces(store, PostgresDocumentJobStoreIT::writeRaw);
    }

    private static void writeRaw(String id, String column, String value) throws SQLException {
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement ps = conn.prepareStatement("UPDATE document_jobs SET " + column + " = ? WHERE id = ?")) {
            ps.setString(1, value);
            ps.setString(2, id);
            assertEquals(1, ps.executeUpdate());
        }
    }
}
