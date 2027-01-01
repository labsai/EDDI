/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreContract;
import ai.labs.eddi.engine.documents.spend.DocumentSpendStoreException;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore;
import ai.labs.eddi.engine.documents.spend.IDocumentSpendStore.SubjectKind;
import ai.labs.eddi.engine.documents.spend.PostgresDocumentSpendStore;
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
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link PostgresDocumentSpendStore} against a real PostgreSQL
 * (Testcontainers): the shared {@link DocumentSpendStoreContract} (atomic
 * increments under concurrency, retention, erasure) plus the schema.
 */
@DisplayName("PostgresDocumentSpendStore")
class PostgresDocumentSpendStoreIT extends PostgresTestBase implements DocumentSpendStoreContract {

    private static final DataSource DATA_SOURCE = createDataSource();

    private IDocumentSpendStore store;

    @BeforeEach
    void setUp() {
        store = new PostgresDocumentSpendStore(createDataSourceInstance());
    }

    @Override
    public IDocumentSpendStore store() {
        return store;
    }

    @Test
    @DisplayName("a charge whose removal failed while deleting the empty bucket is finished by a retry, and taken off once")
    void removalIsRetrySafe() {
        String user = DocumentSpendStoreContract.fresh("user-");
        String other = DocumentSpendStoreContract.fresh("user-");
        String charge = DocumentSpendStoreContract.fresh("charge-");
        store.addOnce(charge, SubjectKind.USER, user, TODAY, 1.0, TODAY - 34);
        store.addOnce(DocumentSpendStoreContract.fresh("charge-"), SubjectKind.USER, other, TODAY, 2.0, TODAY - 34);
        IDocumentSpendStore failing = failingFirstDeletion();

        assertThrows(DocumentSpendStoreException.class, () -> failing.removeUserCharge(charge, TODAY, 1.0));
        failing.removeUserCharge(charge, TODAY, 1.0);

        assertTrue(store.findBySubject(SubjectKind.USER, user, 1).isEmpty(), "no empty bucket is left with the user's id");
        assertEquals(2.0, store.spent(SubjectKind.USER, other, TODAY), 1e-12);
    }

    private static IDocumentSpendStore failingFirstDeletion() {
        AtomicBoolean failed = new AtomicBoolean();
        return new PostgresDocumentSpendStore(instanceOf(HookedDataSource.beforeUpdate(DATA_SOURCE, sql -> {
            if (sql.startsWith("DELETE FROM document_spend_days") && failed.compareAndSet(false, true)) {
                throw new SQLException("connection lost");
            }
        })));
    }

    @Test
    void onlyAChargeWithAnIdIsRemembered() throws Exception {
        String root = DocumentSpendStoreContract.fresh("root-");
        store.add(SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        store.addOnce("charge-1", SubjectKind.DOCUMENT, root, TODAY, 0.0, TODAY - 34);
        try (Connection conn = DATA_SOURCE.getConnection();
                PreparedStatement count = conn.prepareStatement("SELECT count(*) FROM document_spend_charges WHERE subject = ?")) {
            count.setString(1, root);
            try (ResultSet rs = count.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong(1));
            }
        }
    }

    @Test
    void createsTheKeyAndTheDayIndex() throws Exception {
        store.spent(SubjectKind.USER, "schema-probe", TODAY); // creates the schema
        List<String> indexes = new ArrayList<>();
        try (Connection conn = DATA_SOURCE.getConnection();
                Statement stmt = conn.createStatement();
                ResultSet rs = stmt.executeQuery("SELECT indexname FROM pg_indexes WHERE tablename = 'document_spend_days'")) {
            while (rs.next()) {
                indexes.add(rs.getString(1));
            }
        }
        assertTrue(indexes.containsAll(List.of("document_spend_days_pkey", "idx_document_spend_day")), indexes.toString());
    }
}
