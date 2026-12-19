/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.datastore.postgres;

import ai.labs.eddi.engine.audit.checkpoint.IAuditCheckpointPublicationStore;
import ai.labs.eddi.engine.audit.checkpoint.model.AuditCheckpointDelivery;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link IAuditCheckpointPublicationStore}: the
 * table {@code audit_checkpoint_publications}, primary key
 * {@code (sink, number)}. Created on first use.
 *
 * @since 6.8.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresAuditCheckpointPublicationStore implements IAuditCheckpointPublicationStore {

    static final String CREATE_PUBLICATIONS = """
            CREATE TABLE IF NOT EXISTS audit_checkpoint_publications (
                sink VARCHAR(32) NOT NULL,
                number BIGINT NOT NULL,
                hash VARCHAR(64) NOT NULL,
                delivered_ms BIGINT NOT NULL,
                PRIMARY KEY (sink, number)
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized;

    @Inject
    public PostgresAuditCheckpointPublicationStore(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = dataSourceInstance;
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized) {
            return;
        }
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresAuditCheckpointPublicationStore", stmt -> stmt.execute(CREATE_PUBLICATIONS));
            schemaInitialized = true;
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to initialize the audit checkpoint publication table", e);
        }
    }

    @Override
    public Optional<AuditCheckpointDelivery> latest(String sink) {
        return query("SELECT sink, number, hash, delivered_ms FROM audit_checkpoint_publications WHERE sink = ? ORDER BY number DESC LIMIT 1", sink,
                null);
    }

    @Override
    public Optional<AuditCheckpointDelivery> byNumber(String sink, long number) {
        return query("SELECT sink, number, hash, delivered_ms FROM audit_checkpoint_publications WHERE sink = ? AND number = ?", sink, number);
    }

    @Override
    public void record(AuditCheckpointDelivery delivery) {
        ensureSchema();
        String sql = "INSERT INTO audit_checkpoint_publications (sink, number, hash, delivered_ms) VALUES (?, ?, ?, ?)"
                + " ON CONFLICT (sink, number) DO UPDATE SET hash = EXCLUDED.hash, delivered_ms = EXCLUDED.delivered_ms";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, delivery.sink());
            ps.setLong(2, delivery.number());
            ps.setString(3, delivery.hash());
            ps.setLong(4, delivery.deliveredAt());
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not record the publication of audit checkpoint " + delivery.number(), e);
        }
    }

    @Override
    public void deleteAbove(String sink, long number) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM audit_checkpoint_publications WHERE sink = ? AND number > ?")) {
            ps.setString(1, sink);
            ps.setLong(2, number);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new IllegalStateException("Could not remove superseded audit checkpoint publications", e);
        }
    }

    private Optional<AuditCheckpointDelivery> query(String sql, String sink, Long number) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sink);
            if (number != null) {
                ps.setLong(2, number);
            }
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next()
                        ? Optional.of(new AuditCheckpointDelivery(rs.getString(1), rs.getLong(2), rs.getString(3), rs.getLong(4)))
                        : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Failed to read audit checkpoint publications", e);
        }
    }
}
