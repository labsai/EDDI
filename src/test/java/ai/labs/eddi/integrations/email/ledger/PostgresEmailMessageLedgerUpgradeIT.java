/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.email.ledger;

import ai.labs.eddi.datastore.postgres.PostgresTestBase;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Direction;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.Kind;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.LedgerEntry;
import ai.labs.eddi.integrations.email.ledger.IEmailMessageLedger.State;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A ledger table written before {@code thread_key} existed: the store adds the
 * column on first use, keeps the old rows, and counts new rows by thread before
 * its index exists; the index is then built {@code CONCURRENTLY}, outside the
 * schema setup, and ends valid.
 */
class PostgresEmailMessageLedgerUpgradeIT extends PostgresTestBase {

    /** The table as it shipped before the thread key. */
    private static final String PRE_UPGRADE_TABLE = """
            CREATE TABLE email_message_ledger (
                id VARCHAR(64) PRIMARY KEY,
                integration_id VARCHAR(255) NOT NULL,
                kind VARCHAR(16) NOT NULL,
                direction VARCHAR(8) NOT NULL,
                message_id VARCHAR(512) NOT NULL,
                conversation_id VARCHAR(255),
                source_ref VARCHAR(255),
                idempotency_key VARCHAR(255) NOT NULL,
                recipient VARCHAR(320),
                state VARCHAR(32) NOT NULL,
                attempts INTEGER NOT NULL DEFAULT 0,
                next_attempt_at TIMESTAMP,
                claim_token VARCHAR(64),
                provider_id VARCHAR(255),
                last_error VARCHAR(512),
                created_at TIMESTAMP NOT NULL,
                updated_at TIMESTAMP,
                expires_at TIMESTAMP NOT NULL,
                CONSTRAINT uq_email_ledger_idempotency UNIQUE (idempotency_key),
                CONSTRAINT uq_email_ledger_message UNIQUE (integration_id, direction, message_id)
            )
            """;

    @Test
    @DisplayName("a pre-upgrade table gains thread_key, keeps its rows, counts by thread before its index exists, then builds the index valid")
    void upgradesInPlace() throws Exception {
        DataSource dataSource = createDataSource();
        Instant now = Instant.now();
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE IF EXISTS " + PostgresEmailMessageLedger.TABLE);
            statement.execute(PRE_UPGRADE_TABLE);
            statement.execute("DROP TABLE IF EXISTS email_reply_recipients");
            statement.execute("CREATE TABLE email_reply_recipients (row_id VARCHAR(64) NOT NULL, integration_id VARCHAR(255) NOT NULL, "
                    + "conversation_id VARCHAR(255), address VARCHAR(320) NOT NULL, role VARCHAR(8) NOT NULL, position INTEGER NOT NULL DEFAULT 0, "
                    + "created_at TIMESTAMP NOT NULL, expires_at TIMESTAMP NOT NULL, PRIMARY KEY (row_id, address))");
            statement.execute("INSERT INTO email_reply_recipients (row_id, integration_id, address, role, created_at, expires_at) VALUES "
                    + "('old-1', 'int-1', 'alice@supplier.com', 'TO', now(), now() + interval '30 days')");
            Timestamp created = Timestamp.from(now.minus(Duration.ofMinutes(5)));
            Timestamp expires = Timestamp.from(now.plus(Duration.ofDays(30)));
            statement.execute("INSERT INTO email_message_ledger (id, integration_id, kind, direction, message_id, idempotency_key, recipient,"
                    + " state, attempts, created_at, expires_at) VALUES ('old-1', 'int-1', 'REPLY', 'OUT', '<old@contoso.com>', 'k-old',"
                    + " 'alice@supplier.com', 'SENT', 1, '" + created + "', '" + expires + "')");
        }

        var store = new PostgresEmailMessageLedger(createDataSourceInstance());
        // The background build is held back: the ledger must work before the index
        // exists, and the schema setup itself must not build it.
        List<Runnable> launched = new ArrayList<>();
        store.indexBuildLauncher = launched::add;
        assertTrue(store.insertIfAbsent(new LedgerEntry("new-1", "int-1", Kind.REPLY, Direction.OUT, "<new@contoso.com>", "conv-1", null, "k-new",
                "alice@supplier.com", State.SENT, 1, null, null, null, null, now, now, now.plus(Duration.ofDays(30)), "t-1")));

        assertNull(store.findById("old-1").orElseThrow().threadKey(), "a row written before the column has no key");
        assertNull(store.findReplyRecipients("old-1").get(0).pendingBounce(), "nor does a recipient written before its column wait for anything");
        assertTrue(store.notePendingBounce("old-1", "alice@supplier.com", "5.1.1"));
        assertEquals(1, store.findPendingBounces(List.of("old-1")).size());
        assertEquals("t-1", store.findById("new-1").orElseThrow().threadKey());
        assertEquals(1, store.countByThreadSince("int-1", "t-1", Kind.REPLY, now.minus(Duration.ofHours(1))));
        assertEquals(1, launched.size(), "the schema setup hands the late index build to the launcher once");
        try (Connection connection = dataSource.getConnection()) {
            assertNull(PostgresEmailMessageLedger.isIndexValid(connection, "idx_email_ledger_thread"),
                    "the schema setup does not build the thread index itself");
        }

        store.buildLateIndexes();

        try (Connection connection = dataSource.getConnection()) {
            assertEquals(Boolean.TRUE, PostgresEmailMessageLedger.isIndexValid(connection, "idx_email_ledger_thread"),
                    "the thread index is built and valid");
        }
        store.buildLateIndexes(); // a second build, as on the next start, is a no-op
        assertEquals(1, store.countByThreadSince("int-1", "t-1", Kind.REPLY, now.minus(Duration.ofHours(1))));
    }
}
