/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.integrations.teams.feedback;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.getUtc;
import static ai.labs.eddi.datastore.postgres.PostgresTimestamps.setUtc;

/**
 * PostgreSQL {@link ITeamsReplyStore}: table {@code teams_replies}, primary key
 * (app_id, conversation_id, message_id). Expiry is compared on this JVM's
 * clock, which wrote it; {@link #deleteExpired} is the retention sweep.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresTeamsReplyStore implements ITeamsReplyStore {

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS teams_replies (
                app_id VARCHAR(64) NOT NULL,
                conversation_id VARCHAR(512) NOT NULL,
                message_id VARCHAR(256) NOT NULL,
                eddi_conversation_id VARCHAR(64) NOT NULL,
                step_index INTEGER NOT NULL,
                user_id VARCHAR(256) NOT NULL,
                expires_at TIMESTAMP NOT NULL,
                PRIMARY KEY (app_id, conversation_id, message_id)
            )
            """;

    private static final String CREATE_USER_INDEX = "CREATE INDEX IF NOT EXISTS idx_teams_reply_user ON teams_replies (user_id)";
    private static final String CREATE_EXPIRY_INDEX = "CREATE INDEX IF NOT EXISTS idx_teams_reply_expires ON teams_replies (expires_at)";

    private static final String CREATE_CONVERSATION_INDEX = "CREATE INDEX IF NOT EXISTS idx_teams_reply_eddi_conversation ON teams_replies (eddi_conversation_id)";

    static final String UPSERT = """
            INSERT INTO teams_replies
                (app_id, conversation_id, message_id, eddi_conversation_id, step_index, user_id, expires_at)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (app_id, conversation_id, message_id) DO UPDATE SET
                eddi_conversation_id = EXCLUDED.eddi_conversation_id,
                step_index = EXCLUDED.step_index,
                user_id = EXCLUDED.user_id,
                expires_at = EXCLUDED.expires_at
            """;

    private static final String COLUMNS = "app_id, conversation_id, message_id, eddi_conversation_id, step_index, user_id, expires_at";

    /** One live row: an expired row never answers, swept or not. */
    static final String FIND = "SELECT " + COLUMNS
            + " FROM teams_replies WHERE app_id = ? AND conversation_id = ? AND message_id = ? AND expires_at > ?";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresTeamsReplyStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void createSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresTeamsReplyStore", statement -> {
                statement.execute(CREATE_TABLE);
                statement.execute(CREATE_USER_INDEX);
                statement.execute(CREATE_EXPIRY_INDEX);
                statement.execute(CREATE_CONVERSATION_INDEX);
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to create the teams_replies schema", e);
        }
    }

    @Override
    public void put(TeamsReply reply) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(UPSERT)) {
            statement.setString(1, reply.appId());
            statement.setString(2, reply.conversationId());
            statement.setString(3, reply.messageId());
            statement.setString(4, reply.eddiConversationId());
            statement.setInt(5, reply.stepIndex());
            statement.setString(6, reply.userId());
            setUtc(statement, 7, reply.expiresAt());
            statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not store the Teams reply", e);
        }
    }

    @Override
    public Optional<TeamsReply> find(String appId, String conversationId, String messageId) {
        createSchema();
        String sql = FIND;
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, appId);
            statement.setString(2, conversationId);
            statement.setString(3, messageId);
            setUtc(statement, 4, Instant.now());
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(toReply(rows)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the Teams reply", e);
        }
    }

    @Override
    public List<TeamsReply> findByUser(String userId) {
        List<TeamsReply> result = new ArrayList<>();
        if (userId == null) {
            return result;
        }
        createSchema();
        String sql = "SELECT " + COLUMNS + " FROM teams_replies WHERE user_id = ?";
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, userId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    result.add(toReply(rows));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the Teams replies", e);
        }
    }

    @Override
    public long deleteByUser(String userId) {
        return userId == null ? 0 : delete("DELETE FROM teams_replies WHERE user_id = ?", userId);
    }

    @Override
    public long countByUser(String userId) {
        return userId == null ? 0 : count("SELECT count(*) FROM teams_replies WHERE user_id = ?", userId);
    }

    @Override
    public void deleteMessage(String eddiConversationId, String messageId) {
        delete("DELETE FROM teams_replies WHERE eddi_conversation_id = ? AND message_id = ?", eddiConversationId, messageId);
    }

    @Override
    public long deleteByConversation(String eddiConversationId) {
        return delete("DELETE FROM teams_replies WHERE eddi_conversation_id = ?", eddiConversationId);
    }

    @Override
    public long countByConversation(String eddiConversationId) {
        return count("SELECT count(*) FROM teams_replies WHERE eddi_conversation_id = ?", eddiConversationId);
    }

    private long delete(String sql, String... parameters) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setString(i + 1, parameters[i]);
            }
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not delete the Teams replies", e);
        }
    }

    private long count(String sql, String parameter) {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection(); PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, parameter);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not count the Teams replies", e);
        }
    }

    @Override
    public long deleteExpired() {
        createSchema();
        try (Connection connection = dataSourceInstance.get().getConnection();
                PreparedStatement statement = connection.prepareStatement("DELETE FROM teams_replies WHERE expires_at <= ?")) {
            setUtc(statement, 1, Instant.now());
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not delete the expired Teams replies", e);
        }
    }

    private static TeamsReply toReply(ResultSet rows) throws SQLException {
        Instant expires = getUtc(rows, "expires_at");
        return new TeamsReply(rows.getString("app_id"), rows.getString("conversation_id"), rows.getString("message_id"),
                rows.getString("eddi_conversation_id"), rows.getInt("step_index"), rows.getString("user_id"),
                expires != null ? expires : Instant.EPOCH);
    }
}
