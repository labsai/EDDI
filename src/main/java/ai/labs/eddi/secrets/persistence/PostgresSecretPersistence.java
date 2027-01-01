/*
 * Copyright EDDI contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package ai.labs.eddi.secrets.persistence;

import ai.labs.eddi.datastore.postgres.PostgresSanitizingDataSource;
import ai.labs.eddi.datastore.postgres.PostgresSchema;
import ai.labs.eddi.secrets.crypto.VaultGrantBinding;
import ai.labs.eddi.secrets.model.EncryptedDek;
import ai.labs.eddi.secrets.model.EncryptedSecret;
import ai.labs.eddi.secrets.model.SecretMetadata;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.quarkus.arc.DefaultBean;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import jakarta.enterprise.inject.Instance;
import javax.sql.DataSource;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * PostgreSQL implementation of {@link ISecretPersistence}. Stores encrypted
 * secrets and DEKs in {@code secret_vault_secrets} and
 * {@code secret_vault_deks}, and vault metadata in {@code secret_vault_meta}.
 * <p>
 * Annotated {@code @DefaultBean} so that the non-default {@code @Produces}
 * method in {@code DataStoreProducers} takes priority. Selected at runtime when
 * {@code eddi.datastore.type=postgres}.
 *
 * @author ginccc
 * @since 6.0.0
 */
@ApplicationScoped
@DefaultBean
public class PostgresSecretPersistence implements ISecretPersistence {

