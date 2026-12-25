/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integration.postgres;

import ai.labs.eddi.integration.AttachmentOutageIT;
import ai.labs.eddi.integration.PostgresIntegrationTestProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/** Runs the attachment outage tests against PostgreSQL. */
@QuarkusTest
@TestProfile(PostgresIntegrationTestProfile.class)
class PostgresAttachmentOutageIT extends AttachmentOutageIT {

    @Inject
    DataSource dataSource;

    @Override
    protected void takeFilesAway() {
        execute("ALTER TABLE attachments RENAME TO attachments_away");
    }

    @Override
    protected void bringFilesBack() {
        execute("ALTER TABLE attachments_away RENAME TO attachments");
    }

    @Override
    protected void takeConversationsAway() {
        execute("ALTER TABLE resources RENAME TO resources_away");
    }

    @Override
    protected void bringConversationsBack() {
        execute("ALTER TABLE resources_away RENAME TO resources");
    }

    private void execute(String sql) {
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute(sql);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
    }
}
