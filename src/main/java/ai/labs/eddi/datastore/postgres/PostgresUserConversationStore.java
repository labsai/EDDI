/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.org.OrgSql;
import ai.labs.eddi.engine.triggermanagement.IUserConversationStore;
import ai.labs.eddi.datastore.IResourceStore;
import ai.labs.eddi.datastore.serialization.IJsonSerialization;
import ai.labs.eddi.engine.triggermanagement.model.UserConversation;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

import static ai.labs.eddi.utils.LogSanitizer.sanitize;

/**
 * PostgreSQL implementation of {@link IUserConversationStore}.
 */
@ApplicationScoped
@DefaultBean
public class PostgresUserConversationStore implements IUserConversationStore {

    private static final Logger LOGGER = Logger.getLogger(PostgresUserConversationStore.class);

    /** Postgres SQLSTATE for a unique violation. */
    static final String UNIQUE_VIOLATION = "23505";

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS user_conversations (
                intent VARCHAR(255) NOT NULL,
                user_id VARCHAR(255) NOT NULL,
                data JSONB NOT NULL,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                PRIMARY KEY (intent, user_id)
            )
            """;

    // Backs readUserConversationByConversationId — the reverse lookup used after a
    // HITL resume to find the originating Slack thread. Without this, every such
    // lookup is a full-table JSONB scan (parity with the Mongo store's index).
    private static final String CREATE_INDEX_CONVERSATION_ID = "CREATE INDEX IF NOT EXISTS idx_user_conv_conversation_id "
            + "ON user_conversations ((data->>'conversationId'))";

    private final Instance<DataSource> dataSourceInstance;
    private final IJsonSerialization jsonSerialization;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresUserConversationStore(Instance<DataSource> dataSourceInstance, IJsonSerialization jsonSerialization) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
        this.jsonSerialization = jsonSerialization;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresUserConversationStore", (conn, stmt) -> {
                stmt.execute(CREATE_TABLE);
                PostgresSchema.ensureIndex(conn, stmt, "user_conversations", CREATE_INDEX_CONVERSATION_ID);
                OrgSql.ensureOrgColumn(conn, "user_conversations");
            });
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize user_conversations table", e);
        }
    }

    @Override
    public UserConversation readUserConversation(String intent, String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM user_conversations WHERE intent = ? AND user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            ps.setString(2, userId);
            org.bind(ps, 3);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return jsonSerialization.deserialize(rs.getString("data"), UserConversation.class);
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        return null;
    }

    @Override
    public UserConversation readUserConversationByConversationId(String conversationId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // Reverse lookup on the JSONB payload — conversationId lives inside the
        // serialized UserConversation (no dedicated column). LIMIT 1: a
        // conversationId maps to at most one mapping (parity with Mongo).
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM user_conversations WHERE data->>'conversationId' = ?" + org.sql() + " LIMIT 1";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, conversationId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return jsonSerialization.deserialize(rs.getString("data"), UserConversation.class);
                }
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
        return null;
    }

    @Override
    public void createUserConversation(UserConversation userConversation)
            throws IResourceStore.ResourceStoreException, IResourceStore.ResourceAlreadyExistsException {
        ensureSchema();

        // Check if already exists
        UserConversation existing = readUserConversation(userConversation.getIntent(), userConversation.getUserId());
        if (existing != null) {
            throw new IResourceStore.ResourceAlreadyExistsException(
                    String.format("UserConversation with intent=%s does already exist", userConversation.getIntent()));
        }

        String sql = "INSERT INTO user_conversations (intent, user_id, data, org_id) VALUES (?, ?, ?::jsonb, ?)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, userConversation.getIntent());
            ps.setString(2, userConversation.getUserId());
            ps.setString(3, jsonSerialization.serialize(userConversation));
            ps.setString(4, OrgSql.stampValue());
            ps.executeUpdate();
        } catch (SQLException e) {
            // The existence check above and this insert are not atomic: a concurrent
            // create for the same key lands in between and the primary key rejects
            // ours. Reported as the check would have reported it, so callers can
            // resolve the race instead of failing the turn.
            if (UNIQUE_VIOLATION.equals(e.getSQLState())) {
                throw new IResourceStore.ResourceAlreadyExistsException(
                        String.format("UserConversation with intent=%s does already exist", userConversation.getIntent()));
            }
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public void deleteUserConversation(String intent, String userId) {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM user_conversations WHERE intent = ? AND user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            ps.setString(2, userId);
            org.bind(ps, 3);
            ps.executeUpdate();
        } catch (SQLException e) {
            // Sanitized: the intent embeds a caller-supplied chat key (the OpenAI
            // adapter builds channel:openai:<agentId>:<chatKey> from a request
            // header), so a newline in it could forge log entries.
            LOGGER.error("Failed to delete user conversation intent=" + sanitize(intent), e);
        }
    }

    @Override
    public boolean deleteUserConversationIfMatches(String intent, String userId, String conversationId)
            throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM user_conversations WHERE intent = ? AND user_id = ? AND data->>'conversationId' = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            ps.setString(2, userId);
            ps.setString(3, conversationId);
            org.bind(ps, 4);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    @Override
    public boolean confirmThreadParticipation(String intent, String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        // One UPDATE that drops the key from the JSONB payload: the row is never
        // absent, so a concurrent reader cannot find the thread without a mapping.
        String sql = "UPDATE user_conversations SET data = data - 'silentObserver' "
                + "WHERE intent = ? AND user_id = ? AND data->>'silentObserver' = 'true'";
        OrgSql.Predicate org = OrgSql.predicate();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, intent);
            ps.setString(2, userId);
            org.bind(ps, 3);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }

    // === GDPR ===

    @Override
    public long deleteAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "DELETE FROM user_conversations WHERE user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, userId);
            org.bind(ps, 2);
            return ps.executeUpdate();
        } catch (SQLException e) {
            // Thrown, not swallowed into "0 deleted": the GDPR erasure cascade records a
            // failed step only from an exception, so a zero here reported the user's
            // mappings as erased while they were still stored.
            throw new IResourceStore.ResourceStoreException("Failed to delete all user conversations: " + e.getLocalizedMessage(), e);
        }
    }

    @Override
    public List<UserConversation> getAllForUser(String userId) throws IResourceStore.ResourceStoreException {
        ensureSchema();
        OrgSql.Predicate org = OrgSql.predicate();
        String sql = "SELECT data FROM user_conversations WHERE user_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql + org.sql())) {
            ps.setString(1, userId);
            org.bind(ps, 2);
            try (ResultSet rs = ps.executeQuery()) {
                var results = new ArrayList<UserConversation>();
                while (rs.next()) {
                    results.add(jsonSerialization.deserialize(rs.getString("data"), UserConversation.class));
                }
                return results;
            }
        } catch (Exception e) {
            throw new IResourceStore.ResourceStoreException(e.getLocalizedMessage(), e);
        }
    }
}
