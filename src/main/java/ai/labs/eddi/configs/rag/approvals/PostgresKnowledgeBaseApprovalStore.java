/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.configs.rag.approvals;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.engine.org.OrgCollisionException;
import ai.labs.eddi.engine.org.OrgSql;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * PostgreSQL implementation of {@link IKnowledgeBaseApprovalStore}, in the
 * table {@code knowledge_base_approvals}. The schema is created on first
 * access.
 */
@ApplicationScoped
@DefaultBean
public class PostgresKnowledgeBaseApprovalStore implements IKnowledgeBaseApprovalStore {

    private static final String CREATE_TABLE = """
            CREATE TABLE IF NOT EXISTS knowledge_base_approvals (
                rag_id TEXT NOT NULL,
                owner_user_id TEXT NOT NULL,
                agent_id TEXT NOT NULL,
                agent_version INTEGER NOT NULL,
                digest TEXT NOT NULL,
                parts TEXT,
                approved_at TIMESTAMPTZ NOT NULL,
                org_id TEXT NOT NULL,
                PRIMARY KEY (rag_id, owner_user_id, agent_id, agent_version)
            )
            """;

    private static final String UPSERT = """
            INSERT INTO knowledge_base_approvals (rag_id, owner_user_id, agent_id, agent_version, digest, parts, approved_at, org_id)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT (rag_id, owner_user_id, agent_id, agent_version) DO UPDATE SET
                digest = EXCLUDED.digest,
                parts = EXCLUDED.parts,
                approved_at = EXCLUDED.approved_at
            """;

    private static final String OF_KNOWLEDGE_BASE = "rag_id = ? AND owner_user_id = ?";
    private static final String OF_AGENT = OF_KNOWLEDGE_BASE + " AND agent_id = ?";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresKnowledgeBaseApprovalStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void createSchema() throws SQLException {
        if (schemaInitialized) {
            return;
        }
        PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresKnowledgeBaseApprovalStore", statement -> {
            statement.execute(CREATE_TABLE);
            statement.execute("CREATE INDEX IF NOT EXISTS idx_kb_approvals_owner ON knowledge_base_approvals (owner_user_id)");
            statement.execute("CREATE INDEX IF NOT EXISTS idx_kb_approvals_agent ON knowledge_base_approvals (agent_id)");
        });
        schemaInitialized = true;
    }

    /** What to do with a prepared statement. */
    @FunctionalInterface
    private interface Work<T> {
        T run(PreparedStatement statement) throws SQLException;
    }

    /**
     * Runs {@code head WHERE where}, on the bound org's rows only, followed by
     * {@code tail}.
     */
    private <T> T with(String head, String where, String tail, List<Object> params, Work<T> work) {
        OrgSql.Predicate org = OrgSql.predicate();
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection();
                    PreparedStatement statement = connection.prepareStatement(head + " WHERE (" + where + ")" + org.sql() + tail)) {
                int index = 1;
                for (Object param : params) {
                    statement.setObject(index++, param);
                }
                org.bind(statement, index);
                return work.run(statement);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The knowledge base approvals could not be read or changed", e);
        }
    }

    @Override
    public void approve(KnowledgeBaseApproval approval) {
        OrgSql.Predicate org = OrgSql.predicate();
        try {
            createSchema();
            try (Connection connection = dataSourceInstance.get().getConnection();
                    PreparedStatement statement = connection.prepareStatement(UPSERT + org.conflictGuard("knowledge_base_approvals"))) {
                statement.setString(1, approval.ragId());
                statement.setString(2, approval.ownerUserId());
                statement.setString(3, approval.agentId());
                statement.setInt(4, approval.agentVersion());
                statement.setString(5, approval.digest());
                statement.setString(6, approval.parts());
                // Milliseconds, as MongoDB keeps a date.
                statement.setTimestamp(7, Timestamp.from(approval.approvedAt().truncatedTo(ChronoUnit.MILLIS)));
                statement.setString(8, OrgSql.stampValue());
                if (statement.executeUpdate() == 0 && org.active()) {
                    throw OrgCollisionException.refused("approval of agent " + approval.agentId() + " for knowledge base " + approval.ragId());
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("The approval could not be stored", e);
        }
    }

    @Override
    public boolean isApproved(String ragId, String ownerUserId, String agentId, String digest) {
        if (digest == null) {
            return false;
        }
        return exists(OF_AGENT + " AND digest = ?", List.of(ragId, ownerUserId, agentId, digest));
    }

    @Override
    public boolean hasApproval(String agentId) {
        return exists("agent_id = ?", List.of(agentId));
    }

    private boolean exists(String where, List<Object> params) {
        return with("SELECT 1 FROM knowledge_base_approvals", where, " LIMIT 1", params, statement -> {
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        });
    }

    @Override
    public List<KnowledgeBaseApproval> findByKnowledgeBase(String ragId, String ownerUserId, int limit) {
        return find(OF_KNOWLEDGE_BASE, List.of(ragId, ownerUserId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByAgent(String ragId, String ownerUserId, String agentId, int limit) {
        return find(OF_AGENT, List.of(ragId, ownerUserId, agentId), limit);
    }

    @Override
    public List<KnowledgeBaseApproval> findByOwner(String ownerUserId, int limit) {
        return find("owner_user_id = ?", List.of(ownerUserId), limit);
    }

    private List<KnowledgeBaseApproval> find(String where, List<Object> params, int limit) {
        return with("SELECT * FROM knowledge_base_approvals", where,
                " ORDER BY approved_at DESC, agent_version DESC, rag_id, agent_id LIMIT " + Math.max(1, limit), params, statement -> {
                    List<KnowledgeBaseApproval> found = new ArrayList<>();
                    try (ResultSet rows = statement.executeQuery()) {
                        while (rows.next()) {
                            found.add(new KnowledgeBaseApproval(rows.getString("rag_id"), rows.getString("owner_user_id"),
                                    rows.getString("agent_id"), rows.getInt("agent_version"), rows.getString("digest"), rows.getString("parts"),
                                    rows.getTimestamp("approved_at").toInstant()));
                        }
                    }
                    return found;
                });
    }

    @Override
    public int revoke(String ragId, String ownerUserId, String agentId, int agentVersion, String digest) {
        return digest == null
                ? delete(OF_AGENT + " AND agent_version = ?", List.of(ragId, ownerUserId, agentId, agentVersion))
                : delete(OF_AGENT + " AND (agent_version = ? OR digest = ?)", List.of(ragId, ownerUserId, agentId, agentVersion, digest));
    }

    @Override
    public int revokeAgent(String ragId, String ownerUserId, String agentId) {
        return delete(OF_AGENT, List.of(ragId, ownerUserId, agentId));
    }

    @Override
    public int deleteByKnowledgeBase(String ragId) {
        return delete("rag_id = ?", List.of(ragId));
    }

    @Override
    public int deleteByOwner(String ownerUserId) {
        return delete("owner_user_id = ?", List.of(ownerUserId));
    }

    private int delete(String where, List<Object> params) {
        return with("DELETE FROM knowledge_base_approvals", where, "", params, PreparedStatement::executeUpdate);
    }
}
