/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointStore;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpoint;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointLeaf;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * PostgreSQL implementation of {@link IAuditCheckpointStore}: tables
 * {@code audit_checkpoints} (primary key: the checkpoint number) and
 * {@code audit_checkpoint_leaves}. Created on first use, like the ledger's own
 * table.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresAuditCheckpointStore implements IAuditCheckpointStore {

    static final String CREATE_CHECKPOINTS = """
            CREATE TABLE IF NOT EXISTS audit_checkpoints (
                number BIGINT PRIMARY KEY,
                id VARCHAR(64) NOT NULL UNIQUE,
                previous_hash VARCHAR(64) NOT NULL,
                from_ms BIGINT NOT NULL,
                to_ms BIGINT NOT NULL,
                leaf_count BIGINT NOT NULL,
                merkle_root VARCHAR(64) NOT NULL,
                created_ms BIGINT NOT NULL,
                key_version INTEGER NOT NULL,
                key_id VARCHAR(64) NOT NULL,
                algorithm VARCHAR(32) NOT NULL,
                signature TEXT NOT NULL,
                format VARCHAR(64) NOT NULL
            )
            """;

    static final String CREATE_LEAVES = """
            CREATE TABLE IF NOT EXISTS audit_checkpoint_leaves (
                checkpoint_id VARCHAR(64) NOT NULL,
                leaf_index BIGINT NOT NULL,
                entry_id TEXT NOT NULL,
                leaf_hash VARCHAR(64) NOT NULL,
                signature_digest VARCHAR(64),
                PRIMARY KEY (checkpoint_id, leaf_index)
            )
            """;

    static final String CREATE_LEAF_ENTRY_INDEX = "CREATE INDEX IF NOT EXISTS idx_audit_checkpoint_leaves_entry"
            + " ON audit_checkpoint_leaves (entry_id)";

    private static final String COLUMNS = "number, id, previous_hash, from_ms, to_ms, leaf_count, merkle_root, created_ms, key_version, key_id, "
            + "algorithm, signature, format";

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresAuditCheckpointStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    /** The columns the store's statements read, per table. */
    static final Map<String, List<String>> REQUIRED_COLUMNS = Map.of(
            "audit_checkpoints", List.of("number", "id", "previous_hash", "from_ms", "to_ms", "leaf_count", "merkle_root", "created_ms",
                    "key_version", "key_id", "algorithm", "signature", "format"),
            "audit_checkpoint_leaves", List.of("checkpoint_id", "leaf_index", "entry_id", "leaf_hash", "signature_digest"));

    private synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            // Coordinated across replicas: two replicas creating the same table at once
            // on a fresh database race, even with IF NOT EXISTS.
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresAuditCheckpointStore", stmt -> {
                stmt.execute(CREATE_CHECKPOINTS);
                stmt.execute(CREATE_LEAVES);
                stmt.execute(CREATE_LEAF_ENTRY_INDEX);
            });
            // CREATE TABLE IF NOT EXISTS leaves a table of the same name untouched,
            // whatever
            // its layout: a vector table of a knowledge base that was named
            // audit_checkpoints before the name was reserved would be taken for the
            // checkpoint table. It is left as it is, with its data, and the store refuses
            // to run on it until the knowledge base's table is renamed.
            for (Map.Entry<String, List<String>> table : REQUIRED_COLUMNS.entrySet()) {
                if (!PostgresSchema.tableHasColumns(dataSourceInstance.get(), table.getKey(), table.getValue())) {
                    throw new IllegalStateException("The table '" + table.getKey() + "' exists but is not the audit checkpoint table (columns "
                            + table.getValue() + " expected); a knowledge-base vector table may already use the name. Rename that table, "
                            + "then restart. Nothing in it was changed.");
                }
            }
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize the audit checkpoint tables", e);
        }
    }

    @Override
    public Optional<AuditCheckpoint> latest() {
        List<AuditCheckpoint> found = query("SELECT " + COLUMNS + " FROM audit_checkpoints WHERE number >= 0 ORDER BY number DESC LIMIT 1");
        return found.stream().findFirst();
    }

    @Override
    public Optional<AuditCheckpoint> byNumber(long number) {
        return query("SELECT " + COLUMNS + " FROM audit_checkpoints WHERE number = ?", number).stream().findFirst();
    }

    @Override
    public List<AuditCheckpoint> list(int skip, int limit) {
        return query("SELECT " + COLUMNS + " FROM audit_checkpoints WHERE number >= 0 ORDER BY number DESC LIMIT ? OFFSET ?",
                (long) Math.max(1, limit),
                (long) Math.max(0, skip));
    }

    @Override
    public List<AuditCheckpoint> range(long fromNumber, int limit) {
        return query("SELECT " + COLUMNS + " FROM audit_checkpoints WHERE number >= ? AND number >= 0 ORDER BY number ASC LIMIT ?", fromNumber,
                (long) Math.max(1, limit));
    }

    @Override
    public long count() {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM audit_checkpoints WHERE number >= 0");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count audit checkpoints", e);
        }
    }

    /**
     * One transaction: a leaf set is stored whole or not at all, so a failure
     * half-way never leaves a prefix that a later read could take for the set.
     */
    @Override
    public void insertLeaves(List<AuditCheckpointLeaf> batch) {
        if (batch.isEmpty()) {
            return;
        }
        ensureSchema();
        String sql = "INSERT INTO audit_checkpoint_leaves (checkpoint_id, leaf_index, entry_id, leaf_hash, signature_digest) VALUES (?, ?, ?, ?, ?)";
        try (Connection conn = dataSourceInstance.get().getConnection()) {
            boolean autoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ps = conn.prepareStatement(sql)) {
                for (AuditCheckpointLeaf leaf : batch) {
                    ps.setString(1, leaf.checkpointId());
                    ps.setLong(2, leaf.index());
                    ps.setString(3, leaf.entryId());
                    ps.setString(4, leaf.leafHash());
                    ps.setString(5, leaf.signatureDigest());
                    ps.addBatch();
                }
                ps.executeBatch();
                conn.commit();
            } catch (SQLException e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(autoCommit);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not store checkpoint leaves", e);
        }
    }

    /**
     * {@code ON CONFLICT DO NOTHING} on the primary key (and on the unique id): the
     * row count says whether this writer's checkpoint is the one stored.
     */
    @Override
    public boolean commit(AuditCheckpoint c) {
        ensureSchema();
        String sql = "INSERT INTO audit_checkpoints (" + COLUMNS + ") VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setLong(1, c.number());
            ps.setString(2, c.id());
            ps.setString(3, c.previousHash());
            ps.setLong(4, c.fromInclusive());
            ps.setLong(5, c.toExclusive());
            ps.setLong(6, c.leafCount());
            ps.setString(7, c.merkleRoot());
            ps.setLong(8, c.createdAt());
            ps.setInt(9, c.keyVersion());
            ps.setString(10, c.keyId());
            ps.setString(11, c.algorithm());
            ps.setString(12, c.signature());
            ps.setString(13, c.format());
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new IllegalStateException("Could not store audit checkpoint " + c.number(), e);
        }
    }

    @Override
    public void deleteLeaves(String checkpointId) {
        ensureSchema();
        String sql = "DELETE FROM audit_checkpoint_leaves WHERE checkpoint_id = ?"
                + " AND NOT EXISTS (SELECT 1 FROM audit_checkpoints c WHERE c.id = ?)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, checkpointId);
            ps.setString(2, checkpointId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not remove the leaves of an abandoned checkpoint attempt", e);
        }
    }

    @Override
    public List<AuditCheckpointLeaf> leaves(String checkpointId, long skip, int limit) {
        ensureSchema();
        // A range on the primary key, not OFFSET: paging through a large checkpoint
        // must not rescan the leaves before each page.
        String sql = "SELECT checkpoint_id, leaf_index, entry_id, leaf_hash, signature_digest FROM audit_checkpoint_leaves"
                + " WHERE checkpoint_id = ? AND leaf_index >= ? ORDER BY leaf_index ASC LIMIT ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, checkpointId);
            ps.setLong(2, Math.max(0L, skip));
            ps.setInt(3, Math.max(1, limit));
            List<AuditCheckpointLeaf> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new AuditCheckpointLeaf(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getString(4), rs.getString(5)));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read checkpoint leaves", e);
        }
    }

    /**
     * The join leaves out the leaves of uncommitted attempts; its conditions leave
     * out rows no checkpoint signs.
     */
    @Override
    public Map<String, Set<Long>> coveringCheckpoints(Collection<String> entryIds) {
        Map<String, Set<Long>> covering = new LinkedHashMap<>();
        if (entryIds == null || entryIds.isEmpty()) {
            return covering;
        }
        ensureSchema();
        String sql = "SELECT DISTINCT l.entry_id, c.number FROM audit_checkpoint_leaves l JOIN audit_checkpoints c ON c.id = l.checkpoint_id"
                + " WHERE l.entry_id = ANY(?) AND c.number >= 0 AND l.leaf_index >= 0 AND l.leaf_index < c.leaf_count";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setArray(1, conn.createArrayOf("text", entryIds.toArray()));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    covering.computeIfAbsent(rs.getString(1), k -> new HashSet<>()).add(rs.getLong(2));
                }
            }
            return covering;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read checkpoint coverage", e);
        }
    }

    @Override
    public long strayLeafCount(String checkpointId, long leafCount) {
        ensureSchema();
        String sql = "SELECT COUNT(*) FROM audit_checkpoint_leaves WHERE checkpoint_id = ? AND (leaf_index < 0 OR leaf_index >= ?)";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, checkpointId);
            ps.setLong(2, leafCount);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count stray checkpoint leaves", e);
        }
    }

    @Override
    public long countOutsideChain() {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("SELECT COUNT(*) FROM audit_checkpoints WHERE number < 0");
                ResultSet rs = ps.executeQuery()) {
            rs.next();
            return rs.getLong(1);
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to count audit checkpoints outside the chain", e);
        }
    }

    @Override
    public Optional<AuditCheckpoint> anySignedWithKeyVersion(int keyVersion) {
        return query("SELECT " + COLUMNS + " FROM audit_checkpoints WHERE key_version = ? AND number >= 0 ORDER BY number DESC LIMIT 1",
                (long) keyVersion).stream()
                .findFirst();
    }

    @Override
    public List<Integer> signingKeyVersions() {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn
                        .prepareStatement("SELECT DISTINCT key_version FROM audit_checkpoints WHERE number >= 0 ORDER BY key_version");
                ResultSet rs = ps.executeQuery()) {
            List<Integer> versions = new ArrayList<>();
            while (rs.next()) {
                versions.add(rs.getInt(1));
            }
            return versions;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read the audit checkpoint key versions", e);
        }
    }

    private List<AuditCheckpoint> query(String sql, Long... parameters) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                ps.setLong(i + 1, parameters[i]);
            }
            List<AuditCheckpoint> result = new ArrayList<>();
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.add(new AuditCheckpoint(rs.getString("id"), rs.getLong("number"), rs.getString("previous_hash"), rs.getLong("from_ms"),
                            rs.getLong("to_ms"), rs.getLong("leaf_count"), rs.getString("merkle_root"), rs.getLong("created_ms"),
                            rs.getInt("key_version"), rs.getString("key_id"), rs.getString("algorithm"), rs.getString("signature"),
                            rs.getString("format")));
                }
            }
            return result;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read audit checkpoints", e);
        }
    }
}