    private static final Logger LOGGER = Logger.getLogger(PostgresSecretPersistence.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final String CREATE_SECRETS_TABLE = """
            CREATE TABLE IF NOT EXISTS secret_vault_secrets (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                tenant_id VARCHAR(255) NOT NULL,
                key_name VARCHAR(255) NOT NULL,
                encrypted_value TEXT NOT NULL,
                iv VARCHAR(255) NOT NULL,
                dek_id VARCHAR(255) NOT NULL,
                checksum VARCHAR(128),
                description TEXT,
                allowed_agents JSONB DEFAULT '["*"]'::jsonb,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
                last_accessed_at TIMESTAMP,
                last_rotated_at TIMESTAMP,
                UNIQUE (tenant_id, key_name)
            )
            """;

    private static final String CREATE_DEKS_TABLE = """
            CREATE TABLE IF NOT EXISTS secret_vault_deks (
                id VARCHAR(64) PRIMARY KEY DEFAULT gen_random_uuid()::text,
                tenant_id VARCHAR(255) NOT NULL,
                generation INTEGER NOT NULL DEFAULT 1,
                encrypted_dek TEXT NOT NULL,
                iv VARCHAR(255) NOT NULL,
                created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
            )
            """;

    /**
     * Brings a table created before generations existed onto one row per (tenant,
     * generation).
     * <p>
     * The dropped constraint is the column-level {@code UNIQUE} Postgres named
     * {@code secret_vault_deks_tenant_id_key}: while it stands a tenant cannot hold
     * a second generation, so rotation has nowhere to write. The replacement is a
     * unique <em>index</em> rather than a constraint because only an index can be
     * declared {@code IF NOT EXISTS}, and Postgres accepts one as an
     * {@code ON CONFLICT} target just the same.
     */
    private static final String MIGRATE_DEKS_TABLE = """
            ALTER TABLE secret_vault_deks ADD COLUMN IF NOT EXISTS generation INTEGER NOT NULL DEFAULT 1;
            ALTER TABLE secret_vault_deks DROP CONSTRAINT IF EXISTS secret_vault_deks_tenant_id_key;
            CREATE UNIQUE INDEX IF NOT EXISTS uq_svd_tenant_generation ON secret_vault_deks (tenant_id, generation)
            """;

    /**
     * The destination allow-list, added after the table existed. No default: a NULL
     * column is "any destination", the behaviour every row had before.
     */
    private static final String MIGRATE_SECRETS_TABLE = """
            ALTER TABLE secret_vault_secrets ADD COLUMN IF NOT EXISTS allowed_hosts JSONB;
            ALTER TABLE secret_vault_secrets ADD COLUMN IF NOT EXISTS allowed_agents_tag VARCHAR(128);
            ALTER TABLE secret_vault_secrets ADD COLUMN IF NOT EXISTS allowed_hosts_tag VARCHAR(128);
            ALTER TABLE secret_vault_secrets ADD COLUMN IF NOT EXISTS send_as_data_tag VARCHAR(128)
            """;

    private static final String CREATE_INDEXES = """
            CREATE INDEX IF NOT EXISTS idx_svs_tenant ON secret_vault_secrets (tenant_id);
            CREATE INDEX IF NOT EXISTS idx_svd_tenant ON secret_vault_deks (tenant_id)
            """;

    private static final String CREATE_META_TABLE = """
            CREATE TABLE IF NOT EXISTS secret_vault_meta (
                key VARCHAR(255) PRIMARY KEY,
                value TEXT NOT NULL
            )
            """;

    private final Instance<DataSource> dataSourceInstance;
    private volatile boolean schemaInitialized = false;

    @Inject
    public PostgresSecretPersistence(Instance<DataSource> dataSourceInstance) {
        this.dataSourceInstance = PostgresSanitizingDataSource.wrap(dataSourceInstance);
    }

    private synchronized void ensureSchema() {
        if (schemaInitialized)
            return;
        try {
            PostgresSchema.runOnce(dataSourceInstance.get(), "PostgresSecretPersistence", stmt -> {
                stmt.execute(CREATE_SECRETS_TABLE);
                stmt.execute(CREATE_DEKS_TABLE);
                stmt.execute(CREATE_META_TABLE);
                for (String sql : (MIGRATE_DEKS_TABLE + ";" + MIGRATE_SECRETS_TABLE + ";" + CREATE_INDEXES).split(";")) {
                    sql = sql.trim();
                    if (!sql.isEmpty())
                        stmt.execute(sql);
                }
            });
            schemaInitialized = true;
            LOGGER.info("Secrets vault PostgreSQL tables ensured");
        } catch (SQLException e) {
            throw new PersistenceException("Failed to initialize secrets vault tables", e);
        }
    }

    // ─── Secrets ───

    @Override
    public void upsertSecret(EncryptedSecret secret) {
        ensureSchema();
        String sql = """
                INSERT INTO secret_vault_secrets
                    (tenant_id, key_name, encrypted_value, iv, dek_id, checksum,
                     description, allowed_agents, allowed_hosts, created_at, last_accessed_at, last_rotated_at,
                     allowed_agents_tag, allowed_hosts_tag)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, key_name)
                DO UPDATE SET encrypted_value = EXCLUDED.encrypted_value,
                    iv = EXCLUDED.iv, dek_id = EXCLUDED.dek_id, checksum = EXCLUDED.checksum,
                    description = CASE WHEN ? THEN EXCLUDED.description ELSE secret_vault_secrets.description END,
                    allowed_agents = CASE WHEN ? THEN EXCLUDED.allowed_agents ELSE secret_vault_secrets.allowed_agents END,
                    allowed_hosts = CASE WHEN ? THEN EXCLUDED.allowed_hosts ELSE secret_vault_secrets.allowed_hosts END,
                    last_accessed_at = EXCLUDED.last_accessed_at, last_rotated_at = EXCLUDED.last_rotated_at,
                    allowed_agents_tag = CASE WHEN ? THEN EXCLUDED.allowed_agents_tag ELSE secret_vault_secrets.allowed_agents_tag END,
                    allowed_hosts_tag = CASE WHEN ? THEN EXCLUDED.allowed_hosts_tag ELSE secret_vault_secrets.allowed_hosts_tag END
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, secret.getTenantId());
            ps.setString(2, secret.getKeyName());
            ps.setString(3, secret.getEncryptedValue());
            ps.setString(4, secret.getIv());
            ps.setString(5, secret.getDekId());
            ps.setString(6, secret.getChecksum());
            ps.setString(7, secret.getDescription());
            ps.setString(8, MAPPER.writeValueAsString(secret.getAllowedAgents() != null ? secret.getAllowedAgents() : List.of("*")));
            ps.setString(9, hostsJson(secret.getAllowedHosts()));
            ps.setTimestamp(10, instantToTimestamp(secret.getCreatedAt()));
            ps.setTimestamp(11, instantToTimestamp(secret.getLastAccessedAt()));
            ps.setTimestamp(12, instantToTimestamp(secret.getLastRotatedAt()));
            // Null means "not supplied" — see ISecretPersistence#upsertSecret. The
            // insert branch still writes the defaults bound above; the update branch
            // keeps the stored grant, host list and description unless the caller gave
            // new ones.
            // A list's tag goes where the list goes: stored on the insert, and replaced
            // on the update only together with a supplied list.
            ps.setString(13, secret.getAllowedAgentsTag());
            ps.setString(14, secret.getAllowedHostsTag());
            ps.setBoolean(15, secret.getDescription() != null);
            ps.setBoolean(16, secret.getAllowedAgents() != null);
            ps.setBoolean(17, secret.getAllowedHosts() != null);
            ps.setBoolean(18, secret.getAllowedAgents() != null);
            ps.setBoolean(19, secret.getAllowedHosts() != null);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new PersistenceException("Failed to upsert secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretIfPresent(EncryptedSecret secret) {
        ensureSchema();
        // upsertSecret's update branch, without its insert branch.
        String sql = """
                UPDATE secret_vault_secrets s
                   SET encrypted_value = ?, iv = ?, dek_id = ?, checksum = ?,
                       description = CASE WHEN ? THEN ? ELSE s.description END,
                       allowed_agents = CASE WHEN ? THEN ?::jsonb ELSE s.allowed_agents END,
                       allowed_hosts = CASE WHEN ? THEN ?::jsonb ELSE s.allowed_hosts END,
                       last_accessed_at = ?, last_rotated_at = ?,
                       allowed_agents_tag = CASE WHEN ? THEN ? ELSE s.allowed_agents_tag END,
                       allowed_hosts_tag = CASE WHEN ? THEN ? ELSE s.allowed_hosts_tag END
                """ + fromPrevious("");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, secret.getEncryptedValue());
            ps.setString(2, secret.getIv());
            ps.setString(3, secret.getDekId());
            ps.setString(4, secret.getChecksum());
            ps.setBoolean(5, secret.getDescription() != null);
            ps.setString(6, secret.getDescription());
            ps.setBoolean(7, secret.getAllowedAgents() != null);
            ps.setString(8, secret.getAllowedAgents() == null ? null : MAPPER.writeValueAsString(secret.getAllowedAgents()));
            ps.setBoolean(9, secret.getAllowedHosts() != null);
            ps.setString(10, hostsJson(secret.getAllowedHosts()));
            ps.setTimestamp(11, instantToTimestamp(secret.getLastAccessedAt()));
            ps.setTimestamp(12, instantToTimestamp(secret.getLastRotatedAt()));
            ps.setBoolean(13, secret.getAllowedAgents() != null);
            ps.setString(14, secret.getAllowedAgentsTag());
            ps.setBoolean(15, secret.getAllowedHosts() != null);
            ps.setString(16, secret.getAllowedHostsTag());
            ps.setString(17, secret.getTenantId());
            ps.setString(18, secret.getKeyName());
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    /**
     * The end of an UPDATE of one secret ({@code secret_vault_secrets s}) that
     * answers with the row exactly as it was before the statement. The row is
     * locked first, so what is returned is what is replaced, also when another
     * writer committed while this statement waited. Two parameters, tenant and key,
     * then those of {@code condition}.
     */
    private static String fromPrevious(String condition) {
        return " FROM (SELECT * FROM secret_vault_secrets WHERE tenant_id = ? AND key_name = ?" + condition + " FOR UPDATE) previous"
                + " WHERE s.tenant_id = previous.tenant_id AND s.key_name = previous.key_name RETURNING previous.*";
    }

    private Optional<EncryptedSecret> replaced(PreparedStatement ps) throws SQLException {
        try (ResultSet rs = ps.executeQuery()) {
            return rs.next() ? Optional.of(resultSetToSecret(rs)) : Optional.empty();
        }
    }

    @Override
    public boolean insertSecretIfAbsent(EncryptedSecret secret) {
        ensureSchema();
        String sql = """
                INSERT INTO secret_vault_secrets
                    (tenant_id, key_name, encrypted_value, iv, dek_id, checksum,
                     description, allowed_agents, allowed_hosts, created_at, last_accessed_at, last_rotated_at,
                     allowed_agents_tag, allowed_hosts_tag)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, key_name) DO NOTHING
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, secret.getTenantId());
            ps.setString(2, secret.getKeyName());
            ps.setString(3, secret.getEncryptedValue());
            ps.setString(4, secret.getIv());
            ps.setString(5, secret.getDekId());
            ps.setString(6, secret.getChecksum());
            ps.setString(7, secret.getDescription());
            ps.setString(8, MAPPER.writeValueAsString(secret.getAllowedAgents() != null ? secret.getAllowedAgents() : List.of("*")));
            ps.setString(9, hostsJson(secret.getAllowedHosts()));
            ps.setTimestamp(10, instantToTimestamp(secret.getCreatedAt()));
            ps.setTimestamp(11, instantToTimestamp(secret.getLastAccessedAt()));
            ps.setTimestamp(12, instantToTimestamp(secret.getLastRotatedAt()));
            ps.setString(13, secret.getAllowedAgentsTag());
            ps.setString(14, secret.getAllowedHostsTag());
            // The affected-row count is the answer: 0 means the conflict arm fired.
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            throw new PersistenceException("Failed to insert secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public Optional<EncryptedSecret> findSecret(String tenantId, String keyName) {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_secrets WHERE tenant_id = ? AND key_name = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, keyName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next())
                    return Optional.of(resultSetToSecret(rs));
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to find secret " + tenantId + "/" + keyName, e);
        }
        return Optional.empty();
    }

    @Override
    public boolean deleteSecret(String tenantId, String keyName) {
        ensureSchema();
        String sql = "DELETE FROM secret_vault_secrets WHERE tenant_id = ? AND key_name = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setString(2, keyName);
            return ps.executeUpdate() > 0;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public List<EncryptedSecret> listSecretsByTenant(String tenantId) {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_secrets WHERE tenant_id = ? ORDER BY created_at DESC";
        List<EncryptedSecret> secrets = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next())
                    secrets.add(resultSetToSecret(rs));
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to list secrets for tenant " + tenantId, e);
        }
        return secrets;
    }

    @Override
    public boolean updateSecretSealing(EncryptedSecret secret, String expectedDekId) {
        ensureSchema();
        // IS NOT DISTINCT FROM, not =, so a NULL expectation guards a NULL row
        // instead of matching nothing.
        String sql = """
                UPDATE secret_vault_secrets
                   SET encrypted_value = ?, iv = ?, dek_id = ?, last_rotated_at = ?, checksum = ?
                 WHERE tenant_id = ? AND key_name = ? AND dek_id IS NOT DISTINCT FROM ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, secret.getEncryptedValue());
            ps.setString(2, secret.getIv());
            ps.setString(3, secret.getDekId());
            ps.setTimestamp(4, instantToTimestamp(secret.getLastRotatedAt()));
            ps.setString(5, secret.getChecksum());
            ps.setString(6, secret.getTenantId());
            ps.setString(7, secret.getKeyName());
            ps.setString(8, expectedDekId);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to re-seal secret " + secret.getTenantId() + "/" + secret.getKeyName(), e);
        }
    }

    @Override
    public boolean resealSecretInPlace(String tenantId, String keyName, String dekId, String expectedIv, String encryptedValue, String iv,
                                       String checksum) {
        ensureSchema();
        // Guarded on the IV the reader saw: a concurrent store draws a new one. The
        // checksum is written only when one is given; the guard comes last either way.
        String sql = checksum == null ? """
                UPDATE secret_vault_secrets
                   SET encrypted_value = ?, iv = ?
                 WHERE tenant_id = ? AND key_name = ? AND dek_id IS NOT DISTINCT FROM ? AND iv = ?
                """ : """
                UPDATE secret_vault_secrets
                   SET encrypted_value = ?, iv = ?, checksum = ?
                 WHERE tenant_id = ? AND key_name = ? AND dek_id IS NOT DISTINCT FROM ? AND iv = ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            int index = 1;
            ps.setString(index++, encryptedValue);
            ps.setString(index++, iv);
            if (checksum != null) {
                ps.setString(index++, checksum);
            }
            ps.setString(index++, tenantId);
            ps.setString(index++, keyName);
            ps.setString(index++, dekId);
            ps.setString(index, expectedIv);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to re-seal secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrant(String tenantId, String keyName, List<String> allowedAgents, String description,
                                                       String allowedAgentsTag) {
        ensureSchema();
        // Two columns in the SET list, and no INSERT branch. encrypted_value, iv,
        // dek_id and checksum are not named here, so a grant edit cannot re-encrypt
        // or blank the secret; and a grant for a key that does not exist updates no
        // rows, which the caller turns into a 404 rather than creating an empty one.
        String sql = """
                UPDATE secret_vault_secrets s
                   SET allowed_agents = ?::jsonb, description = ?, allowed_agents_tag = ?
                """ + fromPrevious("");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MAPPER.writeValueAsString(allowedAgents != null ? allowedAgents : List.of("*")));
            ps.setString(2, description);
            ps.setString(3, allowedAgentsTag);
            ps.setString(4, tenantId);
            ps.setString(5, keyName);
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretGrantIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedAgents,
                                                                  List<String> allowedAgents, String description, String allowedAgentsTag) {
        ensureSchema();
        // The precondition is on the row that is locked, so the check and the write are
        // one statement. Containment both ways is set equality: the order ids were
        // typed
        // in is not part of what a grant means.
        boolean wildcard = SecretMetadata.grantsAllAgents(expectedAllowedAgents);
        String sql = "UPDATE secret_vault_secrets s SET allowed_agents = ?::jsonb, description = COALESCE(?, s.description), allowed_agents_tag = ?"
                + fromPrevious(" AND " + (wildcard ? AGENTS_WILDCARD_CONDITION : AGENTS_LIST_CONDITION));
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MAPPER.writeValueAsString(allowedAgents != null ? allowedAgents : List.of("*")));
            ps.setString(2, description);
            ps.setString(3, allowedAgentsTag);
            ps.setString(4, tenantId);
            ps.setString(5, keyName);
            if (!wildcard) {
                String expected = MAPPER.writeValueAsString(expectedAllowedAgents);
                ps.setString(6, expected);
                ps.setString(7, expected);
            }
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHosts(String tenantId, String keyName, List<String> allowedHosts, String allowedHostsTag) {
        ensureSchema();
        // The list and its tag, no INSERT branch — see updateSecretGrant for why.
        String sql = "UPDATE secret_vault_secrets s SET allowed_hosts = ?::jsonb, allowed_hosts_tag = ?" + fromPrevious("");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MAPPER.writeValueAsString(allowedHosts == null ? List.of() : allowedHosts));
            ps.setString(2, allowedHostsTag);
            ps.setString(3, tenantId);
            ps.setString(4, keyName);
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update the allowed hosts of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretSendAsData(String tenantId, String keyName, String sendAsDataTag) {
        ensureSchema();
        // One column, no INSERT branch: see updateSecretGrant for why.
        String sql = "UPDATE secret_vault_secrets s SET send_as_data_tag = ?" + fromPrevious("");
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, sendAsDataTag);
            ps.setString(2, tenantId);
            ps.setString(3, keyName);
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update the send-as-data permission of secret " + tenantId + "/" + keyName, e);
        }
    }

    /** A stored grant that means "every agent": absent, empty or the wildcard. */
    private static final String AGENTS_WILDCARD_CONDITION = "(allowed_agents IS NULL OR allowed_agents = 'null'::jsonb OR allowed_agents = '[]'::jsonb OR allowed_agents @> '[\"*\"]'::jsonb)";

    /** Containment both ways is set equality; two parameters, the same list. */
    private static final String AGENTS_LIST_CONDITION = "(allowed_agents @> ?::jsonb AND allowed_agents <@ ?::jsonb)";

    /** A stored host list that means "any destination": absent or empty. */
    private static final String HOSTS_OPEN_CONDITION = "(allowed_hosts IS NULL OR allowed_hosts = 'null'::jsonb OR allowed_hosts = '[]'::jsonb)";

    private static final String HOSTS_LIST_CONDITION = "(allowed_hosts @> ?::jsonb AND allowed_hosts <@ ?::jsonb)";

    @Override
    public boolean bindSecretGrantTag(String tenantId, String keyName, VaultGrantBinding.Field field, List<String> listAsRead, String tagAsRead,
                                      String newTag) {
        ensureSchema();
        boolean agents = field == VaultGrantBinding.Field.AGENTS;
        boolean open = agents ? SecretMetadata.grantsAllAgents(listAsRead) : listAsRead == null || listAsRead.isEmpty();
        String tagColumn = agents ? "allowed_agents_tag" : "allowed_hosts_tag";
        String listCondition = agents
                ? (open ? AGENTS_WILDCARD_CONDITION : AGENTS_LIST_CONDITION)
                : (open ? HOSTS_OPEN_CONDITION : HOSTS_LIST_CONDITION);
        // The tag alone, guarded on the list it was computed from and on the tag the
        // caller read; IS NOT DISTINCT FROM so "no tag yet" guards a NULL column.
        String sql = "UPDATE secret_vault_secrets SET " + tagColumn + " = ? WHERE tenant_id = ? AND key_name = ? AND " + tagColumn
                + " IS NOT DISTINCT FROM ? AND " + listCondition;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, newTag);
            ps.setString(2, tenantId);
            ps.setString(3, keyName);
            ps.setString(4, tagAsRead);
            if (!open) {
                String expected = MAPPER.writeValueAsString(listAsRead);
                ps.setString(5, expected);
                ps.setString(6, expected);
            }
            return ps.executeUpdate() == 1;
        } catch (Exception e) {
            throw new PersistenceException("Failed to bind the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public boolean confirmSecretGrantTags(String tenantId, String keyName, List<String> agentsAsRead, String agentsTagAsRead,
                                          String newAgentsTag, List<String> hostsAsRead, String hostsTagAsRead, String newHostsTag) {
        ensureSchema();
        boolean allAgents = SecretMetadata.grantsAllAgents(agentsAsRead);
        boolean anyHost = hostsAsRead == null || hostsAsRead.isEmpty();
        // One statement over both lists and both tags: the pair is confirmed or
        // nothing is.
        String sql = "UPDATE secret_vault_secrets SET allowed_agents_tag = ?, allowed_hosts_tag = ? WHERE tenant_id = ? AND key_name = ?"
                + " AND allowed_agents_tag IS NOT DISTINCT FROM ? AND allowed_hosts_tag IS NOT DISTINCT FROM ? AND "
                + (allAgents ? AGENTS_WILDCARD_CONDITION : AGENTS_LIST_CONDITION) + " AND " + (anyHost ? HOSTS_OPEN_CONDITION : HOSTS_LIST_CONDITION);
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, newAgentsTag);
            ps.setString(2, newHostsTag);
            ps.setString(3, tenantId);
            ps.setString(4, keyName);
            ps.setString(5, agentsTagAsRead);
            ps.setString(6, hostsTagAsRead);
            int next = 7;
            if (!allAgents) {
                String expected = MAPPER.writeValueAsString(agentsAsRead);
                ps.setString(next++, expected);
                ps.setString(next++, expected);
            }
            if (!anyHost) {
                String expected = MAPPER.writeValueAsString(hostsAsRead);
                ps.setString(next++, expected);
                ps.setString(next, expected);
            }
            return ps.executeUpdate() == 1;
        } catch (Exception e) {
            throw new PersistenceException("Failed to confirm the grant of secret " + tenantId + "/" + keyName, e);
        }
    }

    @Override
    public Optional<EncryptedSecret> updateSecretAllowedHostsIfUnchanged(String tenantId, String keyName, List<String> expectedAllowedHosts,
                                                                         List<String> allowedHosts, String allowedHostsTag) {
        ensureSchema();
        boolean anyHost = expectedAllowedHosts == null || expectedAllowedHosts.isEmpty();
        String sql = "UPDATE secret_vault_secrets s SET allowed_hosts = ?::jsonb, allowed_hosts_tag = ?"
                + fromPrevious(" AND " + (anyHost ? HOSTS_OPEN_CONDITION : HOSTS_LIST_CONDITION));
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, MAPPER.writeValueAsString(allowedHosts == null ? List.of() : allowedHosts));
            ps.setString(2, allowedHostsTag);
            ps.setString(3, tenantId);
            ps.setString(4, keyName);
            if (!anyHost) {
                String expected = MAPPER.writeValueAsString(expectedAllowedHosts);
                ps.setString(5, expected);
                ps.setString(6, expected);
            }
            return replaced(ps);
        } catch (Exception e) {
            throw new PersistenceException("Failed to update the allowed hosts of secret " + tenantId + "/" + keyName, e);
        }
    }

    /** The JSON for an allowed-hosts column: SQL NULL for "not supplied". */
    private static String hostsJson(List<String> allowedHosts) throws Exception {
        return allowedHosts == null ? null : MAPPER.writeValueAsString(allowedHosts);
    }

    @Override
    public void touchLastAccessed(String tenantId, String keyName, Instant lastAccessedAt) {
        ensureSchema();
        // One column, no INSERT branch — see ISecretPersistence#touchLastAccessed.
        String sql = "UPDATE secret_vault_secrets SET last_accessed_at = ? WHERE tenant_id = ? AND key_name = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setTimestamp(1, instantToTimestamp(lastAccessedAt));
            ps.setString(2, tenantId);
            ps.setString(3, keyName);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to record access to secret " + tenantId + "/" + keyName, e);
        }
    }

    // ─── DEKs ───

    @Override
    public void upsertDek(EncryptedDek dek) {
        ensureSchema();
        String sql = """
                INSERT INTO secret_vault_deks (tenant_id, generation, encrypted_dek, iv, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, generation)
                DO UPDATE SET encrypted_dek = EXCLUDED.encrypted_dek, iv = EXCLUDED.iv
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, dek.getTenantId());
            ps.setInt(2, dek.getGeneration());
            ps.setString(3, dek.getEncryptedDek());
            ps.setString(4, dek.getIv());
            ps.setTimestamp(5, instantToTimestamp(dek.getCreatedAt()));
            ps.executeUpdate();
        } catch (Exception e) {
            throw new PersistenceException("Failed to upsert DEK for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean insertDek(EncryptedDek dek) {
        ensureSchema();
        // DO NOTHING rather than a caught unique violation: the loser gets zero rows
        // back and a live connection, not an aborted transaction to unwind.
        String sql = """
                INSERT INTO secret_vault_deks (tenant_id, generation, encrypted_dek, iv, created_at)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (tenant_id, generation) DO NOTHING
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, dek.getTenantId());
            ps.setInt(2, dek.getGeneration());
            ps.setString(3, dek.getEncryptedDek());
            ps.setString(4, dek.getIv());
            ps.setTimestamp(5, instantToTimestamp(dek.getCreatedAt()));
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to insert DEK generation for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean updateDekWrapping(EncryptedDek dek, String expectedIv) {
        ensureSchema();
        // No INSERT branch: re-wrapping a generation that no longer exists must not
        // bring it back.
        String sql = """
                UPDATE secret_vault_deks
                   SET encrypted_dek = ?, iv = ?
                 WHERE tenant_id = ? AND generation = ? AND iv = ?
                """;
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, dek.getEncryptedDek());
            ps.setString(2, dek.getIv());
            ps.setString(3, dek.getTenantId());
            ps.setInt(4, dek.getGeneration());
            ps.setString(5, expectedIv);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to re-wrap DEK generation " + dek.getGeneration() + " for tenant " + dek.getTenantId(), e);
        }
    }

    @Override
    public boolean deleteDekIfWrappedWith(String tenantId, int generation, String expectedIv) {
        ensureSchema();
        String sql = "DELETE FROM secret_vault_deks WHERE tenant_id = ? AND generation = ? AND iv = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, generation);
            ps.setString(3, expectedIv);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete DEK generation " + generation + " for tenant " + tenantId, e);
        }
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId) {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_deks WHERE tenant_id = ? ORDER BY generation DESC LIMIT 1";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(resultSetToDek(rs));
                }
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to find DEK for tenant " + tenantId, e);
        }
        return Optional.empty();
    }

    @Override
    public Optional<EncryptedDek> findDek(String tenantId, int generation) {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_deks WHERE tenant_id = ? AND generation = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.setInt(2, generation);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(resultSetToDek(rs));
                }
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to find DEK generation " + generation + " for tenant " + tenantId, e);
        }
        return Optional.empty();
    }

    @Override
    public List<EncryptedDek> listDeks(String tenantId) {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_deks WHERE tenant_id = ? ORDER BY generation";
        List<EncryptedDek> deks = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    deks.add(resultSetToDek(rs));
                }
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to list DEKs for tenant " + tenantId, e);
        }
        return deks;
    }

    @Override
    public void deleteDek(String tenantId) {
        ensureSchema();
        String sql = "DELETE FROM secret_vault_deks WHERE tenant_id = ?";
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, tenantId);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete DEK for tenant " + tenantId, e);
        }
    }

    @Override
    public List<EncryptedDek> listAllDeks() {
        ensureSchema();
        String sql = "SELECT * FROM secret_vault_deks ORDER BY tenant_id, generation";
        List<EncryptedDek> deks = new ArrayList<>();
        try (Connection conn = dataSourceInstance.get().getConnection(); PreparedStatement ps = conn.prepareStatement(sql)) {
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    deks.add(resultSetToDek(rs));
                }
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to list all DEKs", e);
        }
        return deks;
    }

    // ─── Metadata ───

    @Override
    public boolean keepsMetadata() {
        return true;
    }

    @Override
    public String getMetaValue(String key) {
        ensureSchema();
        String sql = "SELECT value FROM secret_vault_meta WHERE key = ?";
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    String value = rs.getString("value");
                    if (value == null) {
                        throw new DamagedMetadataException(key);
                    }
                    return value;
                }
            }
        } catch (SQLException e) {
            throw new PersistenceException("Failed to read meta value: " + key, e);
        }
        return null;
    }

    @Override
    public void setMetaValue(String key, String value) {
        ensureSchema();
        String sql = """
                INSERT INTO secret_vault_meta (key, value) VALUES (?, ?)
                ON CONFLICT (key) DO UPDATE SET value = EXCLUDED.value
                """;
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to write meta value: " + key, e);
        }
    }

    @Override
    public String setMetaValueIfAbsent(String key, String value) {
        ensureSchema();
        // DO NOTHING on conflict: an existing value is never replaced, and the primary
        // key makes the insert atomic, so concurrent creators converge on one winner.
        String sql = """
                INSERT INTO secret_vault_meta (key, value) VALUES (?, ?)
                ON CONFLICT (key) DO NOTHING
                """;
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, key);
            ps.setString(2, value);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to write meta value: " + key, e);
        }
        return getMetaValue(key);
    }

    @Override
    public int deleteMetaValuesWithPrefix(String prefix) {
        ensureSchema();
        // starts_with rather than LIKE: a prefix holding % or _ must not widen the
        // match.
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM secret_vault_meta WHERE starts_with(key, ?)")) {
            ps.setString(1, prefix);
            return ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete meta values with prefix: " + prefix, e);
        }
    }

    @Override
    public void deleteMetaValue(String key) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM secret_vault_meta WHERE key = ?")) {
            ps.setString(1, key);
            ps.executeUpdate();
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete meta value: " + key, e);
        }
    }

    @Override
    public boolean deleteMetaValueIfEquals(String key, String expected) {
        ensureSchema();
        try (Connection conn = dataSourceInstance.get().getConnection();
                PreparedStatement ps = conn.prepareStatement("DELETE FROM secret_vault_meta WHERE key = ? AND value = ?")) {
            ps.setString(1, key);
            ps.setString(2, expected);
            return ps.executeUpdate() == 1;
        } catch (SQLException e) {
            throw new PersistenceException("Failed to delete meta value: " + key, e);
        }
    }

    // ─── Conversion helpers ───

    private EncryptedSecret resultSetToSecret(ResultSet rs) throws SQLException {
        var secret = new EncryptedSecret();
        secret.setId(rs.getString("id"));
        secret.setTenantId(rs.getString("tenant_id"));
        secret.setKeyName(rs.getString("key_name"));
        secret.setEncryptedValue(rs.getString("encrypted_value"));
        secret.setIv(rs.getString("iv"));
        secret.setDekId(rs.getString("dek_id"));
        secret.setChecksum(rs.getString("checksum"));
        secret.setDescription(rs.getString("description"));

        List<String> allowedAgents = names(rs.getString("allowed_agents"));
        secret.setAllowedAgents(allowedAgents == null ? List.of("*") : allowedAgents);
        // SQL NULL reads as null ("any destination").
        secret.setAllowedHosts(names(rs.getString("allowed_hosts")));

        secret.setAllowedAgentsTag(rs.getString("allowed_agents_tag"));
        secret.setAllowedHostsTag(rs.getString("allowed_hosts_tag"));
        secret.setSendAsDataTag(rs.getString("send_as_data_tag"));

        Timestamp createdTs = rs.getTimestamp("created_at");
        Timestamp accessedTs = rs.getTimestamp("last_accessed_at");
        Timestamp rotatedTs = rs.getTimestamp("last_rotated_at");
        secret.setCreatedAt(createdTs != null ? createdTs.toInstant() : null);
        secret.setLastAccessedAt(accessedTs != null ? accessedTs.toInstant() : null);
        secret.setLastRotatedAt(rotatedTs != null ? rotatedTs.toInstant() : null);
        return secret;
    }

    /**
     * The names in a JSON column. One this code cannot parse reads as "not a list",
     * which refuses that secret alone until its lists are replaced.
     */
    private static List<String> names(String json) {
        if (json == null) {
            return null;
        }
        try {
            return StoredNames.of(MAPPER.readValue(json, Object.class));
        } catch (JsonProcessingException e) {
            return Collections.singletonList(null);
        }
    }

    private static EncryptedDek resultSetToDek(ResultSet rs) throws SQLException {
        Timestamp createdTs = rs.getTimestamp("created_at");
        // A row written before the column existed reads as 0 until the default takes
        // effect; that row is generation 1, and EncryptedDek maps it there.
        return new EncryptedDek(rs.getString("id"), rs.getString("tenant_id"), rs.getInt("generation"), rs.getString("encrypted_dek"),
                rs.getString("iv"), createdTs != null ? createdTs.toInstant() : null);
    }

    private static Timestamp instantToTimestamp(Instant instant) {
        return instant != null ? Timestamp.from(instant) : null;
    }
}
